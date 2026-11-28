package tmt.kotlin.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.io.File
import java.util.stream.Stream

class ComparisonAnalysisPictTest {
    data class PictRow(
        val operator: ComparisonOp,
        val observedMask: String,
        val mutationKind: String,
        val domainConstraint: String,
        val mode: String,
    )

    companion object {
        @JvmStatic
        fun pictRows(): Stream<PictRow> {
            val file = File("verification/pict/comparison-analysis.tsv")
            require(file.exists()) { "Missing PICT table: ${file.absolutePath}" }
            val lines = file.readLines().filter { it.isNotBlank() }
            return lines.drop(1).map { line ->
                val cols = line.split("\t")
                PictRow(
                    operator = ComparisonOp.valueOf(cols[0]),
                    observedMask = cols[1],
                    mutationKind = cols[2],
                    domainConstraint = cols[3],
                    mode = cols[4],
                )
            }.stream()
        }
    }

    @ParameterizedTest
    @MethodSource("pictRows")
    fun `pict comparison analysis preserves soundness across all combinations`(row: PictRow) {
        val threshold = 100L
        val obs = buildObservation(row.observedMask, threshold)
        val constraint = when (row.domainConstraint) {
            "NON_NEGATIVE" -> DomainConstraint.NonNegative
            "BITMASK_EVEN" -> DomainConstraint.BitMask(0xFFFE)
            "MODULO_10" -> DomainConstraint.Modulo(10)
            else -> DomainConstraint.Unconstrained
        }

        // Verify soundness against concrete observed values represented by the mask
        val concreteSamples = concreteSamplesForMask(row.observedMask, threshold)
        when (row.mutationKind) {
            "BOUNDARY" -> {
                val swapped = row.operator.boundarySwap()
                assertNotNull(swapped, "Ordered operator ${row.operator} must have boundary swap")
                val pruned = ComparisonAnalysis.isEquivalentOnObservedMask(row.operator, swapped!!, obs.orderMask)
                val actuallyEqualOnSamples = concreteSamples.all { x ->
                    row.operator.evalLong(x, threshold) == swapped.evalLong(x, threshold)
                }
                if (pruned) {
                    assertTrue(actuallyEqualOnSamples, "Unsound boundary pruning for $row")
                }
            }
            "NEGATION" -> {
                val negated = row.operator.negate()
                val pruned = ComparisonAnalysis.isEquivalentOnObservedMask(row.operator, negated, obs.orderMask)
                if (obs.orderMask != 0) {
                    assertFalse(pruned, "Negation can never be equivalent on non-empty observations")
                }
            }
            "THRESHOLD_MINUS" -> {
                val mutated = threshold - 1L
                val pruned = ComparisonAnalysis.isThresholdEquivalentOnObserved(row.operator, threshold, mutated, obs)
                val actuallyEqualOnSamples = concreteSamples.all { x ->
                    row.operator.evalLong(x, threshold) == row.operator.evalLong(x, mutated)
                }
                if (pruned) {
                    assertTrue(actuallyEqualOnSamples, "Unsound threshold-minus pruning for $row")
                }
                val (_, distinguishing) = ComparisonAnalysis.computeThresholdGap(
                    row.operator,
                    threshold,
                    mutated,
                    obs,
                    constraint,
                )
                if (distinguishing != null) {
                    assertTrue(constraint.isPossible(distinguishing), "Distinguishing value violates constraint for $row")
                }
            }
            "THRESHOLD_PLUS" -> {
                val mutated = threshold + 1L
                val pruned = ComparisonAnalysis.isThresholdEquivalentOnObserved(row.operator, threshold, mutated, obs)
                val actuallyEqualOnSamples = concreteSamples.all { x ->
                    row.operator.evalLong(x, threshold) == row.operator.evalLong(x, mutated)
                }
                if (pruned) {
                    assertTrue(actuallyEqualOnSamples, "Unsound threshold-plus pruning for $row")
                }
            }
            "MARGIN_MINUS" -> {
                val pruned = ComparisonAnalysis.isMarginEquivalentOnObserved(row.operator, -1L, obs)
                val actuallyEqualOnSamples = concreteSamples.all { x ->
                    row.operator.evalLong(x, threshold) == row.operator.evalLong(x, threshold - 1L)
                }
                if (pruned) {
                    assertTrue(actuallyEqualOnSamples, "Unsound margin-minus pruning for $row")
                }
            }
            "MARGIN_PLUS" -> {
                val pruned = ComparisonAnalysis.isMarginEquivalentOnObserved(row.operator, 1L, obs)
                val actuallyEqualOnSamples = concreteSamples.all { x ->
                    row.operator.evalLong(x, threshold) == row.operator.evalLong(x, threshold + 1L)
                }
                if (pruned) {
                    assertTrue(actuallyEqualOnSamples, "Unsound margin-plus pruning for $row")
                }
            }
        }
    }

