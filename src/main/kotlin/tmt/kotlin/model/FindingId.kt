package tmt.kotlin.model

import java.security.MessageDigest

data class InlineIgnoreSelector(
    val rule: String,
    val mutationFilter: String? = null,
    val column: Int? = null,
    val invalid: Boolean = false,
) {
    fun matches(
        rule: String?,
        mutation: String? = null,
        mutantCode: String? = null,
        column: Int? = null,
    ): Boolean {
        if (invalid) return false
        if (rule != null && this.rule != rule && !isFormerName(this.rule, rule, mutation)) return false
        if (this.column != null && column != null && this.column != column) return false
        if (this.mutationFilter != null) {
            val mf = this.mutationFilter.trim()
            val mutTrim = mutation?.trim()
            if (mutTrim != null && mutTrim == mf) return true
            if (mutantCode != null && mutantCode.isNotEmpty()) {
                val suffix = mutantCode.substringAfter(':', "")
                if (mutantCode == mf || (suffix.isNotEmpty() && suffix == mf)) return true
            }
            if (matchesNaturalAlias(mf, rule, mutTrim, mutantCode)) return true
            return false
        }
        return true
    }

    companion object {
        /** Rules that were split off `method-alternative`. */
        private val FORMER_METHOD_ALTERNATIVES = setOf("extreme-swap", "sort-order", "quantifier-swap", "sequence-end")

        /** Whether [rule] reported this mutation under the name [former] up to version 0.3.9, so that old comments keep working. */
        private fun isFormerName(former: String, rule: String, mutation: String?): Boolean = when (former) {
            "elvis-operator" -> rule == "null-fallback"
            "method-alternative" -> rule in FORMER_METHOD_ALTERNATIVES
            "return-value" -> rule == "optional-empty" && mutation?.trim() == "null"
            else -> false
        }

        private val EQ_NULL_REGEX = Regex("""(?<![=!])==(?!=)\s*null\b""")
        private val NEQ_NULL_REGEX = Regex("""(?<![=!])!=(?!=)\s*null\b""")
        private val STRICT_EQ_NULL_REGEX = Regex("""===\s*null\b""")
        private val STRICT_NEQ_NULL_REGEX = Regex("""!==\s*null\b""")
        private val LOGICAL_OR_REGEX = Regex("""(?<!\|)\|\|(?!\|)""")
        private val LOGICAL_AND_REGEX = Regex("""(?<!&)&&(?!&)""")
        private val RANGE_UNTIL_REGEX = Regex("""\buntil\b""")
        private val RANGE_OPEN_END_REGEX = Regex("""\.\.<""")
        private val RANGE_INCLUSIVE_REGEX = Regex("""\.\.(?![.<])""")

        internal fun matchesNaturalAlias(
            filter: String,
            rule: String?,
            mutation: String?,
            mutantCode: String?,
        ): Boolean {
            val norm = filter.trim()
            val normCollapsed = norm.replace(Regex("""\s+"""), " ")
            val mut = mutation?.trim().orEmpty()
            val code = mutantCode.orEmpty()

            // Math.floor / Math.ceil / Math.round -> floor / ceil / round
            if (norm.startsWith("Math.") && norm.length > 5) {
                val bare = norm.removePrefix("Math.")
                if (mut == bare || code == bare || code.substringAfter(':', "") == bare) return true
            }

            // Null-comparison aliases with operator-boundary regexes (never conflating == with ===)
            when (normCollapsed) {
                "== null", "==null" -> {
                    if (code.startsWith("op:") && code != "op:==") return false
                    return EQ_NULL_REGEX.containsMatchIn(mut)
                }
                "!= null", "!=null" -> {
                    if (code.startsWith("op:") && code != "op:!=") return false
                    return NEQ_NULL_REGEX.containsMatchIn(mut)
                }
                "=== null", "===null" -> {
                    if (code.startsWith("op:") && code != "op:===") return false
                    return STRICT_EQ_NULL_REGEX.containsMatchIn(mut)
                }
                "!== null", "!==null" -> {
                    if (code.startsWith("op:") && code != "op:!==") return false
                    return STRICT_NEQ_NULL_REGEX.containsMatchIn(mut)
                }
            }

            // Logical operator aliases (prefer explicit mutantCode operator tag to avoid matching nested operands)
            if (norm == "||" || norm.equals("or", ignoreCase = true)) {
                if (code == "logic:||") return true
                if (code == "logic:&&") return false
                if ((rule == "logical-operator" || code == "logic:swap") && LOGICAL_OR_REGEX.containsMatchIn(mut)) return true
            }
            if (norm == "&&" || norm.equals("and", ignoreCase = true)) {
                if (code == "logic:&&") return true
                if (code == "logic:||") return false
                if ((rule == "logical-operator" || code == "logic:swap") && LOGICAL_AND_REGEX.containsMatchIn(mut)) return true
            }

            // Elvis / null-safety aliases
            if (norm == "?:" || norm.equals("elvis", ignoreCase = true)) {
                if (rule == "null-fallback" || code == "elvis:rhs") return true
            }
            if (norm == "?." || norm == "!!") {
                if (rule == "safe-call-force" || rule == "remove-non-null-assert") return true
            }

            // Range boundary aliases (prefer explicit mutantCode range tag)
            if (rule == "range-boundary" || code.startsWith("range:")) {
                if (code == "range:.." || code == "range:until" || code == "range:..<") {
                    return code == "range:$norm"
                }
                when (norm) {
                    ".." -> if (RANGE_INCLUSIVE_REGEX.containsMatchIn(mut)) return true
                    "until" -> if (RANGE_UNTIL_REGEX.containsMatchIn(mut)) return true
                    "..<" -> if (RANGE_OPEN_END_REGEX.containsMatchIn(mut)) return true
                }
            }

            // Comparison/arithmetic/bitwise operator suffix aliases when explicit op/arith tag is absent
            if (norm in setOf("<", "<=", ">", ">=", "==", "!=", "+", "-", "*", "/", "%")) {
                if (code.startsWith("op:") || code.startsWith("arith:")) {
                    return code == "op:$norm" || code == "arith:$norm"
                }
                val opRegex = Regex("""(?<![=!<>])${Regex.escape(norm)}(?![=<>])""")
                if (rule != null && (rule.startsWith("comparison-") || rule == "arithmetic-operator") && opRegex.containsMatchIn(mut)) {
                    return true
                }
            }

            return false
        }

        fun parse(raw: String): InlineIgnoreSelector {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return InlineIgnoreSelector("", invalid = true)

            val firstColon = trimmed.indexOf(':')
            val firstAt = trimmed.indexOf('@')
            val lastAt = trimmed.lastIndexOf('@')

            // Support BOTH `rule@col:mutation` and `rule:mutation@col` (as well as `rule`, `rule@col`, `rule:mutation`)
            if (firstAt >= 0 && firstColon >= 0 && firstAt < firstColon) {
                // `rule@col:mutation`
                val rule = trimmed.substring(0, firstAt).trim()
                val colStr = trimmed.substring(firstAt + 1, firstColon).trim()
                val mutFilter = trimmed.substring(firstColon + 1).trim()
                val parsedCol = colStr.toIntOrNull()
                return if (rule.isEmpty() || parsedCol == null || parsedCol <= 0 || mutFilter.isEmpty()) {
                    InlineIgnoreSelector(rule.ifEmpty { trimmed }, invalid = true)
                } else {
                    InlineIgnoreSelector(rule, mutFilter, parsedCol)
                }
            }

            val (beforeAt, col, badCol) = if (lastAt >= 0) {
                val colStr = trimmed.substring(lastAt + 1).trim()
                val parsedCol = colStr.toIntOrNull()
                if (lastAt == 0 || parsedCol == null || parsedCol <= 0) {
                    Triple(trimmed.substring(0, lastAt).trim(), null, true)
                } else {
                    Triple(trimmed.substring(0, lastAt).trim(), parsedCol, false)
                }
            } else {
                Triple(trimmed, null, false)
            }
            if (badCol) return InlineIgnoreSelector(beforeAt.ifEmpty { trimmed }, invalid = true)
            val colonIdx = beforeAt.indexOf(':')
            return if (colonIdx >= 0) {
                val rule = beforeAt.substring(0, colonIdx).trim()
                val mutFilter = beforeAt.substring(colonIdx + 1).trim()
                if (rule.isEmpty() || mutFilter.isEmpty()) {
                    InlineIgnoreSelector(rule.ifEmpty { trimmed }, invalid = true)
                } else {
                    InlineIgnoreSelector(rule, mutFilter, col)
                }
            } else {
                if (beforeAt.isEmpty()) InlineIgnoreSelector(trimmed, invalid = true)
                else InlineIgnoreSelector(beforeAt, null, col)
            }
        }
    }
}

