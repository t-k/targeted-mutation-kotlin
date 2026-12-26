package tmt.kotlin.campaign

import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import tmt.kotlin.ast.ProbeInstrumenter
import tmt.kotlin.cli.CliApp
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.runner.GradleTestRunner
import tmt.kotlin.runner.PersistentWorkerPool
import tmt.kotlin.runner.ProjectDiscovery
import tmt.kotlin.runner.ProjectKind
import tmt.kotlin.runner.WorkerTraceResult
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Regression tests for v0.3.9 real-world OSS dogfooding findings (Keval, konform, kotlin-result, Kache, hoplite):
 *
 * - F-01 `class*` package names survive test class export; unloadable classes fail the worker instead of vanishing
 * - F-02 named nested test classes are exported and resolved without running anything twice
 * - F-03 injected runtime sources compile under explicit API strict mode
 * - F-04 KMP detection through version catalogs and `src/commonMain`
 * - F-05 one injected runtime per Gradle module
 * - F-07 memory-aware parallelism
 *
 * JUnit 4 selection and F-06 (configuration cache) need real Gradle builds: see `DogfoodingV039GradleTest`.
 */
class DogfoodingV039RegressionTest {
    // --- F-01 / F-02: exported test class names ---

    @ParameterizedTest
    @CsvSource(
        "com/sksamuel/hoplite/classpath/LoaderTest.class, com.sksamuel.hoplite.classpath.LoaderTest",
        "a/classes/b/classloader/XTest.class, a.classes.b.classloader.XTest",
        "a.classic\\b\\WinTest.class, a.classic.b.WinTest",
        "RootTest.class, RootTest",
        "demo/GetTest\$Get.class, demo.GetTest\$Get",
        "demo/GetTest\$Get\$Deep.class, demo.GetTest\$Get\$Deep",
        "'demo/GetTest\$404 responses.class', 'demo.GetTest\$404 responses'",
        "demo/HelpersKt.class, demo.HelpersKt",
        // These names may belong to real test classes, so the worker checks the loaded class instead.
        "demo/GetTest\$404.class, demo.GetTest\$404",
        "demo/GetTest\$1.class, demo.GetTest\$1",
        "demo/GetTest\$Companion.class, demo.GetTest\$Companion",
        "demo/OuterTest\$DefaultImpls.class, demo.OuterTest\$DefaultImpls",
        "demo/GetTest\$WhenMappings.class, demo.GetTest\$WhenMappings",
        "'demo/GetTest\$given a, when b.class', 'demo.GetTest\$given a, when b'",
    )
    fun `exports binary names of top-level and named nested classes`(path: String, expected: String) {
        assertEquals(expected, GradleTestRunner.testClassNameFromRelativePath(path))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "demo/GetTest\$\$Lambda.class",
            "demo/GetTest\$run\$\$inlined\$map\$1.class",
            "module-info.class",
            "demo/package-info.class",
            "META-INF/versions/9/demo/GetTest.class",
            "demo/classes/readme.txt",
        ],
    )
    fun `never exports synthetic classes, descriptors, or non-class files`(path: String) {
        assertNull(GradleTestRunner.testClassNameFromRelativePath(path))
    }

    // --- F-01 / F-02: worker class loading and JUnit Platform selection ---

    @Test
    fun `platform worker runs nested classes once and rejects unloadable classes`(@TempDir tmp: File) {
        val sources = listOf(
            tmp.resolve("Runtime.kt").apply { writeText(ProbeInstrumenter.generateRuntimeSource()) },
            tmp.resolve("OuterTest.kt").apply {
                writeText(
                    """
                    package fixture.classpath
                    import org.junit.jupiter.api.Nested
                    import org.junit.jupiter.api.Test

                    class OuterTest {
                        @Test fun top() {}
                        @Nested inner class InnerCase { @Test fun inner() {} }
                        class StaticCase { @Test fun static() {} }
                        abstract class AbstractCase { @Test fun inherited() {} }
                    }
                    fun helper(): Int = 1
                    """.trimIndent(),
                )
            },
        )
        val classesDir = tmp.resolve("classes")
        val (exit, output) = compileKotlin(sources, classesDir)
        assertEquals(ExitCode.OK, exit, output)

        val exported = GradleTestRunner.testClassNamesFromRelativePaths(
            classesDir.walkTopDown().filter { it.isFile }.map { it.relativeTo(classesDir).path }.sorted().toList(),
        ).filter { it.startsWith("fixture.") }
        assertTrue("fixture.classpath.OuterTest\$InnerCase" in exported, "$exported")
        assertTrue("fixture.classpath.OuterTestKt" in exported, "$exported")

        val classpath = classesDir.path + File.pathSeparator + System.getProperty("java.class.path")
        PersistentWorkerPool(workingDir = tmp, classpath = classpath, workerCount = 1).use { pool ->
            val obsFile = tmp.resolve("obs.tsv")
            assertEquals(3 to 0, pool.runTrace(obsFile, exported, 60L))
            // A nested class alone still reaches its tests through the enclosing class.
            assertEquals(2 to 0, pool.runTrace(obsFile, listOf("fixture.classpath.OuterTest\$InnerCase"), 60L))

            val replay = pool.replay(1, "op:>", exported, 60L)
            assertEquals(null, replay.error)
            assertEquals(3, replay.executedCount)

            val withMissing = exported + "fixture.path.OuterTest"
            val traceError = assertThrows(IllegalStateException::class.java) { pool.runTrace(obsFile, withMissing, 60L) }
            assertTrue(traceError.message!!.contains("fixture.path.OuterTest"), traceError.message)
            val brokenReplay = pool.replay(1, "op:>", withMissing, 60L)
            assertTrue(brokenReplay.workerBroken)
            assertTrue(brokenReplay.error!!.contains("fixture.path.OuterTest"), brokenReplay.error)
        }
    }

    @Test
    fun `platform worker decides on loaded classes and replays only classes with tests`(@TempDir tmp: File) {
        val fixture = tmp.resolve("NamesTest.kt").apply {
            writeText(
                """
                package fixture
                import org.junit.jupiter.api.Assertions.assertTrue
                import org.junit.jupiter.api.DynamicTest
                import org.junit.jupiter.api.Nested
                import org.junit.jupiter.api.Test
                import org.junit.jupiter.api.TestFactory
                import tmt_runtime.__TmtKotlinRuntime__ as Rt

                interface Checks { @Test fun shared() { Rt.litInt(1, 5) } }
                class NamesTest : Checks {
                    @Nested inner class `given a, when b` { @Test fun inner() {} }
                    class `static a, b` { @Test fun `x, y`() { Rt.litInt(2, 5) } }
                    class `404` { @Test fun missing() {} }
                    class Companion { @Test fun real() {} }
                    class DefaultImpls { @Test fun real() {} }
                    class Factory { @TestFactory fun none(): List<DynamicTest> { assertTrue(true); return emptyList() } }
                    data class Helper(val name: String)
                    object Fixtures { val anonymous = object : Runnable { @Test override fun run() { error("never a test") } } }
                    @Test fun top() {
                        class Local { @Test fun never() { error("never a test") } }
                        assertTrue(listOf(Local()).map { it.toString() }.isNotEmpty())
                    }
                }
                """.trimIndent(),
            )
        }
        withWorker(tmp, listOf(fixture)) { pool, exported ->
            fun nested(name: String) = "fixture.NamesTest\$$name"
            assertTrue(exported.containsAll(listOf("given a, when b", "404", "Fixtures\$anonymous\$1", "top\$Local").map(::nested)), "$exported")
            val obsFile = tmp.resolve("obs.tsv")

            val trace = pool.runTraceDetailed(obsFile, exported, 60L)

            assertEquals(7 to 0, trace.executedCount to trace.failedCount)
            // The factory method asserts something although it registers no test.
            // An inner class stands for its enclosing class, so `given a, when b` puts that class before `static a, b`.
            val withTests = listOf("404", "Companion", "DefaultImpls", "Factory").map(::nested) + "fixture.NamesTest" + nested("static a, b")
            assertEquals(withTests, trace.testClasses)

            val observations = GradleTestRunner.parseObservationsDir(tmp.resolve("obs-dir").apply { mkdirs(); obsFile.copyTo(resolve("a.tsv")) })
            assertEquals(listOf("fixture.NamesTest\$static a; b.x; y"), observations.getValue(2).observedTests)
            assertEquals(listOf(nested("static a, b")), observations.getValue(2).observedTestClasses)

            for (classes in listOf(exported, trace.testClasses)) {
                val replay = pool.replay(2, "lit:plus1", classes, 60L)
                assertNull(replay.error)
                assertEquals(7 to 0, replay.executedCount to replay.failedCount)
                assertEquals(listOf("fixture.NamesTest\$static a; b.x; y"), replay.flippedTests)
            }
        }
    }

    @Test
    fun `classes skipped in the baseline are replayed because a mutant may enable them`(@TempDir tmp: File) {
        val fixture = tmp.resolve("GatedTest.kt").apply {
            writeText(
                """
                package fixture
                import org.junit.jupiter.api.Nested
                import org.junit.jupiter.api.Test
                import org.junit.jupiter.api.condition.EnabledIf
                import tmt_runtime.__TmtKotlinRuntime__ as Rt

                object Gate { @JvmStatic fun isOpen(): Boolean = Rt.litInt(1, 0) == 1 }
                object Background : Runnable { override fun run() { Rt.litInt(2, 0) } }
                class AlwaysTest {
                    @Test fun runs() {
                        repeat(65) {
                            Rt.setCurrentTest("case" + it, "Test" + it)
                            Rt.litInt(2, 0)
                        }
                        Rt.setCurrentTest(null, null)
                        Thread(Background).apply { start(); join() }
                    }
                    @Test fun aborted() { org.junit.jupiter.api.Assumptions.assumeTrue(false) }
                }
                @EnabledIf("fixture.Gate#isOpen")
                class GatedClassTest { @Test fun detects() { error("enabled") } }
                class GatedMethodTest { @Test @EnabledIf("fixture.Gate#isOpen") fun detects() { error("enabled") } }
                class GatedNestedTest {
                    @Nested @EnabledIf("fixture.Gate#isOpen") inner class Inner { @Test fun detects() { error("enabled") } }
                }
                class Helper
                """.trimIndent(),
            )
        }
        withWorker(tmp, listOf(fixture)) { pool, exported ->
            assertTrue("fixture.Helper" in exported, "$exported")

            val trace = pool.runTraceDetailed(tmp.resolve("obs.tsv"), exported, 60L)

            val gated = listOf("GatedClassTest", "GatedMethodTest", "GatedNestedTest").map { "fixture.$it" }
            assertEquals(WorkerTraceResult(1, 0, listOf("fixture.AlwaysTest") + gated, setOf("fixture.AlwaysTest.runs()")), trace)
            val obs = GradleTestRunner.parseObservationsDir(tmp).getValue(2)
            assertEquals(65, obs.observedTestClasses.size)
            assertTrue(obs.hasUnattributedHit)
            for (cls in gated) {
                val replay = pool.replay(1, "lit:plus1", listOf(cls), 60L)
                assertNull(replay.error)
                assertEquals(1 to 1, replay.executedCount to replay.failedCount, cls)
            }
            val replay = pool.replay(1, "lit:plus1", trace.testClasses, 60L)
            // AlwaysTest passes, then the first enabled class fails and ends the replay.
            assertTrue(replay.activated)
            assertEquals(1, replay.failedCount)
            assertEquals(2, replay.executedCount)
            assertTrue(replay.failedTests.single().startsWith("fixture.GatedClassTest."), replay.toString())
        }
    }

    @Test
    fun `anonymous classes with missing supertypes do not disable the worker`(@TempDir tmp: File) {
        val optional = tmp.resolve("Optional.kt").apply { writeText("package optional\ninterface Plugin\n") }
        val fixture = tmp.resolve("PluginTest.kt").apply {
            writeText(
                "package fixture\nclass PluginTest {\n@org.junit.jupiter.api.Test fun runs() {}\n" +
                    "fun unused(): Any = object : optional.Plugin {}\n}\n",
            )
        }
        withWorker(tmp, listOf(optional, fixture), beforeStart = { it.resolve("optional/Plugin.class").delete() }) { pool, exported ->
            assertTrue("fixture.PluginTest\$unused\$1" in exported, "$exported")
            val trace = pool.runTraceDetailed(tmp.resolve("obs.tsv"), exported, 60L)
            assertEquals(WorkerTraceResult(1, 0, listOf("fixture.PluginTest"), setOf("fixture.PluginTest.runs()")), trace)
        }
    }

    @Test
    fun `class name lists survive separators and reject malformed entries`() {
        val names = listOf("a.B\$given a, when b", "a.C", "a.D\$日本 語")
        assertEquals(names, PersistentWorkerPool.decodeClassNames(PersistentWorkerPool.encodeClassNames(names)))
        assertEquals(emptyList<String>(), PersistentWorkerPool.decodeClassNames(""))
        assertNull(PersistentWorkerPool.decodeClassNames("YQ,%%%"))
    }

    private fun withWorker(
        tmp: File,
        sources: List<File>,
        beforeStart: (File) -> Unit = {},
        block: (PersistentWorkerPool, List<String>) -> Unit,
    ) {
        val runtime = tmp.resolve("Runtime.kt").apply { writeText(ProbeInstrumenter.generateRuntimeSource()) }
        val classesDir = tmp.resolve("classes")
        val (exit, output) = compileKotlin(sources + runtime, classesDir)
        assertEquals(ExitCode.OK, exit, output)
        beforeStart(classesDir)
        val exported = GradleTestRunner.testClassNamesFromRelativePaths(
            classesDir.walkTopDown().filter { it.isFile }.map { it.relativeTo(classesDir).path }.sorted().toList(),
        ).filter { it.startsWith("fixture.") }
        val classpath = classesDir.path + File.pathSeparator + System.getProperty("java.class.path")
        PersistentWorkerPool(workingDir = tmp, classpath = classpath, workerCount = 1).use { block(it, exported) }
    }

    // --- F-03: explicit API strict mode ---

    @Test
    fun `every injected source compiles under explicit API strict mode`(@TempDir tmp: File) {
        val stubs = tmp.resolve("Stubs.kt").apply {
            writeText(
                """
                @file:Suppress("unused")
                package org.junit.runner
                public class Description { public val className: String? = null; public val methodName: String? = null }
                public class Result
                """.trimIndent(),
            )
        }
        val notificationStubs = tmp.resolve("NotificationStubs.kt").apply {
            writeText(
                """
                package org.junit.runner.notification
                import org.junit.runner.Description
                import org.junit.runner.Result
                public class Failure
                public open class RunListener {
                    public open fun testRunStarted(description: Description?) {}
                    public open fun testStarted(description: Description?) {}
                    public open fun testFinished(description: Description?) {}
                    public open fun testFailure(failure: Failure?) {}
                    public open fun testRunFinished(result: Result?) {}
                }
                """.trimIndent(),
            )
        }
        val androidStubs = tmp.resolve("AndroidStubs.kt").apply {
            writeText(
                """
                package android.util
                public object Base64 {
                    public const val NO_WRAP: Int = 2
                    public fun encodeToString(input: ByteArray, flags: Int): String = input.size.toString() + flags
                }
                """.trimIndent(),
            )
        }
        val runtime = tmp.resolve("Runtime.kt").apply { writeText(ProbeInstrumenter.generateRuntimeSource()) }
        val moduleRuntime = tmp.resolve("ModuleRuntime.kt").apply {
            writeText(ProbeInstrumenter.generateRuntimeSource("__TmtKotlinRuntime_core__", includeWorker = false))
        }
        val listener = tmp.resolve("Listener.kt").apply { writeText(ProbeInstrumenter.generateAndroidRunListenerSource()) }

        val sources = listOf(stubs, notificationStubs, androidStubs, runtime, moduleRuntime, listener)
        val (exit, output) = compileKotlin(sources, tmp.resolve("out"), "-Xexplicit-api=strict")
        assertEquals(ExitCode.OK, exit, output)

        // Negative control: the same check must reject a runtime without visibility modifiers.
        runtime.writeText(runtime.readText().replace("public fun configureInProcessTrace", "fun configureInProcessTrace"))
        val (brokenExit, brokenOutput) = compileKotlin(listOf(runtime), tmp.resolve("broken"), "-Xexplicit-api=strict")
        assertEquals(ExitCode.COMPILATION_ERROR, brokenExit)
        assertTrue(brokenOutput.contains("explicit API mode", ignoreCase = true), brokenOutput)
    }

    // --- F-04: KMP detection ---

    @Test
    fun `parses only aliases mapped to the multiplatform plugin`() {
        val catalog = """
            [versions]
            kotlin = "2.0.21"
            [libraries]
            not-a-plugin = { module = "org.jetbrains.kotlin.multiplatform:org.jetbrains.kotlin.multiplatform.gradle.plugin" }
            [plugins] # aliases
            kotlin-multiplatform = { id = "org.jetbrains.kotlin.multiplatform", version.ref = "kotlin" }
            kmp_lib = "org.jetbrains.kotlin.multiplatform:2.0.21"
            shared.id = "org.jetbrains.kotlin.multiplatform"
            kotlin-jvm = { id = "org.jetbrains.kotlin.jvm", version.ref = "kotlin" }
            lookalike = { id = "org.jetbrains.kotlin.multiplatform.extras", version = "1" }
            # disabled = { id = "org.jetbrains.kotlin.multiplatform", version = "1" }
            [bundles]
            late = "org.jetbrains.kotlin.multiplatform:1"
        """.trimIndent()
        assertEquals(
            setOf("kotlin.multiplatform", "kmp.lib", "shared"),
            ProjectDiscovery.parseKmpPluginAliases(catalog),
        )
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "alias(libs.plugins.kotlin.multiplatform)|KMP_GRADLE",
            "alias(libs.plugins.shared)|KMP_GRADLE",
            "alias(tools.plugins.shared)|KMP_GRADLE",
            "id(libs.plugins.shared.get().pluginId)|KMP_GRADLE",
            "id(\"org.jetbrains.kotlin.multiplatform\")|KMP_GRADLE",
            "kotlin(\"multiplatform\")|KMP_GRADLE",
            "alias(libs.plugins.shared) apply false|JVM_GRADLE",
            "// alias(libs.plugins.shared)|JVM_GRADLE",
            "alias(libs.plugins.sharedTools)|JVM_GRADLE",
            "alias(libs.plugins.shared.tools)|JVM_GRADLE",
            "alias(libs.plugins.kotlin.jvm)|JVM_GRADLE",
            "alias(libs.plugins.shared); android { }|ANDROID_GRADLE",
        ],
    )
    fun `detects KMP from plugin aliases`(pluginLine: String, expected: ProjectKind) {
        assertEquals(expected, ProjectDiscovery.detectProjectKind(pluginLine, kmpPluginAliases = setOf("shared")))
    }

    @Test
    fun `commonMain marks KMP unless the module is Android`() {
        assertEquals(ProjectKind.KMP_GRADLE, ProjectDiscovery.detectProjectKind("plugins { id(\"my.lib\") }", hasCommonMain = true))
        assertEquals(ProjectKind.ANDROID_GRADLE, ProjectDiscovery.detectProjectKind("android { }", hasCommonMain = true))
        assertEquals(ProjectKind.JVM_GRADLE, ProjectDiscovery.detectProjectKind("plugins { id(\"my.lib\") }"))
    }

    @Test
    fun `discovers KMP modules applied through catalogs and convention plugins`(@TempDir tmp: File) {
        tmp.resolve("settings.gradle.kts").writeText("include(\":cache\", \":result\")\n")
        tmp.resolve("gradle").mkdirs()
        tmp.resolve("gradle/libs.versions.toml").writeText(
            "[plugins]\nmulti = { id = \"org.jetbrains.kotlin.multiplatform\", version = \"2.0.21\" }\n",
        )
        tmp.resolve("build.gradle.kts").writeText("plugins { alias(libs.plugins.multi) apply false }\n")
        writeModule(tmp, "cache", "plugins { alias(libs.plugins.multi) }", "src/jvmMain/kotlin")
        writeModule(tmp, "result", "plugins { id(\"kotlin-conventions\") }", "src/commonMain/kotlin")

        val cache = ProjectDiscovery.discover(tmp, modulePath = ":cache")
        assertEquals(ProjectKind.KMP_GRADLE to ":cache:jvmTest", cache.kind to cache.defaultTestTask)
        val result = ProjectDiscovery.discover(tmp, modulePath = "result")
        assertEquals(ProjectKind.KMP_GRADLE to ":result:jvmTest", result.kind to result.defaultTestTask)
        assertEquals("jvmTest", ProjectDiscovery.discover(tmp).defaultTestTask)
    }

    @Test
    fun `JVM modules in mixed builds keep the test task`(@TempDir tmp: File) {
        tmp.resolve("settings.gradle.kts").writeText("include(\":shared\", \":server\", \":bare\")\n")
        tmp.resolve("build.gradle.kts").writeText("plugins { alias(libs.plugins.kotlin.multiplatform) apply false }\n")
        writeModule(tmp, "shared", "plugins { id(\"kmp-conventions\") }", "src/commonMain/kotlin")
        writeModule(tmp, "server", "plugins { id(\"jvm-conventions\") }", "src/main/kotlin")
        writeModule(tmp, "bare", null, "src/main/kotlin")

        assertEquals(":server:test", ProjectDiscovery.discover(tmp, modulePath = ":server").defaultTestTask)
        // Without its own build script the root script is inspected, where `apply false` must not count.
        assertEquals(":bare:test", ProjectDiscovery.discover(tmp, modulePath = ":bare").defaultTestTask)
        assertEquals("test", ProjectDiscovery.discover(tmp).defaultTestTask)
    }

    @ParameterizedTest
    @CsvSource(
        "src/test/kotlin, plugins { id(\"jvm-conventions\") }, true",
        "src/test/java, plugins { java }, true",
        "src/test/kotlin, plugins { id(\"com.android.test\") } android { }, false",
        "src/test/resources, plugins { java }, false",
    )
    fun `a module with only JVM tests makes a KMP build mixed`(sourceDir: String, script: String, isMixed: Boolean, @TempDir tmp: File) {
        tmp.resolve("settings.gradle.kts").writeText("include(\":shared\", \":checks\")\n")
        writeModule(tmp, "shared", "plugins { kotlin(\"multiplatform\") }", "src/commonMain/kotlin")
        writeModule(tmp, "checks", script, sourceDir)

        val project = ProjectDiscovery.discover(tmp)

        assertEquals(isMixed, project.hasMixedJvmAndKmpModules)
        assertEquals(if (isMixed) "JVM: :checks; KMP: :shared" else null, project.mixedModuleSummary)
        assertFalse(ProjectDiscovery.discover(tmp, modulePath = ":shared").hasMixedJvmAndKmpModules)
    }

    @Test
    fun `reads plugin IDs in every TOML form`() {
        val catalog = """
            [plugins]
            kotlin-multiplatform = { id = "org.jetbrains.kotlin.jvm", version = "2.0.21" } # the ID decides
            short = "org.example.short:1.0"
            dotted.id = "org.example.dotted"
            dotted.version = "1.0"
            [plugins.table_form]
            id = "org.example.table"
            version = "1.0"
            [versions]
            late = "1.0"
        """.trimIndent()
        assertEquals(
            mapOf(
                "kotlin.multiplatform" to "org.jetbrains.kotlin.jvm",
                "short" to "org.example.short",
                "dotted" to "org.example.dotted",
                "table.form" to "org.example.table",
            ),
            ProjectDiscovery.parsePluginIds(catalog),
        )
    }

    @Test
    fun `block comments are ignored but globs are not mistaken for them`() {
        val glob = "exclude(\"**/build/**\")\nplugins { kotlin(\"multiplatform\") }\ninclude(\"**/x\")"
        assertEquals(ProjectKind.KMP_GRADLE, ProjectDiscovery.detectProjectKind(glob))
        val comment = "/* once:\nplugins { kotlin(\"multiplatform\") }\n*/\nplugins { kotlin(\"jvm\") }"
        assertEquals(ProjectKind.JVM_GRADLE, ProjectDiscovery.detectProjectKind(comment))
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(
        "libs.plugins.kotlin.multiplatform, test",
        "libs.plugins.kmp, jvmTest",
        "tools.plugins.shared, jvmTest",
        "libs.plugins.shared, test",
        "renamed.plugins.lib, jvmTest",
        "extra.plugins.lib, test",
        "unknown.plugins.kotlin.multiplatform, jvmTest",
    )
    fun `resolves an alias in the catalog it names`(accessor: String, expectedTask: String, @TempDir tmp: File) {
        tmp.resolve("settings.gradle.kts").writeText(
            """
            dependencyResolutionManagement { versionCatalogs {
                create("renamed") { from(files("gradle/extra.versions.toml")) }
                // create("extra") { from(files("gradle/extra.versions.toml")) }
            } }
            include(":lib")
            """.trimIndent(),
        )
        tmp.resolve("gradle").mkdirs()
        fun catalog(name: String, vararg plugins: Pair<String, String>) = tmp.resolve("gradle/$name.versions.toml")
            .writeText("[plugins]\n" + plugins.joinToString("\n") { (alias, id) -> "$alias = { id = \"org.jetbrains.kotlin.$id\", version = \"2.0.21\" }" })
        catalog("libs", "kotlin-multiplatform" to "jvm", "kmp" to "multiplatform", "shared" to "jvm")
        catalog("tools", "shared" to "multiplatform")
        catalog("extra", "lib" to "multiplatform")
        writeModule(tmp, "lib", "plugins { alias($accessor) }", "src/generated/kotlin")

        // `extra` is only known as `renamed`; any catalog's alias still counts for a name that cannot be resolved.
        val expected = if (accessor.startsWith("extra.")) "jvmTest" else expectedTask
        assertEquals(":lib:$expected", ProjectDiscovery.discover(tmp, modulePath = ":lib").defaultTestTask)
        assertEquals(expected, ProjectDiscovery.discover(tmp).defaultTestTask)
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["alias(libs.plugins.multi)", "kotlin(\"multiplatform\")", "id(\"org.jetbrains.kotlin.multiplatform\")", "id(\"kmp-conventions\")"])
    fun `mixed builds are detected however the KMP module is declared`(kmpPlugin: String, @TempDir tmp: File) {
        tmp.resolve("settings.gradle.kts").writeText("include(\":shared\", \":server\")\n")
        tmp.resolve("gradle").mkdirs()
        tmp.resolve("gradle/libs.versions.toml").writeText("[plugins]\nmulti = { id = \"org.jetbrains.kotlin.multiplatform\", version = \"2.0.21\" }\n")
        writeModule(tmp, "shared", "plugins { $kmpPlugin }", "src/commonMain/kotlin")
        writeModule(tmp, "server", "plugins { kotlin(\"jvm\") }", "src/main/kotlin")
        val mixed = ProjectDiscovery.discover(tmp)
        assertTrue(mixed.hasMixedJvmAndKmpModules)
        assertEquals("JVM: :server; KMP: :shared", mixed.mixedModuleSummary)
        for ((module, task) in listOf(":shared" to ":shared:jvmTest", ":server" to ":server:test")) {
            val single = ProjectDiscovery.discover(tmp, modulePath = module)
            assertEquals(task to false, single.defaultTestTask to single.hasMixedJvmAndKmpModules)
        }

        // A catalog entry alone does not make a JVM build KMP, and without JVM modules the KMP task is used.
        for ((module, task) in listOf(":server" to "test", ":shared" to "jvmTest")) {
            tmp.resolve("settings.gradle.kts").writeText("include(\"$module\")\n")
            val uniform = ProjectDiscovery.discover(tmp)
            assertEquals(task to false, uniform.defaultTestTask to uniform.hasMixedJvmAndKmpModules)
        }
    }

    @Test
    fun `Android modules do not make a build mixed`(@TempDir tmp: File) {
        tmp.resolve("settings.gradle.kts").writeText("include(\":shared\", \":app\")\n")
        tmp.resolve("build.gradle.kts").writeText("plugins { id(\"com.android.application\") version \"8.7.0\" apply false }\n")
        writeModule(tmp, "shared", "plugins { kotlin(\"multiplatform\") }", "src/commonMain/kotlin")
        writeModule(tmp, "app", "plugins { id(\"com.android.application\") }", "src/main/kotlin")
        assertFalse(ProjectDiscovery.discover(tmp).hasMixedJvmAndKmpModules)

        // The root project is a plain JVM module here: `apply false` does not make it an Android one.
        tmp.resolve("src/main/kotlin").mkdirs()
        assertEquals("JVM: root project; KMP: :shared", ProjectDiscovery.discover(tmp).mixedModuleSummary)
    }

    @Test
    fun `campaigns on a mixed root fail before Gradle starts while list and report-only still work`(@TempDir tmp: File) {
        tmp.resolve("settings.gradle.kts").writeText("include(\":shared\", \":server\")\n")
        tmp.resolve("gradlew").apply { writeText("#!/bin/sh\ntouch '${tmp.path}/gradle-started'\nexit 1\n") }.setExecutable(true)
        writeModule(tmp, "shared", "plugins { kotlin(\"multiplatform\") }", "src/commonMain/kotlin")
        writeModule(tmp, "server", "plugins { kotlin(\"jvm\") }", "src/main/kotlin")
        val checkpoint = tmp.resolve("cp.jsonl").apply { writeText("#tmt-context:old\n") }
        fun run(vararg args: String): Triple<Int, String, String> {
            val (out, err) = ByteArrayOutputStream() to ByteArrayOutputStream()
            val exit = CliApp.run(arrayOf(args.first(), "--root", tmp.path, *args.drop(1).toTypedArray()), out = PrintStream(out), err = PrintStream(err))
            return Triple(exit, out.toString(), err.toString())
        }

        for (args in listOf(arrayOf("analyze"), arrayOf("analyze", "--source-only"), arrayOf("baseline", "--out", tmp.resolve("b.json").path))) {
            val (exit, _, err) = run(*args, "--checkpoint", checkpoint.path)
            assertEquals(1, exit, err)
            for (part in listOf("Mixed JVM and Kotlin Multiplatform build", "JVM: :server; KMP: :shared", "--module <path>", "--gradle-task <task>")) {
                assertTrue(err.contains(part), err)
            }
        }
        assertFalse(tmp.resolve("gradle-started").exists())
        assertFalse(tmp.resolve("b.json").exists())
        assertEquals("#tmt-context:old\n", checkpoint.readText())

        val (listExit, listed, _) = run("list")
        assertEquals(0, listExit)
        assertTrue(listed.contains("shared/src/commonMain/kotlin/Lib.kt") && listed.contains("server/src/main/kotlin/Lib.kt"), listed)
        assertEquals(3, run("analyze", "--checkpoint", checkpoint.path, "--report-only").first)
    }

    // --- F-05: one runtime per Gradle module ---

    @Test
    fun `source sets of one module share a single runtime root`() {
        fun assign(vararg roots: String) = CampaignEngine.assignRuntimeSourceRoots(roots.toList())

        assertEquals(emptyMap<String, String>(), assign())
        assertEquals(mapOf("src/jvmMain/kotlin" to "src/jvmMain/kotlin"), assign("src/jvmMain/kotlin"))
        for (order in listOf(listOf("commonMain", "jvmMain"), listOf("jvmMain", "commonMain"))) {
            val assigned = CampaignEngine.assignRuntimeSourceRoots(order.map { "src/$it/kotlin" })
            assertEquals(setOf("src/commonMain/kotlin"), assigned.values.toSet(), "$order")
            assertEquals(2, assigned.size)
        }
        // Sibling source sets cannot see each other, so the runtime goes to commonMain even without candidates there.
        assertEquals(
            setOf("app/src/commonMain/kotlin"),
            assign("app/src/jvmMain/kotlin", "app/src/androidMain/kotlin").values.toSet(),
        )
        assertEquals(setOf("src/main/kotlin"), assign("src/main/java", "src/main/kotlin").values.toSet())
        assertEquals(
            setOf("src/commonMain/kotlin", "app/src/commonMain/kotlin", "lib/src/main/kotlin"),
            assign(
                "src/commonMain/kotlin", "src/jvmMain/kotlin",
                "app/src/commonMain/kotlin", "app/src/jvmMain/kotlin",
                "lib/src/main/kotlin",
            ).values.toSet(),
        )
    }

    // --- F-07: memory-aware parallelism ---

    @ParameterizedTest(name = "cpu={0} total={1} available={2} -> worker={3} source={4}")
    @CsvSource(
        "8, 2.0,  ,     1, 1",
        "4, 4.0,  ,     2, 1",
        "4, 4.5,  4.5,  2, 1",
        "4, 4.6,  ,     3, 2",
        "8, 8.0,  7.5,  4, 2",
        "8, 8.6,  ,     4, 3",
        "8, 11.9, ,     4, 3",
        "8, 12.0, ,     4, 4",
        "18, 128, ,     8, 8",
        "2, 64,   ,     2, 2",
        "1, 64,   ,     1, 1",
        "0, 64,   ,     1, 1",
        "8, 32,   3.0,  2, 1",
        "8, 32,   0,    1, 1",
        "8, 4.0,  32,   2, 1",
        "8, 0,    ,     8, 8",
        "8, 0,    4.0,  2, 1",
    )
    fun `memory limits default parallelism per phase`(
        cpu: Int,
        totalGib: Double,
        availableGib: Double?,
        expectedWorkers: Int,
        expectedSource: Int,
    ) {
        fun jobs(isSourceReplay: Boolean) =
            JobsPolicy.computeMemoryAwareJobs(cpu, gib(totalGib), availableGib?.let(::gib), isSourceReplay)
        assertEquals(expectedWorkers, jobs(isSourceReplay = false))
        assertEquals(expectedSource, jobs(isSourceReplay = true))
    }

    @Test
    fun `plan lowers defaults with a reason but honors explicit jobs in every phase`() {
        val small = HostMemory(gib(4.0), gib(3.5))
        val lowered = JobsPolicy.plan(4, isExplicit = false, memory = small)
        assertEquals(2 to 1, lowered.workerJobs to lowered.sourceReplayJobs)
        assertTrue(lowered.workerNotice!!.contains("from 4 to 2"), lowered.workerNotice)
        assertTrue(lowered.sourceReplayNotice!!.contains("from 4 to 1"), lowered.sourceReplayNotice)
        for (notice in listOf(lowered.workerNotice, lowered.sourceReplayNotice)) {
            assertTrue(notice!!.endsWith("pass -j/--jobs or set targetedMutation { jobs.set(...) } to override."), notice)
        }
        assertTrue(lowered.sourceReplayNotice!!.contains("3.5 GiB available of 4.0 GiB"), lowered.sourceReplayNotice)

        val explicit = JobsPolicy.plan(4, isExplicit = true, memory = small)
        assertEquals(4 to 4, explicit.workerJobs to explicit.sourceReplayJobs)
        assertNull(explicit.workerNotice)
        assertTrue(explicit.sourceReplayNotice!!.contains("at most 1"), explicit.sourceReplayNotice)

        assertEquals(JobsPlan(1, 1), JobsPolicy.plan(1, isExplicit = true, memory = small))
        assertEquals(JobsPlan(8, 8), JobsPolicy.plan(8, isExplicit = true, memory = HostMemory(gib(64.0), null)))
        assertEquals(JobsPlan(4, 4), JobsPolicy.plan(4, isExplicit = false, memory = HostMemory(gib(64.0), null)))
    }

    @Test
    fun `reads host memory from meminfo and falls back to the JVM`(@TempDir tmp: File) {
        val memInfo = tmp.resolve("meminfo").apply {
            writeText("MemTotal:        2048 kB\nMemFree:          100 kB\nMemAvailable:    1024 kB\n")
        }
        assertEquals(HostMemory(2048L * 1024L, 1024L * 1024L), JobsPolicy.probeHostMemory(memInfo))
        assertEquals(HostMemory(0L, null), JobsPolicy.parseMemInfo("garbage"))
        val jvmOnly = JobsPolicy.probeHostMemory(tmp.resolve("missing"))
        assertTrue(jvmOnly.totalBytes > 0L)
        assertNull(jvmOnly.availableBytes)
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            // self path | usage dir | usage | limit | inactive file cache | expected total | expected available (GiB)
            "0::/ | . | 7 | 8 | 0 | 8 | 1",
            "0::/ | . | 7 | 8 | 3 | 8 | 4",
            "0::/ | . | 7 | max | 0 | 64 | 30",
            "0::/ | . | 1 | 48 | 0 | 48 | 30",
            "0::/ | . | 9 | 8 | 0 | 8 | 0",
            "0::/user.slice/job.scope | user.slice/job.scope | 7 | 8 | 0 | 8 | 1",
            "0::/user.slice/job.scope | user.slice | 7 | 8 | 0 | 8 | 1",
            "0::/../../other | . | 7 | 8 | 0 | 8 | 1",
            "9:memory:/docker/a | memory/docker/a | 7 | 8 | 1 | 8 | 2",
            "9:cpu,memory:/docker/a | memory | 7 | 8 | 1 | 8 | 2",
            "9:memory:/ | memory | 7 | 8589934591.99 | 0 | 64 | 30",
        ],
    )
    fun `free memory inside a cgroup limits the host value`(
        self: String,
        dir: String,
        usage: Double,
        limit: String,
        cache: Double,
        expectedTotal: Double,
        expectedAvailable: Double,
        @TempDir tmp: File,
    ) {
        val isV1 = self.startsWith("9:")
        val cgroup = tmp.resolve("cgroup/$dir").apply { mkdirs() }
        val limitText = limit.toDoubleOrNull()?.let { gib(it).toString() } ?: limit
        cgroup.resolve(if (isV1) "memory.usage_in_bytes" else "memory.current").writeText("${gib(usage)}\n")
        cgroup.resolve(if (isV1) "memory.limit_in_bytes" else "memory.max").writeText("$limitText\n")
        cgroup.resolve("memory.stat").writeText("anon 1\n${if (isV1) "total_inactive_file" else "inactive_file"} ${gib(cache)}\n")
        val selfFile = tmp.resolve("self").apply { writeText("$self\n") }
        val memInfo = tmp.resolve("meminfo").apply {
            writeText("MemTotal: ${gib(64.0) / 1024} kB\nMemAvailable: ${gib(30.0) / 1024} kB\n")
        }

        val memory = JobsPolicy.probeHostMemory(memInfo, tmp.resolve("cgroup"), selfFile)

        // The JVM reports the total of the machine running this test, which may be smaller than the fixture.
        val jvmTotal = JobsPolicy.probeHostMemory(tmp.resolve("missing")).totalBytes
        val total = minOf(gib(expectedTotal), jvmTotal)
        assertEquals(HostMemory(total, minOf(gib(expectedAvailable), total)), memory)
    }

    @Test
    fun `source replay on a 4GB host runs one job and reports why`(@TempDir tmp: File) {
        val root = tmp.resolve("project").apply { mkdirs() }
        root.resolve("settings.gradle.kts").writeText("rootProject.name = \"small-host\"\n")
        root.resolve("build.gradle.kts").writeText(
            """
            plugins { kotlin("jvm") version "2.0.21" }
            repositories { mavenCentral() }
            dependencies { testImplementation("junit:junit:4.13.2") }
            """.trimIndent(),
        )
        root.resolve("src/main/kotlin/Limits.kt").apply { parentFile.mkdirs() }
            .writeText("fun low(x: Int): Boolean = x >= 10\n")
        root.resolve("src/main/kotlin/High.kt").writeText("fun high(x: Int): Boolean = x >= 20\n")
        root.resolve("src/test/kotlin/LimitsTest.kt").apply { parentFile.mkdirs() }.writeText(
            """
            class LimitsTest {
                @org.junit.Test fun low() { org.junit.Assert.assertTrue(low(10)) }
                @org.junit.Test fun high() { org.junit.Assert.assertTrue(high(20)) }
            }
            """.trimIndent(),
        )
        val engine = CampaignEngine { HostMemory(gib(4.0), gib(3.8)) }
        val statuses = CopyOnWriteArrayList<String>()
        val progress = CopyOnWriteArrayList<String>()
        val options = CampaignOptions(
            rootDir = root,
            profile = MutationProfile.SOURCE_ONLY,
            includeRules = setOf("comparison-boundary"),
            jobs = 2,
            statusCallback = { statuses.add(it) },
            progressCallback = { progress.add(it) },
        )

        val limited = engine.run(options)
        assertEquals(2, limited.counts.killed, "${limited.findings}")
        assertTrue(statuses.any { it.contains("source-replay") && it.contains("jobs=1,") }, "$statuses")
        val notice = limited.warnings.orEmpty().singleOrNull { it.contains("Limited source replay from 2 to 1") }
        assertNotNull(notice, "${limited.warnings}")
        assertTrue(notice in progress)

        statuses.clear()
        val explicit = engine.run(options.copy(jobsExplicit = true))
        assertEquals(2, explicit.counts.killed)
        assertTrue(statuses.any { it.contains("source-replay") && it.contains("jobs=2,") }, "$statuses")
        assertTrue(explicit.warnings.orEmpty().any { it.contains("requested 2 parallel") }, "${explicit.warnings}")
        assertFalse(explicit.warnings.orEmpty().any { it.startsWith("Limited") })
    }

    private fun gib(value: Double): Long = (value * 1024.0 * 1024.0 * 1024.0).toLong()

    private fun writeModule(root: File, name: String, buildScript: String?, sourceRoot: String) {
        val dir = root.resolve(name)
        dir.resolve(sourceRoot).mkdirs()
        dir.resolve("$sourceRoot/Lib.kt").writeText("fun f(x: Int): Boolean = x > 0\n")
        if (buildScript != null) dir.resolve("build.gradle.kts").writeText("$buildScript\n")
    }

    private fun compileKotlin(sources: List<File>, outDir: File, vararg extraArgs: String): Pair<ExitCode, String> {
        val buffer = ByteArrayOutputStream()
        val args = listOf("-no-stdlib", "-no-reflect", "-classpath", System.getProperty("java.class.path"), "-d", outDir.path) +
            extraArgs + sources.map { it.path }
        val exit = PrintStream(buffer).use { K2JVMCompiler().exec(it, *args.toTypedArray()) }
        return exit to buffer.toString()
    }
}
