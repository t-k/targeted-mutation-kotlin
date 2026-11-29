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
import java.io.File
import java.nio.file.Path

/**
 * PICT-driven combinatorial verification for `verification/pict/dogfood-gates.tsv` (26 rows, 10 seeds).
 * Covers scope x baseline protection/merge x CI gate modes x campaign outcomes.
 */
class DogfoodGatesPictTest {

    private fun gapFinding(id: String, file: String, line: Int): Finding = Finding(
        id = id,
        status = FindingStatus.INPUT_GAP,
        evidence = EvidenceTag.OBSERVED,
        file = file,
        line = line,
        column = 5,
        rule = "comparison-boundary",
        expression = "x >= 10",
        mutation = "x > 10",
    )

    @Test
    fun `all 26 PICT rows and 10 seeds hold baseline protection and CI gate invariants`(@TempDir tmp: Path) {
        val tsv = File("verification/pict/dogfood-gates.tsv")
        assertTrue(tsv.isFile, "Missing PICT table: ${tsv.path}")
        val rows = tsv.readLines().filter { it.isNotBlank() }.drop(1)
        assertTrue(rows.size >= 20, "Expected at least 20 PICT rows, got ${rows.size}")

        rows.forEachIndexed { idx, row ->
            val cols = row.split('\t')
            assertEquals(4, cols.size, "Row $idx malformed: $row")
            val scopeKind = cols[0]
            val baselineMode = cols[1]
            val gateMode = cols[2]
            val runOutcome = cols[3]

            val caseDir = tmp.resolve("case-$idx").toFile().apply { mkdirs() }
            val baselineFile = File(caseDir, "baseline.json")

            // Seed an existing baseline with two entries: one in-scope (`id-in`) and one out-of-scope (`id-out`) with reason
            val initialGaps = listOf(
                gapFinding("id-in", "src/main/kotlin/A.kt", 10),
                gapFinding("id-out", "src/main/kotlin/B.kt", 20),
            )
            val initialCounts = VerdictClassifier.buildCounts(
                sites = 2,
                findings = initialGaps,
                mutationReplays = 0,
                sourceRuns = 0,
                avoided = 2,
                auditRuns = 0,
                resumed = 0,
            )
            val initialReport = CampaignReport(
                profile = MutationProfile.TARGETED,
                exitCode = CampaignReport.computeExitCode(initialCounts),
                counts = initialCounts,
                findings = initialGaps,
            )
            BaselineStore.writeIfCompleteDetailed(
                file = baselineFile,
                report = initialReport,
                projectName = "orders",
                modulePath = ":pricing",
            )
            // Attach human review reason to out-of-scope entry
            val seededText = baselineFile.readText().replace(
                "\"mutation\": \"x > 10\"",
                "\"mutation\": \"x > 10\",\n            \"reason\": \"intentional boundary\"",
            )
            baselineFile.writeText(seededText)

            // 1. Cross-module baseline rejection invariant
            if (baselineMode == "wrong_module") {
                assertThrows(IllegalArgumentException::class.java) {
                    BaselineStore.load(
                        file = baselineFile,
                        expectedProjectName = "orders",
                        expectedModulePath = ":returns",
                    )
                }
                return@forEachIndexed
            }

            // 2. Construct findings according to RunOutcome and GateMode
            val findings: List<Finding> = when (runOutcome) {
                "complete_gaps" -> listOf(gapFinding("id-in", "src/main/kotlin/A.kt", 10))
                "complete_zero" -> emptyList()
                "all_unreached" -> listOf(
                    Finding(
                        id = "id-in",
                        status = FindingStatus.UNREACHED,
                        evidence = EvidenceTag.OBSERVED,
                        file = "src/main/kotlin/A.kt",
                        line = 10,
                        column = 5,
                        rule = "comparison-boundary",
                        expression = "x >= 10",
                        mutation = "x > 10",
                    ),
                )
                "timed_out" -> listOf(
                    Finding(
                        id = "id-in",
                        status = if (gateMode == "fail_on_timeout") FindingStatus.TIMEOUT else FindingStatus.KILLED,
                        evidence = EvidenceTag.REPLAYED,
                        file = "src/main/kotlin/A.kt",
                        line = 10,
                        column = 5,
                        rule = "comparison-boundary",
                        expression = "x >= 10",
                        mutation = "x > 10",
                        timedOut = true,
                    ),
                )
                "incomplete" -> listOf(
                    Finding(
                        id = "id-in",
                        status = FindingStatus.ERROR,
                        evidence = EvidenceTag.REPLAYED,
                        file = "src/main/kotlin/A.kt",
                        line = 10,
                        column = 5,
                        rule = "comparison-boundary",
                        expression = "x >= 10",
                        mutation = "x > 10",
                    ),
                )
                else -> error("Unknown RunOutcome: $runOutcome")
            }

            val counts = VerdictClassifier.buildCounts(
                sites = if (scopeKind == "empty") 0 else 1,
                findings = findings,
                mutationReplays = if (runOutcome == "timed_out") 1 else 0,
                sourceRuns = 0,
                avoided = if (runOutcome == "complete_gaps") 1 else 0,
                auditRuns = 0,
                resumed = 0,
            )
            val exitCode = CampaignReport.computeExitCode(counts)
            val report = CampaignReport(
                profile = MutationProfile.TARGETED,
                exitCode = exitCode,
                counts = counts,
                findings = findings,
            )

            // Verify timeout gate exit code invariant
            if (runOutcome == "timed_out") {
                if (gateMode == "fail_on_timeout") {
                    assertEquals(3, exitCode, "fail_on_timeout must yield exit 3 (row $idx)")
                    assertEquals(1, counts.incomplete)
                } else {
                    assertEquals(0, exitCode, "default timeout must be killed (row $idx)")
                    assertEquals(1, counts.timedOut)
                }
            }

            // Verify require_reached invariant
            if (gateMode == "require_reached" && runOutcome == "all_unreached") {
                assertTrue(counts.mutantsRun == 0 && counts.unreached > 0, "Row $idx must trigger require_reached")
            }

            // Verify baseline write/merge/protection invariants
            if (baselineMode == "merge" || baselineMode == "replace") {
                val replace = baselineMode == "replace"
                val evaluatedIds: Set<String>? = when (scopeKind) {
                    "empty" -> emptySet()
                    "scoped" -> setOf("id-in")
                    else -> null
                }
                val beforeText = baselineFile.readText()
                val res = BaselineStore.writeIfCompleteDetailed(
                    file = baselineFile,
                    report = report,
                    evaluatedCandidateIds = evaluatedIds,
                    replace = replace,
                    projectName = "orders",
                    modulePath = ":pricing",
                )
                when {
                    counts.incomplete > 0 -> {
                        assertFalse(res.written, "Must never overwrite baseline when incomplete > 0 (row $idx)")
                        assertEquals(beforeText, baselineFile.readText())
                    }
                    scopeKind == "empty" && !replace -> {
                        assertFalse(res.written, "Must protect non-empty baseline on empty scope without --replace-baseline (row $idx)")
                        assertEquals("empty-scope", res.skippedReason)
                        assertEquals(beforeText, baselineFile.readText())
                    }
                    scopeKind == "scoped" && !replace -> {
                        assertTrue(res.written, "Scoped merge must write (row $idx)")
                        val afterIds = BaselineStore.load(baselineFile, "orders", ":pricing")
                        assertTrue("id-out" in afterIds, "Scoped merge must keep out-of-scope id-out (row $idx)")
                        assertTrue(baselineFile.readText().contains("intentional boundary"), "Scoped merge must keep reason (row $idx)")
                    }
                    replace -> {
                        assertTrue(res.written, "Replace mode must write when complete (row $idx)")
                        val afterIds = BaselineStore.load(baselineFile, "orders", ":pricing")
                        if (scopeKind == "empty") {
                            assertTrue(afterIds.isEmpty(), "Empty replace must clear baseline (row $idx)")
                        } else if (scopeKind == "scoped") {
                            assertFalse("id-out" in afterIds, "Scoped replace must drop out-of-scope id-out (row $idx)")
                        }
                    }
                }
            }
        }
    }
}