data class InlineIgnoreDirective(
    val line: Int,
    val column: Int,
    val endColumn: Int,
    val isBlock: Boolean,
    val isStandalone: Boolean,
    val isInlinePrefix: Boolean,
    val selectors: List<InlineIgnoreSelector>,
    val reason: String,
    val rawText: String,
) {
    val key: String get() = "$line:$column"

    fun matches(
        rule: String?,
        mutation: String? = null,
        mutantCode: String? = null,
        column: Int? = null,
    ): Boolean {
        if (selectors.isEmpty()) return true
        return selectors.any { it.matches(rule, mutation, mutantCode, column) }
    }

    /**
     * Checks whether this directive's source position covers a candidate at ([targetLine], [targetColumn]).
     * Shared by both live suppression matching and directive validation so Redundant/unmatched
     * warnings always agree with actual suppression scope.
     */
    fun appliesToPosition(lines: List<String>, targetLine: Int, targetColumn: Int?): Boolean {
        if (targetLine < 1 || targetLine > lines.size) return false
        if (this.line == targetLine) {
            if (this.isInlinePrefix && targetColumn != null) {
                val sameLineStr = lines[targetLine - 1]
                if (targetColumn <= this.endColumn) return false
                val between = sameLineStr.substring(this.endColumn, (targetColumn - 1).coerceIn(this.endColumn, sameLineStr.length))
                if (between.any { !it.isWhitespace() && it != '(' }) return false
            }
            return true
        }
        if (this.isStandalone && this.line < targetLine) {
            var idx = targetLine - 2
            while (idx >= 0) {
                val trimmed = lines[idx].trim()
                if (trimmed.isEmpty()) return false
                if (trimmed.startsWith("//") || (trimmed.startsWith("/*") && trimmed.endsWith("*/"))) {
                    if (idx + 1 == this.line) return true
                    idx--
                } else {
                    return false
                }
            }
        }
        return false
    }
}

