package tmt.kotlin.model

/**
 * Strips terminal escape sequences, control characters, Unicode BiDi directional overrides,
 * and embedded line breaks from untrusted project strings before printing to stdout/stderr.
 * Machine-readable formats (JSON, JSONL, SARIF) remain lossless.
 */
object Sanitize {
    // 7-bit CSI, OSC, DCS/SOS/PM/APC, 2-byte ESC sequences, and 8-bit C1 CSI/OSC/DCS/SOS/PM/APC
    private val ESCAPE_SEQ_REGEX = Regex(
        """\u001B\[[0-?]*[ -/]*[@-~]""" +
            """|\u001B\][^\u0007\u001B]*(?:\u0007|\u001B\\)""" +
            """|\u001B[PX^_][^\u001B]*\u001B\\""" +
            """|\u001B[@-Z\\-_]""" +
            """|\u009B[0-?]*[ -/]*[@-~]""" +
            """|\u009D[^\u0007\u009C]*(?:\u0007|\u009C)""" +
            """|\u0090[^\u009C]*\u009C""" +
            """|[\u0098\u009E\u009F][^\u009C]*\u009C""",
    )

    fun terminal(input: String): String {
        val stripped = ESCAPE_SEQ_REGEX.replace(input, "")
        val sb = StringBuilder(stripped.length)
        for (ch in stripped) {
            when {
                ch == '\r' || ch == '\n' || ch == '\t' -> sb.append(' ')
                ch.code in 0x00..0x1F -> Unit // C0 controls
                ch.code == 0x7F -> Unit // DEL
                ch.code in 0x80..0x9F -> Unit // C1 controls
                isBidiControl(ch) -> Unit
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun isBidiControl(ch: Char): Boolean = when (ch.code) {
        0x061C, // Arabic Letter Mark
        0x200E, 0x200F, // LRM, RLM
        in 0x202A..0x202E, // LRE, RLE, PDF, LRO, RLO
        in 0x2066..0x2069, // LRI, RLI, FSI, PDI
        -> true
        else -> false
    }
}
