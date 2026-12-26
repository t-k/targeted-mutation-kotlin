package tmt.kotlin.ast

import org.jetbrains.kotlin.cli.common.ExitCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tmt.kotlin.campaign.CampaignEngine
import tmt.kotlin.campaign.ProbeCompileErrors
import tmt.kotlin.model.MutationCandidate
import tmt.kotlin.model.MutationProfile
import java.io.File

/** Every mutant that is switched on at run time must behave exactly like the changed source code it stands for. */
class BroadTargetedProbeEquivalenceTest {
    /** Functions under test and the calls that run them; small fixtures, because every mutant gets a compiled copy. */
    enum class Fixture(val declarations: String, val calls: String, vararg val rules: String) {
        LOGIC(
            """
            fun mark(name: String, value: Boolean): Boolean { log.append(name); return value }
            fun and(a: Boolean, b: Boolean): Boolean = mark("a", a) && mark("b", b)
            fun or(a: Boolean, b: Boolean): Boolean = mark("a", a) || mark("b", b)
            fun jumpAnd(a: Boolean, s: String?): Boolean { val r = a && (s ?: return true).length > 1; return r }
            fun jumpOr(a: Boolean, s: String?): Boolean { val r = a || (s ?: return true).length > 1; return r }
            fun guarded(s: String?, on: Boolean): Boolean = on && s != null
            fun chained(s: String?, on: Boolean): Boolean = s != null && s.length > 2 && on
            fun chainedOr(s: String?, on: Boolean): Boolean = s == null || s.length > 2 || on
            inline fun inlined(a: Boolean, test: () -> Boolean): Boolean = a && test()
            fun threeAnd(a: Boolean, b: Boolean, c: Boolean): Boolean = a && b && c
            fun threeOr(a: Boolean, b: Boolean, c: Boolean): Boolean = a || b || c
            fun threeAndInPlace(a: Boolean, b: Boolean, s: String?): Boolean = a && b && !s.isNullOrEmpty()
            fun threeOrInPlace(a: Boolean, b: Boolean, s: String?): Boolean = a || b || s.isNullOrEmpty()
            fun not(a: Boolean): Boolean = !a
            fun neither(a: Boolean, b: Boolean): Boolean = !(a || b)
            """,
            """
            for (a in listOf(false, true)) {
                for (b in listOf(false, true)) {
                    out += attempt { and(a, b) }; out += attempt { or(a, b) }; out += attempt { not(a) }; out += attempt { neither(a, b) }
                    out += attempt { inlined(a) { mark("i", b) } }
                    for (c in listOf(false, true)) { out += attempt { threeAnd(a, b, c) }; out += attempt { threeOr(a, b, c) } }
                    for (s in listOf("", "x")) { out += attempt { threeAndInPlace(a, b, s) }; out += attempt { threeOrInPlace(a, b, s) } }
                }
                for (s in listOf(null, "x", "long")) {
                    out += attempt { jumpAnd(a, s) }; out += attempt { jumpOr(a, s) }; out += attempt { guarded(s, a) }
                    out += attempt { chained(s, a) }; out += attempt { chainedOr(s, a) }
                }
            }
            """,
            "logical-operator", "logical-operand", "remove-not", "comparison-negation", "comparison-boundary", "integer-threshold",
        ),
        VALUES(
            """
            class Money(val cents: Int) {
                operator fun plus(other: Money) = Money(cents + other.cents)
                operator fun minus(other: Money) = Money(cents - other.cents)
            }
            data class User(val name: String?, val age: Int)
            fun ints(a: Int, b: Int): Int = a * b + a - b
            fun mixed(a: Float, b: Int, c: Long): Float = a * b + c
            fun money(a: Money, b: Money): Int = (a + b).cents
            fun decimals(a: BigDecimal, b: Int): BigDecimal = a * BigDecimal(b) - BigDecimal.ONE
            fun fields(u: User, v: User): Int = u.age + v.age
            fun listMinus(xs: List<Int>, x: Int): List<Int> = xs + x
            val timeout: Long get() = 60 * 2 * 1000
            fun later(a: java.time.LocalDate, b: java.time.LocalDate): Boolean = a > b
            fun older(u: User, v: User): Boolean = u.age >= v.age
            fun wide(a: Int, b: Long): Boolean = a < b
            fun nan(a: Double, b: Double): Boolean = a <= b
            fun shorts(a: Short, b: Byte): Int = a + b
            fun ratio(u: User, v: User): Int = u.age / v.age
            fun rest(u: User, v: User): Int = u.age % v.age
            fun share(a: BigDecimal, b: BigDecimal): BigDecimal = a / b
            """,
            """
            val us = listOf(User("a", 3), User(null, 9))
            out += attempt { ints(7, 3) }; out += attempt { ints(0, 3) }; out += attempt { mixed(16777216f, 16777217, 100000000L) }; out += attempt { money(Money(5), Money(2)) }
            out += attempt { decimals(BigDecimal("2.5"), 4) }; out += attempt { fields(us[0], us[1]) }; out += attempt { listMinus(listOf(1, 2), 2) }
            out += attempt { money(Money(5) - Money(2), Money(1)) }; out += attempt { timeout }
            for (d in 1L..3L) { out += attempt { later(java.time.LocalDate.ofEpochDay(d), java.time.LocalDate.ofEpochDay(2)) } }
            for (u in us) { out += attempt { older(u, us[0]) }; out += attempt { older(us[0], u) } }
            for (n in 1..3) { out += attempt { wide(n, 2L) } }
            for (x in listOf(1.0, 2.0, 3.0, Double.NaN)) { out += attempt { nan(x, 2.0) } }
            out += attempt { shorts(5, 2) }
            for (n in listOf(1, 0)) {
                out += attempt { ratio(User("n", 10), User("d", n)) }; out += attempt { rest(User("n", 10), User("d", n)) }
                out += attempt { share(BigDecimal.TEN, BigDecimal(n)) }
            }
            """,
            "arithmetic-operator", "comparison-boundary", "comparison-negation",
        ),
        CALLS(
            """
            data class User(val name: String?, val age: Int)
            fun extremes(a: Int, b: Int): String = "${'$'}{minOf(a, b)} ${'$'}{max(a, b)} ${'$'}{a.coerceAtLeast(b)}"
            fun qualified(a: Int, b: Int): String = "${'$'}{kotlin.math.min(a, b)} ${'$'}{Math.max(a, b)}"
            fun extremeOf(us: List<User>): Int? = us.maxByOrNull { it.age }?.age
            fun ascending(xs: List<Int>): List<Int> = xs.sorted()
            fun order(us: List<User>): String = "${'$'}{us.sortedBy { it.age }.map { it.age }} ${'$'}{us.sortedWith(compareBy { it.age })}"
            fun orderWith(us: List<User>, c: Comparator<User>): Int = us.sortedWith(c).first().age
            fun orderSafe(us: List<User>?, c: Comparator<User>): String = "" + us?.sortedWith(c)?.map { it.age }
            fun inPlace(xs: MutableList<Int>): List<Int> { xs.sort(); return xs }
            fun anyAbove(xs: List<Int>, limit: Int): Boolean = xs.any { it > limit }
            fun allBetween(xs: List<Int>, limit: Int): Boolean = xs.all { x -> x > limit && x < 100 }
            fun ends(xs: List<Int>): String = "${'$'}{xs.first()} ${'$'}{xs.lastOrNull()} ${'$'}{xs.indexOf(2)} ${'$'}{xs.find { it > 1 }}"
            fun labeledAny(xs: List<Int>): Boolean = xs.any { if (it < 0) return@any true; it > 3 }
            fun labeledFind(xs: List<Int>): Int? = xs.find { if (it < 0) return@find true; it > 3 }
            fun sameLabel(xs: List<List<Int>>): Boolean = xs.any { ys -> if (ys.isEmpty()) return@any true; ys.any { if (it < 0) return@any true; it > 3 } }
            fun crossedLabel(xs: List<Int>): Boolean = xs.any { x -> listOf(x, 9).all { y -> if (y < 0) return@any true; y > 3 } }
            fun bothLabels(xs: List<Int>): Boolean = xs.all { x -> listOf(x, 2).any { if (it < 0) return@all true; if (it > 5) return@any false; it > 3 } }
            fun all(xs: List<Int>): Boolean { xs.any { if (it < 0) return@all true; false }; return false }
            fun nestedEnds(xs: List<List<Int>>): Int = xs.first().last() * xs.sortedBy { it.first() }.last().first()
            """,
            """
            val us = listOf(User("a", 3), User(null, 9), User("c", 5))
            out += attempt { qualified(2, 8) }; out += attempt { qualified(4, 4) }; out += attempt { orderSafe(us, compareBy { it.age }) }; out += attempt { orderSafe(null, compareBy { it.age }) }
            for (xs in listOf(listOf(-1, 1), listOf(4, -1, 5), listOf(1), listOf(5, 6))) {
                out += attempt { labeledAny(xs) }; out += attempt { labeledFind(xs) }; out += attempt { crossedLabel(xs) }
                out += attempt { bothLabels(xs) }; out += attempt { all(xs) }
                out += attempt { sameLabel(listOf(xs)) }; out += attempt { sameLabel(listOf(xs, listOf())) }; out += attempt { sameLabel(listOf(xs, listOf(5))) }
            }
            out += attempt { extremes(2, 8) }; out += attempt { extremes(4, 4) }; out += attempt { extremeOf(us) }; out += attempt { order(us) }
            out += attempt { orderWith(us, compareBy { it.age }) }; out += attempt { inPlace(mutableListOf(3, 1, 2)) }
            for (xs in listOf(listOf(5, 1), listOf(5, 6), listOf(2), listOf(200))) { out += attempt { anyAbove(xs, 2) }; out += attempt { allBetween(xs, 2) } }
            for (xs in listOf(listOf(4, 2, 9, 2), listOf(2))) { out += attempt { ends(xs) }; out += attempt { ascending(xs) } }
            out += attempt { nestedEnds(listOf(listOf(5, 6), listOf(1, 9))) }
            """,
            "extreme-swap", "sort-order", "quantifier-swap", "sequence-end",
        ),
        FALLBACKS(
            """
            fun lookup(key: Int): String? { log.append("L").append(key); return if (key > 0) "v" + key else null }
            fun fallback(key: Int): String = lookup(key) ?: "none"
            fun plainFallback(s: String?): String = s ?: "none"
            fun echo(s: String?): String? { return s }
            fun fallbackReturn(key: Int): Int { val v = lookup(key) ?: return -1; return v.length }
            fun fallbackSmart(s: String?): Int { s ?: return -1; return s.length }
            fun fallbackThrow(s: String?): Int { val v = s ?: error("missing"); return v.length * s.length }
            fun nullable(key: Int): String? { val v = lookup(key); return v?.uppercase() }
            fun nullableBody(key: Int): List<String>? = if (key > 0) listOf("x") else null
            fun optional(key: Int): Optional<String> = Optional.of("o" + key)
            fun eitherOptional(key: Int): Optional<String> = if (key > 0) Optional.of("found") else Optional.empty()
            fun translate(s: String): Int = try { s.toInt() } catch (e: NumberFormatException) { throw IllegalStateException(e) }
            fun parse(s: String): Int = try { s.toInt() } catch (e: NumberFormatException) { log.append("caught"); -1 }
            fun parseQuietly(s: String): Int? = runCatching { s.toInt() }.getOrNull()
            fun parseOr(s: String): Int { try { return s.toInt() } catch (e: Exception) { } ; return 7 }
            fun guard(x: Int): Int { if (x < 0) return 0; return x * 2 }
            fun guardBlock(x: Int): Int { if (x < 0) { log.append("neg"); throw IllegalArgumentException("neg") }; log.append("ok"); return x }
            fun guardNull(s: String?): String { if (s == null) return "null"; return "s=" + s.length }
            fun nullTest(s: String?): Boolean = s != null
            """,
            """
            for (key in 0..1) {
                out += attempt { fallback(key) }; out += attempt { fallbackReturn(key) }; out += attempt { nullable(key) }
                out += attempt { nullableBody(key) }; out += attempt { optional(key) }; out += attempt { eitherOptional(key) }
            }
            for (s in listOf(null, "abc")) {
                out += attempt { plainFallback(s) }; out += attempt { echo(s) }
                out += attempt { fallbackSmart(s) }; out += attempt { fallbackThrow(s) }; out += attempt { guardNull(s) }; out += attempt { nullTest(s) }
            }
            for (s in listOf("12", "zz")) { out += attempt { parse(s) }; out += attempt { translate(s) }; out += attempt { parseQuietly(s) }; out += attempt { parseOr(s) } }
            for (x in listOf(-4, 4)) { out += attempt { guard(x) }; out += attempt { guardBlock(x) } }
            """,
            "null-fallback", "optional-empty", "catch-path", "guard-outcome",
        ),
        ;

