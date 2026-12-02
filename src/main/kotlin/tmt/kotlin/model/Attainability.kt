package tmt.kotlin.model

/**
 * Models attainability constraints on the left-hand side of integer comparisons so
 * impossible values (e.g., negative collection sizes, cleared mask bits, non-multiples
 * of a shift, or out-of-range remainders) are skipped when proposing distinguishing inputs.
 */
sealed class DomainConstraint {
    abstract fun isPossible(value: Long): Boolean

    data object Unconstrained : DomainConstraint() {
        override fun isPossible(value: Long): Boolean = true
    }

    data object NonNegative : DomainConstraint() {
        override fun isPossible(value: Long): Boolean = value >= 0L
    }

    data class BitMask(val mask: Long) : DomainConstraint() {
        override fun isPossible(value: Long): Boolean = (value and mask.inv()) == 0L
    }

    data class LeftShift(val shift: Int) : DomainConstraint() {
        private val lowBitsMask: Long = if (shift <= 0) 0L else if (shift >= 63) -1L else (1L shl shift) - 1L

        override fun isPossible(value: Long): Boolean =
            if (shift <= 0) true else (value and lowBitsMask) == 0L
    }

    data class Modulo(val divisor: Long) : DomainConstraint() {
        override fun isPossible(value: Long): Boolean {
            if (divisor == 0L || divisor == Long.MIN_VALUE) return true
            val bound = kotlin.math.abs(divisor)
            return value > -bound && value < bound
        }
    }

    data class Range(val min: Long, val max: Long) : DomainConstraint() {
        override fun isPossible(value: Long): Boolean = value in min..max
    }

    data class Intersect(val constraints: List<DomainConstraint>) : DomainConstraint() {
        override fun isPossible(value: Long): Boolean = constraints.all { it.isPossible(value) }
    }

    /**
     * Returns the greatest value <= [from] (and >= [lowerBound] if given) that satisfies this constraint.
     */
    fun prevPossible(from: Long, lowerBound: Long? = null): Long? {
        if (lowerBound != null && from < lowerBound) return null
        if (isPossible(from)) return from

        when (this) {
            is Unconstrained -> return from
            is NonNegative -> return if (from < 0L) null else from
            is BitMask -> {
                val candidate = prevWithBitMask(from, mask) ?: return null
                return if (lowerBound != null && candidate < lowerBound) null else candidate
            }
            is LeftShift -> {
                if (shift <= 0) return from
                if (shift >= 63) {
                    val c = if (from >= 0L) 0L else Long.MIN_VALUE
                    return if (lowerBound != null && c < lowerBound) null else c
                }
                val step = 1L shl shift
                val rem = Math.floorMod(from, step)
                val c = from - rem
                return if (lowerBound != null && c < lowerBound) null else c
            }
            is Modulo -> {
                if (divisor == 0L || divisor == Long.MIN_VALUE) return from
                val bound = kotlin.math.abs(divisor)
                val c = when {
                    from >= bound -> bound - 1L
                    from <= -bound -> return null
                    else -> from
                }
                return if (lowerBound != null && c < lowerBound) null else c
            }
            is Range -> {
                val c = if (from > max) max else from
                if (c < min) return null
                return if (lowerBound != null && c < lowerBound) null else c
            }
            is Intersect -> {
                var cur = from
                val maxSteps = 4096
                var steps = 0
                while (steps < maxSteps) {
                    if (lowerBound != null && cur < lowerBound) return null
                    if (isPossible(cur)) return cur
                    var nextCur = cur
                    for (c in constraints) {
                        val p = c.prevPossible(nextCur, lowerBound) ?: return null
                        if (p < nextCur) nextCur = p
                    }
                    if (nextCur == cur) {
                        if (cur == Long.MIN_VALUE) return null
                        cur -= 1L
                    } else {
                        cur = nextCur
                    }
                    steps++
                }
                return null
            }
        }
    }

