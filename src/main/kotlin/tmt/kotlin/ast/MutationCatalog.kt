package tmt.kotlin.ast

import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtAnnotationEntry
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtBreakExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtConstantExpression
import org.jetbrains.kotlin.psi.KtContinueExpression
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtImportDirective
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtPackageDirective
import org.jetbrains.kotlin.psi.KtParenthesizedExpression
import org.jetbrains.kotlin.psi.KtPostfixExpression
import org.jetbrains.kotlin.psi.KtPrefixExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.psi.KtSafeQualifiedExpression
import org.jetbrains.kotlin.psi.KtSimpleNameExpression
import org.jetbrains.kotlin.psi.KtStringTemplateExpression
import org.jetbrains.kotlin.psi.KtTreeVisitorVoid
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.psi.KtWhileExpression
import tmt.kotlin.model.ComparisonAnalysis
import tmt.kotlin.model.ComparisonOp
import tmt.kotlin.model.DomainConstraint
import tmt.kotlin.model.FindingId
import tmt.kotlin.model.MutationCandidate
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.model.ProbeKind
import tmt.kotlin.model.ProbeSpec

data class LineRange(val start: Int, val end: Int) {
    fun contains(line: Int): Boolean = line in start..end
}

/**
 * Discovers targeted, conventional, full, and Android/Coroutines/Compose mutation candidates
 * from Kotlin PSI trees.
 */
object MutationCatalog {
    private val METHOD_ALTERNATIVES: Map<String, List<String>> = mapOf(
        "min" to listOf("max"),
        "max" to listOf("min"),
        "minOf" to listOf("maxOf"),
        "maxOf" to listOf("minOf"),
        "coerceAtLeast" to listOf("coerceAtMost"),
        "coerceAtMost" to listOf("coerceAtLeast"),
        "first" to listOf("last"),
        "last" to listOf("first"),
        "firstOrNull" to listOf("lastOrNull"),
        "lastOrNull" to listOf("firstOrNull"),
        "take" to listOf("drop"),
        "drop" to listOf("take"),
        "takeLast" to listOf("dropLast"),
        "dropLast" to listOf("takeLast"),
        "all" to listOf("any"),
        "any" to listOf("all"),
        "startsWith" to listOf("endsWith", "contains"),
        "endsWith" to listOf("startsWith", "contains"),
        "trim" to listOf("trimStart", "trimEnd"),
        "trimStart" to listOf("trim"),
        "trimEnd" to listOf("trim"),
        "map" to listOf("mapNotNull"),
        "mapNotNull" to listOf("map"),
        "floor" to listOf("ceil"),
        "ceil" to listOf("floor"),
    )