        val source: String = harnessed(declarations, calls)

        /** The harness itself is not under test. */
        val candidates: List<MutationCandidate> =
            MutationCatalog.discover("App.kt", source, MutationProfile.TARGETED).first.filter { it.span.startOffset < source.indexOf(HARNESS) }
    }

    @ParameterizedTest
    @EnumSource(Fixture::class)
    fun `switched mutants behave like source mutants`(fixture: Fixture, @TempDir tmp: File) {
        val source = fixture.source
        val probed = fixture.candidates.filter { it.probeSpec != null }
        assertEquals(emptySet<String>(), fixture.rules.toSet() - probed.map { it.rule }.toSet())
        val instrumented = ProbeInstrumenter.instrument(source, probed)
        assertEquals(emptyList<MutationCandidate>(), probed.filter { it.probeSpec!!.siteId !in instrumented.siteIds }, "One build must hold all probes")
        val texts = mapOf("plain" to source, "probed" to instrumented.text) + probed.mapIndexed { i, c -> "mutant$i" to InProcessKotlin.mutate(source, c) }
        val (exit, output) = InProcessKotlin.compile(tmp, texts.map { (name, text) -> "$name.kt" to text.replaceFirst("package fixture", "package fixture.$name") }.toMap())
        assertEquals(ExitCode.OK, exit, output.lines().filter { "error:" in it }.joinToString("\n"))

        InProcessKotlin.Runner(tmp).use { runner ->
            val expected = runner.run("plain")
            assertEquals(expected, runner.run("probed"))
            assertEquals(expected, runner.trace("probed"), "Tracing must not disturb the program")
            assertEquals(instrumented.siteIds, runner.observe("probed").keys, "The fixture reaches every site")
            val differences = probed.mapIndexedNotNull { i, candidate ->
                val spec = candidate.probeSpec!!
                val switched = runner.replay(spec.siteId, spec.mutantCode, "probed")
                val changed = runner.run("mutant$i")
                val problem = when {
                    switched != changed -> "differs from the source mutant"
                    !runner.isActivated() -> "was not activated"
                    changed == expected && candidate.rule !in setOf("integer-threshold", "comparison-boundary") -> "changes nothing"
                    else -> null
                }
                problem?.let { "${candidate.span.startLine} ${candidate.rule}: ${candidate.expression} -> ${candidate.mutation} $it\n  $switched\n  $changed" }
            }
            assertEquals(emptyList<String>(), differences)
            verifyPruning(runner, probed, fixture.rules.toSet(), attempts = expected.count { it == '|' } + 1)
        }
    }

