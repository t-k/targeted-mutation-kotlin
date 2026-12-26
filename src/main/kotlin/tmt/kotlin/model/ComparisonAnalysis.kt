package tmt.kotlin.model

import kotlin.math.nextDown
import kotlin.math.nextUp

/**
 * Soundness-preserving comparison observation analysis, interval arithmetic,
 * threshold synthesis, and variable-RHS margin synthesis.
 */
object ComparisonAnalysis {
    internal fun integerKey(spec: ProbeSpec): Triple<Int, ComparisonOp, Long>? {
        if (spec.kind != ProbeKind.INT_CONST_COMPARISON) return null
        var threshold = spec.rhsLongLiteral ?: return null
        val code = spec.mutantCode
        val op = when {
            code.startsWith("op:") -> ComparisonOp.entries.firstOrNull { it.symbol == code.substringAfter(':') } ?: return null
            code.startsWith("thresh:") -> {
                threshold = code.substringAfter(':').toLongOrNull() ?: return null
                spec.op
            }
            else -> return null
        }
        if (op == ComparisonOp.LE || op == ComparisonOp.GT) {
            if (threshold == Long.MAX_VALUE) return null
            return Triple(spec.siteId, op.boundarySwap()!!, threshold + 1)
        }
        return Triple(spec.siteId, op, threshold)
    }

    const val MASK_LT: Int = 1
    const val MASK_EQ: Int = 2
    const val MASK_GT: Int = 4

    const val BOOL_FALSE: Int = 1
    const val BOOL_TRUE: Int = 2

    fun orderClassMask(cmp: Int): Int = when {
        cmp < 0 -> MASK_LT
        cmp > 0 -> MASK_GT
        else -> MASK_EQ
    }

    /**
     * Returns true iff [original] and [mutated] evaluate to the exact same Boolean
     * for every order class recorded in [observedMask].
     */
    fun isEquivalentOnObservedMask(
        original: ComparisonOp,
        mutated: ComparisonOp,
        observedMask: Int,
    ): Boolean {
        if (observedMask == 0) return true
        if ((observedMask and MASK_LT) != 0 && original.evalOrderClass(-1) != mutated.evalOrderClass(-1)) {
            return false
        }
        if ((observedMask and MASK_EQ) != 0 && original.evalOrderClass(0) != mutated.evalOrderClass(0)) {
            return false
        }
        if ((observedMask and MASK_GT) != 0 && original.evalOrderClass(1) != mutated.evalOrderClass(1)) {
            return false
        }
        return true
    }

    /**
     * Checks whether mutating `lhs <op> threshold` to `lhs <op> mutatedThreshold`
     * produces the exact same Boolean outcome for all observed integer lhs values
     * summarized in [obs].
     */
    fun isThresholdEquivalentOnObserved(
        op: ComparisonOp,
        threshold: Long,
        mutatedThreshold: Long,
        obs: SiteObservation,
    ): Boolean {
        if (obs.hitCount == 0L) return true
        if (threshold == mutatedThreshold) return true

        val maxLt = obs.maxNegativeDiff?.let { safeAdd(threshold, it) }
        val minGe = obs.minNonNegativeDiff?.let { safeAdd(threshold, it) }

        return when (op) {
            ComparisonOp.GE, ComparisonOp.LT -> {
                // Boundary is at `threshold` (between threshold - 1 and threshold).
                // Original and mutated differ on lhs iff lhs is in [min(t, mt), max(t, mt) - 1].
                if (mutatedThreshold < threshold) {
                    // Distinguishing lhs in [mutatedThreshold, threshold - 1].
                    // Since maxLt is the largest observed lhs < threshold, no observed lhs is in this range iff maxLt < mutatedThreshold.
                    maxLt == null || maxLt < mutatedThreshold
                } else {
                    // Distinguishing lhs in [threshold, mutatedThreshold - 1].
                    // Since minGe is the smallest observed lhs >= threshold, no observed lhs is in this range iff minGe >= mutatedThreshold.
                    minGe == null || minGe >= mutatedThreshold
                }
            }
            ComparisonOp.GT, ComparisonOp.LE -> {
                // Boundary is between `threshold` and `threshold + 1`.
                // Distinguishing lhs in [min(t, mt) + 1, max(t, mt)].
                if (mutatedThreshold < threshold) {
                    // Distinguishing lhs in [mutatedThreshold + 1, threshold].
                    val eqObserved = (obs.orderMask and MASK_EQ) != 0
                    if (eqObserved) return false
                    maxLt == null || maxLt <= mutatedThreshold
                } else {
                    // Distinguishing lhs in [threshold + 1, mutatedThreshold].
                    // Need smallest observed lhs > threshold; if minGe == threshold, we cannot bound > threshold strictly without minGt.
                    // Conservatively return false unless minGe > mutatedThreshold.
                    minGe == null || minGe > mutatedThreshold
                }
            }
            ComparisonOp.EQ, ComparisonOp.NE -> {
                // Differs iff lhs == threshold or lhs == mutatedThreshold.
                if ((obs.orderMask and MASK_EQ) != 0) return false
                if (mutatedThreshold < threshold) {
                    maxLt == null || maxLt < mutatedThreshold
                } else {
                    minGe == null || minGe > mutatedThreshold
                }
            }
        }
    }

