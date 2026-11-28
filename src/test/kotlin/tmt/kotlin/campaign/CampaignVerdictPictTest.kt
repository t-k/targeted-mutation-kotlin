package tmt.kotlin.campaign

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import tmt.kotlin.model.CampaignReport
import tmt.kotlin.model.EvidenceTag
import tmt.kotlin.model.Finding
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.MutationProfile
import java.io.File
import java.util.stream.Stream

class CampaignVerdictPictTest {
    data class PictRow(
        val profile: MutationProfile,
        val path: String,
        val outcome: String,
        val suppression: String,
        val audit: String,
    )

    companion object {
        @JvmStatic
        fun pictRows(): Stream<PictRow> {
            val file = File("verification/pict/campaign-verdict.tsv")
            require(file.exists()) { "Missing PICT table: ${file.absolutePath}" }
            return file.readLines()
                .filter { it.isNotBlank() }
                .drop(1)
                .map { line ->
                    val c = line.split("\t")
                    PictRow(
                        profile = MutationProfile.valueOf(c[0]),
                        path = c[1],
                        outcome = c[2],
                        suppression = c[3],
                        audit = c[4],
                    )
                }.stream()
        }
    }

    @ParameterizedTest
    @MethodSource("pictRows")
    fun `pict campaign verdict matrix satisfies accounting identities and exit codes`(
        row: PictRow,
        @TempDir tmp: File,
    ) {
        val evidence = when (row.path) {
            "OBSERVED_PRUNED" -> EvidenceTag.OBSERVED
            "PROBE_REPLAY" -> EvidenceTag.REPLAYED
            "SOURCE_REPLAY" -> EvidenceTag.SOURCE_REPLAY
            else -> EvidenceTag.REPLAYED
        }

        var timedOut = false
        var status = when (row.outcome) {
            "TESTS_PASSED_NO_FLIP" -> if (row.path == "SOURCE_REPLAY") FindingStatus.SOURCE_SURVIVOR else FindingStatus.INPUT_GAP
            "TESTS_PASSED_FLIPPED" -> if (row.path == "SOURCE_REPLAY") FindingStatus.SOURCE_SURVIVOR else FindingStatus.ASSERTION_GAP
            "TESTS_FAILED" -> FindingStatus.KILLED
            "BUILD_FAILED" -> FindingStatus.NON_VIABLE
            "TIMED_OUT_CONFIRMED" -> {
                timedOut = true
                FindingStatus.KILLED
            }
            "TIMED_OUT_UNCONFIRMED" -> FindingStatus.TIMEOUT
            "INVENTORY_DRIFT" -> FindingStatus.UNSTABLE
            else -> error("Unknown outcome: ${row.outcome}")
        }

        if (row.audit == "MISMATCH" && !status.isIncomplete) {
            status = FindingStatus.AUDIT_DISAGREEMENT
            timedOut = false
        }

        val inlineSup = if (row.suppression == "INLINE") "reason" else null
        val inBaseline = row.suppression == "BASELINE"
        val appliedSuppression = VerdictClassifier.applySuppression(status, inlineSup, inBaseline)

        val finding = Finding(
            id = "0123456789abcdef0123456789abcdef",
            status = status,
            evidence = evidence,
            file = "src/main/kotlin/Demo.kt",
            line = 10,
            column = 5,
            rule = "comparison-boundary",
            expression = "x >= 10",
            mutation = "x > 10",
            suppression = appliedSuppression,
            timedOut = timedOut,
        )

        val counts = VerdictClassifier.buildCounts(
            sites = 1,
            findings = listOf(finding),
            mutationReplays = if (row.path == "PROBE_REPLAY") 1 else 0,
            sourceRuns = if (row.path == "SOURCE_REPLAY") 1 else 0,
            avoided = if (row.path == "OBSERVED_PRUNED") 1 else 0,
            auditRuns = if (row.audit != "OFF") 1 else 0,
            resumed = if (row.path == "CHECKPOINT_RESUMED") 1 else 0,
        )
        counts.verifyIdentities()

        val exitCode = CampaignReport.computeExitCode(counts)
        when {
            status.isIncomplete -> {
                assertEquals(3, exitCode, "Incomplete verdict must exit 3 for $row")
                assertEquals(null, appliedSuppression, "Incomplete verdict must never be suppressed")
            }
            status.isGap && appliedSuppression == null -> assertEquals(2, exitCode, "Unsuppressed gap must exit 2 for $row")
            else -> assertEquals(0, exitCode, "Killed/non-viable/suppressed must exit 0 for $row")
        }

        val report = CampaignReport(
            profile = row.profile,
            exitCode = exitCode,
            counts = counts,
            findings = listOf(finding),
        )
        val baselineFile = File(tmp, "baseline.json")
        val written = BaselineStore.writeIfComplete(baselineFile, report)
        if (counts.incomplete > 0) {
            assertFalse(written, "Baseline must not be written when incomplete > 0")
            assertFalse(baselineFile.exists())
        } else {
            assertTrue(written)
            assertTrue(baselineFile.exists())
        }
    }
}
