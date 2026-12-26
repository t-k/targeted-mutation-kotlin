package tmt.kotlin.integration

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.campaign.CampaignEngine
import tmt.kotlin.campaign.CampaignOptions
import tmt.kotlin.model.CampaignReport
import tmt.kotlin.model.FindingStatus
import java.io.File

/**
 * Runs whole campaigns against the project shapes that disabled the fast path in v0.3.8 dogfooding.
 * Every fixture combines JUnit 4, `explicitApi()`, and `org.gradle.configuration-cache=true`.
 *
 * Each fixture test appends the JVM kind that executed it to a log, so the tests prove that the persistent worker
 * ran the baseline and all replays: Gradle's own test JVM sets `org.gradle.test.worker`, the TMT worker does not.
 */
class DogfoodingV039GradleTest {
    @Test
    fun `JUnit 4 worker runs nested tests and skips helpers in a class-prefixed package`(@TempDir tmp: File) {
        val root = createProject(
            tmp,
            """
            plugins { kotlin("jvm") version "2.0.21" }
            repositories { mavenCentral() }
            dependencies { testImplementation("junit:junit:4.13.2") }
            kotlin { explicitApi() }
            """,
        )
        root.write("src/main/kotlin/demo/classpath/Rules.kt", "package demo.classpath\npublic fun isAdult(age: Int): Boolean = age >= 18\npublic fun isLong(size: Int): Boolean = size >= 10\n")
        root.write(
            "src/test/kotlin/demo/classpath/RulesTest.kt",
            """
            package demo.classpath
            import org.junit.Assert.assertFalse
            import org.junit.Assert.assertTrue
            import org.junit.Test
            import org.junit.experimental.runners.Enclosed
            import org.junit.runner.RunWith

            ${logHelper(tmp)}
            abstract class BaseTest { @Test fun inherited() { logJvm("inherited") } }
            enum class Fixture { ONE }
            class Helper(val name: String)
            class LegacyTest : junit.framework.TestCase() { fun testLegacy() { logJvm("legacy") } }
            class RulesTest {
                class Adult {
                    @Test fun boundary() { logJvm("boundary"); assertTrue(isAdult(18)); assertFalse(isAdult(17)) }
                }
                class Derived : BaseTest()
                class `404` { @Test fun numeric() { logJvm("numeric") } }
                class `given a, when b` { @Test fun comma() { logJvm("comma") } }
                class DefaultImpls { @Test fun generatedName() { logJvm("generated") } }
                interface Shared { @Test fun shared() { logJvm("shared") } }
                class Sharing : Shared
                class Numbered { val hidden = object : Runnable { @Test override fun run() { error("not a test") } } }
                inner class NotATest(val n: Int)
                companion object { const val X = 1 }
            }
            @RunWith(Enclosed::class)
            class EnclosedTest {
                class Size {
                    @Test fun boundary() { logJvm("enclosed"); assertTrue(isLong(10)); assertFalse(isLong(9)) }
                }
            }
            """,
        )

        val report = CampaignEngine().run(CampaignOptions(rootDir = root))

        assertAllKilledInWorker(report, tmp, expectedFiles = setOf("src/main/kotlin/demo/classpath/Rules.kt"))
        // The baseline trace owns the first JVM and must execute each test exactly once.
        val traceJvm = executionLog(tmp).first().jvm
        assertEquals(
            listOf("boundary", "comma", "enclosed", "generated", "inherited", "legacy", "numeric", "shared"),
            executionLog(tmp).filter { it.jvm == traceJvm }.map { it.test }.sorted(),
        )
    }

