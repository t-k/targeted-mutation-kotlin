package tmt.kotlin.campaign

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import tmt.kotlin.ast.InstrumentedSource

class ProbeCompileErrorsTest {
    private val text = "line one\nouter(inner(7), 8)\n"
    private val outer = text.indexOf("outer")
    private val inner = text.indexOf("inner")
    private val app = InstrumentedSource(text, setOf(1, 2), mapOf(1 to (outer until text.length - 1), 2 to (inner until inner + 8)))
    private val sources = mapOf("src/App.kt" to app, "lib/src/App.kt" to InstrumentedSource(text, setOf(3), mapOf(3 to text.indices)))

    @Test
    fun `positions in both compiler formats select the innermost probe`() {
        assertEquals(setOf(2), sites("e: file:///tmp/ws/src/App.kt:2:13 Argument type mismatch"))
        assertEquals(setOf(2), sites("e: /tmp/ws/src/App.kt: (2, 13): Type mismatch"))
        assertEquals(setOf(1), sites("e: file:///tmp/ws/src/App.kt:2:1 Unresolved reference"))
        assertEquals(setOf(1, 2), sites("> Task :compileKotlin FAILED\ne: file:///w/src/App.kt:2:1 a\ne: file:///w/src/App.kt:2:13 b\n"))
    }

    @Test
    fun `the longest matching path wins`() {
        assertEquals(setOf(3), sites("e: file:///tmp/ws/lib/src/App.kt:2:13 x"))
        assertEquals(setOf(2), sites("e: file:///tmp/my%20ws/src/App.kt:2:13 x"))
    }

    @Test
    fun `positions outside probes, files, and lines are ignored`() {
        for (line in listOf(
            "e: file:///w/src/App.kt:1:1 x", "e: file:///w/src/App.kt:5:13 x", "e: file:///w/src/App.kt:2:999 x",
            "e: file:///w/src/Other.kt:2:13 x", "w: file:///w/src/App.kt:2:13 x", "e: compilation failed", "",
        )) {
            assertEquals(emptySet<Int>(), sites(line), line)
        }
    }

    @Test
    fun `a column outside its line never selects a probe on another line`() {
        // Counted on from line 1, column 10 is the first character of line 2, where `outer` starts.
        assertEquals(outer, "line one\n".length)
        for (position in listOf("1:10", "1:16", "0:1", "0:10", "2:0", "3:0", "1:2147483647", "2:2147483647", "99999999999:1", "2:99999999999")) {
            assertEquals(emptySet<Int>(), sites("e: file:///w/src/App.kt:$position x"), position)
            val (line, column) = position.split(':')
            assertEquals(emptySet<Int>(), sites("e: /w/src/App.kt: ($line, $column): x"), position)
        }
        val lines = InstrumentedSource("a\nbc", setOf(4), mapOf(4 to 0..3))
        fun hit(position: String) = ProbeCompileErrors.sitesWithErrors("e: file:///w/A.kt:$position x", mapOf("A.kt" to lines))
        for (inside in listOf("1:1", "1:2", "2:1", "2:2")) assertEquals(setOf(4), hit(inside), "$inside (the line end belongs to its line)")
        for (outside in listOf("1:3", "2:3", "3:1")) assertEquals(emptySet<Int>(), hit(outside), outside)
    }

    private fun sites(output: String) = ProbeCompileErrors.sitesWithErrors(output, sources)
}