    fun discover(
        relativeFile: String,
        sourceText: String,
        profile: MutationProfile = MutationProfile.TARGETED,
        lineRanges: List<LineRange>? = null,
        includeRules: Set<String> = emptySet(),
        excludeRules: Set<String> = emptySet(),
        startingSiteId: Int = 1,
    ): Pair<List<MutationCandidate>, Int> {
        val ktFile = KotlinPsiParser.parse(relativeFile.substringAfterLast('/'), sourceText)
        val lineIndex = LineIndex(sourceText)
        val candidates = mutableListOf<MutationCandidate>()
        val scopeOccurrences = mutableMapOf<String, Int>()
        var nextSiteId = startingSiteId

        val isFull = profile == MutationProfile.FULL || profile == MutationProfile.SOURCE_ONLY
        val allowSynthesis = profile == MutationProfile.TARGETED || profile == MutationProfile.FULL
        val allowProbes = profile != MutationProfile.SOURCE_ONLY

        fun emit(
            element: PsiElement,
            rule: String,
            expression: String,
            mutation: String,
            replacementText: String,
            probeSpec: ProbeSpec? = null,
        ) {
            if (includeRules.isNotEmpty() && rule !in includeRules) return
            if (rule in excludeRules) return
            val range = element.textRange
            val span = lineIndex.spanOf(range.startOffset, range.endOffset)
            if (lineRanges != null && lineRanges.none { it.start <= span.endLine && span.startLine <= it.end }) {
                return
            }
            val scope = enclosingScopeName(element)
            val occKey = "$scope\u0000$rule\u0000${expression.trim()}\u0000${mutation.trim()}"
            val occ = scopeOccurrences.getOrDefault(occKey, 0)
            scopeOccurrences[occKey] = occ + 1

            val id = FindingId.compute(
                relativeFile = relativeFile,
                enclosingScope = scope,
                rule = rule,
                expression = expression,
                mutation = mutation,
                occurrenceInScope = occ,
                relativeColumn = span.startColumn,
            )
            val suppression = FindingId.findInlineSuppression(lineIndex.lines, span.startLine)
            candidates.add(
                MutationCandidate(
                    id = id,
                    file = relativeFile,
                    span = span,
                    enclosingScope = scope,
                    rule = rule,
                    expression = expression,
                    mutation = mutation,
                    replacementText = replacementText,
                    probeSpec = if (allowProbes) probeSpec else null,
                    inlineSuppression = suppression,
                ),
            )
        }

        ktFile.accept(object : KtTreeVisitorVoid() {
            override fun visitPackageDirective(directive: KtPackageDirective) = Unit
            override fun visitImportDirective(directive: KtImportDirective) = Unit
            override fun visitAnnotationEntry(annotationEntry: KtAnnotationEntry) = Unit

            override fun visitBinaryExpression(expression: KtBinaryExpression) {
                super.visitBinaryExpression(expression)
                val left = expression.left ?: return
                val right = expression.right ?: return
                val opRef = expression.operationReference
                val opText = opRef.getReferencedName()
                val opToken = expression.operationToken

                // 1. Comparison operators (<, <=, >, >=, ==, !=)
                val compOp = ComparisonOp.fromSymbol(opText)
                if (compOp != null) {
                    handleComparison(expression, left, right, compOp, allowSynthesis, isFull, allowProbes)
                    return
                }

                // 2. Elvis operator (?:)
                if (isFull && opToken == KtTokens.ELVIS) {
                    val exprText = expression.text
                    emit(expression, "elvis-operator", exprText, right.text, right.text)
                    return
                }

                // 3. Range operators (.., ..<, until, downTo)
                if (isFull && (opText == ".." || opText == "..<" || opText == "until")) {
                    val exprText = expression.text
                    when (opText) {
                        ".." -> emit(expression, "range-boundary", exprText, "${left.text} until ${right.text}", "${left.text} until ${right.text}")
                        "..<" -> emit(expression, "range-boundary", exprText, "${left.text}..${right.text}", "${left.text}..${right.text}")
                        "until" -> emit(expression, "range-boundary", exprText, "${left.text}..${right.text}", "${left.text}..${right.text}")
                    }
                    return
                }

                if (!isFull) return

                // 4. Logical operators (&&, ||)
                if (opToken == KtTokens.ANDAND || opToken == KtTokens.OROR) {
                    val swapped = if (opToken == KtTokens.ANDAND) "||" else "&&"
                    emit(expression, "logical-operator", expression.text, "${left.text} $swapped ${right.text}", "${left.text} $swapped ${right.text}")
                    emit(expression, "logical-operand", expression.text, left.text, "(${left.text})")
                    emit(expression, "logical-operand", expression.text, right.text, "(${right.text})")
                    return
                }

                // 5. Arithmetic operators (+, -, *, /, %)
                val arithReplacements = when (opToken) {
                    KtTokens.PLUS -> listOf("-")
                    KtTokens.MINUS -> listOf("+")
                    KtTokens.MUL -> listOf("/", "+")
                    KtTokens.DIV -> listOf("*", "%")
                    KtTokens.PERC -> listOf("*", "/")
                    else -> emptyList()
                }
                if (arithReplacements.isNotEmpty()) {
                    for (rep in arithReplacements) {
                        val mut = "${left.text} $rep ${right.text}"
                        emit(expression, "arithmetic-operator", expression.text, mut, mut)
                    }
                    // Integer rounding order: (a * b) / c -> ((a / c) * b)
                    if (opToken == KtTokens.DIV) {
                        val unwrappedLeft = unwrapParens(left)
                        if (unwrappedLeft is KtBinaryExpression && unwrappedLeft.operationToken == KtTokens.MUL) {
                            val a = unwrappedLeft.left?.text
                            val b = unwrappedLeft.right?.text
                            val c = right.text
                            if (a != null && b != null) {
                                val mut = "(($a / $c) * $b)"
                                emit(expression, "integer-rounding-order", expression.text, mut, mut)
                            }
                        }
                    }
                    return
                }

                // 6. Compound assignments (+=, -=, *=, /=, %=)
                val compoundReplacements = when (opToken) {
                    KtTokens.PLUSEQ -> listOf("-=")
                    KtTokens.MINUSEQ -> listOf("+=")
                    KtTokens.MULTEQ -> listOf("/=")
                    KtTokens.DIVEQ -> listOf("*=")
                    KtTokens.PERCEQ -> listOf("*=")
                    else -> emptyList()
                }
                for (rep in compoundReplacements) {
                    val mut = "${left.text} $rep ${right.text}"
                    emit(expression, "compound-assignment", expression.text, mut, mut)
                }
            }

            private fun handleComparison(
                expression: KtBinaryExpression,
                left: KtExpression,
                right: KtExpression,
                compOp: ComparisonOp,
                allowSynthesis: Boolean,
                isFull: Boolean,
                allowProbes: Boolean,
            ) {
                val exprText = expression.text
                val lhsText = left.text
                val rhsText = right.text
                val isNullCheck = rhsText == "null" || lhsText == "null"
                val rhsLong = parseLongLiteral(right)
                val rhsDouble = if (rhsLong == null) parseDoubleLiteral(right) else null
                val isVarRhs = rhsLong == null && rhsDouble == null && !isNullCheck && isSimpleNumericVar(right)
                val constraintTag = inferConstraintTag(left)
                val constraint = DomainConstraint.fromTag(constraintTag)

                val probeKind = when {
                    isNullCheck -> null
                    rhsLong != null -> ProbeKind.INT_CONST_COMPARISON
                    rhsDouble != null -> ProbeKind.FLOAT_CONST_COMPARISON
                    compOp.isOrdered && isVarRhs -> ProbeKind.INT_VAR_COMPARISON
                    else -> null
                }
                val siteId = if (allowProbes && probeKind != null) nextSiteId++ else -1

                fun makeProbe(mutantCode: String): ProbeSpec? {
                    if (!allowProbes || probeKind == null || siteId < 0) return null
                    return ProbeSpec(
                        siteId = siteId,
                        kind = probeKind,
                        op = compOp,
                        lhsExpr = lhsText,
                        rhsExpr = rhsText,
                        rhsLongLiteral = rhsLong,
                        rhsDoubleLiteral = rhsDouble,
                        constraintTag = constraintTag,
                        mutantCode = mutantCode,
                    )
                }

                // Boundary swap: < <-> <=, > <-> >=
                compOp.boundarySwap()?.let { swapped ->
                    val mut = "$lhsText ${swapped.symbol} $rhsText"
                    emit(expression, "comparison-boundary", exprText, mut, mut, makeProbe("op:${swapped.symbol}"))
                }

                // Negation: >= <-> <, <= <-> >, == <-> !=
                val negated = compOp.negate()
                val negMut = "$lhsText ${negated.symbol} $rhsText"
                emit(expression, "comparison-negation", exprText, negMut, negMut, makeProbe("op:${negated.symbol}"))

                // Threshold synthesis for integer constants
                if (allowSynthesis && rhsLong != null) {
                    val isLongSuffix = rhsText.endsWith("L") || rhsText.endsWith("l")
                    val suffix = if (isLongSuffix) "L" else ""
                    val adjacent = ComparisonAnalysis.synthesizeAdjacentThresholds(compOp, rhsLong, constraint)
                    for (t in adjacent) {
                        val mut = "$lhsText ${compOp.symbol} $t$suffix"
                        emit(expression, "integer-threshold", exprText, mut, mut, makeProbe("thresh:$t"))
                    }
                }

                // Adjacent float threshold synthesis (preserve 32-bit Float vs 64-bit Double ULP)
                if (allowSynthesis && rhsDouble != null) {
                    val isFloatSuffix = rhsText.endsWith("f") || rhsText.endsWith("F")
                    if (isFloatSuffix) {
                        val fVal = rhsText.replace("_", "").removeSuffix("f").removeSuffix("F").toFloatOrNull()
                        if (fVal != null) {
                            for (adj in ComparisonAnalysis.synthesizeAdjacentFloats32(fVal)) {
                                val mut = "$lhsText ${compOp.symbol} ${adj}f"
                                emit(expression, "float-threshold", exprText, mut, mut, makeProbe("fthresh:${adj.toDouble()}"))
                            }
                        }
                    } else {
                        for (f in ComparisonAnalysis.synthesizeAdjacentFloats(rhsDouble)) {
                            val mut = "$lhsText ${compOp.symbol} $f"
                            emit(expression, "float-threshold", exprText, mut, mut, makeProbe("fthresh:$f"))
                        }
                    }
                }

                // Variable-RHS margin synthesis: a >= b -> a >= (b - 1), a >= (b + 1)
                if (allowSynthesis && compOp.isOrdered && isVarRhs) {
                    val mutMinus = "$lhsText ${compOp.symbol} ($rhsText - 1)"
                    val mutPlus = "$lhsText ${compOp.symbol} ($rhsText + 1)"
                    emit(expression, "comparison-margin", exprText, mutMinus, mutMinus, makeProbe("margin:-1"))
                    emit(expression, "comparison-margin", exprText, mutPlus, mutPlus, makeProbe("margin:1"))
                }

                // Additional ordered comparison replacements in full mode
                if (isFull && compOp.isOrdered) {
                    val already = setOfNotNull(compOp, compOp.boundarySwap(), negated)
                    for (other in listOf(ComparisonOp.LT, ComparisonOp.LE, ComparisonOp.GT, ComparisonOp.GE, ComparisonOp.EQ, ComparisonOp.NE)) {
                        if (other !in already) {
                            val mut = "$lhsText ${other.symbol} $rhsText"
                            emit(expression, "comparison-operator", exprText, mut, mut, makeProbe("op:${other.symbol}"))
                        }
                    }
                }
            }

            override fun visitPrefixExpression(expression: KtPrefixExpression) {
                super.visitPrefixExpression(expression)
                if (!isFull) return
                val base = expression.baseExpression ?: return
                when (expression.operationToken) {
                    KtTokens.EXCL -> emit(expression, "remove-not", expression.text, "(${base.text})", "(${base.text})")
                    KtTokens.MINUS -> {
                        if (base !is KtConstantExpression) {
                            emit(expression, "unary-sign", expression.text, "(${base.text})", "(${base.text})")
                        }
                    }
                }
            }

            override fun visitPostfixExpression(expression: KtPostfixExpression) {
                super.visitPostfixExpression(expression)
                if (!isFull) return
                val base = expression.baseExpression ?: return
                if (expression.operationToken == KtTokens.EXCLEXCL) {
                    emit(expression, "remove-non-null-assert", expression.text, base.text, base.text)
                }
            }

            override fun visitSafeQualifiedExpression(expression: KtSafeQualifiedExpression) {
                super.visitSafeQualifiedExpression(expression)
                if (!isFull) return
                val selector = expression.selectorExpression ?: return
                val mut = "${expression.receiverExpression.text}!!.${selector.text}"
                emit(expression, "safe-call-force", expression.text, mut, mut)
            }

            override fun visitIfExpression(expression: KtIfExpression) {
                super.visitIfExpression(expression)
                if (!isFull) return
                val cond = expression.condition ?: return
                emit(cond, "condition-constant", cond.text, "true", "true")
                emit(cond, "condition-constant", cond.text, "false", "false")
                emit(cond, "condition-negation", cond.text, "!(${cond.text})", "!(${cond.text})")
            }

            override fun visitWhileExpression(expression: KtWhileExpression) {
                super.visitWhileExpression(expression)
                if (!isFull) return
                val cond = expression.condition ?: return
                emit(cond, "condition-constant", cond.text, "false", "false")
            }

            override fun visitConstantExpression(expression: KtConstantExpression) {
                super.visitConstantExpression(expression)
                if (!isFull) return
                val text = expression.text
                if (text == "true" || text == "false") {
                    val flipped = if (text == "true") "false" else "true"
                    emit(expression, "boolean-literal", text, flipped, flipped)
                    return
                }
                // Avoid duplicating integer-threshold on comparison RHS
                val parent = expression.parent
                if (parent is KtBinaryExpression && ComparisonOp.fromSymbol(parent.operationReference.getReferencedName()) != null && parent.right === expression) {
                    return
                }
                val longVal = parseLongLiteral(expression)
                if (longVal != null) {
                    val suffix = if (text.endsWith("L") || text.endsWith("l")) "L" else ""
                    if (longVal > Long.MIN_VALUE) {
                        val m = "${longVal - 1L}$suffix"
                        emit(expression, "integer-literal", text, m, m)
                    }
                    if (longVal < Long.MAX_VALUE) {
                        val m = "${longVal + 1L}$suffix"
                        emit(expression, "integer-literal", text, m, m)
                    }
                }
            }

            override fun visitStringTemplateExpression(expression: KtStringTemplateExpression) {
                super.visitStringTemplateExpression(expression)
                if (!isFull) return
                if (expression.hasInterpolation()) return
                val text = expression.text
                if (!text.startsWith("\"") || text.startsWith("\"\"\"")) return
                val replacement = if (text == "\"\"") "\"mutated\"" else "\"\""
                emit(expression, "string-literal", text, replacement, replacement)
            }

            override fun visitReturnExpression(expression: KtReturnExpression) {
                super.visitReturnExpression(expression)
                if (!isFull) return
                val returned = expression.returnedExpression ?: return
                val enclosingFn = findEnclosingFunction(expression) ?: return
                val returnType = enclosingFn.typeReference?.text?.trim() ?: return
                val replacements = when {
                    returnType == "Boolean" -> listOf("true", "false")
                    returnType == "Int" -> listOf("0", "1")
                    returnType == "Long" -> listOf("0L", "1L")
                    returnType == "Double" -> listOf("0.0")
                    returnType == "Float" -> listOf("0.0f")
                    returnType == "String" -> listOf("\"\"")
                    returnType.endsWith("?") -> listOf("null")
                    returnType.startsWith("List<") -> listOf("emptyList()")
                    returnType.startsWith("Set<") -> listOf("emptySet()")
                    returnType.startsWith("Map<") -> listOf("emptyMap()")
                    else -> emptyList()
                }
                for (rep in replacements) {
                    if (returned.text.trim() != rep) {
                        emit(returned, "return-value", returned.text, rep, rep)
                    }
                }
            }

            override fun visitCallExpression(expression: KtCallExpression) {
                super.visitCallExpression(expression)
                if (!isFull) return
                val callee = expression.calleeExpression ?: return
                val name = callee.text

                // Standard library method alternatives
                METHOD_ALTERNATIVES[name]?.forEach { alt ->
                    emit(callee, "method-alternative", name, alt, alt)
                }

                // Coroutines: ensureActive() removal
                if (name == "ensureActive" && expression.valueArguments.isEmpty()) {
                    val target = if (expression.parent is KtDotQualifiedExpression) expression.parent else expression
                    emit(target, "coroutines-cancellation-check", target.text, "Unit", "Unit")
                }

                // Compose: remember(key1, ...) { ... } -> remember { ... }
                if (name == "remember" && expression.valueArgumentList != null && expression.lambdaArguments.isNotEmpty()) {
                    val argList = expression.valueArgumentList!!
                    if (argList.arguments.isNotEmpty()) {
                        val lambdaText = expression.lambdaArguments.joinToString(" ") { it.text }
                        val mut = "remember $lambdaText"
                        emit(expression, "compose-remember-key", expression.text, mut, mut)
                    }
                }

                // Android Bundle defaults: getBoolean(key, default) / getInt(key, default)
                if ((name == "getBoolean" || name == "getInt") && expression.valueArguments.size == 2) {
                    val defaultArg = expression.valueArguments[1].getArgumentExpression()
                    if (defaultArg != null) {
                        when {
                            name == "getBoolean" && defaultArg.text == "true" ->
                                emit(defaultArg, "android-bundle-default", "true", "false", "false")
                            name == "getBoolean" && defaultArg.text == "false" ->
                                emit(defaultArg, "android-bundle-default", "false", "true", "true")
                            name == "getInt" -> {
                                val v = parseLongLiteral(defaultArg)
                                if (v != null && v < Long.MAX_VALUE) {
                                    emit(defaultArg, "android-bundle-default", defaultArg.text, "${v + 1}", "${v + 1}")
                                }
                            }
                        }
                    }
                }
            }

            override fun visitDotQualifiedExpression(expression: KtDotQualifiedExpression) {
                super.visitDotQualifiedExpression(expression)
                if (!isFull) return
                val text = expression.text
                // Coroutines Dispatchers
                when (text) {
                    "Dispatchers.IO" -> emit(expression, "coroutines-dispatcher", text, "Dispatchers.Default", "Dispatchers.Default")
                    "Dispatchers.Default" -> emit(expression, "coroutines-dispatcher", text, "Dispatchers.IO", "Dispatchers.IO")
                    "Dispatchers.Main" -> emit(expression, "coroutines-dispatcher", text, "Dispatchers.Default", "Dispatchers.Default")
                    // Android View visibility
                    "View.VISIBLE" -> {
                        emit(expression, "android-view-visibility", text, "View.GONE", "View.GONE")
                        emit(expression, "android-view-visibility", text, "View.INVISIBLE", "View.INVISIBLE")
                    }
                    "View.GONE" -> emit(expression, "android-view-visibility", text, "View.VISIBLE", "View.VISIBLE")
                    "View.INVISIBLE" -> emit(expression, "android-view-visibility", text, "View.VISIBLE", "View.VISIBLE")
                }
            }

            override fun visitSimpleNameExpression(expression: KtSimpleNameExpression) {
                super.visitSimpleNameExpression(expression)
                if (!isFull) return
                if (expression is KtNameReferenceExpression && expression.getReferencedName() == "isActive" && expression.parent !is KtDotQualifiedExpression) {
                    emit(expression, "coroutines-cancellation-check", "isActive", "true", "true")
                }
            }

            override fun visitBreakExpression(expression: KtBreakExpression) {
                super.visitBreakExpression(expression)
                if (!isFull) return
                if (expression.getLabelName() == null) {
                    emit(expression, "loop-control", "break", "continue", "continue")
                }
            }

            override fun visitContinueExpression(expression: KtContinueExpression) {
                super.visitContinueExpression(expression)
                if (!isFull) return
                if (expression.getLabelName() == null) {
                    emit(expression, "loop-control", "continue", "break", "break")
                }
            }
        })

        return candidates to nextSiteId
    }