    /** With a test suite of only one call, a mutant that the trace rules out without a run must indeed change nothing. */
    private fun verifyPruning(runner: InProcessKotlin.Runner, probed: List<MutationCandidate>, rules: Set<String>, attempts: Int) {
        val engine = CampaignEngine()
        val pruned = mutableSetOf<String>()
        for (index in 0 until attempts) {
            val observations = runner.observe("probed", index)
            val expected = runner.run("probed", index)
            for (candidate in probed) {
                val spec = candidate.probeSpec!!
                val seen = observations[spec.siteId] ?: continue
                if (candidate.enclosingScope in setOf("ratio", "rest", "share") && candidate.rule == "arithmetic-operator") {
                    assertEquals(1L, seen.hitCount, "call $index: $candidate")
                    if (expected.contains("ArithmeticException")) {
                        assertTrue(seen.observedNaN, "call $index: $candidate")
                        assertFalse(engine.isObservationEquivalent(spec, seen))
                    }
                }
                val equivalent = engine.isObservationEquivalent(spec, seen)
                if (spec.mutantCode == "ret:null") assertFalse(equivalent, "call $index: $candidate")
                if (!equivalent) continue
                pruned.add(candidate.rule)
                assertEquals(expected, runner.replay(spec.siteId, spec.mutantCode, "probed", index), "call $index: $candidate\n$seen")
            }
        }
        assertEquals(emptySet<String>(), rules - pruned - NEVER_PRUNED)
    }