    @Test
    fun `single KMP module with commonMain and jvmMain keeps the worker pool`(@TempDir tmp: File) {
        val root = createProject(
            tmp,
            """
            plugins { alias(libs.plugins.multi) }
            repositories { mavenCentral() }
            kotlin {
                explicitApi()
                jvm()
                sourceSets { commonTest { dependencies { implementation(kotlin("test")) } } }
            }
            """,
        )
        root.write("gradle/libs.versions.toml", "[plugins]\nmulti = { id = \"org.jetbrains.kotlin.multiplatform\", version = \"2.0.21\" }\n")
        root.write("src/commonMain/kotlin/demo/Common.kt", "package demo\npublic fun isLong(size: Int): Boolean = size >= 10\n")
        root.write("src/jvmMain/kotlin/demo/Platform.kt", "package demo\npublic fun isHot(celsius: Int): Boolean = celsius >= 30\n")
        root.write(
            "src/jvmTest/kotlin/demo/PlatformTest.kt",
            """
            package demo
            import kotlin.test.Test
            import kotlin.test.assertFalse
            import kotlin.test.assertTrue

            ${logHelper(tmp)}
            class PlatformTest {
                class Common { @Test fun size() { logJvm("size"); assertTrue(isLong(10)); assertFalse(isLong(9)) } }
                class Jvm { @Test fun heat() { logJvm("heat"); assertTrue(isHot(30)); assertFalse(isHot(29)) } }
            }
            """,
        )

        val report = CampaignEngine().run(CampaignOptions(rootDir = root))

        assertAllKilledInWorker(
            report,
            tmp,
            expectedFiles = setOf("src/commonMain/kotlin/demo/Common.kt", "src/jvmMain/kotlin/demo/Platform.kt"),
        )
    }

    @Test
    fun `mixed build refuses a root run and analyzes a selected module or task`(@TempDir tmp: File) {
        val root = createProject(
            tmp,
            """
            plugins {
                kotlin("jvm") version "2.0.21" apply false
                kotlin("multiplatform") version "2.0.21" apply false
            }
            subprojects { repositories { mavenCentral() } }
            """,
        )
        root.write("settings.gradle.kts", "rootProject.name = \"fixture\"\ninclude(\":server\", \":shared\")\n")
        root.write("server/build.gradle.kts", "plugins { kotlin(\"jvm\") }\ndependencies { testImplementation(\"junit:junit:4.13.2\") }\n")
        root.write("shared/build.gradle.kts", "plugins { kotlin(\"multiplatform\") }\nkotlin {\njvm()\nsourceSets { commonTest { dependencies { implementation(kotlin(\"test\")) } } }\n}\n")
        root.write("server/src/main/kotlin/demo/Server.kt", "package demo\nfun isLong(size: Int): Boolean = size >= 10\n")
        root.write("shared/src/commonMain/kotlin/demo/Shared.kt", "package demo\nfun isHot(celsius: Int): Boolean = celsius >= 30\n")
        root.write(
            "server/src/test/kotlin/demo/ServerTest.kt",
            """
            package demo
            ${logHelper(tmp)}
            class ServerTest {
                @org.junit.Test fun size() { logJvm("size"); org.junit.Assert.assertTrue(isLong(10)); org.junit.Assert.assertFalse(isLong(9)) }
            }
            """,
        )
        root.write(
            "shared/src/jvmTest/kotlin/demo/SharedTest.kt",
            """
            package demo
            ${logHelper(tmp)}
            class SharedTest {
                @kotlin.test.Test fun heat() { logJvm("heat"); kotlin.test.assertTrue(isHot(30)); kotlin.test.assertFalse(isHot(29)) }
            }
            """,
        )
        val options = CampaignOptions(rootDir = root)

        val refusal = assertThrows(IllegalArgumentException::class.java) { CampaignEngine().run(options) }
        assertTrue(refusal.message!!.contains("JVM: :server; KMP: :shared"), refusal.message)
        assertFalse(tmp.resolve("executions.log").exists(), "No test may run on a mixed root")

        val server = CampaignEngine().run(options.copy(modulePath = ":server"))
        assertAllKilledInWorker(server, tmp, expectedFiles = setOf("server/src/main/kotlin/demo/Server.kt"))

        val shared = CampaignEngine().run(options.copy(gradleTask = ":shared:jvmTest", includeGlobs = listOf("shared")))
        assertAllKilledInWorker(shared, tmp, expectedFiles = setOf("shared/src/commonMain/kotlin/demo/Shared.kt"))
        assertEquals(setOf("size", "heat"), executionLog(tmp).map { it.test }.toSet())
    }

