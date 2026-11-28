package tmt.kotlin.model

import java.security.MessageDigest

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
     * Checks whether [lineNumber] (1-based) in [lines] is suppressed by an inline `// tmt:ignore`
     * or `// tmt:ignore[rule1,rule2] reason` directive on the same line or standalone comment above.
     */
    fun findInlineSuppression(lines: List<String>, lineNumber: Int, rule: String? = null): String? {
        if (lineNumber < 1 || lineNumber > lines.size) return null
        val sameLine = extractSuppressionReason(lines[lineNumber - 1], rule)
        if (sameLine != null) return sameLine

        var idx = lineNumber - 2
        while (idx >= 0) {
            val trimmed = lines[idx].trim()
            if (trimmed.isEmpty()) break
            if (trimmed.startsWith("//") || (trimmed.startsWith("/*") && trimmed.endsWith("*/"))) {
                val above = extractSuppressionReason(trimmed, rule)
                if (above != null) return above
                idx--
            } else {
                break
            }
        }
        return null
    }

    private fun extractSuppressionReason(line: String, rule: String?): String? {
        val match = LINE_IGNORE_REGEX.find(line) ?: BLOCK_IGNORE_REGEX.find(line) ?: return null
        val ruleFilter = match.groupValues[1].trim()
        if (ruleFilter.isNotEmpty() && rule != null) {
            val allowedRules = ruleFilter.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            if (rule !in allowedRules) return null
        }
        val reason = match.groupValues[2].trim()
        return reason.ifEmpty { if (ruleFilter.isNotEmpty()) "inline directive [$ruleFilter]" else "inline directive" }
    }
}