    /** The probe changes one operator of the syntax tree, so the text of the source mutant must not regroup its neighbours. */
    @Test
    fun `source mutants keep the grouping of the original`() {
        fun replaced(expression: String, inner: String, mutation: String): String {
            val source = "val r = $expression"
            val candidate = MutationCatalog.discover("App.kt", source, MutationProfile.FULL).first.single { it.expression == inner && it.mutation == mutation }
            return InProcessKotlin.mutate(source, candidate).removePrefix("val r = ")
        }
        assertEquals("(a || b) && c", replaced("a && b && c", "a && b", "a || b"))
        assertEquals("((a && b) || c)", replaced("a && b && c", "a && b && c", "a && b || c"))
        assertEquals("((a || b) && c)", replaced("a || b || c", "a || b || c", "a || b && c"))
        assertEquals("(2 + 3) * 4", replaced("2 * 3 * 4", "2 * 3", "2 + 3"))
        assertEquals("2 / 3 * 4", replaced("2 * 3 * 4", "2 * 3", "2 / 3"))
    }

    @Test
    fun `every rule of the default profile is compared`() {
        val compared = Fixture.entries.flatMap { it.rules.toList() }.toSet()
        // These two had probes before and are compared by other tests.
        assertEquals(MutationCatalog.TARGETED_RULES - setOf("float-threshold", "comparison-margin"), compared)
    }