    @Test
    fun `JUnit 4 worker runs classes that only declare a static suite method`(@TempDir tmp: File) {
        val root = createProject(
            tmp,
            """
            plugins { kotlin("jvm") version "2.0.21" }
            repositories { mavenCentral() }
            dependencies { testImplementation("junit:junit:4.13.2") }
            """,
        )
        root.write("src/main/kotlin/demo/Rules.kt", "package demo\nfun isAdult(age: Int): Boolean = age >= 18\n")
        root.write(
            "src/test/kotlin/demo/AllTests.kt",
            """
            package demo
            import junit.framework.Test
            import junit.framework.TestCase
            import junit.framework.TestSuite

            ${logHelper(tmp)}
            fun check(name: String): TestCase = object : TestCase(name) {
                override fun runTest() { logJvm(name); assertTrue(isAdult(18)); assertFalse(isAdult(17)) }
            }
            class AllTests { companion object { @JvmStatic fun suite(): Test = TestSuite().apply { addTest(check("general")) } } }
            object NarrowSuite { @JvmStatic fun suite(): TestSuite = TestSuite().apply { addTest(check("narrow")) } }
            class InstanceSuite { fun suite(): Test = check("instance") }
            class ParameterSuite { companion object { @JvmStatic fun suite(name: String): Test = check(name) } }
            class OtherSuite { companion object { @JvmStatic fun suite(): String = "not a test" } }
            """,
        )

        val report = CampaignEngine().run(CampaignOptions(rootDir = root))

        assertAllKilledInWorker(report, tmp, expectedFiles = setOf("src/main/kotlin/demo/Rules.kt"))
        val traceJvm = executionLog(tmp).first().jvm
        assertEquals(listOf("general", "narrow"), executionLog(tmp).filter { it.jvm == traceJvm }.map { it.test }.sorted())
    }

    @Test
    fun `root run uses workers for supported tasks and falls back for filtered tasks`(@TempDir tmp: File) {
        val root = createJvmModules(tmp, "core", "integration", "tools")
        root.write("core/src/main/kotlin/demo/Rules.kt", "package demo\nfun isAdult(age: Int): Boolean = age >= 18\n")
        root.write("core/src/test/kotlin/demo/CoreTest.kt", "package demo\n${logHelper(tmp)}\nclass CoreTest { @org.junit.Test fun smoke() { logJvm(\"smoke\"); isAdult(18) } }\n")
        // Only this module kills the mutants. Its filter also stops it from exporting anything.
        root.resolve("integration/build.gradle.kts").appendText("dependencies { testImplementation(project(\":core\")) }\ntasks.test { filter { includeTestsMatching(\"*Test\") } }\n")
        root.write(
            "integration/src/test/kotlin/it/BoundaryTest.kt",
            """
            package it
            ${logHelper(tmp)}
            class BoundaryTest {
                @org.junit.Test fun boundary() { logJvm("boundary"); org.junit.Assert.assertTrue(demo.isAdult(18)); org.junit.Assert.assertFalse(demo.isAdult(17)) }
            }
            """,
        )

        for (parallel in listOf(false, true)) {
            root.write("gradle.properties", "org.gradle.configuration-cache=true\norg.gradle.parallel=$parallel\n")
            // Also with both modules exporting, where the files used to describe the module that finished last.
            if (parallel) root.resolve("integration/build.gradle.kts").run { writeText(readText().substringBefore("tasks.test")) }
            tmp.resolve("executions.log").delete()

            val report = CampaignEngine().run(CampaignOptions(rootDir = root))

            report.counts.verifyIdentities()
            assertEquals(setOf(FindingStatus.KILLED), report.findings.map { it.status }.toSet(), "${report.findings}")
            assertEquals(setOf(if (parallel) "worker" else "gradle"), executionLog(tmp).map { it.jvmKind }.toSet())
            assertEquals(parallel, report.workerPoolStats!!.used)
            assertEquals(setOf("smoke", "boundary"), executionLog(tmp).map { it.test }.toSet())
            if (!parallel) assertTrue(
                report.warnings.orEmpty().any { it.contains("worker pool not used (multiple Gradle test modules exported (:core, :integration)") },
                "${report.warnings}",
            )
        }
    }

