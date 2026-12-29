package tmt.kotlin.ast

import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.com.intellij.psi.tree.IElementType
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtAnnotationEntry
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtBreakExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableDeclaration
import org.jetbrains.kotlin.psi.KtCatchClause
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtConstantExpression
import org.jetbrains.kotlin.psi.KtContainerNode
import org.jetbrains.kotlin.psi.KtContinueExpression
import org.jetbrains.kotlin.psi.KtDeclarationWithBody
import org.jetbrains.kotlin.psi.KtDestructuringDeclaration
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtEnumEntry
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtFinallySection
import org.jetbrains.kotlin.psi.KtForExpression
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtFunctionType
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtImportDirective
import org.jetbrains.kotlin.psi.KtIsExpression
import org.jetbrains.kotlin.psi.KtLabeledExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtNullableType
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtPackageDirective
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtParenthesizedExpression
import org.jetbrains.kotlin.psi.KtPostfixExpression
import org.jetbrains.kotlin.psi.KtPrefixExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPropertyAccessor
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.psi.KtSafeQualifiedExpression
import org.jetbrains.kotlin.psi.KtSimpleNameExpression
import org.jetbrains.kotlin.psi.KtStringTemplateEntry
import org.jetbrains.kotlin.psi.KtStringTemplateExpression
import org.jetbrains.kotlin.psi.KtThrowExpression
import org.jetbrains.kotlin.psi.KtTreeVisitorVoid
import org.jetbrains.kotlin.psi.KtTryExpression
import org.jetbrains.kotlin.psi.KtValueArgument
import org.jetbrains.kotlin.psi.KtWhenEntry
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.psi.KtWhileExpression
import org.jetbrains.kotlin.psi.psiUtil.anyDescendantOfType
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

data class AutoSuppressedCandidate(
    val file: String,
    val line: Int,
    val column: Int,
    val rule: String,
    val mutation: String,
    val mutantTag: String? = null,
    val reason: String,
)

data class DiscoveryResult(
    val candidates: List<MutationCandidate>,
    val nextSiteId: Int,
    val autoSuppressed: List<AutoSuppressedCandidate> = emptyList(),
)

/**
 * Discovers targeted, conventional, full (PIT-parity + Kotlin/Android/Coroutines/Compose),
 * and source-only mutation candidates from Kotlin PSI trees.
 *
 * The default `targeted` profile covers comparisons, logic, arithmetic, extremes, order, quantifiers, sequence ends, null
 * fallbacks, `catch` blocks, and early exits ([TARGETED_RULES]); `full` adds the remaining rules. All of them share one
 * instrumented build where possible, and mutants that agree with every observed value are pruned at zero replay cost.
 */
object MutationCatalog {
    private fun swaps(vararg pairs: Pair<String, String>): Map<String, List<String>> =
        pairs.flatMap { (a, b) -> listOf(a to listOf(b), b to listOf(a)) }.toMap()

    private val EXTREME_SWAPS = swaps(
        "min" to "max", "minOf" to "maxOf", "coerceAtLeast" to "coerceAtMost",
        "minOrNull" to "maxOrNull", "minBy" to "maxBy", "minByOrNull" to "maxByOrNull", "minOfOrNull" to "maxOfOrNull",
        "minWith" to "maxWith", "minWithOrNull" to "maxWithOrNull", "minOfWith" to "maxOfWith", "minOfWithOrNull" to "maxOfWithOrNull",
    )

    private val SORT_ORDER_SWAPS = swaps(
        "sorted" to "sortedDescending", "sortedBy" to "sortedByDescending",
        "sort" to "sortDescending", "sortBy" to "sortByDescending",
        "sortedArray" to "sortedArrayDescending",
        "compareBy" to "compareByDescending", "thenBy" to "thenByDescending", "naturalOrder" to "reverseOrder",
    )

    private val QUANTIFIER_SWAPS = swaps("all" to "any")

    private val SEQUENCE_END_SWAPS = swaps(
        "first" to "last", "firstOrNull" to "lastOrNull", "find" to "findLast",
        "indexOf" to "lastIndexOf", "indexOfFirst" to "indexOfLast",
        "removeFirst" to "removeLast", "removeFirstOrNull" to "removeLastOrNull",
        "getFirst" to "getLast", "peekFirst" to "peekLast", "pollFirst" to "pollLast",
        "firstKey" to "lastKey", "firstEntry" to "lastEntry",
    )

    private val METHOD_ALTERNATIVES: Map<String, List<String>> = mapOf(
        "take" to listOf("drop"),
        "drop" to listOf("take"),
        "takeLast" to listOf("dropLast"),
        "dropLast" to listOf("takeLast"),
        "takeWhile" to listOf("dropWhile"),
        "dropWhile" to listOf("takeWhile"),
        "filter" to listOf("filterNot"),
        "filterNot" to listOf("filter"),
        "startsWith" to listOf("endsWith", "contains"),
        "endsWith" to listOf("startsWith", "contains"),
        "removePrefix" to listOf("removeSuffix"),
        "removeSuffix" to listOf("removePrefix"),
        "replaceFirst" to listOf("replace"),
        "trim" to listOf("trimStart", "trimEnd"),
        "trimStart" to listOf("trim"),
        "trimEnd" to listOf("trim"),
        "map" to listOf("mapNotNull"),
        "mapNotNull" to listOf("map"),
        "floor" to listOf("ceil"),
        "ceil" to listOf("floor"),
        "truncate" to listOf("floor"),
    )

    /** Mutant code of a [ProbeKind.SWITCH], [ProbeKind.GUARD], or [ProbeKind.CATCH] probe, which has only one mutant. */
    internal const val SWITCH_CODE = "switch:on"

