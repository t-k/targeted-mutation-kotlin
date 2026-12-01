package tmt.kotlin.campaign

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.model.CampaignReport
import tmt.kotlin.model.EvidenceTag
import tmt.kotlin.model.Finding
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.report.ExplainResolution
import tmt.kotlin.report.OutputFormat
import tmt.kotlin.report.Reporters
import tmt.kotlin.runner.DiscoveredProject
import tmt.kotlin.runner.ProjectKind
import java.io.File
import java.nio.file.Path

/**
 * PICT-driven combinatorial verification for v0.3.1 cross-TMT fixes:
 * SARIF URI validation/encoding, finding ID visibility in human reports,
 * likely-equivalent tally & opt-in gating, checkpoint resume/invalidation,
 * and compact Markdown PR summaries.
 */
class V031CrossTmtPictTest {
    @Test
    fun `executes all 40 PICT combinations from v031-cross-tmt tsv`(@TempDir tempDir: Path) {
        val tsvFile = File("verification/pict/v031-cross-tmt.tsv")
        assertTrue(tsvFile.isFile, "Expected PICT table at ${tsvFile.path}")
        val lines = tsvFile.readLines().filter { it.isNotBlank() }
        val header = lines.first().split('\t')
        val rows = lines.drop(1)
        assertTrue(rows.size >= 35, "Expected >= 35 PICT rows, got ${rows.size}")

        val projDir = tempDir.resolve("proj").toFile().apply { mkdirs() }
        val srcFile = File(projDir, "src/main/kotlin/Calc.kt").apply {
            parentFile.mkdirs()
            writeText("fun f(x: Int) = x > 0\n")
        }
        val testFile = File(projDir, "src/test/kotlin/CalcTest.kt").apply {
            parentFile.mkdirs()
            writeText("class CalcTest\n")
        }
        val project = DiscoveredProject(
            rootDir = projDir,
            kind = ProjectKind.JVM_GRADLE,
            gradleExecutable = "gradle",
            defaultTestTask = "test",
            modulePath = null,
            mainSourceRoot = File(projDir, "src/main/kotlin"),
            kotlinSourceFiles = listOf(srcFile),
            testSourceFiles = listOf(testFile),
            projectName = "proj",
        )
        val engine = CampaignEngine()
        val srcMap = mapOf("src/main/kotlin/Calc.kt" to srcFile.readText())

        for ((idx, line) in rows.withIndex()) {
            val cols = line.split('\t')
            val map = header.zip(cols).toMap()
            val sarifPathKind = map.getValue("SarifPath")
            val gapKind = map.getValue("GapKind")
            val ignoreLikelyEquiv = map.getValue("IgnoreLikelyEquiv").toBoolean()
            val checkpointState = map.getValue("CheckpointState")
            val compactMd = map.getValue("MarkdownCompact").toBoolean()

            // 1. SARIF URI validation & encoding
            val samplePath = when (sarifPathKind) {
                "relative_clean" -> "src/main/kotlin/Calc.kt"
                "relative_special_chars" -> "src/transfer #1/a%20b?.kt"
                "relative_dot_segments" -> "./src/main/../main/kotlin/Calc.kt"
                "absolute_posix" -> "/etc/passwd"
                "windows_drive" -> "C:\\work\\Calc.kt"
                "unc_path" -> "\\\\server\\share\\Calc.kt"
                "escaping_dotdot" -> "src/../../outside.kt"
                else -> error("Unknown SarifPath: $sarifPathKind")
            }
            val expectSarifError = sarifPathKind in setOf("absolute_posix", "windows_drive", "unc_path", "escaping_dotdot")
            if (expectSarifError) {
                assertThrows(IllegalArgumentException::class.java, {
                    Reporters.encodeSarifUri(samplePath)
                }, "Row $idx: expected IllegalArgumentException for $samplePath")
            } else {
                val encoded = Reporters.encodeSarifUri(samplePath)
                assertFalse(encoded.startsWith("/"), "Row $idx: URI must be relative: $encoded")
                assertFalse(encoded.contains(".."), "Row $idx: URI must not contain '..': $encoded")
                if (sarifPathKind == "relative_special_chars") {
                    assertEquals("src/transfer%20%231/a%2520b%3F.kt", encoded, "Row $idx")
                } else if (sarifPathKind == "relative_dot_segments") {
                    assertEquals("src/main/kotlin/Calc.kt", encoded, "Row $idx")
                }
            }

            // 2. Gap classification, likely-equivalent gating, and human report IDs
            val findings = when (gapKind) {
                "none" -> listOf(
                    sampleFinding("id-killed-$idx", FindingStatus.KILLED, likelyEq = null),
                )
                "actionable_gap" -> listOf(
                    sampleFinding("id-gap-$idx", FindingStatus.INPUT_GAP, likelyEq = null),
                )
                "likely_equiv_gap" -> listOf(
                    sampleFinding("id-eq-$idx", FindingStatus.INPUT_GAP, likelyEq = "same runtime behavior"),
                )
                "weakened_test_likely_equiv" -> listOf(
                    sampleFinding("id-weak-$idx", FindingStatus.WEAKENED_TEST, likelyEq = "never ignorable"),
                )
                "mixed_actionable_and_equiv" -> listOf(
                    sampleFinding("id-act-$idx", FindingStatus.ASSERTION_GAP, likelyEq = null),
                    sampleFinding("id-eq2-$idx", FindingStatus.INPUT_GAP, likelyEq = "equivalent branch"),
                )
                else -> error("Unknown GapKind: $gapKind")
            }

            val (resumedCount, baselineSkip) = when (checkpointState) {
                "fresh" -> 0 to null
                "partial_resumed" -> 1 to null
                "all_resumed" -> findings.size to "checkpoint"
                "report_only" -> findings.size to "report-only"
                "option_changed" -> 0 to null
                else -> error("Unknown CheckpointState: $checkpointState")
            }

            val counts = VerdictClassifier.buildCounts(
                sites = findings.size,
                findings = findings,
                mutationReplays = if (baselineSkip == null) 1 else 0,
                sourceRuns = 0,
                avoided = 0,
                auditRuns = 0,
                resumed = resumedCount,
            )
            val exitCode = CampaignReport.computeExitCode(counts, ignoreLikelyEquivalent = ignoreLikelyEquiv)
            val expectedExit = when (gapKind) {
                "none" -> 0
                "actionable_gap", "weakened_test_likely_equiv", "mixed_actionable_and_equiv" -> 2
                "likely_equiv_gap" -> if (ignoreLikelyEquiv) 0 else 2
                else -> error("unreachable")
            }
            assertEquals(expectedExit, exitCode, "Row $idx: exitCode mismatch for $gapKind / ignore=$ignoreLikelyEquiv")

            val report = CampaignReport(
                profile = MutationProfile.TARGETED,
                exitCode = exitCode,
                counts = counts,
                findings = findings,
                baselineSkippedReason = baselineSkip,
            )

            // Verify Text & Markdown reports include full finding IDs, resume info, baseline skip, and compact details
            val text = Reporters.format(report, OutputFormat.TEXT)
            val md = Reporters.format(report, OutputFormat.MARKDOWN, compactMarkdown = compactMd)
            val visible = Reporters.visibleFindings(report)
            for (vf in visible) {
                assertTrue(text.contains("[${vf.id}]"), "Row $idx: text must contain finding ID ${vf.id}")
                assertTrue(md.contains("`${vf.id}`"), "Row $idx: markdown must contain finding ID ${vf.id}")
                val resolved = Reporters.resolveExplainTarget(report, vf.id)
                assertTrue(resolved is ExplainResolution.Matched && resolved.finding.id == vf.id, "Row $idx: explain must resolve ${vf.id}")
            }
            if (resumedCount > 0) {
                assertTrue(text.contains("$resumedCount resumed from checkpoint"), "Row $idx: text missing resumed count")
                assertTrue(md.contains("**Resumed (checkpoint):** $resumedCount"), "Row $idx: md missing resumed count")
            }
            if (baselineSkip != null) {
                assertTrue(text.contains("baseline test run skipped ($baselineSkip)"), "Row $idx: text missing baseline test run skipped")
                assertTrue(md.contains("**Baseline run:** skipped (`$baselineSkip`)"), "Row $idx: md missing baseline run skipped")
            }
            if (counts.survivorBreakdown.likelyEquivalent > 0) {
                assertTrue(text.contains("${counts.survivorBreakdown.likelyEquivalent} likely-equivalent"), "Row $idx: text missing likely-equivalent tally")
                assertTrue(md.contains("${counts.survivorBreakdown.likelyEquivalent} likely-equivalent"), "Row $idx: md missing likely-equivalent tally")
            }
            if (compactMd && visible.isNotEmpty()) {
                assertTrue(md.contains("<details>"), "Row $idx: compact markdown must include <details>")
                assertTrue(md.contains("<summary>Findings (${visible.size})</summary>"), "Row $idx: compact markdown summary")
            } else if (!compactMd) {
                assertFalse(md.contains("<details>"), "Row $idx: standard markdown must not wrap in <details>")
            }

            // 3. Checkpoint fingerprint invalidation on verdict-affecting option changes
            if (checkpointState == "option_changed") {
                val baseOpts = CampaignOptions(rootDir = projDir, timeoutSeconds = 60L, modulePath = null)
                val changedOpts = CampaignOptions(rootDir = projDir, timeoutSeconds = 120L, modulePath = ":core")
                val (fp1, comps1) = engine.computeContextFingerprintAndComponents(project, baseOpts, srcMap)
                val (fp2, comps2) = engine.computeContextFingerprintAndComponents(project, changedOpts, srcMap)
                assertFalse(fp1 == fp2, "Row $idx: fingerprint must change when timeout/module change")
                val cpFile = tempDir.resolve("cp-$idx.jsonl").toFile()
                CheckpointJournal(cpFile, fp1, comps1).append(findings.first())
                val loadRes = CheckpointJournal(cpFile, fp2, comps2).loadCompletedWithDiagnostics()
                assertTrue(loadRes.completed.isEmpty(), "Row $idx: mismatched checkpoint must not be reused")
                assertTrue(loadRes.mismatchReasons.any { it.contains("timeout") }, "Row $idx: expected timeout mismatch reason")
                assertTrue(loadRes.mismatchReasons.any { it.contains("module") }, "Row $idx: expected module mismatch reason")
            }
        }
    }

    private fun sampleFinding(id: String, status: FindingStatus, likelyEq: String?): Finding = Finding(
        id = id,
        status = status,
        evidence = EvidenceTag.OBSERVED,
        file = "src/main/kotlin/Calc.kt",
        line = 1,
        column = 17,
        endLine = 1,
        endColumn = 22,
        rule = "comparison-boundary",
        expression = "x > 0",
        mutation = "x >= 0",
        likelyEquivalentReason = likelyEq,
    )
}
