package tmt.kotlin.ast

import org.jetbrains.kotlin.cli.common.ExitCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.campaign.CampaignEngine
import tmt.kotlin.campaign.ProbeCompileErrors
import tmt.kotlin.model.MutationCandidate
import tmt.kotlin.model.MutationProfile
import java.io.File

/** Project code whose names, types, or operators look like something they are not, so that a probe could judge the wrong mutant. */
class ProbeFidelityTest {
    /** One call of the program in all its variants. */
    private class Comparison(val probes: InProcessKotlin.Runner, private val mutants: List<MutationCandidate>, private val calls: Int) {
        fun original(): List<String> = (0 until calls).map { result(probes.run("plain", it)) }

        fun changed(mutant: MutationCandidate): List<String> = (0 until calls).map { result(probes.run("mutant${mutants.indexOf(mutant)}", it)) }

        fun replay(mutant: MutationCandidate, call: Int): String = result(probes.replay(mutant.probeSpec!!.siteId, mutant.probeSpec.mutantCode, "probed", call))

        /** The other calls leave empty results. */
        private fun result(run: String): String = run.trim('|')

        /** What the probe build makes of [mutant], checked against its source code. */
        fun verify(mutant: MutationCandidate) {
            val spec = mutant.probeSpec ?: return
            val expected = original()
            val changed = changed(mutant)
            for (call in 0 until calls) {
                assertEquals(expected[call], result(probes.trace("probed", call)), "trace of $mutant")
                assertEquals(changed[call], replay(mutant, call), "$mutant")
                val seen = probes.observe("probed", call)[spec.siteId] ?: continue
                if (CampaignEngine().isObservationEquivalent(spec, seen)) assertEquals(expected[call], changed[call], "pruned: $mutant")
            }
        }
    }

    /** Compiles the original, the probe build, and every source mutant of [rules]; [otherFile] is a second file of the package. */
    private fun compare(tmp: File, declarations: String, calls: List<String>, vararg rules: String, otherFile: String = "", check: Comparison.(Map<String, MutationCandidate>) -> Unit) {
        val source = BroadTargetedProbeEquivalenceTest.harnessed(declarations, calls.joinToString("\n") { "out += attempt { $it }" })
        val mutants = MutationCatalog.discover("App.kt", source, MutationProfile.TARGETED, includeRules = rules.toSet()).first
            .filter { it.span.startOffset < source.indexOf(BroadTargetedProbeEquivalenceTest.HARNESS) }
        val texts = mapOf("plain" to source, "probed" to ProbeInstrumenter.instrument(source, mutants).text) +
            mutants.mapIndexed { i, mutant -> "mutant$i" to InProcessKotlin.mutate(source, mutant) }
        val files = texts.flatMap { (name, text) ->
            listOf("$name.kt" to text.replaceFirst("package fixture", "package fixture.$name"), "${name}Other.kt" to "package fixture.$name\n$otherFile")
        }
        val (exit, output) = InProcessKotlin.compile(tmp, files.toMap())
        assertEquals(ExitCode.OK, exit, output)
        InProcessKotlin.Runner(tmp).use { runner ->
            val comparison = Comparison(runner, mutants, calls.size)
            mutants.forEach(comparison::verify)
            comparison.check(mutants.associateBy { "${it.enclosingScope} ${it.mutation}" })
        }
    }

