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
    fun `an overload diagnostic in a retyped lambda always needs a source check`() {
        val ranges = mapOf(2 to listOf(app.siteRanges.getValue(2)))
        val direct = InstrumentedSource(text, app.siteIds, app.siteRanges, ranges)
        val retyped = InstrumentedSource(text, app.siteIds, app.siteRanges, ranges, retypedSites = setOf(2))
        fun rejected(source: InstrumentedSource, message: String) =
            ProbeCompileErrors.nonViableSites("e: /w/src/App.kt: (2, 13): $message", mapOf("src/App.kt" to source))
        for (message in listOf(
            "None of the following candidates is applicable:",
            "None of the following functions can be called with the arguments supplied:",
            "Unresolved reference. None of the following candidates is applicable because of receiver type mismatch:",
        )) {
            assertEquals(emptySet<Int>(), rejected(retyped, message), message)
            assertEquals(setOf(2), rejected(direct, message), message)
        }
        assertEquals(setOf(2), rejected(retyped, "Unresolved reference: minus"))
    }

    /** Site 1 is `(if (..) (new(y)) else (old(inner(y))))` with site 2 inside, whose own mutant is `gone(y)`. */
    @Test
    fun `an error in the original code of a site leaves its mutant undecided`() {
        val nested = "f((if (s1) (new(y)) else (old((if (s2) (gone(y)) else (inner(y)))))))"
        fun rangeOf(part: String) = nested.indexOf(part).let { it until it + part.length }
        val outerRange = 2 until nested.length - 1
        val innerRange = rangeOf("(if (s2) (gone(y)) else (inner(y)))")
        val ranges = mapOf(1 to outerRange, 2 to innerRange)
        val mutants = mapOf(1 to listOf(rangeOf("new(y)")), 2 to listOf(rangeOf("gone(y)")))
        fun nonViable(vararg errors: String, logicalSites: Set<Int> = emptySet()): Set<Int> = ProbeCompileErrors.nonViableSites(
            errors.joinToString("\n") { "e: file:///w/A.kt:1:${nested.indexOf(it) + 1} Unresolved reference 'x'." },
            mapOf("A.kt" to InstrumentedSource(nested, setOf(1, 2), ranges, mutants, logicalSites = logicalSites)),
        )
        assertEquals(setOf(1), nonViable("new(y)"))
        assertEquals(setOf(2), nonViable("gone(y)"))
        assertEquals(setOf(1, 2), nonViable("new(y)", "gone(y)"), "Each mutant fails on its own")
        assertEquals(emptySet<Int>(), nonViable("new(y)", "inner(y)"), "The inner probe takes the blame, but the original of site 1 is broken")
        assertEquals(emptySet<Int>(), nonViable("new(y)", "gone(y)", "inner(y)"))
        assertEquals(setOf(2), nonViable("new(y)", "gone(y)", "old("), "The original of site 2 is fine")
        // A logical probe around the site hides smart casts from it, but not from itself.
        assertEquals(emptySet<Int>(), nonViable("gone(y)", logicalSites = setOf(1)))
        assertEquals(setOf(2), nonViable("gone(y)", logicalSites = setOf(2)))
    }

    /** Site 1 is a guard probe, whose condition may prove something about the code after it, where `gone()` is the mutant of site 2. */
    @Test
    fun `a probe that can hide a smart cast leaves the mutants after it undecided`() {
        fun nonViable(text: String, castHidingSites: Set<Int> = setOf(1)): Set<Int> {
            fun rangeOf(part: String) = text.indexOf(part).let { it until it + part.length }
            val site = "(if (s2) (gone()) else (s.here()))"
            val source = InstrumentedSource(
                text, setOf(1, 2), mapOf(1 to rangeOf("if (!s1) return"), 2 to rangeOf(site)), mapOf(2 to listOf(rangeOf("gone()"))), castHidingSites = castHidingSites,
            )
            val before = text.substring(0, text.indexOf("gone()"))
            val position = "${before.count { it == '\n' } + 1}:${before.length - before.lastIndexOf('\n')}"
            return ProbeCompileErrors.nonViableSites("e: file:///w/A.kt:$position Unresolved reference 'x'.", mapOf("A.kt" to source))
        }
        val guard = "if (!s1) return"
        val use = "(if (s2) (gone()) else (s.here()))"
        for (text in listOf(
            "fun f(s: S) { $guard; $use }",
            "fun f(s: S) { $guard\n  run { $use } }",
            "fun f(s: S) { if (c) { $guard }; val v = object : T { override fun g() = $use } }",
            "class A { class B { fun f(s: S) { $guard; $use } } }",
            "class A(s: S) { init { $guard }\n val v = $use }",
        )) {
            assertEquals(emptySet<Int>(), nonViable(text), text)
            assertEquals(setOf(2), nonViable(text, castHidingSites = emptySet()), text)
        }
        for (text in listOf(
            "fun f(s: S) { $use; $guard }",
            "fun e(s: S) { $guard }\nfun f(s: S) { $use }",
            "class A { fun e(s: S) { $guard }\n fun f(s: S) { $use } }",
            "class A { class B { fun e(s: S) { $guard } }\n class C { val v = $use } }",
        )) assertEquals(setOf(2), nonViable(text), text)
    }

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