data class InlineSuppressionMatch(
    val reason: String,
    val directive: InlineIgnoreDirective,
)

/**
 * Computes move-resilient finding IDs and parses inline suppression directives (`// tmt:ignore`).
 */
object FindingId {
    /**
     * Collapses consecutive whitespace outside string/char literals into a single space while
     * preserving exact whitespace inside `"..."`, raw `"""..."""`, and `'...'` literals—including
     * nested Kotlin string templates (`${...}`)—so distinct string comparisons like `"a b"` vs
     * `"a  b"` or `"${"a b"}"` vs `"${"a  b"}"` never collide.
     */
    fun normalizeCodePreservingLiterals(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val sb = StringBuilder(trimmed.length)
        scanNormalizedCode(trimmed, 0, trimmed.length, stopAtClosingBrace = false, sb = sb)
        return sb.toString().trimEnd()
    }

    private fun scanNormalizedCode(
        src: String,
        start: Int,
        end: Int,
        stopAtClosingBrace: Boolean,
        sb: StringBuilder,
    ): Int {
        var i = start
        var pendingSpace = false
        var braceDepth = 0
        while (i < end) {
            val ch = src[i]
            if (stopAtClosingBrace && ch == '}' && braceDepth == 0) {
                return i
            }
            // Line comment `// ...` (preserve terminating newline so `// note\nfoo()` != `// note foo()`)
            if (ch == '/' && i + 1 < end && src[i + 1] == '/') {
                if (pendingSpace && sb.isNotEmpty()) sb.append(' ')
                pendingSpace = false
                val nl = src.indexOf('\n', i + 2).let { if (it < 0 || it > end) end else it }
                sb.append(src, i, nl)
                if (nl < end && src[nl] == '\n') {
                    sb.append('\n')
                    i = nl + 1
                } else {
                    i = nl
                }
                continue
            }
            // Block comment `/* ... */` (Kotlin supports nested block comments)
            if (ch == '/' && i + 1 < end && src[i + 1] == '*') {
                if (pendingSpace && sb.isNotEmpty()) sb.append(' ')
                pendingSpace = false
                val startComment = i
                i += 2
                var depth = 1
                while (i < end && depth > 0) {
                    if (src[i] == '/' && i + 1 < end && src[i + 1] == '*') {
                        depth++
                        i += 2
                    } else if (src[i] == '*' && i + 1 < end && src[i + 1] == '/') {
                        depth--
                        i += 2
                    } else {
                        i++
                    }
                }
                sb.append(src, startComment, i)
                continue
            }
            // Raw triple-quoted string literal `"""..."""` (supports `${...}` templates)
            if (ch == '"' && i + 2 < end && src[i + 1] == '"' && src[i + 2] == '"') {
                if (pendingSpace && sb.isNotEmpty()) sb.append(' ')
                pendingSpace = false
                i = scanRawString(src, i, end, sb)
                continue
            }
            // Normal double-quoted string literal `"..."` (supports `${...}` templates)
            if (ch == '"') {
                if (pendingSpace && sb.isNotEmpty()) sb.append(' ')
                pendingSpace = false
                i = scanDoubleQuotedString(src, i, end, sb)
                continue
            }
            // Single-quoted char literal `'...'`
            if (ch == '\'') {
                if (pendingSpace && sb.isNotEmpty()) sb.append(' ')
                pendingSpace = false
                i = scanCharLiteral(src, i, end, sb)
                continue
            }
            if (ch.isWhitespace()) {
                pendingSpace = true
                i++
            } else {
                if (pendingSpace && sb.isNotEmpty() && sb[sb.length - 1] != '{') sb.append(' ')
                pendingSpace = false
                if (stopAtClosingBrace) {
                    if (ch == '{') braceDepth++
                    else if (ch == '}' && braceDepth > 0) braceDepth--
                }
                sb.append(ch)
                i++
            }
        }
        return i
    }

