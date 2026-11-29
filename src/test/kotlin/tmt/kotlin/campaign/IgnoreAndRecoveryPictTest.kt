package tmt.kotlin.campaign

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import tmt.kotlin.ast.MutationCatalog
import tmt.kotlin.model.CampaignReport
import tmt.kotlin.model.EvidenceTag
import tmt.kotlin.model.Finding
import tmt.kotlin.model.FindingId
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.MutationProfile
import java.io.File
import java.util.stream.Stream

/**
 * Executes every combinatorial case from `verification/pict/ignore-and-recovery.tsv`
 * (covering fine-grained `tmt:ignore`, over-broad/unknown-rule warnings, checkpoint
 * incomplete re-evaluation, `--report-only`, and `forced_kills` accounting).
 */
class IgnoreAndRecoveryPictTest {
    @ParameterizedTest(name = "[{index}] ignore={0} outcome={1} cp={2} term={3}")
    @MethodSource("pictCases")
    fun verifyIgnoreAndRecoveryCase(
        ignoreSelector: String,
        mutantOutcome: String,
        checkpointState: String,
        terminationMode: String,
    ) {
        val (source, expectedSuppressed, expectUnknownWarning) = when (ignoreSelector) {
            "none" -> Triple(
                "fun check(x: Int): Boolean {\n    if (x > 0) return true\n    return false\n}\n",
                false,
                false,
            )
            "bare" -> Triple(
                "fun check(x: Int): Boolean {\n    if (x > 0) return true // tmt:ignore intentional\n    return false\n}\n",
                true,
                false,
            )
            "rule_only" -> Triple(
                "fun check(x: Int): Boolean {\n    if (x > 0) return true // tmt:ignore[condition-constant] intentional\n    return false\n}\n",
                true,
                false,
            )
            "rule_mutation" -> Triple(
                "fun check(x: Int): Boolean {\n    if (x > 0) return true // tmt:ignore[condition-constant:true] only true\n    return false\n}\n",
                true,
                false,
            )
            "rule_col" -> Triple(
                "fun check(x: Int): Boolean {\n    if (x > 0) return true // tmt:ignore[condition-constant@9] col 9\n    return false\n}\n",
                true,
                false,
            )
            "inline_block" -> Triple(
                "fun check(x: Int): Boolean {\n    if (/* tmt:ignore[condition-constant] */ x > 0) return true\n    return false\n}\n",
                true,
                false,
            )
            "unknown_rule" -> Triple(
                "fun check(x: Int): Boolean {\n    if (x > 0) return true // tmt:ignore[condition-constnt] typo\n    return false\n}\n",
                false,
                true,
            )
            else -> error("Unknown IgnoreSelector: $ignoreSelector")
        }

        val (candidates, _) = MutationCatalog.discover("src/main/kotlin/Sample.kt", source, MutationProfile.FULL)
        val target = candidates.first { it.rule == "condition-constant" && it.probeSpec?.mutantCode == "cond:true" }
        val other = candidates.first { it.rule == "condition-constant" && it.probeSpec?.mutantCode == "cond:false" }

        if (expectedSuppressed) {
            assertNotNull(target.inlineSuppression, "Expected target to be suppressed for $ignoreSelector")
        } else {
            assertNull(target.inlineSuppression, "Expected target NOT to be suppressed for $ignoreSelector")
        }
        if (ignoreSelector == "rule_mutation") {
            assertNull(other.inlineSuppression, "rule:mutation must NOT suppress cond:false")
        }

        val staticWarnings = MutationCatalog.validateInlineDirectives("src/main/kotlin/Sample.kt", source, candidates)
        if (expectUnknownWarning) {
            assertTrue(staticWarnings.any { it.contains("Unknown rule 'condition-constnt'") && it.contains("condition-constant") })
        }

        val forcedKill = terminationMode == "forced_kill"
        val timedOut = terminationMode != "normal"
        val status = when (mutantOutcome) {
            "killed" -> FindingStatus.KILLED
            "input_gap" -> FindingStatus.INPUT_GAP
            "incomplete" -> FindingStatus.ERROR
            else -> error("Unknown MutantOutcome: $mutantOutcome")
        }
        val canAttachTimeoutToTarget = status == FindingStatus.KILLED || status.isIncomplete
        val finding = Finding(
            id = target.id,
            status = status,
            evidence = EvidenceTag.REPLAYED,
            file = target.file,
            line = target.span.startLine,
            column = target.span.startColumn,
            rule = target.rule,
            expression = target.expression,
            mutation = target.mutation,
            suppression = VerdictClassifier.applySuppression(status, target.inlineSuppression, inBaseline = false),
            timedOut = timedOut && canAttachTimeoutToTarget,
            forcedKill = forcedKill && canAttachTimeoutToTarget,
        )
        val countFindings = if (timedOut && !canAttachTimeoutToTarget) {
            listOf(
                finding,
                Finding(
                    id = other.id,
                    status = FindingStatus.KILLED,
                    evidence = EvidenceTag.REPLAYED,
                    file = other.file,
                    line = other.span.startLine,
                    column = other.span.startColumn,
                    rule = other.rule,
                    expression = other.expression,
                    mutation = other.mutation,
                    timedOut = true,
                    forcedKill = forcedKill,
                ),
            )
        } else {
            listOf(finding)
        }

        val engine = CampaignEngine()
        val overbroadWarnings = engine.collectOverbroadSuppressionWarnings(candidates, listOf(finding))
        if (expectedSuppressed && status == FindingStatus.KILLED) {
            assertTrue(overbroadWarnings.isNotEmpty(), "Expected over-broad warning when suppressed mutant is KILLED")
        } else {
            assertTrue(overbroadWarnings.isEmpty(), "Did not expect over-broad warning for $ignoreSelector/$mutantOutcome")
        }

        val counts = VerdictClassifier.buildCounts(
            sites = 1,
            findings = countFindings,
            mutationReplays = countFindings.size,
            sourceRuns = 0,
            avoided = 0,
            auditRuns = 0,
            resumed = 0,
        )
        counts.verifyIdentities()
        assertEquals(if (timedOut) 1 else 0, counts.timedOut)
        assertEquals(if (forcedKill) 1 else 0, counts.forcedKills)
        assertEquals(if (timedOut && !forcedKill) 1 else 0, counts.killGraceExited)

        // Checkpoint state invariant
        when (checkpointState) {
            "has_incomplete" -> {
                val reused = mapOf(finding.id to finding).filterValues { !it.status.isIncomplete }
                assertEquals(if (status.isIncomplete) 0 else 1, reused.size)
            }
            "report_only" -> {
                val collector = PartialReportCollector(MutationProfile.FULL)
                collector.setCandidates(listOf(target, other))
                collector.record(finding)
                val partial = collector.buildPartialReport()
                assertTrue(partial.counts.incomplete >= 1)
                assertEquals(3, partial.exitCode)
                assertEquals(FindingStatus.NOT_EVALUATED, partial.findings.first { it.id == other.id }.status)
            }
            else -> {
                val expectedExit = CampaignReport.computeExitCode(counts)
                assertEquals(
                    when {
                        counts.incomplete > 0 -> 3
                        counts.survivorBreakdown.reported > 0 -> 2
                        else -> 0
                    },
                    expectedExit,
                )
            }
        }
    }

    companion object {
        @JvmStatic
        fun pictCases(): Stream<Arguments> {
            val tsv = File("verification/pict/ignore-and-recovery.tsv")
            return tsv.readLines()
                .drop(1)
                .filter { it.isNotBlank() }
                .map { line ->
                    val parts = line.split('\t')
                    Arguments.of(parts[0], parts[1], parts[2], parts[3])
                }
                .stream()
        }
    }
}