    @Test
    fun `only mutants that could change a smart cast or an inferred type have no probe`() {
        val sourceOnly = Fixture.entries.flatMap { it.candidates }.filter { it.probeSpec == null }.map { "${it.rule}: ${it.expression} -> ${it.mutation}" }
        assertEquals(
            listOf(
                "comparison-negation: s != null -> s == null",
                "logical-operator: s != null && s.length > 2 -> s != null || s.length > 2",
                "logical-operand: s != null && s.length > 2 -> s.length > 2",
                "comparison-negation: s == null -> s != null",
                "logical-operator: s == null || s.length > 2 -> s == null && s.length > 2",
                "logical-operand: s == null || s.length > 2 -> s.length > 2",
                "arithmetic-operator: cents + other.cents -> cents - other.cents",
                "arithmetic-operator: cents - other.cents -> cents + other.cents",
                "arithmetic-operator: a + b -> a - b",
                "arithmetic-operator: a * BigDecimal(b) -> a / BigDecimal(b)",
                "quantifier-swap: any -> all",
                "sequence-end: last -> first",
                "sequence-end: first -> last",
                "sequence-end: first -> last",
                "comparison-negation: s == null -> s != null",
                "guard-outcome: return \"null\" -> Unit",
            ),
            sourceOnly,
        )
    }

    @Test
    fun `mutants that cannot compile are recognized in the shared build`(@TempDir tmp: File) {
        val text = """
            package fixture
            class Tag(val name: String) { operator fun plus(other: Tag) = Tag(name + other.name) }
            class Queue(private val xs: List<Int>) { fun first(offset: Int = 0): Int = xs.first() + offset }
            fun join(a: Tag, b: Tag): Tag = a + b
            fun names(a: Tag, b: Tag): String = a.name + b.name
            fun head(q: Queue): Int = q.first()
            fun nested(q: Queue, r: Queue): Int = q.first(r.first())
            fun ok(a: Int, b: Int): Int = a + b
        """.trimIndent()
        val mutants = MutationCatalog.discover("src/App.kt", text, MutationProfile.TARGETED).first.filter { it.probeSpec != null }
        val instrumented = ProbeInstrumenter.instrument(text, mutants)
        val (exit, output) = InProcessKotlin.compile(tmp, mapOf("App.kt" to instrumented.text))
        assertEquals(ExitCode.COMPILATION_ERROR, exit, output)
        val sources = mapOf("src/App.kt" to instrumented)
        val gradleOutput = InProcessKotlin.asGradleOutput(output)
        val nonViable = ProbeCompileErrors.nonViableSites(gradleOutput, sources)
        assertEquals(ProbeCompileErrors.sitesWithErrors(gradleOutput, sources), nonViable, gradleOutput)
        val changed = mutants.associate { "m${it.id}.kt" to InProcessKotlin.mutate(text, it).replaceFirst("package fixture", "package fixture.m${it.id}") }
        val changedOutput = InProcessKotlin.compile(tmp.resolve("changed"), changed).second
        for (mutant in mutants) {
            assertEquals("m${mutant.id}.kt" in changedOutput, mutant.probeSpec!!.siteId in nonViable, "$mutant\n$gradleOutput")
        }
        assertTrue(nonViable.size in 1 until mutants.size)
        // Without the rejected probes the build succeeds.
        val rest = ProbeInstrumenter.instrument(text, mutants.filter { it.probeSpec!!.siteId !in nonViable })
        val (secondExit, secondOutput) = InProcessKotlin.compile(tmp.resolve("rest"), mapOf("App.kt" to rest.text))
        assertEquals(ExitCode.OK, secondExit, secondOutput)
    }

