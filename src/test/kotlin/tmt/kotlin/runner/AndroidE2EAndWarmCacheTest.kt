package tmt.kotlin.runner

import org.jetbrains.kotlin.com.intellij.psi.PsiErrorElement
import org.jetbrains.kotlin.psi.KtTreeVisitorVoid
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.ast.KotlinPsiParser
import tmt.kotlin.ast.ProbeInstrumenter
import java.io.File

class AndroidE2EAndWarmCacheTest {
    @Test
    fun `generated Android RunListener and runtime without worker parse cleanly`() {
        val listener = ProbeInstrumenter.generateAndroidRunListenerSource()
        assertNoSyntaxErrors("__TmtAndroidRunListener__.kt", listener)
        assertTrue(listener.contains("sendStatus"))
        assertTrue(listener.contains("tmt_done"))

        val rtNoWorker = ProbeInstrumenter.generateRuntimeSource(includeWorker = false)
        assertNoSyntaxErrors("__TmtKotlinRuntime__.kt", rtNoWorker)
        assertFalse(rtNoWorker.contains("__TmtKotlinWorker__"))
        assertTrue(rtNoWorker.contains("InstrumentationRegistry"))
    }

    @Test
    fun `am instrument command encodes mutant spec safely in Base64URL and parses status output`() {
        val cfg = AndroidE2EConfig(
            applicationId = "com.example.shop",
            testApplicationId = "com.example.shop.test",
            testRunner = "androidx.test.runner.AndroidJUnitRunner",
            appApk = null,
            testApk = File("/tmp/test.apk"),
        )
        val cmd = AndroidE2ERunner.buildInstrumentCommand(
            serial = "emulator-5554",
            config = cfg,
            mode = "replay",
            runId = "run123",
            siteId = 7,
            mutantSpec = "op:>=",
            testClassFilter = "com.example.shop.CheckoutE2ETest",
        )
        assertTrue(cmd.contains("emulator-5554"))
        assertTrue(cmd.contains("tmt_runtime.__TmtAndroidRunListener__"))
        assertTrue(cmd.contains("tmt_mutant_b64"))
        assertFalse(cmd.any { it.contains(">=") }, "Shell metacharacters must be Base64URL encoded")

        // Successful replay with infected=true
        val rawPass = """
            INSTRUMENTATION_STATUS: tmt_done=true
            INSTRUMENTATION_STATUS: tmt_mode=replay
            INSTRUMENTATION_STATUS: tmt_activated=true
            INSTRUMENTATION_STATUS: tmt_infected=true
            INSTRUMENTATION_STATUS: tmt_flipped=com.example.shop.CheckoutE2ETest.testBuy
            OK (1 test)
        """.trimIndent()
        val parsed = AndroidE2ERunner.parseInstrumentOutput(0, false, rawPass)
        assertTrue(parsed.doneMarkerSeen)
        assertTrue(parsed.passed)
        assertFalse(parsed.failed)
        assertTrue(parsed.activated)
        assertTrue(parsed.infected)
        assertEquals(listOf("com.example.shop.CheckoutE2ETest.testBuy"), parsed.flippedTests)

        // Missing completion marker (e.g., SIGKILL / adb disconnect) must be detected!
        val rawTruncated = "INSTRUMENTATION_STATUS: stream=."
        val truncated = AndroidE2ERunner.parseInstrumentOutput(0, false, rawTruncated)
        assertFalse(truncated.doneMarkerSeen)

        // Chunked trace fallback
        val rawChunked = """
            INSTRUMENTATION_STATUS: tmt_chunk_0=1	2	3	3	0	-1	10	10			false	false	Test.a	0	Test
            INSTRUMENTATION_STATUS: tmt_done=true
            INSTRUMENTATION_STATUS: tmt_mode=trace
            OK (1 test)
        """.trimIndent()
        val chunked = AndroidE2ERunner.parseInstrumentOutput(0, false, rawChunked)
        assertTrue(chunked.doneMarkerSeen)
        assertNotNull(chunked.inlineObsTsv)
        assertTrue(chunked.inlineObsTsv!!.startsWith("1\t2\t3"))
    }

    @Test
    fun `pure JVM submodule is not misclassified as Android when shared libs versions toml declares AGP`(
        @TempDir tmp: File,
    ) {
        File(tmp, "settings.gradle.kts").writeText("""include(":app", ":core")""")
        File(tmp, "gradle/libs.versions.toml").apply {
            parentFile.mkdirs()
            writeText("""[plugins]\nandroid-application = { id = "com.android.application", version = "8.11.1" }""")
        }
        File(tmp, "app/build.gradle.kts").apply {
            parentFile.mkdirs()
            writeText("""plugins { alias(libs.plugins.android.application) }""")
        }
        File(tmp, "core/build.gradle.kts").apply {
            parentFile.mkdirs()
            writeText("""plugins { kotlin("jvm") }""")
        }
        File(tmp, "core/src/main/kotlin/Core.kt").apply {
            parentFile.mkdirs()
            writeText("fun ok(x: Int) = x >= 1")
        }

        val core = ProjectDiscovery.discover(tmp, modulePath = ":core")
        assertEquals(ProjectKind.JVM_GRADLE, core.kind)
        assertEquals(":core:test", core.defaultTestTask)
    }

    @Test
    fun `warm shadow workspace preserves build artifacts when build scripts match and resets on change`(
        @TempDir tmp: File,
    ) {
        File(tmp, "build.gradle.kts").writeText("""plugins { kotlin("jvm") }""")
        File(tmp, "src/main/kotlin/A.kt").apply {
            parentFile.mkdirs()
            writeText("fun a(x: Int) = x >= 1")
        }

        val markerFile: File
        WorkspaceSnapshot.acquireWarm(tmp).use { snap ->
            val buildDir = File(snap.snapshotDir, "build").apply { mkdirs() }
            markerFile = File(buildDir, "warm-cache.marker").apply { writeText("cached") }
        }

        // Second acquire with unchanged build scripts must preserve build/
        WorkspaceSnapshot.acquireWarm(tmp).use { snap ->
            assertTrue(File(snap.snapshotDir, "build/warm-cache.marker").isFile)
        }

        // Modifying build.gradle.kts must invalidate build/
        File(tmp, "build.gradle.kts").writeText("""plugins { kotlin("jvm") } // updated""")
        WorkspaceSnapshot.acquireWarm(tmp).use { snap ->
            assertFalse(File(snap.snapshotDir, "build/warm-cache.marker").exists())
        }
    }

    private fun assertNoSyntaxErrors(name: String, code: String) {
        val ktFile = KotlinPsiParser.parse(name, code)
        val errors = mutableListOf<String>()
        ktFile.accept(object : KtTreeVisitorVoid() {
            override fun visitErrorElement(element: PsiErrorElement) {
                errors.add(element.errorDescription)
            }
        })
        assertTrue(errors.isEmpty(), "Syntax errors in $name: $errors")
    }
}