    /** `&&` becomes a call with two lambdas, where the compiler no longer sees that `ok` proves something about `s`. */
    @Test
    fun `a mutant is only non-viable if its source code does not compile`(@TempDir tmp: File) {
        val text = """
            package fixture
            import kotlin.contracts.*
            interface Shape { fun first(): Int = 1 }
            class Circle(val radius: Int, val points: List<Int>) : Shape { fun last(): Int = 2 }
            class Tag(val name: String) { operator fun plus(other: Tag) = Tag(name + other.name) }
            @OptIn(ExperimentalContracts::class)
            fun isCircle(s: Shape): Boolean { contract { returns(true) implies (s is Circle) }; return s is Circle }
            fun big(s: Shape): Boolean { val ok = s is Circle; return ok && maxOf(s.radius + 1, 2) > 3 }
            fun far(s: Shape): Boolean { val ok = s is Circle; return ok && s.points.first().coerceAtLeast(2) > 3 }
            fun bigByContract(s: Shape): Boolean = isCircle(s) && maxOf(s.radius + 1, 2) > 3
            fun onlyMutantNeedsCast(s: Shape): Boolean = isCircle(s) && "${'$'}{s.first()}" == "3"
            fun afterGuard(s: Shape): Int { if (!isCircle(s)) return 0; return s.first() }
            fun afterAnd(s: Shape, on: Boolean): Int { if (isCircle(s) && on) return s.first(); return 0 }
            fun afterLocal(s: Shape): Int { val ok = s is Circle; if (!ok) return 0; return s.first() }
            fun afterLocalContract(s: Shape): Int { val ok = isCircle(s); if (!ok) return 0; return s.first() }
            fun join(a: Tag, b: Tag): Tag = a + b
            fun joined(a: String, b: Any): Any = listOf(a).first() + b
        """.trimIndent()
        val mutants = MutationCatalog.discover("src/App.kt", text, MutationProfile.TARGETED).first
        val probed = mutants.filter { it.probeSpec != null }
        val instrumented = ProbeInstrumenter.instrument(text, probed)
        val (exit, output) = InProcessKotlin.compile(tmp.resolve("probes"), mapOf("App.kt" to instrumented.text))
        assertEquals(ExitCode.COMPILATION_ERROR, exit, output)
        val sources = mapOf("src/App.kt" to instrumented)
        val gradleOutput = InProcessKotlin.asGradleOutput(output)
        val failed = ProbeCompileErrors.sitesWithErrors(gradleOutput, sources)
        val nonViable = ProbeCompileErrors.nonViableSites(gradleOutput, sources)

        val texts = probed.associate { "m${it.id}.kt" to InProcessKotlin.mutate(text, it).replaceFirst("package fixture", "package fixture.m${it.id}") }
        val changedOutput = InProcessKotlin.compile(tmp.resolve("sources"), texts).second
        fun compiles(mutant: MutationCandidate) = "m${mutant.id}.kt" !in changedOutput
        assertEquals(emptyList<MutationCandidate>(), probed.filter { it.probeSpec!!.siteId in nonViable && compiles(it) }, gradleOutput)
        val undecided = probed.filter { it.probeSpec!!.siteId in failed - nonViable && compiles(it) }.map { "${it.enclosingScope} ${it.mutation}" }
        assertTrue(undecided.containsAll(listOf("bigByContract minOf", "onlyMutantNeedsCast last", "afterGuard last", "afterAnd last", "afterLocalContract last")), "$undecided\n$gradleOutput")
        // The syntax shows what `ok` proves, so these probes stay out of its way.
        val broken = probed.filter { it.probeSpec!!.siteId in failed }.map { it.enclosingScope }.toSet()
        assertEquals(emptySet<String>(), broken intersect setOf("big", "far", "afterLocal"), gradleOutput)
        assertEquals(setOf("join a - b", "joined listOf(a).first() - b"), probed.filter { it.probeSpec!!.siteId in nonViable }.map { "${it.enclosingScope} ${it.mutation}" }.toSet(), gradleOutput)
    }

    @Test
    fun `operators of the project run only as often as the program calls them`(@TempDir tmp: File) = compare(
        tmp,
        """
        operator fun Boolean.plus(other: Boolean): Boolean = this
        operator fun Boolean.minus(other: Boolean): Boolean { log.append("minus "); return this }
        operator fun Int.plus(b: Boolean): Int = this
        operator fun Int.minus(b: Boolean): Int { log.append("minus "); return this }
        operator fun Int.compareTo(s: String): Int { log.append("compare "); return this - s.length }
        fun flags(a: Boolean, b: Boolean): Boolean = a + b
        fun mixed(a: Int, b: Boolean): Int = a + b
        fun shorter(a: Int, s: String): Boolean = a < s
        fun guarded(on: Boolean, a: Int, s: String): Boolean = on && a < s
        """,
        listOf("flags(true, false)", "mixed(3, true)", "shorter(1, \"abc\")", "guarded(true, 1, \"abc\")"),
        "arithmetic-operator", "comparison-boundary", "logical-operand",
    ) { mutants ->
        for (name in listOf("flags a - b", "mixed a - b", "shorter a <= s", "guarded on")) {
            val spec = mutants.getValue(name).probeSpec!!
            for (call in 0..3) probes.observe("probed", call)[spec.siteId]?.let { assertFalse(CampaignEngine().isObservationEquivalent(spec, it), name) }
        }
    }