    private fun scanDoubleQuotedString(src: String, start: Int, end: Int, sb: StringBuilder): Int {
        sb.append('"')
        var i = start + 1
        while (i < end) {
            val c = src[i]
            if (c == '\\' && i + 1 < end) {
                sb.append(c).append(src[i + 1])
                i += 2
                continue
            }
            if (c == '$' && i + 1 < end && src[i + 1] == '{') {
                sb.append("\${")
                i = scanNormalizedCode(src, i + 2, end, stopAtClosingBrace = true, sb = sb)
                if (i < end && src[i] == '}') {
                    sb.append('}')
                    i++
                }
                continue
            }
            sb.append(c)
            i++
            if (c == '"') break
        }
        return i
    }

    private fun scanRawString(src: String, start: Int, end: Int, sb: StringBuilder): Int {
        sb.append("\"\"\"")
        var i = start + 3
        while (i < end) {
            val c = src[i]
            if (c == '$' && i + 1 < end && src[i + 1] == '{') {
                sb.append("\${")
                i = scanNormalizedCode(src, i + 2, end, stopAtClosingBrace = true, sb = sb)
                if (i < end && src[i] == '}') {
                    sb.append('}')
                    i++
                }
                continue
            }
            if (c == '"' && i + 2 < end && src[i + 1] == '"' && src[i + 2] == '"') {
                var qEnd = i + 3
                while (qEnd < end && src[qEnd] == '"') qEnd++
                sb.append(src, i, qEnd)
                return qEnd
            }
            sb.append(c)
            i++
        }
        return i
    }

