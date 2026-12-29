package tmt.kotlin.ast

import org.jetbrains.org.objectweb.asm.ClassWriter
import org.jetbrains.org.objectweb.asm.Opcodes.*
import tmt.kotlin.model.ComparisonOp
import tmt.kotlin.model.MutationCandidate
import tmt.kotlin.model.ProbeKind
import tmt.kotlin.model.SourceSpan

/**
 * Instrumented file: the selected sites and the range that each inserted probe call covers in [text].
 * [mutantRanges] are the parts of these ranges that hold the unprobed text of the mutant. In [retypedSites] that text reads
 * the operands from parameters, whose types were inferred without the operator of the mutant. The probes of [logicalSites]
 * separate the operands of `&&` and `||`, so the right one loses smart casts that the syntax of the left one does not show.
 * Those of [castHidingSites] can hide smart casts from the code after them.
 */
internal class InstrumentedSource(
    val text: String,
    val siteIds: Set<Int>,
    val siteRanges: Map<Int, IntRange>,
    val mutantRanges: Map<Int, List<IntRange>> = emptyMap(),
    val retypedSites: Set<Int> = emptySet(),
    val logicalSites: Set<Int> = emptySet(),
    val castHidingSites: Set<Int> = emptySet(),
    val gateRanges: Map<Int, IntRange> = emptyMap(),
)

/**
 * Instruments Kotlin source files with runtime-switched targeted probes (`tmt_runtime.__TmtKotlinRuntime__`)
 * across comparisons, arithmetic, bitwise, short-circuiting logical (`&&`/`||`), `if` conditions,
 * and Elvis (`?:`) operators, plus an in-process JUnit Platform persistent worker (`__TmtKotlinWorker__`).
 */
object ProbeInstrumenter {
    data class TextEdit(val startOffset: Int, val endOffset: Int, val replacement: String)

    const val RUNTIME_FQN: String = "tmt_runtime.__TmtKotlinRuntime__"
    const val WORKER_FQN: String = "tmt_runtime.__TmtKotlinWorker__"

    /** Probes around a condition or a whole expression, from which the compiler may no longer draw the same conclusions. */
    internal val SMART_CAST_SENSITIVE_PROBES = setOf(
        ProbeKind.GENERIC_COMPARISON, ProbeKind.LOGICAL_AND, ProbeKind.LOGICAL_OR, ProbeKind.LOGICAL_IN_PLACE,
        ProbeKind.UNARY_NOT, ProbeKind.CONDITION, ProbeKind.ELVIS, ProbeKind.GUARD, ProbeKind.SWITCH,
    )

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
     * Instruments probe sites in [sourceText] using 3-point in-place AST splicing so
     * arbitrarily nested binary probes (`a && b && c`, `(flags and mask) shl 1`, `a * (100 + b)`)
     * AND expression wrappers (`retVal`, `cond`, `litInt`, etc.) all compose in a SINGLE build wave!
     */
    fun instrumentFileQualified(
        sourceText: String,
        candidates: List<MutationCandidate>,
        runtimeFqn: String = RUNTIME_FQN,
    ): Pair<String, Set<Int>> = instrument(sourceText, candidates, runtimeFqn).let { it.text to it.siteIds }

    internal data class Gate(val start: Int, val expressionEnd: Int? = null)

    internal fun instrument(
        sourceText: String,
        candidates: List<MutationCandidate>,
        runtimeFqn: String = RUNTIME_FQN,
        gates: Map<Int, Gate> = emptyMap(),
    ): InstrumentedSource {
        val sites = candidates
            .mapNotNull { c ->
                c.probeSpec?.let { spec ->
                    // A switch wraps the expression around the mutated part, given by the operator offsets.
                    val span = if (spec.kind == ProbeKind.SWITCH) c.span.copy(startOffset = spec.opStartOffset, endOffset = spec.opEndOffset) else c.span
                    spec.siteId to (span to spec)
                }
            }
            .distinctBy { it.first }

        if (sites.isEmpty() && gates.isEmpty()) return InstrumentedSource(sourceText, emptySet(), emptyMap())

        // 3-point splices: binary operators that have valid opStartOffset..opEndOffset
        fun isBinarySplice(spec: tmt.kotlin.model.ProbeSpec): Boolean =
            spec.opStartOffset >= 0 && spec.opEndOffset > spec.opStartOffset &&
                (spec.kind == ProbeKind.INT_CONST_COMPARISON ||
                    spec.kind == ProbeKind.INT_VAR_COMPARISON ||
                    spec.kind == ProbeKind.FLOAT_CONST_COMPARISON ||
                    (spec.kind == ProbeKind.GENERIC_COMPARISON && spec.op.isOrdered) ||
                    spec.kind == ProbeKind.ARITHMETIC ||
                    spec.kind == ProbeKind.GENERIC_ARITHMETIC ||
                    spec.kind == ProbeKind.GENERIC_ORDER ||
                    spec.kind == ProbeKind.LOGICAL_IN_PLACE ||
                    spec.kind == ProbeKind.BITWISE ||
                    spec.kind == ProbeKind.LOGICAL_AND ||
                    spec.kind == ProbeKind.LOGICAL_OR ||
                    spec.kind == ProbeKind.ELVIS ||
                    spec.kind == ProbeKind.RANGE_INCLUSIVE ||
                    spec.kind == ProbeKind.RANGE_UNTIL)

        // Keep exact mulDiv trace pruning when there is no inner probe to preserve.
        val nestedRounding = sites.filter { (id, pair) ->
            val (span, spec) = pair
            spec.kind == ProbeKind.ROUNDING_ORDER && sites.any { (other, inner) ->
                other != id && inner.first.startOffset >= span.startOffset && inner.first.endOffset <= span.endOffset
            }
        }.mapTo(mutableSetOf()) { it.first }

        fun isWrapperKind(spec: tmt.kotlin.model.ProbeSpec): Boolean =
            spec.kind == ProbeKind.SWITCH ||
                spec.kind == ProbeKind.SKIP_STATEMENT ||
                (spec.kind == ProbeKind.ROUNDING_ORDER && spec.siteId in nestedRounding) ||
                spec.kind == ProbeKind.UNARY_NEG ||
                spec.kind == ProbeKind.COMPOUND_ASSIGN ||
                spec.kind == ProbeKind.GUARD ||
                spec.kind == ProbeKind.CATCH ||
                spec.kind == ProbeKind.UNARY_NOT ||
                spec.kind == ProbeKind.RETURN_VALUE ||
                spec.kind == ProbeKind.CONDITION ||
                spec.kind == ProbeKind.LITERAL_INT ||
                spec.kind == ProbeKind.LITERAL_ARGUMENT ||
                spec.kind == ProbeKind.LITERAL_LONG ||
                spec.kind == ProbeKind.LITERAL_BOOL ||
                spec.kind == ProbeKind.LITERAL_STRING ||
                (spec.kind == ProbeKind.GENERIC_COMPARISON && !spec.op.isOrdered)

        // Separate opaque replacements (mulDiv) that rewrite their whole span
        val opaqueSites = sites.filter { !isBinarySplice(it.second.second) && !isWrapperKind(it.second.second) }
        val spliceableSites = sites.filter { isBinarySplice(it.second.second) || isWrapperKind(it.second.second) }

        // Prefer spliceable sites (so binary trees + wrappers all fit in Wave 1!).
        // Include an opaque site only if it does not overlap any selected spliceable site or another opaque site.
        val selectedSplice = mutableListOf<Pair<Int, Pair<SourceSpan, tmt.kotlin.model.ProbeSpec>>>()
        val seenExactKey = mutableSetOf<String>()
        for (s in spliceableSites) {
            val span = s.second.first
            val spec = s.second.second
            val isBin = isBinarySplice(spec)
            // Any number of switches may wrap the same expression, because each keeps the others in its original branch.
            val key = "${span.startOffset}:${span.endOffset}:${if (isBin) "B" else if (spec.kind == ProbeKind.SWITCH || spec.kind == ProbeKind.ROUNDING_ORDER) "S${s.first}" else "W"}"
            if (key in seenExactKey) continue
            // Ensure binary splice op range doesn't collide with another binary splice op range
            if (isBin && selectedSplice.any { ex ->
                    val es = ex.second.second
                    isBinarySplice(es) && spec.opStartOffset < es.opEndOffset && es.opStartOffset < spec.opEndOffset
                }
            ) continue
            seenExactKey.add(key)
            selectedSplice.add(s)
        }

        val selectedOpaque = mutableListOf<Pair<Int, Pair<SourceSpan, tmt.kotlin.model.ProbeSpec>>>()
        for (o in opaqueSites.sortedBy { it.second.first.endOffset - it.second.first.startOffset }) {
            val os = o.second.first
            val overlapsSplice = selectedSplice.any { s ->
                val ss = s.second.first
                os.startOffset < ss.endOffset && ss.startOffset < os.endOffset
            }
            val overlapsOpaque = selectedOpaque.any { e ->
                val es = e.second.first
                os.startOffset < es.endOffset && es.startOffset < os.endOffset
            }
            if (!overlapsSplice && !overlapsOpaque) {
                selectedOpaque.add(o)
            }
        }

        // Build atomic splice events: (start, end, orderPriority, replacementText)
        // At the same offset:
        //   - Insertions at span.startOffset: outer (larger span) comes BEFORE inner (smaller span); wrapper BEFORE binary on equal span
        //   - Insertions at span.endOffset: inner (smaller span) comes BEFORE outer (larger span); binary BEFORE wrapper on equal span
        data class SpliceOp(
            val siteId: Int,
            val start: Int,
            val end: Int,
            val isEnd: Boolean,
            val spanLen: Int,
            /** Nesting on equal spans, from the outermost: 2 for switches, 1 for other wrappers, 0 for operators. */
            val level: Int,
            val text: String,
            /** Text of the mutant within [text]. */
            val mutantPart: IntRange? = null,
        )

        /** Marks [mutant] where it occurs last in this inserted text. */
        fun String.rangeOfMutant(mutant: String): IntRange = lastIndexOf(mutant).let { it until it + mutant.length }

        val ops = mutableListOf<SpliceOp>()

        for ((siteId, pair) in selectedSplice) {
            val (span, spec) = pair
            val len = span.endOffset - span.startOffset
            if (isBinarySplice(spec)) {
                val (prefix, mid, suffix) = when (spec.kind) {
                    ProbeKind.INT_CONST_COMPARISON,
                    ProbeKind.INT_VAR_COMPARISON,
                    ProbeKind.FLOAT_CONST_COMPARISON,
                    ProbeKind.GENERIC_COMPARISON,
                    -> Triple("$runtimeFqn.cmp($siteId, (", "), (", "), ${opCodeInt(spec.op)})")

                    ProbeKind.ARITHMETIC ->
                        Triple("$runtimeFqn.arith($siteId, (", "), (", "), ${arithCodeInt(spec.opToken)})")

                    ProbeKind.BITWISE ->
                        Triple("$runtimeFqn.bitwise($siteId, (", "), (", "), ${bitwiseCodeInt(spec.opToken)})")

                    ProbeKind.GENERIC_ARITHMETIC ->
                        Triple(
                            "$runtimeFqn.arithOf($siteId, (",
                            "), (",
                            "), { __tmtL, __tmtR -> $runtimeFqn.builtinKind(__tmtL) == 1 && $runtimeFqn.builtinKind(__tmtR) == 1 }) { __tmtL, __tmtR -> __tmtL ${spec.opToken} __tmtR }.or { __tmtL, __tmtR -> $GENERIC_ARITHMETIC_MUTANT${spec.variant} __tmtR }",
                        )

                    ProbeKind.GENERIC_ORDER ->
                        Triple(
                            "$runtimeFqn.orderOf($siteId, (",
                            "), (",
                            "), ${opCodeInt(spec.op)}) { __tmtL, __tmtR, __tmtOp -> when (__tmtOp) { " +
                                "-1 -> $runtimeFqn.builtinKind(__tmtL).let { it != 0 && it == $runtimeFqn.builtinKind(__tmtR) }; " +
                                "0 -> __tmtL < __tmtR; 1 -> __tmtL <= __tmtR; 2 -> __tmtL > __tmtR; else -> __tmtL >= __tmtR } }",
                        )

                    ProbeKind.LOGICAL_IN_PLACE -> inPlaceLogic(runtimeFqn, siteId, spec)

                    ProbeKind.LOGICAL_AND ->
                        Triple("$runtimeFqn.logicAnd($siteId, { ", " }, { ", " })")

                    ProbeKind.LOGICAL_OR ->
                        Triple("$runtimeFqn.logicOr($siteId, { ", " }, { ", " })")

                    ProbeKind.ELVIS -> {
                        // Not a lambda: both sides may suspend or jump, and `x ?: return` keeps its smart cast.
                        val (open, close) = if (spec.variant == "seen") "$runtimeFqn.seen($siteId, (" to "))" else "(" to ")"
                        Triple("(if ($runtimeFqn.switched($siteId)) (${spec.rhsExpr}) else ($open", "$close ?: (", ")))")
                    }

                    ProbeKind.RANGE_INCLUSIVE ->
                        Triple("$runtimeFqn.rangeIncl($siteId, (", "), (", "))")

                    ProbeKind.RANGE_UNTIL ->
                        Triple("$runtimeFqn.rangeUntil($siteId, (", "), (", "))")

                    else -> continue
                }
                ops.add(SpliceOp(siteId, span.startOffset, span.startOffset, isEnd = false, spanLen = len, level = 0, text = prefix, mutantPart = if (spec.kind == ProbeKind.ELVIS) prefix.rangeOfMutant(spec.rhsExpr) else null))
                ops.add(SpliceOp(siteId, spec.opStartOffset, spec.opEndOffset, isEnd = false, spanLen = 0, level = 0, text = mid))
                ops.add(SpliceOp(siteId, span.endOffset, span.endOffset, isEnd = true, spanLen = len, level = 0, text = suffix, mutantPart = if (spec.kind == ProbeKind.GENERIC_ARITHMETIC) suffix.rangeOfMutant(GENERIC_ARITHMETIC_MUTANT + spec.variant) else null))
            } else {
                val (prefix, suffix) = when (spec.kind) {
                    ProbeKind.SWITCH -> when (spec.variant) {
                        "and", "or" -> "$runtimeFqn.logicalSwap($siteId, ${spec.variant == "and"}, (if ($runtimeFqn.switched($siteId, false)) (${spec.lhsExpr}) else (" to ")))"
                        "compare" -> "(if ($runtimeFqn.switched($siteId)) (${spec.lhsExpr}) else $runtimeFqn.compared($siteId, (" to ")) { ${spec.lhsExpr} })"
                        "seen" -> "(if ($runtimeFqn.switched($siteId)) (${spec.lhsExpr}) else $runtimeFqn.seen($siteId, (" to ")))"
                        else -> "(if ($runtimeFqn.switched($siteId)) (${spec.lhsExpr}) else (" to "))"
                    }
                    ProbeKind.ROUNDING_ORDER ->
                        "(if ($runtimeFqn.roundingActive($siteId)) $runtimeFqn.mulDiv($siteId, (${spec.lhsExpr}), (${spec.rhsExpr}), (${spec.opToken})) else (" to "))"
                    ProbeKind.SKIP_STATEMENT -> "if (!$runtimeFqn.shouldSkip($siteId)) { " to " }"
                    ProbeKind.UNARY_NEG -> "$runtimeFqn.unaryNeg($siteId, (" to "))"
                    ProbeKind.COMPOUND_ASSIGN ->
                        "${spec.lhsExpr} = $runtimeFqn.arith($siteId, (${spec.lhsExpr}), (" to "), ${arithCodeInt(spec.opToken)})"
                    ProbeKind.GUARD -> "if (!$runtimeFqn.switched($siteId)) " to ""
                    ProbeKind.CATCH -> " if ($runtimeFqn.switched($siteId)) throw ${spec.lhsExpr}; " to ""
                    // Replaces the `!` itself: only a Boolean operand fits the parameter.
                    ProbeKind.UNARY_NOT -> "$runtimeFqn.unaryNot($siteId, (" to "))"
                    ProbeKind.CONDITION -> "$runtimeFqn.cond($siteId) { " to " }"
                    ProbeKind.RETURN_VALUE -> "$runtimeFqn.retVal($siteId) { " to " }"
                    ProbeKind.LITERAL_INT -> "$runtimeFqn.litInt($siteId, (" to "))"
                    ProbeKind.LITERAL_ARGUMENT -> "$runtimeFqn.litArg($siteId, (" to "))"
                    ProbeKind.LITERAL_LONG -> "$runtimeFqn.litLong($siteId, (" to "))"
                    ProbeKind.LITERAL_BOOL -> "$runtimeFqn.litBool($siteId, (" to "))"
                    ProbeKind.LITERAL_STRING -> "$runtimeFqn.litStr($siteId, (" to "))"
                    ProbeKind.GENERIC_COMPARISON -> "$runtimeFqn.eqBool($siteId, (" to "), ${opCodeInt(spec.op)})"
                    else -> continue
                }
                val level = when (spec.kind) {
                    ProbeKind.SKIP_STATEMENT -> 3
                    ProbeKind.SWITCH, ProbeKind.ROUNDING_ORDER -> 2
                    else -> 1
                }
                val mutantPart = if (spec.kind == ProbeKind.SWITCH) prefix.rangeOfMutant(spec.lhsExpr) else null
                val start = if (spec.kind == ProbeKind.CATCH) spec.opStartOffset else span.startOffset
                val end = when (spec.kind) {
                    ProbeKind.UNARY_NOT -> spec.opEndOffset
                    ProbeKind.UNARY_NEG -> span.endOffset - spec.lhsExpr.length
                    ProbeKind.COMPOUND_ASSIGN -> span.endOffset - spec.rhsExpr.length
                    else -> start
                }
                ops.add(SpliceOp(siteId, start, end, isEnd = false, spanLen = len, level = level, text = prefix, mutantPart = mutantPart))
                ops.add(SpliceOp(siteId, span.endOffset, span.endOffset, isEnd = true, spanLen = len, level = level, text = suffix, mutantPart = if (spec.variant == "compare") suffix.rangeOfMutant(spec.lhsExpr) else null))
            }
        }

        for ((siteId, pair) in selectedOpaque) {
            val (span, spec) = pair
            val call = when (spec.kind) {
                ProbeKind.ROUNDING_ORDER ->
                    "$runtimeFqn.mulDiv($siteId, (${spec.lhsExpr}), (${spec.rhsExpr}), (${spec.opToken}))"
                else -> continue
            }
            ops.add(SpliceOp(siteId, span.startOffset, span.endOffset, isEnd = false, spanLen = span.endOffset - span.startOffset, level = 0, text = call))
        }

        for ((id, gate) in gates) {
            val mark = "$runtimeFqn.markReached($id);"
            val prefix = if (gate.expressionEnd == null) mark else "kotlin.run { $mark "
            ops.add(SpliceOp(id, gate.start, gate.start, false, Int.MAX_VALUE, 0, prefix))
            gate.expressionEnd?.let { end ->
                ops.add(SpliceOp(id, end, end, true, Int.MAX_VALUE, 0, " }"))
            }
        }

        // Apply all splice ops from left to right into a single StringBuilder in O(N) time!
        val sortedOps = ops.sortedWith(
            Comparator { a, b ->
                if (a.start != b.start) return@Comparator a.start.compareTo(b.start)
                // Closing insertions (isEnd=true) at offset P belong to spans ending at P,
                // so they MUST come BEFORE opening insertions (isEnd=false) of spans starting at P!
                if (a.isEnd != b.isEnd) return@Comparator if (a.isEnd) -1 else 1
                if (a.isEnd) {
                    // Closing: smaller span (inner) closes before larger span (outer); binary before wrapper on equal span
                    if (a.spanLen != b.spanLen) a.spanLen.compareTo(b.spanLen)
                    else if (a.level != b.level) a.level.compareTo(b.level)
                    else b.siteId.compareTo(a.siteId)
                } else {
                    // Opening: larger span (outer) opens before smaller span (inner); wrapper before binary on equal span
                    if (a.spanLen != b.spanLen) b.spanLen.compareTo(a.spanLen)
                    else if (a.level != b.level) b.level.compareTo(a.level)
                    else a.siteId.compareTo(b.siteId)
                }
            },
        )

        val out = StringBuilder(sourceText.length + ops.size * 32)
        val siteRanges = mutableMapOf<Int, IntRange>()
        val gateRanges = mutableMapOf<Int, IntRange>()
        val mutantRanges = mutableMapOf<Int, List<IntRange>>()
        var cursor = 0
        for (op in sortedOps) {
            if (op.start > cursor) {
                out.append(sourceText, cursor, op.start)
            }
            val textStart = (if (op.siteId in gates) gateRanges[op.siteId]?.first else siteRanges[op.siteId]?.first) ?: out.length
            op.mutantPart?.let { mutantRanges[op.siteId] = mutantRanges[op.siteId].orEmpty() + listOf(out.length + it.first..out.length + it.last) }
            out.append(op.text)
            if (op.siteId in gates) gateRanges[op.siteId] = textStart until out.length
            else siteRanges[op.siteId] = textStart until out.length
            if (op.end > cursor) {
                cursor = op.end
            }
        }
        if (cursor < sourceText.length) {
            out.append(sourceText, cursor, sourceText.length)
        }

        val instrumentedIds = (selectedSplice.map { it.first } + selectedOpaque.map { it.first }).toSet()
        fun idsOf(vararg kinds: ProbeKind) = (selectedSplice + selectedOpaque).filter { it.second.second.kind in kinds }.map { it.first }.toSet()
        return InstrumentedSource(
            text = out.toString(),
            siteIds = instrumentedIds,
            siteRanges = siteRanges,
            mutantRanges = mutantRanges,
            retypedSites = idsOf(ProbeKind.GENERIC_ARITHMETIC),
            logicalSites = idsOf(ProbeKind.LOGICAL_AND, ProbeKind.LOGICAL_OR, ProbeKind.LOGICAL_IN_PLACE),
            // `requireNotNull(x)` as a statement and `(x is A) == true` prove something, too.
            castHidingSites = idsOf(*SMART_CAST_SENSITIVE_PROBES.toTypedArray(), ProbeKind.SKIP_STATEMENT, ProbeKind.LITERAL_BOOL),
            gateRanges = gateRanges,
        )
    }