    @Test
    fun `an operator with another result type selects the overload of the source mutant`(@TempDir tmp: File) = compare(
        tmp,
        """
        open class Base
        class Derived : Base()
        class Num { operator fun plus(o: Num): Base = Base(); operator fun minus(o: Num): Derived = Derived(); operator fun times(o: Num): Base = Base() }
        fun pick(x: Base) = "base"
        fun pick(x: Derived) = "derived"
        fun pick(x: Int) = "int" + x
        fun argument(a: Num, b: Num): String = pick(a + b)
        fun local(a: Num, b: Num): String { val v = a + b; return pick(v) }
        fun declared(a: Num, b: Num): Base = a + b
        fun small(a: Short, b: Byte): String = pick(a + b)
        """,
        listOf("argument(Num(), Num())", "local(Num(), Num())", "pick(declared(Num(), Num()))", "small(5, 2)"),
        "arithmetic-operator",
    ) { mutants ->
        assertEquals(setOf("declared a - b", "small a - b"), mutants.filterValues { it.probeSpec != null }.keys)
        assertEquals(listOf("derived/", "base/", "base/", "int7/"), changed(mutants.getValue("argument a - b")))
    }

    /** The larger set of replacements of the full profile holds both versions in one `if`, which also widens the type. */
    @Test
    fun `further replacements of an unknown operator need a source build too`() {
        val text = "fun f(a: Num, b: Num) { pick(a * b) }\nfun g(a: Num, b: Num): Base = a * b\nfun h(a: Int, b: Int) { pick(a * b) }"
        val probed = MutationCatalog.discover("App.kt", text, MutationProfile.FULL, includeRules = setOf("arithmetic-operator")).first
            .groupBy({ it.enclosingScope }, { it.probeSpec != null })
        assertEquals(mapOf("f" to listOf(false, false), "g" to listOf(true, true), "h" to listOf(true, true)), probed)
    }

    @Test
    fun `a negation with effects is never pruned`(@TempDir tmp: File) = compare(
        tmp,
        """
        class Flag { operator fun not(): Boolean { log.append("not "); return true } }
        fun check(enabled: Boolean, flag: Flag): Boolean = enabled && !flag
        fun plain(enabled: Boolean, off: Boolean): Boolean = enabled && !off
        """,
        listOf("check(true, Flag())", "plain(true, false)"),
        "logical-operand",
    ) { mutants ->
        fun isPruned(name: String, call: Int) = mutants.getValue(name).probeSpec!!.let { CampaignEngine().isObservationEquivalent(it, probes.observe("probed", call).getValue(it.siteId)) }
        assertFalse(isPruned("check enabled", 0))
        assertTrue(isPruned("plain enabled", 1), "The negation of a Boolean has no effects")
    }

    @Test
    fun `getOrThrow selects the overload of the source mutant`(@TempDir tmp: File) = compare(
        tmp,
        """
        fun pick(x: Any?) = "nullable"
        fun pick(x: String) = "string"
        fun argument(): String = pick(runCatching { "ok" }.getOrNull())
        fun fallback(): String = pick(runCatching { "ok" }.getOrDefault(5))
        fun declared(): String? = runCatching { "ok" }.getOrNull()
        """,
        listOf("argument()", "fallback()", "declared()"),
        "catch-path",
    ) { mutants ->
        assertEquals(setOf("declared getOrThrow()"), mutants.filterValues { it.probeSpec != null }.keys)
        assertEquals("string/", changed(mutants.getValue("argument getOrThrow()"))[0])
        assertEquals("string/", changed(mutants.getValue("fallback getOrThrow()"))[1])
    }

    @Test
    fun `a rethrow selects the overload of the source mutant`(@TempDir tmp: File) = compare(
        tmp,
        """
        fun pick(x: Any?) = "nullable"
        fun pick(x: String) = "string"
        fun load(ok: Boolean): String = if (ok) "ok" else throw IllegalStateException()
        fun argument(ok: Boolean): String = pick(try { load(ok) } catch (e: Exception) { null })
        fun local(ok: Boolean): String { val v = try { load(ok) } catch (e: Exception) { null }; return pick(v) }
        fun lambda(ok: Boolean): String = pick(run { try { load(ok) } catch (e: Exception) { null } })
        fun declared(ok: Boolean): String? = try { load(ok) } catch (e: Exception) { null }
        fun statement(ok: Boolean): String { try { load(ok) } catch (e: Exception) { log.append("caught") }; return "after" }
        fun rethrown(ok: Boolean): String = pick(try { load(ok) } catch (e: Exception) { throw IllegalArgumentException(e) })
        """,
        listOf("argument", "local", "lambda", "declared", "statement", "rethrown").flatMap { listOf("$it(true)", "$it(false)") },
        "catch-path",
    ) { mutants ->
        assertEquals(setOf("declared", "statement", "rethrown"), mutants.values.filter { it.probeSpec != null }.map { it.enclosingScope }.toSet())
        for ((i, name) in listOf("argument", "local.v", "lambda").withIndex()) {
            assertEquals("nullable/", original()[2 * i])
            assertEquals("string/", changed(mutants.getValue("$name { throw e }"))[2 * i], name)
        }
    }