    private fun scanCharLiteral(src: String, start: Int, end: Int, sb: StringBuilder): Int {
        sb.append('\'')
        var i = start + 1
        while (i < end) {
            val c = src[i]
            if (c == '\\' && i + 1 < end) {
                sb.append(c).append(src[i + 1])
                i += 2
                continue
            }
            sb.append(c)
            i++
            if (c == '\'') break
        }
        return i
    }

    fun compute(
        relativeFile: String,
        enclosingScope: String,
        rule: String,
        expression: String,
        mutation: String,
        occurrenceInScope: Int,
        relativeColumn: Int = 0,
    ): String = computeWithNormalized(
        relativeFile = relativeFile,
        enclosingScope = enclosingScope,
        rule = rule,
        normalizedExpr = normalizeCodePreservingLiterals(expression),
        normalizedMut = normalizeCodePreservingLiterals(mutation),
        occurrenceInScope = occurrenceInScope,
        relativeColumn = relativeColumn,
    )

    /**
     * Computes the legacy (pre-v0.3.3) finding ID using naive `\s+` whitespace collapsing.
     * Used strictly for safe, metadata-verified migration of structured baseline entries.
     */
    fun computeLegacy(
        relativeFile: String,
        enclosingScope: String,
        rule: String,
        expression: String,
        mutation: String,
        occurrenceInScope: Int,
        relativeColumn: Int = 0,
    ): String = computeWithNormalized(
        relativeFile = relativeFile,
        enclosingScope = enclosingScope,
        rule = rule,
        normalizedExpr = expression.trim().replace(Regex("\\s+"), " "),
        normalizedMut = mutation.trim().replace(Regex("\\s+"), " "),
        occurrenceInScope = occurrenceInScope,
        relativeColumn = relativeColumn,
    )

    private fun computeWithNormalized(
        relativeFile: String,
        enclosingScope: String,
        rule: String,
        normalizedExpr: String,
        normalizedMut: String,
        occurrenceInScope: Int,
        relativeColumn: Int,
    ): String {
        val normalizedFile = relativeFile.replace('\\', '/')
        val payload = listOf(
            normalizedFile,
            enclosingScope,
            rule,
            normalizedExpr,
            normalizedMut,
            occurrenceInScope.toString(),
            relativeColumn.toString(),
        ).joinToString("\u0000")

        val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
        return digest.take(16).joinToString("") { "%02x".format(it) }
    }

    private val LINE_IGNORE_REGEX = Regex("""//\s*tmt:ignore(?:\[([^\]]+)\])?(?:\s+(.*)|\s*)$""")
    private val BLOCK_IGNORE_REGEX = Regex("""/\*\s*tmt:ignore(?:\[([^\]]+)\])?(?:\s+(.*?)|\s*)\*/""")

