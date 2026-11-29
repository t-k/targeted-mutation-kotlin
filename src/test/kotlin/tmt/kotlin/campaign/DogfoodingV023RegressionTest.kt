package tmt.kotlin.campaign

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.report.OutputFormat
import tmt.kotlin.report.Reporters
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Path

/**
 * Regression tests for v0.2.3 cross-language dogfooding feedback
 * (targeted-mutation-go v0.7.0 & targeted-mutation npm 0.10.3).
 */
class DogfoodingV023RegressionTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `kill_grace_exited, forced_kills, and timed_out are always emitted in JSON even when zero`() {
        val finding = Finding(
            id = "k1",
            status = FindingStatus.KILLED,
            evidence = EvidenceTag.REPLAYED,
            file = "src/main/kotlin/A.kt",
            line = 5,
            column = 10,
            rule = "comparison-boundary",
            expression = "x > 0",
            mutation = "x >= 0",
        )
        val counts = VerdictClassifier.buildCounts(
            sites = 1,
            findings = listOf(finding),
            mutationReplays = 1,
            sourceRuns = 0,
            avoided = 0,
            auditRuns = 0,
            resumed = 0,
        )
        assertEquals(0, counts.timedOut)
        assertEquals(0, counts.killGraceExited)
        assertEquals(0, counts.forcedKills)