    @Test
    fun `a swapped call with another result type selects the overload of the source mutant`(@TempDir tmp: File) = compare(
        tmp,
        """
        class Queue { fun first(): Any = "ok"; fun last(): String = "ok" }
        class Range { fun first(): Int = 1; fun last(): String = "end" }
        fun pick(x: Any) = "any"
        fun pick(x: String) = "string"
        fun pick(x: Int) = "int"
        fun Any.kind() = "any"
        fun String.kind() = "string"
        fun argument(q: Queue): String = pick(q.first())
        fun local(q: Queue): String { val v = q.first(); return pick(v) }
        fun receiver(q: Queue): String = q.first().kind()
        fun widened(r: Range): String = pick(r.first())
        fun declared(q: Queue): Any = q.first()
        fun library(xs: List<Int>): String = pick(xs.first())
        fun chained(xs: List<Int>): String = pick(xs.filter { it > 1 }.first())
        fun copied(xs: List<Int>): String { val ys = xs; return pick(ys.first()) }
        fun stored(xs: List<Int>): String { val v: Any = xs.first(); return pick(v) }
        """,
        listOf("argument(Queue())", "local(Queue())", "receiver(Queue())", "widened(Range())", "declared(Queue())") +
            listOf("library", "chained", "copied", "stored").map { "$it(listOf(1, 2, 3))" },
        "sequence-end",
    ) { mutants ->
        assertEquals(setOf("declared", "library", "chained", "copied"), mutants.values.filter { it.probeSpec != null }.map { it.enclosingScope }.toSet())
        assertEquals(listOf("any/", "any/", "any/", "int/"), original().take(4))
        for ((i, name) in listOf("argument", "local.v", "receiver", "widened").withIndex()) {
            assertEquals("string/", changed(mutants.getValue("$name last"))[i], name)
        }
    }

    @Test
    fun `only swaps between library functions keep an unknown type`() {
        fun isProbed(file: String): Boolean = MutationCatalog.discover("App.kt", file, MutationProfile.FULL).first
            .filter { it.rule in setOf("sequence-end", "extreme-swap", "quantifier-swap", "sort-order", "method-alternative") }.let { found ->
                assertTrue(found.isNotEmpty(), file)
                found.all { it.probeSpec != null }
            }
        for (file in listOf(
            "fun f(xs: List<Int>?) { pick(xs?.first()) }", "fun f(s: String) { pick(s.first()) }", "fun f() { pick(listOf(1).last()) }",
            "fun f(a: Int) { pick(a.coerceAtLeast(2)) }", "fun f(a: Int) { pick(minOf(a, 2)) }", "import kotlin.math.max\nfun f(a: Int) { pick(max(a, 2)) }",
            "fun f(a: Int) { pick(Math.max(a, 2)) }", "fun f(max: Int) { pick(maxOf(max, 2)) }", "fun f(xs: Sequence<Int>) { pick(xs.any { it > 1 }) }",
            "fun f(o: Order) { if (o.items.any { it > 1 }) log() }", "fun f(o: Order): Int = o.items.first()", "fun f(o: Order) { val n: Int = o.items.first() }",
        )) assertTrue(isProbed(file), file)
        for (file in listOf(
            "fun f(o: Order) { pick(o.items.first()) }", "fun f(o: Order) { val v = o.items.first(); pick(v) }", "class Q { fun f() { pick(first()) } }",
            "fun List<Int>.last(): Any = 1\nfun f(xs: List<Int>) { pick(xs.first()) }", "class List<T> { fun first() = 1 }\nfun f(xs: List<Int>) { pick(xs.first()) }",
            "fun maxOf(a: Int, b: Int): Any = a\nfun f(a: Int) { pick(minOf(a, 2)) }", "import app.max\nfun f(a: Int) { pick(max(a, 2)) }",
            "object Math { fun max(a: Int, b: Int): Any = a }\nfun f(a: Int) { pick(Math.max(a, 2)) }",
            "fun f(xs: List<Int?>) { pick(xs.map { it }) }", "fun f(xs: List<Int>) { var v: Any = 0; v = xs.first(); pick(v) }",
        )) assertFalse(isProbed(file), file)
    }