    /** A probe in tail position would turn the loop into real recursion, which fails the unchanged tests with a stack overflow. */
    @ParameterizedTest
    @EnumSource(MutationProfile::class, names = ["TARGETED", "FULL"])
    fun `tail recursion stays a loop in the shared build`(profile: MutationProfile, @TempDir tmp: File) {
        val source = harnessed(
            """
            class Node(val key: Int, val next: Node?)
            fun findLast(n: Node?, k: Int): Node? = null
            fun first(n: Node): Node? = n
            tailrec fun find(n: Node?, k: Int): Node? { if (n == null) return null; if (n.key == k) return n; return find(n.next, k) }
            tailrec fun walk(n: Node, k: Int): Node? { return if (n.key == k) n else walk(n.next ?: return null, k) }
            tailrec fun elvis(n: Node, k: Int): Node? { return n.takeIf { it.key == k } ?: elvis(n.next ?: return null, k) }
            tailrec fun last(n: Node): Node? = if (n.next == null) n else last(n.next)
            tailrec fun optional(n: Int): Optional<Int> = if (n == 0) Optional.of(n) else optional(n - 1)
            tailrec fun and(n: Int, stop: Int): Boolean = n != stop && and(n - 1, stop)
            tailrec fun or(n: Int, stop: Int): Boolean { return n == stop || or(n - 1, stop) }
            tailrec fun andInPlace(n: Node?, k: Int): Boolean = n != null && andInPlace(n.next, k)
            tailrec fun count(n: Int, sum: Int): Int = if (n == 0) sum else count(n - 1, sum + 1)
            tailrec fun unit(n: Int) { if (n == 0) return; log.setLength(0); unit(n - 1) }
            """,
            """
            // The deep calls come first; recording every step of them would take minutes.
            for (size in listOf($TAIL_CALLS, 5)) {
                var head: Node? = null
                for (key in 1..size) head = Node(key, head)
                out += attempt { find(head, 1)?.key }; out += attempt { walk(head!!, 1)?.key }; out += attempt { elvis(head!!, 1)?.key }
                out += attempt { optional(size) }; out += attempt { last(head!!)?.key }; out += attempt { and(size, 0) }; out += attempt { or(size, 0) }
                out += attempt { andInPlace(head, 1) }; out += attempt { count(size, 0) }; out += attempt { unit(size) }
            }
            """,
        )
        val mutants = MutationCatalog.discover("App.kt", source, profile).first.filter { it.span.startOffset < source.indexOf(HARNESS) }
        val waves = mutableListOf<InstrumentedSource>()
        var rest = mutants.filter { it.probeSpec != null }
        while (rest.isNotEmpty()) {
            val wave = ProbeInstrumenter.instrument(source, rest).also(waves::add)
            rest = rest.filter { it.probeSpec!!.siteId !in wave.siteIds }
        }
        // Mutants of the recursive expression itself. Most others, also those without the check before the call, never stop.
        val rules = setOf("optional-empty", "null-fallback", "logical-operator", "logical-operand")
        val switched = mutants.filter { it.probeSpec != null && it.rule in rules && it.mutantTag != "logic:rhs" }
        val texts = mapOf("plain" to source) + waves.mapIndexed { i, wave -> "wave$i" to wave.text } + switched.mapIndexed { i, c -> "mutant$i" to InProcessKotlin.mutate(source, c) }
        val (exit, output) = InProcessKotlin.compile(tmp, texts.map { (name, text) -> "$name.kt" to text.replaceFirst("package fixture", "package fixture.$name") }.toMap())
        assertEquals(ExitCode.OK, exit, output)
        InProcessKotlin.Runner(tmp).use { runner ->
            val expected = runner.run("plain")
            for (i in waves.indices) assertEquals(expected, runner.run("wave$i"))
            val calls = expected.count { it == '|' } + 1
            val shallow = calls / 2 until calls
            for (i in waves.indices) for (call in shallow) assertEquals(runner.run("plain", call), runner.trace("wave$i", call))
            switched.forEachIndexed { i, mutant ->
                val spec = mutant.probeSpec!!
                val wave = waves.indexOfFirst { spec.siteId in it.siteIds }
                for (call in shallow) assertEquals(runner.run("mutant$i", call), runner.replay(spec.siteId, spec.mutantCode, "wave$wave", call), "$mutant")
            }
        }
        // Non-recursive inner expressions are still eligible for the shared build.
        assertTrue(mutants.any { it.rule == "arithmetic-operator" && it.enclosingScope == "count" && it.probeSpec != null })
        val withoutProbe = mutants.filter { it.probeSpec == null && it.rule in rules }.map { "${it.enclosingScope} ${it.rule} -> ${it.mutation}" }.toSet()
        assertEquals(
            setOf("find", "walk", "elvis", "last").map { "$it optional-empty -> null" }.toSet() +
                setOf(
                    "optional optional-empty -> java.util.Optional.empty()",
                    "elvis null-fallback -> elvis(n.next ?: return null, k)",
                    "and logical-operator -> n != stop || and(n - 1, stop)",
                    "or logical-operator -> n == stop && or(n - 1, stop)",
                    "and logical-operand -> n != stop", "and logical-operand -> and(n - 1, stop)",
                    "or logical-operand -> n == stop", "or logical-operand -> or(n - 1, stop)",
                    "andInPlace logical-operator -> n != null || andInPlace(n.next, k)",
                    "andInPlace logical-operand -> n != null", "andInPlace logical-operand -> andInPlace(n.next, k)",
                ),
            withoutProbe,
        )
    }