        val report = CampaignReport(
            profile = MutationProfile.TARGETED,
            exitCode = 0,
            counts = counts,
            findings = listOf(finding),
        )
        val jsonText = Reporters.format(report, OutputFormat.JSON)
        val countsObj = json.parseToJsonElement(jsonText).jsonObject["counts"]!!.jsonObject
        assertEquals("0", countsObj["timed_out"]?.jsonPrimitive?.content)
        assertEquals("0", countsObj["kill_grace_exited"]?.jsonPrimitive?.content)
        assertEquals("0", countsObj["forced_kills"]?.jsonPrimitive?.content)
    }

    @Test
    fun `after_abnormal_exit config parses cleanly and executes hook with env vars and non-fatal failure warning`(@TempDir tmp: Path) {
        val cfg = ConfigLoader.parse(
            """
            profile = "targeted"
            after_abnormal_exit = "python3 scripts/reap.py"
            """.trimIndent(),
        )
        assertTrue(cfg.warnings.isEmpty(), "after_abnormal_exit must be a known key: ${cfg.warnings}")
        assertEquals("python3 scripts/reap.py", cfg.afterAbnormalExit)

        val isWin = System.getProperty("os.name").lowercase().contains("win")
        if (isWin) return

        val workDir = tmp.toFile()
        val outMarker = File(workDir, "reaped.txt")
        val warnings = mutableListOf<String>()
        val ok = CampaignEngine.runAfterAbnormalExitHook(
            command = "printf '%s|%s|%s' \"\$TMT_ABNORMAL_REASON\" \"\$TMT_CANDIDATE_ID\" \"\$TMT_LAST_TEST\" > ${outMarker.absolutePath}",
            workingDir = workDir,
            reason = "worker-crash",
            candidateId = "cand-42",
            lastTest = "demo.LeakTest.testContainer",
            warnings = warnings,
        )
        assertTrue(ok)
        assertTrue(warnings.isEmpty())
        assertEquals("worker-crash|cand-42|demo.LeakTest.testContainer", outMarker.readText())

        val failedOk = CampaignEngine.runAfterAbnormalExitHook(
            command = "exit 7",
            workingDir = workDir,
            reason = "worker-timeout",
            candidateId = "cand-99",
            lastTest = null,
            warnings = warnings,
        )
        assertFalse(failedOk)
        assertTrue(warnings.any { it.contains("exited 7") && it.contains("worker-timeout") })
    }

    @Test
    fun `baseline failure under --format json emits structured baseline-failed JSON instead of 0 bytes`(@TempDir tmp: Path) {
        val isWin = System.getProperty("os.name").lowercase().contains("win")
        if (isWin) return

        val root = tmp.toFile()
        File(root, "settings.gradle.kts").writeText("rootProject.name = \"failing-baseline\"\n")
        File(root, "build.gradle.kts").writeText("plugins { kotlin(\"jvm\") }\n")
        val src = File(root, "src/main/kotlin/demo/Calc.kt").apply { parentFile.mkdirs() }
        src.writeText("package demo\nfun isPositive(x: Int): Boolean = x > 0\n")

        // Fake gradlew that fails baseline with noisy output
        val gradlew = File(root, "gradlew")
        gradlew.writeText(
            """
            #!/bin/sh
            echo "Normal gradle noise line 1"
            echo "Normal gradle noise line 2"
            echo "demo.CalcTest > testBroken FAILED" >&2
            echo "    java.lang.AssertionError: expected:<true> but was:<false>" >&2
            echo "Execution failed for task ':test'." >&2
            exit 1
            """.trimIndent() + "\n",
        )
        gradlew.setExecutable(true)

        val outFile = File(root, "baseline-fail.json")
        val outBuf = ByteArrayOutputStream()
        val errBuf = ByteArrayOutputStream()
        val code = CliApp.run(
            arrayOf(
                "analyze",
                "--root", root.absolutePath,
                "--no-worker-pool",
                "--format", "json",
                "--out", outFile.absolutePath,
            ),
            out = PrintStream(outBuf),
            err = PrintStream(errBuf),
        )

        assertEquals(1, code, "Baseline failure must return exit code 1")
        assertTrue(outFile.isFile && outFile.length() > 0, "JSON output file must not be 0 bytes on baseline failure")
        val report = json.decodeFromString<CampaignReport>(outFile.readText())
        assertEquals("baseline-failed", report.evaluation)
        assertEquals(1, report.exitCode)
        assertTrue(report.baselineFailure != null)
        assertEquals("test", report.baselineFailure!!.task)
        assertFalse(report.baselineFailure!!.timedOut)
        assertTrue(report.baselineFailure!!.message.contains("AssertionError"))

        val errText = errBuf.toString(Charsets.UTF_8)
        assertTrue(errText.contains("Hint: re-run with --verbose"))
    }

    @Test
    fun `structured logging keys are excluded by string-literal-messages without excluding business maps`() {
        val src = """
            fun run(err: Throwable, id: String, cache: MutableMap<String, String>) {
                logger.atError().addKeyValue("error", err).log("coordinator exited")
                logger?.atInfo()?.addKeyValue("safeKey", id)?.log("safe msg")
                logger.info("request done", kv("userId", id))
                logger.atInfo { payload = mapOf("traceId" to id) }
                Timber.tag("SyncWorker").e("failed")
                MDC.put("requestId", id)
                withLoggingContext("tenant" to id) { }
                val business = mapOf("status" to "active")
                cache.put("sessionKey", id)
                catalog.addKeyValue("sku", id)
            }
        """.trimIndent()

        val (candidates, _) = MutationCatalog.discover(
            relativeFile = "src/main/kotlin/Logging.kt",
            sourceText = src,
            profile = MutationProfile.FULL,
            excludeRules = setOf("string-literal:messages"),
        )
        val remainingStrings = candidates
            .filter { it.rule == "string-literal" }
            .map { it.expression }
            .toSet()

        // Structured logging keys & messages must be excluded
        assertFalse("\"error\"" in remainingStrings, "SLF4J addKeyValue key must be excluded: $remainingStrings")
        assertFalse("\"safeKey\"" in remainingStrings, "Safe-call logger?.atInfo()?.addKeyValue key must be excluded: $remainingStrings")
        assertFalse("\"safe msg\"" in remainingStrings)
        assertFalse("\"coordinator exited\"" in remainingStrings)
        assertFalse("\"userId\"" in remainingStrings, "kv() key inside logger call must be excluded")
        assertFalse("\"traceId\"" in remainingStrings, "mapOf() key inside logger.atInfo must be excluded")
        assertFalse("\"SyncWorker\"" in remainingStrings, "Timber.tag() must be excluded")
        assertFalse("\"requestId\"" in remainingStrings, "MDC.put() key must be excluded")
        assertFalse("\"tenant\"" in remainingStrings, "withLoggingContext key must be excluded")

        // Business logic strings must NOT be excluded (including `catalog` which merely contains substring "log")
        assertTrue("\"status\"" in remainingStrings, "Business mapOf key must remain: $remainingStrings")
        assertTrue("\"active\"" in remainingStrings, "Business mapOf value must remain: $remainingStrings")
        assertTrue("\"sessionKey\"" in remainingStrings, "Non-MDC cache.put key must remain: $remainingStrings")
        assertTrue("\"sku\"" in remainingStrings, "catalog.addKeyValue must NOT be misclassified as logger: $remainingStrings")
    }

    @Test
    fun `WorkerDiagnosticCollector preserves atomic sample and previous mutant ID pairing`() {
        val collector = WorkerDiagnosticCollector()
        // First event has no previousMutantId; second event has (m-4, m-3) — pair must come from the same event
        collector.record("unactivated-failure", "demo.OrderTest.testCache", "m-2", null)
        collector.record("unactivated-failure", "demo.OrderTest.testCache", "m-4", "m-3")
        collector.record("unactivated-failure", "demo.OrderTest.testCache", "m-6", "m-5")
        collector.record("worker-crash", "demo.AuthTest.testOom", "m-9", "m-8")

        val top = collector.topDiagnostics()
        assertEquals(2, top.size)
        assertEquals("unactivated-failure", top[0].reason)
        assertEquals(3, top[0].count)
        assertEquals("demo.OrderTest.testCache", top[0].testName)
        assertEquals("m-4", top[0].sampleMutantId)
        assertEquals("m-3", top[0].previousMutantId)
        assertEquals("worker-crash", top[1].reason)
        assertEquals(1, top[1].count)
    }

    @Test
    fun `timeout accounting keeps timed_out equal to kill_grace_exited plus forced_kills under fail-on-timeout`() {
        val graceTimeout = Finding(
            id = "t1", status = FindingStatus.TIMEOUT, evidence = EvidenceTag.REPLAYED,
            file = "A.kt", line = 1, column = 1, rule = "comparison-boundary",
            expression = "x > 0", mutation = "x >= 0", timedOut = true, forcedKill = false,
        )
        val forcedTimeout = Finding(
            id = "t2", status = FindingStatus.TIMEOUT, evidence = EvidenceTag.REPLAYED,
            file = "A.kt", line = 2, column = 1, rule = "comparison-boundary",
            expression = "y > 0", mutation = "y >= 0", timedOut = true, forcedKill = true,
        )
        val counts = VerdictClassifier.buildCounts(
            sites = 2, findings = listOf(graceTimeout, forcedTimeout),
            mutationReplays = 2, sourceRuns = 0, avoided = 0, auditRuns = 0, resumed = 0,
        )
        counts.verifyIdentities()
        assertEquals(2, counts.timedOut)
        assertEquals(1, counts.killGraceExited)
        assertEquals(1, counts.forcedKills)
        assertEquals(2, counts.incomplete)
    }

    @Test
    fun `TOML single-quoted after_abnormal_exit preserves hash character`() {
        val cfg = ConfigLoader.parse("after_abnormal_exit = 'echo #cleanup' # trailing comment\n")
        assertTrue(cfg.warnings.isEmpty())
        assertEquals("echo #cleanup", cfg.afterAbnormalExit)
    }

    @Test
    fun `formatConciseFailureExcerpt extracts key error lines and bounds length`() {
        val noise = (1..100).joinToString("\n") { "INFO: compiling step $it" }
        val stderr = """
            > Task :test FAILED
            demo.AppTest > testSomething FAILED
                java.lang.AssertionError: boom
            Execution failed for task ':test'.
        """.trimIndent()
        val excerpt = CampaignEngine.formatConciseFailureExcerpt(noise, stderr)
        assertTrue(excerpt.contains("demo.AppTest > testSomething FAILED"))
        assertTrue(excerpt.contains("AssertionError: boom"))
        assertFalse(excerpt.contains("compiling step 1"))
    }
}
