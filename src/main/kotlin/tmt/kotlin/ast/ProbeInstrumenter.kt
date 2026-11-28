package tmt.kotlin.ast

import tmt.kotlin.model.ComparisonOp
import tmt.kotlin.model.MutationCandidate
import tmt.kotlin.model.ProbeKind
import tmt.kotlin.model.SourceSpan

/**
 * Instruments Kotlin source files with runtime-switched targeted probes (`tmt_runtime.__TmtKotlinRuntime__`)
 * across comparisons, arithmetic, bitwise, short-circuiting logical (`&&`/`||`), `if` conditions,
 * and Elvis (`?:`) operators, plus an in-process JUnit Platform persistent worker (`__TmtKotlinWorker__`).
 */
object ProbeInstrumenter {
    data class TextEdit(val startOffset: Int, val endOffset: Int, val replacement: String)

    const val RUNTIME_FQN: String = "tmt_runtime.__TmtKotlinRuntime__"
    const val WORKER_FQN: String = "tmt_runtime.__TmtKotlinWorker__"

    fun applySourceEdit(sourceText: String, span: SourceSpan, replacementText: String): String {
        require(span.startOffset in 0..sourceText.length && span.endOffset in span.startOffset..sourceText.length) {
            "Invalid source span: $span for length ${sourceText.length}"
        }
        return buildString(sourceText.length - (span.endOffset - span.startOffset) + replacementText.length) {
            append(sourceText, 0, span.startOffset)
            append(replacementText)
            append(sourceText, span.endOffset, sourceText.length)
        }
    }

    /**
     * Instruments all non-overlapping probe sites in [sourceText].
     * When sites overlap (e.g., comparison inside `if (a >= b)` or inside `a && b`),
     * innermost/non-overlapping sites are selected cleanly so generated Kotlin always compiles.
     */
    fun instrumentFileQualified(
        sourceText: String,
        candidates: List<MutationCandidate>,
    ): Pair<String, Set<Int>> {
        val sites = candidates
            .mapNotNull { c -> c.probeSpec?.let { spec -> spec.siteId to (c.span to spec) } }
            .distinctBy { it.first }
            .sortedWith(compareBy<Pair<Int, Pair<SourceSpan, tmt.kotlin.model.ProbeSpec>>> { it.second.first.startOffset }
                .thenBy { it.second.first.endOffset })

        if (sites.isEmpty()) return sourceText to emptySet()

        // Prefer narrower (innermost) non-overlapping spans so comparison sites inside `&&`/`||` are preserved
        val nonOverlapping = mutableListOf<Pair<Int, Pair<SourceSpan, tmt.kotlin.model.ProbeSpec>>>()
        val sortedByLength = sites.sortedBy { it.second.first.endOffset - it.second.first.startOffset }
        for (site in sortedByLength) {
            val s = site.second.first
            val overlaps = nonOverlapping.any { existing ->
                val e = existing.second.first
                s.startOffset < e.endOffset && e.startOffset < s.endOffset
            }
            if (!overlaps) {
                nonOverlapping.add(site)
            }
        }

        val edits = nonOverlapping.map { (siteId, pair) ->
            val (span, spec) = pair
            val call = when (spec.kind) {
                ProbeKind.INT_CONST_COMPARISON,
                ProbeKind.INT_VAR_COMPARISON,
                ProbeKind.FLOAT_CONST_COMPARISON,
                ProbeKind.GENERIC_COMPARISON,
                -> "$RUNTIME_FQN.cmp($siteId, (${spec.lhsExpr}), (${spec.rhsExpr}), ${opCodeInt(spec.op)})"

                ProbeKind.ARITHMETIC ->
                    "$RUNTIME_FQN.arith($siteId, (${spec.lhsExpr}), (${spec.rhsExpr}), ${arithCodeInt(spec.opToken)})"

                ProbeKind.BITWISE ->
                    "$RUNTIME_FQN.bitwise($siteId, (${spec.lhsExpr}), (${spec.rhsExpr}), ${bitwiseCodeInt(spec.opToken)})"

                ProbeKind.LOGICAL_AND ->
                    "$RUNTIME_FQN.logicAnd($siteId, { ${spec.lhsExpr} }, { ${spec.rhsExpr} })"

                ProbeKind.LOGICAL_OR ->
                    "$RUNTIME_FQN.logicOr($siteId, { ${spec.lhsExpr} }, { ${spec.rhsExpr} })"

                ProbeKind.CONDITION ->
                    "$RUNTIME_FQN.cond($siteId) { ${spec.lhsExpr} }"

                ProbeKind.ELVIS ->
                    "$RUNTIME_FQN.elvis($siteId, { ${spec.lhsExpr} }) { ${spec.rhsExpr} }"
            }
            TextEdit(span.startOffset, span.endOffset, call)
        }

        val instrumented = applyEdits(sourceText, edits)
        val instrumentedIds = nonOverlapping.map { it.first }.toSet()
        return instrumented to instrumentedIds
    }

    private fun applyEdits(sourceText: String, edits: List<TextEdit>): String {
        val sorted = edits.sortedByDescending { it.startOffset }
        val sb = StringBuilder(sourceText)
        for (e in sorted) {
            sb.replace(e.startOffset, e.endOffset, e.replacement)
        }
        return sb.toString()
    }