    private fun unwrapParens(expr: KtExpression): KtExpression {
        var cur = expr
        while (cur is KtParenthesizedExpression) {
            cur = cur.expression ?: break
        }
        return cur
    }

    private fun parseLongLiteral(expr: KtExpression): Long? {
        val unwrapped = unwrapParens(expr)
        if (unwrapped is KtPrefixExpression && unwrapped.operationToken == KtTokens.MINUS) {
            val inner = unwrapped.baseExpression?.let { parseUnsignedLongText(it.text) } ?: return null
            return try {
                Math.negateExact(inner)
            } catch (_: ArithmeticException) {
                null
            }
        }
        if (unwrapped is KtConstantExpression) {
            return parseUnsignedLongText(unwrapped.text)
        }
        return null
    }

    private fun parseUnsignedLongText(raw: String): Long? {
        val cleaned = raw.replace("_", "").removeSuffix("L").removeSuffix("l")
        if (cleaned.isEmpty()) return null
        return try {
            when {
                cleaned.startsWith("0x", ignoreCase = true) -> cleaned.substring(2).toLong(16)
                cleaned.startsWith("0b", ignoreCase = true) -> cleaned.substring(2).toLong(2)
                else -> cleaned.toLong(10)
            }
        } catch (_: NumberFormatException) {
            null
        }
    }

