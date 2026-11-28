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

    private val LINE_IGNORE_REGEX = Regex("""//\s*tmt:ignore\b(.*)$""")
    private val BLOCK_IGNORE_REGEX = Regex("""/\*\s*tmt:ignore\b(.*?)\*/""")

    /**
     * Checks whether [lineNumber] (1-based) in [lines] is suppressed by an inline `// tmt:ignore`
     * or `/* tmt:ignore */` directive on the same line or on standalone comment line(s) immediately above it.
     */
    fun findInlineSuppression(lines: List<String>, lineNumber: Int): String? {
        if (lineNumber < 1 || lineNumber > lines.size) return null
        val sameLine = extractSuppressionReason(lines[lineNumber - 1])
        if (sameLine != null) return sameLine

        var idx = lineNumber - 2
        while (idx >= 0) {
            val trimmed = lines[idx].trim()
            if (trimmed.isEmpty()) break
            if (trimmed.startsWith("//") || (trimmed.startsWith("/*") && trimmed.endsWith("*/"))) {
                val above = extractSuppressionReason(trimmed)
                if (above != null) return above
                idx--
            } else {
                break
            }
        }
        return null
    }

    private fun extractSuppressionReason(line: String): String? {
        val lineMatch = LINE_IGNORE_REGEX.find(line)
        if (lineMatch != null) {
            val reason = lineMatch.groupValues[1].trim()
            return reason.ifEmpty { "inline directive" }
        }
        val blockMatch = BLOCK_IGNORE_REGEX.find(line)
        if (blockMatch != null) {
            val reason = blockMatch.groupValues[1].trim()
            return reason.ifEmpty { "inline directive" }
        }
        return null
    }
}