    @Test
    fun `a smart cast through a local variable survives the probes`(@TempDir tmp: File) = compare(
        tmp,
        """
        interface Shape
        class Circle : Shape
        class Square : Shape
        fun pick(x: Shape) = "shape"
        fun pick(x: Circle) = "circle"
        fun guard(s: Shape): String { val ok = s is Circle; if (!ok) return "none"; return pick(s) }
        fun and(s: Shape, on: Boolean): String { val ok = s is Circle; if (ok && on) return pick(s); return "none" }
        fun negated(s: Shape): String { val bad = s !is Circle; if (bad) return "none"; return pick(s) }
        fun alias(s: Shape): String { val a = s is Circle; val b = a; if (!b) return "none"; return pick(s) }
        fun cast(s: Shape): String { val c = s as? Circle; if (c == null) return "none"; return pick(s) }
        fun unused(s: Shape): String { val ok = s is Circle; if (!ok) return "none"; return "circle" }
        """,
        listOf("guard", "negated", "alias", "cast", "unused").flatMap { listOf("$it(Circle())", "$it(Square())") } + listOf("and(Circle(), true)", "and(Circle(), false)"),
        "remove-not", "guard-outcome", "logical-operator", "logical-operand", "comparison-negation",
    ) { mutants ->
        assertEquals(List(5) { listOf("circle/", "none/") }.flatten() + listOf("circle/", "none/"), original())
        val probed = mutants.values.filter { it.probeSpec != null }.map { "${it.enclosingScope} ${it.rule}" }.toSet()
        assertEquals(setOf("unused remove-not", "unused guard-outcome", "and logical-operand", "and guard-outcome"), probed)
    }

    @Test
    fun `a nullable extension of another file keeps the mutants of a null check`(@TempDir tmp: File) = compare(
        tmp,
        """
        class User { fun isAdult(limit: Int) = true }
        fun check(u: User?): Boolean = u != null && u.isAdult()
        fun guard(u: User?): Boolean { if (u == null) return false; return u.isAdult() }
        """,
        listOf("check(null)", "guard(null)"),
        "logical-operator", "logical-operand", "guard-outcome",
        otherFile = "fun User?.isAdult(): Boolean = true",
    ) { mutants ->
        assertEquals(setOf("check u != null || u.isAdult()", "check u != null", "check u.isAdult()", "guard Unit"), mutants.keys)
        assertEquals(listOf("false/", "false/"), original())
        for ((call, name) in listOf(0 to "check u != null || u.isAdult()", 0 to "check u.isAdult()", 1 to "guard Unit")) {
            assertEquals("true/", changed(mutants.getValue(name))[call], name)
        }
    }

    @Test
    fun `a return to a function further outside is not caught by the new name`(@TempDir tmp: File) = compare(
        tmp,
        "fun outer(xs: List<Int>): Boolean = xs.all { x -> listOf(x).any { if (it < 0) return@all true; false }; false }",
        listOf("outer(listOf(-1))", "outer(listOf(1))"),
        "quantifier-swap",
    ) { mutants ->
        val inner = mutants.values.single { it.mutation == "all" }
        assertEquals("tmtSwapped@", Regex("\\w+@(?=\\{)").find(inner.replacementText)?.value)
        assertEquals(original(), changed(inner), "`any` and `all` do not decide this result")
    }

    @Test
    fun `a function called error may return`(@TempDir tmp: File) = compare(
        tmp,
        """
        fun error(s: String): Int = 0
        fun pick(x: Any) = "any"
        fun pick(x: Int) = "int"
        fun custom(x: String?): String = pick(x ?: error("x"))
        fun standard(x: String?): String = pick(x ?: kotlin.error("x"))
        """,
        listOf("custom(\"a\")", "custom(null)", "standard(\"a\")"),
        "null-fallback",
    ) { mutants ->
        assertEquals(setOf("standard kotlin.error(\"x\")"), mutants.filterValues { it.probeSpec != null }.keys)
        assertEquals(listOf("int/", "int/", "any/"), changed(mutants.getValue("custom error(\"x\")")))
    }