    /**
     * Scans all `tmt:ignore` directives across [lines] (1-based line and column indices).
     */
    fun scanInlineDirectives(lines: List<String>): List<InlineIgnoreDirective> {
        val out = mutableListOf<InlineIgnoreDirective>()
        for (i in lines.indices) {
            val lineNum = i + 1
            val line = lines[i]
            val trimmed = line.trim()

            // Block comments on this line (there may be multiple inline block comments)
            for (m in BLOCK_IGNORE_REGEX.findAll(line)) {
                val startCol = m.range.first + 1
                val endCol = m.range.last + 1
                val before = line.substring(0, m.range.first).trim()
                val after = line.substring(m.range.last + 1).trim()
                val isStandalone = before.isEmpty() && after.isEmpty()
                val isInlinePrefix = before.isNotEmpty() && after.isNotEmpty()
                val rawFilter = m.groupValues[1].trim()
                val selectors = if (rawFilter.isEmpty()) emptyList() else rawFilter.split(',').map { InlineIgnoreSelector.parse(it) }
                val rawReason = m.groupValues[2].trim()
                val reason = rawReason.ifEmpty { if (rawFilter.isNotEmpty()) "inline directive [$rawFilter]" else "inline directive" }
                out.add(
                    InlineIgnoreDirective(
                        line = lineNum,
                        column = startCol,
                        endColumn = endCol,
                        isBlock = true,
                        isStandalone = isStandalone,
                        isInlinePrefix = isInlinePrefix,
                        selectors = selectors,
                        reason = reason,
                        rawText = m.value.trim(),
                    ),
                )
            }

            // Line comment `// tmt:ignore...`
            val lineMatch = LINE_IGNORE_REGEX.find(line)
            if (lineMatch != null) {
                val startCol = lineMatch.range.first + 1
                val endCol = lineMatch.range.last + 1
                val isStandalone = trimmed.startsWith("//")
                val rawFilter = lineMatch.groupValues[1].trim()
                val selectors = if (rawFilter.isEmpty()) emptyList() else rawFilter.split(',').map { InlineIgnoreSelector.parse(it) }
                val rawReason = lineMatch.groupValues[2].trim()
                val reason = rawReason.ifEmpty { if (rawFilter.isNotEmpty()) "inline directive [$rawFilter]" else "inline directive" }
                out.add(
                    InlineIgnoreDirective(
                        line = lineNum,
                        column = startCol,
                        endColumn = endCol,
                        isBlock = false,
                        isStandalone = isStandalone,
                        isInlinePrefix = false,
                        selectors = selectors,
                        reason = reason,
                        rawText = lineMatch.value.trim(),
                    ),
                )
            }
        }
        return out
    }

    /**
     * Checks whether [lineNumber] (1-based) in [lines] is suppressed by an inline `// tmt:ignore`,
     * `// tmt:ignore[rule1,rule2] reason`, `// tmt:ignore[rule:mutation@col] reason`, or
     * inline `/* tmt:ignore[...] */ expr` directive on the same line or standalone comment above.
     */
    fun findInlineSuppression(
        lines: List<String>,
        lineNumber: Int,
        rule: String? = null,
        mutation: String? = null,
        mutantCode: String? = null,
        column: Int? = null,
    ): String? = findInlineSuppressionDetailed(
        lines = lines,
        lineNumber = lineNumber,
        rule = rule,
        mutation = mutation,
        mutantCode = mutantCode,
        column = column,
    )?.reason

    fun findInlineSuppressionDetailed(
        lines: List<String>,
        lineNumber: Int,
        rule: String? = null,
        mutation: String? = null,
        mutantCode: String? = null,
        column: Int? = null,
        preScanned: Map<Int, List<InlineIgnoreDirective>>? = null,
    ): InlineSuppressionMatch? {
        if (lineNumber < 1 || lineNumber > lines.size) return null

        fun directivesAt(ln: Int): List<InlineIgnoreDirective> {
            if (preScanned != null) return preScanned[ln].orEmpty()
            return scanInlineDirectives(listOf(lines[ln - 1])).map { it.copy(line = ln) }
        }

        // 1. Same-line directives
        for (dir in directivesAt(lineNumber)) {
            if (dir.appliesToPosition(lines, lineNumber, column) && dir.matches(rule, mutation, mutantCode, column)) {
                return InlineSuppressionMatch(dir.reason, dir)
            }
        }

        // 2. Standalone comment lines immediately above
        var idx = lineNumber - 2
        while (idx >= 0) {
            val trimmed = lines[idx].trim()
            if (trimmed.isEmpty()) break
            if (trimmed.startsWith("//") || (trimmed.startsWith("/*") && trimmed.endsWith("*/"))) {
                for (dir in directivesAt(idx + 1)) {
                    if (dir.appliesToPosition(lines, lineNumber, column) && dir.matches(rule, mutation, mutantCode, column)) {
                        return InlineSuppressionMatch(dir.reason, dir)
                    }
                }
                idx--
            } else {
                break
            }
        }
        return null
    }
}
