package tmt.kotlin.campaign

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import tmt.kotlin.cli.ConfigLoader
import tmt.kotlin.model.BaselineFailureInfo
import tmt.kotlin.model.CampaignReport
import tmt.kotlin.model.EvidenceTag
import tmt.kotlin.model.Finding
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.MutationCandidate
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.model.SourceSpan
import tmt.kotlin.report.OutputFormat
import tmt.kotlin.report.Reporters
import java.io.File
import java.nio.file.Files
import java.util.stream.Stream

/**
 * Combinatorial tests driven by `verification/pict/runner-config-and-resilience.tsv`
 * (30 rows covering all 13 mandatory seeds).
 */
class RunnerConfigAndResiliencePictTest {
    private val json = Json { ignoreUnknownKeys = true }

    data class CaseRow(
        val runnerMode: String,
        val configSource: String,
        val trialOutcome: String,
        val afterFailedTrialHook: String,
        val outputFormat: String,
    )

    companion object {
        @JvmStatic
        fun pictRows(): Stream<CaseRow> {
            val file = File("verification/pict/runner-config-and-resilience.tsv")
            assertTrue(file.isFile, "Missing PICT table: ${file.absolutePath}")
            return file.readLines()
                .drop(1)
                .filter { it.isNotBlank() }
                .map { line ->
                    val cols = line.split('\t')
                    CaseRow(
                        runnerMode = cols[0],
                        configSource = cols[1],
                        trialOutcome = cols[2],
                        afterFailedTrialHook = cols[3],
                        outputFormat = cols[4],
                    )
                }
                .stream()
        }
    }

