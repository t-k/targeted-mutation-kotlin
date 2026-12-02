package tmt.kotlin.campaign

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import tmt.kotlin.model.CampaignReport
import tmt.kotlin.model.ComparisonInfo
import tmt.kotlin.model.EvidenceTag
import tmt.kotlin.model.Finding
import tmt.kotlin.model.FindingId
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.model.ThresholdInterval
import tmt.kotlin.model.WitnessSuggestion
import tmt.kotlin.report.OutputFormat
import tmt.kotlin.report.Reporters
import tmt.kotlin.runner.ProjectKind
import java.io.File
import java.util.stream.Stream

/**
 * PICT-driven combinatorial verification for v0.3.3 cross-TMT dogfooding hardening:
 * literal-preserving normalization, baseline metadata guards, SARIF properties/region,
 * unified capabilities, INPUT GAP reaching tests, and --emit-todos traceability.
 */
class V033CrossTmtHardeningPictTest {
    data class PictRow(
        val baselineEntryKind: String,
        val literalWhitespace: String,
        val sarifRegionKind: String,
        val findingKind: String,
        val profileKind: String,
    )

    companion object {
        @JvmStatic
        fun pictCases(): Stream<PictRow> {
            val file = File("verification/pict/v033-cross-tmt-hardening.tsv")
            require(file.isFile) { "Missing PICT table: ${file.absolutePath}" }
            val lines = file.readLines().filter { it.isNotBlank() }.drop(1)
            return lines.map { line ->
                val p = line.split('\t')
                PictRow(
                    baselineEntryKind = p[0],
                    literalWhitespace = p[1],
                    sarifRegionKind = p[2],
                    findingKind = p[3],
                    profileKind = p[4],
                )
            }.stream()
        }
    }

