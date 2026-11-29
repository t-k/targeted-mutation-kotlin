package tmt.kotlin.campaign

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.model.BaselineFailureInfo
import tmt.kotlin.model.CampaignReport
import tmt.kotlin.model.EvidenceTag
import tmt.kotlin.model.Finding
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.model.WorkerDiagnostic
import tmt.kotlin.report.OutputFormat
import tmt.kotlin.report.Reporters
import java.io.File
import java.nio.file.Path

/**
 * PICT-driven combinatorial test for `verification/pict/diagnostics-and-hooks.pict`
 * (covering kill-grace zero emission, `after_abnormal_exit` hook, baseline failure JSON,
 * and worker instability diagnostics across output formats).
 */
class DiagnosticsAndHooksPictTest {
    private val json = Json { ignoreUnknownKeys = true }

    @TestFactory
    fun `pict diagnostics and hooks combinations`(@TempDir tmp: Path): List<DynamicTest> {
        val tsvFile = File("verification/pict/diagnostics-and-hooks.tsv")
        assertTrue(tsvFile.isFile, "Missing PICT table: ${tsvFile.absolutePath}")
        val lines = tsvFile.readLines().filter { it.isNotBlank() }
        assertTrue(lines.size > 1)
        val headers = lines.first().split('\t')

        return lines.drop(1).mapIndexed { idx, row ->
            val cols = headers.zip(row.split('\t')).toMap()
            val eventKind = cols.getValue("EventKind")
            val formatName = cols.getValue("OutputFormat")
            val afterHook = cols.getValue("AfterAbnormalExit")
            val verbose = cols.getValue("Verbose").toBoolean()
            val failOnTimeout = cols.getValue("FailOnTimeout").toBoolean()

            DynamicTest.dynamicTest("PICT #${idx + 1}: $eventKind / $formatName / hook=$afterHook / v=$verbose / fot=$failOnTimeout") {
                verifyCombination(tmp.toFile(), idx, eventKind, formatName, afterHook, verbose, failOnTimeout)
            }
        }
    }

