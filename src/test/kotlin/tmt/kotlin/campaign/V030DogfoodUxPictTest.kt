package tmt.kotlin.campaign

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.ast.AutoSuppressedCandidate
import tmt.kotlin.ast.MutationCatalog
import tmt.kotlin.model.BaselineFailureInfo
import tmt.kotlin.model.CampaignReport
import tmt.kotlin.model.EvidenceTag
import tmt.kotlin.model.Finding
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.InlineIgnoreSelector
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.report.OutputFormat
import tmt.kotlin.report.Reporters
import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Path

/**
 * PICT-driven combinatorial verification for v0.3.0 dogfooding UX,
 * inline suppression selectors/aliases, report format consistency, and --emit-todos safety.
 */
class V030DogfoodUxPictTest {
    @Test
    fun `executes all 39 PICT combinations from v030-dogfood-ux tsv`(@TempDir tempDir: Path) {
        val tsvFile = File("verification/pict/v030-dogfood-ux.tsv")
        assertTrue(tsvFile.isFile, "Expected PICT table at ${tsvFile.path}")
        val lines = tsvFile.readLines().filter { it.isNotBlank() }
        val header = lines.first().split('\t')
        val rows = lines.drop(1)
        assertTrue(rows.size >= 30, "Expected >= 30 PICT rows, got ${rows.size}")

        for ((idx, line) in rows.withIndex()) {
            val cols = line.split('\t')
            val map = header.zip(cols).toMap()
            val selectorOrder = map.getValue("SelectorOrder")
            val aliasKind = map.getValue("AliasKind")
            val autoSuppressed = map.getValue("AutoSuppressed").toBoolean()
            val reportFormat = map.getValue("ReportFormat")
            val reportState = map.getValue("ReportState")
            val emitTodosMode = map.getValue("EmitTodosMode")

            // 1. Verify selector parsing & natural alias matching
            val (rule, form, mutText, mutantCode) = when (aliasKind) {
                "logical_op" -> listOf("logical-operator", "||", "a || b", "logic:swap")
                "elvis_op" -> listOf("elvis-operator", "?:", "fallback", "elvis:rhs")
                "null_eq" -> listOf("comparison-negation", "== null", "x == null", "op:==")
                "range_op" -> listOf("range-boundary", "until", "0 until n", "range:swap")
                "exact_code" -> listOf("comparison-boundary", ">", "x > 10", "op:>")
                else -> listOf("comparison-boundary", "", "x > 10", "op:>")
            }
            val rawSelector = when (selectorOrder) {
                "rule_only" -> rule
                "rule_colon_mut" -> "$rule:$form"
                "rule_at_col" -> "$rule@12"
                "rule_mut_at_col" -> "$rule:$form@12"
                "rule_at_col_mut" -> "$rule@12:$form"
                else -> error("Unknown SelectorOrder: $selectorOrder")
            }
            val parsedSel = InlineIgnoreSelector.parse(rawSelector)
            assertFalse(parsedSel.invalid, "Row $idx: selector '$rawSelector' must be valid")
            assertTrue(
                parsedSel.matches(rule = rule, mutation = mutText, mutantCode = mutantCode, column = 12),
                "Row $idx: selector '$rawSelector' must match ($rule, $mutText, $mutantCode, col=12)",
            )
            if (selectorOrder.contains("at_col")) {
                assertFalse(
                    parsedSel.matches(rule = rule, mutation = mutText, mutantCode = mutantCode, column = 99),
                    "Row $idx: column-scoped selector '$rawSelector' must not match col=99",
                )
            }

            // 2. Verify auto-suppressed redundant warning vs unmatched warning
            val src = "val y = x // tmt:ignore[$rawSelector] reason\n"
            val autoList = if (autoSuppressed) {
                listOf(
                    AutoSuppressedCandidate(
                        file = "src/A.kt",
                        line = 1,
                        column = 12,
                        rule = rule,
                        mutation = mutText,
                        mutantTag = mutantCode,
                        reason = "non-negative equivalent",
                    ),
                )
            } else {
                emptyList()
            }
            val warns = MutationCatalog.validateInlineDirectives("src/A.kt", src, emptyList(), false, autoList)
            assertEquals(1, warns.size, "Row $idx: expected 1 warning")
            if (autoSuppressed) {
                assertTrue(warns[0].contains("Redundant"), "Row $idx: expected Redundant warning, got: ${warns[0]}")
            } else {
                assertTrue(warns[0].contains("did not match"), "Row $idx: expected unmatched warning, got: ${warns[0]}")
            }

            // 3. Verify report rendering consistency across text / markdown / json
            val report = buildSyntheticReport(reportState)
            val fmt = OutputFormat.parse(reportFormat)!!
            val rendered = Reporters.format(report, fmt)
            when (reportState) {
                "baseline_failed" -> if (fmt == OutputFormat.MARKDOWN) {
                    assertTrue(rendered.contains("BASELINE FAILED"), "Row $idx: markdown must render BASELINE FAILED")
                }
                "interrupted" -> if (fmt == OutputFormat.MARKDOWN) {
                    assertTrue(rendered.contains("INTERRUPTED"), "Row $idx: markdown must render INTERRUPTED")
                }
                "gaps_with_unloaded" -> if (fmt == OutputFormat.TEXT || fmt == OutputFormat.MARKDOWN) {
                    assertTrue(rendered.contains("Unloaded.kt"), "Row $idx: must include unloaded file summary")
                }
            }

            // 4. Verify --emit-todos safety
            val todoTarget = tempDir.resolve("TodoRow$idx.kt").toFile()
            when (emitTodosMode) {
                "new_file" -> {
                    val res = Reporters.emitJunitTodos(report, todoTarget)
                    assertTrue(res.written && todoTarget.isFile, "Row $idx: expected new todo file written")
                }
                "existing_file" -> {
                    todoTarget.writeText("// existing\n")
                    var threw = false
                    try {
                        Reporters.emitJunitTodos(report, todoTarget)
                    } catch (_: FileAlreadyExistsException) {
                        threw = true
                    }
                    assertTrue(threw, "Row $idx: must refuse overwriting existing file")
                    assertEquals("// existing\n", todoTarget.readText())
                }
                "zero_gaps" -> {
                    val res = Reporters.emitJunitTodos(report, todoTarget)
                    assertFalse(res.written, "Row $idx: must skip creating file when 0 gaps")
                    assertFalse(todoTarget.exists(), "Row $idx: file must not exist when 0 gaps")
                }
            }
        }
    }