    /**
     * Checks whether mutating `lhs <op> rhs` to `lhs <op> (rhs + delta)` (delta in {-1, +1})
     * is equivalent on all observed pairs summarized by [obs].
     */
    fun isMarginEquivalentOnObserved(
        op: ComparisonOp,
        delta: Long,
        obs: SiteObservation,
    ): Boolean {
        if (obs.hitCount == 0L || delta == 0L) return true
        // diff = lhs - rhs. Mutated comparison tests lhs - (rhs + delta) = diff - delta against 0.
        return when (op) {
            ComparisonOp.GE, ComparisonOp.LT -> {
                if (delta < 0L) {
                    // Distinguishing diff in [delta, -1].
                    obs.maxNegativeDiff == null || obs.maxNegativeDiff < delta
                } else {
                    // Distinguishing diff in [0, delta - 1].
                    obs.minNonNegativeDiff == null || obs.minNonNegativeDiff >= delta
                }
            }
            ComparisonOp.GT, ComparisonOp.LE -> {
                if (delta < 0L) {
                    // Distinguishing diff in [delta + 1, 0].
                    if ((obs.orderMask and MASK_EQ) != 0) return false
                    obs.maxNegativeDiff == null || obs.maxNegativeDiff <= delta
                } else {
                    // Distinguishing diff in [1, delta].
                    obs.minNonNegativeDiff == null || obs.minNonNegativeDiff > delta
                }
            }
            ComparisonOp.EQ, ComparisonOp.NE -> false
        }
    }

    /**
     * Computes the closed interval of undistinguished integer thresholds for `lhs <op> threshold`,
     * and the nearest attainable distinguishing lhs value to test.
     */
    fun computeThresholdGap(
        op: ComparisonOp,
        threshold: Long,
        mutatedThreshold: Long,
        obs: SiteObservation,
        constraint: DomainConstraint = DomainConstraint.Unconstrained,
    ): Pair<ThresholdInterval?, Long?> {
        val maxLt = obs.maxNegativeDiff?.let { safeAdd(threshold, it) }
        val minGe = obs.minNonNegativeDiff?.let { safeAdd(threshold, it) }

        val interval: ThresholdInterval? = when (op) {
            ComparisonOp.GE, ComparisonOp.LT -> {
                val low = maxLt?.let { if (it == Long.MAX_VALUE) null else it + 1L }
                val high = minGe
                ThresholdInterval(low?.toString(), high?.toString())
            }
            ComparisonOp.GT, ComparisonOp.LE -> {
                val low = maxLt
                val high = if ((obs.orderMask and MASK_EQ) != 0) {
                    threshold
                } else {
                    minGe?.let { if (it == Long.MIN_VALUE) null else it - 1L }
                }
                ThresholdInterval(low?.toString(), high?.toString())
            }
            ComparisonOp.EQ, ComparisonOp.NE -> null
        }

        val distinguishing: Long? = when (op) {
            ComparisonOp.GE, ComparisonOp.LT -> {
                if (mutatedThreshold < threshold) {
                    // Need lhs in [mutatedThreshold, threshold - 1], nearest to threshold - 1
                    constraint.prevPossible(threshold - 1L, lowerBound = mutatedThreshold)
                } else {
                    // Need lhs in [threshold, mutatedThreshold - 1], nearest to threshold
                    constraint.nextPossible(threshold, upperBound = mutatedThreshold - 1L)
                }
            }
            ComparisonOp.GT, ComparisonOp.LE -> {
                if (mutatedThreshold < threshold) {
                    // Need lhs in [mutatedThreshold + 1, threshold], nearest to threshold
                    constraint.prevPossible(threshold, lowerBound = mutatedThreshold + 1L)
                } else {
                    // Need lhs in [threshold + 1, mutatedThreshold], nearest to threshold + 1
                    constraint.nextPossible(threshold + 1L, upperBound = mutatedThreshold)
                }
            }
            ComparisonOp.EQ, ComparisonOp.NE -> {
                if (constraint.isPossible(threshold)) threshold
                else if (constraint.isPossible(mutatedThreshold)) mutatedThreshold
                else null
            }
        }

        return interval to distinguishing
    }