    private const val GENERIC_ARITHMETIC_MUTANT = "__tmtL "

    /**
     * Probe of `a && b` / `a || b` that keeps both operands outside lambdas, with an operand that can be dropped only on
     * the sides that [ProbeSpec.variant][tmt.kotlin.model.ProbeSpec.variant] names. The other operand keeps its smart casts.
     */
    private fun inPlaceLogic(runtimeFqn: String, siteId: Int, spec: tmt.kotlin.model.ProbeSpec): Triple<String, String, String> {
        val isAnd = spec.opToken == "&&"
        val reach = if (isAnd) "$runtimeFqn.reached($siteId) && " else "!$runtimeFqn.reached($siteId) || "
        fun operand(code: String, bit: Int, canDrop: Boolean): Pair<String, String> = when {
            !canDrop -> "(" to ")"
            isAnd -> "($runtimeFqn.drops($siteId, \"$code\") || $runtimeFqn.operand($siteId, (" to "), true, $bit))"
            else -> "(!$runtimeFqn.drops($siteId, \"$code\") && $runtimeFqn.operand($siteId, (" to "), false, $bit))"
        }
        val left = operand("drop:lhs", 0, spec.variant != "rhs")
        val right = operand("drop:rhs", 1, spec.variant != "lhs")
        // A trailing neutral operand preserves smart casts from either side.
        val end = if (isAnd) " && $runtimeFqn.logicalEnd($siteId)" else " || !$runtimeFqn.logicalEnd($siteId)"
        return Triple("($reach${left.first}", "${left.second} ${spec.opToken} ${right.first}", "${right.second}$end)")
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

    fun generateRuntimeSource(
        runtimeClassName: String = "__TmtKotlinRuntime__",
        includeWorker: Boolean = true,
    ): String {
        val base = if (includeWorker) RUNTIME_SOURCE else RUNTIME_SOURCE.substringBefore("/**\n * Persistent in-process JUnit")
        return if (runtimeClassName == "__TmtKotlinRuntime__") base
        else base.replace("__TmtKotlinRuntime__", runtimeClassName)
    }

    /**
     * Generates the Android Instrumented E2E JUnit 4 RunListener injected into `src/androidTest/kotlin/tmt_runtime/`.
     * Reads `am instrument -e` arguments via reflection, tracks test attribution, installs an uncaught-exception
     * crash flush hook, and emits replay/trace telemetry via `Instrumentation.sendStatus` and `noBackupFilesDir`.
     */
    fun generateAndroidRunListenerSource(): String = ANDROID_RUN_LISTENER_SOURCE

    // JUnit 4 lives on the target test classpath only. Generate a Java 8 RunListener bridge
    // so compiling the injected main source needs neither JUnit nor a Java compiler.
    private fun junit4Listener(): String {
        val parent = "org/junit/runner/notification/RunListener"
        val description = "org/junit/runner/Description"
        val worker = "tmt_runtime/__TmtKotlinWorker__"
        val writer = ClassWriter(ClassWriter.COMPUTE_MAXS)
        writer.visit(V1_8, ACC_PUBLIC, "tmt_runtime/TmtListener", null, parent, null)
        with(writer.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null)) {
            visitCode()
            visitVarInsn(ALOAD, 0)
            visitMethodInsn(INVOKESPECIAL, parent, "<init>", "()V", false)
            visitInsn(RETURN)
            visitMaxs(0, 0)
            visitEnd()
        }
        val failure = "org/junit/runner/notification/Failure"
        for (name in listOf("testStarted", "testFinished", "testAssumptionFailure")) {
            val skipped = name == "testAssumptionFailure"
            val argument = if (skipped) failure else description
            with(writer.visitMethod(ACC_PUBLIC, name, "(L$argument;)V", null, null)) {
                visitCode()
                if (name != "testFinished") {
                    for (getter in listOf("getClassName", "getMethodName")) {
                        visitVarInsn(ALOAD, 1)
                        if (skipped) visitMethodInsn(INVOKEVIRTUAL, failure, "getDescription", "()L$description;", false)
                        visitMethodInsn(INVOKEVIRTUAL, description, getter, "()Ljava/lang/String;", false)
                    }
                } else {
                    visitInsn(ACONST_NULL)
                    visitInsn(ACONST_NULL)
                }
                visitMethodInsn(INVOKESTATIC, worker, if (skipped) "junit4Skipped" else "junit4Test", "(Ljava/lang/String;Ljava/lang/String;)V", false)
                visitInsn(RETURN)
                visitMaxs(0, 0)
                visitEnd()
            }
        }
        writer.visitEnd()
        return java.util.Base64.getEncoder().encodeToString(writer.toByteArray())
    }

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

