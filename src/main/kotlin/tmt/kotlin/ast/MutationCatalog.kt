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
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtImportDirective
import org.jetbrains.kotlin.psi.KtIsExpression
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
 * Discovers targeted, conventional, full (PIT-parity + Kotlin/Android/Coroutines/Compose),
 * and source-only mutation candidates from Kotlin PSI trees.
 *
 * Beyond comparison probes, `full` mode also instruments arithmetic, bitwise, short-circuiting
 * logical (`&&`/`||`), `if` conditions, and Elvis (`?:`) operators as targeted runtime probes
 * so observation-equivalent mutants are pruned at zero replay cost.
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
        "takeWhile" to listOf("dropWhile"),
        "dropWhile" to listOf("takeWhile"),
        "all" to listOf("any"),
        "any" to listOf("all"),
        "filter" to listOf("filterNot"),
        "filterNot" to listOf("filter"),
        "sorted" to listOf("sortedDescending"),
        "sortedDescending" to listOf("sorted"),
        "startsWith" to listOf("endsWith", "contains"),
        "endsWith" to listOf("startsWith", "contains"),
        "removePrefix" to listOf("removeSuffix"),
        "removeSuffix" to listOf("removePrefix"),
        "indexOf" to listOf("lastIndexOf"),
        "lastIndexOf" to listOf("indexOf"),
        "replaceFirst" to listOf("replace"),
        "trim" to listOf("trimStart", "trimEnd"),
        "trimStart" to listOf("trim"),
        "trimEnd" to listOf("trim"),
        "map" to listOf("mapNotNull"),
        "mapNotNull" to listOf("map"),
        "floor" to listOf("ceil"),
        "ceil" to listOf("floor"),
    )

    private val BITWISE_REPLACEMENTS: Map<String, List<String>> = mapOf(
        "and" to listOf("or", "xor"),
        "or" to listOf("and", "xor"),
        "xor" to listOf("and", "or"),
        "shl" to listOf("shr", "ushr"),
        "shr" to listOf("shl", "ushr"),
        "ushr" to listOf("shr", "shl"),
    )

    private val ARITH_BIT_INDEX: Map<String, Int> = mapOf(
        "+" to 0, "-" to 1, "*" to 2, "/" to 3, "%" to 4,
    )

    private val BITWISE_BIT_INDEX: Map<String, Int> = mapOf(
        "and" to 0, "or" to 1, "xor" to 2, "shl" to 3, "shr" to 4, "ushr" to 5,
    )

    val KNOWN_RULES: Set<String> = setOf(
        "android-bundle-default",
        "android-view-visibility",
        "arithmetic-operator",
        "bitwise-operator",
        "boolean-literal",
        "comparison-boundary",
        "comparison-margin",
        "comparison-negation",
        "comparison-operator",
        "compose-remember-key",
        "compound-assignment",
        "condition-constant",
        "condition-negation",
        "coroutines-cancellation-check",
        "coroutines-dispatcher",
        "elvis-operator",
        "empty-collection",
        "float-threshold",
        "git-revert",
        "increment-decrement",
        "integer-literal",
        "integer-rounding-order",
        "integer-threshold",
        "logical-operand",
        "logical-operator",
        "loop-control",
        "membership-negation",
        "method-alternative",
        "range-boundary",
        "remove-bitwise-not",
        "remove-collection-element",
        "remove-else",
        "remove-non-null-assert",
        "remove-not",
        "remove-when-branch",
        "return-value",
        "safe-call-force",
        "statement-remove",
        "string-literal",
        "type-check-negation",
        "unary-sign",
    )

    val KNOWN_EXCLUDE_MODIFIERS: Set<String> = setOf(
        "string-literal:messages",
    )

    /**
     * Validates rule names supplied via `--rule`, `--exclude-rule`, or `.tmt.toml`.
     * Rejects typos with a closest-match suggestion instead of silently accepting them.
     */
    fun validateRules(rules: Collection<String>, flagName: String, allowExcludeModifiers: Boolean = false) {
        val valid = if (allowExcludeModifiers) KNOWN_RULES + KNOWN_EXCLUDE_MODIFIERS else KNOWN_RULES
        for (rule in rules) {
            if (rule !in valid) {
                val suggestion = closestRuleSuggestion(rule, valid)
                val hint = if (suggestion != null) " Did you mean '$suggestion'?" else ""
                throw IllegalArgumentException("Unknown rule '$rule' in $flagName.$hint")
            }
        }
    }

    fun closestRuleSuggestion(rule: String, valid: Set<String> = KNOWN_RULES): String? =
        valid.minByOrNull { levenshtein(rule, it) }
            ?.takeIf { levenshtein(rule, it) <= maxOf(3, rule.length / 3) }

    /**
     * Validates `tmt:ignore` directives in [sourceText] against [candidates]:
     * - Warns on unknown rule names inside `tmt:ignore[...]` with a closest-match suggestion.
     * - Warns when a `tmt:ignore` directive matched 0 candidates (unless scoped filters are active).
     */
    fun validateInlineDirectives(
        relativeFile: String,
        sourceText: String,
        candidates: List<MutationCandidate>,
        scopedFilterActive: Boolean = false,
    ): List<String> {
        val directives = FindingId.scanInlineDirectives(sourceText.lines())
        if (directives.isEmpty()) return emptyList()

        val warnings = mutableListOf<String>()
        val matchedKeys = candidates
            .filter { it.file == relativeFile && it.inlineSuppressionLine != null }
            .map { "${it.inlineSuppressionLine}:${it.inlineSuppressionDirective}" }
            .toSet()

        for (dir in directives) {
            var hasUnknownRule = false
            for (sel in dir.selectors) {
                if (sel.invalid) {
                    hasUnknownRule = true
                    warnings.add(
                        "Invalid inline suppression selector at $relativeFile:${dir.line} ('${dir.rawText}').",
                    )
                } else if (sel.rule !in KNOWN_RULES) {
                    hasUnknownRule = true
                    val suggestion = closestRuleSuggestion(sel.rule, KNOWN_RULES)
                    val hint = if (suggestion != null) " Did you mean '$suggestion'?" else ""
                    warnings.add(
                        "Unknown rule '${sel.rule}' in inline suppression at $relativeFile:${dir.line} ('${dir.rawText}').$hint",
                    )
                }
            }
            if (!hasUnknownRule && !scopedFilterActive) {
                val matched = "${dir.line}:${dir.rawText}" in matchedKeys
                if (!matched) {
                    warnings.add(
                        "Inline suppression at $relativeFile:${dir.line} ('${dir.rawText}') did not match any mutation candidate.",
                    )
                }
            }
        }
        return warnings
    }

    private fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = minOf(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost)
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[b.length]
    }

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
        val directivesByLine = FindingId.scanInlineDirectives(lineIndex.lines).groupBy { it.line }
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
            excludedByModifier: Boolean = false,
            locationElement: PsiElement? = null,
            mutantTag: String? = probeSpec?.mutantCode,
        ) {
            if (includeRules.isNotEmpty() && rule !in includeRules) return
            if (rule in excludeRules) return
            val range = element.textRange
            val fullSpan = lineIndex.spanOf(range.startOffset, range.endOffset)
            val span = if (locationElement != null && locationElement !== element) {
                val locRange = locationElement.textRange
                val locSpan = lineIndex.spanOf(locRange.startOffset, locRange.endOffset)
                fullSpan.copy(startLine = locSpan.startLine, startColumn = locSpan.startColumn)
            } else {
                fullSpan
            }
            val scope = enclosingScopeName(element)
            val occKey = "$scope\u0000$rule\u0000${expression.trim()}\u0000${mutation.trim()}"
            val occ = scopeOccurrences.getOrDefault(occKey, 0)
            scopeOccurrences[occKey] = occ + 1

            if (excludedByModifier) return
            if (lineRanges != null && lineRanges.none { it.start <= fullSpan.endLine && fullSpan.startLine <= it.end }) {
                return
            }

            val id = FindingId.compute(
                relativeFile = relativeFile,
                enclosingScope = scope,
                rule = rule,
                expression = expression,
                mutation = mutation,
                occurrenceInScope = occ,
                relativeColumn = span.startColumn,
            )
            val suppressionMatch = FindingId.findInlineSuppressionDetailed(
                lines = lineIndex.lines,
                lineNumber = span.startLine,
                rule = rule,
                mutation = mutation,
                mutantCode = mutantTag,
                column = span.startColumn,
                preScanned = directivesByLine,
            )
            val safeProbeSpec = if (allowProbes && !isInsideConstProperty(element)) probeSpec else null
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
                    probeSpec = safeProbeSpec,
                    inlineSuppression = suppressionMatch?.reason,
                    inlineSuppressionLine = suppressionMatch?.directive?.line,
                    inlineSuppressionDirective = suppressionMatch?.directive?.rawText,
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

                // 2. Elvis operator (?:) — Targeted probe when safe (no control-flow jumps)
                if (isFull && opToken == KtTokens.ELVIS) {
                    val exprText = expression.text
                    val probeableElvis = allowProbes && !containsControlFlowJump(left) && !containsControlFlowJump(right)
                    val siteId = if (probeableElvis) nextSiteId++ else -1
                    val opRange = opRef.textRange
                    val spec = if (probeableElvis) {
                        ProbeSpec(
                            siteId = siteId,
                            kind = ProbeKind.ELVIS,
                            lhsExpr = left.text,
                            rhsExpr = right.text,
                            mutantCode = "elvis:rhs",
                            diffBitIndex = 0,
                            opStartOffset = opRange.startOffset,
                            opEndOffset = opRange.endOffset,
                        )
                    } else null
                    emit(expression, "elvis-operator", exprText, right.text, right.text, spec)
                    return
                }

                // 3. Membership operators (in / !in)
                if (isFull && (opToken == KtTokens.IN_KEYWORD || opToken == KtTokens.NOT_IN)) {
                    val swapped = if (opToken == KtTokens.IN_KEYWORD) "!in" else "in"
                    val mut = "${left.text} $swapped ${right.text}"
                    emit(expression, "membership-negation", expression.text, mut, mut)
                    return
                }

                // 4. Range operators (.., ..<, until) — Targeted probe!
                if (isFull && (opText == ".." || opText == "..<" || opText == "until")) {
                    val exprText = expression.text
                    val isIncl = opText == ".."
                    val probeable = allowProbes && !isInsideWhenCondition(expression)
                    val siteId = if (probeable) nextSiteId++ else -1
                    val opRange = opRef.textRange
                    val spec = if (probeable) {
                        ProbeSpec(
                            siteId = siteId,
                            kind = if (isIncl) ProbeKind.RANGE_INCLUSIVE else ProbeKind.RANGE_UNTIL,
                            lhsExpr = left.text,
                            rhsExpr = right.text,
                            mutantCode = "range:swap",
                            diffBitIndex = 0,
                            opStartOffset = opRange.startOffset,
                            opEndOffset = opRange.endOffset,
                        )
                    } else null
                    when (opText) {
                        ".." -> emit(expression, "range-boundary", exprText, "${left.text} until ${right.text}", "${left.text} until ${right.text}", spec)
                        "..<" -> emit(expression, "range-boundary", exprText, "${left.text}..${right.text}", "${left.text}..${right.text}", spec)
                        "until" -> emit(expression, "range-boundary", exprText, "${left.text}..${right.text}", "${left.text}..${right.text}", spec)
                    }
                    return
                }

                if (!isFull) return

                // 5. Short-circuiting logical operators (&&, ||) — Targeted probe when no smart-cast contract is involved!
                if (opToken == KtTokens.ANDAND || opToken == KtTokens.OROR) {
                    val isAnd = opToken == KtTokens.ANDAND
                    val swapped = if (isAnd) "||" else "&&"
                    val probeable = allowProbes &&
                        !containsControlFlowJump(left) &&
                        !containsControlFlowJump(right) &&
                        !containsSmartCastGuard(left) &&
                        !containsSmartCastGuard(right)
                    val siteId = if (probeable) nextSiteId++ else -1
                    val kind = if (isAnd) ProbeKind.LOGICAL_AND else ProbeKind.LOGICAL_OR
                    val opRange = opRef.textRange

                    fun logicSpec(code: String) = if (probeable) {
                        ProbeSpec(
                            siteId = siteId,
                            kind = kind,
                            lhsExpr = left.text,
                            rhsExpr = right.text,
                            mutantCode = code,
                            opStartOffset = opRange.startOffset,
                            opEndOffset = opRange.endOffset,
                        )
                    } else null

                    emit(expression, "logical-operator", expression.text, "${left.text} $swapped ${right.text}", "${left.text} $swapped ${right.text}", logicSpec("logic:swap"), locationElement = opRef)
                    emit(expression, "logical-operand", expression.text, left.text, "(${left.text})", logicSpec("logic:lhs"), locationElement = right)
                    emit(expression, "logical-operand", expression.text, right.text, "(${right.text})", logicSpec("logic:rhs"))
                    return
                }

                // 6. Arithmetic operators (+, -, *, /, %) — Targeted probe for numeric expressions!
                val arithReplacements = when (opToken) {
                    KtTokens.PLUS -> listOf("-")
                    KtTokens.MINUS -> listOf("+")
                    KtTokens.MUL -> listOf("/", "+")
                    KtTokens.DIV -> listOf("*", "%")
                    KtTokens.PERC -> listOf("*", "/")
                    else -> emptyList()
                }
                if (arithReplacements.isNotEmpty()) {
                    // Only probe arithmetic when operands are provably primitive numeric (literals or primitive-typed
                    // enclosing params) so operator overloads like `Money * Int` or `BigDecimal + BigDecimal` never break builds.
                    val knownPrimitive = isProvablyNumericExpr(left, expression) && isProvablyNumericExpr(right, expression)
                    val probeableArith = allowProbes &&
                        knownPrimitive &&
                        !looksLikeStringExpr(left) && !looksLikeStringExpr(right)
                    val siteId = if (probeableArith) nextSiteId++ else -1
                    val opRange = opRef.textRange
                    for (rep in arithReplacements) {
                        val mut = "${left.text} $rep ${right.text}"
                        val spec = if (probeableArith) {
                            ProbeSpec(
                                siteId = siteId,
                                kind = ProbeKind.ARITHMETIC,
                                lhsExpr = left.text,
                                rhsExpr = right.text,
                                opToken = opText,
                                mutantCode = "arith:$rep",
                                diffBitIndex = ARITH_BIT_INDEX[rep] ?: -1,
                                opStartOffset = opRange.startOffset,
                                opEndOffset = opRange.endOffset,
                            )
                        } else null
                        emit(expression, "arithmetic-operator", expression.text, mut, mut, spec)
                    }
                    // Integer rounding order: (a * b) / c -> ((a / c) * b) — Targeted probe!
                    if (opToken == KtTokens.DIV) {
                        val unwrappedLeft = unwrapParens(left)
                        if (unwrappedLeft is KtBinaryExpression && unwrappedLeft.operationToken == KtTokens.MUL) {
                            val a = unwrappedLeft.left?.text
                            val b = unwrappedLeft.right?.text
                            val c = right.text
                            if (a != null && b != null) {
                                val mut = "(($a / $c) * $b)"
                                val roSiteId = if (allowProbes) nextSiteId++ else -1
                                val roSpec = if (allowProbes) {
                                    ProbeSpec(
                                        siteId = roSiteId,
                                        kind = ProbeKind.ROUNDING_ORDER,
                                        lhsExpr = a,
                                        rhsExpr = b,
                                        opToken = c,
                                        mutantCode = "ro:divfirst",
                                        diffBitIndex = 0,
                                    )
                                } else null
                                emit(expression, "integer-rounding-order", expression.text, mut, mut, roSpec)
                            }
                        }
                    }
                    return
                }

                // 7. Kotlin bitwise infix operators (and, or, xor, shl, shr, ushr) — Targeted probe!
                val bitwiseReps = BITWISE_REPLACEMENTS[opText]
                if (bitwiseReps != null) {
                    val probeable = allowProbes
                    val siteId = if (probeable) nextSiteId++ else -1
                    val opRange = opRef.textRange
                    for (rep in bitwiseReps) {
                        val mut = "${left.text} $rep ${right.text}"
                        val spec = if (probeable) {
                            ProbeSpec(
                                siteId = siteId,
                                kind = ProbeKind.BITWISE,
                                lhsExpr = left.text,
                                rhsExpr = right.text,
                                opToken = opText,
                                mutantCode = "bit:$rep",
                                diffBitIndex = BITWISE_BIT_INDEX[rep] ?: -1,
                                opStartOffset = opRange.startOffset,
                                opEndOffset = opRange.endOffset,
                            )
                        } else null
                        emit(expression, "bitwise-operator", expression.text, mut, mut, spec)
                    }
                    return
                }

                // 8. Compound assignments (+=, -=, *=, /=, %=) — Targeted probe for simple numeric LHS!
                val compoundReplacements = when (opToken) {
                    KtTokens.PLUSEQ -> listOf("-=")
                    KtTokens.MINUSEQ -> listOf("+=")
                    KtTokens.MULTEQ -> listOf("/=")
                    KtTokens.DIVEQ -> listOf("*=")
                    KtTokens.PERCEQ -> listOf("*=")
                    else -> emptyList()
                }
                if (compoundReplacements.isNotEmpty()) {
                    val baseOp = opText.removeSuffix("=")
                    val probeableCompound = allowProbes && left is KtNameReferenceExpression && !looksLikeStringExpr(right)
                    val cSiteId = if (probeableCompound) nextSiteId++ else -1
                    for (rep in compoundReplacements) {
                        val mut = "${left.text} $rep ${right.text}"
                        val repBase = rep.removeSuffix("=")
                        val spec = if (probeableCompound) {
                            ProbeSpec(
                                siteId = cSiteId,
                                kind = ProbeKind.COMPOUND_ASSIGN,
                                lhsExpr = left.text,
                                rhsExpr = right.text,
                                opToken = baseOp,
                                mutantCode = "arith:$repBase",
                                diffBitIndex = ARITH_BIT_INDEX[repBase] ?: -1,
                            )
                        } else null
                        emit(expression, "compound-assignment", expression.text, mut, mut, spec)
                    }
                }
            }

            override fun visitIsExpression(expression: KtIsExpression) {
                super.visitIsExpression(expression)
                if (!isFull) return
                val lhs = expression.leftHandSide.text
                val typeRef = expression.typeReference?.text ?: return
                val swapped = if (expression.isNegated) "is" else "!is"
                val mut = "$lhs $swapped $typeRef"
                emit(expression, "type-check-negation", expression.text, mut, mut)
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
                    val opRange = expression.operationReference.textRange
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
                        opStartOffset = opRange.startOffset,
                        opEndOffset = opRange.endOffset,
                    )
                }

                compOp.boundarySwap()?.let { swapped ->
                    val mut = "$lhsText ${swapped.symbol} $rhsText"
                    emit(expression, "comparison-boundary", exprText, mut, mut, makeProbe("op:${swapped.symbol}"), mutantTag = "op:${swapped.symbol}")
                }

                val negated = compOp.negate()
                val negMut = "$lhsText ${negated.symbol} $rhsText"
                emit(expression, "comparison-negation", exprText, negMut, negMut, makeProbe("op:${negated.symbol}"), mutantTag = "op:${negated.symbol}")

                if (allowSynthesis && rhsLong != null) {
                    val isLongSuffix = rhsText.endsWith("L") || rhsText.endsWith("l")
                    val suffix = if (isLongSuffix) "L" else ""
                    val adjacent = ComparisonAnalysis.synthesizeAdjacentThresholds(compOp, rhsLong, constraint)
                    for (t in adjacent) {
                        val mut = "$lhsText ${compOp.symbol} $t$suffix"
                        emit(expression, "integer-threshold", exprText, mut, mut, makeProbe("thresh:$t"), mutantTag = "thresh:$t")
                    }
                }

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

                if (allowSynthesis && compOp.isOrdered && isVarRhs) {
                    val mutMinus = "$lhsText ${compOp.symbol} ($rhsText - 1)"
                    val mutPlus = "$lhsText ${compOp.symbol} ($rhsText + 1)"
                    emit(expression, "comparison-margin", exprText, mutMinus, mutMinus, makeProbe("margin:-1"))
                    emit(expression, "comparison-margin", exprText, mutPlus, mutPlus, makeProbe("margin:1"))
                }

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
                    KtTokens.EXCL -> {
                        val probeable = allowProbes && !containsSmartCastGuard(base)
                        val spec = if (probeable) {
                            ProbeSpec(siteId = nextSiteId++, kind = ProbeKind.UNARY_NOT, lhsExpr = base.text, mutantCode = "unary:not")
                        } else null
                        emit(expression, "remove-not", expression.text, "(${base.text})", "(${base.text})", spec)
                    }
                    KtTokens.MINUS -> {
                        if (base !is KtConstantExpression) {
                            val spec = if (allowProbes) {
                                ProbeSpec(siteId = nextSiteId++, kind = ProbeKind.UNARY_NEG, lhsExpr = base.text, mutantCode = "unary:neg")
                            } else null
                            emit(expression, "unary-sign", expression.text, "(${base.text})", "(${base.text})", spec)
                        }
                    }
                    KtTokens.PLUSPLUS -> emit(expression, "increment-decrement", expression.text, "--${base.text}", "--${base.text}")
                    KtTokens.MINUSMINUS -> emit(expression, "increment-decrement", expression.text, "++${base.text}", "++${base.text}")
                }
            }

            override fun visitPostfixExpression(expression: KtPostfixExpression) {
                super.visitPostfixExpression(expression)
                if (!isFull) return
                val base = expression.baseExpression ?: return
                when (expression.operationToken) {
                    KtTokens.EXCLEXCL -> emit(expression, "remove-non-null-assert", expression.text, base.text, base.text)
                    KtTokens.PLUSPLUS -> emit(expression, "increment-decrement", expression.text, "${base.text}--", "${base.text}--")
                    KtTokens.MINUSMINUS -> emit(expression, "increment-decrement", expression.text, "${base.text}++", "${base.text}++")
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
                // Targeted probe for `if (cond)` whenever it cannot break smart casts (`is` or `!= null`)
                val probeableCond = allowProbes &&
                    cond !is KtIsExpression &&
                    !containsControlFlowJump(cond) &&
                    !containsSmartCastGuard(cond)
                val siteId = if (probeableCond) nextSiteId++ else -1
                fun condSpec(code: String) = if (probeableCond) {
                    ProbeSpec(siteId = siteId, kind = ProbeKind.CONDITION, lhsExpr = cond.text, mutantCode = code)
                } else null
                emit(cond, "condition-constant", cond.text, "true", "true", condSpec("cond:true"))
                emit(cond, "condition-constant", cond.text, "false", "false", condSpec("cond:false"))
                emit(cond, "condition-negation", cond.text, "!(${cond.text})", "!(${cond.text})", condSpec("cond:not"))

                // Remove `else` branch for statement-like if-else
                val elseBranch = expression.elseKeyword
                val elseExpr = expression.`else`
                if (elseBranch != null && elseExpr != null && expression.parent is KtBlockExpression) {
                    val withoutElse = expression.text.substring(0, elseBranch.startOffsetInParent).trimEnd()
                    emit(expression, "remove-else", expression.text, withoutElse, withoutElse)
                }
            }

            override fun visitWhenExpression(expression: KtWhenExpression) {
                super.visitWhenExpression(expression)
                if (!isFull) return
                if (expression.entries.size >= 2 && expression.parent is KtBlockExpression) {
                    for (entry in expression.entries) {
                        if (!entry.isElse) {
                            emit(entry, "remove-when-branch", entry.text.take(80), "", "")
                        }
                    }
                }
            }

            override fun visitWhileExpression(expression: KtWhileExpression) {
                super.visitWhileExpression(expression)
                if (!isFull) return
                val cond = expression.condition ?: return
                emit(cond, "condition-constant", cond.text, "false", "false")
            }

            override fun visitBlockExpression(expression: KtBlockExpression) {
                super.visitBlockExpression(expression)
                if (!isFull) return
                // PIT VOID_METHOD_CALLS & statement removal: remove standalone void calls / increments in blocks
                for (stmt in expression.statements) {
                    if (stmt is KtCallExpression ||
                        (stmt is KtDotQualifiedExpression && stmt.selectorExpression is KtCallExpression) ||
                        (stmt is KtPostfixExpression && (stmt.operationToken == KtTokens.PLUSPLUS || stmt.operationToken == KtTokens.MINUSMINUS))
                    ) {
                        val isLastOfNonUnit = stmt === expression.statements.last() && isValueReturningBlock(expression)
                        if (!isLastOfNonUnit) {
                            val spec = if (allowProbes) {
                                ProbeSpec(siteId = nextSiteId++, kind = ProbeKind.SKIP_STATEMENT, lhsExpr = stmt.text, mutantCode = "skip:stmt")
                            } else null
                            emit(stmt, "statement-remove", stmt.text.take(80), "Unit", "Unit", spec)
                        }
                    }
                }
            }

            override fun visitNamedFunction(function: KtNamedFunction) {
                super.visitNamedFunction(function)
                if (!isFull) return
                // Single-expression functions: `fun foo(...): ReturnType = expr` (PIT *_RETURNS parity + Targeted probe!)
                if (!function.hasBlockBody() && function.hasBody()) {
                    val bodyExpr = function.bodyExpression ?: return
                    val returnType = function.typeReference?.text?.trim() ?: return
                    val reps = returnReplacementsForType(returnType)
                    val probeable = allowProbes && reps.isNotEmpty() && isProbeableReturnType(returnType)
                    val siteId = if (probeable) nextSiteId++ else -1
                    for (rep in reps) {
                        if (bodyExpr.text.trim() != rep) {
                            val spec = if (probeable) {
                                ProbeSpec(
                                    siteId = siteId,
                                    kind = ProbeKind.RETURN_VALUE,
                                    lhsExpr = bodyExpr.text,
                                    mutantCode = "ret:$rep",
                                    diffBitIndex = returnDiffBit(rep),
                                )
                            } else null
                            emit(bodyExpr, "return-value", bodyExpr.text.take(80), rep, rep, spec)
                        }
                    }
                }
            }

            override fun visitConstantExpression(expression: KtConstantExpression) {
                super.visitConstantExpression(expression)
                if (!isFull) return
                if (isInsideWhenCondition(expression)) return
                val text = expression.text
                if (text == "true" || text == "false") {
                    val flipped = if (text == "true") "false" else "true"
                    val spec = if (allowProbes) {
                        ProbeSpec(siteId = nextSiteId++, kind = ProbeKind.LITERAL_BOOL, lhsExpr = text, mutantCode = "lit:bool")
                    } else null
                    emit(expression, "boolean-literal", text, flipped, flipped, spec)
                    return
                }
                val parent = expression.parent
                if (parent is KtBinaryExpression && ComparisonOp.fromSymbol(parent.operationReference.getReferencedName()) != null && parent.right === expression) {
                    return
                }
                val longVal = parseLongLiteral(expression)
                if (longVal != null) {
                    val isLong = text.endsWith("L") || text.endsWith("l")
                    val suffix = if (isLong) "L" else ""
                    val probeableLit = allowProbes && !isUnaryMinusLiteral(expression)
                    val siteId = if (probeableLit) nextSiteId++ else -1
                    val kind = if (isLong) ProbeKind.LITERAL_LONG else ProbeKind.LITERAL_INT
                    if (longVal > Long.MIN_VALUE) {
                        val m = "${longVal - 1L}$suffix"
                        val spec = if (probeableLit) ProbeSpec(siteId = siteId, kind = kind, lhsExpr = text, mutantCode = "lit:minus1") else null
                        emit(expression, "integer-literal", text, m, m, spec)
                    }
                    if (longVal < Long.MAX_VALUE) {
                        val m = "${longVal + 1L}$suffix"
                        val spec = if (probeableLit) ProbeSpec(siteId = siteId, kind = kind, lhsExpr = text, mutantCode = "lit:plus1") else null
                        emit(expression, "integer-literal", text, m, m, spec)
                    }
                }
            }

            override fun visitStringTemplateExpression(expression: KtStringTemplateExpression) {
                super.visitStringTemplateExpression(expression)
                if (!isFull) return
                if (expression.hasInterpolation() || isInsideWhenCondition(expression)) return
                val text = expression.text
                if (!text.startsWith("\"") || text.startsWith("\"\"\"")) return
                val isExcludedMessage = "string-literal:messages" in excludeRules && isMessageStringLiteral(expression)
                val replacement = if (text == "\"\"") "\"mutated\"" else "\"\""
                val spec = if (allowProbes && !isExcludedMessage) {
                    ProbeSpec(siteId = nextSiteId++, kind = ProbeKind.LITERAL_STRING, lhsExpr = text, mutantCode = "lit:str")
                } else null
                emit(expression, "string-literal", text, replacement, replacement, spec, excludedByModifier = isExcludedMessage)
            }

            override fun visitReturnExpression(expression: KtReturnExpression) {
                super.visitReturnExpression(expression)
                if (!isFull) return
                val returned = expression.returnedExpression ?: return
                // Avoid duplicating android-view-visibility (`View.GONE` -> `0` / `1` is redundant/invalid)
                val retText = returned.text.trim()
                if (retText == "View.VISIBLE" || retText == "View.INVISIBLE" || retText == "View.GONE") return
                val enclosingFn = findEnclosingFunction(expression) ?: return
                val returnType = enclosingFn.typeReference?.text?.trim() ?: return
                val reps = returnReplacementsForType(returnType)
                val probeable = allowProbes && reps.isNotEmpty() && isProbeableReturnType(returnType)
                val siteId = if (probeable) nextSiteId++ else -1
                for (rep in reps) {
                    if (returned.text.trim() != rep) {
                        val spec = if (probeable) {
                            ProbeSpec(
                                siteId = siteId,
                                kind = ProbeKind.RETURN_VALUE,
                                lhsExpr = returned.text,
                                mutantCode = "ret:$rep",
                                diffBitIndex = returnDiffBit(rep),
                            )
                        } else null
                        emit(returned, "return-value", returned.text, rep, rep, spec)
                    }
                }
            }

            override fun visitCallExpression(expression: KtCallExpression) {
                super.visitCallExpression(expression)
                if (!isFull) return
                val callee = expression.calleeExpression ?: return
                val name = callee.text

                METHOD_ALTERNATIVES[name]?.forEach { alt ->
                    emit(callee, "method-alternative", name, alt, alt)
                }

                // Collection literal emptying & element pruning
                val args = expression.valueArguments
                if ((name == "listOf" || name == "mutableListOf") && args.isNotEmpty()) {
                    emit(expression, "empty-collection", expression.text.take(80), "emptyList()", "emptyList()")
                    if (args.size in 2..8) {
                        for (idx in args.indices) {
                            val remaining = args.filterIndexed { i, _ -> i != idx }.joinToString(", ") { it.text }
                            emit(expression, "remove-collection-element", expression.text.take(80), "$name($remaining)", "$name($remaining)")
                        }
                    }
                } else if ((name == "setOf" || name == "mutableSetOf") && args.isNotEmpty()) {
                    emit(expression, "empty-collection", expression.text.take(80), "emptySet()", "emptySet()")
                } else if ((name == "mapOf" || name == "mutableMapOf") && args.isNotEmpty()) {
                    emit(expression, "empty-collection", expression.text.take(80), "emptyMap()", "emptyMap()")
                }

                // Coroutines: ensureActive() removal
                if (name == "ensureActive" && args.isEmpty()) {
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
                if ((name == "getBoolean" || name == "getInt") && args.size == 2) {
                    val defaultArg = args[1].getArgumentExpression()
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
                // Bitwise .inv() removal
                if (expression.selectorExpression?.text == "inv()") {
                    emit(expression, "remove-bitwise-not", text, expression.receiverExpression.text, "(${expression.receiverExpression.text})")
                    return
                }
                when (text) {
                    "Dispatchers.IO" -> emit(expression, "coroutines-dispatcher", text, "Dispatchers.Default", "Dispatchers.Default")
                    "Dispatchers.Default" -> emit(expression, "coroutines-dispatcher", text, "Dispatchers.IO", "Dispatchers.IO")
                    "Dispatchers.Main" -> emit(expression, "coroutines-dispatcher", text, "Dispatchers.Default", "Dispatchers.Default")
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

    private fun returnReplacementsForType(returnType: String): List<String> = when {
        returnType == "Boolean" -> listOf("true", "false")
        returnType == "Int" -> listOf("0", "1")
        returnType == "Long" -> listOf("0L", "1L")
        returnType == "Short" -> listOf("0")
        returnType == "Byte" -> listOf("0")
        returnType == "Double" -> listOf("0.0")
        returnType == "Float" -> listOf("0.0f")
        returnType == "String" -> listOf("\"\"")
        returnType.endsWith("?") -> listOf("null")
        returnType.startsWith("List<") -> listOf("emptyList()")
        returnType.startsWith("Set<") -> listOf("emptySet()")
        returnType.startsWith("Map<") -> listOf("emptyMap()")
        returnType == "IntArray" -> listOf("intArrayOf()")
        else -> emptyList()
    }

    private fun isValueReturningBlock(block: KtBlockExpression): Boolean {
        val parent = block.parent
        return parent !is KtNamedFunction || (parent.typeReference?.text?.trim() !in listOf(null, "Unit"))
    }

    private val MESSAGE_HELPER_CALLS = setOf(
        "error", "require", "check", "requireNotNull", "checkNotNull", "TODO",
        "println", "print",
    )

    private val LOGGER_METHOD_NAMES = setOf(
        "trace", "debug", "info", "warn", "warning", "error", "severe",
        "fine", "finer", "finest", "log", "e", "d", "i", "w", "v", "wtf",
        "atTrace", "atDebug", "atInfo", "atWarn", "atError",
        "addKeyValue", "setMessage", "addArgument", "addMarker", "tag",
    )

    private val LOGGER_RECEIVER_HINTS = setOf("log", "logger", "timber", "slf4j", "mdc")

    private val STRUCTURED_LOG_WRAPPERS = setOf(
        "kv", "keyValue", "v", "value", "Pair", "mapOf", "mutableMapOf", "linkedMapOf", "hashMapOf",
    )

    private fun isLoggerReceiver(receiverText: String): Boolean {
        if (receiverText.isBlank()) return false
        // Split on non-word chars and camelCase boundaries so `catalog` does NOT match `log`,
        // while `appLogger`, `log`, `Timber`, `SLF4J`, `logger?.atError()` all match cleanly.
        val tokens = receiverText
            .replace(Regex("([a-z0-9])([A-Z])"), "$1 $2")
            .lowercase()
            .split(Regex("[^a-z0-9]+"))
            .filter { it.isNotEmpty() }
        return tokens.any { it in LOGGER_RECEIVER_HINTS }
    }

    private fun isMessageStringLiteral(expr: KtExpression): Boolean {
        var cur: PsiElement? = expr.parent
        var hops = 0
        while (cur != null && hops < 14) {
            if (cur is KtCallExpression) {
                val calleeName = cur.calleeExpression?.text ?: return false
                if (calleeName in MESSAGE_HELPER_CALLS) return true
                if (calleeName == "withLoggingContext") return true
                if (calleeName.endsWith("Exception") || calleeName.endsWith("Error")) return true
                val qualParent = cur.parent as? org.jetbrains.kotlin.psi.KtQualifiedExpression
                val receiverText = qualParent?.receiverExpression?.text.orEmpty()
                if (calleeName == "put" && receiverText.lowercase().split(Regex("[^a-z0-9]+")).lastOrNull() == "mdc") return true
                if (calleeName in LOGGER_METHOD_NAMES && isLoggerReceiver(receiverText)) return true
                if (calleeName in STRUCTURED_LOG_WRAPPERS) {
                    // Keep walking outward: e.g. `logger.info("msg", kv("error", err))` or
                    // `logger.atInfo { payload = mapOf("error" to err) }`.
                    cur = cur.parent
                    hops++
                    continue
                }
                return false
            }
            if (cur is KtNamedFunction) return false
            cur = cur.parent
            hops++
        }
        return false
    }

    private fun looksLikeStringExpr(expr: KtExpression): Boolean =
        unwrapParens(expr) is KtStringTemplateExpression

    private fun isProbeableReturnType(returnType: String): Boolean =
        returnType in setOf("Boolean", "Int", "Long", "Double", "Float", "String")

    private fun returnDiffBit(rep: String): Int = when (rep) {
        "true" -> 0
        "false" -> 1
        "0", "0L", "0.0", "0.0f" -> 2
        "1", "1L" -> 3
        "\"\"" -> 4
        "null" -> 5
        else -> -1
    }

    private fun isInsideWhenCondition(element: PsiElement): Boolean {
        var cur: PsiElement? = element.parent
        while (cur != null) {
            if (cur is org.jetbrains.kotlin.psi.KtWhenCondition) return true
            if (cur is KtBlockExpression || cur is KtNamedFunction) return false
            cur = cur.parent
        }
        return false
    }

    private fun isUnaryMinusLiteral(expr: KtConstantExpression): Boolean {
        val p = expr.parent
        return p is KtPrefixExpression && p.operationToken == KtTokens.MINUS
    }

    private fun isInsideConstProperty(element: PsiElement): Boolean {
        var cur: PsiElement? = element
        while (cur != null) {
            if (cur is KtProperty && cur.hasModifier(KtTokens.CONST_KEYWORD)) return true
            cur = cur.parent
        }
        return false
    }

    private val SMART_CAST_CALLS = setOf(
        "isNullOrEmpty", "isNullOrBlank", "isNotEmpty", "isNotBlank",
        "checkNotNull", "requireNotNull",
    )

    private val PRIMITIVE_NUM_TYPES = setOf("Int", "Long", "Double", "Float", "Short", "Byte")

    private fun isProvablyNumericExpr(expr: KtExpression, context: PsiElement): Boolean {
        val u = unwrapParens(expr)
        if (parseLongLiteral(u) != null || parseDoubleLiteral(u) != null) return true
        if (u is KtBinaryExpression) {
            val op = u.operationReference.getReferencedName()
            if (op in setOf("+", "-", "*", "/", "%", "and", "or", "xor", "shl", "shr", "ushr")) {
                val l = u.left ?: return false
                val r = u.right ?: return false
                return isProvablyNumericExpr(l, context) && isProvablyNumericExpr(r, context)
            }
        }
        if (u is KtNameReferenceExpression) {
            val name = u.getReferencedName()
            val fn = findEnclosingFunction(context)
            if (fn != null) {
                val param = fn.valueParameters.firstOrNull { it.name == name }
                if (param != null) {
                    return param.typeReference?.text?.trim() in PRIMITIVE_NUM_TYPES
                }
                // Check local val/var with explicit primitive type or numeric literal initializer
                var isNumLocal = false
                fn.bodyExpression?.accept(object : KtTreeVisitorVoid() {
                    override fun visitProperty(property: KtProperty) {
                        if (property.name == name) {
                            val explicit = property.typeReference?.text?.trim()
                            if (explicit in PRIMITIVE_NUM_TYPES) {
                                isNumLocal = true
                            } else if (explicit == null) {
                                val init = property.initializer
                                if (init != null && (parseLongLiteral(init) != null || parseDoubleLiteral(init) != null)) {
                                    isNumLocal = true
                                }
                            }
                        }
                    }
                })
                if (isNumLocal) return true
            }
        }
        return false
    }

    private fun containsSmartCastGuard(expr: KtExpression): Boolean {
        var found = false
        expr.accept(object : KtTreeVisitorVoid() {
            override fun visitIsExpression(expression: KtIsExpression) { found = true }
            override fun visitBinaryExpression(expression: KtBinaryExpression) {
                super.visitBinaryExpression(expression)
                if (expression.right?.text == "null" || expression.left?.text == "null") found = true
            }
            override fun visitCallExpression(expression: KtCallExpression) {
                super.visitCallExpression(expression)
                if (expression.calleeExpression?.text in SMART_CAST_CALLS) found = true
            }
        })
        return found
    }

    private fun containsControlFlowJump(expr: KtExpression): Boolean {
        var found = false
        expr.accept(object : KtTreeVisitorVoid() {
            override fun visitReturnExpression(expression: KtReturnExpression) { found = true }
            override fun visitBreakExpression(expression: KtBreakExpression) { found = true }
            override fun visitContinueExpression(expression: KtContinueExpression) { found = true }
            override fun visitThrowExpression(expression: org.jetbrains.kotlin.psi.KtThrowExpression) { found = true }
        })
        return found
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
        if (unwrapped is KtDotQualifiedExpression) {
            val sel = unwrapped.selectorExpression?.text
            if (sel == "size" || sel == "length" || sel == "count()") {
                return "non-negative"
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