    private fun buildSyntheticReport(state: String): CampaignReport {
        if (state == "baseline_failed") {
            val counts = VerdictClassifier.buildCounts(0, emptyList(), 0, 0, 0, 0, 0)
            return CampaignReport(
                profile = MutationProfile.TARGETED,
                exitCode = 1,
                evaluation = "baseline-failed",
                counts = counts,
                findings = emptyList(),
                baselineFailure = BaselineFailureInfo(
                    task = ":test",
                    timedOut = false,
                    durationMs = 1234L,
                    executedTests = 5,
                    failedTests = listOf("DemoTest.fails"),
                    message = "Baseline failed",
                ),
            )
        }
        val findings = when (state) {
            "clean" -> listOf(
                Finding("k1", FindingStatus.KILLED, EvidenceTag.REPLAYED, "src/A.kt", 10, 5, rule = "comparison-boundary", expression = "x >= 0", mutation = "x > 0"),
            )
            "gaps_with_unloaded" -> listOf(
                Finding("g1", FindingStatus.INPUT_GAP, EvidenceTag.OBSERVED, "src/A.kt", 10, 5, rule = "comparison-boundary", expression = "x >= 5", mutation = "x > 5"),
                Finding("u1", FindingStatus.UNREACHED, EvidenceTag.OBSERVED, "src/Unloaded.kt", 3, 1, rule = "comparison-boundary", expression = "y >= 1", mutation = "y > 1"),
                Finding("u2", FindingStatus.UNREACHED, EvidenceTag.OBSERVED, "src/Unloaded.kt", 7, 1, rule = "comparison-boundary", expression = "z >= 2", mutation = "z > 2"),
            )
            "incomplete" -> listOf(
                Finding("g1", FindingStatus.ASSERTION_GAP, EvidenceTag.REPLAYED, "src/A.kt", 10, 5, rule = "comparison-boundary", expression = "x >= 5", mutation = "x > 5"),
                Finding("i1", FindingStatus.UNSTABLE, EvidenceTag.REPLAYED, "src/A.kt", 20, 5, rule = "comparison-boundary", expression = "y >= 1", mutation = "y > 1", detail = "drifted"),
            )
            "interrupted" -> listOf(
                Finding("n1", FindingStatus.NOT_EVALUATED, EvidenceTag.REPLAYED, "src/A.kt", 10, 5, rule = "comparison-boundary", expression = "x >= 5", mutation = "x > 5"),
            )
            else -> error("Unknown state: $state")
        }
        val counts = VerdictClassifier.buildCounts(findings.size, findings, 1, 0, 0, 0, 0)
        return CampaignReport(
            profile = MutationProfile.TARGETED,
            exitCode = CampaignReport.computeExitCode(counts),
            counts = counts,
            findings = findings,
            interrupted = if (state == "interrupted") true else null,
        )
    }
}