        public object __TmtKotlinRuntime__ {
            @Volatile public var mode: String = resolveConfig("TMT_KOTLIN_MODE", "tmt_mode") ?: ""
            @Volatile public var activeSite: Int = resolveConfig("TMT_KOTLIN_ACTIVE_SITE", "tmt_site")?.toIntOrNull() ?: -1
            private class Decoded(val code: String) {
                val op = parseOpCode(code.removePrefix("op:"))
                val arith = parseArithCode(code.removePrefix("arith:"))
                val bit = parseBitwiseCode(code.removePrefix("bit:"))
                val replacement = code.removePrefix("ret:")
                val threshold = if (code.startsWith("thresh:")) code.substringAfter(':').toLongOrNull() else null
                val floating = if (code.startsWith("thresh:") || code.startsWith("fthresh:")) code.substringAfter(':').toDoubleOrNull() else null
                val margin = if (code.startsWith("margin:")) code.substringAfter(':').toLongOrNull() ?: 0L else 0L
                val intMargin = margin.toInt().takeIf { it.toLong() == margin } ?: 0
            }
            @Volatile private var decoded = Decoded(resolveMutantSpec())
            public var mutantSpec: String
                get() = decoded.code
                set(value) { decoded = Decoded(value) }
            private val obsDirPath: String? = System.getenv("TMT_KOTLIN_OBS_DIR")
            private val replayDirPath: String? = System.getenv("TMT_KOTLIN_REPLAY_DIR")
            // Android API 24+ & JVM compatible unique tag
            private val jvmTag: String = "jvm-${'$'}{System.nanoTime()}-${'$'}{UUID.randomUUID().toString().take(8)}"

            private fun resolveConfig(envKey: String, argKey: String): String? {
                val env = System.getenv(envKey)
                if (!env.isNullOrEmpty()) return env
                return readInstrumentationArg(argKey)
            }

            private fun resolveMutantSpec(): String {
                val env = System.getenv("TMT_KOTLIN_MUTANT")
                if (!env.isNullOrEmpty()) return env
                val b64 = readInstrumentationArg("tmt_mutant_b64")
                if (!b64.isNullOrEmpty()) {
                    return runCatching { decodeBase64Url(b64) }.getOrDefault("")
                }
                return readInstrumentationArg("tmt_mutant") ?: ""
            }

            private fun readInstrumentationArg(key: String): String? {
                val registryClasses = listOf(
                    "androidx.test.platform.app.InstrumentationRegistry",
                    "androidx.test.InstrumentationRegistry",
                )
                for (clsName in registryClasses) {
                    val v = runCatching {
                        val cls = Class.forName(clsName)
                        val bundle = cls.getMethod("getArguments").invoke(null) ?: return@runCatching null
                        bundle.javaClass.getMethod("getString", String::class.java).invoke(bundle, key) as? String
                    }.getOrNull()
                    if (!v.isNullOrEmpty()) return v
                }
                return null
            }

            private fun decodeBase64Url(encoded: String): String {
                val padded = encoded.replace('-', '+').replace('_', '/').let { s ->
                    when (s.length % 4) {
                        2 -> s + "=="
                        3 -> s + "="
                        else -> s
                    }
                }
                val bytes = runCatching {
                    java.util.Base64.getDecoder().decode(padded)
                }.getOrElse {
                    // Android API < 26 fallback via android.util.Base64 reflection
                    val cls = Class.forName("android.util.Base64")
                    cls.getMethod("decode", String::class.java, Int::class.javaPrimitiveType).invoke(null, padded, 0) as ByteArray
                }
                return String(bytes, Charsets.UTF_8)
            }