    @Test
    fun `price ge 5000 with 4800 and 5000 computes exact interval 4801 to 5000`() {
        val obs = SiteObservation(
            siteId = 1,
            hitCount = 2,
            orderMask = ComparisonAnalysis.MASK_LT or ComparisonAnalysis.MASK_EQ,
            boolMask = ComparisonAnalysis.BOOL_FALSE or ComparisonAnalysis.BOOL_TRUE,
            minNonNegativeDiff = 0L, // 5000 - 5000
            maxNegativeDiff = -200L, // 4800 - 5000
            minLhs = 4800L,
            maxLhs = 5000L,
        )
        assertTrue(ComparisonAnalysis.isThresholdEquivalentOnObserved(ComparisonOp.GE, 5000L, 4999L, obs))
        assertFalse(ComparisonAnalysis.isThresholdEquivalentOnObserved(ComparisonOp.GE, 5000L, 5001L, obs))

        val (interval, distinguishing) = ComparisonAnalysis.computeThresholdGap(
            ComparisonOp.GE,
            5000L,
            4999L,
            obs,
        )
        assertEquals(ThresholdInterval("4801", "5000"), interval)
        assertEquals(4999L, distinguishing)
    }

    @Test
    fun `float comparison adjacent threshold synthesis handles finite and special values`() {
        val adj = ComparisonAnalysis.synthesizeAdjacentFloats(1.0)
        assertEquals(2, adj.size)
        assertTrue(adj[0] < 1.0)
        assertTrue(adj[1] > 1.0)
        assertTrue(ComparisonAnalysis.synthesizeAdjacentFloats(Double.NaN).isEmpty())
        assertTrue(ComparisonAnalysis.synthesizeAdjacentFloats(Double.POSITIVE_INFINITY).isEmpty())

        val obs = SiteObservation(
            siteId = 2,
            hitCount = 2,
            maxFloatLtRhs = 0.5,
            minFloatGtRhs = 2.0,
            observedEqualFloat = false,
            observedNaN = false,
        )
        assertTrue(ComparisonAnalysis.isFloatThresholdEquivalentOnObserved(ComparisonOp.GE, 1.0, adj[0], obs))
        assertTrue(ComparisonAnalysis.isFloatThresholdEquivalentOnObserved(ComparisonOp.GE, 1.0, adj[1], obs))

        val nanObs = obs.copy(observedNaN = true)
        assertFalse(ComparisonAnalysis.isFloatThresholdEquivalentOnObserved(ComparisonOp.GE, 1.0, adj[0], nanObs))
    }

    @Test
    fun `bitmask hole jumping proposes 16 instead of impossible 31 for flags and 0xF0 ge 0x20`() {
        val constraint = DomainConstraint.BitMask(0xF0L)
        val thresholds = ComparisonAnalysis.synthesizeAdjacentThresholds(ComparisonOp.GE, 0x20L, constraint)
        assertEquals(listOf(0x10L, 0x21L), thresholds)
    }

    private fun buildObservation(maskName: String, threshold: Long): SiteObservation {
        val samples = concreteSamplesForMask(maskName, threshold)
        if (samples.isEmpty()) return SiteObservation(siteId = 1, hitCount = 0)
        var orderMask = 0
        var minNonNeg: Long? = null
        var maxNeg: Long? = null
        for (x in samples) {
            val diff = x - threshold
            orderMask = orderMask or ComparisonAnalysis.orderClassMask(diff.compareTo(0L))
            if (diff >= 0L) {
                minNonNeg = if (minNonNeg == null) diff else minOf(minNonNeg, diff)
            } else {
                maxNeg = if (maxNeg == null) diff else maxOf(maxNeg, diff)
            }
        }
        return SiteObservation(
            siteId = 1,
            hitCount = samples.size.toLong(),
            orderMask = orderMask,
            minNonNegativeDiff = minNonNeg,
            maxNegativeDiff = maxNeg,
            minLhs = samples.minOrNull(),
            maxLhs = samples.maxOrNull(),
        )
    }

    private fun concreteSamplesForMask(maskName: String, threshold: Long): List<Long> = when (maskName) {
        "NONE" -> emptyList()
        "LT_ONLY" -> listOf(threshold - 10L)
        "EQ_ONLY" -> listOf(threshold)
        "GT_ONLY" -> listOf(threshold + 10L)
        "LT_EQ" -> listOf(threshold - 10L, threshold)
        "LT_GT" -> listOf(threshold - 10L, threshold + 10L)
        "EQ_GT" -> listOf(threshold, threshold + 10L)
        "ALL" -> listOf(threshold - 10L, threshold, threshold + 10L)
        else -> error("Unknown mask: $maskName")
    }
}
