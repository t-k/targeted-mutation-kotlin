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
        if (rule != null && this.rule != rule) return false
        if (this.column != null && column != null && this.column != column) return false
        if (this.mutationFilter != null) {
            val mf = this.mutationFilter
            val mutTrim = mutation?.trim()
            if (mutTrim != null && mutTrim == mf) return true
            if (mutantCode != null && mutantCode.isNotEmpty()) {
                val suffix = mutantCode.substringAfter(':', "")
                return mutantCode == mf || (suffix.isNotEmpty() && suffix == mf)
            }
            return false
        }
        return true
    }

    companion object {
        fun parse(raw: String): InlineIgnoreSelector {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return InlineIgnoreSelector("", invalid = true)
            val atIdx = trimmed.lastIndexOf('@')
            val (beforeAt, col, badCol) = if (atIdx >= 0) {
                val colStr = trimmed.substring(atIdx + 1).trim()
                val parsedCol = colStr.toIntOrNull()
                if (atIdx == 0 || parsedCol == null || parsedCol <= 0) {
                    Triple(trimmed.substring(0, atIdx).trim(), null, true)
                } else {
                    Triple(trimmed.substring(0, atIdx).trim(), parsedCol, false)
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
}

data class InlineSuppressionMatch(
    val reason: String,
    val directive: InlineIgnoreDirective,
)

/**
 * Computes move-resilient finding IDs and parses inline suppression directives (`// tmt:ignore`).
 */
object FindingId {
    fun compute(
        relativeFile: String,
        enclosingScope: String,
        rule: String,
        expression: String,
        mutation: String,
        occurrenceInScope: Int,
        relativeColumn: Int = 0,
    ): String {
        val normalizedFile = relativeFile.replace('\\', '/')
        val normalizedExpr = expression.trim().replace(Regex("\\s+"), " ")
        val normalizedMut = mutation.trim().replace(Regex("\\s+"), " ")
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
        val sameLineStr = lines[lineNumber - 1]
        for (dir in directivesAt(lineNumber)) {
            if (dir.isInlinePrefix && column != null) {
                // Inline block comment `/* tmt:ignore[...] */ expr` applies only to the subexpression
                // immediately following the comment (allowing whitespace and opening parens between them).
                if (column <= dir.endColumn) continue
                val between = sameLineStr.substring(dir.endColumn, (column - 1).coerceIn(dir.endColumn, sameLineStr.length))
                if (between.any { !it.isWhitespace() && it != '(' }) continue
            }
            if (dir.matches(rule, mutation, mutantCode, column)) {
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
                    if (dir.isStandalone && dir.matches(rule, mutation, mutantCode, column)) {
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
