package tmt.kotlin.cli

/**
 * One TOML statement without comments. It spans several lines while an array, an inline table, or a multi-line string
 * is open. [equalsIndex] is the first `=` outside quotes in [text], or -1.
 */
internal class TomlStatement(val text: String, val line: Int, val equalsIndex: Int)

/** Splits TOML into statements and strings, so that text inside quotes is never read as a section, key, or comment. */
internal object TomlLexer {
    private val BARE_KEY = Regex("[A-Za-z0-9_-]+")

    /** Splits [text] into statements; an array or string that never ends would hide the settings after it and is an error. */
    fun statements(text: String, fileName: String): List<TomlStatement> {
        val source = text.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
        rejectForbiddenCharacters(source, fileName)
        val statements = mutableListOf<TomlStatement>()
        val current = StringBuilder()
        var line = 1
        var startLine = 1
        var equalsIndex = -1
        var depth = 0
        var isAtValueStart = false
        var i = 0
        fun finish() {
            if (current.isNotBlank()) statements.add(TomlStatement(current.toString().trimEnd(), startLine, equalsIndex))
            current.clear()
            equalsIndex = -1
            isAtValueStart = false
        }
        while (i < source.length) {
            val c = source[i]
            if (c == '\n' && depth == 0) finish()
            when {
                c == '#' -> {
                    while (i < source.length && source[i] != '\n') i++
                    continue
                }
                c.isWhitespace() -> if (current.isNotEmpty()) current.append(c)
                else -> {
                    if (current.isEmpty()) startLine = line
                    if (c == '"' || c == '\'') {
                        val end = stringEnd(source, i)
                        require(end >= 0) { "Unterminated string at $fileName:$line." }
                        val string = source.substring(i, end)
                        current.append(string)
                        line += string.count { it == '\n' }
                        i = end
                        isAtValueStart = false
                        continue
                    }
                    // Outside a value, brackets belong to a section header.
                    val opens = (c == '[' || c == '{') && (depth > 0 || isAtValueStart)
                    if (opens) depth++ else if ((c == ']' || c == '}') && depth > 0) depth--
                    isAtValueStart = c == '=' && equalsIndex < 0
                    if (isAtValueStart) equalsIndex = current.length
                    current.append(c)
                }
            }
            if (c == '\n') line++
            i++
        }
        require(depth == 0) {
            "Unterminated array or inline table for '${current.substring(0, equalsIndex).trim()}' at $fileName:$startLine."
        }
        finish()
        return statements
    }

    /** End (exclusive) of the string that starts at [start]; the end of the line if it is not closed; -1 for `"""` or `'''`. */
    private fun stringEnd(text: String, start: Int): Int {
        val quote = text[start]
        val delimiter = quote.toString().repeat(3)
        val isMultiLine = text.startsWith(delimiter, start)
        var i = start + if (isMultiLine) 3 else 1
        while (i < text.length) {
            when {
                !isMultiLine && text[i] == '\n' -> return i
                text[i] == '\\' && quote == '"' && text.getOrNull(i + 1) != '\n' -> i++
                !isMultiLine && text[i] == quote -> return i + 1
                isMultiLine && text.startsWith(delimiter, i) -> {
                    // Up to two quotes directly before the delimiter belong to the string.
                    var end = i + 3
                    while (end < i + 5 && text.getOrNull(end) == quote) end++
                    return end
                }
            }
            i++
        }
        return if (isMultiLine) -1 else text.length
    }

    /** Reads the single-line string at [start] and returns its value and the index after it. Errors name [where]. */
    fun readString(text: String, start: Int, where: String): Pair<String, Int> {
        val quote = text[start]
        val value = StringBuilder()
        var i = start + 1
        while (true) {
            val c = text.getOrNull(i)
            require(c != null && c != '\n') { "Unterminated string for $where." }
            i++
            when {
                c == quote -> break
                c != '\\' || quote == '\'' -> value.append(c)
                else -> {
                    val escape = text.getOrNull(i)
                    require(escape != null && escape != '\n') { "Unterminated escape sequence for $where." }
                    i++
                    when (escape) {
                        '"', '\\' -> value.append(escape)
                        'b' -> value.append('\b')
                        't' -> value.append('\t')
                        'n' -> value.append('\n')
                        'f' -> value.append('\u000C')
                        'r' -> value.append('\r')
                        'u', 'U' -> {
                            val digits = if (escape == 'u') 4 else 8
                            val hex = text.substring(i, minOf(i + digits, text.length))
                            val codePoint = hex.takeIf { it.length == digits && it.all(::isHexDigit) }?.toLong(16)
                            require(codePoint != null && codePoint <= Character.MAX_CODE_POINT && codePoint !in 0xD800..0xDFFF) {
                                "Invalid escape '\\$escape$hex' for $where."
                            }
                            value.appendCodePoint(codePoint.toInt())
                            i += digits
                        }
                        else -> throw IllegalArgumentException("Unsupported escape '\\$escape' for $where.")
                    }
                }
            }
        }
        value.firstOrNull(::isForbidden)?.let {
            throw IllegalArgumentException("Forbidden control character ${codeOf(it)} for $where.")
        }
        return value.toString() to i
    }

    /** The parts of a dotted key such as `rust."a.b"`, or null when it is malformed. */
    fun dottedKey(text: String, where: String): List<String>? {
        val parts = mutableListOf<String>()
        var i = 0
        while (true) {
            while (text.getOrNull(i)?.isWhitespace() == true) i++
            val quote = text.getOrNull(i) ?: return null
            if (quote == '"' || quote == '\'') {
                val (part, end) = readString(text, i, where)
                parts.add(part)
                i = end
            } else {
                val part = BARE_KEY.matchAt(text, i)?.value ?: return null
                parts.add(part)
                i += part.length
            }
            while (text.getOrNull(i)?.isWhitespace() == true) i++
            if (i == text.length) return parts
            if (text[i] != '.') return null
            i++
        }
    }

    private fun isHexDigit(c: Char): Boolean = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

    /** Such characters can make a setting look different from what it does, and hook commands reach a shell. */
    private fun rejectForbiddenCharacters(source: String, fileName: String) {
        val index = source.indexOfFirst(::isForbidden)
        require(index < 0) {
            "Forbidden control character ${codeOf(source[index])} at $fileName:${source.substring(0, index).count { it == '\n' } + 1}."
        }
    }

    /** Control characters other than tab and line breaks, and bidirectional controls. */
    private fun isForbidden(c: Char): Boolean =
        (c < ' ' && c != '\t' && c != '\n' && c != '\r') || c in '\u007F'..'\u009F' ||
            c == '\u061C' || c == '\u200E' || c == '\u200F' || c in '\u202A'..'\u202E' || c in '\u2066'..'\u2069'

    private fun codeOf(c: Char): String = "U+%04X".format(c.code)
}