    /** The name of a function does not tell what it does, and any `List` may be an implementation of the project. */
    @Test
    fun `the trace never runs a mutant that may have effects`(@TempDir tmp: File) {
        val source = harnessed(
            """
            fun min(a: Int, b: Int): Int { log.append("min "); return if (a < b) a else b }
            fun max(a: Int, b: Int): Int { log.append("max "); return a }
            fun minOf(a: Int, b: Int): Int { log.append("minOf "); return if (a < b) a else b }
            fun maxOf(a: Int, b: Int): Int { log.append("maxOf "); return a }
            fun Int.coerceAtLeast(b: Int): Int { log.append("least "); return maxOf(this, b) }
            fun Int.coerceAtMost(b: Int): Int { log.append("most "); return minOf(this, b) }
            fun String.first(): Char { log.append("first "); return this[0] }
            fun String.last(): Char { log.append("last "); return this[length - 1] }
            class Loud(private val xs: List<Int>) : AbstractList<Int>() {
                override val size: Int get() { log.append("size "); return xs.size }
                override fun get(index: Int): Int { log.append("get").append(index).append(' '); return xs[index] }
            }
            fun choose(a: Int, b: Int): String = "${'$'}{min(a, b)} ${'$'}{max(a, b)} ${'$'}{minOf(a, b)} ${'$'}{maxOf(a, b)} ${'$'}{a.coerceAtLeast(b)} ${'$'}{a.coerceAtMost(b)}"
            fun shadowed(a: Int, b: Int) = Math.min(a, b)
            fun ends(s: String): String = "${'$'}{s.first()}${'$'}{s.last()}"
            fun ends(xs: List<Int>): Int { val a: Int = xs.first(); val b: Int = xs.last(); return a + b }
            """,
            "out += attempt { choose(3, 3) }; out += attempt { shadowed(3, 3) }; out += attempt { ends(\"aa\") }; out += attempt { ends(Loud(listOf(4, 5, 4))) }",
        ).replace("import kotlin.math.max\nimport java.lang.Math\n", "")
        val mutants = MutationCatalog.discover("App.kt", source, MutationProfile.TARGETED).first.filter { it.rule in setOf("extreme-swap", "sequence-end") }
        assertTrue(mutants.size >= 9 && mutants.all { it.probeSpec != null }, "$mutants")
        val instrumented = ProbeInstrumenter.instrument(source, mutants)
        val texts = mapOf("plain" to source, "probed" to instrumented.text)
        val otherFile = """
            object Math {
                fun min(a: Int, b: Int): Int { log.append("Math.min "); return a }
                fun max(a: Int, b: Int): Int { log.append("Math.max "); return a }
            }
        """.trimIndent()
        val (exit, output) = InProcessKotlin.compile(tmp, texts.flatMap { (name, text) ->
            listOf("$name.kt" to text.replaceFirst("package fixture", "package fixture.$name"), "${name}Math.kt" to "package fixture.$name\n$otherFile")
        }.toMap())
        assertEquals(ExitCode.OK, exit, output)
        InProcessKotlin.Runner(tmp).use { runner ->
            assertEquals(runner.run("plain"), runner.trace("probed"))
            val observations = runner.observe("probed")
            for (mutant in mutants) {
                assertFalse(CampaignEngine().isObservationEquivalent(mutant.probeSpec!!, observations.getValue(mutant.probeSpec!!.siteId)), "$mutant")
            }
        }
    }

