package tmt.kotlin.campaign

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.ast.MutationCatalog
import tmt.kotlin.cli.CliApp
import tmt.kotlin.cli.ConfigLoader
import tmt.kotlin.model.CampaignReport
import tmt.kotlin.model.EvidenceTag
import tmt.kotlin.model.Finding
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.MutationCandidate
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.model.SourceSpan
import tmt.kotlin.report.OutputFormat
import tmt.kotlin.report.Reporters
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Path

/**
 * Regression tests for v0.2.4 cross-language dogfooding feedback
 * (targeted-mutation-go v0.8.0 & targeted-mutation npm 0.10.4).
 */
class DogfoodingV024RegressionTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `formatInventoryDriftDetail surfaces missing and extra test names with bounded preview`() {
        val baseline = setOf("A.t1", "A.t2", "A.t3", "A.t4", "A.t5", "A.t6", "A.t7")
        val actual = setOf("A.t1", "A.extra1", "A.extra2")

        val detail = CampaignEngine.formatInventoryDriftDetail(baseline, actual, maxPreview = 3)
        assertTrue(detail.contains("3 vs 7"), detail)
        assertTrue(detail.contains("missing 6: A.t2, A.t3, A.t4 (+3 more)"), detail)
        assertTrue(detail.contains("extra 2: A.extra1, A.extra2"), detail)
    }

    @Test
    fun `baseline with 0 runnable tests (all skipped) emits baseline-failed JSON instead of 0 bytes`(@TempDir tmp: Path) {
        val isWin = System.getProperty("os.name").lowercase().contains("win")
        if (isWin) return

        val root = tmp.toFile()
        File(root, "settings.gradle.kts").writeText("rootProject.name = \"skipped-baseline\"\n")
        File(root, "build.gradle.kts").writeText("plugins { kotlin(\"jvm\") }\n")
        val src = File(root, "src/main/kotlin/demo/Calc.kt").apply { parentFile.mkdirs() }
        src.writeText("package demo\nfun isPositive(x: Int): Boolean = x > 0\n")

        // Fake gradlew that succeeds (exit 0) and writes a JUnit XML report with only skipped tests
        val gradlew = File(root, "gradlew")
        gradlew.writeText(
            """
            #!/bin/sh
            mkdir -p build/test-results/test
            cat > build/test-results/test/TEST-demo.CalcTest.xml << 'EOF'
            <?xml version="1.0" encoding="UTF-8"?>
            <testsuite name="demo.CalcTest" tests="2" skipped="2" failures="0" errors="0">
              <testcase name="testA" classname="demo.CalcTest"><skipped/></testcase>
              <testcase name="testB" classname="demo.CalcTest"><skipped/></testcase>
            </testsuite>
            EOF
            exit 0
            """.trimIndent() + "\n",
        )
        gradlew.setExecutable(true)

        val outFile = File(root, "baseline-skipped.json")
        val code = CliApp.run(
            arrayOf(
                "analyze",
                "--root", root.absolutePath,
                "--no-worker-pool",
                "--format", "json",
                "--out", outFile.absolutePath,
            ),
            out = PrintStream(ByteArrayOutputStream()),
            err = PrintStream(ByteArrayOutputStream()),
        )

        assertEquals(1, code)
        assertTrue(outFile.isFile && outFile.length() > 0, "JSON output must not be 0 bytes when all baseline tests are skipped")
        val report = json.decodeFromString<CampaignReport>(outFile.readText())
        assertEquals("baseline-failed", report.evaluation)
        assertEquals(1, report.exitCode)
        assertEquals(0, report.baselineFailure?.executedTests)
        assertTrue(report.baselineFailure?.message?.contains("2 skipped") == true)
    }

    @Test
    fun `tmt toml supports runner-scoped jvm and android_e2e sections and warns on unknown sections`() {
        val toml = """
            profile = "targeted"
            timeout = 120
            exclude = ["**/generated/**"]
            copy_exclude = ["tmp/**"]

            [jvm]
            timeout = 60
            jobs = 3
            gradle_task = ":app:testDebugUnitTest"

            [android_e2e]
            timeout = 300
            build_timeout = 600
            android_clear_data = true
            android_runner = "androidx.test.runner.AndroidJUnitRunner"
            devices = ["emulator-5554", "emulator-5556"]
            after_failed_trial = "scripts/reset-db.sh"
        """.trimIndent()

        val jvmCfg = ConfigLoader.parse(toml, runnerSection = "jvm")
        assertTrue(jvmCfg.warnings.isEmpty(), "Unexpected warnings: ${jvmCfg.warnings}")
        assertEquals(60L, jvmCfg.timeoutSeconds)
        assertEquals(3, jvmCfg.jobs)
        assertEquals(":app:testDebugUnitTest", jvmCfg.gradleTask)
        assertNull(jvmCfg.androidClearData)
        assertNull(jvmCfg.afterFailedTrial)
        assertEquals(listOf("**/generated/**"), jvmCfg.excludeGlobs)

        val e2eCfg = ConfigLoader.parse(toml, runnerSection = "android_e2e")
        assertTrue(e2eCfg.warnings.isEmpty(), "Unexpected warnings: ${e2eCfg.warnings}")
        assertEquals(300L, e2eCfg.timeoutSeconds)
        assertEquals(600L, e2eCfg.buildTimeoutSeconds)
        assertEquals(true, e2eCfg.androidClearData)
        assertEquals("androidx.test.runner.AndroidJUnitRunner", e2eCfg.androidRunner)
        assertEquals(listOf("emulator-5554", "emulator-5556"), e2eCfg.androidDevices)
        assertEquals("scripts/reset-db.sh", e2eCfg.afterFailedTrial)
        assertNull(e2eCfg.gradleTask)
        assertEquals(listOf("**/generated/**"), e2eCfg.excludeGlobs)
        assertEquals(listOf("tmp/**"), e2eCfg.copyExcludes)

        val unknownSec = ConfigLoader.parse("[playwright]\ntimeout = 99\n", runnerSection = "jvm")
        assertTrue(unknownSec.warnings.any { it.contains("[playwright]") })
        assertNull(unknownSec.timeoutSeconds)
    }

    @Test
    fun `no-config flag ignores project tmt toml`(@TempDir tmp: Path) {
        val root = tmp.toFile()
        File(root, "settings.gradle.kts").writeText("rootProject.name = \"noconfig-demo\"\n")
        File(root, "build.gradle.kts").writeText("plugins { kotlin(\"jvm\") }\n")
        val src = File(root, "src/main/kotlin/demo/A.kt").apply { parentFile.mkdirs() }
        src.writeText("package demo\nfun f(x: Int): Boolean = x > 0\n")
        // Config excludes all files under src/main/**
        File(root, ".tmt.toml").writeText("exclude = [\"src/main/**\"]\n")

        val outWithConfig = ByteArrayOutputStream()
        assertEquals(
            0,
            CliApp.run(arrayOf("list", "--root", root.absolutePath), out = PrintStream(outWithConfig), err = PrintStream(ByteArrayOutputStream())),
        )
        assertTrue(outWithConfig.toString().contains("0 candidates"))

        val outNoConfig = ByteArrayOutputStream()
        assertEquals(
            0,
            CliApp.run(arrayOf("list", "--root", root.absolutePath, "--no-config"), out = PrintStream(outNoConfig), err = PrintStream(ByteArrayOutputStream())),
        )
        assertFalse(outNoConfig.toString().contains("0 candidates"))
    }

    @Test
    fun `partial report on interruption emits interrupted=true in JSON and JSONL while normal report omits it`() {
        val collector = PartialReportCollector(MutationProfile.TARGETED)
        collector.setCandidates(
            listOf(
                MutationCandidate(
                    id = "cand-1",
                    file = "src/main/kotlin/A.kt",
                    span = SourceSpan(2, 5, 2, 10, 10, 15),
                    enclosingScope = "f",
                    rule = "comparison-boundary",
                    expression = "x > 0",
                    mutation = "x >= 0",
                    replacementText = "x >= 0",
                ),
            ),
        )
        val partial = collector.buildPartialReport()
        assertEquals(true, partial.interrupted)
        assertEquals(3, partial.exitCode)
        assertEquals(1, partial.counts.incomplete)

        val partialJson = json.parseToJsonElement(Reporters.format(partial, OutputFormat.JSON)).jsonObject
        assertEquals("true", partialJson["interrupted"]?.jsonPrimitive?.content)

        val partialJsonlSummary = json.parseToJsonElement(
            Reporters.format(partial, OutputFormat.JSONL).trim().lines().last(),
        ).jsonObject
        assertEquals("true", partialJsonlSummary["interrupted"]?.jsonPrimitive?.content)

        val normalCounts = VerdictClassifier.buildCounts(0, emptyList(), 0, 0, 0, 0, 0)
        val normal = CampaignReport(profile = MutationProfile.TARGETED, exitCode = 0, counts = normalCounts, findings = emptyList())
        val normalJson = json.parseToJsonElement(Reporters.format(normal, OutputFormat.JSON)).jsonObject
        assertNull(normalJson["interrupted"])
    }

    @Test
    fun `after_failed_trial hook passes outcome env vars and records non-fatal warning on failure`(@TempDir tmp: Path) {
        val isWin = System.getProperty("os.name").lowercase().contains("win")
        if (isWin) return

        val workDir = tmp.toFile()
        val marker = File(workDir, "trial-hook.txt")
        val warnings = mutableListOf<String>()
        val ok = CampaignEngine.runAfterFailedTrialHook(
            command = "printf '%s|%s|%s' \"\$TMT_TRIAL_OUTCOME\" \"\$TMT_CANDIDATE_ID\" \"\$TMT_LAST_TEST\" > ${marker.absolutePath}",
            workingDir = workDir,
            outcome = "killed",
            candidateId = "cand-e2e-7",
            lastTest = "demo.TagsE2ETest.createAndDeleteTag",
            warnings = warnings,
        )
        assertTrue(ok)
        assertTrue(warnings.isEmpty())
        assertEquals("killed|cand-e2e-7|demo.TagsE2ETest.createAndDeleteTag", marker.readText())

        val failed = CampaignEngine.runAfterFailedTrialHook(
            command = "exit 9",
            workingDir = workDir,
            outcome = "timeout",
            candidateId = "cand-e2e-8",
            lastTest = null,
            warnings = warnings,
        )
        assertFalse(failed)
        assertTrue(warnings.any { it.contains("after_failed_trial") && it.contains("exited 9") && it.contains("timeout") })
    }

    @Test
    fun `formatAndroidE2ETimeoutDetail includes clear_data, instrument, kill_grace, and forced_kill breakdown`() {
        val detail = CampaignEngine.formatAndroidE2ETimeoutDetail(
            timeoutSeconds = 300,
            clearDataMs = 1400,
            instrumentMs = 300_200,
            killGraceSeconds = 5,
            forcedKill = true,
        )
        assertTrue(detail.contains("phase=instrument"), detail)
        assertTrue(detail.contains("clear_data=1.4s"), detail)
        assertTrue(detail.contains("instrument=300.2s"), detail)
        assertTrue(detail.contains("kill_grace=5s, forced_kill=true"), detail)
    }

    @Test
    fun `overbroad tmt ignore warning triggers when killed mutants are covered by line-level ignore`() {
        val src = """
            package demo
            fun check(x: Int): Boolean {
                // tmt:ignore broad ignore
                return x > 0
            }
        """.trimIndent()
        val (candidates, _) = MutationCatalog.discover("src/main/kotlin/demo/Check.kt", src, MutationProfile.TARGETED)
        assertTrue(candidates.isNotEmpty())
        val killedFindings = candidates.map { c ->
            Finding(
                id = c.id,
                status = FindingStatus.KILLED,
                evidence = EvidenceTag.REPLAYED,
                file = c.file,
                line = c.span.startLine,
                column = c.span.startColumn,
                rule = c.rule,
                expression = c.expression,
                mutation = c.mutation,
            )
        }
        val warnings = CampaignEngine().collectOverbroadSuppressionWarnings(candidates, killedFindings)
        assertEquals(1, warnings.size)
        assertTrue(warnings[0].contains("also matched ${candidates.size} killed mutant(s)"))
    }

    @Test
    fun `PartialReportCollector preserves replay, sourceRun, avoided, and resumed counts on interruption`() {
        val collector = PartialReportCollector(MutationProfile.TARGETED)
        val c1 = MutationCandidate(
            id = "c1", file = "A.kt", span = SourceSpan(1, 1, 1, 5, 0, 4),
            enclosingScope = "f", rule = "comparison-boundary", expression = "x > 0", mutation = "x >= 0", replacementText = "x >= 0",
        )
        val c2 = c1.copy(id = "c2")
        collector.setCandidates(listOf(c1, c2))
        collector.record(
            Finding(
                id = "c1", status = FindingStatus.KILLED, evidence = EvidenceTag.REPLAYED,
                file = "A.kt", line = 1, column = 1, rule = "comparison-boundary", expression = "x > 0", mutation = "x >= 0",
            ),
        )
        collector.recordReplay()
        collector.recordAvoided()
        collector.recordResumed()
        collector.recordSourceRun()

        val partial = collector.buildPartialReport()
        assertEquals(true, partial.interrupted)
        assertEquals(1, partial.counts.mutationReplays)
        assertEquals(1, partial.counts.avoided)
        assertEquals(1, partial.counts.resumed)
        assertEquals(1, partial.counts.sourceRuns)
        assertEquals(1, partial.counts.killed)
        assertEquals(1, partial.counts.incomplete)
    }

    @Test
    fun `AndroidE2ERunner holds device until onPostReplay completes and flags pm clear failures`(@TempDir tmp: Path) {
        val isWin = System.getProperty("os.name").lowercase().contains("win")
        if (isWin) return

        val fakeAdb = File(tmp.toFile(), "fake-adb.sh")
        fakeAdb.writeText(
            """
            #!/bin/sh
            for a in "${'$'}@"; do
              if [ "${'$'}a" = "instrumentation" ]; then
                echo "instrumentation:com.example.app.test/androidx.test.runner.AndroidJUnitRunner (target=com.example.app)"
                exit 0
              fi
              if [ "${'$'}a" = "clear" ]; then
                echo "Failed to clear" >&2
                exit 1
              fi
            done
            echo "INSTRUMENTATION_STATUS: tmt_done=true"
            echo "INSTRUMENTATION_STATUS: tmt_activated=true"
            echo "FAILURES!!!"
            exit 1
            """.trimIndent() + "\n",
        )
        fakeAdb.setExecutable(true)

        val runner = tmt.kotlin.runner.AndroidE2ERunner(
            adbExecutable = fakeAdb.absolutePath,
            devices = listOf("emu-1", "emu-1"),
            killGraceSeconds = 1L,
        )
        assertEquals(listOf("emu-1"), runner.devices, "Duplicate device serials must be deduplicated")
        val cfg = tmt.kotlin.runner.AndroidE2EConfig(
            applicationId = "com.example.app",
            testApplicationId = "com.example.app.test",
            testRunner = "androidx.test.runner.AndroidJUnitRunner",
            appApk = null,
            testApk = File(tmp.toFile(), "test.apk").apply { writeText("") },
        )

        // 0. baseline runTrace with pm clear failure returns clearDataFailed=true without running instrumentation
        val (traceClearFail, traceObs) = runner.runTrace(
            config = cfg,
            clearData = true,
            timeoutSeconds = 10L,
        )
        assertTrue(traceClearFail.clearDataFailed)
        assertTrue(traceObs.isEmpty())

        // 1. pm clear failure returns clearDataFailed=true without running instrumentation
        var hookSerial: String? = null
        val clearFailRes = runner.runReplay(
            config = cfg,
            siteId = 1,
            mutantSpec = "op:>=",
            clearData = true,
            timeoutSeconds = 10L,
            onPostReplay = { serial, _ -> hookSerial = serial },
        )
        assertTrue(clearFailRes.clearDataFailed)
        assertEquals("emu-1", hookSerial)

        // 2. Single-device serialization (using latch): second replay must wait until first replay's onPostReplay finishes
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        val hook1Entered = java.util.concurrent.CountDownLatch(1)
        val allowHook1Finish = java.util.concurrent.CountDownLatch(1)
        val exec = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val f1 = exec.submit {
                runner.runReplay(
                    config = cfg,
                    siteId = 1,
                    mutantSpec = "op:>=",
                    clearData = false,
                    timeoutSeconds = 10L,
                    onPostReplay = { _, _ ->
                        events.add("hook1-start")
                        hook1Entered.countDown()
                        allowHook1Finish.await(5, java.util.concurrent.TimeUnit.SECONDS)
                        events.add("hook1-end")
                    },
                )
            }
            assertTrue(hook1Entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val f2 = exec.submit {
                runner.runReplay(
                    config = cfg,
                    siteId = 2,
                    mutantSpec = "op:>=",
                    clearData = false,
                    timeoutSeconds = 10L,
                    onPostReplay = { _, _ -> events.add("hook2") },
                )
            }
            Thread.sleep(60)
            assertEquals(listOf("hook1-start"), events.toList(), "Second replay must not run while hook1 holds device")
            allowHook1Finish.countDown()
            f1.get()
            f2.get()
        } finally {
            exec.shutdown()
        }
        assertEquals(listOf("hook1-start", "hook1-end", "hook2"), events)
    }

    @Test
    fun `AndroidE2ERunner installApksOnAllDevices preserves timedOut flag on silent adb timeout`(@TempDir tmp: Path) {
        val isWin = System.getProperty("os.name").lowercase().contains("win")
        if (isWin) return

        val slowAdb = File(tmp.toFile(), "slow-adb.sh")
        slowAdb.writeText("#!/bin/sh\nsleep 5\n")
        slowAdb.setExecutable(true)

        val runner = tmt.kotlin.runner.AndroidE2ERunner(
            adbExecutable = slowAdb.absolutePath,
            devices = listOf("emu-1"),
            killGraceSeconds = 1L,
        )
        val cfg = tmt.kotlin.runner.AndroidE2EConfig(
            applicationId = "com.example.app",
            testApplicationId = "com.example.app.test",
            testRunner = "androidx.test.runner.AndroidJUnitRunner",
            appApk = null,
            testApk = File(tmp.toFile(), "test.apk").apply { writeText("") },
        )
        val ex = org.junit.jupiter.api.Assertions.assertThrows(tmt.kotlin.runner.AndroidE2EExecutionException::class.java) {
            runner.installApksOnAllDevices(cfg, timeoutSeconds = 1L)
        }
        assertTrue(ex.timedOut, "Expected timedOut=true on silent adb timeout")
        assertEquals("install", ex.phase)
    }

    @Test
    fun `CheckpointJournal concurrent appends preserve all entries without corruption`(@TempDir tmp: Path) {
        val cp = File(tmp.toFile(), "concurrent.jsonl")
        val journal = CheckpointJournal(cp, "fp-1234", mapOf("runner" to "android-e2e"))
        val exec = java.util.concurrent.Executors.newFixedThreadPool(4)
        try {
            val tasks = (1..20).map { idx ->
                java.util.concurrent.Callable {
                    journal.append(
                        Finding(
                            id = "id-$idx", status = FindingStatus.KILLED, evidence = EvidenceTag.REPLAYED,
                            file = "A.kt", line = idx, column = 1, rule = "comparison-boundary",
                            expression = "x > 0", mutation = "x >= 0",
                        ),
                    )
                }
            }
            exec.invokeAll(tasks).forEach { it.get() }
        } finally {
            exec.shutdown()
        }
        val loaded = journal.loadCompleted()
        assertEquals(20, loaded.size)
    }
}