    @ParameterizedTest
    @MethodSource("pictRows")
    fun `pict combination satisfies config, hook, drift, interruption, and baseline-failed contracts`(row: CaseRow) {
        val sampleToml = """
            timeout = 120
            exclude = ["**/generated/**"]

            [jvm]
            timeout = 90
            jobs = 4

            [android_e2e]
            timeout = 300
            android_clear_data = true
            after_failed_trial = "echo reset-db"
        """.trimIndent()

        // 1. Runner-scoped config resolution
        val cfg = when (row.configSource) {
            "none", "no_config_flag" -> ConfigLoader.parse("", runnerSection = row.runnerMode)
            "top_only" -> ConfigLoader.parse("timeout = 120\nexclude = [\"**/generated/**\"]\n", runnerSection = row.runnerMode)
            "section_override" -> ConfigLoader.parse(sampleToml, runnerSection = row.runnerMode)
            else -> error("Unknown configSource: ${row.configSource}")
        }
        assertTrue(cfg.warnings.isEmpty(), "Expected no config warnings for $row, got ${cfg.warnings}")
        if (row.configSource == "section_override") {
            if (row.runnerMode == "android_e2e") {
                assertEquals(300L, cfg.timeoutSeconds)
                assertEquals(true, cfg.androidClearData)
                assertEquals("echo reset-db", cfg.afterFailedTrial)
            } else {
                assertEquals(90L, cfg.timeoutSeconds)
                assertEquals(4, cfg.jobs)
                assertEquals(null, cfg.androidClearData)
            }
            assertEquals(listOf("**/generated/**"), cfg.excludeGlobs)
        }

        // 2. after_failed_trial hook contract
        val warnings = mutableListOf<String>()
        val isWin = System.getProperty("os.name").lowercase().contains("win")
        if (!isWin && row.afterFailedTrialHook != "unset") {
            val tmpDir = Files.createTempDirectory("tmt-pict-hook-").toFile()
            try {
                val cmd = if (row.afterFailedTrialHook == "succeeds") "true" else "exit 5"
                val ok = CampaignEngine.runAfterFailedTrialHook(
                    command = cmd,
                    workingDir = tmpDir,
                    outcome = row.trialOutcome,
                    candidateId = "cand-pict",
                    lastTest = "demo.PictTest.case1",
                    warnings = warnings,
                )
                if (row.afterFailedTrialHook == "succeeds") {
                    assertTrue(ok)
                    assertTrue(warnings.isEmpty())
                } else {
                    assertFalse(ok)
                    assertTrue(warnings.any { it.contains("after_failed_trial") && it.contains("exited 5") })
                }
            } finally {
                tmpDir.deleteRecursively()
            }
        }

        // 3. Report formatting invariants for each outcome
        val fmt = OutputFormat.parse(row.outputFormat)!!
        val report = when (row.trialOutcome) {
            "interrupted" -> {
                val col = PartialReportCollector(MutationProfile.TARGETED)
                col.setCandidates(
                    listOf(
                        MutationCandidate(
                            id = "c-1",
                            file = "src/main/kotlin/A.kt",
                            span = SourceSpan(3, 10, 3, 15, 20, 25),
                            enclosingScope = "f",
                            rule = "comparison-boundary",
                            expression = "x > 0",
                            mutation = "x >= 0",
                            replacementText = "x >= 0",
                        ),
                    ),
                )
                col.buildPartialReport()
            }
            "baseline_zero_runnable" -> {
                val emptyCounts = VerdictClassifier.buildCounts(0, emptyList(), 0, 0, 0, 0, 0)
                CampaignReport(
                    profile = MutationProfile.TARGETED,
                    exitCode = 1,
                    evaluation = "baseline-failed",
                    counts = emptyCounts,
                    findings = emptyList(),
                    baselineFailure = BaselineFailureInfo(
                        task = if (row.runnerMode == "android_e2e") "androidE2E" else "test",
                        timedOut = false,
                        durationMs = 420L,
                        executedTests = 0,
                        message = "Baseline test task executed 0 runnable tests (2 skipped).",
                    ),
                )
            }
            "inventory_drift" -> {
                val driftDetail = CampaignEngine.formatInventoryDriftDetail(
                    baselineInventory = setOf("A.t1", "A.t2"),
                    actualInventory = setOf("A.t1", "A.t3"),
                )
                assertTrue(driftDetail.contains("missing 1: A.t2"))
                assertTrue(driftDetail.contains("extra 1: A.t3"))
                val f = Finding(
                    id = "d-1", status = FindingStatus.UNSTABLE, evidence = EvidenceTag.REPLAYED,
                    file = "A.kt", line = 1, column = 1, rule = "comparison-boundary",
                    expression = "x > 0", mutation = "x >= 0", detail = driftDetail,
                )
                val counts = VerdictClassifier.buildCounts(1, listOf(f), 1, 0, 0, 0, 0)
                CampaignReport(profile = MutationProfile.TARGETED, exitCode = 3, counts = counts, findings = listOf(f))
            }
            "timeout" -> {
                val detail = if (row.runnerMode == "android_e2e") {
                    CampaignEngine.formatAndroidE2ETimeoutDetail(300, 1200, 300_000, 5, forcedKill = true)
                } else {
                    "Persistent worker replay exceeded timeout (120s; elapsed=120.2s, last_test=demo.T.m) and required forced SIGKILL after 5s grace"
                }
                val f = Finding(
                    id = "t-1", status = FindingStatus.KILLED, evidence = EvidenceTag.REPLAYED,
                    file = "A.kt", line = 1, column = 1, rule = "comparison-boundary",
                    expression = "x > 0", mutation = "x >= 0", timedOut = true, forcedKill = true, detail = detail,
                )
                val counts = VerdictClassifier.buildCounts(1, listOf(f), 1, 0, 0, 0, 0)
                CampaignReport(profile = MutationProfile.TARGETED, exitCode = 0, counts = counts, findings = listOf(f), warnings = warnings.takeIf { it.isNotEmpty() })
            }
            "abnormal_exit" -> {
                val f = Finding(
                    id = "e-1", status = FindingStatus.ERROR, evidence = EvidenceTag.REPLAYED,
                    file = "A.kt", line = 1, column = 1, rule = "comparison-boundary",
                    expression = "x > 0", mutation = "x >= 0", detail = "Worker crashed",
                )
                val counts = VerdictClassifier.buildCounts(1, listOf(f), 1, 0, 0, 0, 0)
                CampaignReport(profile = MutationProfile.TARGETED, exitCode = 3, counts = counts, findings = listOf(f), warnings = warnings.takeIf { it.isNotEmpty() })
            }
            "survived" -> {
                val f = Finding(
                    id = "s-1", status = FindingStatus.INPUT_GAP, evidence = EvidenceTag.OBSERVED,
                    file = "A.kt", line = 1, column = 1, rule = "comparison-boundary",
                    expression = "x > 0", mutation = "x >= 0",
                )
                val counts = VerdictClassifier.buildCounts(1, listOf(f), 0, 0, 1, 0, 0)
                CampaignReport(profile = MutationProfile.TARGETED, exitCode = 2, counts = counts, findings = listOf(f))
            }
            else -> {
                val f = Finding(
                    id = "k-1", status = FindingStatus.KILLED, evidence = EvidenceTag.REPLAYED,
                    file = "A.kt", line = 1, column = 1, rule = "comparison-boundary",
                    expression = "x > 0", mutation = "x >= 0",
                )
                val counts = VerdictClassifier.buildCounts(1, listOf(f), 1, 0, 0, 0, 0)
                CampaignReport(profile = MutationProfile.TARGETED, exitCode = 0, counts = counts, findings = listOf(f), warnings = warnings.takeIf { it.isNotEmpty() })
            }
        }

        val rendered = Reporters.format(report, fmt)
        assertTrue(rendered.isNotBlank())
        when (fmt) {
            OutputFormat.JSON -> {
                val parsed = json.parseToJsonElement(rendered).jsonObject
                if (row.trialOutcome == "interrupted") {
                    assertEquals("true", parsed["interrupted"]?.jsonPrimitive?.content)
                }
                if (row.trialOutcome == "baseline_zero_runnable") {
                    assertEquals("baseline-failed", parsed["evaluation"]?.jsonPrimitive?.content)
                    assertNotNull(parsed["baseline_failure"])
                }
            }
            OutputFormat.JSONL -> {
                val summaryLine = rendered.trim().lines().last()
                val parsed = json.parseToJsonElement(summaryLine).jsonObject
                if (row.trialOutcome == "interrupted") {
                    assertEquals("true", parsed["interrupted"]?.jsonPrimitive?.content)
                }
                if (row.trialOutcome == "baseline_zero_runnable") {
                    assertEquals("baseline-failed", parsed["evaluation"]?.jsonPrimitive?.content)
                }
            }
            else -> Unit
        }
    }
}