    /** `!x` may call a `not` of the project, which is no negation that a second `!` could undo. */
    @Test
    fun `only the negation of a Boolean is probed`(@TempDir tmp: File) {
        val text = """
            package fixture
            class Flag(var calls: Int = 0) { operator fun not(): Boolean { calls++; return false } }
            class Box(val flag: Flag, val on: Boolean)
            fun declared(x: Flag): Any = !x
            fun field(box: Box): Any = !box.flag
            fun known(x: Boolean): Any = !x
            fun fieldKnown(box: Box): Any = !box.on
        """.trimIndent()
        val mutants = MutationCatalog.discover("src/App.kt", text, MutationProfile.TARGETED).first.filter { it.rule == "remove-not" }.associateBy { it.enclosingScope }
        assertEquals(setOf("declared", "field", "known", "fieldKnown"), mutants.keys)
        assertEquals(null, mutants.getValue("declared").probeSpec)
        val instrumented = ProbeInstrumenter.instrument(text, mutants.values.toList())
        val output = InProcessKotlin.asGradleOutput(InProcessKotlin.compile(tmp, mapOf("App.kt" to instrumented.text)).second)
        val sources = mapOf("src/App.kt" to instrumented)
        // The compiler decides about types that the syntax does not show, and the source mutant is still to be built.
        assertEquals(setOf(mutants.getValue("field").probeSpec!!.siteId), ProbeCompileErrors.sitesWithErrors(output, sources), output)
        assertEquals(emptySet<Int>(), ProbeCompileErrors.nonViableSites(output, sources), output)
    }

    /** The probe types a literal operand on its own, but `a - 1` can still pick `minus(Long)`. */
    @Test
    fun `a rejected arithmetic probe does not condemn a source mutant that compiles`(@TempDir tmp: File) {
        val text = """
            package fixture
            class Num(val v: Long) {
                operator fun plus(other: Int) = Num(v + other)
                operator fun minus(other: Long) = Num(v - other)
                operator fun minus(other: String) = Num(v - other.length)
            }
            fun next(a: Num): Num = a + 1
        """.trimIndent()
        val mutant = MutationCatalog.discover("src/App.kt", text, MutationProfile.TARGETED).first.single { it.enclosingScope == "next" }
        val instrumented = ProbeInstrumenter.instrument(text, listOf(mutant))
        val output = InProcessKotlin.asGradleOutput(InProcessKotlin.compile(tmp.resolve("probe"), mapOf("App.kt" to instrumented.text)).second)
        val sources = mapOf("src/App.kt" to instrumented)
        assertEquals(setOf(mutant.probeSpec!!.siteId), ProbeCompileErrors.sitesWithErrors(output, sources), output)
        assertEquals(ExitCode.OK, InProcessKotlin.compile(tmp.resolve("source"), mapOf("App.kt" to InProcessKotlin.mutate(text, mutant))).first)
        assertEquals(emptySet<Int>(), ProbeCompileErrors.nonViableSites(output, sources), output)
    }

    internal companion object {
        const val TAIL_CALLS = 150_000

        fun harnessed(declarations: String, calls: String): String =
            "package fixture\nimport java.math.BigDecimal\nimport java.util.Optional\nimport kotlin.math.max\nimport java.lang.Math\nval log = StringBuilder()\n" +
                declarations.trimIndent() + "\n" + HARNESS + calls.trimIndent() + "\nreturn out.joinToString(\"|\")\n}\n}\n"

        /** Either the value always changes, or a trace cannot tell the effects of the skipped or repeated code. */
        val NEVER_PRUNED = setOf("optional-empty", "comparison-negation", "remove-not", "catch-path", "guard-outcome", "quantifier-swap", "sort-order", "sequence-end")

        const val HARNESS = """
var only = -1
var attempts = 0
fun <T> attempt(body: () -> T): String {
    if (only >= 0 && attempts++ != only) return ""
    log.setLength(0)
    val result = try { "" + body() } catch (e: Exception) { e.javaClass.simpleName }
    return result + "/" + log
}
object Main {
@JvmStatic fun runOnly(index: Int): String { only = index; attempts = 0; return try { run() } finally { only = -1 } }
@JvmStatic fun run(): String {
val out = mutableListOf<String>()
"""
    }
}