            public fun exportObservationsTsv(): String {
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
                            .append(s.testClasses.joinToString(",") { classListEntry(it) })
                            .append('\t').append(s.hasUnattributedHit)
                            .append('\t').append(s.logicalMasks())
                            .append('\n')
                    }
                }
                return sb.toString()
            }

            private class SiteStats {
                var lastCaller: Pair<String, String>? = null
                var stackWalks = 0
                var lastLogicBit = 0
                val logicByTest = mutableMapOf<String, Int>()
                fun logicalMasks(): String = if (logicByTest.isEmpty()) "" else tests.joinToString(",") { (logicByTest[it] ?: 0).toString() }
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
                @Volatile var hasUnattributedHit: Boolean = false
                val testClasses: LinkedHashSet<String> = LinkedHashSet()
            }

            private val stats = ConcurrentHashMap<Int, SiteStats>()
            private val activated = AtomicBoolean(false)
            private val infected = AtomicBoolean(false)
            private val flippedTests = ConcurrentHashMap.newKeySet<String>()
            private const val MAX_STACK_WALKS = 32
            private val replayStackWalks = java.util.concurrent.atomic.AtomicInteger()

            init {
                if (mode == "trace" || mode == "replay") {
                    Runtime.getRuntime().addShutdownHook(Thread { flush() })
                }
            }

            public fun hasAnyHit(): Boolean = stats.isNotEmpty()

            public fun configureInProcessTrace() {
                mode = "trace"
                activeSite = -1
                mutantSpec = ""
                stats.clear()
                activated.set(false)
                infected.set(false)
                flippedTests.clear()
            }

            public fun writeObservationsToFile(file: File) {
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
                            .append(s.tests.joinToString(",")).append('\t')
                            .append(s.diffMask).append('\t')
                            .append(s.testClasses.joinToString(",") { classListEntry(it) })
                            .append('\t').append(s.hasUnattributedHit)
                            .append('\t').append(s.logicalMasks())
                            .append('\n')
                    }
                }
                file.writeText(sb.toString().ifEmpty { "#TMT-OBS-COMPLETE\n" })
            }

            private class __TmtLoopLimitError__ : Error("TMT_LOOP_LIMIT_EXCEEDED")
            private val hits = java.util.concurrent.atomic.AtomicLong()
            private var hitLimit = System.getenv("TMT_KOTLIN_HIT_LIMIT")?.toLongOrNull()?.takeUnless { it == 0L } ?: Long.MAX_VALUE
            public var onLimit: (() -> Unit)? = null

            private fun activeHit() {
                if (!activated.get()) activated.set(true)
                val count = hits.incrementAndGet()
                if (count > hitLimit) {
                    if (count == hitLimit + 1) onLimit?.invoke() ?: flush()
                    throw __TmtLoopLimitError__()
                }
            }

            @JvmOverloads public fun configureInProcessReplay(siteId: Int, mutant: String, limit: Long = Long.MAX_VALUE, siblings: String = "") {
                hits.set(0)
                replayStackWalks.set(0)
                shadowDivergedMask.set(0L)
                shadowSiblings = if (siblings.isEmpty()) emptyArray() else siblings.split(',').take(63).map(::Decoded).toTypedArray()
                hitLimit = if (limit == 0L) Long.MAX_VALUE else limit
                mode = "replay"
                activeSite = siteId
                mutantSpec = mutant
                activated.set(false)
                infected.set(false)
                flippedTests.clear()
            }

            public fun snapshotReplayState(): Triple<Boolean, Boolean, List<String>> =
                Triple(activated.get(), infected.get(), flippedTests.sorted())

            private val shadowDivergedMask = java.util.concurrent.atomic.AtomicLong(0L)
            private var shadowSiblings = emptyArray<Decoded>()

            public fun snapshotReplayState(includeShadow: Boolean): Pair<Triple<Boolean, Boolean, List<String>>, Long> =
                snapshotReplayState() to if (includeShadow) shadowDivergedMask.get() else -1L

            private inline fun compareShadows(mut: Boolean, evaluate: (Decoded) -> Boolean) {
                val mask = shadowDivergedMask.get()
                for (j in shadowSiblings.indices) {
                    val bit = 1L shl j
                    if (mask and bit == 0L && evaluate(shadowSiblings[j]) != mut) {
                        shadowDivergedMask.getAndUpdate { it or bit }
                    }
                }
            }

            // --- Comparison probes (type-preserving overloads) ---
            public fun cmp(siteId: Int, lhs: Int, rhs: Int, opCode: Int): Boolean =
                cmpInt(siteId, lhs, rhs, opCode, true)

            private fun cmpInt(siteId: Int, lhs: Int, rhs: Int, opCode: Int, shadowable: Boolean): Boolean {
                val orig = evalInt(lhs, rhs, opCode)
                if (mode == "trace") {
                    recordLong(siteId, lhs.toLong(), rhs.toLong(), orig, overflowRisk = (rhs == Int.MAX_VALUE || rhs == Int.MIN_VALUE))
                    return orig
                }
                if (mode == "replay" && siteId == activeSite) {
                    val mut = evalMutatedInt(lhs, rhs, opCode, decoded)
                    if (shadowSiblings.isNotEmpty()) {
                        if (shadowable) compareShadows(mut) { evalMutatedInt(lhs, rhs, opCode, it) }
                        else shadowDivergedMask.set(-1L)
                    }
                    activeHit()
                    if (mut != orig) markInfected()
                    return mut
                }
                return orig
            }

            public fun cmp(siteId: Int, lhs: Long, rhs: Long, opCode: Int): Boolean {
                val orig = evalLong(lhs, rhs, opCode)
                if (mode == "trace") {
                    recordLong(siteId, lhs, rhs, orig, overflowRisk = (rhs == Long.MAX_VALUE || rhs == Long.MIN_VALUE))
                    return orig
                }
                if (mode == "replay" && siteId == activeSite) {
                    val mut = evalMutatedLong(lhs, rhs, opCode, decoded)
                    if (shadowSiblings.isNotEmpty()) compareShadows(mut) { evalMutatedLong(lhs, rhs, opCode, it) }
                    activeHit()
                    if (mut != orig) markInfected()
                    return mut
                }
                return orig
            }

            public fun cmp(siteId: Int, lhs: Long, rhs: Int, opCode: Int): Boolean = cmp(siteId, lhs, rhs.toLong(), opCode)
            public fun cmp(siteId: Int, lhs: Int, rhs: Long, opCode: Int): Boolean = cmp(siteId, lhs.toLong(), rhs, opCode)
            public fun cmp(siteId: Int, lhs: Short, rhs: Int, opCode: Int): Boolean = cmpInt(siteId, lhs.toInt(), rhs, opCode, false)
            public fun cmp(siteId: Int, lhs: Byte, rhs: Int, opCode: Int): Boolean = cmpInt(siteId, lhs.toInt(), rhs, opCode, false)

            public fun cmp(siteId: Int, lhs: Double, rhs: Double, opCode: Int): Boolean = cmpDoubleImpl(siteId, lhs, rhs, opCode)
            public fun cmp(siteId: Int, lhs: Double, rhs: Int, opCode: Int): Boolean = cmpDoubleImpl(siteId, lhs, rhs.toDouble(), opCode)
            public fun cmp(siteId: Int, lhs: Int, rhs: Double, opCode: Int): Boolean = cmpDoubleImpl(siteId, lhs.toDouble(), rhs, opCode)
            public fun cmp(siteId: Int, lhs: Double, rhs: Long, opCode: Int): Boolean = cmpDoubleImpl(siteId, lhs, rhs.toDouble(), opCode)
            public fun cmp(siteId: Int, lhs: Long, rhs: Double, opCode: Int): Boolean = cmpDoubleImpl(siteId, lhs.toDouble(), rhs, opCode)
            public fun cmp(siteId: Int, lhs: Float, rhs: Float, opCode: Int): Boolean = cmpDoubleImpl(siteId, lhs.toDouble(), rhs.toDouble(), opCode)
            public fun cmp(siteId: Int, lhs: Float, rhs: Int, opCode: Int): Boolean = cmpDoubleImpl(siteId, lhs.toDouble(), rhs.toDouble(), opCode)
            public fun cmp(siteId: Int, lhs: Int, rhs: Float, opCode: Int): Boolean = cmpDoubleImpl(siteId, lhs.toDouble(), rhs.toDouble(), opCode)
            public fun cmp(siteId: Int, lhs: Float, rhs: Double, opCode: Int): Boolean = cmpDoubleImpl(siteId, lhs.toDouble(), rhs, opCode)
            public fun cmp(siteId: Int, lhs: Double, rhs: Float, opCode: Int): Boolean = cmpDoubleImpl(siteId, lhs, rhs.toDouble(), opCode)

            public fun <T : Comparable<T>> cmp(siteId: Int, lhs: T, rhs: T, opCode: Int): Boolean {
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
                    activeHit()
                    val mutOp = decoded.op ?: opCode
                    val mut = evalOrder(c, mutOp)
                    if (mut != orig) markInfected()
                    return mut
                }
                return orig
            }

            // --- Equality probe (evaluates original `==` / `!=` expression at call site to preserve exact Kotlin static typing, IEEE-754 Float?/Double?, and equals evaluation count) ---
            public fun eqBool(siteId: Int, orig: Boolean, opCode: Int): Boolean {
                val eq = if (opCode == 4) orig else !orig
                if (mode == "trace") {
                    val s = stats.computeIfAbsent(siteId) { SiteStats() }
                    synchronized(s) {
                        s.hitCount++
                        s.orderMask = s.orderMask or (if (eq) 2 else 1)
                        s.boolMask = s.boolMask or (if (orig) 2 else 1)
                        recordCaller(s)
                    }
                    return orig
                }
                if (mode == "replay" && siteId == activeSite) {
                    activeHit()
                    val mutOp = decoded.op ?: opCode
                    val mut = if (mutOp == 4) eq else !eq
                    if (mut != orig) markInfected()
                    return mut
                }
                return orig
            }

            // --- Arithmetic probes (safe for div-by-zero exceptions and IEEE-754 signed zero) ---
            public fun arith(siteId: Int, lhs: Int, rhs: Int, opCode: Int): Int {
                if (mode == "replay" && siteId == activeSite) {
                    activeHit()
                    val mutOp = decoded.arith ?: opCode
                    val origResult = runCatching { evalArithInt(lhs, rhs, opCode) }
                    val mutResult = runCatching { evalArithInt(lhs, rhs, mutOp) }
                    // The program may swallow the exception of a mutant, so the test does not have to fail. `/` and `%` fail alike.
                    if (origResult.getOrNull() != mutResult.getOrNull()) markInfected()
                    return mutResult.getOrThrow()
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

            public fun arith(siteId: Int, lhs: Long, rhs: Long, opCode: Int): Long {
                if (mode == "replay" && siteId == activeSite) {
                    activeHit()
                    val mutOp = decoded.arith ?: opCode
                    val origResult = runCatching { evalArithLong(lhs, rhs, opCode) }
                    val mutResult = runCatching { evalArithLong(lhs, rhs, mutOp) }
                    // The program may swallow the exception of a mutant, so the test does not have to fail. `/` and `%` fail alike.
                    if (origResult.getOrNull() != mutResult.getOrNull()) markInfected()
                    return mutResult.getOrThrow()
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

            public fun arith(siteId: Int, lhs: Double, rhs: Double, opCode: Int): Double {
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
                    activeHit()
                    val mutOp = decoded.arith ?: opCode
                    val mut = evalArithDouble(lhs, rhs, mutOp)
                    if (mut.toRawBits() != orig.toRawBits()) markInfected()
                    return mut
                }
                return orig
            }

            public fun arith(siteId: Int, lhs: Long, rhs: Int, opCode: Int): Long = arith(siteId, lhs, rhs.toLong(), opCode)
            public fun arith(siteId: Int, lhs: Int, rhs: Long, opCode: Int): Long = arith(siteId, lhs.toLong(), rhs, opCode)
            public fun arith(siteId: Int, lhs: Double, rhs: Int, opCode: Int): Double = arith(siteId, lhs, rhs.toDouble(), opCode)
            public fun arith(siteId: Int, lhs: Int, rhs: Double, opCode: Int): Double = arith(siteId, lhs.toDouble(), rhs, opCode)
            public fun arith(siteId: Int, lhs: Double, rhs: Long, opCode: Int): Double = arith(siteId, lhs, rhs.toDouble(), opCode)
            public fun arith(siteId: Int, lhs: Long, rhs: Double, opCode: Int): Double = arith(siteId, lhs.toDouble(), rhs, opCode)
            public fun arith(siteId: Int, lhs: Float, rhs: Float, opCode: Int): Float = arith(siteId, lhs.toDouble(), rhs.toDouble(), opCode).toFloat()
            public fun arith(siteId: Int, lhs: Float, rhs: Int, opCode: Int): Float = arith(siteId, lhs, rhs.toFloat(), opCode)
            public fun arith(siteId: Int, lhs: Int, rhs: Float, opCode: Int): Float = arith(siteId, lhs.toFloat(), rhs, opCode)
            public fun arith(siteId: Int, lhs: Float, rhs: Long, opCode: Int): Float = arith(siteId, lhs, rhs.toFloat(), opCode)
            public fun arith(siteId: Int, lhs: Long, rhs: Float, opCode: Int): Float = arith(siteId, lhs.toFloat(), rhs, opCode)
            public fun arith(siteId: Int, lhs: Float, rhs: Double, opCode: Int): Double = arith(siteId, lhs.toDouble(), rhs, opCode)
            public fun arith(siteId: Int, lhs: Double, rhs: Float, opCode: Int): Double = arith(siteId, lhs, rhs.toDouble(), opCode)

            // --- Bitwise probes ---
            public fun bitwise(siteId: Int, lhs: Int, rhs: Int, opCode: Int): Int {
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
                    activeHit()
                    val mutOp = decoded.bit ?: opCode
                    val mut = evalBitwiseInt(lhs, rhs, mutOp)
                    if (mut != orig) markInfected()
                    return mut
                }
                return orig
            }

            public fun bitwise(siteId: Int, lhs: Long, rhs: Long, opCode: Int): Long {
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
                    activeHit()
                    val mutOp = decoded.bit ?: opCode
                    val mut = evalBitwiseLong(lhs, rhs, mutOp)
                    if (mut != orig) markInfected()
                    return mut
                }
                return orig
            }

            public fun bitwise(siteId: Int, lhs: Long, rhs: Int, opCode: Int): Long = bitwise(siteId, lhs, rhs.toLong(), opCode)

            // --- Short-circuiting logical probes (preserve exact side-effect evaluation order) ---
            private fun logicalOperand(siteId: Int, operand: () -> Boolean): Boolean {
                try {
                    return operand()
                } catch (failure: Throwable) {
                    if (mode == "trace") {
                        val s = stats.computeIfAbsent(siteId) { SiteStats() }
                        synchronized(s) {
                            s.hitCount++
                            // Reuse the unsafe-observation flag to force replay for exceptional control flow.
                            s.observedNaN = true
                            recordCaller(s)
                        }
                    }
                    throw failure
                }
            }

            public fun logicAnd(siteId: Int, lhs: () -> Boolean, rhs: () -> Boolean): Boolean =
                logic(siteId, true, lhs, rhs)

            public fun logicOr(siteId: Int, lhs: () -> Boolean, rhs: () -> Boolean): Boolean =
                logic(siteId, false, lhs, rhs)

            // The original evaluates the RHS only when the LHS is neutral (true for AND, false for OR).
            private fun logic(siteId: Int, neutral: Boolean, lhs: () -> Boolean, rhs: () -> Boolean): Boolean {
                if (mode == "replay" && siteId == activeSite) {
                    activeHit()
                    when (mutantSpec) {
                        // The trace tells us whether the omitted RHS changed the result.
                        "logic:lhs" -> return lhs()
                        "logic:rhs" -> return rhs().also { if (it == neutral) markInfected() }
                        "logic:swap" -> {
                            val a = lhs()
                            if (a == neutral) return a
                            return rhs().also { if (it != a) markInfected() }
                        }
                    }
                }
                val a = logicalOperand(siteId, lhs)
                val res = if (a == neutral) logicalOperand(siteId, rhs) else a
                if (mode == "trace") {
                    val s = stats.computeIfAbsent(siteId) { SiteStats() }
                    synchronized(s) {
                        s.hitCount++
                        s.boolMask = s.boolMask or (if (res) 2 else 1)
                        recordLogic(s, if (a != neutral) 1 else if (res != neutral) 2 else 4)
                    }
                }
                return res
            }

            private fun recordLogic(s: SiteStats, bit: Int) {
                s.orderMask = s.orderMask or bit
                recordCaller(s, bit)
            }

            private fun recordTraceException(siteId: Int) {
                if (mode == "trace") {
                    val s = stats.computeIfAbsent(siteId) { SiteStats() }
                    synchronized(s) {
                        s.hitCount++
                        s.observedNaN = true
                        recordCaller(s)
                    }
                }
            }

            // --- Condition probe (lazy evaluation preserves side-effect semantics on cond:true / cond:false) ---
            public fun cond(siteId: Int, expr: () -> Boolean): Boolean {
                if (mode == "replay" && siteId == activeSite) {
                    activeHit()
                    return when (mutantSpec) {
                        "cond:true" -> { markInfected(); true }
                        "cond:false" -> { markInfected(); false }
                        "cond:not" -> { markInfected(); !expr() }
                        else -> expr()
                    }
                }
                val value = try {
                    expr()
                } catch (t: Throwable) {
                    recordTraceException(siteId)
                    throw t
                }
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

            // --- In-place switches: the instrumented code evaluates the operands itself, so they may suspend, jump, or smart-cast ---
            /** True when the mutant of this site replaces the original code. */
            public fun switched(siteId: Int, infect: Boolean = true): Boolean {
                if (mode == "replay" && siteId == activeSite) {
                    activeHit()
                    if (infect) markInfected()
                    return true
                }
                reached(siteId)
                return false
            }

            /** Always true. */
            public fun markReached(siteId: Int) {
                if (mode != "trace") return
                val s = stats.computeIfAbsent(siteId) { SiteStats() }
                synchronized(s) { s.hitCount++; recordCaller(s) }
            }

            public fun reached(siteId: Int): Boolean {
                if (mode == "trace") {
                    val s = stats.computeIfAbsent(siteId) { SiteStats() }
                    synchronized(s) { s.hitCount++; recordCaller(s) }
                } else if (mode == "replay" && siteId == activeSite) {
                    activeHit()
                }
                return true
            }

            public fun drops(siteId: Int, mutant: String): Boolean =
                mode == "replay" && siteId == activeSite && mutantSpec == mutant

            public fun logicalEnd(siteId: Int): Boolean {
                if (mode == "trace") {
                    val s = stats.computeIfAbsent(siteId) { SiteStats() }
                    synchronized(s) { recordLogic(s, 4) }
                } else if (drops(siteId, "drop:lhs")) markInfected()
                return true
            }

            public fun logicalSwap(siteId: Int, neutral: Boolean, value: Boolean): Boolean {
                if (mode == "trace") {
                    val s = stats.computeIfAbsent(siteId) { SiteStats() }
                    synchronized(s) { recordLogic(s, if (value == neutral) 4 else 1) }
                } else if (mode == "replay" && siteId == activeSite && value == neutral) markInfected()
                return value
            }

            /** Records whether an operand differs from [neutral], the value that a dropped operand has. */
            public fun operand(siteId: Int, value: Boolean, neutral: Boolean, bit: Int): Boolean {
                if (mode == "trace" && value != neutral) {
                    val s = stats.computeIfAbsent(siteId) { SiteStats() }
                    synchronized(s) {
                        s.diffMask = s.diffMask or (1L shl bit)
                        recordLogic(s, 1 shl bit)
                    }
                }
                return value
            }

            /** Records whether a value that the mutant replaces by the fallback or by `null` was ever present. */
            public fun <T> seen(siteId: Int, value: T): T {
                if (mode == "trace" && value != null) recordDifference(siteId, 1L)
                return value
            }

            /** Records whether [mutant], which must not have effects, gives another result than [original]. */
            public inline fun <T> compared(siteId: Int, original: T, mutant: () -> T): T {
                if (mode == "trace") {
                    val same = try {
                        isSameValue(original, mutant())
                    } catch (_: Exception) {
                        false
                    }
                    if (!same) recordDifference(siteId, 1L)
                }
                return original
            }

            /** Marks a site that was already counted: its observations do not show what a mutant would do. */
            public fun preventPruning(siteId: Int) {
                if (mode != "trace") return
                val s = stats.computeIfAbsent(siteId) { SiteStats() }
                synchronized(s) { s.observedNaN = true }
            }

            public fun recordDifference(siteId: Int, bits: Long) {
                val s = stats.computeIfAbsent(siteId) { SiteStats() }
                synchronized(s) { s.diffMask = s.diffMask or bits }
            }

            /** False unless no test could tell the values apart, so objects with their own `equals` must be identical. */
            public fun isSameValue(a: Any?, b: Any?): Boolean = a === b || isPlainValue(a) && a == b

            public fun isPlainValue(value: Any?): Boolean = when (value) {
                is String, is Boolean, is Char, is Int, is Long, is Double, is Float, is Short, is Byte,
                is java.math.BigDecimal, is java.math.BigInteger -> true
                null -> false
                else -> value.javaClass.name.let { it.startsWith("java.time.") || it.startsWith("kotlin.time.") || it.startsWith("kotlin.U") }
            }

            /**
             * Kind of a type whose operators are members of Kotlin itself, or 0. The compiler picks the overload by the declared
             * type, like the operator: `Int?` or `Any` operands get 0 whatever they hold, because their operator is an extension
             * of the project, which must not run more often than in the original code.
             */
            public fun builtinKind(value: Byte): Int = 1
            public fun builtinKind(value: Short): Int = 1
            public fun builtinKind(value: Int): Int = 1
            public fun builtinKind(value: Long): Int = 1
            public fun builtinKind(value: Float): Int = 1
            public fun builtinKind(value: Double): Int = 1
            public fun builtinKind(value: String): Int = 2
            public fun builtinKind(value: Char): Int = 3
            public fun builtinKind(value: Boolean): Int = 4
            public fun builtinKind(value: Any?): Int = 0

            /** [compare] applies the operator with the given code, or tells for -1 whether it is built in. */
            public inline fun <A, B> orderOf(siteId: Int, lhs: A, rhs: B, opCode: Int, compare: (A, B, Int) -> Boolean): Boolean {
                reached(siteId)
                if (mode == "replay" && siteId == activeSite) {
                    val result = compare(lhs, rhs, mutatedOrder(opCode))
                    recordReplacement(if (compare(lhs, rhs, -1)) compare(lhs, rhs, opCode) else null, result)
                    return result
                }
                val original = compare(lhs, rhs, opCode)
                if (mode == "trace") {
                    recordOrder(
                        siteId,
                        original,
                        when {
                            !compare(lhs, rhs, -1) -> 7
                            compare(lhs, rhs, 0) -> 1
                            compare(lhs, rhs, 2) -> 4
                            compare(lhs, rhs, 1) -> 2
                            else -> 0
                        },
                    )
                }
                return original
            }

            public fun mutatedOrder(opCode: Int): Int = decoded.op ?: opCode

            /** [order] is a bit of the order mask, all bits if the order is unknown, or 0 for NaN. */
            public fun recordOrder(siteId: Int, original: Boolean, order: Int) {
                val s = stats.computeIfAbsent(siteId) { SiteStats() }
                synchronized(s) {
                    s.orderMask = s.orderMask or order
                    s.boolMask = s.boolMask or (if (original) 2 else 1)
                    if (order == 0) s.observedNaN = true
                }
            }

            /**
             * The types of the operands, and with them the operators, are those the compiler infers at the call. Only operators of
             * numbers run in addition to the program: others may have effects.
             */
            public inline fun <A, B, R> arithOf(
                siteId: Int,
                lhs: A,
                rhs: B,
                isNumeric: (A, B) -> Boolean,
                original: (A, B) -> R,
            ): Arithmetic<A, B, R> {
                reached(siteId)
                if (mode == "replay" && siteId == activeSite) {
                    val isComparable = isNumeric(lhs, rhs)
                    // The original result only tells whether the mutant changed anything, so it may fail here.
                    val result = if (isComparable) runCatching { original(lhs, rhs) }.getOrNull() else null
                    return Arithmetic(siteId, lhs, rhs, true, isComparable, result)
                }
                val result = try {
                    original(lhs, rhs)
                } catch (failure: Throwable) {
                    // The mutant may return a value here, and `or` is never reached.
                    preventPruning(siteId)
                    throw failure
                }
                return Arithmetic(siteId, lhs, rhs, false, mode == "trace" && isNumeric(lhs, rhs), result)
            }

            public class Arithmetic<A, B, R>(
                public val siteId: Int,
                public val lhs: A,
                public val rhs: B,
                public val isMutated: Boolean,
                public val isComparable: Boolean,
                public val original: R?,
            ) {
                /** Fixing `R` before this call keeps a mutant of another type from changing the type of the expression. */
                public inline fun or(mutant: (A, B) -> R): R {
                    if (isMutated) {
                        val result = try {
                            mutant(lhs, rhs)
                        } catch (failure: Throwable) {
                            // The program may swallow the exception. Numbers without an original result failed the same way.
                            if (original != null || !isComparable) recordReplacement(original, null)
                            throw failure
                        }
                        recordReplacement(original, result)
                        return result
                    }
                    if (mode == "trace") {
                        val same = isComparable && try {
                            isSameValue(original, mutant(lhs, rhs))
                        } catch (_: Exception) {
                            false
                        }
                        if (!same) recordDifference(siteId, -1L)
                    }
                    @Suppress("UNCHECKED_CAST")
                    return original as R
                }
            }

            public fun recordReplacement(original: Any?, mutant: Any?) {
                if (!isPlainValue(mutant) || !isSameValue(original, mutant)) markInfected()
            }

            // --- Literal, Return, Unary, Range, and Rounding-Order probes ---
            public fun litInt(siteId: Int, orig: Int): Int {
                if (mode == "trace") {
                    val s = stats.computeIfAbsent(siteId) { SiteStats() }
                    synchronized(s) { s.hitCount++; recordCaller(s) }
                    return orig
                }
                if (mode == "replay" && siteId == activeSite) {
                    activeHit()
                    val mut = when (mutantSpec) {
                        "lit:minus1" -> orig - 1
                        "lit:plus1" -> orig + 1
                        else -> orig
                    }
                    if (mut != orig) markInfected()
                    return mut
                }
                return orig
            }

            /**
             * An unsuffixed literal argument or default value takes the parameter type (`Long`, `Short`, `Byte`, or `Int`). The type
             * parameter keeps that inference and the choice between overloads, which an `Int` result would change.
             */
            public fun <T> litArg(siteId: Int, orig: T): T {
                if (mode == "trace") {
                    val s = stats.computeIfAbsent(siteId) { SiteStats() }
                    synchronized(s) { s.hitCount++; recordCaller(s) }
                    return orig
                }
                if (mode == "replay" && siteId == activeSite) {
                    activeHit()
                    val delta = when (mutantSpec) {
                        "lit:minus1" -> -1
                        "lit:plus1" -> 1
                        else -> 0
                    }
                    val mut: Any? = when (orig) {
                        is Int -> orig + delta
                        is Long -> orig + delta
                        is Short -> (orig + delta).toShort()
                        is Byte -> (orig + delta).toByte()
                        else -> orig
                    }
                    if (mut != orig) markInfected()
                    @Suppress("UNCHECKED_CAST")
                    return mut as T
                }
                return orig
            }

            public fun litLong(siteId: Int, orig: Long): Long {
                if (mode == "trace") {
                    val s = stats.computeIfAbsent(siteId) { SiteStats() }
                    synchronized(s) { s.hitCount++; recordCaller(s) }
                    return orig
                }
                if (mode == "replay" && siteId == activeSite) {
                    activeHit()
                    val mut = when (mutantSpec) {
                        "lit:minus1" -> orig - 1L
                        "lit:plus1" -> orig + 1L
                        else -> orig
                    }
                    if (mut != orig) markInfected()
                    return mut
                }
                return orig
            }

            public fun litBool(siteId: Int, orig: Boolean): Boolean {
                if (mode == "trace") {
                    val s = stats.computeIfAbsent(siteId) { SiteStats() }
                    synchronized(s) { s.hitCount++; recordCaller(s) }
                    return orig
                }
                if (mode == "replay" && siteId == activeSite) {
                    activeHit()
                    if (mutantSpec == "lit:bool") {
                        markInfected()
                        return !orig
                    }
                }
                return orig
            }

            public fun litStr(siteId: Int, orig: String): String {
                if (mode == "trace") {
                    val s = stats.computeIfAbsent(siteId) { SiteStats() }
                    synchronized(s) { s.hitCount++; recordCaller(s) }
                    return orig
                }
                if (mode == "replay" && siteId == activeSite) {
                    activeHit()
                    if (mutantSpec == "lit:str") {
                        markInfected()
                        return if (orig.isEmpty()) "mutated" else ""
                    }
                }
                return orig
            }

            public fun <T> retVal(siteId: Int, expr: () -> T): T {
                if (mode == "replay" && siteId == activeSite) {
                    activeHit()
                    val rep = decoded.replacement
                    val mut: Any? = when (rep) {
                        "true" -> true
                        "false" -> false
                        "0" -> 0
                        "1" -> 1
                        "0L" -> 0L
                        "1L" -> 1L
                        "0.0" -> 0.0
                        "0.0f" -> 0.0f
                        "\"\"" -> ""
                        "null" -> null
                        else -> return expr()
                    }
                    // Lazy evaluation: do NOT evaluate expr() when mutated so side effects in the
                    // original return expression are dropped just like a physical source edit.
                    markInfected()
                    @Suppress("UNCHECKED_CAST")
                    return mut as T
                }
                val orig = try {
                    expr()
                } catch (t: Throwable) {
                    recordTraceException(siteId)
                    throw t
                }
                if (mode == "trace") {
                    val s = stats.computeIfAbsent(siteId) { SiteStats() }
                    synchronized(s) {
                        s.hitCount++
                        if (orig != true) s.diffMask = s.diffMask or (1L shl 0)
                        if (orig != false) s.diffMask = s.diffMask or (1L shl 1)
                        if (orig != 0 && orig != 0L && orig != 0.0 && orig != 0.0f) s.diffMask = s.diffMask or (1L shl 2)
                        if (orig != 1 && orig != 1L) s.diffMask = s.diffMask or (1L shl 3)
                        if (orig != "") s.diffMask = s.diffMask or (1L shl 4)
                        if (orig != null) s.diffMask = s.diffMask or (1L shl 5)
                        recordCaller(s)
                    }
                }
                return orig
            }

            /** Stands for `!operand`. */
            public fun unaryNot(siteId: Int, operand: Boolean): Boolean {
                if (mode == "trace") {
                    val s = stats.computeIfAbsent(siteId) { SiteStats() }
                    synchronized(s) { s.hitCount++; recordCaller(s) }
                    return !operand
                }
                if (mode == "replay" && siteId == activeSite && mutantSpec == "unary:not") {
                    activeHit()
                    markInfected()
                    return operand
                }
                return !operand
            }

            public fun unaryNeg(siteId: Int, x: Int): Int {
                val orig = -x
                if (mode == "trace") {
                    val s = stats.computeIfAbsent(siteId) { SiteStats() }
                    synchronized(s) { s.hitCount++; recordCaller(s) }
                    return orig
                }
                if (mode == "replay" && siteId == activeSite && mutantSpec == "unary:neg") {
                    activeHit()
                    if (x != orig) markInfected()
                    return x
                }
                return orig
            }

            public fun unaryNeg(siteId: Int, x: Long): Long {
                val orig = -x
                if (mode == "trace") {
                    val s = stats.computeIfAbsent(siteId) { SiteStats() }
                    synchronized(s) { s.hitCount++; recordCaller(s) }
                    return orig
                }
                if (mode == "replay" && siteId == activeSite && mutantSpec == "unary:neg") {
                    activeHit()
                    if (x != orig) markInfected()
                    return x
                }
                return orig
            }

            public fun unaryNeg(siteId: Int, x: Double): Double {
                val orig = -x
                if (mode == "trace") {
                    val s = stats.computeIfAbsent(siteId) { SiteStats() }
                    synchronized(s) { s.hitCount++; recordCaller(s) }
                    return orig
                }
                if (mode == "replay" && siteId == activeSite && mutantSpec == "unary:neg") {
                    activeHit()
                    if (x.toRawBits() != orig.toRawBits()) markInfected()
                    return x
                }
                return orig
            }

            public fun rangeIncl(siteId: Int, start: Int, end: Int): IntRange {
                val orig = start..end
                if (mode == "trace") {
                    val s = stats.computeIfAbsent(siteId) { SiteStats() }
                    synchronized(s) {
                        s.hitCount++
                        if (start <= end) s.diffMask = s.diffMask or 1L
                        recordCaller(s)
                    }
                    return orig
                }
                if (mode == "replay" && siteId == activeSite && mutantSpec == "range:swap") {
                    activeHit()
                    val mut = start until end
                    if (mut != orig) markInfected()
                    return mut
                }
                return orig
            }

            public fun rangeUntil(siteId: Int, start: Int, end: Int): IntRange {
                val orig = start until end
                if (mode == "trace") {
                    val s = stats.computeIfAbsent(siteId) { SiteStats() }
                    synchronized(s) {
                        s.hitCount++
                        if (start <= end) s.diffMask = s.diffMask or 1L
                        recordCaller(s)
                    }
                    return orig
                }
                if (mode == "replay" && siteId == activeSite && mutantSpec == "range:swap") {
                    activeHit()
                    val mut = start..end
                    if (mut != orig) markInfected()
                    return mut
                }
                return orig
            }

            // Trace the original branch once, including its inner probes. Without the individual
            // operands the difference is unknown, so never prune this site before replay.
            public fun roundingActive(siteId: Int): Boolean {
                if (mode == "trace") {
                    val s = stats.computeIfAbsent(siteId) { SiteStats() }
                    synchronized(s) { s.hitCount++; recordCaller(s); s.diffMask = s.diffMask or 1L }
                }
                return mode == "replay" && activeSite == siteId
            }

            public fun mulDiv(siteId: Int, a: Int, b: Int, c: Int): Int {
                if (mode == "replay" && siteId == activeSite && mutantSpec == "ro:divfirst") {
                    activeHit()
                    val mut = (a / c) * b
                    val orig = runCatching { (a * b) / c }
                    if (orig.isFailure || orig.getOrNull() != mut) markInfected()
                    return mut
                }
                if (mode == "trace") {
                    val s = stats.computeIfAbsent(siteId) { SiteStats() }
                    synchronized(s) { s.hitCount++; recordCaller(s); if (c == 0) s.observedNaN = true }
                    val orig = (a * b) / c
                    if (c != 0 && ((a / c) * b) != orig) {
                        synchronized(s) { s.diffMask = s.diffMask or 1L }
                    }
                    return orig
                }
                return (a * b) / c
            }

            public fun mulDiv(siteId: Int, a: Long, b: Long, c: Long): Long {
                if (mode == "replay" && siteId == activeSite && mutantSpec == "ro:divfirst") {
                    activeHit()
                    val mut = (a / c) * b
                    val orig = runCatching { (a * b) / c }
                    if (orig.isFailure || orig.getOrNull() != mut) markInfected()
                    return mut
                }
                if (mode == "trace") {
                    val s = stats.computeIfAbsent(siteId) { SiteStats() }
                    synchronized(s) { s.hitCount++; recordCaller(s); if (c == 0L) s.observedNaN = true }
                    val orig = (a * b) / c
                    if (c != 0L && ((a / c) * b) != orig) {
                        synchronized(s) { s.diffMask = s.diffMask or 1L }
                    }
                    return orig
                }
                return (a * b) / c
            }

            public fun shouldSkip(siteId: Int): Boolean {
                if (mode == "trace") {
                    val s = stats.computeIfAbsent(siteId) { SiteStats() }
                    synchronized(s) { s.hitCount++; recordCaller(s) }
                    return false
                }
                if (mode == "replay" && siteId == activeSite && mutantSpec == "skip:stmt") {
                    activeHit()
                    markInfected()
                    return true
                }
                return false
            }

            private fun markInfected() {
                infected.set(true)
                val current = currentTestTl.get()
                if (current == null && (replayStackWalks.get() >= MAX_STACK_WALKS ||
                        replayStackWalks.getAndIncrement() >= MAX_STACK_WALKS)) return
                (current ?: currentTestCaller())?.let { flippedTests.add(testListEntry(it.first)) }
            }

            // Backticked Kotlin names may contain commas, which separate the entries of the reported lists.
            private fun testListEntry(name: String): String = name.replace(',', ';').replace('\t', ' ')

            // Class names select tests again later, so unlike test names they are escaped reversibly.
            private fun classListEntry(name: String): String =
                name.replace("%", "%25").replace(",", "%2C").replace("\t", "%09")

            private fun recordCaller(s: SiteStats, logicBit: Int = 0) {
                val current = currentTestTl.get()
                if (current != null) {
                    if (current === s.lastCaller && logicBit == s.lastLogicBit) return
                    s.lastCaller = current
                    s.lastLogicBit = logicBit
                    if (logicBit == 0 && s.tests.size >= 32 && current.second in s.testClasses) return
                } else if (s.stackWalks >= MAX_STACK_WALKS) {
                    // Gradle may reuse this thread for another test. Never restrict replay to sampled classes.
                    s.hasUnattributedHit = true
                    return
                } else {
                    s.stackWalks++
                }
                val caller = current ?: currentTestCaller() ?: run {
                    s.hasUnattributedHit = true
                    return
                }
                val name = testListEntry(caller.first)
                if (s.tests.size < 32) s.tests.add(name)
                if (logicBit != 0 && name in s.tests) s.logicByTest[name] = (s.logicByTest[name] ?: 0) or logicBit
                s.testClasses.add(caller.second)
            }

            private fun cmpDoubleImpl(siteId: Int, l: Double, r: Double, opCode: Int): Boolean {
                val orig = evalDouble(l, r, opCode)
                if (mode == "trace") {
                    recordDouble(siteId, l, r, orig)
                    return orig
                }
                if (mode == "replay" && siteId == activeSite) {
                    activeHit()
                    val mut = evalMutatedDouble(l, r, opCode)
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

            private fun evalMutatedInt(l: Int, r: Int, opCode: Int, d: Decoded): Boolean {
                return evalLong(l.toLong(), d.threshold ?: (r + d.intMargin).toLong(), d.op ?: opCode)
            }

            private fun evalMutatedLong(l: Long, r: Long, opCode: Int, d: Decoded): Boolean {
                return evalLong(l, d.threshold ?: (r + d.margin), d.op ?: opCode)
            }

            private fun evalMutatedDouble(l: Double, r: Double, opCode: Int): Boolean {
                val d = decoded
                return evalDouble(l, d.floating ?: r, d.op ?: opCode)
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

            // Thread-local attribution prevents cross-contamination during parallel JUnit execution
            private val currentTestTl = ThreadLocal<Pair<String, String>?>()

            public fun setCurrentTest(testName: String?, className: String?) {
                if (testName == null || className == null) {
                    currentTestTl.remove()
                } else {
                    currentTestTl.set(testName to className)
                }
            }

            private val TEST_CLASS_SUFFIXES = listOf("Test", "Tests", "Spec")

            private val FRAMEWORK_PREFIXES = listOf("org.junit.", "org.gradle.", "tmt_runtime.", "io.kotest.", "kotlinx.coroutines.")

            // Coroutine and lambda bodies compile to `FooTest${'$'}method${'$'}1.invokeSuspend`: report `FooTest.method` instead.
            private fun testNameFromFrame(className: String, methodName: String): String {
                if (methodName != "invokeSuspend" && methodName != "invoke") return "${'$'}className.${'$'}methodName"
                val segments = className.split('${'$'}')
                val lambdaIndex = segments.indexOfFirst { segment -> segment.all { it.isDigit() } }
                if (lambdaIndex <= 0) return "${'$'}className.${'$'}methodName"
                // Nested class names start in upper case. A Kotest spec body has no enclosing method, only its class.
                val classes = segments.take(1) + segments.subList(1, lambdaIndex).takeWhile { it.first().isUpperCase() }
                val method = segments.subList(classes.size, lambdaIndex).firstOrNull()
                return classes.joinToString("${'$'}") + (if (method != null) "." + method else "")
            }

            private fun currentTestCaller(): Pair<String, String>? {
                val tl = currentTestTl.get()
                if (tl != null) return tl
                val trace = Thread.currentThread().stackTrace
                for (frame in trace) {
                    val cls = frame.className
                    if (TEST_CLASS_SUFFIXES.any { cls.endsWith(it) || cls.contains(it + '${'$'}') }) {
                        if (FRAMEWORK_PREFIXES.none { cls.startsWith(it) }) {
                            val topCls = cls.substringBefore('${'$'}')
                            return testNameFromFrame(cls, frame.methodName) to topCls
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
                                    .append(s.testClasses.joinToString(",") { classListEntry(it) })
                                    .append('\t').append(s.hasUnattributedHit)
                                    .append('\t').append(s.logicalMasks())
                                    .append('\n')
                            }
                        }
                        file.writeText(sb.toString().ifEmpty { "#TMT-OBS-COMPLETE\n" })
                    } else if (mode == "replay" && !replayDirPath.isNullOrBlank()) {
                        val dir = File(replayDirPath)
                        dir.mkdirs()
                        val file = File(dir, "${'$'}jvmTag.txt")
                        val content = buildString {
                            append("hitLimitExceeded=").append(hits.get() > hitLimit).append('\n')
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
         * Persistent in-process JUnit worker supporting both JUnit Platform (JUnit 5 / Jupiter / Vintage)
         * and JUnit 4 (`JUnitCore` for Android unit tests) via reflection with zero extra dependencies.
         *
         * Isolates protocol framing onto the original FileDescriptor.in / FileDescriptor.out streams
         * with per-process random nonce and request sequence IDs so test stdout/stdin interference
         * (print without newline, fake RESULT lines, System.setOut, System.in reads) cannot corrupt verdicts.
         */
        public object __TmtKotlinWorker__ {
            private object Runtimes {
                private val instances = (listOf(__TmtKotlinRuntime__::class.java.name) +
                    System.getenv("TMT_KOTLIN_RUNTIME_CLASSES").orEmpty().split(',')).filter { it.isNotBlank() }
                    .distinct().mapNotNull { name ->
                        try { Class.forName(name).getField("INSTANCE").get(null) }
                        catch (_: ClassNotFoundException) { null }
                    }
                private val methods = instances.map { runtime ->
                    runtime.javaClass.methods.associateBy { it.name to it.parameterCount }
                }

                private fun invoke(name: String, vararg args: Any?): List<Any?> = instances.mapIndexed { index, runtime ->
                    methods[index].getValue(name to args.size).invoke(runtime, *args)
                }

                fun configureInProcessTrace() { invoke("configureInProcessTrace") }
                fun hasAnyHit(): Boolean = invoke("hasAnyHit").any { it == true }
                fun configureInProcessReplay(site: Int, code: String, limit: Long, siblings: String) { invoke("configureInProcessReplay", site, code, limit, siblings) }
                fun setCurrentTest(test: String?, cls: String?) { invoke("setCurrentTest", test, cls) }
                var onLimit: (() -> Unit)? = null
                    set(value) { field = value; invoke("setOnLimit", value) }

                fun writeObservationsToFile(file: File) {
                    instances.forEachIndexed { index, runtime ->
                        val out = if (index == 0) file else File(file.parentFile, file.nameWithoutExtension + "-" + index + ".tsv")
                        runtime.javaClass.getMethod("writeObservationsToFile", File::class.java).invoke(runtime, out)
                    }
                }

                fun snapshotReplayState(): Pair<Triple<Boolean, Boolean, List<String>>, Long> {
                    val snapshots = invoke("snapshotReplayState", true) as List<Pair<Triple<Boolean, Boolean, List<String>>, Long>>
                    val states = snapshots.map { it.first }
                    val mask = snapshots.fold(0L) { bits, snapshot -> bits or snapshot.second }
                    return Triple(states.any { it.first }, states.any { it.second }, states.flatMap { it.third }.distinct().sorted()) to mask
                }
            }

            private val b64Enc = java.util.Base64.getUrlEncoder().withoutPadding()
            private val emptyIn = java.io.ByteArrayInputStream(ByteArray(0))

            private fun b64(s: String): String =
                b64Enc.encodeToString(s.toByteArray(Charsets.UTF_8))

            // Class names may contain commas and spaces, so the protocol joins encoded names.
            private fun encodeClassNames(names: Collection<String>): String = names.joinToString(",") { b64(it) }

            private fun decodeClassNames(encoded: String): List<String> =
                encoded.split(',').filter { it.isNotEmpty() }
                    .map { String(java.util.Base64.getUrlDecoder().decode(it), Charsets.UTF_8) }

            @JvmStatic
            public fun main(args: Array<String>) {
                val nonce = System.getenv("TMT_KOTLIN_WORKER_NONCE").orEmpty()
                val protoIn = BufferedReader(
                    InputStreamReader(java.io.FileInputStream(java.io.FileDescriptor.`in`), Charsets.UTF_8),
                )
                val protoOut = java.io.BufferedOutputStream(java.io.FileOutputStream(java.io.FileDescriptor.out))
                val origErr = System.err

                fun isolateStdStreams() {
                    runCatching { System.setIn(emptyIn) }
                    runCatching { System.setOut(origErr) }
                }

                fun sendFrame(seq: Long, type: String, payload: String) {
                    val frame = "\n@@TMT:${'$'}nonce:${'$'}seq:${'$'}type:${'$'}payload\n"
                    val bytes = frame.toByteArray(Charsets.UTF_8)
                    synchronized(protoOut) {
                        protoOut.write(bytes)
                        protoOut.flush()
                    }
                }

                isolateStdStreams()

                val hasJUnit5 = when (System.getenv("TMT_KOTLIN_TEST_FRAMEWORK")) {
                    "junit4" -> false
                    "junit-platform" -> true
                    null, "auto" -> runCatching {
                        Class.forName("org.junit.platform.launcher.core.LauncherFactory")
                    }.isSuccess
                    else -> error("Unsupported test framework")
                }
                if (hasJUnit5) {
                    runJUnitPlatformLoop(protoIn, ::sendFrame, ::isolateStdStreams)
                } else {
                    runJUnit4Loop(protoIn, ::sendFrame, ::isolateStdStreams)
                }
            }

            /**
             * Loads every requested class without running static initializers. A class that cannot be loaded means
             * tests would silently go missing from the worker, so it fails the request and the caller falls back to Gradle.
             */
            private fun loadRequestedClasses(classNames: List<String>): List<Class<*>> {
                val loader = __TmtKotlinWorker__::class.java.classLoader
                val unloadable = mutableListOf<String>()
                val loaded = mutableListOf<Class<*>>()
                for (name in classNames) {
                    try {
                        val cls = Class.forName(name, false, loader)
                        if (isNamedClass(cls)) loaded.add(cls)
                    } catch (t: Throwable) {
                        // An anonymous class (`${'$'}1`) may extend a type missing at run time, and it never holds tests.
                        val isNumbered = name.substringAfterLast('${'$'}', "").let { it.isNotEmpty() && it.all(Char::isDigit) }
                        if (t is LinkageError && isNumbered) continue
                        unloadable.add("${'$'}name (${'$'}{t.javaClass.simpleName})")
                    }
                }
                if (unloadable.isNotEmpty()) {
                    val more = if (unloadable.size > 10) " (+${'$'}{unloadable.size - 10} more)" else ""
                    throw IllegalStateException(
                        "Could not load ${'$'}{unloadable.size} test class(es): ${'$'}{unloadable.take(10).joinToString(", ")}${'$'}more",
                    )
                }
                return loaded
            }

            /** False for compiler-generated, anonymous, and local classes and for the members of the latter two. */
            private fun isNamedClass(cls: Class<*>): Boolean =
                !cls.isSynthetic &&
                    generateSequence<Class<*>>(cls) { it.enclosingClass }.none { it.isAnonymousClass || it.isLocalClass }

            private fun loadAnnotationType(name: String): Class<out Annotation>? =
                runCatching { Class.forName(name) as Class<out Annotation> }.getOrNull()

            private fun isStaticClass(cls: Class<*>): Boolean = java.lang.reflect.Modifier.isStatic(cls.modifiers)

            private fun isAbstractOrEnum(cls: Class<*>): Boolean =
                cls.isInterface || cls.isEnum || java.lang.reflect.Modifier.isAbstract(cls.modifiers)

            // `@RunWith(Enclosed::class)` already runs its nested classes; selecting them again would run them twice.
            private fun isInsideEnclosedRunner(cls: Class<*>, runWithType: Class<out Annotation>?): Boolean {
                if (runWithType == null) return false
                var outer: Class<*>? = cls.enclosingClass
                while (outer != null) {
                    val runWith = outer.getAnnotation(runWithType)
                    if (runWith != null) {
                        val runner = runWithType.getMethod("value").invoke(runWith) as? Class<*>
                        if (runner?.name == "org.junit.experimental.runners.Enclosed") return true
                    }
                    outer = outer.enclosingClass
                }
                return false
            }

            /** JUnit 4 builds the tests of such a class from `public static Test suite()`, not from its own methods. */
            private fun hasSuiteMethod(cls: Class<*>, junit3TestType: Class<*>?): Boolean =
                junit3TestType != null && cls.methods.any {
                    it.name == "suite" && it.parameterTypes.isEmpty() &&
                        java.lang.reflect.Modifier.isStatic(it.modifiers) && junit3TestType.isAssignableFrom(it.returnType)
                }

            /**
             * Keeps only classes JUnit 4 can run. `JUnitCore` reports an `initializationError` for file facades (`*Kt`)
             * and test helpers, which would otherwise fail the whole worker baseline.
             */
            private fun selectJUnit4Classes(loaded: List<Class<*>>): List<Class<*>> {
                val testType = loadAnnotationType("org.junit.Test")
                val runWithType = loadAnnotationType("org.junit.runner.RunWith")
                val testCaseType = runCatching { Class.forName("junit.framework.TestCase") }.getOrNull()
                val junit3TestType = runCatching { Class.forName("junit.framework.Test") }.getOrNull()
                val selected = loaded.distinct().filter { cls ->
                    val isInner = cls.enclosingClass != null && !isStaticClass(cls)
                    when {
                        isAbstractOrEnum(cls) || !java.lang.reflect.Modifier.isPublic(cls.modifiers) -> false
                        isInsideEnclosedRunner(cls, runWithType) -> false
                        runWithType != null && cls.isAnnotationPresent(runWithType) -> true
                        hasSuiteMethod(cls, junit3TestType) -> true
                        isInner && cls.constructors.none { it.parameterTypes.isEmpty() } -> false
                        testCaseType != null && testCaseType.isAssignableFrom(cls) -> true
                        // Static methods cannot be tests: `DefaultImpls` copies the methods of a test interface as static ones.
                        else -> testType != null && cls.methods.any {
                            it.isAnnotationPresent(testType) && !java.lang.reflect.Modifier.isStatic(it.modifiers)
                        }
                    }
                }
                if (selected.isEmpty()) {
                    throw IllegalStateException("No runnable JUnit 4 test class among ${'$'}{loaded.size} compiled class(es)")
                }
                return selected
            }

            /**
             * Resolves class selectors the way Gradle does: inner (`@Nested`) classes are discovered through their
             * enclosing class, so they map to it; static nested classes are only discovered when selected themselves.
             */
            private fun selectPlatformClassNames(loaded: List<Class<*>>): List<String> {
                val runWithType = loadAnnotationType("org.junit.runner.RunWith")
                val selected = LinkedHashSet<String>()
                for (cls in loaded) {
                    var target: Class<*> = cls
                    while (!isStaticClass(target)) target = target.enclosingClass ?: break
                    val isNested = target.enclosingClass != null
                    if (isNested && (isAbstractOrEnum(target) || isInsideEnclosedRunner(target, runWithType))) continue
                    selected.add(target.name)
                }
                if (selected.isEmpty()) {
                    throw IllegalStateException("No selectable test class among ${'$'}{loaded.size} compiled class(es)")
                }
                return selected.toList()
            }

            private val junit4Inventory = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

            @JvmStatic public fun junit4Test(cls: String?, method: String?) {
                if (cls != null && method != null) junit4Inventory.add(cls + "." + method)
                Runtimes.setCurrentTest(if (cls == null) null else cls + "." + method, cls)
            }

            @JvmStatic public fun junit4Skipped(cls: String?, method: String?) {
                if (cls != null && method != null) junit4Inventory.remove(cls + "." + method)
            }

            private fun runJUnit4Loop(
                reader: BufferedReader,
                sendFrame: (Long, String, String) -> Unit,
                isolateStdStreams: () -> Unit,
            ) {
                val coreCls = Class.forName("org.junit.runner.JUnitCore")
                val listenerType = Class.forName("org.junit.runner.notification.RunListener")
                val listener = object : ClassLoader(coreCls.classLoader) {
                    fun create(): Any {
                        val bytes = java.util.Base64.getDecoder().decode("${junit4Listener()}")
                        return defineClass(null, bytes, 0, bytes.size).getDeclaredConstructor().newInstance()
                    }
                }.create()
                fun newCore(): Any = coreCls.getDeclaredConstructor().newInstance().also {
                    coreCls.getMethod("addListener", listenerType).invoke(it, listener)
                }
                val classArrayCls = java.lang.reflect.Array.newInstance(Class::class.java, 0).javaClass
                val runMethod = coreCls.getMethod("run", classArrayCls)
                sendFrame(0L, "READY", "")

                while (true) {
                    val line = reader.readLine() ?: break
                    if (line == "QUIT") {
                        kotlin.system.exitProcess(0)
                    }
                    if (line.startsWith("TRACE\t")) {
                        val parts = line.split('\t')
                        if (parts.size < 4) continue
                        val seq = parts[1].toLongOrNull() ?: continue
                        val obsFile = File(parts[2])
                        val encodedNames = parts[3]
                        Runtimes.configureInProcessTrace()
                        var executed = 0
                        var failed = 0
                        isolateStdStreams()
                        try {
                            junit4Inventory.clear()
                            val core = newCore()
                            val loaded = selectJUnit4Classes(loadRequestedClasses(decodeClassNames(encodedNames)))
                            val arr = java.lang.reflect.Array.newInstance(Class::class.java, loaded.size)
                            for (i in loaded.indices) java.lang.reflect.Array.set(arr, i, loaded[i])
                            val res = runMethod.invoke(core, arr)
                            executed = res.javaClass.getMethod("getRunCount").invoke(res) as Int
                            failed = res.javaClass.getMethod("getFailureCount").invoke(res) as Int
                            Runtimes.writeObservationsToFile(obsFile)
                            sendFrame(seq, "TRACED", "${'$'}executed\t${'$'}failed\t${'$'}{encodeClassNames(loaded.map { it.name })}\t${'$'}{encodeClassNames(junit4Inventory.sorted())}")
                        } catch (t: Throwable) {
                            sendFrame(seq, "ERROR", b64("${'$'}{t.javaClass.simpleName}: ${'$'}{t.message?.replace('\n', ' ')}"))
                        } finally {
                            isolateStdStreams()
                        }
                        continue
                    }
                    if (!line.startsWith("RUN\t")) continue
                    val parts = line.split('\t')
                    if (parts.size < 5) continue
                    val seq = parts[1].toLongOrNull() ?: continue
                    val siteId = parts[2].toIntOrNull() ?: continue
                    val mutantSpec = parts[3]
                    val encodedNames = parts[4]
                    Runtimes.configureInProcessReplay(siteId, mutantSpec, parts.getOrNull(5)?.toLongOrNull() ?: Long.MAX_VALUE, parts.getOrNull(6).orEmpty())
                    Runtimes.onLimit = {
                        sendFrame(seq, "LIMIT", "")
                    }
                    var executed = 0
                    var failed = 0
                    val failedNames = mutableListOf<String>()
                    isolateStdStreams()
                    try {
                        val core = newCore()
                        for (cls in selectJUnit4Classes(loadRequestedClasses(decodeClassNames(encodedNames)))) {
                            val clsName = cls.name
                            sendFrame(seq, "RUNNING", b64(clsName))
                            val arr = java.lang.reflect.Array.newInstance(Class::class.java, 1)
                            java.lang.reflect.Array.set(arr, 0, cls)
                            val res = runMethod.invoke(core, arr)
                            executed += res.javaClass.getMethod("getRunCount").invoke(res) as Int
                            val fCount = res.javaClass.getMethod("getFailureCount").invoke(res) as Int
                            failed += fCount
                            if (fCount > 0) {
                                runCatching {
                                    val failures = res.javaClass.getMethod("getFailures").invoke(res) as? List<*>
                                    failures?.forEach { failure ->
                                        val desc = failure?.javaClass?.getMethod("getDescription")?.invoke(failure)
                                        val cName = desc?.javaClass?.getMethod("getClassName")?.invoke(desc)?.toString()
                                        val mName = desc?.javaClass?.getMethod("getMethodName")?.invoke(desc)?.toString()
                                        val label = if (!cName.isNullOrBlank() && !mName.isNullOrBlank()) "${'$'}cName.${'$'}mName" else clsName
                                        if (failedNames.size < 10) failedNames.add(label.replace(',', ';').replace('\t', ' '))
                                    }
                                }
                                break
                            }
                        }
                        val (state, mask) = Runtimes.snapshotReplayState()
                        val (act, inf, flipped) = state
                        sendFrame(
                            seq,
                            "RESULT",
                            "${'$'}executed\t${'$'}failed\t${'$'}act\t${'$'}inf\t${'$'}{b64(flipped.joinToString(","))}\t${'$'}{b64(failedNames.joinToString(","))}\t${'$'}mask",
                        )
                    } catch (t: Throwable) {
                        sendFrame(seq, "ERROR", b64("${'$'}{t.javaClass.simpleName}: ${'$'}{t.message?.replace('\n', ' ')}"))
                    } finally {
                        isolateStdStreams()
                    }
                }
            }

            private fun uniqueIdSegments(uniqueId: String, type: String): List<String> =
                Regex("\\[" + type + ":([^\\]]+)\\]").findAll(uniqueId).map { it.groupValues[1] }.toList()

            // Kotest names are free text, so the platform percent-encodes them, and commas would split the reported lists.
            private fun kotestSegments(uniqueId: String, type: String): List<String> =
                uniqueIdSegments(uniqueId, type).map { raw ->
                    val decoded = try {
                        java.net.URLDecoder.decode(raw, "UTF-8")
                    } catch (_: IllegalArgumentException) {
                        raw
                    }
                    decoded.replace(',', ';').map { if (it.isISOControl()) ' ' else it }.joinToString("").trim()
                }

            private fun testClassFromUniqueId(uniqueId: String): String? =
                uniqueIdSegments(uniqueId, "class").firstOrNull() ?: kotestSegments(uniqueId, "spec").firstOrNull()

            private fun testNameFromUniqueId(uniqueId: String): String {
                val className = uniqueIdSegments(uniqueId, "class").firstOrNull()
                val methodName = uniqueIdSegments(uniqueId, "method").firstOrNull()?.substringBefore('(')
                if (className != null && methodName != null) return "${'$'}className.${'$'}methodName"
                val spec = kotestSegments(uniqueId, "spec").firstOrNull() ?: return uniqueId
                return (listOf(spec) + kotestSegments(uniqueId, "test")).joinToString(" > ")
            }

            /**
             * Remembers which selected classes ran at least one test (or test template), so replays skip the others.
             * Skipped classes and tests count as well: a condition such as `@EnabledIf` may enable them under a mutant.
             * When a test cannot be traced back to a selected class, nothing is skipped.
             */
            private class ExecutedClassRecorder {
                private val parentIds = ConcurrentHashMap<String, String>()
                private val classNames = ConcurrentHashMap<String, String>()
                private val recordedIds = ConcurrentHashMap.newKeySet<String>()
                private val isIncomplete = AtomicBoolean(false)

                fun started(testId: Any) = record(testId, isSkipped = false)

                /** The platform reports only the skipped node itself, so a skipped class never reports its tests. */
                fun skipped(testId: Any) = record(testId, isSkipped = true)

                private fun record(testId: Any, isSkipped: Boolean) {
                    try {
                        fun read(target: Any, getter: String): Any? = target.javaClass.getMethod(getter).invoke(target)
                        val uid = read(testId, "getUniqueId").toString()
                        (read(testId, "getParentId") as java.util.Optional<*>).ifPresent { parentIds[uid] = it.toString() }
                        val source = (read(testId, "getSource") as java.util.Optional<*>).orElse(null)
                        val sourceType = source?.javaClass?.simpleName
                        if (source != null && (sourceType == "ClassSource" || sourceType == "MethodSource")) {
                            classNames[uid] = read(source, "getClassName").toString()
                        }
                        // A container method may check behavior without registering any test.
                        if (isSkipped || read(testId, "isTest") as Boolean || sourceType == "MethodSource") recordedIds.add(uid)
                    } catch (_: Throwable) {
                        isIncomplete.set(true)
                    }
                }

                fun classesWithTests(targets: List<String>): List<String> {
                    val remaining = targets.toSet()
                    val used = HashSet<String>()
                    for (uid in recordedIds) {
                        // Every ancestor counts: a suite class runs the tests of other classes.
                        val found = generateSequence(uid) { parentIds[it] }.mapNotNull { classNames[it] }.filter { it in remaining }.toList()
                        if (found.isEmpty()) return targets
                        used.addAll(found)
                    }
                    return if (isIncomplete.get() || used.isEmpty()) targets else targets.filter { it in used }
                }
            }

            private fun runJUnitPlatformLoop(
                reader: BufferedReader,
                sendFrame: (Long, String, String) -> Unit,
                isolateStdStreams: () -> Unit,
            ) {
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

                fun requestFor(targets: List<String>): Any {
                    val builder = reqBuilderCls.getMethod("request").invoke(null)
                    val selectorArrayType = java.lang.reflect.Array.newInstance(
                        Class.forName("org.junit.platform.engine.DiscoverySelector"),
                        targets.size,
                    )
                    for (i in targets.indices) {
                        java.lang.reflect.Array.set(selectorArrayType, i, selectClassMethod.invoke(null, targets[i]))
                    }
                    builder.javaClass.getMethod("selectors", selectorArrayType.javaClass).invoke(builder, selectorArrayType)
                    return builder.javaClass.getMethod("build").invoke(builder)
                }

                val preload = decodeClassNames(System.getenv("TMT_KOTLIN_PRELOAD_CLASSES").orEmpty())
                val planType = Class.forName("org.junit.platform.launcher.TestPlan")
                var cachedPlan = if (preload.isEmpty()) null else runCatching {
                    Runtimes.configureInProcessTrace()
                    val request = requestFor(selectPlatformClassNames(loadRequestedClasses(preload)))
                    launcherCls.getMethod("discover", requestCls).invoke(launcher, request).takeUnless { Runtimes.hasAnyHit() }
                }.getOrNull()

                if (preload.isNotEmpty() && cachedPlan == null) {
                    sendFrame(0L, "READY_POLLUTED", "")
                    return
                }

                fun executeClasses(targets: List<String>, proxy: Any, requested: List<String>? = null) {
                    val plan = cachedPlan
                    cachedPlan = null
                    val listeners = java.lang.reflect.Array.newInstance(listenerCls, 1)
                    java.lang.reflect.Array.set(listeners, 0, proxy)
                    if (plan != null && requested == preload && !Runtimes.hasAnyHit()) {
                        launcherCls.getMethod("execute", planType, listeners.javaClass).invoke(launcher, plan, listeners)
                    } else executeMethod.invoke(launcher, requestFor(targets), listeners)
                }

                sendFrame(0L, "READY", "")

                while (true) {
                    val line = reader.readLine() ?: break
                    if (line == "QUIT") {
                        kotlin.system.exitProcess(0)
                    }
                    if (line.startsWith("TRACE\t")) {
                        val parts = line.split('\t')
                        if (parts.size < 4) continue
                        val seq = parts[1].toLongOrNull() ?: continue
                        val obsFile = File(parts[2])
                        val encodedNames = parts[3]
                        Runtimes.configureInProcessTrace()
                        val executed = java.util.concurrent.ConcurrentLinkedQueue<String>()
                        val legacy = java.util.concurrent.ConcurrentLinkedQueue<String>()
                        val failed = java.util.concurrent.ConcurrentLinkedQueue<String>()
                        val classRecorder = ExecutedClassRecorder()
                        val proxy = java.lang.reflect.Proxy.newProxyInstance(
                            listenerCls.classLoader,
                            arrayOf(listenerCls),
                        ) { _, method, mArgs ->
                            if (method.name == "executionStarted" && mArgs != null && mArgs.size == 1) {
                                val testId = mArgs[0]
                                classRecorder.started(testId)
                                val isTest = testId.javaClass.getMethod("isTest").invoke(testId) as Boolean
                                if (isTest) {
                                    val uid = testId.javaClass.getMethod("getUniqueId").invoke(testId).toString()
                                    Runtimes.setCurrentTest(testNameFromUniqueId(uid), testClassFromUniqueId(uid))
                                }
                            } else if (method.name == "executionSkipped" && mArgs != null && mArgs.size == 2) {
                                classRecorder.skipped(mArgs[0])
                            } else if (method.name == "executionFinished" && mArgs != null && mArgs.size == 2) {
                                val testId = mArgs[0]
                                val result = mArgs[1]
                                val isTest = testId.javaClass.getMethod("isTest").invoke(testId) as Boolean
                                val display = testId.javaClass.getMethod("getUniqueId").invoke(testId).toString()
                                val status = result.javaClass.getMethod("getStatus").invoke(result).toString()
                                if (isTest) {
                                    if (status == "SUCCESSFUL" || status == "FAILED") {
                                        val name = testId.javaClass.getMethod("getDisplayName").invoke(testId).toString()
                                        val reportingName = testId.javaClass.getMethod("getLegacyReportingName").invoke(testId).toString()
                                        val source = testId.javaClass.getMethod("getSource").invoke(testId) as java.util.Optional<*>
                                        val cls = source.orElse(null)?.let {
                                            runCatching { it.javaClass.getMethod("getClassName").invoke(it).toString() }.getOrNull()
                                        } ?: testClassFromUniqueId(display)
                                        val prefix = if (cls == null) "" else cls + "."
                                        executed.add(prefix + name)
                                        legacy.add(prefix + reportingName)
                                    }
                                    Runtimes.setCurrentTest(null, null)
                                }
                                if (status == "FAILED") failed.add(display)
                            }
                            null
                        }
                        isolateStdStreams()
                        try {
                            val targets = selectPlatformClassNames(loadRequestedClasses(decodeClassNames(encodedNames)))
                            executeClasses(targets, proxy)
                            Runtimes.writeObservationsToFile(obsFile)
                            val testClasses = classRecorder.classesWithTests(targets)
                            sendFrame(seq, "TRACED", "${'$'}{executed.size}\t${'$'}{failed.size}\t${'$'}{encodeClassNames(testClasses)}\t${'$'}{encodeClassNames(executed)}\t${'$'}{encodeClassNames(legacy)}")
                        } catch (t: Throwable) {
                            sendFrame(seq, "ERROR", b64("${'$'}{t.javaClass.simpleName}: ${'$'}{t.message?.replace('\n', ' ')}"))
                        } finally {
                            isolateStdStreams()
                        }
                        continue
                    }
                    if (!line.startsWith("RUN\t")) continue
                    val parts = line.split('\t')
                    if (parts.size < 5) continue
                    val seq = parts[1].toLongOrNull() ?: continue
                    val siteId = parts[2].toIntOrNull() ?: continue
                    val mutantSpec = parts[3]
                    val encodedNames = parts[4]

                    Runtimes.configureInProcessReplay(siteId, mutantSpec, parts.getOrNull(5)?.toLongOrNull() ?: Long.MAX_VALUE, parts.getOrNull(6).orEmpty())
                    Runtimes.onLimit = {
                        sendFrame(seq, "LIMIT", "")
                    }
                    val executed = java.util.concurrent.ConcurrentLinkedQueue<String>()
                    val failed = java.util.concurrent.ConcurrentLinkedQueue<String>()

                    val requested = decodeClassNames(encodedNames)
                    val pending = java.util.concurrent.ConcurrentHashMap.newKeySet<String>().apply { addAll(requested) }
                    val failedClasses = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
                    fun finish() {
                        val (state, mask) = Runtimes.snapshotReplayState()
                        val (act, inf, flipped) = state
                        sendFrame(
                            seq,
                            "RESULT",
                            "${'$'}{executed.size}\t${'$'}{failed.size}\t${'$'}act\t${'$'}inf\t${'$'}{b64(flipped.joinToString(","))}\t${'$'}{b64(failed.take(10).joinToString(","))}\t${'$'}mask",
                        )
                    }

                    val proxy = java.lang.reflect.Proxy.newProxyInstance(
                        listenerCls.classLoader,
                        arrayOf(listenerCls),
                    ) { _, method, mArgs ->
                        if (method.name == "executionStarted" && mArgs != null && mArgs.size == 1) {
                            val testId = mArgs[0]
                            val isTest = testId.javaClass.getMethod("isTest").invoke(testId) as Boolean
                            if (isTest) {
                                val uid = testId.javaClass.getMethod("getUniqueId").invoke(testId).toString()
                                Runtimes.setCurrentTest(testNameFromUniqueId(uid), testClassFromUniqueId(uid))
                                sendFrame(seq, "RUNNING", b64(testNameFromUniqueId(uid)))
                            }
                        } else if (method.name == "executionFinished" && mArgs != null && mArgs.size == 2) {
                            val testId = mArgs[0]
                            Runtimes.setCurrentTest(null, null)
                            val result = mArgs[1]
                            val isTest = testId.javaClass.getMethod("isTest").invoke(testId) as Boolean
                            val uid = testId.javaClass.getMethod("getUniqueId").invoke(testId).toString()
                            val display = testNameFromUniqueId(uid)
                            val status = result.javaClass.getMethod("getStatus").invoke(result).toString()
                            if (isTest && (status == "SUCCESSFUL" || status == "FAILED")) executed.add(display)
                            if (status == "FAILED") failed.add(display.replace(',', ';').replace('\t', ' '))
                            val cls = testClassFromUniqueId(uid)
                            if (cls != null) {
                                if (status == "FAILED") failedClasses.add(cls)
                                if (!isTest && uid.endsWith("[class:" + cls + "]") && pending.remove(cls) &&
                                    cls in failedClasses && pending.isNotEmpty()) {
                                    finish()
                                    kotlin.system.exitProcess(0)
                                }
                            }
                        }
                        null
                    }

                    isolateStdStreams()
                    try {
                        val targets = selectPlatformClassNames(loadRequestedClasses(requested))
                        executeClasses(targets, proxy, requested)

                        finish()
                    } catch (t: Throwable) {
                        sendFrame(seq, "ERROR", b64("${'$'}{t.javaClass.simpleName}: ${'$'}{t.message?.replace('\n', ' ')}"))
                    } finally {
                        isolateStdStreams()
                    }
                }
            }
        }
    """.trimIndent() + "\n"

    private val ANDROID_RUN_LISTENER_SOURCE: String = """
        @file:Suppress("unused", "ClassName", "DEPRECATION")

        package tmt_runtime

        import org.junit.runner.Description
        import org.junit.runner.Result
        import org.junit.runner.notification.Failure
        import org.junit.runner.notification.RunListener
        import java.io.File
        import java.util.concurrent.atomic.AtomicBoolean

        /**
         * Android Instrumented E2E JUnit 4 RunListener injected into `androidTest`.
         * Invoked via `adb shell am instrument -w -r -e newRunListenerMode true -e listener tmt_runtime.__TmtAndroidRunListener__`.
         * Guarantees telemetry delivery without relying on JVM ShutdownHooks (which Android kills with SIGKILL).
         */
        public class __TmtAndroidRunListener__ : RunListener() {
            private val flushed = AtomicBoolean(false)

            private fun getInstrumentation(): Any? {
                for (clsName in listOf(
                    "androidx.test.platform.app.InstrumentationRegistry",
                    "androidx.test.InstrumentationRegistry",
                )) {
                    val inst = runCatching {
                        Class.forName(clsName).getMethod("getInstrumentation").invoke(null)
                    }.getOrNull()
                    if (inst != null) return inst
                }
                return null
            }

            private fun getArg(key: String): String? {
                for (clsName in listOf(
                    "androidx.test.platform.app.InstrumentationRegistry",
                    "androidx.test.InstrumentationRegistry",
                )) {
                    val v = runCatching {
                        val b = Class.forName(clsName).getMethod("getArguments").invoke(null) ?: return@runCatching null
                        b.javaClass.getMethod("getString", String::class.java).invoke(b, key) as? String
                    }.getOrNull()
                    if (!v.isNullOrEmpty()) return v
                }
                return null
            }

            private fun sendStatusBundle(pairs: Map<String, String>) {
                runCatching {
                    val inst = getInstrumentation() ?: return
                    val bundleCls = Class.forName("android.os.Bundle")
                    val bundle = bundleCls.getDeclaredConstructor().newInstance()
                    val putString = bundleCls.getMethod("putString", String::class.java, String::class.java)
                    for ((k, v) in pairs) {
                        putString.invoke(bundle, k, v)
                    }
                    inst.javaClass.getMethod("sendStatus", Int::class.javaPrimitiveType, bundleCls)
                        .invoke(inst, 19999, bundle)
                }
            }

            override fun testRunStarted(description: Description?) {
                val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
                Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                    flushTelemetry(crashed = true)
                    prevHandler?.uncaughtException(thread, throwable)
                }
            }

            override fun testStarted(description: Description?) {
                if (description != null) {
                    val cls = description.className ?: ""
                    val mth = description.methodName ?: ""
                    __TmtKotlinRuntime__.setCurrentTest("${'$'}cls.${'$'}mth", cls)
                }
            }

            override fun testFinished(description: Description?) {
                __TmtKotlinRuntime__.setCurrentTest(null, null)
            }

            override fun testFailure(failure: Failure?) {
                // Keep listener alive until testRunFinished flushes complete telemetry
            }

            override fun testRunFinished(result: Result?) {
                flushTelemetry(crashed = false)
            }

            private fun flushTelemetry(crashed: Boolean) {
                if (!flushed.compareAndSet(false, true)) return
                val mode = __TmtKotlinRuntime__.mode
                val runId = getArg("tmt_run_id") ?: "default"
                if (mode == "trace") {
                    val tsv = __TmtKotlinRuntime__.exportObservationsTsv()
                    var writtenPath: String? = null
                    runCatching {
                        val inst = getInstrumentation()
                        val targetCtx = inst?.javaClass?.getMethod("getTargetContext")?.invoke(inst)
                        val noBackupDir = targetCtx?.javaClass?.getMethod("getNoBackupFilesDir")?.invoke(targetCtx) as? File
                        if (noBackupDir != null) {
                            val dir = File(noBackupDir, "tmt").apply { mkdirs() }
                            val tmp = File(dir, "obs-${'$'}runId.tmp")
                            val finalFile = File(dir, "obs-${'$'}runId.tsv")
                            tmp.writeText(tsv)
                            if (tmp.renameTo(finalFile)) {
                                writtenPath = "no_backup/tmt/obs-${'$'}runId.tsv"
                            } else {
                                runCatching { tmp.delete() }
                            }
                        }
                    }
                    if (writtenPath != null) {
                        sendStatusBundle(
                            mapOf(
                                "tmt_done" to "true",
                                "tmt_mode" to "trace",
                                "tmt_obs_rel" to writtenPath!!,
                                "tmt_crashed" to crashed.toString(),
                            ),
                        )
                    } else {
                        // Fallback: Base64-encoded chunked sendStatus (preserves newlines/tabs, safe under Binder 1MB limit)
                        val encoded = android.util.Base64.encodeToString(
                            tsv.toByteArray(Charsets.UTF_8),
                            android.util.Base64.NO_WRAP,
                        )
                        val chunkSize = 16000
                        val chunks = if (encoded.isEmpty()) listOf("") else encoded.chunked(chunkSize)
                        for (i in chunks.indices) {
                            sendStatusBundle(mapOf("tmt_chunk_b64_${'$'}i" to chunks[i]))
                        }
                        sendStatusBundle(
                            mapOf(
                                "tmt_done" to "true",
                                "tmt_mode" to "trace",
                                "tmt_chunks" to chunks.size.toString(),
                                "tmt_crashed" to crashed.toString(),
                            ),
                        )
                    }
                } else if (mode == "replay") {
                    val (act, inf, flipped) = __TmtKotlinRuntime__.snapshotReplayState()
                    sendStatusBundle(
                        mapOf(
                            "tmt_done" to "true",
                            "tmt_mode" to "replay",
                            "tmt_activated" to act.toString(),
                            "tmt_infected" to inf.toString(),
                            "tmt_flipped" to flipped.joinToString(","),
                            "tmt_crashed" to crashed.toString(),
                        ),
                    )
                }
            }
        }
    """.trimIndent() + "\n"
}