    /**
     * Returns the smallest value >= [from] (and <= [upperBound] if given) that satisfies this constraint.
     */
    fun nextPossible(from: Long, upperBound: Long? = null): Long? {
        if (upperBound != null && from > upperBound) return null
        if (isPossible(from)) return from

        when (this) {
            is Unconstrained -> return from
            is NonNegative -> {
                val c = if (from < 0L) 0L else from
                return if (upperBound != null && c > upperBound) null else c
            }
            is BitMask -> {
                val candidate = nextWithBitMask(from, mask) ?: return null
                return if (upperBound != null && candidate > upperBound) null else candidate
            }
            is LeftShift -> {
                if (shift <= 0) return from
                if (shift >= 63) {
                    val c = if (from <= Long.MIN_VALUE) Long.MIN_VALUE else if (from <= 0L) 0L else return null
                    return if (upperBound != null && c > upperBound) null else c
                }
                val step = 1L shl shift
                val rem = Math.floorMod(from, step)
                if (rem == 0L) return from
                val add = step - rem
                if (from > Long.MAX_VALUE - add) return null
                val c = from + add
                return if (upperBound != null && c > upperBound) null else c
            }
            is Modulo -> {
                if (divisor == 0L || divisor == Long.MIN_VALUE) return from
                val bound = kotlin.math.abs(divisor)
                val c = when {
                    from <= -bound -> -bound + 1L
                    from >= bound -> return null
                    else -> from
                }
                return if (upperBound != null && c > upperBound) null else c
            }
            is Range -> {
                val c = if (from < min) min else from
                if (c > max) return null
                return if (upperBound != null && c > upperBound) null else c
            }
            is Intersect -> {
                var cur = from
                val maxSteps = 4096
                var steps = 0
                while (steps < maxSteps) {
                    if (upperBound != null && cur > upperBound) return null
                    if (isPossible(cur)) return cur
                    var nextCur = cur
                    for (c in constraints) {
                        val n = c.nextPossible(nextCur, upperBound) ?: return null
                        if (n > nextCur) nextCur = n
                    }
                    if (nextCur == cur) {
                        if (cur == Long.MAX_VALUE) return null
                        cur += 1L
                    } else {
                        cur = nextCur
                    }
                    steps++
                }
                return null
            }
        }
    }

    companion object {
        fun fromTag(tag: String?): DomainConstraint {
            if (tag.isNullOrBlank()) return Unconstrained
            val parts = tag.split(";").mapNotNull { part ->
                val trimmed = part.trim()
                when {
                    trimmed == "non-negative" -> NonNegative
                    trimmed == "int32" -> Range(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())
                    trimmed.startsWith("mask:") -> trimmed.removePrefix("mask:").toLongOrNull()?.let { BitMask(it) }
                    trimmed.startsWith("shl:") -> trimmed.removePrefix("shl:").toIntOrNull()?.let { LeftShift(it) }
                    trimmed.startsWith("mod:") -> trimmed.removePrefix("mod:").toLongOrNull()?.let { Modulo(it) }
                    else -> null
                }
            }
            return when (parts.size) {
                0 -> Unconstrained
                1 -> parts[0]
                else -> Intersect(parts)
            }
        }

        private fun prevWithBitMask(from: Long, mask: Long): Long? {
            if ((from and mask.inv()) == 0L) return from
            // For non-negative mask and non-negative from, find highest offending bit
            if (mask >= 0L && from < 0L) return null
            if (mask >= 0L) {
                val bad = from and mask.inv()
                val highestBadBit = 63 - java.lang.Long.numberOfLeadingZeros(bad)
                val clearBelow = if (highestBadBit == 63) 0L else (-1L shl (highestBadBit + 1))
                val lowerFill = if (highestBadBit == 0) 0L else ((1L shl highestBadBit) - 1L) and mask
                return (from and clearBelow) or lowerFill
            }
            // Negative mask (sign bit allowed): fall back to bounded step search
            var cur = from
            for (i in 0 until 4096) {
                if ((cur and mask.inv()) == 0L) return cur
                if (cur == Long.MIN_VALUE) return null
                cur -= 1L
            }
            return null
        }

        private fun nextWithBitMask(from: Long, mask: Long): Long? {
            if ((from and mask.inv()) == 0L) return from
            if (mask >= 0L && from < 0L) return 0L
            if (mask >= 0L) {
                val bad = from and mask.inv()
                val highestBadBit = 63 - java.lang.Long.numberOfLeadingZeros(bad)
                // Find lowest bit > highestBadBit that is 1 in mask and 0 in from
                for (bit in (highestBadBit + 1)..62) {
                    val bitVal = 1L shl bit
                    if ((mask and bitVal) != 0L && (from and bitVal) == 0L) {
                        val upper = from and (-1L shl (bit + 1))
                        return upper or bitVal
                    }
                }
                return null
            }
            var cur = from
            for (i in 0 until 4096) {
                if ((cur and mask.inv()) == 0L) return cur
                if (cur == Long.MAX_VALUE) return null
                cur += 1L
            }
            return null
        }
    }
}
