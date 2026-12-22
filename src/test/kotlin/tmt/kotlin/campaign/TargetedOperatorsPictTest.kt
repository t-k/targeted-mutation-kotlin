package tmt.kotlin.campaign

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import tmt.kotlin.model.ProbeKind
import tmt.kotlin.model.ProbeSpec
import tmt.kotlin.model.SiteObservation
import java.io.File
import java.util.stream.Stream

class TargetedOperatorsPictTest {
    data class PictRow(
        val family: String,
        val obsState: String,
        val mode: String,
        val execPath: String,
    )

    companion object {
        @JvmStatic
        fun pictRows(): Stream<PictRow> {
            val file = File("verification/pict/targeted-operators.tsv")
            require(file.exists()) { "Missing PICT table: ${file.absolutePath}" }
            return file.readLines()
                .filter { it.isNotBlank() }
                .drop(1)
                .map { line ->
                    val c = line.split("\t")
                    PictRow(c[0], c[1], c[2], c[3])
                }.stream()
        }
    }

    @ParameterizedTest
    @MethodSource("pictRows")
    fun `extended targeted operators match Lean 4 pruning soundness`(row: PictRow) {
        val engine = CampaignEngine()
        val spec = when (row.family) {
            "ARITH_INT" -> ProbeSpec(siteId = 1, kind = ProbeKind.ARITHMETIC, mutantCode = "arith:+", diffBitIndex = 0)
            "BITWISE_INT" -> ProbeSpec(siteId = 1, kind = ProbeKind.BITWISE, mutantCode = "bit:or", diffBitIndex = 1)
            "LOGICAL_AND" -> ProbeSpec(siteId = 1, kind = ProbeKind.LOGICAL_AND, constraintTag = "pure-both", mutantCode = "logic:lhs")
            "LOGICAL_OR" -> ProbeSpec(siteId = 1, kind = ProbeKind.LOGICAL_OR, constraintTag = "pure-both", mutantCode = "logic:lhs")
            "CONDITION" -> ProbeSpec(siteId = 1, kind = ProbeKind.CONDITION, mutantCode = "cond:true", sideEffectFree = true)
            "ELVIS" -> ProbeSpec(siteId = 1, kind = ProbeKind.ELVIS, mutantCode = "elvis:rhs", diffBitIndex = 0, sideEffectFree = true)
            "RETURN_BOOL" -> ProbeSpec(siteId = 1, kind = ProbeKind.RETURN_VALUE, mutantCode = "ret:false", diffBitIndex = 1, sideEffectFree = true)
            else -> error("Unknown family: ${row.family}")
        }

        val obs = when (row.obsState) {
            "UNREACHED" -> SiteObservation(siteId = 1, hitCount = 0)
            "ALL_EQUIVALENT" -> when (row.family) {
                "CONDITION" -> SiteObservation(siteId = 1, hitCount = 3, boolMask = 2) // only true seen
                "RETURN_BOOL" -> SiteObservation(siteId = 1, hitCount = 3, diffMask = 0L) // bit 1 = 0
                "LOGICAL_AND", "LOGICAL_OR" -> SiteObservation(siteId = 1, hitCount = 3, orderMask = 5) // bit 1 = 0
                else -> SiteObservation(siteId = 1, hitCount = 3, diffMask = 0L)
            }
            "PARTIAL_DIFF", "ALL_DIFF" -> SiteObservation(
                siteId = 1,
                hitCount = 3,
                orderMask = 7,
                boolMask = 3,
                diffMask = 0x3FL,
            )
            "OVERFLOW_OR_ZERO_DIV" -> SiteObservation(
                siteId = 1,
                hitCount = 3,
                observedNaN = true,
                diffMask = 0L,
            )
            else -> error("Unknown obs state: ${row.obsState}")
        }

        val pruned = engine.isObservationEquivalent(spec, obs)
        when (row.obsState) {
            "OVERFLOW_OR_ZERO_DIV" -> assertFalse(pruned, "Overflow/zero-div must never be pruned: $row")
            "PARTIAL_DIFF", "ALL_DIFF" -> assertFalse(pruned, "Differing observations must not be pruned: $row")
            "ALL_EQUIVALENT" -> assertTrue(pruned, "All-equivalent observations must prune cleanly: $row")
        }
    }
}
