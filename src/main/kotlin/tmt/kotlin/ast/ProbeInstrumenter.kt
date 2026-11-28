package tmt.kotlin.ast

import tmt.kotlin.model.ComparisonOp
import tmt.kotlin.model.MutationCandidate
import tmt.kotlin.model.ProbeKind
import tmt.kotlin.model.SourceSpan

/**
 * Instruments Kotlin source files with runtime-switched comparison probes (`__TmtKotlinRuntime__`)
 * and applies exact offset-based source edits inside isolated snapshots.
 */
object ProbeInstrumenter {
    data class TextEdit(val startOffset: Int, val endOffset: Int, val replacement: String)

    /**
     * Applies a single candidate edit to [sourceText] using exact byte/char offsets.
     */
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
     * Instruments all non-overlapping probe sites in [sourceText] for a single file.
     * Returns the instrumented source text and the set of site IDs successfully instrumented.
     */
    fun instrumentFile(
        sourceText: String,
        candidates: List<MutationCandidate>,
    ): Pair<String, Set<Int>> {
        // Deduplicate by siteId (multiple candidates share one probe site)
        val sites = candidates
            .mapNotNull { c -> c.probeSpec?.let { spec -> spec.siteId to (c.span to spec) } }
            .distinctBy { it.first }
            .sortedBy { it.second.first.startOffset }

        if (sites.isEmpty()) return sourceText to emptySet()

        // Filter out nested/overlapping spans (outermost wins)
        val nonOverlapping = mutableListOf<Pair<Int, Pair<SourceSpan, tmt.kotlin.model.ProbeSpec>>>()
        var lastEnd = -1
        for (site in sites) {
            val span = site.second.first
            if (span.startOffset >= lastEnd) {
                nonOverlapping.add(site)
                lastEnd = span.endOffset
            }
        }

        val edits = nonOverlapping.map { (siteId, pair) ->
            val (span, spec) = pair
            val opCode = opCodeInt(spec.op)
            val call = when (spec.kind) {
                ProbeKind.INT_CONST_COMPARISON, ProbeKind.INT_VAR_COMPARISON ->
                    "__TmtKotlinRuntime__.cmpNum($siteId, (${spec.lhsExpr}), (${spec.rhsExpr}), $opCode)"
                ProbeKind.FLOAT_CONST_COMPARISON ->
                    "__TmtKotlinRuntime__.cmpFloat($siteId, (${spec.lhsExpr}), (${spec.rhsExpr}), $opCode)"
                ProbeKind.GENERIC_COMPARISON ->
                    "__TmtKotlinRuntime__.cmpGeneric($siteId, (${spec.lhsExpr}), (${spec.rhsExpr}), $opCode)"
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

    /**
     * Generates the zero-dependency runtime helper Kotlin file injected into the isolated snapshot.
     * Placed in the root (unnamed) package so any Kotlin file can call `__TmtKotlinRuntime__` without imports,
     * OR in a dedicated package if needed (unnamed package is accessible from unnamed package; for packaged files,
     * we also support root-level import or explicit package — wait: in Kotlin, files inside a `package foo` CANNOT
     * reference classes in the root unnamed package! So we MUST put it in a named package like `tmt_runtime`
     * and call `tmt_runtime.__TmtKotlinRuntime__`!).
     */
    fun generateRuntimeSource(): String = RUNTIME_SOURCE

    const val RUNTIME_FQN: String = "tmt_runtime.__TmtKotlinRuntime__"

    /**
     * Instruments using fully-qualified `tmt_runtime.__TmtKotlinRuntime__` so it compiles in any package.
     */
    fun instrumentFileQualified(
        sourceText: String,
        candidates: List<MutationCandidate>,
    ): Pair<String, Set<Int>> {
        val (raw, ids) = instrumentFile(sourceText, candidates)
        return raw.replace("__TmtKotlinRuntime__.", "$RUNTIME_FQN.") to ids
    }

    private val RUNTIME_SOURCE: String = """
        @file:Suppress("unused", "FunctionName", "ClassName", "UNUSED_PARAMETER")

        package tmt_runtime

        import java.io.File
        import java.util.concurrent.ConcurrentHashMap
        import java.util.concurrent.atomic.AtomicBoolean

        object __TmtKotlinRuntime__ {
            private val mode: String = System.getenv("TMT_KOTLIN_MODE") ?: ""
            private val activeSite: Int = System.getenv("TMT_KOTLIN_ACTIVE_SITE")?.toIntOrNull() ?: -1
            private val mutantSpec: String = System.getenv("TMT_KOTLIN_MUTANT") ?: ""
            private val obsFilePath: String? = System.getenv("TMT_KOTLIN_OBS_FILE")
            private val replayFilePath: String? = System.getenv("TMT_KOTLIN_REPLAY_FILE")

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
                val tests: LinkedHashSet<String> = LinkedHashSet()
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

            fun cmpNum(siteId: Int, lhs: Number, rhs: Number, opCode: Int): Boolean {
                val l = lhs.toLong()
                val r = rhs.toLong()
                val orig = evalLong(l, r, opCode)
                if (mode == "trace") {
                    recordLong(siteId, l, r, orig)
                    return orig
                }
                if (mode == "replay" && siteId == activeSite) {
                    activated.set(true)
                    val mut = evalMutatedLong(l, r, opCode, mutantSpec)
                    if (mut != orig) {
                        infected.set(true)
                        currentTestName()?.let { flippedTests.add(it) }
                    }
                    return mut
                }
                return orig
            }

            fun cmpFloat(siteId: Int, lhs: Number, rhs: Number, opCode: Int): Boolean {
                val l = lhs.toDouble()
                val r = rhs.toDouble()
                val orig = evalDouble(l, r, opCode)
                if (mode == "trace") {
                    recordDouble(siteId, l, r, orig)
                    return orig
                }
                if (mode == "replay" && siteId == activeSite) {
                    activated.set(true)
                    val mut = evalMutatedDouble(l, r, opCode, mutantSpec)
                    if (mut != orig) {
                        infected.set(true)
                        currentTestName()?.let { flippedTests.add(it) }
                    }
                    return mut
                }
                return orig
            }

            fun <T : Comparable<T>> cmpGeneric(siteId: Int, lhs: T, rhs: T, opCode: Int): Boolean {
                val cmp = lhs.compareTo(rhs)
                val orig = evalOrder(cmp, opCode)
                if (mode == "trace") {
                    val s = stats.computeIfAbsent(siteId) { SiteStats() }
                    synchronized(s) {
                        s.hitCount++
                        s.orderMask = s.orderMask or (if (cmp < 0) 1 else if (cmp > 0) 4 else 2)
                        s.boolMask = s.boolMask or (if (orig) 2 else 1)
                        currentTestName()?.let { if (s.tests.size < 32) s.tests.add(it) }
                    }
                    return orig
                }
                if (mode == "replay" && siteId == activeSite) {
                    activated.set(true)
                    val mutOp = parseOpCode(mutantSpec.removePrefix("op:")) ?: opCode
                    val mut = evalOrder(cmp, mutOp)
                    if (mut != orig) {
                        infected.set(true)
                        currentTestName()?.let { flippedTests.add(it) }
                    }
                    return mut
                }
                return orig
            }

            private fun recordLong(siteId: Int, l: Long, r: Long, orig: Boolean) {
                val s = stats.computeIfAbsent(siteId) { SiteStats() }
                val cmp = l.compareTo(r)
                val diff = try {
                    Math.subtractExact(l, r)
                } catch (_: ArithmeticException) {
                    if (cmp >= 0) Long.MAX_VALUE else Long.MIN_VALUE
                }
                synchronized(s) {
                    s.hitCount++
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
                    currentTestName()?.let { if (s.tests.size < 32) s.tests.add(it) }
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
                    currentTestName()?.let { if (s.tests.size < 32) s.tests.add(it) }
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
                else -> evalDouble(l, r, opCode)
            }

            private fun parseOpCode(sym: String): Int? = when (sym) {
                "<" -> 0
                "<=" -> 1
                ">" -> 2
                ">=" -> 3
                "==" -> 4
                "!=" -> 5
                else -> null
            }

            private fun currentTestName(): String? {
                val trace = Thread.currentThread().stackTrace
                for (frame in trace) {
                    val cls = frame.className
                    if (cls.endsWith("Test") || cls.endsWith("Tests") || cls.endsWith("Spec") || cls.contains("Test${'$'}")) {
                        if (!cls.startsWith("org.junit.") && !cls.startsWith("org.gradle.") && !cls.startsWith("tmt_runtime.")) {
                            return "${'$'}cls.${'$'}{frame.methodName}"
                        }
                    }
                }
                return null
            }

            private fun flush() {
                try {
                    if (mode == "trace" && !obsFilePath.isNullOrBlank()) {
                        val file = File(obsFilePath)
                        file.parentFile?.mkdirs()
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
                                    .append(s.tests.joinToString(","))
                                    .append('\n')
                            }
                        }
                        file.writeText(sb.toString())
                    } else if (mode == "replay" && !replayFilePath.isNullOrBlank()) {
                        val file = File(replayFilePath)
                        file.parentFile?.mkdirs()
                        val content = buildString {
                            append("activated=").append(activated.get()).append('\n')
                            append("infected=").append(infected.get()).append('\n')
                            append("flippedTests=").append(flippedTests.sorted().joinToString(",")).append('\n')
                        }
                        file.writeText(content)
                    }
                } catch (_: Throwable) {
                    // Best-effort flush in shutdown hook
                }
            }
        }
    """.trimIndent() + "\n"
}