    private fun verifyCombination(
        workDir: File,
        idx: Int,
        eventKind: String,
        formatName: String,
        afterHook: String,
        verbose: Boolean,
        failOnTimeout: Boolean,
    ) {
        val format = OutputFormat.parse(formatName)!!
        val isWin = System.getProperty("os.name").lowercase().contains("win")

        if (eventKind == "baseline_timeout" || eventKind == "baseline_fail") {
            val isTimeout = eventKind == "baseline_timeout"
            val info = BaselineFailureInfo(
                task = ":app:testDebugUnitTest",
                timedOut = isTimeout,
                durationMs = if (isTimeout) 300_000L else 4_200L,
                executedTests = 12,
                failedTests = if (isTimeout) emptyList() else listOf("demo.CheckoutTest.testDiscount"),
                message = if (isTimeout) {
                    "Baseline test suite timed out: :app:testDebugUnitTest (>300s, timed out)"
                } else {
                    "Baseline test suite failed: :app:testDebugUnitTest (4.2s; 1/12 failed)"
                },
            )
            val emptyCounts = VerdictClassifier.buildCounts(
                sites = 0, findings = emptyList(), mutationReplays = 0, sourceRuns = 0, avoided = 0, auditRuns = 0, resumed = 0,
            )
            val report = CampaignReport(
                profile = MutationProfile.TARGETED,
                exitCode = 1,
                evaluation = "baseline-failed",
                counts = emptyCounts,
                findings = emptyList(),
                baselineFailure = info,
            )
            val rendered = Reporters.format(report, format)
            if (format == OutputFormat.JSON) {
                val obj = json.parseToJsonElement(rendered).jsonObject
                assertEquals("baseline-failed", obj["evaluation"]?.jsonPrimitive?.content)
                assertTrue(obj.containsKey("baseline_failure"))
                val countsObj = obj["counts"]!!.jsonObject
                assertEquals(0, countsObj["forced_kills"]?.jsonPrimitive?.content?.toInt())
                assertEquals(0, countsObj["kill_grace_exited"]?.jsonPrimitive?.content?.toInt())
            } else if (format == OutputFormat.JSONL) {
                val summaryObj = json.parseToJsonElement(rendered.trim().lines().last()).jsonObject
                assertEquals("baseline-failed", summaryObj["evaluation"]?.jsonPrimitive?.content)
                assertTrue(summaryObj.containsKey("baseline_failure"))
            }
            if (afterHook == "configured" && isTimeout && !isWin) {
                val marker = File(workDir, "hook-$idx.txt")
                val warnings = mutableListOf<String>()
                val ok = CampaignEngine.runAfterAbnormalExitHook(
                    command = "echo \"\$TMT_ABNORMAL_REASON\" > ${marker.absolutePath}",
                    workingDir = workDir,
                    reason = "baseline-timeout",
                    candidateId = null,
                    lastTest = null,
                    warnings = warnings,
                )
                assertTrue(ok)
                assertEquals("baseline-timeout", marker.readText().trim())
            }
            return
        }

        val timedOut = eventKind == "grace_exit" || eventKind == "forced_kill"
        val forcedKill = eventKind == "forced_kill"
        val status = when (eventKind) {
            "normal" -> FindingStatus.KILLED
            "grace_exit", "forced_kill" -> if (failOnTimeout) FindingStatus.TIMEOUT else FindingStatus.KILLED
            "worker_crash" -> FindingStatus.ERROR
            "unactivated_fail" -> FindingStatus.UNSTABLE
            else -> error("Unexpected eventKind: $eventKind")
        }
        val finding = Finding(
            id = "m-$idx",
            status = status,
            evidence = EvidenceTag.REPLAYED,
            file = "src/main/kotlin/Demo.kt",
            line = 10,
            column = 5,
            rule = "comparison-boundary",
            expression = "x > 0",
            mutation = "x >= 0",
            timedOut = timedOut,
            forcedKill = forcedKill,
        )
        val diag = when (eventKind) {
            "worker_crash" -> listOf(WorkerDiagnostic("worker-crash", 1, "demo.OrderTest.testCrash", "m-$idx", "m-prev"))
            "unactivated_fail" -> listOf(WorkerDiagnostic("unactivated-failure", 2, "demo.OrderTest.testLeaky", "m-$idx", "m-prev"))
            else -> null
        }

        val counts = VerdictClassifier.buildCounts(
            sites = 1,
            findings = listOf(finding),
            mutationReplays = 1,
            sourceRuns = 0,
            avoided = 0,
            auditRuns = 0,
            resumed = 0,
        )
        counts.verifyIdentities()
        assertEquals(if (forcedKill) 1 else 0, counts.forcedKills)
        assertEquals(if (timedOut && !forcedKill) 1 else 0, counts.killGraceExited)

        val report = CampaignReport(
            profile = MutationProfile.TARGETED,
            exitCode = CampaignReport.computeExitCode(counts),
            counts = counts,
            findings = listOf(finding),
            workerDiagnostics = diag,
        )
        val rendered = Reporters.format(report, format)

        when (format) {
            OutputFormat.JSON -> {
                val obj = json.parseToJsonElement(rendered).jsonObject
                val countsObj = obj["counts"]!!.jsonObject
                assertTrue(countsObj.containsKey("forced_kills"), "forced_kills must always be emitted in JSON")
                assertTrue(countsObj.containsKey("kill_grace_exited"), "kill_grace_exited must always be emitted in JSON")
                assertTrue(countsObj.containsKey("timed_out"), "timed_out must always be emitted in JSON")
                assertEquals(if (forcedKill) 1 else 0, countsObj["forced_kills"]?.jsonPrimitive?.content?.toInt())
                assertEquals(if (timedOut && !forcedKill) 1 else 0, countsObj["kill_grace_exited"]?.jsonPrimitive?.content?.toInt())
                if (diag != null) {
                    assertTrue(obj.containsKey("worker_diagnostics"))
                } else {
                    assertFalse(obj.containsKey("worker_diagnostics"))
                }
            }
            OutputFormat.JSONL -> {
                val summaryObj = json.parseToJsonElement(rendered.trim().lines().last()).jsonObject
                val countsObj = summaryObj["counts"]!!.jsonObject
                assertTrue(countsObj.containsKey("forced_kills"))
                assertTrue(countsObj.containsKey("kill_grace_exited"))
                if (diag != null) assertTrue(summaryObj.containsKey("worker_diagnostics"))
            }
            OutputFormat.TEXT -> {
                if (diag != null) {
                    assertTrue(rendered.contains("worker diagnostics:"))
                    assertTrue(rendered.contains("demo.OrderTest."))
                    assertTrue(rendered.contains("after=m-prev"))
                }
                if (forcedKill) assertTrue(rendered.contains("1 forced kills"))
                if (timedOut && !forcedKill) assertTrue(rendered.contains("1 exited within kill-grace"))
            }
            OutputFormat.MARKDOWN -> {
                if (diag != null) {
                    assertTrue(rendered.contains("### Worker Diagnostics"))
                    assertTrue(rendered.contains("after=`m-prev`"))
                }
            }
            OutputFormat.SARIF -> {}
        }
    }
}