    /** A switch holds the mutated and the original expression, so larger ones would bloat the instrumented method. */
    private const val MAX_SWITCH_LENGTH = 2000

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
        "catch-path",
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
        "empty-collection",
        "extreme-swap",
        "float-threshold",
        "git-revert",
        "guard-outcome",
        "increment-decrement",
        "integer-literal",
        "integer-rounding-order",
        "integer-threshold",
        "logical-operand",
        "logical-operator",
        "loop-control",
        "membership-negation",
        "method-alternative",
        "null-fallback",
        "optional-empty",
        "quantifier-swap",
        "range-boundary",
        "remove-bitwise-not",
        "remove-collection-element",
        "remove-else",
        "remove-non-null-assert",
        "remove-not",
        "remove-when-branch",
        "return-value",
        "safe-call-force",
        "sequence-end",
        "sort-order",
        "statement-remove",
        "string-literal",
        "type-check-negation",
        "unary-sign",
    )

    val CONVENTIONAL_RULES: Set<String> = setOf("comparison-boundary", "comparison-negation")

    /** Rules of the default profile; every other rule needs `--mutators full`. */
    val TARGETED_RULES: Set<String> = CONVENTIONAL_RULES + setOf(
        "arithmetic-operator",
        "catch-path",
        "comparison-margin",
        "extreme-swap",
        "float-threshold",
        "guard-outcome",
        "integer-threshold",
        "logical-operand",
        "logical-operator",
        "null-fallback",
        "optional-empty",
        "quantifier-swap",
        "remove-not",
        "sequence-end",
        "sort-order",
    )

    private val SYNTHESIZED_RULES = setOf("integer-threshold", "float-threshold", "comparison-margin")

    /** Former rule names that options, config files, and `tmt:ignore` comments may still use. */
    val RULE_ALIASES: Map<String, String> = mapOf("elvis-operator" to "null-fallback")

    /** Replaces former rule names by the current ones. */
    fun canonicalRules(rules: Set<String>): Set<String> = rules.mapTo(LinkedHashSet()) { RULE_ALIASES[it] ?: it }

    /** Rejects a selected rule that [profile] does not have: it would silently select nothing. */
    fun requireRulesInProfile(rules: Collection<String>, profile: MutationProfile) {
        val available = when (profile) {
            MutationProfile.CONVENTIONAL -> CONVENTIONAL_RULES
            MutationProfile.TARGETED -> TARGETED_RULES
            MutationProfile.FULL -> return
            // These operands are chosen for the pruning by observed values, which needs probes.
            MutationProfile.SOURCE_ONLY -> KNOWN_RULES - SYNTHESIZED_RULES
        }
        val missing = rules.filter { it !in available && it != "git-revert" }
        if (missing.isEmpty()) return
        val hint = if (missing.all { it in TARGETED_RULES }) "Use --mutators targeted (the default)" else "Add --mutators full"
        throw IllegalArgumentException(
            "Rule ${missing.joinToString(", ") { "'$it'" }} in --rule is not part of the profile '${profile.name.lowercase().replace('_', '-')}'. $hint.",
        )
    }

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
            if (rule !in valid && rule !in RULE_ALIASES) {
                val suggestion = closestRuleSuggestion(rule, valid)
                val hint = if (suggestion != null) " Did you mean '$suggestion'?" else ""
                throw IllegalArgumentException("Unknown rule '$rule' in $flagName.$hint")
            }
        }
    }

    fun closestRuleSuggestion(rule: String, valid: Set<String> = KNOWN_RULES): String? =
        valid.minByOrNull { levenshtein(rule, it) }
            ?.takeIf { levenshtein(rule, it) <= maxOf(3, rule.length / 3) }

    fun formatCopyableIgnore(
        rule: String,
        column: Int,
        mutantTag: String? = null,
        mutation: String? = null,
        reason: String = "equivalent",
    ): String {
        val form = preferredSelectorForm(rule, mutantTag, mutation)
        val selector = if (form != null) "$rule@$column:$form" else "$rule@$column"
        return "// tmt:ignore[$selector] $reason"
    }

    internal fun preferredSelectorForm(
        rule: String,
        mutantTag: String? = null,
        mutation: String? = null,
    ): String? {
        if (!mutantTag.isNullOrBlank()) {
            // Preserve full `thresh:...` / `margin:...` / `fthresh:...` tags or unambiguous suffixes
            val trimmed = mutantTag.trim()
            if (trimmed.startsWith("thresh:") || trimmed.startsWith("margin:") || trimmed.startsWith("fthresh:")) {
                return trimmed
            }
            val suffix = trimmed.substringAfter(':', trimmed).trim()
            if (suffix.isNotEmpty() && suffix != "swap") return suffix
        }
        val mut = mutation?.trim().orEmpty()
        return when (rule) {
            "null-fallback" -> "?:"
            "method-alternative" -> mut.takeIf { it.isNotEmpty() && !it.contains(' ') }
            else -> null
        }
    }

    /**
     * Validates `tmt:ignore` directives in [sourceText] against [candidates]:
     * - Warns on unknown rule names inside `tmt:ignore[...]` with a closest-match suggestion.
     * - Emits a non-contradictory `Redundant` notice when a `tmt:ignore` targets an auto-suppressed equivalent mutation.
     * - Warns when a `tmt:ignore` directive matched 0 candidates (unless scoped filters are active),
     *   listing available selectors on the target line and `:mutation` typo suggestions when applicable.
     */
    fun validateInlineDirectives(
        relativeFile: String,
        sourceText: String,
        candidates: List<MutationCandidate>,
        scopedFilterActive: Boolean = false,
        autoSuppressed: List<AutoSuppressedCandidate> = emptyList(),
    ): List<String> {
        val lines = sourceText.lines()
        val directives = FindingId.scanInlineDirectives(lines)
        if (directives.isEmpty()) return emptyList()

        val warnings = mutableListOf<String>()
        val fileCandidates = candidates.filter { it.file == relativeFile }
        val fileAutoSuppressed = autoSuppressed.filter { it.file == relativeFile }
        val matchedKeys = fileCandidates
            .filter { it.inlineSuppressionLine != null }
            .map { "${it.inlineSuppressionLine}:${it.inlineSuppressionDirective}" }
            .toSet()

        fun targetLineForDirective(dirLine: Int, isStandalone: Boolean): Int {
            if (!isStandalone) return dirLine
            var idx = dirLine // 0-based index of next line
            while (idx < lines.size) {
                val t = lines[idx].trim()
                if (t.isEmpty()) break
                if (t.startsWith("//") || (t.startsWith("/*") && t.endsWith("*/"))) {
                    idx++
                } else {
                    return idx + 1
                }
            }
            return dirLine
        }

        for (dir in directives) {
            var hasUnknownRule = false
            for (sel in dir.selectors) {
                if (sel.invalid) {
                    hasUnknownRule = true
                    warnings.add(
                        "Invalid inline suppression selector at $relativeFile:${dir.line} ('${dir.rawText}').",
                    )
                } else if (sel.rule !in KNOWN_RULES && sel.rule !in RULE_ALIASES) {
                    hasUnknownRule = true
                    val suggestion = closestRuleSuggestion(sel.rule, KNOWN_RULES)
                    val hint = if (suggestion != null) " Did you mean '$suggestion'?" else ""
                    warnings.add(
                        "Unknown rule '${sel.rule}' in inline suppression at $relativeFile:${dir.line} ('${dir.rawText}').$hint",
                    )
                }
            }
            if (!hasUnknownRule && !scopedFilterActive) {
                val matchedLive = "${dir.line}:${dir.rawText}" in matchedKeys ||
                    fileCandidates.any { c ->
                        dir.appliesToPosition(lines, c.span.startLine, c.span.startColumn) &&
                            dir.matches(c.rule, c.mutation, c.mutantTag ?: c.probeSpec?.mutantCode, c.span.startColumn)
                    }
                if (!matchedLive) {
                    val targetLine = targetLineForDirective(dir.line, dir.isStandalone)
                    val matchedAuto = fileAutoSuppressed.firstOrNull { a ->
                        dir.appliesToPosition(lines, a.line, a.column) &&
                            dir.matches(a.rule, a.mutation, a.mutantTag, a.column)
                    }
                    if (matchedAuto != null) {
                        warnings.add(
                            "Redundant ${dir.rawText} at $relativeFile:${dir.line} already auto-suppressed as equivalent (${matchedAuto.reason}; safe to remove).",
                        )
                    } else {
                        val lineCandidates = fileCandidates.filter { it.span.startLine == targetLine }
                        val availableSelectors = lineCandidates.map { c ->
                            val form = preferredSelectorForm(c.rule, c.mutantTag ?: c.probeSpec?.mutantCode, c.mutation)
                            if (form != null) "${c.rule}@${c.span.startColumn}:$form" else "${c.rule}@${c.span.startColumn}"
                        }.distinct()
                        val formTypoHint = buildString {
                            val wantedForms = dir.selectors.mapNotNull { it.mutationFilter }
                            val availForms = lineCandidates.mapNotNull { c ->
                                preferredSelectorForm(c.rule, c.mutantTag ?: c.probeSpec?.mutantCode, c.mutation)
                            }.toSet()
                            if (wantedForms.isNotEmpty() && availForms.isNotEmpty()) {
                                val firstWanted = wantedForms.first()
                                val closest = closestRuleSuggestion(firstWanted, availForms)
                                if (closest != null && closest != firstWanted) {
                                    append(" Did you mean ':$closest'?")
                                }
                            }
                        }
                        val availHint = if (availableSelectors.isNotEmpty()) {
                            " Available on line $targetLine: ${availableSelectors.take(6).joinToString(", ")}."
                        } else {
                            ""
                        }
                        warnings.add(
                            "Inline suppression at $relativeFile:${dir.line} ('${dir.rawText}') did not match any mutation candidate.$formTypoHint$availHint",
                        )
                    }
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
        val res = discoverDetailed(
            relativeFile = relativeFile,
            sourceText = sourceText,
            profile = profile,
            lineRanges = lineRanges,
            includeRules = includeRules,
            excludeRules = excludeRules,
            startingSiteId = startingSiteId,
        )
        return res.candidates to res.nextSiteId
    }

    fun discoverDetailed(
        relativeFile: String,
        sourceText: String,
        profile: MutationProfile = MutationProfile.TARGETED,
        lineRanges: List<LineRange>? = null,
        includeRules: Set<String> = emptySet(),
        excludeRules: Set<String> = emptySet(),
        startingSiteId: Int = 1,
    ): DiscoveryResult {
        @Suppress("NAME_SHADOWING")
        val includeRules = canonicalRules(includeRules)
        @Suppress("NAME_SHADOWING")
        val excludeRules = canonicalRules(excludeRules)
        val ktFile = KotlinPsiParser.parse(relativeFile.substringAfterLast('/'), sourceText)
        val lineIndex = LineIndex(sourceText)
        val directivesByLine = FindingId.scanInlineDirectives(lineIndex.lines).groupBy { it.line }
        val candidates = mutableListOf<MutationCandidate>()
        val autoSuppressed = mutableListOf<AutoSuppressedCandidate>()
        val scopeOccurrences = mutableMapOf<String, Int>()
        var nextSiteId = startingSiteId

        val isFull = profile == MutationProfile.FULL || profile == MutationProfile.SOURCE_ONLY
        val isBroad = isFull || profile == MutationProfile.TARGETED
        val allowSynthesis = profile == MutationProfile.TARGETED || profile == MutationProfile.FULL
        val allowProbes = profile != MutationProfile.SOURCE_ONLY
        val functionsByName by lazy(LazyThreadSafetyMode.NONE) { collectNamedFunctions(ktFile) }

        /** Some probes evaluate their operands inside non-inline lambdas, where these calls do not compile. */
        fun fitsInLambda(vararg operands: KtExpression): Boolean =
            operands.none { containsLambdaUnsafeCall(it, functionsByName) }

        fun recordAutoSuppressed(
            element: PsiElement,
            rule: String,
            mutation: String,
            mutantTag: String? = null,
            reason: String,
            locationElement: PsiElement? = null,
        ) {
            val locEl = locationElement ?: element
            val locRange = locEl.textRange
            val locSpan = lineIndex.spanOf(locRange.startOffset, locRange.endOffset)
            autoSuppressed.add(
                AutoSuppressedCandidate(
                    file = relativeFile,
                    line = locSpan.startLine,
                    column = locSpan.startColumn,
                    rule = rule,
                    mutation = mutation,
                    mutantTag = mutantTag,
                    reason = reason,
                ),
            )
        }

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
            likelyEquivalentReason: String? = null,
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
            val legacyCandidateId = FindingId.computeLegacy(
                relativeFile = relativeFile,
                enclosingScope = scope,
                rule = rule,
                expression = expression,
                mutation = mutation,
                occurrenceInScope = occ,
                relativeColumn = span.startColumn,
            ).takeIf { it != id }
            val suppressionMatch = FindingId.findInlineSuppressionDetailed(
                lines = lineIndex.lines,
                lineNumber = span.startLine,
                rule = rule,
                mutation = mutation,
                mutantCode = mutantTag,
                column = span.startColumn,
                preScanned = directivesByLine,
            )
            // Keep the complete recursive expression in tail position, including an Elvis or logical RHS.
            val safeProbeSpec = probeSpec?.takeIf {
                allowProbes && !isInsideConstProperty(element) && !(element is KtExpression && containsTailCall(element))
            }
            val comparisonMeta = probeSpec?.let { spec ->
                when (spec.kind) {
                    ProbeKind.INT_CONST_COMPARISON,
                    ProbeKind.INT_VAR_COMPARISON,
                    ProbeKind.FLOAT_CONST_COMPARISON,
                    ProbeKind.GENERIC_COMPARISON,
                    ProbeKind.GENERIC_ORDER,
                    -> if (spec.lhsExpr.isNotBlank() && spec.rhsExpr.isNotBlank()) {
                        tmt.kotlin.model.ComparisonInfo(lhs = spec.lhsExpr, op = spec.op.symbol, rhs = spec.rhsExpr)
                    } else null
                    else -> null
                }
            } ?: if (element is KtBinaryExpression &&
                rule in setOf(
                    "comparison-boundary",
                    "comparison-negation",
                    "comparison-operator",
                    "integer-threshold",
                    "float-threshold",
                    "comparison-margin",
                )
            ) {
                val lhs = element.left?.text?.trim().orEmpty()
                val rhs = element.right?.text?.trim().orEmpty()
                val opSym = ComparisonOp.fromSymbol(element.operationReference.getReferencedName())?.symbol
                if (lhs.isNotEmpty() && rhs.isNotEmpty() && opSym != null) {
                    tmt.kotlin.model.ComparisonInfo(lhs = lhs, op = opSym, rhs = rhs)
                } else null
            } else null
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
                    comparison = comparisonMeta,
                    legacyId = legacyCandidateId,
                    inlineSuppression = suppressionMatch?.reason,
                    inlineSuppressionLine = suppressionMatch?.directive?.line,
                    inlineSuppressionDirective = suppressionMatch?.directive?.rawText,
                    mutantTag = mutantTag,
                    likelyEquivalentReason = likelyEquivalentReason,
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

                // 2. Elvis operator (?:) — in-place switch
                if (isBroad && opToken == KtTokens.ELVIS) {
                    // Both versions share one type in the probe. The source mutant may have a narrower one, which can select
                    // another overload later: `val v = x ?: 1; pick(v)`.
                    val keepsType = isDiverging(right) || hasFixedType(expression) || isSameFinalType(left, right) && !isStoredInVariable(expression)
                    val isProbeable = allowProbes && keepsType && expression.textLength <= MAX_SWITCH_LENGTH
                    val opRange = opRef.textRange
                    // After `x ?: return`, `x` is smart-cast, which a recording call around `x` would prevent.
                    val canRecord = isPlainFallback(right) || !isAnyNameUsedAfter(valueNames(left), expression)
                    val spec = if (isProbeable) {
                        ProbeSpec(
                            siteId = nextSiteId++,
                            kind = ProbeKind.ELVIS,
                            lhsExpr = left.text,
                            rhsExpr = right.text,
                            mutantCode = "elvis:rhs",
                            diffBitIndex = 0,
                            opStartOffset = opRange.startOffset,
                            opEndOffset = opRange.endOffset,
                            sideEffectFree = canRecord && isPureSideEffectFree(left),
                            variant = if (canRecord) "seen" else "",
                        )
                    } else null
                    // `val y = return 0` would give `y` the type Nothing and break every later use of it.
                    val replacement = if (isDiverging(right)) "(if (true) ${right.text} else (${expression.text}))" else right.text
                    emit(expression, "null-fallback", expression.text, right.text, replacement, spec)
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
                    // The runtime helpers only take Int bounds: Char, Long, and floating-point ranges use source replay.
                    val probeable = allowProbes &&
                        !isInsideWhenCondition(expression) &&
                        inferPrimitiveNumericType(left) == "Int" &&
                        inferPrimitiveNumericType(right) == "Int"
                    val siteId = if (probeable) nextSiteId++ else -1
                    val opRange = opRef.textRange
                    // Only prune empty-range `..` <-> `until` swaps when consumed solely by iteration or `in`
                    // (empty ranges like `5..3` and `5 until 3` have different `.last` values).
                    val safeForRangePrune = isDirectForOrMembershipRange(expression)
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
                            sideEffectFree = safeForRangePrune,
                        )
                    } else null
                    when (opText) {
                        ".." -> emit(expression, "range-boundary", exprText, "${left.text} until ${right.text}", "${left.text} until ${right.text}", spec, mutantTag = "range:until")
                        "..<" -> emit(expression, "range-boundary", exprText, "${left.text}..${right.text}", "${left.text}..${right.text}", spec, mutantTag = "range:..")
                        "until" -> emit(expression, "range-boundary", exprText, "${left.text}..${right.text}", "${left.text}..${right.text}", spec, mutantTag = "range:..")
                    }
                    return
                }

                if (!isBroad) return

                // 5. Short-circuiting logical operators (&&, ||) — Targeted probe when no smart-cast contract is involved!
                if (opToken == KtTokens.ANDAND || opToken == KtTokens.OROR) {
                    val isAnd = opToken == KtTokens.ANDAND
                    val swapped = if (isAnd) "||" else "&&"
                    val probeable = allowProbes &&
                        !containsControlFlowJump(left) &&
                        !containsControlFlowJump(right) &&
                        !containsSmartCastGuard(left) &&
                        !containsSmartCastGuard(right) &&
                        fitsInLambda(left, right)
                    val opRange = opRef.textRange
                    if (!probeable) {
                        emitInPlaceLogic(expression, left, right, isAnd)
                        return
                    }
                    val siteId = nextSiteId++
                    val kind = if (isAnd) ProbeKind.LOGICAL_AND else ProbeKind.LOGICAL_OR

                    val lhsPure = isPureSideEffectFree(left)
                    val rhsPure = isPureSideEffectFree(right)
                    val purityTag = when {
                        lhsPure && rhsPure -> "pure-both"
                        lhsPure -> "pure-lhs"
                        rhsPure -> "pure-rhs"
                        else -> null
                    }
                    fun logicSpec(code: String) = ProbeSpec(
                        siteId = siteId,
                        kind = kind,
                        lhsExpr = left.text,
                        rhsExpr = right.text,
                        constraintTag = purityTag,
                        mutantCode = code,
                        opStartOffset = opRange.startOffset,
                        opEndOffset = opRange.endOffset,
                    )

                    emit(expression, "logical-operator", expression.text, "${left.text} $swapped ${right.text}", swappedLogic(left, swapped, right), logicSpec("logic:swap"), locationElement = opRef, mutantTag = "logic:$swapped")
                    emit(expression, "logical-operand", expression.text, left.text, "(${left.text})", logicSpec("logic:lhs"), locationElement = right, mutantTag = "logic:lhs")
                    emit(expression, "logical-operand", expression.text, right.text, "(${right.text})", logicSpec("logic:rhs"), locationElement = if (left is KtBinaryExpression) opRef else left, mutantTag = "logic:rhs")
                    return
                }

                // 6. Arithmetic operators (+, -, *, /, %) — Targeted probe for numeric expressions!
                val arithReplacements = when (opToken) {
                    KtTokens.PLUS -> if (isStringExpr(left)) emptyList() else listOf("-")
                    KtTokens.MINUS -> listOf("+")
                    KtTokens.MUL -> listOf("/", "+")
                    KtTokens.DIV -> listOf("*", "%")
                    KtTokens.PERC -> listOf("*", "/")
                    else -> emptyList()
                }
                if (arithReplacements.isNotEmpty()) {
                    // Runtime overloads exist for primitives only; other operand types resolve the operators at the call site.
                    val isPrimitive = isProvablyNumericExpr(left, expression) && isProvablyNumericExpr(right, expression) &&
                        inferPrimitiveNumericType(left) !in setOf("Byte", "Short") && inferPrimitiveNumericType(right) !in setOf("Byte", "Short")
                    val isLiteral = isLiteralArithmetic(expression)
                    val opRange = opRef.textRange
                    // `minus` of a project type can return another type than `plus` and select another overload around it.
                    val keepsType = hasFixedType(expression) || inferPrimitiveNumericType(expression) != null
                    val siteId = if (allowProbes && isPrimitive && !isLiteral) nextSiteId++ else -1
                    // `"a" + b` has no counterpart: String has no other arithmetic operator.
                    val replacements = if (isStringExpr(left)) emptyList() else arithReplacements.take(if (isFull) arithReplacements.size else 1)
                    for ((index, rep) in replacements.withIndex()) {
                        val mut = "${left.text} $rep ${right.text}"
                        // `+` binds weaker than the `*` it replaces.
                        val replacement = if (rep == "+" && opToken == KtTokens.MUL) "($mut)" else mut
                        val spec = when {
                            !allowProbes -> null
                            isLiteral -> {
                                // `val t: Long = 60 * 1000` only converts a whole expression of literals.
                                var whole: KtExpression = expression
                                while (true) whole = (whole.parent as? KtExpression)?.takeIf { isLiteralArithmetic(it) } ?: break
                                switchSpec(whole, expression, replacement)
                            }
                            !isPrimitive && !keepsType -> null
                            isPrimitive || index == 0 -> ProbeSpec(
                                siteId = if (isPrimitive) siteId else nextSiteId++,
                                kind = if (isPrimitive) ProbeKind.ARITHMETIC else ProbeKind.GENERIC_ARITHMETIC,
                                lhsExpr = left.text,
                                rhsExpr = right.text,
                                opToken = opText,
                                mutantCode = "arith:$rep",
                                diffBitIndex = ARITH_BIT_INDEX[rep] ?: -1,
                                opStartOffset = opRange.startOffset,
                                opEndOffset = opRange.endOffset,
                                variant = if (isPrimitive) "" else rep,
                            )
                            else -> switchSpec(expression, expression, replacement)
                        }
                        emit(expression, "arithmetic-operator", expression.text, mut, replacement, spec, mutantTag = "arith:$rep")
                    }
                    if (!isFull) return
                    // Integer rounding order: (a * b) / c -> ((a / c) * b) — Targeted probe!
                    if (opToken == KtTokens.DIV) {
                        val unwrappedLeft = unwrapParens(left)
                        if (unwrappedLeft is KtBinaryExpression && unwrappedLeft.operationToken == KtTokens.MUL) {
                            val aExpr = unwrappedLeft.left
                            val bExpr = unwrappedLeft.right
                            val a = aExpr?.text
                            val b = bExpr?.text
                            val c = right.text
                            if (a != null && b != null) {
                                val mut = "(($a / $c) * $b)"
                                val roPure = isPureSideEffectFree(bExpr!!) && isPureSideEffectFree(right)
                                val probeableRo = allowProbes && roPure && isUniformIntOrLong(aExpr, bExpr, right)
                                val roSiteId = if (probeableRo) nextSiteId++ else -1
                                val roSpec = if (probeableRo) {
                                    ProbeSpec(
                                        siteId = roSiteId,
                                        kind = ProbeKind.ROUNDING_ORDER,
                                        lhsExpr = a,
                                        rhsExpr = b,
                                        opToken = c,
                                        mutantCode = "ro:divfirst",
                                        diffBitIndex = 0,
                                        sideEffectFree = true,
                                    )
                                } else null
                                emit(expression, "integer-rounding-order", expression.text, mut, mut, roSpec)
                            }
                        }
                    }
                    return
                }
                if (!isFull) return

                // 7. Kotlin bitwise infix operators (and, or, xor, shl, shr, ushr) — Targeted probe!
                val bitwiseReps = BITWISE_REPLACEMENTS[opText]
                if (bitwiseReps != null) {
                    // `and` / `or` / `xor` also exist on Boolean, unsigned, and user-defined types.
                    val probeable = allowProbes && isIntOrLongBitwise(opText, left, right)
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
                    // The probe rewrites `x += y` to `x = arith(...)`, which needs a reassignable numeric variable:
                    // `errors += x` on a `val` collection calls `plusAssign` instead.
                    val probeableCompound = allowProbes &&
                        isReassignableNumericVar(left) &&
                        !looksLikeStringExpr(right) &&
                        inferPrimitiveNumericType(right) !in setOf("Byte", "Short")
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

            /**
             * Probe that holds the text of [whole] with [part] replaced by [replacement] next to the original code. It works for
             * every type and for calls that suspend or jump, because the compiler sees both versions in place.
             */
            private fun switchSpec(
                whole: KtExpression,
                part: PsiElement,
                replacement: String,
                variant: String = "",
                sideEffectFree: Boolean = false,
                mutantCode: String = SWITCH_CODE,
            ): ProbeSpec? {
                if (!allowProbes || whole.textLength > MAX_SWITCH_LENGTH || whole !== part && containsTailCall(whole)) return null
                val start = part.textRange.startOffset - whole.textRange.startOffset
                return ProbeSpec(
                    siteId = nextSiteId++,
                    kind = ProbeKind.SWITCH,
                    lhsExpr = whole.text.replaceRange(start, start + part.textLength, replacement),
                    mutantCode = mutantCode,
                    diffBitIndex = 0,
                    opStartOffset = whole.textRange.startOffset,
                    opEndOffset = whole.textRange.endOffset,
                    sideEffectFree = sideEffectFree,
                    variant = variant,
                )
            }

            /** `a || b && c` groups differently than `a && b && c`, so parentheses keep the operands of the changed operator. */
            private fun swappedLogic(left: KtExpression, swapped: String, right: KtExpression): String {
                fun operand(e: KtExpression) =
                    if (e is KtBinaryExpression && (e.operationToken == KtTokens.ANDAND || e.operationToken == KtTokens.OROR)) "(${e.text})" else e.text
                return "(${operand(left)} $swapped ${operand(right)})"
            }

            /** `&&` / `||` whose operands cannot move into lambdas because of smart casts, `suspend` calls, or jumps. */
            private fun emitInPlaceLogic(expression: KtBinaryExpression, left: KtExpression, right: KtExpression, isAnd: Boolean) {
                val opRef = expression.operationReference
                val swapped = if (isAnd) "||" else "&&"
                // Without the check in `x != null && x.isAdult()`, the call may select a `fun User?.isAdult()` of another file or
                // library, even if `User` has a member of that name. Only the compiler can tell, so no mutant is left out here.
                val leftIsFree = !smartCastsAreUsedAfter(left)
                val rightIsFree = !smartCastsAreUsedAfter(right)
                val mut = "${left.text} $swapped ${right.text}"
                val replacement = swappedLogic(left, swapped, right)
                val swapSpec = if (leftIsFree && rightIsFree) switchSpec(expression, expression, replacement, if (isAnd) "and" else "or") else null
                emit(expression, "logical-operator", expression.text, mut, replacement, swapSpec, locationElement = opRef, mutantTag = "logic:$swapped")
                val siteId = if (allowProbes && (leftIsFree || rightIsFree)) nextSiteId++ else -1
                fun dropSpec(code: String, bit: Int, dropped: KtExpression) = ProbeSpec(
                    siteId = siteId,
                    kind = ProbeKind.LOGICAL_IN_PLACE,
                    lhsExpr = left.text,
                    rhsExpr = right.text,
                    opToken = if (isAnd) "&&" else "||",
                    mutantCode = code,
                    diffBitIndex = bit,
                    opStartOffset = opRef.textRange.startOffset,
                    opEndOffset = opRef.textRange.endOffset,
                    sideEffectFree = isPureSideEffectFree(dropped),
                    variant = if (leftIsFree && rightIsFree) "both" else if (leftIsFree) "lhs" else "rhs",
                )
                val rightSpec = if (siteId >= 0 && rightIsFree) dropSpec("drop:rhs", 1, right) else null
                emit(expression, "logical-operand", expression.text, left.text, "(${left.text})", rightSpec, locationElement = right, mutantTag = "logic:lhs")
                val leftSpec = if (siteId >= 0 && leftIsFree) dropSpec("drop:lhs", 0, left) else null
                emit(expression, "logical-operand", expression.text, right.text, "(${right.text})", leftSpec, locationElement = if (left is KtBinaryExpression) opRef else left, mutantTag = "logic:rhs")
            }

            /** Early `return` / `throw` at the end of an `if` without `else` that is followed by more code. */
            private fun emitGuardOutcome(expression: KtIfExpression) {
                val block = expression.parent as? KtBlockExpression ?: return
                val condition = expression.condition ?: return
                if (expression.elseKeyword != null) return
                val then = expression.then
                val exit = (if (then is KtBlockExpression) then.statements.lastOrNull() else then) ?: return
                if (exit !is KtReturnExpression && exit !is KtThrowExpression) return
                val isLast = block.statements.lastOrNull() === expression
                if (isLast && exit is KtReturnExpression) return
                val spec = if (allowProbes && !smartCastsAreUsedAfter(condition, expression.textRange.endOffset)) {
                    ProbeSpec(siteId = nextSiteId++, kind = ProbeKind.GUARD, lhsExpr = exit.text, mutantCode = SWITCH_CODE)
                } else null
                emit(exit, "guard-outcome", exit.text.take(80), "Unit", "Unit", spec, mutantTag = "guard:skip")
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
                val isNullCheck = unwrapParens(right).text == "null" || unwrapParens(left).text == "null"
                val rhsLong = parseLongLiteral(right)
                val rhsDouble = if (rhsLong == null) parseDoubleLiteral(right) else null
                val lhsIntType = inferProvableIntOrLongType(left, expression)
                val rhsIntType = inferProvableIntOrLongType(right, expression)
                val isVarRhs = rhsLong == null &&
                    rhsDouble == null &&
                    !isNullCheck &&
                    isSimpleNumericVar(right) &&
                    lhsIntType != null &&
                    lhsIntType == rhsIntType
                val constraintTag = inferConstraintTag(left)
                val constraint = DomainConstraint.fromTag(constraintTag)

                val isNullableLhs = isDeclaredNullableRef(left, expression) || isLikelyNullableExpr(left)
                val isNullableRhs = isDeclaredNullableRef(right, expression) || isLikelyNullableExpr(right)
                val isNullableSmartCastEq = !compOp.isOrdered &&
                    isInsideConditionalGuard(expression) &&
                    (isNullableLhs || isNullableRhs)
                val canGenericEqProbe = !compOp.isOrdered &&
                    !isNullableSmartCastEq &&
                    !containsControlFlowJump(left) &&
                    !containsControlFlowJump(right) &&
                    !containsSmartCastGuard(left) &&
                    !containsSmartCastGuard(right)
                val isNullableNumericEq = !compOp.isOrdered && (isNullableLhs || isNullableRhs)
                val probeKind = when {
                    // The check stays as it is inside the probe, so only code that relies on its smart cast rules a probe out.
                    isNullCheck -> ProbeKind.GENERIC_COMPARISON.takeIf { !compOp.isOrdered && !smartCastsAreUsedAfter(expression) }
                    rhsLong != null && !isNullableNumericEq -> ProbeKind.INT_CONST_COMPARISON
                    rhsDouble != null && !isNullableNumericEq -> ProbeKind.FLOAT_CONST_COMPARISON
                    compOp.isOrdered && isVarRhs && !isNullableLhs && !isNullableRhs -> ProbeKind.INT_VAR_COMPARISON
                    canGenericEqProbe -> ProbeKind.GENERIC_COMPARISON
                    !compOp.isOrdered && !containsControlFlowJump(left) && !containsControlFlowJump(right) &&
                        !smartCastsAreUsedAfter(expression) -> ProbeKind.GENERIC_COMPARISON
                    compOp.isOrdered && !smartCastsAreUsedAfter(expression) -> ProbeKind.GENERIC_ORDER
                    else -> null
                }
                val siteId = if (allowProbes && probeKind != null) nextSiteId++ else -1

                fun makeProbe(mutantCode: String): ProbeSpec? {
                    if (!allowProbes || probeKind == null || siteId < 0) return null
                    // GENERIC_COMPARISON (eqBool) only supports op:== / op:!=, never threshold/margin mutations
                    if (probeKind == ProbeKind.GENERIC_COMPARISON && !mutantCode.startsWith("op:")) return null
                    // `==` does not compile for every pair of types that can be ordered.
                    if (probeKind == ProbeKind.GENERIC_ORDER && mutantCode in setOf("op:==", "op:!=")) {
                        return switchSpec(expression, expression.operationReference, mutantCode.removePrefix("op:"))
                    }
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
                    val likelyEq = detectComparisonLikelyEquivalent(expression, compOp, left, right)
                    emit(
                        expression,
                        "comparison-boundary",
                        exprText,
                        mut,
                        mut,
                        makeProbe("op:${swapped.symbol}"),
                        mutantTag = "op:${swapped.symbol}",
                        likelyEquivalentReason = likelyEq,
                    )
                }

                val negated = compOp.negate()
                val negMut = "$lhsText ${negated.symbol} $rhsText"
                emit(expression, "comparison-negation", exprText, negMut, negMut, makeProbe("op:${negated.symbol}"), mutantTag = "op:${negated.symbol}")

                if (allowSynthesis && rhsLong != null) {
                    val isLongSuffix = rhsText.endsWith("L") || rhsText.endsWith("l")
                    val suffix = if (isLongSuffix) "L" else ""
                    val adjacent = ComparisonAnalysis.synthesizeAdjacentThresholds(compOp, rhsLong, constraint)
                    if (constraint != DomainConstraint.Unconstrained) {
                        val unconstrainedAdj = ComparisonAnalysis.synthesizeAdjacentThresholds(compOp, rhsLong, DomainConstraint.Unconstrained)
                        for (dropped in unconstrainedAdj) {
                            if (dropped !in adjacent) {
                                val mut = "$lhsText ${compOp.symbol} $dropped$suffix"
                                recordAutoSuppressed(
                                    element = expression,
                                    rule = "integer-threshold",
                                    mutation = mut,
                                    mutantTag = "thresh:$dropped",
                                    reason = "unreachable threshold under $constraintTag constraint",
                                )
                            }
                        }
                    }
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
                            emit(expression, "comparison-operator", exprText, mut, mut, makeProbe("op:${other.symbol}"), mutantTag = "op:${other.symbol}")
                        }
                    }
                }
            }

            override fun visitPrefixExpression(expression: KtPrefixExpression) {
                super.visitPrefixExpression(expression)
                if (!isBroad) return
                val base = expression.baseExpression ?: return
                if (!isFull && (expression.operationToken != KtTokens.EXCL || isComparison(base))) return
                when (expression.operationToken) {
                    KtTokens.EXCL -> {
                        // The probe takes the operand as a Boolean, so the compiler rejects it if `!` calls a `not` of the project.
                        val declaredType = (unwrapParens(base) as? KtNameReferenceExpression)?.let { resolveNameBinding(it, it.getReferencedName())?.type }
                        val probeable = allowProbes && !smartCastsAreUsedAfter(base) && declaredType?.removeSuffix("?") in setOf(null, "Boolean")
                        val spec = if (probeable) {
                            ProbeSpec(
                                siteId = nextSiteId++,
                                kind = ProbeKind.UNARY_NOT,
                                lhsExpr = base.text,
                                mutantCode = "unary:not",
                                opStartOffset = expression.textRange.startOffset,
                                opEndOffset = base.textRange.startOffset,
                            )
                        } else null
                        emit(expression, "remove-not", expression.text, "(${base.text})", "(${base.text})", spec)
                    }
                    KtTokens.MINUS -> {
                        if (base !is KtConstantExpression) {
                            val isIntOrLong = inferPrimitiveNumericType(base) in setOf("Int", "Long")
                            val spec = if (allowProbes && isIntOrLong) {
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
                if (isBroad) emitGuardOutcome(expression)
                if (!isFull) return
                val cond = expression.condition ?: return
                // Targeted probe for `if (cond)` whenever it cannot break smart casts (`is` or `!= null`)
                val probeableCond = allowProbes &&
                    cond !is KtIsExpression &&
                    !containsControlFlowJump(cond) &&
                    !containsSmartCastGuard(cond) &&
                    fitsInLambda(cond)
                val siteId = if (probeableCond) nextSiteId++ else -1
                val condPure = isPureSideEffectFree(cond)
                fun condSpec(code: String) = if (probeableCond) {
                    ProbeSpec(
                        siteId = siteId,
                        kind = ProbeKind.CONDITION,
                        lhsExpr = cond.text,
                        mutantCode = code,
                        sideEffectFree = condPure,
                    )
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

            override fun visitTryExpression(expression: KtTryExpression) {
                super.visitTryExpression(expression)
                if (!isBroad) return
                val keepsType = hasFixedType(expression)
                for (clause in expression.catchClauses) {
                    val body = clause.catchBody as? KtBlockExpression ?: continue
                    val brace = body.lBrace ?: continue
                    val parameter = clause.catchParameter ?: continue
                    val identifier = parameter.nameIdentifier ?: continue
                    val thrown = (body.statements.lastOrNull() as? KtThrowExpression)?.thrownExpression
                    if (thrown != null && unwrapParens(thrown).text == identifier.text) continue
                    if (identifier.text == "_") {
                        val start = identifier.textRange.startOffset - clause.textRange.startOffset
                        val end = body.textRange.startOffset - clause.textRange.startOffset
                        val header = clause.text.substring(0, start) + "tmtCaught" + clause.text.substring(start + 1, end)
                        emit(clause, "catch-path", clause.text.take(80), "{ throw tmtCaught }", "$header{ throw tmtCaught }", mutantTag = "catch:throw")
                        continue
                    }
                    val name = identifier.text
                    // The probe keeps the value of the block, which may widen the type of the `try`. A rethrow has no value.
                    val spec = if (allowProbes && (keepsType || body.statements.lastOrNull()?.let(::isDiverging) == true)) {
                        val inside = brace.textRange.endOffset
                        ProbeSpec(siteId = nextSiteId++, kind = ProbeKind.CATCH, lhsExpr = name, mutantCode = SWITCH_CODE, opStartOffset = inside, opEndOffset = inside)
                    } else null
                    emit(body, "catch-path", body.text.take(80), "{ throw $name }", "{ throw $name }", spec, locationElement = clause, mutantTag = "catch:throw")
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
                    if (isKotlinContract(stmt)) continue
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
                if (isBroad && !function.hasBlockBody()) function.bodyExpression?.let { emitOptionalEmpty(it, function) }
                if (!isFull) return
                // Single-expression functions: `fun foo(...): ReturnType = expr` (PIT *_RETURNS parity + Targeted probe!)
                if (!function.hasBlockBody() && function.hasBody()) {
                    val bodyExpr = function.bodyExpression ?: return
                    val returnType = function.typeReference?.text?.trim() ?: return
                    val reps = returnReplacementsForType(returnType)
                    val isSuspend = function.hasModifier(KtTokens.SUSPEND_KEYWORD)
                    val probeable = allowProbes &&
                        reps.isNotEmpty() &&
                        isProbeableReturnType(returnType) &&
                        !isSuspend &&
                        !containsControlFlowJump(bodyExpr) &&
                        fitsInLambda(bodyExpr)
                    val siteId = if (probeable) nextSiteId++ else -1
                    val bodyPure = isPureSideEffectFree(bodyExpr)
                    for (rep in reps) {
                        if (bodyExpr.text.trim() != rep) {
                            val spec = if (probeable) {
                                ProbeSpec(
                                    siteId = siteId,
                                    kind = ProbeKind.RETURN_VALUE,
                                    lhsExpr = bodyExpr.text,
                                    mutantCode = "ret:$rep",
                                    diffBitIndex = returnDiffBit(rep),
                                    sideEffectFree = bodyPure,
                                )
                            } else null
                            emit(bodyExpr, "return-value", bodyExpr.text.take(80), rep, rep, spec)
                        }
                    }
                }
            }

            private fun emitOptionalEmpty(returned: KtExpression, function: KtNamedFunction) {
                val type = function.typeReference ?: return
                val empty = when {
                    type.typeElement is KtNullableType -> "null"
                    OPTIONAL_TYPE.containsMatchIn(type.text) -> "java.util.Optional.empty()"
                    else -> return
                }
                val isNull = empty == "null"
                if (if (isNull) unwrapParens(returned).text == "null" else isEmptyOptional(returned)) return
                val spec = switchSpec(
                    returned,
                    returned,
                    empty,
                    variant = if (isNull) "seen" else "",
                    sideEffectFree = isNull && isPureSideEffectFree(returned),
                    mutantCode = if (isNull) "ret:null" else SWITCH_CODE,
                )
                emit(returned, "optional-empty", returned.text.take(80), empty, empty, spec, mutantTag = if (isNull) "ret:null" else "ret:empty")
            }

            /** Swaps a called function for its counterpart, for example `first()` for `last()`. */
            private fun emitCallSwaps(call: KtCallExpression, callee: KtExpression, name: String) {
                val whole = (call.parent as? KtQualifiedExpression)?.takeIf { it.selectorExpression === call } ?: call
                val hasArguments = call.valueArguments.isNotEmpty()

                fun emitSwap(rule: String, alternative: String) {
                    val isComparable = isComparableCall(whole, call, name)
                    val newName = alternative.substringAfterLast('.')
                    // `return@any` leaves the lambda of `any`, so its label changes along with the function.
                    val relabeled = relabelReturns(call, name, newName)
                    val changed = if (relabeled == null) callee else call
                    val replacement = relabeled?.replaceRange(0, callee.textLength, alternative) ?: alternative
                    val spec = if (keepsCallType(whole, call, name, newName)) {
                        switchSpec(whole, changed, replacement, variant = if (isComparable) "compare" else "", sideEffectFree = isComparable)
                    } else null
                    emit(changed, rule, name, newName, replacement, spec, locationElement = callee, mutantTag = newName)
                }
                EXTREME_SWAPS[name]?.forEach { emitSwap("extreme-swap", qualifyLikeImport(it, name, call)) }
                if (hasArguments) QUANTIFIER_SWAPS[name]?.forEach { emitSwap("quantifier-swap", it) }
                val predicate = call.valueArguments.singleOrNull()?.getArgumentExpression()
                if (name != "find" || call.lambdaArguments.isNotEmpty() ||
                    (call.valueArguments.size == 1 && predicate != null && !isStringExpr(predicate))
                ) {
                    SEQUENCE_END_SWAPS[name]?.forEach { emitSwap("sequence-end", it) }
                }
                if (canSwapSortOrder(call, name)) SORT_ORDER_SWAPS[name]?.forEach { emitSwap("sort-order", it) }

                val comparator = call.valueArguments.singleOrNull()?.getArgumentExpression()
                if (name == "sortedWith" && comparator != null && !isSwappableComparator(comparator)) {
                    val mutant = "${whole.text}${if (whole is KtSafeQualifiedExpression) "?." else "."}reversed()"
                    emit(whole, "sort-order", whole.text.take(80), mutant.take(80), mutant, switchSpec(whole, whole, mutant), locationElement = callee, mutantTag = "reversed")
                }
                if (name == "sortWith" && comparator != null && comparator !is KtLambdaExpression && !isSwappableComparator(comparator)) {
                    val mutant = "(${comparator.text}).reversed()"
                    emit(comparator, "sort-order", comparator.text, mutant, mutant, switchSpec(whole, comparator, mutant), mutantTag = "reversed")
                }
                // `runCatching { ... }.getOrNull()` is a `catch` with a fallback.
                if (name in RESULT_FALLBACKS && whole is KtDotQualifiedExpression && isRunCatchingChain(whole.receiverExpression)) {
                    // `getOrThrow()` has the type of the block, which the fallback, at least `null`, may widen.
                    val spec = if (hasFixedType(whole)) switchSpec(whole, call, "getOrThrow()") else null
                    emit(call, "catch-path", call.text.take(80), "getOrThrow()", "getOrThrow()", spec, mutantTag = "catch:throw")
                }
                if (isFull) {
                    METHOD_ALTERNATIVES[name]?.forEach { alt ->
                        val firstArg = call.valueArguments.firstOrNull()?.getArgumentExpression()
                        val isKotlinMathTruncate = name == "truncate" && (
                            (call.parent as? KtDotQualifiedExpression)?.receiverExpression?.text == "kotlin.math" ||
                                ktFile.importDirectives.any { it.importedFqName?.asString() in setOf("kotlin.math.truncate", "kotlin.math.*") }
                            )
                        if (isKotlinMathTruncate && alt == "floor" && firstArg != null && isProvablyNonNegativeExpr(firstArg)) {
                            recordAutoSuppressed(
                                element = callee,
                                rule = "method-alternative",
                                mutation = alt,
                                mutantTag = alt,
                                reason = "truncate(x) == floor(x) for provably non-negative x",
                            )
                        } else {
                            emitSwap("method-alternative", alt)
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
                    val kind = when {
                        integerLiteralType(expression, longVal) == "Long" -> ProbeKind.LITERAL_LONG
                        isArgumentOrDefault(expression) -> ProbeKind.LITERAL_ARGUMENT
                        else -> ProbeKind.LITERAL_INT
                    }
                    if (longVal > Long.MIN_VALUE) {
                        val m = "${longVal - 1L}$suffix"
                        val spec = if (probeableLit && (isLong || fitsSameIntegerTypes(longVal, longVal - 1L))) ProbeSpec(siteId = siteId, kind = kind, lhsExpr = text, mutantCode = "lit:minus1") else null
                        emit(expression, "integer-literal", text, m, m, spec, mutantTag = "lit:minus1")
                    }
                    if (longVal < Long.MAX_VALUE) {
                        val m = "${longVal + 1L}$suffix"
                        val spec = if (probeableLit && (isLong || fitsSameIntegerTypes(longVal, longVal + 1L))) ProbeSpec(siteId = siteId, kind = kind, lhsExpr = text, mutantCode = "lit:plus1") else null
                        emit(expression, "integer-literal", text, m, m, spec, mutantTag = "lit:plus1")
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
                if (!isBroad) return
                val returned = expression.returnedExpression ?: return
                val target = findEnclosingFunction(expression)
                // `return@map x` leaves a lambda, whose result type the PSI does not tell.
                if (target != null && (expression.getLabelName() ?: target.name) == target.name) emitOptionalEmpty(returned, target)
                if (!isFull) return
                // Avoid duplicating android-view-visibility (`View.GONE` -> `0` / `1` is redundant/invalid)
                val retText = returned.text.trim()
                if (retText == "View.VISIBLE" || retText == "View.INVISIBLE" || retText == "View.GONE") return
                val enclosingFn = findEnclosingFunction(expression) ?: return
                val returnType = enclosingFn.typeReference?.text?.trim() ?: return
                val reps = returnReplacementsForType(returnType)
                val isSuspend = enclosingFn.hasModifier(KtTokens.SUSPEND_KEYWORD)
                val probeable = allowProbes &&
                    reps.isNotEmpty() &&
                    isProbeableReturnType(returnType) &&
                    !isSuspend &&
                    !containsControlFlowJump(returned) &&
                    fitsInLambda(returned)
                val siteId = if (probeable) nextSiteId++ else -1
                val retPure = isPureSideEffectFree(returned)
                for (rep in reps) {
                    if (returned.text.trim() != rep) {
                        val spec = if (probeable) {
                            ProbeSpec(
                                siteId = siteId,
                                kind = ProbeKind.RETURN_VALUE,
                                lhsExpr = returned.text,
                                mutantCode = "ret:$rep",
                                diffBitIndex = returnDiffBit(rep),
                                sideEffectFree = retPure,
                            )
                        } else null
                        emit(returned, "return-value", returned.text, rep, rep, spec)
                    }
                }
            }

            override fun visitCallExpression(expression: KtCallExpression) {
                // Contracts have no runtime behavior and must stay the literal first statement of the function.
                if (isKotlinContract(expression)) return
                super.visitCallExpression(expression)
                if (!isBroad) return
                val callee = expression.calleeExpression ?: return
                val name = callee.text
                emitCallSwaps(expression, callee, name)
                if (!isFull) return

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
                    val target = (expression.parent as? KtDotQualifiedExpression)
                        ?.takeIf { it.selectorExpression === expression } ?: expression
                    val block = target.parent as? KtBlockExpression
                    val spec = if (allowProbes && block != null &&
                        (block.statements.lastOrNull() !== target || !isValueReturningBlock(block))
                    ) {
                        ProbeSpec(siteId = nextSiteId++, kind = ProbeKind.SKIP_STATEMENT, lhsExpr = target.text, mutantCode = "skip:stmt")
                    } else null
                    emit(target, "coroutines-cancellation-check", target.text, "Unit", "Unit", spec)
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
                        val value = parseLongLiteral(defaultArg)
                        val replacement = when {
                            name == "getBoolean" && defaultArg.text == "true" -> "false"
                            name == "getBoolean" && defaultArg.text == "false" -> "true"
                            name == "getInt" && value != null && value < Long.MAX_VALUE -> (value + 1).toString()
                            else -> return
                        }
                        // An unrelated getInt overload could expect a narrower integer or a Long.
                        val receiver = (expression.parent as? KtDotQualifiedExpression)
                            ?.takeIf { it.selectorExpression === expression }?.receiverExpression as? KtNameReferenceExpression
                        val sameType = name == "getBoolean" || (
                            value != null && value < Int.MAX_VALUE && inferPrimitiveNumericType(defaultArg) == "Int" &&
                                receiver != null && resolveNameBinding(receiver, receiver.getReferencedName())?.type in
                                setOf("Bundle", "android.os.Bundle")
                            )
                        val spec = if (sameType) switchSpec(defaultArg, defaultArg, replacement) else null
                        emit(defaultArg, "android-bundle-default", defaultArg.text, replacement, replacement, spec)
                    }
                }
            }

            override fun visitDotQualifiedExpression(expression: KtDotQualifiedExpression) {
                super.visitDotQualifiedExpression(expression)
                if (!isFull) return
                val text = expression.text
                // Bitwise .inv() removal
                if (expression.selectorExpression?.text == "inv()") {
                    val receiver = expression.receiverExpression
                    val replacement = "(${receiver.text})"
                    val spec = if (inferPrimitiveNumericType(receiver) in setOf("Int", "Long")) {
                        switchSpec(expression, expression, replacement)
                    } else null
                    emit(expression, "remove-bitwise-not", text, receiver.text, replacement, spec)
                    return
                }
                fun visibility(replacement: String) {
                    emit(expression, "android-view-visibility", text, replacement, replacement, switchSpec(expression, expression, replacement))
                }
                when (text) {
                    "Dispatchers.IO" -> emit(expression, "coroutines-dispatcher", text, "Dispatchers.Default", "Dispatchers.Default")
                    "Dispatchers.Default" -> emit(expression, "coroutines-dispatcher", text, "Dispatchers.IO", "Dispatchers.IO")
                    "Dispatchers.Main" -> emit(expression, "coroutines-dispatcher", text, "Dispatchers.Default", "Dispatchers.Default")
                    "View.VISIBLE" -> {
                        visibility("View.GONE")
                        visibility("View.INVISIBLE")
                    }
                    "View.GONE" -> visibility("View.VISIBLE")
                    "View.INVISIBLE" -> visibility("View.VISIBLE")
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

        return DiscoveryResult(candidates, nextSiteId, autoSuppressed)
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
        returnType.endsWith("?") -> emptyList() // `optional-empty`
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

    /** Positions whose expected type is the type of a parameter. */
    private fun isArgumentOrDefault(expr: KtExpression): Boolean {
        var parent = expr.parent
        while (parent is KtParenthesizedExpression) parent = parent.parent
        return parent is KtValueArgument || parent is KtParameter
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

    /** Library functions whose contract proves something about an argument; `isNotEmpty` and `isNotBlank` have none. */
    private val SMART_CAST_CALLS = setOf(
        "isNullOrEmpty", "isNullOrBlank",
        "checkNotNull", "requireNotNull",
    )

    private val PRIMITIVE_NUM_TYPES = setOf("Int", "Long", "Double", "Float", "Short", "Byte")

    /**
     * Infers `"Int"` or `"Long"` only when provably guaranteed by lexical declarations or literals,
     * so `comparison-margin` (`rhs - 1` / `rhs + 1`) is never generated for mismatched types (`Long` vs `Int`),
     * floating-point (`Int` vs `Double`), narrower types (`Short`/`Byte`), or non-numeric `Comparable` types (`Instant`).
     */
    private fun inferProvableIntOrLongType(expr: KtExpression, context: PsiElement): String? {
        fun intOrLongTypeOfLiteral(expr: KtExpression): String? {
            val value = parseLongLiteral(expr) ?: return null
            val raw = unwrapParens(expr).text.trim()
            return if (raw.endsWith("L") || raw.endsWith("l") || value < Int.MIN_VALUE.toLong() || value > Int.MAX_VALUE.toLong()) {
                "Long"
            } else {
                "Int"
            }
        }

        val u = unwrapParens(expr)
        intOrLongTypeOfLiteral(u)?.let { return it }
        if (u is KtNameReferenceExpression) {
            val name = u.getReferencedName()
            val lexical = resolveLexicalExplicitType(u, name)
            if (lexical != null) {
                return lexical.takeIf { it == "Int" || it == "Long" }
            }
            val ktFile = context.containingFile as? org.jetbrains.kotlin.psi.KtFile ?: return null
            val topProp = ktFile.declarations.filterIsInstance<KtProperty>()
                .firstOrNull { !it.isVar && it.name == name }
            if (topProp != null) {
                return propertyIntOrLongType(topProp)
            }
        }
        if (u is KtDotQualifiedExpression) {
            val receiverName = (u.receiverExpression as? KtNameReferenceExpression)?.getReferencedName() ?: return null
            val propName = (u.selectorExpression as? KtNameReferenceExpression)?.getReferencedName() ?: return null
            val ktFile = context.containingFile as? org.jetbrains.kotlin.psi.KtFile ?: return null
            val obj = ktFile.declarations.filterIsInstance<KtClassOrObject>()
                .firstOrNull { it.name == receiverName } ?: return null
            val prop = obj.declarations.filterIsInstance<KtProperty>()
                .firstOrNull { !it.isVar && it.name == propName }
                ?: obj.companionObjects.firstOrNull()?.declarations?.filterIsInstance<KtProperty>()
                    ?.firstOrNull { !it.isVar && it.name == propName }
            if (prop != null) {
                return propertyIntOrLongType(prop)
            }
        }
        return null
    }

    private fun propertyIntOrLongType(prop: KtProperty): String? {
        val explicit = prop.typeReference?.text?.trim()
        if (explicit != null) return explicit.takeIf { it == "Int" || it == "Long" }
        val init = prop.initializer ?: return null
        val value = parseLongLiteral(init) ?: return null
        val raw = unwrapParens(init).text.trim()
        return if (raw.endsWith("L") || raw.endsWith("l") || value < Int.MIN_VALUE.toLong() || value > Int.MAX_VALUE.toLong()) {
            "Long"
        } else {
            "Int"
        }
    }

    private fun resolveLexicalExplicitType(usage: PsiElement, ident: String): String? {
        if (ident.isBlank()) return null
        val usageOffset = usage.textRange.startOffset
        var cur: PsiElement? = usage.parent
        while (cur != null) {
            when (cur) {
                is KtForExpression -> {
                    if (cur.loopParameter?.name == ident) return cur.loopParameter?.typeReference?.text?.trim() ?: ""
                    if (cur.destructuringDeclaration?.entries?.any { it.name == ident } == true) return ""
                }
                is KtCatchClause -> {
                    if (cur.catchParameter?.name == ident) return cur.catchParameter?.typeReference?.text?.trim() ?: ""
                }
                is KtFunctionLiteral -> {
                    val p = cur.valueParameters.firstOrNull { it.name == ident }
                    if (p != null) return p.typeReference?.text?.trim() ?: ""
                    if (cur.valueParameters.isEmpty() && ident == "it") return ""
                }
                is KtLambdaExpression -> {
                    val p = cur.valueParameters.firstOrNull { it.name == ident }
                    if (p != null) return p.typeReference?.text?.trim() ?: ""
                    if (cur.valueParameters.isEmpty() && ident == "it") return ""
                }
                is KtNamedFunction -> {
                    val p = cur.valueParameters.firstOrNull { it.name == ident }
                    if (p != null) return p.typeReference?.text?.trim() ?: ""
                    return null
                }
                is KtBlockExpression -> {
                    val priorDecls = cur.statements.filter { it.textRange.endOffset <= usageOffset }
                    for (stmt in priorDecls.asReversed()) {
                        when (stmt) {
                            is KtProperty -> if (stmt.name == ident) {
                                val explicit = stmt.typeReference?.text?.trim()
                                if (explicit != null) return explicit
                                val init = stmt.initializer
                                if (init != null) {
                                    val value = parseLongLiteral(init)
                                    if (value != null) {
                                        val raw = unwrapParens(init).text.trim()
                                        return if (raw.endsWith("L") || raw.endsWith("l") || value < Int.MIN_VALUE.toLong() || value > Int.MAX_VALUE.toLong()) {
                                            "Long"
                                        } else {
                                            "Int"
                                        }
                                    }
                                }
                                // Shadowed by a local declaration whose type is unknown/non-Int/Long: stop searching outer scopes.
                                return ""
                            }
                            is KtDestructuringDeclaration -> if (stmt.entries.any { it.name == ident }) return ""
                        }
                    }
                }
            }
            cur = cur.parent
        }
        return null
    }

    private fun isDeclaredNullableRef(expr: KtExpression, context: PsiElement): Boolean {
        val u = unwrapParens(expr)
        if (u !is KtNameReferenceExpression) return false
        val t = resolveLexicalExplicitType(u, u.getReferencedName()) ?: return false
        return t.endsWith("?")
    }

    private fun isInsideConditionalGuard(expr: PsiElement): Boolean {
        var cur: PsiElement? = expr.parent
        while (cur != null) {
            when (cur) {
                is KtIfExpression -> if (cur.condition?.let { isAncestorOrSelf(it, expr) } == true) return true
                is KtWhileExpression -> if (cur.condition?.let { isAncestorOrSelf(it, expr) } == true) return true
                is KtWhenEntry -> return true
                is KtBinaryExpression -> if (cur.operationToken == KtTokens.ANDAND || cur.operationToken == KtTokens.OROR) return true
                is KtBlockExpression, is KtNamedFunction -> return false
            }
            cur = cur.parent
        }
        return false
    }

    private fun isAncestorOrSelf(ancestor: PsiElement, node: PsiElement): Boolean {
        var cur: PsiElement? = node
        while (cur != null) {
            if (cur === ancestor) return true
            cur = cur.parent
        }
        return false
    }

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

    private const val KOTLIN_CONTRACT_FQN = "kotlin.contracts.contract"

    /**
     * True for `contract { ... }` from `kotlin.contracts`, which is only legal as the first statement of a body.
     * `kotlin.contracts` is not imported by default, so an unqualified call needs an import, possibly under an alias.
     */
    private fun isKotlinContract(expr: KtExpression): Boolean {
        val qualified = (expr as? KtDotQualifiedExpression) ?: (expr.parent as? KtDotQualifiedExpression)
        if (qualified != null && qualified.receiverExpression.text != "kotlin.contracts") return false
        val call = (qualified?.selectorExpression ?: expr) as? KtCallExpression ?: return false
        if (call.valueArgumentList != null || call.lambdaArguments.size != 1) return false
        val name = (call.calleeExpression as? KtNameReferenceExpression)?.getReferencedName() ?: return false
        if (qualified != null) return name == "contract"
        val body = call.parent as? KtBlockExpression ?: return false
        if (body.parent !is KtDeclarationWithBody || body.statements.firstOrNull() !== call) return false
        val file = call.containingKtFile
        return importsKotlinContractAs(name, file) && !declaresCallable(name, file)
    }

    private fun importsKotlinContractAs(name: String, file: KtFile): Boolean {
        // An explicit import (`importedName` is its alias, if any) hides a star import.
        val explicit = file.importDirectives.filter { it.importPath?.importedName?.asString()?.removeSurrounding("`") == name }
        if (explicit.isNotEmpty()) return explicit.any { it.importedFqName?.asString() == KOTLIN_CONTRACT_FQN }
        return name == "contract" && file.importDirectives.any { it.importPath?.pathStr == "kotlin.contracts.*" }
    }

    /**
     * True when [file] declares a function, property, variable, or parameter called [name] at any level. Members, also
     * inherited ones, and local declarations hide imports, and a value of a function type can be called like a function.
     * Without resolution an unrelated declaration counts too, which only keeps an extra mutant.
     */
    private fun declaresCallable(name: String, file: KtFile): Boolean =
        file.anyDescendantOfType<KtCallableDeclaration> { it.name == name }

    private fun isIntOrLongBitwise(op: String, left: KtExpression, right: KtExpression): Boolean {
        val leftType = inferPrimitiveNumericType(left)
        if (leftType != "Int" && leftType != "Long") return false
        // The members of Int and Long fix the operand type, so an unresolved right operand still matches.
        val rightType = inferPrimitiveNumericType(right) ?: return true
        if (op == "shl" || op == "shr" || op == "ushr") return rightType == "Int"
        // An unsuffixed literal takes the type of the left operand: `longFlags and 0xFF`.
        return leftType == rightType || (leftType == "Long" && rightType == "Int" && parseLongLiteral(right) != null)
    }

    /** `Int` or `Long` operands of one runtime overload; unsuffixed literals adapt to the `Long` operands around them. */
    private fun isUniformIntOrLong(vararg operands: KtExpression): Boolean {
        val types = operands.map { inferPrimitiveNumericType(it) }
        return when {
            types.any { it != "Int" && it != "Long" } -> false
            "Long" !in types -> true
            else -> operands.zip(types).all { (operand, type) -> type == "Long" || parseLongLiteral(operand) != null }
        }
    }

    /** A local, member, or top-level `var` declared in this file whose type is proven to be numeric. */
    private fun isReassignableNumericVar(expr: KtExpression): Boolean {
        if (expr !is KtNameReferenceExpression) return false
        val property = resolveNameBinding(expr, expr.getReferencedName())?.property ?: return false
        return property.isVar && !property.hasDelegate() &&
            inferPrimitiveNumericType(expr) in setOf("Int", "Long", "Double", "Float")
    }

    private val COLLECTION_TYPE_NAMES = setOf(
        "List", "MutableList", "ArrayList", "Set", "MutableSet", "HashSet", "LinkedHashSet", "Collection",
        "MutableCollection", "Map", "MutableMap", "HashMap", "LinkedHashMap", "ArrayDeque", "Array",
        "BooleanArray", "ByteArray", "ShortArray", "IntArray", "LongArray", "FloatArray", "DoubleArray", "CharArray",
        "String", "CharSequence", "StringBuilder",
    )

    /**
     * Returns the primitive numeric type of [expr] only when declarations in the same file prove it, else null.
     * Probes that depend on a runtime overload use this, because one type mismatch fails the whole file.
     */
    private fun inferPrimitiveNumericType(expr: KtExpression, depth: Int = 0): String? {
        if (depth > 8) return null
        val u = unwrapParens(expr)
        parseLongLiteral(u)?.let { return integerLiteralType(u, it) }
        return when (u) {
            is KtConstantExpression -> parseDoubleLiteral(u)?.let { if (u.text.endsWith('f', ignoreCase = true)) "Float" else "Double" }
            is KtPrefixExpression -> when (u.operationToken) {
                KtTokens.MINUS, KtTokens.PLUS ->
                    u.baseExpression?.let { inferPrimitiveNumericType(it, depth + 1) }?.let { promoteNumeric(it, "Int") }
                else -> null
            }
            is KtBinaryExpression -> {
                val left = u.left?.let { inferPrimitiveNumericType(it, depth + 1) } ?: return null
                val right = u.right?.let { inferPrimitiveNumericType(it, depth + 1) } ?: return null
                when (u.operationReference.getReferencedName()) {
                    "+", "-", "*", "/", "%" -> promoteNumeric(left, right)
                    "and", "or", "xor", "shl", "shr", "ushr" -> left.takeIf { it == "Int" || it == "Long" }
                    else -> null
                }
            }
            is KtNameReferenceExpression -> {
                val binding = resolveNameBinding(u, u.getReferencedName()) ?: return null
                when {
                    binding.type != null -> binding.type.takeIf { it in PRIMITIVE_NUM_TYPES }
                    binding.initializer != null -> inferPrimitiveNumericType(binding.initializer, depth + 1)
                    binding.iterated != null -> inferIterationElementType(binding.iterated, depth + 1)
                    else -> null
                }
            }
            is KtDotQualifiedExpression -> {
                val selector = u.selectorExpression
                if (selector is KtCallExpression) {
                    when (selector.calleeExpression?.text) {
                        "toInt", "hashCode" -> "Int"
                        "toLong" -> "Long"
                        "toFloat" -> "Float"
                        "toDouble" -> "Double"
                        "inv" -> inferPrimitiveNumericType(u.receiverExpression, depth + 1)?.takeIf { it == "Int" || it == "Long" }
                        "count" -> "Int".takeIf { isBuiltinCollection(u.receiverExpression) }
                        else -> null
                    }
                } else {
                    "Int".takeIf { selector?.text in setOf("size", "length", "lastIndex") && isBuiltinCollection(u.receiverExpression) }
                }
            }
            else -> null
        }
    }

    private fun integerLiteralType(literal: KtExpression, value: Long): String =
        if (literal.text.endsWith('L', ignoreCase = true) || value !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) "Long" else "Int"

    /**
     * Whether unsuffixed literals [a] and [b] fit the same integer types. If not, replacing one by the other can stop
     * compiling (`f(128)` for a `Byte`), select another overload, or change an inferred type. A probe, which keeps the
     * type of the original, cannot reproduce that.
     */
    private fun fitsSameIntegerTypes(a: Long, b: Long): Boolean =
        listOf(Byte.MIN_VALUE..Byte.MAX_VALUE, Short.MIN_VALUE..Short.MAX_VALUE, Int.MIN_VALUE..Int.MAX_VALUE).all { (a in it) == (b in it) }

    /** Result type of a Kotlin arithmetic operator; `Byte` and `Short` operands always widen to `Int`. */
    private fun promoteNumeric(a: String, b: String): String =
        listOf("Double", "Float", "Long").firstOrNull { it == a || it == b } ?: "Int"

    private fun inferIterationElementType(iterated: KtExpression, depth: Int): String? {
        val u = unwrapParens(iterated)
        if (u is KtDotQualifiedExpression) return "Int".takeIf { u.selectorExpression?.text == "indices" }
        if (u !is KtBinaryExpression) return null
        val left = u.left ?: return null
        val right = u.right ?: return null
        return when (u.operationReference.getReferencedName()) {
            "step" -> inferIterationElementType(left, depth + 1)
            "..", "..<", "until", "downTo" -> {
                val types = setOf(inferPrimitiveNumericType(left, depth + 1), inferPrimitiveNumericType(right, depth + 1))
                when {
                    types.any { it == null || it == "Double" || it == "Float" } -> null
                    "Long" in types -> "Long"
                    else -> "Int"
                }
            }
            else -> null
        }
    }

    private fun isBuiltinCollection(receiver: KtExpression): Boolean {
        val u = unwrapParens(receiver)
        if (u is KtStringTemplateExpression) return true
        if (u !is KtNameReferenceExpression) return false
        val binding = resolveNameBinding(u, u.getReferencedName()) ?: return false
        if (binding.type != null) return binding.type.substringBefore('<').trim() in COLLECTION_TYPE_NAMES
        return binding.initializer is KtStringTemplateExpression
    }

    /**
     * What the declaration of a name says about its type: the explicit [type], or else the [initializer] or the
     * expression [iterated] by a `for` loop. All are null when the declaration does not tell.
     */
    private class NameBinding(
        val type: String? = null,
        val initializer: KtExpression? = null,
        val iterated: KtExpression? = null,
        val property: KtProperty? = null,
    )

    private fun bindingOf(property: KtProperty): NameBinding = NameBinding(
        type = property.typeReference?.text?.trim(),
        initializer = property.initializer,
        property = property,
    )

    /** Finds the declaration that [name] refers to at [usage]; null when it cannot be determined from this file. */
    private fun resolveNameBinding(usage: PsiElement, name: String): NameBinding? {
        val usageOffset = usage.textRange.startOffset
        // Members of an implicit receiver (`with(x) { ... }`, extension functions) hide class and top-level names.
        var mayHaveImplicitReceiver = false
        var cur: PsiElement? = usage.parent
        while (cur != null) {
            when (cur) {
                is KtForExpression -> if (cur.loopRange?.let { isAncestorOrSelf(it, usage) } != true) {
                    val parameter = cur.loopParameter
                    if (parameter?.name == name) return NameBinding(type = parameter.typeReference?.text?.trim(), iterated = cur.loopRange)
                    if (cur.destructuringDeclaration?.entries?.any { it.name == name } == true) return NameBinding()
                }
                is KtCatchClause -> if (cur.catchParameter?.name == name) return NameBinding(type = cur.catchParameter?.typeReference?.text?.trim())
                is KtWhenExpression -> cur.subjectVariable?.let { if (it.name == name && !isAncestorOrSelf(it, usage)) return bindingOf(it) }
                is KtBlockExpression -> for (stmt in cur.statements.asReversed()) {
                    if (stmt.textRange.endOffset > usageOffset) continue
                    if (stmt is KtProperty && stmt.name == name) return bindingOf(stmt)
                    if (stmt is KtDestructuringDeclaration && stmt.entries.any { it.name == name }) return NameBinding()
                }
                is KtDeclarationWithBody -> {
                    for (parameter in cur.valueParameters) {
                        if (parameter.name == name) return NameBinding(type = parameter.typeReference?.text?.trim())
                        if (parameter.destructuringDeclaration?.entries?.any { it.name == name } == true) return NameBinding()
                    }
                    if (cur is KtFunctionLiteral) {
                        if (name == "it" && !cur.hasParameterSpecification()) return NameBinding()
                        mayHaveImplicitReceiver = true
                    }
                    if (cur is KtNamedFunction && cur.receiverTypeReference != null) mayHaveImplicitReceiver = true
                    if (cur is KtPropertyAccessor && cur.property.receiverTypeReference != null) mayHaveImplicitReceiver = true
                }
                is KtClassOrObject -> {
                    if (mayHaveImplicitReceiver) return null
                    cur.primaryConstructorParameters.firstOrNull { it.name == name }
                        ?.let { return NameBinding(type = it.typeReference?.text?.trim()) }
                    (cur.declarations + cur.companionObjects.flatMap { it.declarations })
                        .filterIsInstance<KtProperty>()
                        .firstOrNull { it.name == name }
                        ?.let { return bindingOf(it) }
                    // The name may be inherited or belong to an outer class: only look further from plain top-level classes.
                    if (cur.superTypeListEntries.isNotEmpty() || cur.parent !is KtFile) return null
                }
                is KtFile -> return if (mayHaveImplicitReceiver) {
                    null
                } else {
                    cur.declarations.filterIsInstance<KtProperty>().firstOrNull { it.name == name }?.let(::bindingOf)
                }
            }
            cur = cur.parent
        }
        return null
    }

    private fun collectNamedFunctions(ktFile: KtFile): Map<String, List<KtNamedFunction>> {
        val functions = mutableListOf<KtNamedFunction>()
        ktFile.accept(object : KtTreeVisitorVoid() {
            override fun visitNamedFunction(function: KtNamedFunction) {
                super.visitNamedFunction(function)
                functions.add(function)
            }
        })
        return functions.groupBy { it.name.orEmpty() }
    }

    private val SUSPEND_LAMBDA_CALLS = setOf(
        "launch", "async", "runBlocking", "runTest", "withContext", "coroutineScope", "supervisorScope",
        "withTimeout", "withTimeoutOrNull", "flow", "channelFlow", "callbackFlow", "produce", "actor",
        "collect", "collectLatest", "collectIndexed", "sequence", "iterator", "suspend",
    )

    private val KNOWN_SUSPEND_CALLS = setOf(
        "await", "awaitAll", "awaitCancellation", "delay", "join", "joinAll", "cancelAndJoin", "yield", "yieldAll",
        "withContext", "withTimeout", "withTimeoutOrNull", "withLock", "withPermit", "coroutineScope", "supervisorScope",
        "suspendCoroutine", "suspendCancellableCoroutine", "receive", "send", "emit", "emitAll", "collect",
        "currentCoroutineContext",
    )

    private val KNOWN_REGULAR_CALLS = setOf(
        "isEmpty", "isNotEmpty", "isBlank", "isNotBlank", "isNullOrEmpty", "isNullOrBlank", "startsWith", "endsWith",
        "toString", "hashCode", "toInt", "toLong", "toFloat", "toDouble", "lowercase", "uppercase", "trim",
        "listOf", "setOf", "mapOf", "emptyList", "emptySet", "emptyMap", "minOf", "maxOf",
    )

    /**
     * True when moving [expr] into a non-inline lambda may not compile: it uses a lambda parameter of an enclosing
     * `inline` function, or it may call a `suspend` function or read the `suspend` property `coroutineContext`. Calls
     * in a suspending context count as suspending unless they are known not to be, because their declarations may live
     * in other files.
     */
    private fun containsLambdaUnsafeCall(expr: KtExpression, functionsByName: Map<String, List<KtNamedFunction>>): Boolean {
        val inlineParameters = generateSequence(expr.parent) { it.parent }
            .filterIsInstance<KtNamedFunction>()
            .filter { it.hasModifier(KtTokens.INLINE_KEYWORD) }
            .flatMap { it.valueParameters }
            .filter { !it.hasModifier(KtTokens.NOINLINE_KEYWORD) && !it.hasModifier(KtTokens.CROSSINLINE_KEYWORD) }
            .associateBy { it.name }
        val inSuspendContext = isInSuspendContext(expr, functionsByName)

        fun maySuspend(name: String, isUnqualified: Boolean): Boolean {
            val declared = functionsByName[name].orEmpty()
            if (declared.any { it.hasModifier(KtTokens.SUSPEND_KEYWORD) } || name in KNOWN_SUSPEND_CALLS) return true
            if (!inSuspendContext || name in KNOWN_REGULAR_CALLS || name.firstOrNull()?.isUpperCase() == true) return false
            return !(isUnqualified && declared.isNotEmpty())
        }

        var found = false
        expr.accept(object : KtTreeVisitorVoid() {
            override fun visitSimpleNameExpression(expression: KtSimpleNameExpression) {
                super.visitSimpleNameExpression(expression)
                val name = expression.getReferencedName()
                val parent = expression.parent
                val isCallee = parent is KtCallExpression && parent.calleeExpression === expression
                // A called parameter without a function type is a type alias for one.
                val parameter = inlineParameters[name]
                if (parameter != null && (isCallee || parameter.typeReference?.typeElement is KtFunctionType)) found = true
                val isInfixCall = parent is KtBinaryExpression && parent.operationReference === expression &&
                    expression.getReferencedNameElementType() == KtTokens.IDENTIFIER
                if (isInfixCall && functionsByName[name].orEmpty().any { it.hasModifier(KtTokens.SUSPEND_KEYWORD) }) found = true
                if (name == "coroutineContext" && isSuspendCoroutineContext(expression)) found = true
                if (isCallee && maySuspend(name, isUnqualified = (parent.parent as? KtQualifiedExpression)?.selectorExpression !== parent)) {
                    found = true
                }
            }
        })
        return found
    }

    /** False for `scope.coroutineContext` and for names declared in this file, such as a `CoroutineScope` member. */
    private fun isSuspendCoroutineContext(name: KtSimpleNameExpression): Boolean {
        val qualified = name.parent as? KtQualifiedExpression
        if (qualified != null && qualified.selectorExpression === name) {
            return qualified.receiverExpression.text == "kotlin.coroutines"
        }
        return resolveNameBinding(name, "coroutineContext") == null
    }

    private fun isInSuspendContext(expr: KtExpression, functionsByName: Map<String, List<KtNamedFunction>>): Boolean {
        fun declaresSuspendType(typeText: String?): Boolean = typeText != null && Regex("""\bsuspend\b""").containsMatchIn(typeText)
        var cur: PsiElement? = expr.parent
        while (cur != null) {
            when (cur) {
                is KtNamedFunction -> return cur.hasModifier(KtTokens.SUSPEND_KEYWORD)
                is KtPropertyAccessor, is KtClassOrObject -> return false
                is KtProperty -> if (declaresSuspendType(cur.typeReference?.text)) return true
                is KtCallExpression -> {
                    val callee = cur.calleeExpression?.text
                    if (callee in SUSPEND_LAMBDA_CALLS) return true
                    if (functionsByName[callee].orEmpty().any { f -> f.valueParameters.any { declaresSuspendType(it.typeReference?.text) } }) return true
                }
            }
            cur = cur.parent
        }
        return false
    }

    /**
     * The initializer of the local variable that [name] reads, if a check of the variable also proves what the initializer
     * checks, as in `val ok = s is Circle; if (!ok) return`.
     */
    private fun checkBehind(name: KtSimpleNameExpression): KtExpression? {
        if (name !is KtNameReferenceExpression || (name.parent as? KtQualifiedExpression)?.selectorExpression === name) return null
        val property = resolveNameBinding(name, name.getReferencedName())?.property?.takeIf { it.isLocal } ?: return null
        return property.initializer?.takeIf { initializer ->
            when (val u = unwrapParens(initializer)) {
                is KtIsExpression, is KtSafeQualifiedExpression, is KtNameReferenceExpression -> true
                is KtPrefixExpression -> u.operationToken == KtTokens.EXCL
                is KtBinaryExpression -> u.operationToken in CHECK_TOKENS
                is KtBinaryExpressionWithTypeRHS -> u.operationReference.getReferencedNameElementType() == KtTokens.AS_SAFE
                is KtCallExpression -> u.calleeExpression?.text in SMART_CAST_CALLS
                is KtDotQualifiedExpression -> (u.selectorExpression as? KtCallExpression)?.calleeExpression?.text in SMART_CAST_CALLS
                else -> false
            }
        }
    }

    private val CHECK_TOKENS = setOf(KtTokens.ANDAND, KtTokens.OROR, KtTokens.EQEQ, KtTokens.EXCLEQ, KtTokens.EQEQEQ, KtTokens.EXCLEQEQEQ)

    private fun containsSmartCastGuard(expr: KtExpression): Boolean {
        var found = false
        val followed = mutableSetOf<KtExpression>()
        expr.accept(object : KtTreeVisitorVoid() {
            override fun visitSimpleNameExpression(expression: KtSimpleNameExpression) {
                super.visitSimpleNameExpression(expression)
                checkBehind(expression)?.takeIf(followed::add)?.accept(this)
            }
            override fun visitIsExpression(expression: KtIsExpression) { found = true }
            override fun visitSafeQualifiedExpression(expression: KtSafeQualifiedExpression) { found = true }
            override fun visitBinaryExpression(expression: KtBinaryExpression) {
                super.visitBinaryExpression(expression)
                if (expression.right?.let { unwrapParens(it).text } == "null" ||
                    expression.left?.let { unwrapParens(it).text } == "null"
                ) {
                    found = true
                }
            }
            override fun visitCallExpression(expression: KtCallExpression) {
                super.visitCallExpression(expression)
                if (expression.calleeExpression?.text in SMART_CAST_CALLS) found = true
            }
        })
        return found
    }

    private val OPTIONAL_TYPE = Regex("""^(java\.util\.)?Optional<""")
    private val RESULT_FALLBACKS = setOf("getOrNull", "getOrDefault", "getOrElse")

    private tailrec fun isRunCatchingChain(receiver: KtExpression): Boolean = when (receiver) {
        is KtCallExpression -> receiver.calleeExpression?.text == "runCatching"
        is KtDotQualifiedExpression -> {
            val callee = (receiver.selectorExpression as? KtCallExpression)?.calleeExpression?.text
            // Other members of a Result, such as `getOrThrow`, end the chain.
            if (callee == "runCatching") true
            else if (callee in setOf("map", "mapCatching", "recover", "recoverCatching", "onSuccess", "onFailure")) isRunCatchingChain(receiver.receiverExpression)
            else false
        }
        else -> false
    }

    /** Functions without a receiver whose counterparts have the same result type. */
    private val TOP_LEVEL_SWAPS = setOf(
        "min", "max", "minOf", "maxOf", "compareBy", "compareByDescending", "naturalOrder", "reverseOrder", "floor", "ceil", "truncate",
    )

    /** Packages and objects of the functions in [TOP_LEVEL_SWAPS] and [COLLECTION_FACTORIES]. */
    private val LIBRARY_OWNERS = setOf("kotlin", "kotlin.math", "kotlin.comparisons", "kotlin.collections", "kotlin.sequences", "Math", "java.lang.Math")

    /** Further types of the Kotlin and Java libraries on which every swap keeps the result type. */
    private val ORDERED_TYPE_NAMES = setOf(
        "Iterable", "Sequence", "Deque", "LinkedList", "SortedSet", "NavigableSet", "TreeSet", "SortedMap", "NavigableMap", "TreeMap", "Comparator",
    )

    private val COLLECTION_FACTORIES = setOf(
        "listOf", "listOfNotNull", "mutableListOf", "arrayListOf", "emptyList", "buildList", "setOf", "mutableSetOf", "emptySet", "arrayOf", "intArrayOf",
        "longArrayOf", "doubleArrayOf", "sequenceOf", "compareBy", "compareByDescending", "naturalOrder", "reverseOrder",
    )

    /** Library functions that return another collection, string, or comparator when called on one. */
    private val COLLECTION_STEPS = setOf(
        "sorted", "sortedDescending", "sortedBy", "sortedByDescending", "sortedWith", "reversed", "filter", "filterNot", "filterNotNull", "map", "mapNotNull",
        "take", "drop", "takeLast", "dropLast", "takeWhile", "dropWhile", "distinct", "distinctBy", "toList", "toMutableList", "toSet", "asSequence",
        "trim", "trimStart", "trimEnd", "lowercase", "uppercase", "removePrefix", "removeSuffix", "thenBy", "thenByDescending",
    )

    /**
     * Whether calling [newName] instead of [name] leaves the types around [whole] alone. In a project, `first(): Any` may stand
     * next to `last(): String`, and the common type of both branches of a switch would then select another overload.
     */
    private fun keepsCallType(whole: KtExpression, call: KtCallExpression, name: String, newName: String): Boolean {
        if (hasFixedType(whole)) return true
        // `mapNotNull` makes the element type non-null.
        if (name == "map" || name == "mapNotNull" || isStoredInVariable(whole)) return false
        val file = call.containingKtFile
        val receiver = (whole as? KtQualifiedExpression)?.receiverExpression
            ?: return name in TOP_LEVEL_SWAPS && !isShadowed(name, call, LIBRARY_OWNERS) && !isShadowed(newName, call, LIBRARY_OWNERS)
        if (receiver.text in LIBRARY_OWNERS) return name in TOP_LEVEL_SWAPS && !file.anyDescendantOfType<KtNamedDeclaration> { it.name == receiver.text }
        return hasLibraryType(receiver) && !declaresExtension(setOf(name, newName), file)
    }

    private fun declaresExtension(names: Set<String>, file: KtFile): Boolean =
        file.anyDescendantOfType<KtNamedFunction> { it.name in names && it.receiverTypeReference != null }

    /** Whether declarations in the same file prove that [expr] is a number, string, collection, or comparator of the libraries. */
    private fun hasLibraryType(expr: KtExpression): Boolean {
        if (inferPrimitiveNumericType(expr) != null) return true
        return when (val u = unwrapParens(expr)) {
            is KtStringTemplateExpression -> true
            is KtNameReferenceExpression -> {
                val binding = resolveNameBinding(u, u.getReferencedName()) ?: return false
                val type = binding.type ?: return binding.initializer?.let(::hasLibraryType) == true
                val typeName = type.substringBefore('<').removeSuffix("?").trim()
                (typeName in ORDERED_TYPE_NAMES || typeName in COLLECTION_TYPE_NAMES || typeName in PRIMITIVE_NUM_TYPES) &&
                    !u.containingKtFile.anyDescendantOfType<KtClassOrObject> { it.name == typeName }
            }
            is KtCallExpression -> u.calleeExpression?.text.let { it in COLLECTION_FACTORIES && !isShadowed(it!!, u, LIBRARY_OWNERS) }
            is KtQualifiedExpression -> {
                val step = (u.selectorExpression as? KtCallExpression)?.calleeExpression?.text
                step in COLLECTION_STEPS && hasLibraryType(u.receiverExpression) && !declaresExtension(setOf(step!!), u.containingKtFile)
            }
            else -> false
        }
    }

    /** With several selectors, `compareByDescending` has no counterpart. */
    private fun canSwapSortOrder(call: KtCallExpression, name: String): Boolean =
        name !in setOf("compareBy", "compareByDescending", "thenBy", "thenByDescending") || call.valueArguments.size == 1

    private fun isSwappableComparator(comparator: KtExpression): Boolean {
        val unwrapped = unwrapParens(comparator)
        val call = (unwrapped as? KtCallExpression) ?: (unwrapped as? KtDotQualifiedExpression)?.selectorExpression as? KtCallExpression ?: return false
        val name = call.calleeExpression?.text ?: return false
        return name in SORT_ORDER_SWAPS && canSwapSortOrder(call, name)
    }

    /** `import kotlin.math.max` alone does not make `min` visible. */
    private fun qualifyLikeImport(alternative: String, name: String, call: KtCallExpression): String {
        if ((call.parent as? KtQualifiedExpression)?.selectorExpression === call) return alternative
        val imports = call.containingKtFile.importDirectives.mapNotNull { it.importPath?.pathStr }
        val imported = imports.firstOrNull { it.substringAfterLast('.') == name } ?: return alternative
        val counterpart = "${imported.substringBeforeLast('.')}.$alternative"
        return if (counterpart in imports || "${imported.substringBeforeLast('.')}.*" in imports) alternative else counterpart
    }

    /**
     * A default import of Math can lose to a declaration in another file of the package. Even the first name of a
     * qualified expression can refer to a project object. Require an explicit import and no local or implicit receiver
     * that could shadow it. All other swaps execute the original call alone during tracing.
     */
    private fun isComparableCall(whole: KtExpression, call: KtCallExpression, name: String): Boolean {
        if (name != "min" && name != "max") return false
        val receiver = (whole as? KtDotQualifiedExpression)?.receiverExpression as? KtNameReferenceExpression ?: return false
        if (receiver.text != "Math") return false
        val file = call.containingKtFile
        if (file.importDirectives.none { it.aliasName == null && it.importedFqName?.asString() == "java.lang.Math" }) return false
        if (file.anyDescendantOfType<KtNamedDeclaration> { it.name == "Math" }) return false
        if (generateSequence(call.parent) { it.parent }.any {
                it is KtClassOrObject || it is KtFunctionLiteral || it is KtNamedFunction && it.receiverTypeReference != null
            }) return false
        return call.valueArguments.all { argument ->
            argument.getArgumentExpression()?.let { isPureSideEffectFree(it) && isProvablyBuiltinType(it) } == true
        }
    }

    /**
     * The text of [call] with every `return@oldName` that leaves one of its lambda arguments labeled [newName] instead, or null
     * if no label changes. If a function called [newName] lies in between, the lambda gets a label of its own, which also keeps
     * it from catching a `return@newName` that leaves a function further outside.
     */
    private fun relabelReturns(call: KtCallExpression, oldName: String, newName: String): String? {
        val edits = mutableListOf<Pair<Int, String>>()
        for (lambda in call.valueArguments.mapNotNull { it.getArgumentExpression() as? KtLambdaExpression }) {
            fun labelsBetween(jump: PsiElement): List<String?> = generateSequence(jump.parent) { it.parent }
                .takeWhile { it !== lambda }.filter { it !== lambda.functionLiteral }.mapNotNull(::returnLabelOf).toList()
            val returns = mutableListOf<KtReturnExpression>()
            var leavesNamesake = false
            lambda.accept(object : KtTreeVisitorVoid() {
                override fun visitReturnExpression(expression: KtReturnExpression) {
                    super.visitReturnExpression(expression)
                    if (expression.getLabelName() == oldName && oldName !in labelsBetween(expression)) returns.add(expression)
                    if (expression.getLabelName() == newName && newName !in labelsBetween(expression)) leavesNamesake = true
                }
            })
            val needsOwnLabel = leavesNamesake || returns.any { newName in labelsBetween(it) }
            val label = if (needsOwnLabel) "tmtSwapped" else newName
            if (needsOwnLabel) edits.add(lambda.textRange.startOffset to "$label@")
            returns.mapTo(edits) { it.textRange.startOffset + "return@".length to label }
        }
        if (edits.isEmpty()) return null
        val start = call.textRange.startOffset
        return edits.sortedByDescending { it.first }.fold(call.text) { text, (offset, label) ->
            val replaced = if (label.endsWith('@')) 0 else oldName.length
            text.replaceRange(offset - start, offset - start + replaced, label)
        }
    }

    /** The label under which `return@label` leaves [element], if it is a function or a lambda. */
    private fun returnLabelOf(element: PsiElement): String? = when (element) {
        is KtNamedFunction -> element.name
        is KtFunctionLiteral -> when (val holder = element.parent.parent) {
            is KtLabeledExpression -> holder.getLabelName()
            is KtValueArgument -> {
                val call = generateSequence<PsiElement>(holder) { it.parent }.firstOrNull { it is KtCallExpression }
                (call as? KtCallExpression)?.calleeExpression?.text
            }
            else -> null
        }
        else -> null
    }

    /** `Optional.empty()`, also qualified, with a type argument, or imported on its own. */
    private fun isEmptyOptional(expr: KtExpression): Boolean {
        val unwrapped = unwrapParens(expr)
        val receiver = (unwrapped as? KtDotQualifiedExpression)?.receiverExpression?.text
        val call = ((unwrapped as? KtDotQualifiedExpression)?.selectorExpression ?: unwrapped) as? KtCallExpression ?: return false
        if (call.calleeExpression?.text != "empty" || call.valueArguments.isNotEmpty()) return false
        return if (receiver != null) receiver in setOf("Optional", "java.util.Optional")
        else expr.containingKtFile.importDirectives.any { it.importedFqName?.asString() == "java.util.Optional.empty" }
    }

    /** Whether [expr] calls the `tailrec` function around it. In a tail position that call must stay outside lambdas and arguments. */
    private fun containsTailCall(expr: KtExpression): Boolean {
        val function = findEnclosingFunction(expr)?.takeIf { it.hasModifier(KtTokens.TAILREC_KEYWORD) } ?: return false
        fun isSelfCall(call: KtCallExpression): Boolean = (call.calleeExpression as? KtNameReferenceExpression)?.getReferencedName() == function.name
        return expr is KtCallExpression && isSelfCall(expr) || expr.anyDescendantOfType<KtCallExpression>(::isSelfCall)
    }

    /** Whether both types are the same and have no subtypes, for `T?` on the left and `T` on the right of `?:`. */
    private fun isSameFinalType(left: KtExpression, right: KtExpression): Boolean {
        // Alone, `1` can also be the `Long` that an overload takes; next to an `Int?` it is an `Int`.
        fun adapts(expr: KtExpression) = parseLongLiteral(expr) != null && !unwrapParens(expr).text.endsWith('L', ignoreCase = true)
        if (adapts(left) || adapts(right)) return false
        val fallback = finalTypeOf(right) ?: return false
        return finalTypeOf(left)?.removeSuffix("?") == fallback.removeSuffix("?")
    }

    /** The built-in type of a literal or of a name declared with it, including `?`. */
    private fun finalTypeOf(expr: KtExpression): String? = when (val u = unwrapParens(expr)) {
        is KtStringTemplateExpression -> "String"
        is KtConstantExpression -> when {
            u.text == "true" || u.text == "false" -> "Boolean"
            u.text.startsWith("'") -> "Char"
            else -> inferPrimitiveNumericType(u)
        }
        is KtNameReferenceExpression -> resolveNameBinding(u, u.getReferencedName())?.type?.takeIf { it in BUILTIN_PURE_TYPES }
        else -> null
    }

    /** `val v: Any = x` and `v = x` give `v` a smart cast to the type of `x`, which a probe around `x` may hide. */
    private fun isStoredInVariable(expr: KtExpression): Boolean {
        val parent = generateSequence(expr.parent) { it.parent }.first { it !is KtParenthesizedExpression }
        return parent is KtProperty && parent.typeReference != null || parent is KtBinaryExpression && parent.operationToken == KtTokens.EQ
    }

    /** Whether the code around [expr] prescribes or ignores its type, so that a mutant of another type selects no other overload. */
    private fun hasFixedType(expr: KtExpression): Boolean {
        var child: PsiElement = expr
        while (true) {
            val parent = child.parent
            when (parent) {
                is KtParenthesizedExpression, is KtTryExpression, is KtCatchClause, is KtFinallySection, is KtWhenEntry -> Unit
                is KtContainerNode -> when (val owner = parent.parent) {
                    is KtIfExpression -> if (owner.condition === child) return true
                    is KtWhileExpression -> return true
                    else -> return false
                }
                // Only branches lead here: the condition and the subject have other parents or return above.
                is KtIfExpression -> Unit
                is KtWhenExpression -> if (parent.subjectExpression === child) return false
                is KtBlockExpression -> {
                    if (parent.statements.lastOrNull() !== child) return true
                    if (parent.parent is KtFunctionLiteral) return false
                    if (parent.parent is KtDeclarationWithBody) return true
                }
                is KtReturnExpression -> return parent.getLabelName() == null && hasDeclaredResultType(parent)
                is KtDeclarationWithBody -> return hasDeclaredResultType(child)
                is KtProperty -> return parent.typeReference != null && (!parent.isLocal || parent.typeReference?.text in FINAL_TYPES)
                is KtParameter, is KtStringTemplateEntry, is KtThrowExpression -> return true
                is KtBinaryExpression -> when (parent.operationToken) {
                    KtTokens.ELVIS -> Unit
                    KtTokens.ANDAND, KtTokens.OROR -> return true
                    KtTokens.EQ -> return (parent.left as? KtNameReferenceExpression)?.let { resolveNameBinding(it, it.getReferencedName())?.type } in FINAL_TYPES
                    else -> return false
                }
                else -> return false
            }
            child = parent
        }
    }

    /** Whether the function or accessor that [element] returns from declares its type. */
    private fun hasDeclaredResultType(element: PsiElement): Boolean =
        when (val body = generateSequence(element.parent) { it.parent }.firstOrNull { it is KtDeclarationWithBody && it !is KtFunctionLiteral }) {
            is KtNamedFunction -> body.typeReference != null
            is KtPropertyAccessor -> body.returnTypeReference != null || body.property.typeReference != null
            else -> false
        }

    private fun isComparison(expr: KtExpression): Boolean {
        val binary = unwrapParens(expr) as? KtBinaryExpression ?: return false
        return ComparisonOp.fromSymbol(binary.operationReference.getReferencedName()) != null
    }

    /** Arithmetic on integer literals only, which takes the integer type that its context expects. */
    private fun isLiteralArithmetic(expr: KtExpression): Boolean {
        val unwrapped = unwrapParens(expr)
        if (unwrapped !is KtBinaryExpression || unwrapped.operationToken !in ARITHMETIC_TOKENS) return false
        return listOfNotNull(unwrapped.left, unwrapped.right).all { parseLongLiteral(it) != null || isLiteralArithmetic(it) }
    }

    private val ARITHMETIC_TOKENS = setOf(KtTokens.PLUS, KtTokens.MINUS, KtTokens.MUL, KtTokens.DIV, KtTokens.PERC)

    private val stringMethods = setOf(
        "drop", "dropLast", "take", "takeLast", "substring", "substringBefore", "substringAfter",
        "trim", "trimStart", "trimEnd", "uppercase", "lowercase", "removePrefix", "removeSuffix", "replace",
    )

    private fun isStringExpr(expr: KtExpression): Boolean = when (val u = unwrapParens(expr)) {
        is KtStringTemplateExpression -> true
        is KtBinaryExpression -> u.operationToken == KtTokens.PLUS && u.left?.let { isStringExpr(it) } == true
        is KtDotQualifiedExpression -> (u.selectorExpression as? KtCallExpression)?.calleeExpression?.text in stringMethods &&
            isStringExpr(u.receiverExpression)
        is KtNameReferenceExpression -> resolveNameBinding(u, u.getReferencedName())
            ?.let { it.type == "String" || (it.type == null && it.initializer is KtStringTemplateExpression) } == true
        else -> false
    }

    /** A fallback that is certainly a value, so that the left operand of `?:` gets no smart cast afterwards. */
    private fun isPlainFallback(expr: KtExpression): Boolean = when (val u = unwrapParens(expr)) {
        is KtConstantExpression, is KtStringTemplateExpression, is KtNameReferenceExpression -> true
        is KtCallExpression -> u.calleeExpression?.text in KNOWN_REGULAR_CALLS
        else -> false
    }

    private fun isDiverging(expr: KtExpression): Boolean = when (val u = unwrapParens(expr)) {
        is KtReturnExpression, is KtThrowExpression, is KtBreakExpression, is KtContinueExpression -> true
        is KtCallExpression -> u.calleeExpression?.text.let { it in NOTHING_FUNCTIONS && !isShadowed(it!!, u) }
        is KtDotQualifiedExpression -> u.receiverExpression.text == "kotlin" &&
            (u.selectorExpression as? KtCallExpression)?.calleeExpression?.text in NOTHING_FUNCTIONS
        else -> false
    }

    /** Functions of the package `kotlin` that never return. */
    private val NOTHING_FUNCTIONS = setOf("error", "TODO")

    /**
     * Whether an import or a declaration of this file may hide the function [name] of [owners], by default the package `kotlin`, at
     * [call]. A value called [name] counts only if it can be a function, and a member only if [call] may have its class as a receiver.
     */
    private fun isShadowed(name: String, call: KtCallExpression, owners: Set<String> = setOf("kotlin")): Boolean {
        val file = call.containingKtFile
        val imported = file.importDirectives.filter { it.importPath?.importedName?.asString() == name }
        if (imported.isNotEmpty()) return imported.any { it.importedFqName?.parent()?.asString() !in owners || it.importedFqName?.shortName()?.asString() != name }
        val enclosing = generateSequence(call.parent) { it.parent }.toList()
        val mayHaveOtherReceiver = enclosing.any {
            it is KtFunctionLiteral || it is KtClassOrObject && it.superTypeListEntries.isNotEmpty() ||
                it is KtCallableDeclaration && it.receiverTypeReference != null
        }
        return file.anyDescendantOfType<KtNamedDeclaration> { declaration ->
            val isCallable = when (declaration) {
                is KtNamedFunction -> true
                is KtClassOrObject -> declaration !is KtEnumEntry
                is KtCallableDeclaration -> declaration.typeReference.let {
                    if (it == null) (declaration as? KtProperty)?.initializer is KtLambdaExpression else it.typeElement is KtFunctionType
                }
                else -> false
            }
            val owner = generateSequence(declaration.parent) { it.parent }.firstOrNull { it is KtClassOrObject || it is KtFile }
            declaration.name == name && isCallable && (mayHaveOtherReceiver || owner is KtFile || owner in enclosing ||
                owner is KtObjectDeclaration && owner.isCompanion() && owner.parent.parent in enclosing)
        }
    }

    /** The outermost declaration around [element] that is not a class: where a smart cast can still have an effect. */
    private fun codeScopeOf(element: PsiElement): PsiElement {
        var scope: PsiElement = element
        for (parent in generateSequence(element.parent) { it.parent }) {
            if (parent is KtFile || parent is KtClassOrObject && parent !is KtObjectDeclaration) break
            scope = parent
        }
        return scope
    }

    /** Names that [expr] reads as values, without called functions. */
    private fun valueNames(expr: KtExpression): Set<String> {
        val names = mutableSetOf<String>()
        expr.accept(object : KtTreeVisitorVoid() {
            override fun visitSimpleNameExpression(expression: KtSimpleNameExpression) {
                super.visitSimpleNameExpression(expression)
                if (expression is KtNameReferenceExpression && (expression.parent as? KtCallExpression)?.calleeExpression !== expression) {
                    names.add(expression.getReferencedName())
                }
            }
        })
        return names
    }

    private fun isAnyNameUsedAfter(names: Set<String>, expr: KtExpression, offset: Int = expr.textRange.endOffset): Boolean =
        names.isNotEmpty() && codeScopeOf(expr).anyDescendantOfType<KtNameReferenceExpression> {
            it.textRange.startOffset >= offset && it.getReferencedName() in names
        }

    /**
     * Whether code from [offset] on may rely on what [expr] proves about its operands. A probe hides that from the compiler.
     * Without resolution, every later use of a name from a check counts.
     */
    private fun smartCastsAreUsedAfter(expr: KtExpression, offset: Int = expr.textRange.endOffset): Boolean {
        val names = mutableSetOf<String>()
        var checksThis = false
        val followed = mutableSetOf<KtExpression>()
        expr.accept(object : KtTreeVisitorVoid() {
            private fun addNames(subject: KtExpression?) {
                if (subject == null) return
                if (subject.text.substringBefore('.').substringBefore('@') == "this") checksThis = true
                names.addAll(valueNames(subject))
                // `val t = s; if (t == null) return` says the same about `s`.
                val alias = (unwrapParens(subject) as? KtSimpleNameExpression)?.let(::checkBehind)?.let(::unwrapParens)
                if (alias is KtNameReferenceExpression) addNames(alias)
            }
            override fun visitSimpleNameExpression(expression: KtSimpleNameExpression) {
                super.visitSimpleNameExpression(expression)
                checkBehind(expression)?.takeIf(followed::add)?.accept(this)
            }
            override fun visitBinaryWithTypeRHSExpression(expression: KtBinaryExpressionWithTypeRHS) {
                super.visitBinaryWithTypeRHSExpression(expression)
                if (expression.operationReference.getReferencedNameElementType() == KtTokens.AS_SAFE) addNames(expression.left)
            }
            override fun visitIsExpression(expression: KtIsExpression) {
                super.visitIsExpression(expression)
                addNames(expression.leftHandSide)
            }
            override fun visitSafeQualifiedExpression(expression: KtSafeQualifiedExpression) {
                super.visitSafeQualifiedExpression(expression)
                addNames(expression.receiverExpression)
            }
            override fun visitBinaryExpression(expression: KtBinaryExpression) {
                super.visitBinaryExpression(expression)
                val operands = listOfNotNull(expression.left, expression.right)
                val isEquality = ComparisonOp.fromSymbol(expression.operationReference.getReferencedName())?.isOrdered == false ||
                    expression.operationToken == KtTokens.EQEQEQ || expression.operationToken == KtTokens.EXCLEQEQEQ
                // `x == "a"` also proves that a nullable `x` is not null.
                if (isEquality) operands.filter { operands.any { o -> unwrapParens(o).text == "null" } || isDeclaredNullableRef(it, expression) }.forEach(::addNames)
            }
            override fun visitCallExpression(expression: KtCallExpression) {
                super.visitCallExpression(expression)
                if (expression.calleeExpression?.text !in SMART_CAST_CALLS) return
                addNames((expression.parent as? KtQualifiedExpression)?.takeIf { it.selectorExpression === expression }?.receiverExpression)
                expression.valueArguments.forEach { addNames(it.getArgumentExpression()) }
            }
            override fun visitWhenExpression(expression: KtWhenExpression) {
                super.visitWhenExpression(expression)
                addNames(expression.subjectExpression)
            }
        })
        return checksThis || isAnyNameUsedAfter(names, expr, offset)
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

    private fun isDirectForOrMembershipRange(expr: KtExpression): Boolean {
        var parent: PsiElement? = expr.parent
        while (parent is KtParenthesizedExpression) {
            parent = parent.parent
        }
        if (parent is org.jetbrains.kotlin.psi.KtForExpression && parent.loopRange === expr) {
            return true
        }
        if (parent is KtBinaryExpression &&
            (parent.operationToken == KtTokens.IN_KEYWORD || parent.operationToken == KtTokens.NOT_IN) &&
            parent.right === expr
        ) {
            return true
        }
        return false
    }

    private fun isLikelyNullableExpr(expr: KtExpression): Boolean {
        return when (val u = unwrapParens(expr)) {
            is KtSafeQualifiedExpression -> true
            is org.jetbrains.kotlin.psi.KtArrayAccessExpression -> true
            else -> false
        }
    }

    private fun isPureLocalOrParamRef(ref: KtNameReferenceExpression): Boolean {
        val name = ref.getReferencedName()
        var cur: PsiElement? = ref.parent
        while (cur != null) {
            if (cur is KtBlockExpression) {
                for (stmt in cur.statements) {
                    if (stmt.textRange.startOffset >= ref.textRange.startOffset) break
                    if (stmt is KtProperty && stmt.name == name) {
                        return !stmt.hasDelegate() && stmt.getter == null
                    }
                }
            }
            if (cur is KtNamedFunction) {
                if (cur.valueParameters.any { it.name == name }) return true
                return false
            }
            cur = cur.parent
        }
        return false
    }

    private val BUILTIN_PURE_TYPES = setOf(
        "Boolean", "Byte", "Short", "Int", "Long", "Float", "Double", "Char", "String",
        "Boolean?", "Byte?", "Short?", "Int?", "Long?", "Float?", "Double?", "Char?", "String?",
    )

    /** Types without subtypes, so that a variable declared with one of them never has a narrower smart cast. */
    private val FINAL_TYPES = BUILTIN_PURE_TYPES.filter { !it.endsWith("?") }.toSet()

    private fun isProvablyBuiltinType(expr: KtExpression): Boolean {
        return when (val u = unwrapParens(expr)) {
            is KtConstantExpression -> true
            is KtNameReferenceExpression -> {
                val name = u.getReferencedName()
                var cur: PsiElement? = u.parent
                while (cur != null) {
                    if (cur is KtBlockExpression) {
                        for (stmt in cur.statements) {
                            if (stmt.textRange.startOffset >= u.textRange.startOffset) break
                            if (stmt is KtProperty && stmt.name == name) {
                                if (stmt.hasDelegate() || stmt.getter != null) return false
                                val declared = stmt.typeReference?.text?.trim()
                                if (declared != null) return declared in BUILTIN_PURE_TYPES
                                val init = stmt.initializer
                                return init != null && isProvablyBuiltinType(init)
                            }
                        }
                    }
                    if (cur is KtNamedFunction) {
                        val param = cur.valueParameters.firstOrNull { it.name == name } ?: return false
                        return param.typeReference?.text?.trim() in BUILTIN_PURE_TYPES
                    }
                    cur = cur.parent
                }
                false
            }
            else -> false
        }
    }

    /**
     * Conservatively checks whether [expr] is syntactically pure (no calls, no property getters,
     * no custom operator overloads, no assignments/increments, no throws/jumps) so short-circuit
     * observation pruning never skips side-effecting expressions.
     */
    private fun isPureSideEffectFree(expr: KtExpression): Boolean {
        return when (val u = unwrapParens(expr)) {
            is KtConstantExpression -> true
            // Only function parameters and non-delegated local variables without custom getters are pure.
            is KtNameReferenceExpression -> isPureLocalOrParamRef(u)
            is KtPrefixExpression -> {
                val tok = u.operationToken
                val base = u.baseExpression ?: return false
                when (tok) {
                    KtTokens.EXCL -> isPureSideEffectFree(base) && isProvablyBoolean(base)
                    KtTokens.MINUS, KtTokens.PLUS -> isPureSideEffectFree(base) && inferPrimitiveNumericType(base) != null
                    else -> false
                }
            }
            is KtBinaryExpression -> {
                val tok = u.operationToken
                val l = u.left ?: return false
                val r = u.right ?: return false
                when (tok) {
                    KtTokens.ANDAND, KtTokens.OROR, KtTokens.EQEQEQ, KtTokens.EXCLEQEQEQ ->
                        isPureSideEffectFree(l) && isPureSideEffectFree(r)
                    KtTokens.EQEQ, KtTokens.EXCLEQ ->
                        isPureSideEffectFree(l) && isPureSideEffectFree(r) &&
                            isProvablyBuiltinType(l) && isProvablyBuiltinType(r)
                    KtTokens.LT, KtTokens.LTEQ, KtTokens.GT, KtTokens.GTEQ,
                    KtTokens.PLUS, KtTokens.MINUS, KtTokens.MUL ->
                        isPureSideEffectFree(l) && isPureSideEffectFree(r) &&
                            isProvablyBuiltinType(l) && isProvablyBuiltinType(r) && hasBuiltinOperator(l, tok, r)
                    else -> false
                }
            }
            else -> false
        }
    }

    /** Whether `!` on [expr] is certainly the negation of a `Boolean` and not a `not` of the project. */
    private fun isProvablyBoolean(expr: KtExpression, depth: Int = 0): Boolean = depth < 8 && when (val u = unwrapParens(expr)) {
        is KtConstantExpression -> u.text == "true" || u.text == "false"
        is KtIsExpression -> true
        is KtPrefixExpression -> u.operationToken == KtTokens.EXCL && u.baseExpression?.let { isProvablyBoolean(it, depth + 1) } == true
        is KtBinaryExpression -> u.operationToken in BOOLEAN_OPERATORS
        is KtNameReferenceExpression -> resolveNameBinding(u, u.getReferencedName())
            ?.let { it.type == "Boolean" || it.type == null && it.initializer != null && isProvablyBoolean(it.initializer, depth + 1) } == true
        else -> false
    }

    /** The language fixes the result type of these operators, also of overloaded ones. */
    private val BOOLEAN_OPERATORS = setOf(
        KtTokens.ANDAND, KtTokens.OROR, KtTokens.EQEQ, KtTokens.EXCLEQ, KtTokens.EQEQEQ, KtTokens.EXCLEQEQEQ,
        KtTokens.LT, KtTokens.LTEQ, KtTokens.GT, KtTokens.GTEQ, KtTokens.IN_KEYWORD, KtTokens.NOT_IN,
    )

    /** False if the operator of two built-in types may be an extension of the project, such as `operator fun Int.compareTo(s: String)`. */
    private fun hasBuiltinOperator(left: KtExpression, operator: IElementType, right: KtExpression): Boolean {
        if (inferPrimitiveNumericType(left) != null && inferPrimitiveNumericType(right) != null) return true
        val type = finalTypeOf(left)?.takeIf { !it.endsWith("?") } ?: return false
        return if (operator in ARITHMETIC_TOKENS) type == "String" && operator == KtTokens.PLUS else finalTypeOf(right) == type
    }

    private fun inferConstraintTag(lhs: KtExpression, depth: Int = 0): String? {
        if (depth > 4) return null
        val unwrapped = unwrapParens(lhs)
        if (unwrapped is KtDotQualifiedExpression) {
            val sel = unwrapped.selectorExpression
            val selText = sel?.text
            if (selText == "size" || selText == "length" || selText == "count()") {
                return "non-negative"
            }
            if (sel is KtCallExpression) {
                val callee = sel.calleeExpression?.text
                if (callee == "coerceAtLeast") {
                    val argExpr = sel.valueArguments.firstOrNull()?.getArgumentExpression()
                    if (argExpr != null) {
                        val l = parseLongLiteral(argExpr)
                        val d = if (l == null) parseDoubleLiteral(argExpr) else null
                        if ((l != null && l >= 0L) || (d != null && d >= 0.0)) {
                            return "non-negative"
                        }
                    }
                }
            }
        }
        if (unwrapped is KtCallExpression) {
            val callee = unwrapped.calleeExpression?.text
            if (callee == "maxOf") {
                val hasNonNegConst = unwrapped.valueArguments.any { arg ->
                    val e = arg.getArgumentExpression() ?: return@any false
                    val l = parseLongLiteral(e)
                    val d = if (l == null) parseDoubleLiteral(e) else null
                    (l != null && l >= 0L) || (d != null && d >= 0.0)
                }
                if (hasNonNegConst) return "non-negative"
            }
        }
        if (unwrapped is KtBinaryExpression) {
            val op = unwrapped.operationReference.getReferencedName()
            val leftExpr = unwrapped.left
            val rightExpr = unwrapped.right
            val rhs = rightExpr?.let { parseLongLiteral(it) }
            val lhsConst = leftExpr?.let { parseLongLiteral(it) }
            when (op) {
                "and" -> when {
                    rhs != null -> return "mask:$rhs"
                    lhsConst != null && rightExpr != null && inferProvableIntOrLongType(rightExpr, unwrapped) != null ->
                        return "mask:$lhsConst"
                }
                "shl" -> if (rhs != null && rhs in 1..62) return "shl:$rhs"
                "%" -> if (rhs != null && rhs != 0L) return "mod:$rhs"
                "*" -> {
                    if (leftExpr != null && rightExpr != null) {
                        val lType = inferProvableIntOrLongType(leftExpr, unwrapped)
                        val rType = inferProvableIntOrLongType(rightExpr, unwrapped)
                        // Only apply trailing-zero constraint when both operands are provably built-in Int/Long
                        // (never for Double/Float or custom operator fun times).
                        if (lType != null && rType != null) {
                            val factor = rhs ?: lhsConst
                            if (factor != null && factor != 0L) {
                                val tz = java.lang.Long.numberOfTrailingZeros(factor)
                                val isInt32Product = lType == "Int" && rType == "Int"
                                val maxShift = if (isInt32Product) 31 else 62
                                if (tz in 1..maxShift) {
                                    return if (isInt32Product) "shl:$tz;int32" else "shl:$tz"
                                }
                            }
                        }
                    }
                }
            }
        }
        if (unwrapped is KtNameReferenceExpression) {
            val init = resolveLexicalValInitializer(unwrapped, unwrapped.getReferencedName())
            if (init != null) {
                return inferConstraintTag(init, depth + 1)
            }
        }
        return null
    }

    private fun isProvablyNonNegativeExpr(expr: KtExpression, depth: Int = 0): Boolean {
        if (depth > 4) return false
        val unwrapped = unwrapParens(expr)
        val l = parseLongLiteral(unwrapped)
        if (l != null) return l >= 0L
        val d = parseDoubleLiteral(unwrapped)
        if (d != null) return d >= 0.0
        if (inferConstraintTag(unwrapped, depth) == "non-negative") return true
        if (unwrapped is KtBinaryExpression) {
            val op = unwrapped.operationReference.getReferencedName()
            val left = unwrapped.left ?: return false
            val right = unwrapped.right ?: return false
            if (op == "/" || op == "*" || op == "+") {
                return isProvablyNonNegativeExpr(left, depth + 1) && isProvablyNonNegativeExpr(right, depth + 1)
            }
        }
        if (unwrapped is KtNameReferenceExpression) {
            val init = resolveLexicalValInitializer(unwrapped, unwrapped.getReferencedName())
            if (init != null) return isProvablyNonNegativeExpr(init, depth + 1)
        }
        return false
    }

    /**
     * Resolves an immutable lexical `val` initializer for [ident] visible at [usage],
     * explicitly stopping at shadowing boundaries (`var`, destructuring declarations,
     * `for` loop parameters, `catch` parameters, lambda parameters / implicit `it`,
     * function parameters, and inner block declarations).
     */
    private fun resolveLexicalValInitializer(usage: PsiElement, ident: String): KtExpression? {
        if (ident.isBlank()) return null
        val usageOffset = usage.textRange.startOffset
        var cur: PsiElement? = usage.parent
        while (cur != null) {
            when (cur) {
                is KtForExpression -> {
                    if (cur.loopParameter?.name == ident) return null
                    if (cur.destructuringDeclaration?.entries?.any { it.name == ident } == true) return null
                }
                is KtCatchClause -> {
                    if (cur.catchParameter?.name == ident) return null
                }
                is KtFunctionLiteral -> {
                    val params = cur.valueParameters
                    if (params.any { it.name == ident } || (params.isEmpty() && ident == "it")) return null
                }
                is KtLambdaExpression -> {
                    val params = cur.valueParameters
                    if (params.any { it.name == ident } || (params.isEmpty() && ident == "it")) return null
                }
                is KtNamedFunction -> {
                    if (cur.valueParameters.any { it.name == ident }) return null
                    // Do not cross out of a function into class/file mutable state
                    return null
                }
                is KtBlockExpression -> {
                    // Check all prior declarations (both KtProperty and KtDestructuringDeclaration) in source order
                    val priorDecls = cur.statements.filter { it.textRange.endOffset <= usageOffset }
                    for (stmt in priorDecls.asReversed()) {
                        when (stmt) {
                            is KtProperty -> if (stmt.name == ident) {
                                return if (stmt.isVar) null else stmt.initializer
                            }
                            is KtDestructuringDeclaration -> if (stmt.entries.any { it.name == ident }) {
                                // Destructuring shadows outer bindings with an unknown component value
                                return null
                            }
                        }
                    }
                }
            }
            cur = cur.parent
        }
        return null
    }

    private fun detectComparisonLikelyEquivalent(
        comparison: KtBinaryExpression,
        op: ComparisonOp,
        left: KtExpression,
        right: KtExpression,
    ): String? {
        if (!op.isOrdered) return null
        val lhsNorm = unwrapParens(left).text.trim()
        val rhsNorm = unwrapParens(right).text.trim()

        // Find enclosing KtIfExpression where this comparison IS the condition
        var condRoot: PsiElement = comparison
        while (condRoot.parent is KtParenthesizedExpression) condRoot = condRoot.parent
        val ifExpr = condRoot.parent?.parent as? KtIfExpression
            ?: (condRoot.parent as? KtIfExpression)
            ?: return null
        if (ifExpr.condition?.let { unwrapParens(it) } !== unwrapParens(comparison)) return null

        fun singleBranchExpr(branch: KtExpression?): KtExpression? {
            if (branch == null) return null
            if (branch is KtBlockExpression) {
                return branch.statements.singleOrNull()
            }
            return branch
        }

        fun isZeroExpr(e: KtExpression?): Boolean {
            if (e == null) return false
            val u = unwrapParens(e)
            val l = parseLongLiteral(u)
            if (l != null) return l == 0L
            val d = parseDoubleLiteral(u)
            return d != null && d == 0.0
        }

        fun isDiffExpr(e: KtExpression?, a: String, b: String): Boolean {
            val u = e?.let { unwrapParens(it) } as? KtBinaryExpression ?: return false
            if (u.operationReference.getReferencedName() != "-") return false
            val l = u.left?.let { unwrapParens(it).text.trim() } ?: return false
            val r = u.right?.let { unwrapParens(it).text.trim() } ?: return false
            return (l == a && r == b) || (l == b && r == a)
        }

        val thenExpr = singleBranchExpr(ifExpr.then)
        val elseExpr = singleBranchExpr(ifExpr.`else`)

        // Pattern A: Clamp `if (x <= b) b else x` or `if (x >= b) b else x` or `if (a <= b) 0 else a - b`
        // Exclude floating-point zero clamps (`0.0`/`0.0f`): IEEE-754 `-0.0` compares equal to `0.0`
        // but swapping `<=` to `<` changes the returned sign bit (`+0.0` vs `-0.0`).
        val hasFloatZeroOperand = (parseDoubleLiteral(unwrapParens(left)) == 0.0) ||
            (parseDoubleLiteral(unwrapParens(right)) == 0.0)
        if (thenExpr != null && elseExpr != null) {
            val thenText = unwrapParens(thenExpr).text.trim()
            val elseText = unwrapParens(elseExpr).text.trim()
            if (!hasFloatZeroOperand &&
                ((thenText == rhsNorm && elseText == lhsNorm) || (thenText == lhsNorm && elseText == rhsNorm))
            ) {
                return "clamp boundary: both branches return $rhsNorm when $lhsNorm == $rhsNorm"
            }
            if ((isZeroExpr(thenExpr) && isDiffExpr(elseExpr, lhsNorm, rhsNorm)) ||
                (isZeroExpr(elseExpr) && isDiffExpr(thenExpr, lhsNorm, rhsNorm))
            ) {
                return "zero-difference boundary: both branches evaluate to 0 when $lhsNorm == $rhsNorm"
            }
        }

        // Pattern B: Early-return guard `if (a <= b) return 0; val d = a - b; return d` (without non-zero offset)
        if (elseExpr == null && thenExpr is KtReturnExpression && isZeroExpr(thenExpr.returnedExpression)) {
            val block = ifExpr.parent as? KtBlockExpression ?: return null
            val stmts = block.statements
            val idx = stmts.indexOf(ifExpr)
            if (idx >= 0 && idx + 1 < stmts.size) {
                val tail = stmts.subList(idx + 1, stmts.size)
                val firstNext = tail.first()
                // Direct `return a - b`
                if (firstNext is KtReturnExpression && isDiffExpr(firstNext.returnedExpression, lhsNorm, rhsNorm)) {
                    return "zero-difference guard: subsequent subtraction evaluates to 0 when $lhsNorm == $rhsNorm"
                }
                // `val d = a - b; return d` (immutable val, no intervening statements, no non-zero additive offset)
                if (tail.size == 2 && firstNext is KtProperty && !firstNext.isVar && isDiffExpr(firstNext.initializer, lhsNorm, rhsNorm)) {
                    val varName = firstNext.name
                    val lastRet = tail[1] as? KtReturnExpression
                    val retExpr = lastRet?.returnedExpression?.let { unwrapParens(it) }
                    if (varName != null && retExpr != null) {
                        val retText = retExpr.text.trim()
                        val isPureZeroPreserving = retText == varName ||
                            (retExpr is KtBinaryExpression &&
                                retExpr.operationReference.getReferencedName() == "*" &&
                                (retExpr.left?.text?.trim() == varName || retExpr.right?.text?.trim() == varName))
                        if (isPureZeroPreserving) {
                            return "zero-difference guard: $varName == 0 when $lhsNorm == $rhsNorm"
                        }
                    }
                }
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