    @ParameterizedTest
    @MethodSource("pictCases")
    fun verifyCrossTmtHardeningRow(row: PictRow) {
        val (exprA, exprB) = when (row.literalWhitespace) {
            "double_quoted_spaces" -> "label == \"a b\"" to "label == \"a  b\""
            "raw_triple_quoted_spaces" -> "label == \"\"\"a b\"\"\"" to "label == \"\"\"a  b\"\"\""
            "char_literal_space" -> "sep == ' '" to "sep == '  '"
            else -> "price >= 5000" to "price   >=   5000"
        }
        val idA = FindingId.compute("src/main/kotlin/App.kt", "fn", "comparison-boundary", exprA, "price > 5000", 0)
        val idB = FindingId.compute("src/main/kotlin/App.kt", "fn", "comparison-boundary", exprB, "price > 5000", 0)
        if (row.literalWhitespace == "none") {
            assertEquals(idA, idB, "Outside literals, whitespace normalization must remain stable")
        } else {
            assertNotEquals(idA, idB, "Inside ${row.literalWhitespace}, whitespace must not be collapsed")
        }

        val status = when (row.findingKind) {
            "input_gap_with_tests" -> FindingStatus.INPUT_GAP
            "assertion_gap_with_tests" -> FindingStatus.ASSERTION_GAP
            "untested_change" -> FindingStatus.UNTESTED_CHANGE
            "incomplete_error" -> FindingStatus.ERROR
            else -> error("Unknown findingKind: ${row.findingKind}")
        }
        val rule = when (row.findingKind) {
            "untested_change" -> "git-revert"
            "incomplete_error" -> "comparison-boundary"
            else -> "integer-threshold"
        }
        val comparison = if (row.findingKind == "input_gap_with_tests" || row.findingKind == "assertion_gap_with_tests") {
            ComparisonInfo(lhs = "price", op = ">=", rhs = "5000")
        } else {
            null
        }
        val findingId = FindingId.compute("src/main/kotlin/App.kt", "fn", rule, exprA, "mutated", 0)

        val baselineIndex = when (row.baselineEntryKind) {
            "absent" -> BaselineIndex.EMPTY
            "legacy_id_only" -> BaselineIndex(ids = setOf(findingId))
            "matching_metadata" -> BaselineIndex(
                ids = setOf(findingId),
                entriesById = mapOf(
                    findingId to BaselineEntry(
                        id = findingId,
                        file = "src/main/kotlin/App.kt",
                        line = 10,
                        rule = rule,
                        expression = exprA,
                        mutation = "mutated",
                        comparison = comparison,
                    ),
                ),
            )
            "mismatched_expression" -> BaselineIndex(
                ids = setOf(findingId),
                entriesById = mapOf(
                    findingId to BaselineEntry(
                        id = findingId,
                        file = "src/main/kotlin/App.kt",
                        line = 10,
                        rule = rule,
                        expression = "otherExpr >= 10",
                        mutation = "mutated",
                        comparison = comparison,
                    ),
                ),
            )
            "mismatched_rule" -> BaselineIndex(
                ids = setOf(findingId),
                entriesById = mapOf(
                    findingId to BaselineEntry(
                        id = findingId,
                        file = "src/main/kotlin/App.kt",
                        line = 10,
                        rule = "different-rule",
                        expression = exprA,
                        mutation = "mutated",
                        comparison = comparison,
                    ),
                ),
            )
            "mismatched_comparison" -> BaselineIndex(
                ids = setOf(findingId),
                entriesById = mapOf(
                    findingId to BaselineEntry(
                        id = findingId,
                        file = "src/main/kotlin/App.kt",
                        line = 10,
                        rule = rule,
                        expression = exprA,
                        mutation = "mutated",
                        comparison = ComparisonInfo(lhs = "delayMinutes", op = ">=", rhs = "30"),
                    ),
                ),
            )
            else -> error("Unknown baselineEntryKind: ${row.baselineEntryKind}")
        }

        val matchRes = baselineIndex.checkMatch(
            id = findingId,
            file = "src/main/kotlin/App.kt",
            rule = rule,
            expression = exprA,
            mutation = "mutated",
            comparison = comparison,
        )
        when (row.baselineEntryKind) {
            "legacy_id_only", "matching_metadata" -> {
                assertTrue(matchRes.matched)
                assertNull(matchRes.mismatchReason)
            }
            "absent" -> {
                assertFalse(matchRes.matched)
                assertNull(matchRes.mismatchReason)
            }
            else -> {
                assertFalse(matchRes.matched, "Mismatched baseline metadata must not suppress finding")
                assertNotNull(matchRes.mismatchReason)
            }
        }

        val col = if (row.sarifRegionKind == "full_column") 12 else 0
        val endCol = if (row.sarifRegionKind == "full_column") 24 else 0
        val finding = Finding(
            id = findingId,
            status = status,
            evidence = EvidenceTag.OBSERVED,
            file = "src/main/kotlin/App.kt",
            line = 10,
            column = col,
            endLine = 10,
            endColumn = endCol,
            rule = rule,
            expression = exprA,
            mutation = "mutated",
            comparison = comparison,
            thresholdInterval = if (status == FindingStatus.INPUT_GAP) ThresholdInterval("4801", "5000") else null,
            distinguishingInput = if (status == FindingStatus.INPUT_GAP) "4999" else null,
            observedTests = if (row.findingKind.endsWith("_with_tests")) listOf("demo.AppTest.testBoundary") else emptyList(),
            suggestion = if (status == FindingStatus.INPUT_GAP) WitnessSuggestion("assertFalse(check(4999))", "add check") else null,
        )

        val profile = when (row.profileKind) {
            "targeted" -> MutationProfile.TARGETED
            "conventional" -> MutationProfile.CONVENTIONAL
            "full" -> MutationProfile.FULL
            "source_only" -> MutationProfile.SOURCE_ONLY
            else -> error("Unknown profileKind: ${row.profileKind}")
        }
        val caps = CampaignEngine.buildCapabilities(ProjectKind.JVM_GRADLE, CampaignOptions(File("."), profile = profile))
        assertEquals("gradle-jvm", caps.runner)
        assertEquals(profile != MutationProfile.SOURCE_ONLY, caps.operandRecording)
        assertEquals(profile == MutationProfile.TARGETED || profile == MutationProfile.FULL, caps.thresholdSynthesis)
        assertEquals(profile != MutationProfile.SOURCE_ONLY, caps.reachability)

        val counts = VerdictClassifier.buildCounts(
            sites = 1,
            findings = listOf(finding),
            mutationReplays = 0,
            sourceRuns = 0,
            avoided = 0,
            auditRuns = 0,
            resumed = 0,
        )
        val report = CampaignReport(
            profile = profile,
            capabilities = caps,
            exitCode = CampaignReport.computeExitCode(counts),
            counts = counts,
            findings = listOf(finding),
        )

        val sarifRoot = Json.parseToJsonElement(Reporters.format(report, OutputFormat.SARIF)).jsonObject
        val sarifResult = sarifRoot["runs"]!!.jsonArray[0].jsonObject["results"]!!.jsonArray[0].jsonObject
        val props = sarifResult["properties"]!!.jsonObject
        assertEquals(findingId, props["findingId"]!!.jsonPrimitive.content)
        assertEquals(rule, props["rule"]!!.jsonPrimitive.content)

        val region = sarifResult["locations"]!!.jsonArray[0].jsonObject["physicalLocation"]!!.jsonObject["region"]!!.jsonObject
        if (row.sarifRegionKind == "full_column") {
            assertEquals(12, region["startColumn"]!!.jsonPrimitive.content.toInt())
            assertEquals(24, region["endColumn"]!!.jsonPrimitive.content.toInt())
        } else {
            assertFalse("startColumn" in region, "Missing column must omit startColumn rather than emitting 0 or fake 1")
            assertFalse("endColumn" in region, "Missing column must omit endColumn")
        }

        val text = Reporters.format(report, OutputFormat.TEXT)
        if (row.sarifRegionKind == "missing_column") {
            assertFalse(text.contains("App.kt:10:0"), "Text output must not print :0 for unknown column")
        }
        if (status == FindingStatus.INPUT_GAP) {
            assertTrue(text.contains("reached by: demo.AppTest.testBoundary"))
            val msgText = sarifResult["message"]!!.jsonObject["text"]!!.jsonPrimitive.content
            assertTrue(msgText.contains("4801..5000"))
            assertTrue(msgText.contains("assertFalse(check(4999))"))
        }
    }
}
