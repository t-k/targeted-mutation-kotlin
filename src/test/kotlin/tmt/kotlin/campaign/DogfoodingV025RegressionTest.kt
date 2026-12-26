package tmt.kotlin.campaign

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.MutationProfile
import java.io.File
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Regression tests for v0.2.5 cross-language dogfooding feedback:
 * - Go v0.8.1 New 14: Inventory drift hint for run-specific test names (UUID / hex / numeric ID)
 * - npm 0.10.5 New 14: Real-process SIGTERM partial JSON flush (stdout and --out) without 0-byte output
 * - npm 0.10.5 New 16: Immediate per-trial checkpoint persistence (including probe UNREACHED)
 */
class DogfoodingV025RegressionTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `inventory drift hint detects UUID, long hex, and numeric timestamp tokens without false positives`() {
        val uuidDrift = CampaignEngine.formatInventoryDriftDetail(
            baselineInventory = setOf(
                "com.example.PasskeyRoutesTest.DELETE /v1/console/passkeys/6059dae8-1111-4222-8333-444455556666",
            ),
            actualInventory = setOf(
                "com.example.PasskeyRoutesTest.DELETE /v1/console/passkeys/778899aa-bbbb-4ccc-9ddd-eeeeffff0000",
            ),
        )
        assertTrue(uuidDrift.contains("missing 1:"), uuidDrift)
        assertTrue(uuidDrift.contains("extra 1:"), uuidDrift)
        assertTrue(uuidDrift.contains("hint: test names appear to contain run-specific values (UUID)"), uuidDrift)

        val hexDrift = CampaignEngine.formatInventoryDriftDetail(
            baselineInventory = setOf("com.example.HashTest.check[digest=dead1234beef5678]"),
            actualInventory = setOf("com.example.HashTest.check[digest=9876fedc5432ba10]"),
        )
        assertTrue(hexDrift.contains("run-specific values (hex token)"), hexDrift)

        val tsDrift = CampaignEngine.formatInventoryDriftDetail(
            baselineInventory = setOf("com.example.ClockTest.run[epoch=1732920001000]"),
            actualInventory = setOf("com.example.ClockTest.run[epoch=1732920009999]"),
        )
        assertTrue(tsDrift.contains("run-specific values (numeric ID/timestamp)"), tsDrift)

        // Shared fixed UUID with only timestamp changing must report only numeric ID/timestamp (not UUID)
        val sharedUuidDrift = CampaignEngine.detectRunSpecificTestNameHint(
            missing = listOf("com.example.MixedTest.run[tenant=6059dae8-1111-4222-8333-444455556666,ts=1732920001000]"),
            extra = listOf("com.example.MixedTest.run[tenant=6059dae8-1111-4222-8333-444455556666,ts=1732920009999]"),
        )
        assertNotNull(sharedUuidDrift)
        assertTrue(sharedUuidDrift!!.contains("numeric ID/timestamp"), sharedUuidDrift)
        assertFalse(sharedUuidDrift.contains("UUID"), "Unchanged shared UUID should not be blamed: $sharedUuidDrift")

        // Multiple test cases with different fixed UUIDs where only timestamps change must not blame UUID
        val multiFixedUuidDrift = CampaignEngine.detectRunSpecificTestNameHint(
            missing = listOf(
                "com.example.MixedTest.run[tenant=6059dae8-1111-4222-8333-444455556666,ts=1732920001000]",
                "com.example.MixedTest.run[tenant=778899aa-bbbb-4ccc-9ddd-eeeeffff0000,ts=1732920002000]",
            ),
            extra = listOf(
                "com.example.MixedTest.run[tenant=6059dae8-1111-4222-8333-444455556666,ts=1732920009000]",
                "com.example.MixedTest.run[tenant=778899aa-bbbb-4ccc-9ddd-eeeeffff0000,ts=1732920009999]",
            ),
        )
        assertNotNull(multiFixedUuidDrift)
        assertTrue(multiFixedUuidDrift!!.contains("numeric ID/timestamp"), multiFixedUuidDrift)
        assertFalse(multiFixedUuidDrift.contains("UUID"), "Multiple unchanged fixed UUIDs must not be cross-compared: $multiFixedUuidDrift")