    private fun parseDoubleLiteral(expr: KtExpression): Double? {
        val unwrapped = unwrapParens(expr)
        val raw = unwrapped.text.replace("_", "")
        if (!raw.contains('.') && !raw.contains('e', ignoreCase = true) && !raw.endsWith('f', ignoreCase = true)) {
            return null
        }
        val cleaned = raw.removeSuffix("f").removeSuffix("F")
        return cleaned.toDoubleOrNull()?.takeIf { it.isFinite() }
    }

    private fun isSimpleNumericVar(expr: KtExpression): Boolean {
        val unwrapped = unwrapParens(expr)
        return unwrapped is KtNameReferenceExpression ||
            (unwrapped is KtDotQualifiedExpression && unwrapped.selectorExpression is KtNameReferenceExpression)
    }

    private fun inferConstraintTag(lhs: KtExpression): String? {
        val unwrapped = unwrapParens(lhs)
        // Non-negative collection/string lengths
        if (unwrapped is KtDotQualifiedExpression) {
            val sel = unwrapped.selectorExpression?.text
            if (sel == "size" || sel == "length" || sel == "count()" || sel == "lastIndex") {
                if (sel != "lastIndex") return "non-negative"
            }
        }
        if (unwrapped is KtBinaryExpression) {
            val op = unwrapped.operationReference.getReferencedName()
            val rhs = unwrapped.right?.let { parseLongLiteral(it) }
            when (op) {
                "and" -> if (rhs != null) return "mask:$rhs"
                "shl" -> if (rhs != null && rhs in 1..62) return "shl:$rhs"
                "%" -> if (rhs != null && rhs != 0L) return "mod:$rhs"
            }
        }
        return null
    }

    private fun enclosingScopeName(element: PsiElement): String {
        val parts = mutableListOf<String>()
        var cur: PsiElement? = element.parent
        while (cur != null) {
            when (cur) {
                is KtNamedFunction -> cur.name?.let { parts.add(it) }
                is KtProperty -> cur.name?.let { parts.add(it) }
                is KtClassOrObject -> cur.name?.let { parts.add(it) }
            }
            cur = cur.parent
        }
        return if (parts.isEmpty()) "<top-level>" else parts.asReversed().joinToString(".")
    }

    private fun findEnclosingFunction(element: PsiElement): KtNamedFunction? {
        var cur: PsiElement? = element.parent
        while (cur != null) {
            if (cur is KtNamedFunction) return cur
            cur = cur.parent
        }
        return null
    }
}