    /**
     * Proposes nearest reachable adjacent integer thresholds for `lhs <op> threshold`,
     * jumping across impossible holes induced by [constraint].
     */
    fun synthesizeAdjacentThresholds(
        op: ComparisonOp,
        threshold: Long,
        constraint: DomainConstraint = DomainConstraint.Unconstrained,
    ): List<Long> {
        val result = mutableListOf<Long>()
        if (threshold > Long.MIN_VALUE) {
            val lower = when (op) {
                ComparisonOp.GE, ComparisonOp.LT -> {
                    // Distinguishing lhs is in [newT, threshold - 1]; pick largest possible lhs < threshold
                    constraint.prevPossible(threshold - 1L)
                }
                ComparisonOp.GT, ComparisonOp.LE -> {
                    // Distinguishing lhs is in [newT + 1, threshold].
                    // Find largest possible lhs <= threshold; if found, newT = lhs - 1 separates it.
                    val largestPossible = constraint.prevPossible(threshold)
                    if (largestPossible != null && largestPossible > Long.MIN_VALUE) {
                        largestPossible - 1L
                    } else {
                        null
                    }
                }
                ComparisonOp.EQ, ComparisonOp.NE -> constraint.prevPossible(threshold - 1L)
            }
            if (lower != null && lower != threshold) {
                result.add(lower)
            }
        }
        if (threshold < Long.MAX_VALUE) {
            val upper = when (op) {
                ComparisonOp.GE, ComparisonOp.LT -> {
                    // Distinguishing lhs is in [threshold, newT - 1]
                    val nextPossibleFromThreshold = constraint.nextPossible(threshold)
                    if (nextPossibleFromThreshold != null && nextPossibleFromThreshold < Long.MAX_VALUE) {
                        nextPossibleFromThreshold + 1L
                    } else {
                        null
                    }
                }
                ComparisonOp.GT, ComparisonOp.LE -> {
                    // Distinguishing lhs is in [threshold + 1, newT]
                    constraint.nextPossible(threshold + 1L)
                }
                ComparisonOp.EQ, ComparisonOp.NE -> constraint.nextPossible(threshold + 1L)
            }
            if (upper != null && upper != threshold) {
                result.add(upper)
            }
        }
        return result.distinct()
    }

    /**
     * Synthesizes IEEE-754 adjacent finite Double thresholds around [threshold].
     */
    fun synthesizeAdjacentFloats(threshold: Double): List<Double> {
        if (!threshold.isFinite()) return emptyList()
        val down = threshold.nextDown()
        val up = threshold.nextUp()
        return buildList {
            if (down.isFinite() && down != threshold) add(down)
            if (up.isFinite() && up != threshold) add(up)
        }
    }

    /**
     * Synthesizes IEEE-754 adjacent finite Float (32-bit) thresholds around [threshold].
     */
    fun synthesizeAdjacentFloats32(threshold: Float): List<Float> {
        if (!threshold.isFinite()) return emptyList()
        val down = threshold.nextDown()
        val up = threshold.nextUp()
        return buildList {
            if (down.isFinite() && down != threshold) add(down)
            if (up.isFinite() && up != threshold) add(up)
        }
    }

    fun isFloatThresholdEquivalentOnObserved(
        op: ComparisonOp,
        threshold: Double,
        mutatedThreshold: Double,
        obs: SiteObservation,
    ): Boolean {
        if (obs.hitCount == 0L) return true
        if (obs.observedNaN || !threshold.isFinite() || !mutatedThreshold.isFinite()) return false
        return when (op) {
            ComparisonOp.GE, ComparisonOp.LT -> {
                if (mutatedThreshold < threshold) {
                    obs.maxFloatLtRhs == null || obs.maxFloatLtRhs < mutatedThreshold
                } else {
                    !obs.observedEqualFloat && (obs.minFloatGtRhs == null || obs.minFloatGtRhs >= mutatedThreshold)
                }
            }
            ComparisonOp.GT, ComparisonOp.LE -> {
                if (mutatedThreshold < threshold) {
                    !obs.observedEqualFloat && (obs.maxFloatLtRhs == null || obs.maxFloatLtRhs <= mutatedThreshold)
                } else {
                    obs.minFloatGtRhs == null || obs.minFloatGtRhs > mutatedThreshold
                }
            }
            ComparisonOp.EQ, ComparisonOp.NE -> false
        }
    }

    private fun safeAdd(a: Long, b: Long): Long {
        return try {
            Math.addExact(a, b)
        } catch (_: ArithmeticException) {
            if (b > 0) Long.MAX_VALUE else Long.MIN_VALUE
        }
    }
}
