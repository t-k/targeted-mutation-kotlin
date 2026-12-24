package tmt.kotlin.campaign

import tmt.kotlin.ast.InstrumentedSource

/** Maps Kotlin compiler errors in instrumented sources back to the probes that caused them. */
internal object ProbeCompileErrors {
    /** `e: file:///p/App.kt:1:44 msg` (Kotlin 1.8+) or `e: /p/App.kt: (1, 44): msg` (older compilers). */
    private val ERROR_LOCATION = Regex("""^\s*e: (?:file://)?(.+?\.kt):(?:(\d+):(\d+)| \((\d+), (\d+)\))""", RegexOption.MULTILINE)

    /**
     * Probe sites that contain an error position, given the instrumented text by relative path. Only the innermost
     * probe is blamed; if an outer one is at fault, the next compilation reports the position again without the inner one.
     */
    fun sitesWithErrors(compilerOutput: String, sources: Map<String, InstrumentedSource>): Set<Int> =
        ERROR_LOCATION.findAll(compilerOutput).mapNotNull { match ->
            val (path, line, column, oldLine, oldColumn) = match.destructured
            val normalized = path.replace('\\', '/').replace("%20", " ")
            val source = sources.entries.filter { normalized.endsWith("/${it.key}") }.maxByOrNull { it.key.length }?.value
                ?: return@mapNotNull null
            val offset = offsetOf(source.text, line.ifEmpty { oldLine }.toIntOrNull(), column.ifEmpty { oldColumn }.toIntOrNull())
                ?: return@mapNotNull null
            source.siteRanges.entries.filter { offset in it.value }.minByOrNull { it.value.last - it.value.first }?.key
        }.toSet()

    /** Null unless the 1-based position lies within its line, whose terminator counts as part of it. */
    private fun offsetOf(text: String, line: Int?, column: Int?): Int? {
        if (line == null || column == null || line < 1 || column < 1) return null
        var lineStart = 0
        repeat(line - 1) {
            lineStart = text.indexOf('\n', lineStart) + 1
            if (lineStart == 0) return null
        }
        val lineEnd = text.indexOf('\n', lineStart).let { if (it < 0) text.lastIndex else it }
        return (lineStart + column - 1).takeIf { it in lineStart..lineEnd }
    }
}