        // Plain alpha words or short counters must not trigger false-positive hints
        val noHint = CampaignEngine.detectRunSpecificTestNameHint(
            missing = listOf("com.example.Test.case1", "com.example.Test.deadbeef"),
            extra = listOf("com.example.Test.case2", "com.example.Test.cafebabe"),
        )
        assertNull(noHint, "Expected no hint for short counters / alpha-only words")
    }

    @Test
    fun `ActiveResourceRegistry rejects and terminates processes launched after shutdown begins`() {
        tmt.kotlin.runner.ActiveResourceRegistry.markShuttingDown()
        val sleeper = ProcessBuilder("sleep", "30").start()
        try {
            var rejected = false
            try {
                tmt.kotlin.runner.ActiveResourceRegistry.registerProcess(sleeper)
            } catch (_: IllegalStateException) {
                rejected = true
            }
            assertTrue(rejected, "registerProcess must reject launches after shutdown begins")
            sleeper.waitFor(2, TimeUnit.SECONDS)
            assertFalse(sleeper.isAlive, "Rejected process must be immediately terminated")
        } finally {
            sleeper.destroyForcibly()
            tmt.kotlin.runner.ActiveResourceRegistry.resetForTesting()
        }
    }

    @Test
    fun `missing observation TSV does not cache false UNREACHED verdicts in checkpoint`(@TempDir tmp: Path) {
        val root = tmp.resolve("cp-missing-obs").toFile().apply { mkdirs() }
        File(root, "settings.gradle.kts").writeText("""rootProject.name = "cp-missing-obs"""")
        File(root, "build.gradle.kts").writeText("// fake build")
        val srcFile = File(root, "src/main/kotlin/demo/Calc.kt").apply { parentFile.mkdirs() }
        srcFile.writeText(
            """
            package demo

            fun check(x: Int): Boolean = x > 0
            """.trimIndent(),
        )
        val gradlew = File(root, "gradlew")
        gradlew.writeText(
            """
            #!/usr/bin/env bash
            set -euo pipefail
            mkdir -p build/test-results/test
            cat <<'XML' > build/test-results/test/TEST-demo.CalcTest.xml
            <testsuite name="demo.CalcTest" tests="1" failures="0" errors="0" skipped="0">
              <testcase classname="demo.CalcTest" name="testCheck" time="0.01"/>
            </testsuite>
            XML
            exit 0
            """.trimIndent(),
        )
        gradlew.setExecutable(true)

        val cpFile = tmp.resolve("missing-obs.jsonl").toFile()
        val report = CampaignEngine().run(
            CampaignOptions(
                rootDir = root,
                profile = MutationProfile.TARGETED,
                checkpointFile = cpFile,
                usePersistentWorkers = false,
                useWarmWorkspace = false,
                jobs = 1,
            ),
        )
        assertTrue(report.findings.isNotEmpty())
        assertTrue(report.findings.all { it.status == FindingStatus.INCOMPLETE })
        val persisted = CheckpointJournal(cpFile).loadCompleted()
        assertTrue(
            persisted.isEmpty(),
            "False UNREACHED from missing observation TSV must not be persisted to checkpoint",
        )
    }

    @Test
    fun `partially corrupted observation TSV marks integrity incomplete so false UNREACHED is not cached`(@TempDir tmp: Path) {
        val obsDir = tmp.resolve("obs-corrupt").toFile().apply { mkdirs() }
        File(obsDir, "obs.tsv").writeText(
            "1\t1\t4\t0\t5\t\t5\t5\t\t\tfalse\tfalse\tdemo.CalcTest.testReached\t0\tdemo.CalcTest\n" +
                "2\tTRUNCATED_LINE\n",
        )
        val (obs, complete) = tmt.kotlin.runner.GradleTestRunner.parseObservationsDirWithIntegrity(obsDir)
        assertTrue(obs.containsKey(1), "Valid row should still be parsed")
        assertFalse(complete, "Corrupted/truncated row must mark observation integrity incomplete")
    }

    @Test
    fun `real JVM process receiving SIGTERM flushes valid interrupted JSON to stdout and cleans up child process`(@TempDir tmp: Path) {
        val projectDir = createFakeSlowGradleProject(tmp.resolve("proj-stdout").toFile())
        val startedMarker = File(projectDir, "gradle-started.marker")
        val childPidFile = File(projectDir, "child.pid")
        val stdoutFile = tmp.resolve("out.json").toFile()
        val stderrFile = tmp.resolve("err.log").toFile()

        val javaBin = File(System.getProperty("java.home"), "bin/java").absolutePath
        val classpath = System.getProperty("java.class.path")

        val proc = ProcessBuilder(
            javaBin,
            "-cp",
            classpath,
            "tmt.kotlin.cli.MainKt",
            "analyze",
            "--root",
            projectDir.absolutePath,
            "--format",
            "json",
            "--no-build-cache",
        )
            .redirectOutput(stdoutFile)
            .redirectError(stderrFile)
            .start()

        try {
            waitForFile(startedMarker, timeoutMs = 15_000L)
            // Give the fake gradlew a brief moment to record its child sleep PID
            waitForFile(childPidFile, timeoutMs = 5_000L)
            val childPid = childPidFile.readText().trim().toLongOrNull()

            // Send SIGTERM to the running CLI JVM process
            proc.destroy()
            val exited = proc.waitFor(15, TimeUnit.SECONDS)
            assertTrue(exited, "CLI process should exit promptly after SIGTERM")

            val outText = stdoutFile.readText().trim()
            assertTrue(outText.isNotEmpty(), "SIGTERM must not leave 0-byte stdout JSON; stderr=${stderrFile.readText()}")
            val parsed = json.parseToJsonElement(outText).jsonObject
            assertEquals("true", parsed["interrupted"]?.jsonPrimitive?.content, "Expected interrupted=true in JSON: $outText")
            assertEquals("incomplete", parsed["evaluation"]?.jsonPrimitive?.content, "Expected evaluation=incomplete in JSON: $outText")
            assertEquals("3", parsed["exitCode"]?.jsonPrimitive?.content, "Expected exitCode=3 in JSON: $outText")
            assertTrue(
                stderrFile.readText().contains("Received termination signal, flushed partial results."),
                "Expected stderr flush notice, got: ${stderrFile.readText()}",
            )

            if (childPid != null) {
                val childHandle = ProcessHandle.of(childPid).orElse(null)
                assertFalse(childHandle?.isAlive == true, "Child process (pid=$childPid) should have been terminated on SIGTERM")
            }
        } finally {
            if (proc.isAlive) proc.destroyForcibly()
        }
    }

    @Test
    fun `real JVM process receiving SIGTERM flushes valid interrupted JSON to --out file`(@TempDir tmp: Path) {
        val projectDir = createFakeSlowGradleProject(tmp.resolve("proj-out-file").toFile())
        val startedMarker = File(projectDir, "gradle-started.marker")
        val reportFile = tmp.resolve("report.json").toFile()
        val stderrFile = tmp.resolve("err.log").toFile()

        val javaBin = File(System.getProperty("java.home"), "bin/java").absolutePath
        val classpath = System.getProperty("java.class.path")

        val proc = ProcessBuilder(
            javaBin,
            "-cp",
            classpath,
            "tmt.kotlin.cli.MainKt",
            "analyze",
            "--root",
            projectDir.absolutePath,
            "--format",
            "json",
            "--out",
            reportFile.absolutePath,
            "--no-build-cache",
        )
            .redirectError(stderrFile)
            .start()

        try {
            waitForFile(startedMarker, timeoutMs = 15_000L)
            proc.destroy()
            assertTrue(proc.waitFor(15, TimeUnit.SECONDS), "CLI process should exit promptly after SIGTERM")

            assertTrue(reportFile.isFile && reportFile.length() > 0L, "--out file must not be missing or 0-byte")
            val parsed = json.parseToJsonElement(reportFile.readText()).jsonObject
            assertEquals("true", parsed["interrupted"]?.jsonPrimitive?.content)
            assertEquals("incomplete", parsed["evaluation"]?.jsonPrimitive?.content)
            assertEquals("3", parsed["exitCode"]?.jsonPrimitive?.content)
        } finally {
            if (proc.isAlive) proc.destroyForcibly()
        }
    }

    @Test
    fun `checkpoint persists each trial immediately before campaign completion including probe UNREACHED`(@TempDir tmp: Path) {
        val root = tmp.resolve("cp-immediate").toFile().apply { mkdirs() }
        File(root, "settings.gradle.kts").writeText("""rootProject.name = "cp-immediate"""")
        File(root, "build.gradle.kts").writeText("// fake build")
        val srcFile = File(root, "src/main/kotlin/demo/Calc.kt").apply { parentFile.mkdirs() }
        srcFile.writeText(
            """
            package demo

            fun reached(x: Int): Boolean = x > 0
            fun unreached(y: Int): Boolean = y > 10
            """.trimIndent(),
        )
        val testFile = File(root, "src/test/kotlin/demo/CalcTest.kt").apply { parentFile.mkdirs() }
        testFile.writeText(
            """
            package demo

            class CalcTest {
                fun testReached() { assert(reached(5)) }
            }
            """.trimIndent(),
        )

        // Fake gradlew that records baseline observation for site 0 only (leaving site 1 UNREACHED)
        // and exits 0 cleanly for source/probe runs.
        val gradlew = File(root, "gradlew")
        gradlew.writeText(
            """
            #!/usr/bin/env bash
            set -euo pipefail
            mkdir -p build/test-results/test
            cat <<'XML' > build/test-results/test/TEST-demo.CalcTest.xml
            <testsuite name="demo.CalcTest" tests="1" failures="0" errors="0" skipped="0">
              <testcase classname="demo.CalcTest" name="testReached" time="0.01"/>
            </testsuite>
            XML
            if [ "${'$'}{TMT_KOTLIN_MODE:-}" = "trace" ] && [ -n "${'$'}{TMT_KOTLIN_OBS_DIR:-}" ]; then
              mkdir -p "${'$'}TMT_KOTLIN_OBS_DIR"
              printf "1\t1\t4\t0\t5\t\t5\t5\t\t\tfalse\tfalse\tdemo.CalcTest.testReached\t0\tdemo.CalcTest\n" > "${'$'}TMT_KOTLIN_OBS_DIR/obs.tsv"
            fi
            exit 0
            """.trimIndent(),
        )
        gradlew.setExecutable(true)

        val cpFile = tmp.resolve("progress.jsonl").toFile()
        var linesObservedDuringRun = 0

        val engine = CampaignEngine()
        val report = engine.run(
            CampaignOptions(
                rootDir = root,
                profile = MutationProfile.TARGETED,
                checkpointFile = cpFile,
                usePersistentWorkers = false,
                useWarmWorkspace = false,
                jobs = 1,
                progressCallback = { msg ->
                    if (msg.startsWith("Wave 1 [1/") && cpFile.isFile) {
                        linesObservedDuringRun = cpFile.readLines().count { it.isNotBlank() && !it.startsWith("#") }
                    }
                },
            ),
        )

        assertTrue(report.findings.size >= 2, "Expected at least 2 findings (reached + unreached)")
        assertTrue(
            linesObservedDuringRun >= 1,
            "Checkpoint must contain persisted verdict(s) immediately after trial 1 before campaign finishes (observed=$linesObservedDuringRun)",
        )

        val persisted = CheckpointJournal(cpFile).loadCompleted()
        assertEquals(
            report.findings.size,
            persisted.size,
            "All completed verdicts including probe UNREACHED must be persisted in checkpoint",
        )
        assertTrue(
            persisted.values.any { it.status == FindingStatus.UNREACHED },
            "Expected probe UNREACHED verdict to be persisted in checkpoint",
        )
    }

    private fun createFakeSlowGradleProject(root: File): File {
        root.mkdirs()
        File(root, "settings.gradle.kts").writeText("""rootProject.name = "sigterm-demo"""")
        File(root, "build.gradle.kts").writeText("// fake build")
        val srcFile = File(root, "src/main/kotlin/demo/Math.kt").apply { parentFile.mkdirs() }
        srcFile.writeText(
            """
            package demo
            fun isPositive(x: Int): Boolean = x > 0
            """.trimIndent(),
        )
        val startedMarker = File(root, "gradle-started.marker").absolutePath
        val childPidFile = File(root, "child.pid").absolutePath
        val gradlew = File(root, "gradlew")
        gradlew.writeText(
            """
            #!/usr/bin/env bash
            set -euo pipefail
            touch "$startedMarker"
            sleep 30 &
            CHILD_PID=$!
            echo "${'$'}CHILD_PID" > "$childPidFile"
            wait "${'$'}CHILD_PID"
            """.trimIndent(),
        )
        gradlew.setExecutable(true)
        return root
    }

    private fun waitForFile(file: File, timeoutMs: Long) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (file.isFile && (file.name.endsWith(".marker") || file.length() > 0L)) return
            Thread.sleep(50L)
        }
        error("Timed out waiting for file: ${file.absolutePath}")
    }
}