    private fun opCodeInt(op: ComparisonOp): Int = when (op) {
        ComparisonOp.LT -> 0
        ComparisonOp.LE -> 1
        ComparisonOp.GT -> 2
        ComparisonOp.GE -> 3
        ComparisonOp.EQ -> 4
        ComparisonOp.NE -> 5
    }

    private fun arithCodeInt(token: String): Int = when (token) {
        "+" -> 0
        "-" -> 1
        "*" -> 2
        "/" -> 3
        "%" -> 4
        else -> 0
    }

    private fun bitwiseCodeInt(token: String): Int = when (token) {
        "and" -> 0
        "or" -> 1
        "xor" -> 2
        "shl" -> 3
        "shr" -> 4
        "ushr" -> 5
        else -> 0
    }

    fun generateRuntimeSource(): String = RUNTIME_SOURCE

    private val RUNTIME_SOURCE: String = """
        @file:Suppress("unused", "FunctionName", "ClassName", "UNUSED_PARAMETER", "UNCHECKED_CAST")

        package tmt_runtime

        import java.io.BufferedReader
        import java.io.File
        import java.io.InputStreamReader
        import java.io.PrintWriter
        import java.util.UUID
        import java.util.concurrent.ConcurrentHashMap
        import java.util.concurrent.atomic.AtomicBoolean

        object __TmtKotlinRuntime__ {
            @Volatile var mode: String = System.getenv("TMT_KOTLIN_MODE") ?: ""
            @Volatile var activeSite: Int = System.getenv("TMT_KOTLIN_ACTIVE_SITE")?.toIntOrNull() ?: -1
            @Volatile var mutantSpec: String = System.getenv("TMT_KOTLIN_MUTANT") ?: ""
            private val obsDirPath: String? = System.getenv("TMT_KOTLIN_OBS_DIR")
            private val replayDirPath: String? = System.getenv("TMT_KOTLIN_REPLAY_DIR")
            private val jvmTag: String = "jvm-${'$'}{ProcessHandle.current().pid()}-${'$'}{UUID.randomUUID().toString().take(8)}"

            private class SiteStats {
                var hitCount: Long = 0L
                var orderMask: Int = 0
                var boolMask: Int = 0
                var minNonNegDiff: Long? = null
                var maxNegDiff: Long? = null
                var minLhs: Long? = null
                var maxLhs: Long? = null
                var maxFloatLtRhs: Double? = null
                var minFloatGtRhs: Double? = null
                var observedEqualFloat: Boolean = false
                var observedNaN: Boolean = false
                var diffMask: Long = 0L
                val tests: LinkedHashSet<String> = LinkedHashSet()
                val testClasses: LinkedHashSet<String> = LinkedHashSet()
            }

            private val stats = ConcurrentHashMap<Int, SiteStats>()
            private val activated = AtomicBoolean(false)
            private val infected = AtomicBoolean(false)
            private val flippedTests = ConcurrentHashMap.newKeySet<String>()

            init {
                if (mode == "trace" || mode == "replay") {
                    Runtime.getRuntime().addShutdownHook(Thread { flush() })
                }
            }

            fun configureInProcessReplay(siteId: Int, mutant: String) {
                mode = "replay"
                activeSite = siteId
                mutantSpec = mutant
                activated.set(false)
                infected.set(false)
                flippedTests.clear()
            }

            fun snapshotReplayState(): Triple<Boolean, Boolean, List<String>> =
                Triple(activated.get(), infected.get(), flippedTests.sorted())

            // --- Comparison probes (type-preserving overloads) ---
            fun cmp(siteId: Int, lhs: Int, rhs: Int, opCode: Int): Boolean {
                val orig = evalInt(lhs, rhs, opCode)
                if (mode == "trace") {
                    recordLong(siteId, lhs.toLong(), rhs.toLong(), orig, overflowRisk = (rhs == Int.MAX_VALUE || rhs == Int.MIN_VALUE))
                    return orig
                }
                if (mode == "replay" && siteId == activeSite) {
                    activated.set(true)
                    val mut = evalMutatedInt(lhs, rhs, opCode, mutantSpec)
                    if (mut != orig) markInfected()
                    return mut
                }
                return orig
            }

            fun cmp(siteId: Int, lhs: Long, rhs: Long, opCode: Int): Boolean {
                val orig = evalLong(lhs, rhs, opCode)
                if (mode == "trace") {
                    recordLong(siteId, lhs, rhs, orig, overflowRisk = (rhs == Long.MAX_VALUE || rhs == Long.MIN_VALUE))
                    return orig
                }
                if (mode == "replay" && siteId == activeSite) {
                    activated.set(true)
                    val mut = evalMutatedLong(lhs, rhs, opCode, mutantSpec)
                    if (mut != orig) markInfected()
                    return mut
                }
                return orig
            }

            fun cmp(siteId: Int, lhs: Long, rhs: Int, opCode: Int): Boolean = cmp(siteId, lhs, rhs.toLong(), opCode)
            fun cmp(siteId: Int, lhs: Int, rhs: Long, opCode: Int): Boolean = cmp(siteId, lhs.toLong(), rhs, opCode)
            fun cmp(siteId: Int, lhs: Short, rhs: Int, opCode: Int): Boolean = cmp(siteId, lhs.toInt(), rhs, opCode)
            fun cmp(siteId: Int, lhs: Byte, rhs: Int, opCode: Int): Boolean = cmp(siteId, lhs.toInt(), rhs, opCode)

            fun cmp(siteId: Int, lhs: Double, rhs: Double, opCode: Int): Boolean = cmpDoubleImpl(siteId, lhs, rhs, opCode)
            fun cmp(siteId: Int, lhs: Double, rhs: Int, opCode: Int): Boolean = cmpDoubleImpl(siteId, lhs, rhs.toDouble(), opCode)
            fun cmp(siteId: Int, lhs: Int, rhs: Double, opCode: Int): Boolean = cmpDoubleImpl(siteId, lhs.toDouble(), rhs, opCode)
            fun cmp(siteId: Int, lhs: Double, rhs: Long, opCode: Int): Boolean = cmpDoubleImpl(siteId, lhs, rhs.toDouble(), opCode)
            fun cmp(siteId: Int, lhs: Long, rhs: Double, opCode: Int): Boolean = cmpDoubleImpl(siteId, lhs.toDouble(), rhs, opCode)
            fun cmp(siteId: Int, lhs: Float, rhs: Float, opCode: Int): Boolean = cmpDoubleImpl(siteId, lhs.toDouble(), rhs.toDouble(), opCode)
            fun cmp(siteId: Int, lhs: Float, rhs: Int, opCode: Int): Boolean = cmpDoubleImpl(siteId, lhs.toDouble(), rhs.toDouble(), opCode)
            fun cmp(siteId: Int, lhs: Int, rhs: Float, opCode: Int): Boolean = cmpDoubleImpl(siteId, lhs.toDouble(), rhs.toDouble(), opCode)
            fun cmp(siteId: Int, lhs: Float, rhs: Double, opCode: Int): Boolean = cmpDoubleImpl(siteId, lhs.toDouble(), rhs, opCode)
            fun cmp(siteId: Int, lhs: Double, rhs: Float, opCode: Int): Boolean = cmpDoubleImpl(siteId, lhs, rhs.toDouble(), opCode)

            fun <T : Comparable<T>> cmp(siteId: Int, lhs: T, rhs: T, opCode: Int): Boolean {
                val c = lhs.compareTo(rhs)
                val orig = evalOrder(c, opCode)
                if (mode == "trace") {
                    val s = stats.computeIfAbsent(siteId) { SiteStats() }
                    synchronized(s) {
                        s.hitCount++
                        s.orderMask = s.orderMask or (if (c < 0) 1 else if (c > 0) 4 else 2)
                        s.boolMask = s.boolMask or (if (orig) 2 else 1)
                        recordCaller(s)
                    }
                    return orig
                }
                if (mode == "replay" && siteId == activeSite) {
                    activated.set(true)
                    val mutOp = parseOpCode(mutantSpec.removePrefix("op:")) ?: opCode
                    val mut = evalOrder(c, mutOp)
                    if (mut != orig) markInfected()
                    return mut
                }
                return orig
            }

            // --- Arithmetic probes (safe for div-by-zero exceptions and IEEE-754 signed zero) ---
            fun arith(siteId: Int, lhs: Int, rhs: Int, opCode: Int): Int {
                if (mode == "replay" && siteId == activeSite) {
                    activated.set(true)
                    val mutOp = parseArithCode(mutantSpec.removePrefix("arith:")) ?: opCode
                    val mut = evalArithInt(lhs, rhs, mutOp)
                    val origResult = runCatching { evalArithInt(lhs, rhs, opCode) }
                    if (origResult.isFailure || origResult.getOrNull() != mut) markInfected()
                    return mut
                }
                if (mode == "trace") {
                    val s = stats.computeIfAbsent(siteId) { SiteStats() }
                    synchronized(s) {
                        s.hitCount++
                        recordCaller(s)
                        if (rhs == 0) s.observedNaN = true
                    }
                    val orig = evalArithInt(lhs, rhs, opCode)
                    if (rhs != 0) {
                        synchronized(s) {
                            if (lhs + rhs != orig) s.diffMask = s.diffMask or (1L shl 0)
                            if (lhs - rhs != orig) s.diffMask = s.diffMask or (1L shl 1)
                            if (lhs * rhs != orig) s.diffMask = s.diffMask or (1L shl 2)
                            if (lhs / rhs != orig) s.diffMask = s.diffMask or (1L shl 3)
                            if (lhs % rhs != orig) s.diffMask = s.diffMask or (1L shl 4)
                        }
                    }
                    return orig
                }
                return evalArithInt(lhs, rhs, opCode)
            }

            fun arith(siteId: Int, lhs: Long, rhs: Long, opCode: Int): Long {
                if (mode == "replay" && siteId == activeSite) {
                    activated.set(true)
                    val mutOp = parseArithCode(mutantSpec.removePrefix("arith:")) ?: opCode
                    val mut = evalArithLong(lhs, rhs, mutOp)
                    val origResult = runCatching { evalArithLong(lhs, rhs, opCode) }
                    if (origResult.isFailure || origResult.getOrNull() != mut) markInfected()
                    return mut
                }
                if (mode == "trace") {
                    val s = stats.computeIfAbsent(siteId) { SiteStats() }
                    synchronized(s) {
                        s.hitCount++
                        recordCaller(s)
                        if (rhs == 0L) s.observedNaN = true
                    }
                    val orig = evalArithLong(lhs, rhs, opCode)
                    if (rhs != 0L) {
                        synchronized(s) {
                            if (lhs + rhs != orig) s.diffMask = s.diffMask or (1L shl 0)
                            if (lhs - rhs != orig) s.diffMask = s.diffMask or (1L shl 1)
                            if (lhs * rhs != orig) s.diffMask = s.diffMask or (1L shl 2)
                            if (lhs / rhs != orig) s.diffMask = s.diffMask or (1L shl 3)
                            if (lhs % rhs != orig) s.diffMask = s.diffMask or (1L shl 4)
                        }
                    }
                    return orig
                }
                return evalArithLong(lhs, rhs, opCode)
            }

            fun arith(siteId: Int, lhs: Double, rhs: Double, opCode: Int): Double {
                val orig = evalArithDouble(lhs, rhs, opCode)
                if (mode == "trace") {
                    val s = stats.computeIfAbsent(siteId) { SiteStats() }
                    val origBits = orig.toRawBits()
                    synchronized(s) {
                        s.hitCount++
                        if (lhs.isNaN() || rhs.isNaN() || rhs == 0.0) {
                            s.observedNaN = true
                        } else {
                            if ((lhs + rhs).toRawBits() != origBits) s.diffMask = s.diffMask or (1L shl 0)
                            if ((lhs - rhs).toRawBits() != origBits) s.diffMask = s.diffMask or (1L shl 1)
                            if ((lhs * rhs).toRawBits() != origBits) s.diffMask = s.diffMask or (1L shl 2)
                            if ((lhs / rhs).toRawBits() != origBits) s.diffMask = s.diffMask or (1L shl 3)
                            if ((lhs % rhs).toRawBits() != origBits) s.diffMask = s.diffMask or (1L shl 4)
                        }
                        recordCaller(s)
                    }
                    return orig
                }
                if (mode == "replay" && siteId == activeSite) {
                    activated.set(true)
                    val mutOp = parseArithCode(mutantSpec.removePrefix("arith:")) ?: opCode
                    val mut = evalArithDouble(lhs, rhs, mutOp)
                    if (mut.toRawBits() != orig.toRawBits()) markInfected()
                    return mut
                }
                return orig
            }

            fun arith(siteId: Int, lhs: Long, rhs: Int, opCode: Int): Long = arith(siteId, lhs, rhs.toLong(), opCode)
            fun arith(siteId: Int, lhs: Int, rhs: Long, opCode: Int): Long = arith(siteId, lhs.toLong(), rhs, opCode)
            fun arith(siteId: Int, lhs: Double, rhs: Int, opCode: Int): Double = arith(siteId, lhs, rhs.toDouble(), opCode)
            fun arith(siteId: Int, lhs: Int, rhs: Double, opCode: Int): Double = arith(siteId, lhs.toDouble(), rhs, opCode)
            fun arith(siteId: Int, lhs: Double, rhs: Long, opCode: Int): Double = arith(siteId, lhs, rhs.toDouble(), opCode)
            fun arith(siteId: Int, lhs: Long, rhs: Double, opCode: Int): Double = arith(siteId, lhs.toDouble(), rhs, opCode)
            fun arith(siteId: Int, lhs: Float, rhs: Float, opCode: Int): Float = arith(siteId, lhs.toDouble(), rhs.toDouble(), opCode).toFloat()
            fun arith(siteId: Int, lhs: Float, rhs: Int, opCode: Int): Float = arith(siteId, lhs.toDouble(), rhs.toDouble(), opCode).toFloat()
            fun arith(siteId: Int, lhs: Int, rhs: Float, opCode: Int): Float = arith(siteId, lhs.toDouble(), rhs.toDouble(), opCode).toFloat()
            fun arith(siteId: Int, lhs: Float, rhs: Long, opCode: Int): Float = arith(siteId, lhs.toDouble(), rhs.toDouble(), opCode).toFloat()
            fun arith(siteId: Int, lhs: Long, rhs: Float, opCode: Int): Float = arith(siteId, lhs.toDouble(), rhs.toDouble(), opCode).toFloat()
            fun arith(siteId: Int, lhs: Float, rhs: Double, opCode: Int): Double = arith(siteId, lhs.toDouble(), rhs, opCode)
            fun arith(siteId: Int, lhs: Double, rhs: Float, opCode: Int): Double = arith(siteId, lhs, rhs.toDouble(), opCode)

            // --- Bitwise probes ---
            fun bitwise(siteId: Int, lhs: Int, rhs: Int, opCode: Int): Int {
                val orig = evalBitwiseInt(lhs, rhs, opCode)
                if (mode == "trace") {
                    val s = stats.computeIfAbsent(siteId) { SiteStats() }
                    synchronized(s) {
                        s.hitCount++
                        if ((lhs and rhs) != orig) s.diffMask = s.diffMask or (1L shl 0)
                        if ((lhs or rhs) != orig) s.diffMask = s.diffMask or (1L shl 1)
                        if ((lhs xor rhs) != orig) s.diffMask = s.diffMask or (1L shl 2)
                        if ((lhs shl rhs) != orig) s.diffMask = s.diffMask or (1L shl 3)
                        if ((lhs shr rhs) != orig) s.diffMask = s.diffMask or (1L shl 4)
                        if ((lhs ushr rhs) != orig) s.diffMask = s.diffMask or (1L shl 5)
                        recordCaller(s)
                    }
                    return orig
                }
                if (mode == "replay" && siteId == activeSite) {
                    activated.set(true)
                    val mutOp = parseBitwiseCode(mutantSpec.removePrefix("bit:")) ?: opCode
                    val mut = evalBitwiseInt(lhs, rhs, mutOp)
                    if (mut != orig) markInfected()
                    return mut
                }
                return orig
            }

            fun bitwise(siteId: Int, lhs: Long, rhs: Long, opCode: Int): Long {
                val orig = evalBitwiseLong(lhs, rhs, opCode)
                if (mode == "trace") {
                    val s = stats.computeIfAbsent(siteId) { SiteStats() }
                    synchronized(s) {
                        s.hitCount++
                        val sh = rhs.toInt()
                        if ((lhs and rhs) != orig) s.diffMask = s.diffMask or (1L shl 0)
                        if ((lhs or rhs) != orig) s.diffMask = s.diffMask or (1L shl 1)
                        if ((lhs xor rhs) != orig) s.diffMask = s.diffMask or (1L shl 2)
                        if ((lhs shl sh) != orig) s.diffMask = s.diffMask or (1L shl 3)
                        if ((lhs shr sh) != orig) s.diffMask = s.diffMask or (1L shl 4)
                        if ((lhs ushr sh) != orig) s.diffMask = s.diffMask or (1L shl 5)
                        recordCaller(s)
                    }
                    return orig
                }
                if (mode == "replay" && siteId == activeSite) {
                    activated.set(true)
                    val mutOp = parseBitwiseCode(mutantSpec.removePrefix("bit:")) ?: opCode
                    val mut = evalBitwiseLong(lhs, rhs, mutOp)
                    if (mut != orig) markInfected()
                    return mut
                }
                return orig
            }

            fun bitwise(siteId: Int, lhs: Long, rhs: Int, opCode: Int): Long = bitwise(siteId, lhs, rhs.toLong(), opCode)

            // --- Short-circuiting logical probes (preserve exact side-effect evaluation order) ---
            fun logicAnd(siteId: Int, lhs: () -> Boolean, rhs: () -> Boolean): Boolean {
                if (mode == "replay" && siteId == activeSite) {
                    activated.set(true)
                    return when (mutantSpec) {
                        "logic:lhs" -> {
                            val a = lhs()
                            if (a) markInfected() // RHS skipped compared to `a && b`
                            a
                        }
                        "logic:rhs" -> {
                            markInfected()
                            rhs()
                        }
                        "logic:swap" -> {
                            val a = lhs()
                            if (a) {
                                markInfected()
                                true
                            } else {
                                val b = rhs()
                                if (b) markInfected()
                                b
                            }
                        }
                        else -> if (lhs()) rhs() else false
                    }
                }
                val a = lhs()
                val res = if (a) rhs() else false
                if (mode == "trace") {
                    val s = stats.computeIfAbsent(siteId) { SiteStats() }
                    synchronized(s) {
                        s.hitCount++
                        val bit = if (!a) 1 else if (!res) 2 else 4
                        s.orderMask = s.orderMask or bit
                        s.boolMask = s.boolMask or (if (res) 2 else 1)
                        recordCaller(s)
                    }
                }
                return res
            }

            fun logicOr(siteId: Int, lhs: () -> Boolean, rhs: () -> Boolean): Boolean {
                if (mode == "replay" && siteId == activeSite) {
                    activated.set(true)
                    return when (mutantSpec) {
                        "logic:lhs" -> {
                            val a = lhs()
                            if (!a) markInfected()
                            a
                        }
                        "logic:rhs" -> {
                            markInfected()
                            rhs()
                        }
                        "logic:swap" -> {
                            val a = lhs()
                            if (!a) {
                                markInfected()
                                false
                            } else {
                                val b = rhs()
                                if (!b) markInfected()
                                b
                            }
                        }
                        else -> if (lhs()) true else rhs()
                    }
                }
                val a = lhs()
                val res = if (a) true else rhs()
                if (mode == "trace") {
                    val s = stats.computeIfAbsent(siteId) { SiteStats() }
                    synchronized(s) {
                        s.hitCount++
                        val bit = if (a) 1 else if (res) 2 else 4
                        s.orderMask = s.orderMask or bit
                        s.boolMask = s.boolMask or (if (res) 2 else 1)
                        recordCaller(s)
                    }
                }
                return res
            }

            // --- Condition probe (lazy evaluation preserves side-effect semantics on cond:true / cond:false) ---
            fun cond(siteId: Int, expr: () -> Boolean): Boolean {
                if (mode == "replay" && siteId == activeSite) {
                    activated.set(true)
                    return when (mutantSpec) {
                        "cond:true" -> { markInfected(); true }
                        "cond:false" -> { markInfected(); false }
                        "cond:not" -> { markInfected(); !expr() }
                        else -> expr()
                    }
                }
                val value = expr()
                if (mode == "trace") {
                    val s = stats.computeIfAbsent(siteId) { SiteStats() }
                    synchronized(s) {
                        s.hitCount++
                        s.boolMask = s.boolMask or (if (value) 2 else 1)
                        recordCaller(s)
                    }
                }
                return value
            }

            // --- Elvis probe (never evaluates RHS during trace when LHS != null; never evaluates LHS during elvis:rhs replay) ---
            fun <T> elvis(siteId: Int, lhs: () -> T?, rhs: () -> T): T {
                if (mode == "replay" && siteId == activeSite) {
                    activated.set(true)
                    if (mutantSpec == "elvis:rhs") {
                        markInfected()
                        return rhs()
                    }
                    return lhs() ?: rhs()
                }
                val a = lhs()
                if (mode == "trace") {
                    val s = stats.computeIfAbsent(siteId) { SiteStats() }
                    synchronized(s) {
                        s.hitCount++
                        // Set diffMask bit 0 whenever a != null (only prune `a ?: b -> b` if a was ALWAYS null)
                        if (a != null) s.diffMask = s.diffMask or 1L
                        recordCaller(s)
                    }
                }
                return a ?: rhs()
            }

            private fun markInfected() {
                infected.set(true)
                currentTestName()?.let { flippedTests.add(it) }
            }

            private fun recordCaller(s: SiteStats) {
                val caller = currentTestCaller() ?: return
                if (s.tests.size < 32) s.tests.add(caller.first)
                if (s.testClasses.size < 64) s.testClasses.add(caller.second)
            }

            private fun cmpDoubleImpl(siteId: Int, l: Double, r: Double, opCode: Int): Boolean {
                val orig = evalDouble(l, r, opCode)
                if (mode == "trace") {
                    recordDouble(siteId, l, r, orig)
                    return orig
                }
                if (mode == "replay" && siteId == activeSite) {
                    activated.set(true)
                    val mut = evalMutatedDouble(l, r, opCode, mutantSpec)
                    if (mut != orig) markInfected()
                    return mut
                }
                return orig
            }

            private fun recordLong(siteId: Int, l: Long, r: Long, orig: Boolean, overflowRisk: Boolean) {
                val s = stats.computeIfAbsent(siteId) { SiteStats() }
                val cmp = l.compareTo(r)
                val diff = try {
                    Math.subtractExact(l, r)
                } catch (_: ArithmeticException) {
                    if (cmp >= 0) Long.MAX_VALUE else Long.MIN_VALUE
                }
                synchronized(s) {
                    s.hitCount++
                    if (overflowRisk) s.observedNaN = true
                    s.orderMask = s.orderMask or (if (cmp < 0) 1 else if (cmp > 0) 4 else 2)
                    s.boolMask = s.boolMask or (if (orig) 2 else 1)
                    if (diff >= 0L) {
                        val cur = s.minNonNegDiff
                        if (cur == null || diff < cur) s.minNonNegDiff = diff
                    } else {
                        val cur = s.maxNegDiff
                        if (cur == null || diff > cur) s.maxNegDiff = diff
                    }
                    val curMin = s.minLhs
                    if (curMin == null || l < curMin) s.minLhs = l
                    val curMax = s.maxLhs
                    if (curMax == null || l > curMax) s.maxLhs = l
                    recordCaller(s)
                }
            }

            private fun recordDouble(siteId: Int, l: Double, r: Double, orig: Boolean) {
                val s = stats.computeIfAbsent(siteId) { SiteStats() }
                synchronized(s) {
                    s.hitCount++
                    s.boolMask = s.boolMask or (if (orig) 2 else 1)
                    if (l.isNaN() || r.isNaN()) {
                        s.observedNaN = true
                    } else {
                        when {
                            l < r -> {
                                s.orderMask = s.orderMask or 1
                                val cur = s.maxFloatLtRhs
                                if (cur == null || l > cur) s.maxFloatLtRhs = l
                            }
                            l > r -> {
                                s.orderMask = s.orderMask or 4
                                val cur = s.minFloatGtRhs
                                if (cur == null || l < cur) s.minFloatGtRhs = l
                            }
                            else -> {
                                s.orderMask = s.orderMask or 2
                                s.observedEqualFloat = true
                            }
                        }
                    }
                    recordCaller(s)
                }
            }

            private fun evalOrder(cmp: Int, opCode: Int): Boolean = when (opCode) {
                0 -> cmp < 0
                1 -> cmp <= 0
                2 -> cmp > 0
                3 -> cmp >= 0
                4 -> cmp == 0
                5 -> cmp != 0
                else -> false
            }

            private fun evalInt(l: Int, r: Int, opCode: Int): Boolean = evalOrder(l.compareTo(r), opCode)
            private fun evalLong(l: Long, r: Long, opCode: Int): Boolean = evalOrder(l.compareTo(r), opCode)

            private fun evalDouble(l: Double, r: Double, opCode: Int): Boolean = when (opCode) {
                0 -> l < r
                1 -> l <= r
                2 -> l > r
                3 -> l >= r
                4 -> l == r
                5 -> l != r
                else -> false
            }

            private fun evalArithInt(l: Int, r: Int, opCode: Int): Int = when (opCode) {
                0 -> l + r
                1 -> l - r
                2 -> l * r
                3 -> l / r
                4 -> l % r
                else -> l + r
            }

            private fun evalArithLong(l: Long, r: Long, opCode: Int): Long = when (opCode) {
                0 -> l + r
                1 -> l - r
                2 -> l * r
                3 -> l / r
                4 -> l % r
                else -> l + r
            }

            private fun evalArithDouble(l: Double, r: Double, opCode: Int): Double = when (opCode) {
                0 -> l + r
                1 -> l - r
                2 -> l * r
                3 -> l / r
                4 -> l % r
                else -> l + r
            }

            private fun evalBitwiseInt(l: Int, r: Int, opCode: Int): Int = when (opCode) {
                0 -> l and r
                1 -> l or r
                2 -> l xor r
                3 -> l shl r
                4 -> l shr r
                5 -> l ushr r
                else -> l and r
            }

            private fun evalBitwiseLong(l: Long, r: Long, opCode: Int): Long = when (opCode) {
                0 -> l and r
                1 -> l or r
                2 -> l xor r
                3 -> l shl r.toInt()
                4 -> l shr r.toInt()
                5 -> l ushr r.toInt()
                else -> l and r
            }

            private fun evalMutatedInt(l: Int, r: Int, opCode: Int, spec: String): Boolean = when {
                spec.startsWith("op:") -> evalInt(l, r, parseOpCode(spec.removePrefix("op:")) ?: opCode)
                spec.startsWith("thresh:") -> {
                    val t = spec.removePrefix("thresh:").toLongOrNull() ?: r.toLong()
                    evalLong(l.toLong(), t, opCode)
                }
                spec.startsWith("margin:") -> {
                    val d = spec.removePrefix("margin:").toIntOrNull() ?: 0
                    evalInt(l, r + d, opCode)
                }
                else -> evalInt(l, r, opCode)
            }

            private fun evalMutatedLong(l: Long, r: Long, opCode: Int, spec: String): Boolean = when {
                spec.startsWith("op:") -> evalLong(l, r, parseOpCode(spec.removePrefix("op:")) ?: opCode)
                spec.startsWith("thresh:") -> {
                    val t = spec.removePrefix("thresh:").toLongOrNull() ?: r
                    evalLong(l, t, opCode)
                }
                spec.startsWith("margin:") -> {
                    val d = spec.removePrefix("margin:").toLongOrNull() ?: 0L
                    evalLong(l, r + d, opCode)
                }
                else -> evalLong(l, r, opCode)
            }

            private fun evalMutatedDouble(l: Double, r: Double, opCode: Int, spec: String): Boolean = when {
                spec.startsWith("op:") -> evalDouble(l, r, parseOpCode(spec.removePrefix("op:")) ?: opCode)
                spec.startsWith("fthresh:") -> {
                    val t = spec.removePrefix("fthresh:").toDoubleOrNull() ?: r
                    evalDouble(l, t, opCode)
                }
                spec.startsWith("thresh:") -> {
                    val t = spec.removePrefix("thresh:").toDoubleOrNull() ?: r
                    evalDouble(l, t, opCode)
                }
                else -> evalDouble(l, r, opCode)
            }

            private fun parseOpCode(sym: String): Int? = when (sym) {
                "<" -> 0; "<=" -> 1; ">" -> 2; ">=" -> 3; "==" -> 4; "!=" -> 5; else -> null
            }

            private fun parseArithCode(sym: String): Int? = when (sym) {
                "+" -> 0; "-" -> 1; "*" -> 2; "/" -> 3; "%" -> 4; else -> null
            }

            private fun parseBitwiseCode(sym: String): Int? = when (sym) {
                "and" -> 0; "or" -> 1; "xor" -> 2; "shl" -> 3; "shr" -> 4; "ushr" -> 5; else -> null
            }

            private fun currentTestName(): String? = currentTestCaller()?.first

            private fun currentTestCaller(): Pair<String, String>? {
                val trace = Thread.currentThread().stackTrace
                for (frame in trace) {
                    val cls = frame.className
                    if (cls.endsWith("Test") || cls.endsWith("Tests") || cls.endsWith("Spec") || cls.contains("Test${'$'}")) {
                        if (!cls.startsWith("org.junit.") && !cls.startsWith("org.gradle.") && !cls.startsWith("tmt_runtime.")) {
                            val topCls = cls.substringBefore('${'$'}')
                            return "${'$'}cls.${'$'}{frame.methodName}" to topCls
                        }
                    }
                }
                return null
            }

            private fun flush() {
                try {
                    if (mode == "trace" && !obsDirPath.isNullOrBlank()) {
                        val dir = File(obsDirPath)
                        dir.mkdirs()
                        val file = File(dir, "${'$'}jvmTag.tsv")
                        val sb = StringBuilder()
                        for ((siteId, s) in stats.entries.sortedBy { it.key }) {
                            synchronized(s) {
                                sb.append(siteId).append('\t')
                                    .append(s.hitCount).append('\t')
                                    .append(s.orderMask).append('\t')
                                    .append(s.boolMask).append('\t')
                                    .append(s.minNonNegDiff?.toString() ?: "").append('\t')
                                    .append(s.maxNegDiff?.toString() ?: "").append('\t')
                                    .append(s.minLhs?.toString() ?: "").append('\t')
                                    .append(s.maxLhs?.toString() ?: "").append('\t')
                                    .append(s.maxFloatLtRhs?.toString() ?: "").append('\t')
                                    .append(s.minFloatGtRhs?.toString() ?: "").append('\t')
                                    .append(s.observedEqualFloat).append('\t')
                                    .append(s.observedNaN).append('\t')
                                    .append(s.tests.joinToString(",")).append('\t')
                                    .append(s.diffMask).append('\t')
                                    .append(s.testClasses.joinToString(","))
                                    .append('\n')
                            }
                        }
                        file.writeText(sb.toString())
                    } else if (mode == "replay" && !replayDirPath.isNullOrBlank()) {
                        val dir = File(replayDirPath)
                        dir.mkdirs()
                        val file = File(dir, "${'$'}jvmTag.txt")
                        val content = buildString {
                            append("activated=").append(activated.get()).append('\n')
                            append("infected=").append(infected.get()).append('\n')
                            append("flippedTests=").append(flippedTests.sorted().joinToString(",")).append('\n')
                        }
                        file.writeText(content)
                    }
                } catch (_: Throwable) {
                }
            }
        }

        /**
         * Persistent in-process JUnit Platform worker invoked directly on the project's test classpath.
         * Uses reflection against `org.junit.platform.launcher.*` so target projects require zero extra dependencies.
         */
        object __TmtKotlinWorker__ {
            @JvmStatic
            fun main(args: Array<String>) {
                val launcherFactoryCls = Class.forName("org.junit.platform.launcher.core.LauncherFactory")
                val launcher = launcherFactoryCls.getMethod("create").invoke(null)
                val reqBuilderCls = Class.forName("org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder")
                val discoverySelectorsCls = Class.forName("org.junit.platform.engine.discovery.DiscoverySelectors")
                val listenerCls = Class.forName("org.junit.platform.launcher.TestExecutionListener")
                val launcherCls = Class.forName("org.junit.platform.launcher.Launcher")
                val requestCls = Class.forName("org.junit.platform.launcher.LauncherDiscoveryRequest")
                val selectClassMethod = discoverySelectorsCls.getMethod("selectClass", String::class.java)
                val executeMethod = launcherCls.getMethod(
                    "execute",
                    requestCls,
                    java.lang.reflect.Array.newInstance(listenerCls, 0).javaClass,
                )

                val reader = BufferedReader(InputStreamReader(System.`in`, Charsets.UTF_8))
                val out = PrintWriter(System.out, true)
                out.println("READY")

                while (true) {
                    val line = reader.readLine() ?: break
                    if (line == "QUIT") break
                    if (!line.startsWith("RUN\t")) continue
                    val parts = line.split('\t')
                    if (parts.size < 4) continue
                    val siteId = parts[1].toIntOrNull() ?: continue
                    val mutantSpec = parts[2]
                    val classNames = parts[3].split(',').filter { it.isNotBlank() }

                    __TmtKotlinRuntime__.configureInProcessReplay(siteId, mutantSpec)
                    val executed = java.util.concurrent.CopyOnWriteArrayList<String>()
                    val failed = java.util.concurrent.CopyOnWriteArrayList<String>()

                    val proxy = java.lang.reflect.Proxy.newProxyInstance(
                        listenerCls.classLoader,
                        arrayOf(listenerCls),
                    ) { _, method, mArgs ->
                        if (method.name == "executionFinished" && mArgs != null && mArgs.size == 2) {
                            val testId = mArgs[0]
                            val result = mArgs[1]
                            val isTest = testId.javaClass.getMethod("isTest").invoke(testId) as Boolean
                            val display = testId.javaClass.getMethod("getUniqueId").invoke(testId).toString()
                            val status = result.javaClass.getMethod("getStatus").invoke(result).toString()
                            if (isTest) {
                                executed.add(display)
                            }
                            // Capture both leaf test failures AND container (@BeforeAll/@AfterAll) failures
                            if (status == "FAILED") {
                                failed.add(display)
                            }
                        }
                        null
                    }

                    try {
                        val builder = reqBuilderCls.getMethod("request").invoke(null)
                        val selectorArrayType = java.lang.reflect.Array.newInstance(
                            Class.forName("org.junit.platform.engine.DiscoverySelector"),
                            classNames.size,
                        )
                        for (i in classNames.indices) {
                            java.lang.reflect.Array.set(selectorArrayType, i, selectClassMethod.invoke(null, classNames[i]))
                        }
                        builder.javaClass.getMethod("selectors", selectorArrayType.javaClass).invoke(builder, selectorArrayType)
                        val request = builder.javaClass.getMethod("build").invoke(builder)
                        val listeners = java.lang.reflect.Array.newInstance(listenerCls, 1)
                        java.lang.reflect.Array.set(listeners, 0, proxy)
                        executeMethod.invoke(launcher, request, listeners)

                        val (act, inf, flipped) = __TmtKotlinRuntime__.snapshotReplayState()
                        out.println("RESULT\t${'$'}{executed.size}\t${'$'}{failed.size}\t${'$'}act\t${'$'}inf\t${'$'}{flipped.joinToString(",")}")
                    } catch (t: Throwable) {
                        out.println("ERROR\t${'$'}{t.javaClass.simpleName}: ${'$'}{t.message?.replace('\n', ' ')}")
                    }
                }
            }
        }
    """.trimIndent() + "\n"
}