    @Test
    fun `only declarations that a call can reach hide the function error`() {
        fun isDiverging(file: String): Boolean = MutationCatalog.discover("App.kt", file, MutationProfile.TARGETED).first
            .single { it.rule == "null-fallback" }.replacementText.startsWith("(if (true) ")
        val use = "fun f(x: String?) { val v = x ?: error(\"x\"); pick(v) }"
        for (file in listOf(
            use, "import kotlin.error\n$use", "import app.*\n$use", "val error: String? = null\n$use", "enum class E { error }\n$use",
            "class Log { fun error(s: String) = 0 }\n$use", use.replace("error(\"", "kotlin.error(\""), use.replace("error(\"", "TODO(\""),
        )) assertTrue(isDiverging(file), file)
        for (file in listOf(
            "fun error(s: String) = 0\n$use", "import app.error\n$use", "import app.fail as error\n$use", "class error(s: String)\n$use",
            "val error: (String) -> Int = { 0 }\n$use", "val error = { s: String -> 0 }\n$use", "class A { fun error(s: String) = 0\n$use }",
            "class A { companion object { fun error(s: String) = 0 }\n$use }", "open class Log { fun error(s: String) = 0 }\nclass A : Log() { $use }",
            "class Log { fun error(s: String) = 0 }\nfun Log.f(x: String?) { val v = x ?: error(\"x\"); pick(v) }", use.replace("error(\"", "app.error(\""),
        )) assertFalse(isDiverging(file), file)
    }

    @Test
    fun `an integer fallback takes the type of the overload`(@TempDir tmp: File) = compare(
        tmp,
        """
        fun pick(x: Any) = "any"
        fun pick(x: Long) = "long"
        fun literal(x: Int?): String = pick(x ?: 1)
        fun suffixed(x: Long?): String = pick(x ?: 1L)
        fun named(x: Int?, y: Int): String = pick(x ?: y)
        """,
        listOf("literal(null)", "suffixed(null)", "named(null, 1)"),
        "null-fallback",
    ) { mutants ->
        assertEquals(setOf("suffixed 1L", "named y"), mutants.filterValues { it.probeSpec != null }.keys)
        assertEquals("any/", original()[0])
        assertEquals("long/", changed(mutants.getValue("literal 1"))[0])
    }

    /** The test passes, but the mutant did change the program, which the report must not call a missing input. */
    @Test
    fun `an exception of a mutant counts as a change even if the program swallows it`(@TempDir tmp: File) = compare(
        tmp,
        """
        class Box(val n: Int)
        fun ints(a: Int, b: Int): Int = try { a * b } catch (e: ArithmeticException) { 0 }
        fun longs(a: Long, b: Long): Long = try { a * b } catch (e: ArithmeticException) { 0L }
        fun fields(a: Box, b: Box): Int = try { a.n * b.n } catch (e: ArithmeticException) { 0 }
        fun decimals(a: BigDecimal, b: BigDecimal): BigDecimal = try { a * b } catch (e: ArithmeticException) { BigDecimal.ZERO }
        """,
        listOf("ints(5, 0)", "longs(5, 0)", "fields(Box(5), Box(0))", "decimals(BigDecimal(5), BigDecimal(0))"),
        "arithmetic-operator",
    ) { mutants ->
        for ((call, name) in listOf("ints a / b", "longs a / b", "fields a.n / b.n", "decimals a / b").withIndex()) {
            assertEquals(original()[call], replay(mutants.getValue(name), call), name)
            assertTrue(probes.isInfected(), name)
        }
    }

    @Test
    fun `an original that fails in the same way is no change`(@TempDir tmp: File) {
        val source = BroadTargetedProbeEquivalenceTest.harnessed("fun ratio(a: Int, b: Int): Int = a / b", "out += attempt { ratio(5, 0) }")
        val mutant = MutationCatalog.discover("App.kt", source, MutationProfile.FULL).first.single { it.enclosingScope == "ratio" && it.mutation == "a % b" }
        val (exit, output) = InProcessKotlin.compile(tmp, mapOf("App.kt" to ProbeInstrumenter.instrument(source, listOf(mutant)).text.replaceFirst("package fixture", "package fixture.probed")))
        assertEquals(ExitCode.OK, exit, output)
        InProcessKotlin.Runner(tmp).use { runner ->
            assertEquals("ArithmeticException/", runner.replay(mutant.probeSpec!!.siteId, mutant.probeSpec!!.mutantCode, "probed"))
            assertTrue(runner.isActivated() && !runner.isInfected())
        }
    }
}