    @Test
    fun `modules without tests do not cost a root run its worker pool`(@TempDir tmp: File) {
        val root = createJvmModules(tmp, "alpha", "core", "zeta")
        for (name in listOf("alpha", "zeta")) root.write("$name/src/main/kotlin/$name/Marker.kt", "package $name\ninterface Marker\n")
        root.write("core/src/main/kotlin/demo/Rules.kt", "package demo\nfun isAdult(age: Int): Boolean = age >= 18\n")
        root.write(
            "core/src/test/kotlin/demo/CoreTest.kt",
            """
            package demo
            ${logHelper(tmp)}
            class CoreTest {
                @org.junit.Test fun boundary() { logJvm("boundary"); org.junit.Assert.assertTrue(isAdult(18)); org.junit.Assert.assertFalse(isAdult(17)) }
            }
            """,
        )

        val report = CampaignEngine().run(CampaignOptions(rootDir = root))

        assertAllKilledInWorker(report, tmp, expectedFiles = setOf("core/src/main/kotlin/demo/Rules.kt"))
    }

    private fun createJvmModules(tmp: File, vararg names: String): File {
        val root = createProject(tmp, "plugins { kotlin(\"jvm\") version \"2.0.21\" apply false }\nsubprojects { repositories { mavenCentral() } }\n")
        root.write("settings.gradle.kts", "rootProject.name = \"fixture\"\ninclude(${names.joinToString(", ") { "\":$it\"" }})\n")
        for (name in names) {
            root.write("$name/build.gradle.kts", "plugins { kotlin(\"jvm\") }\ndependencies { testImplementation(\"junit:junit:4.13.2\") }\n")
        }
        return root
    }

    private fun assertAllKilledInWorker(report: CampaignReport, tmp: File, expectedFiles: Set<String>) {
        report.counts.verifyIdentities()
        assertEquals(expectedFiles, report.findings.map { it.file }.toSet())
        assertEquals(setOf(FindingStatus.KILLED), report.findings.map { it.status }.toSet(), "${report.findings}")
        assertEquals(0, report.counts.sourceRuns, "Expected no probe-compile fallback: ${report.counts}")
        assertEquals(setOf("worker"), executionLog(tmp).map { it.jvmKind }.toSet(), "Expected every test to run in the persistent worker: ${executionLog(tmp)}")
    }

    private data class Execution(val test: String, val jvmKind: String, val jvm: String)

    private fun executionLog(tmp: File): List<Execution> =
        tmp.resolve("executions.log").also { assertTrue(it.isFile, "No fixture test was executed") }
            .readLines()
            .map { line -> line.split(' ').let { (test, jvmKind, jvm) -> Execution(test, jvmKind, jvm) } }

    private fun logHelper(tmp: File): String =
        """
            fun logJvm(test: String) {
                val kind = if (System.getProperty("org.gradle.test.worker") != null) "gradle" else "worker"
                java.io.File("${tmp.resolve("executions.log").path}").appendText(test + " " + kind + " " + ProcessHandle.current().pid() + "\n")
            }
        """.trim()

    private fun createProject(tmp: File, buildScript: String): File {
        val root = tmp.resolve("project").apply { mkdirs() }
        // Pin the wrapper so the fixture does not depend on a system-wide Gradle.
        val gradlew = root.resolve("gradlew")
        File("gradlew").copyTo(gradlew)
        gradlew.setExecutable(true)
        File("gradle/wrapper").copyRecursively(root.resolve("gradle/wrapper"))
        root.write("settings.gradle.kts", "rootProject.name = \"fixture\"\n")
        root.write("gradle.properties", "org.gradle.configuration-cache=true\n")
        root.write("build.gradle.kts", buildScript)
        return root
    }

    private fun File.write(path: String, content: String) {
        resolve(path).apply { parentFile.mkdirs() }.writeText(content.trimIndent() + "\n")
    }
}
