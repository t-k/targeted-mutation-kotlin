package tmt.kotlin.ast

import org.jetbrains.kotlin.cli.common.ExitCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.PictRow
import tmt.kotlin.PictTable
import tmt.kotlin.campaign.CampaignEngine
import tmt.kotlin.model.MutationProfile
import java.io.File

/** Executes every row of `verification/pict/operator-probes.tsv`: each operator of the project logs its calls and has a result type of its own. */
class OperatorProbesPictTest {
    @Test
    fun `table contains the required rows`() = PictTable.assertContainsRequiredRows("operator-probes")

    @Test
    fun `a probed operator runs and types like the source code`(@TempDir tmp: File) {
        val rows = PictTable.rows("operator-probes")
        val source = rows.withIndex().joinToString("\n", prefix = "package fixture\n$DECLARATIONS\n", postfix = "\n") { (i, row) -> declaration(i, row) } +
            "object Main {\n@JvmStatic fun run(): String = \"\"\n@JvmStatic fun runOnly(index: Int): String {\nlog.setLength(0)\nreturn when (index) {\n" +
            rows.withIndex().joinToString("\n") { (i, row) -> "$i -> row$i(${arguments(row)})" } + "\nelse -> \"\"\n} + \"/\" + log\n}\n}\n"
        val mutants = MutationCatalog.discover("App.kt", source, MutationProfile.TARGETED, includeRules = setOf("arithmetic-operator", "comparison-boundary")).first
        val byRow = rows.indices.map { i -> mutants.single { it.enclosingScope.substringBefore('.') in setOf("row$i", "helper$i") } }
        assertEquals(rows.filter(::keepsType).map { "$it" }, rows.filterIndexed { i, _ -> byRow[i].probeSpec != null }.map { "$it" })

        val probed = byRow.filter { it.probeSpec != null }
        val texts = mapOf("plain" to source, "probed" to ProbeInstrumenter.instrument(source, probed).text) +
            byRow.withIndex().associate { (i, mutant) -> "mutant$i" to InProcessKotlin.mutate(source, mutant) }
        val (exit, output) = InProcessKotlin.compile(tmp, texts.map { (name, text) -> "$name.kt" to text.replaceFirst("package fixture", "package fixture.$name") }.toMap())
        assertEquals(ExitCode.OK, exit, output)
        InProcessKotlin.Runner(tmp).use { runner ->
            val pruned = mutableSetOf<String>()
            for ((i, row) in rows.withIndex()) {
                val expected = runner.run("plain", i)
                val changed = runner.run("mutant$i", i)
                val spec = byRow[i].probeSpec ?: continue
                assertEquals(expected, runner.trace("probed", i), "$row")
                assertEquals(changed, runner.replay(spec.siteId, spec.mutantCode, "probed", i), "$row")
                if (CampaignEngine().isObservationEquivalent(spec, runner.observe("probed", i).getValue(spec.siteId))) {
                    assertEquals(expected, changed, "$row must not be pruned")
                    pruned.add("$row")
                }
            }
            // Built-in operators are still settled by the trace alone, and only those.
            // The probe for two `Int` operands replays every zero, because it also stands for `/` and `%`.
            val zeroOfInts = rows.filter { it["Operator"] == "arithmetic" && it["Operands"] == "numbers" }.toSet()
            assertEquals((rows - zeroOfInts).filter { keepsType(it) && isBuiltin(it) && it["Result"] == "equal" }.map { "$it" }.toSet(), pruned)
            assertTrue(pruned.isNotEmpty())
        }
    }

    private fun isBuiltin(row: PictRow): Boolean =
        row["Operands"] in setOf("numbers", "small_numbers", "fields") || row["Operator"] == "order" && row["Operands"] == "booleans"

    private fun keepsType(row: PictRow): Boolean =
        row["Operator"] == "order" || row["Operands"] in setOf("numbers", "small_numbers") || row["Position"] in setOf("typed_return", "template")

    private fun types(row: PictRow): Pair<String, String> = when (row["Operands"]) {
        "numbers" -> "Int" to "Int"
        "small_numbers" -> "Short" to "Byte"
        "fields" -> "Box" to "Box"
        "booleans" -> "Boolean" to "Boolean"
        "mixed" -> "Int" to if (row["Operator"] == "order") "String" else "Boolean"
        "nullable" -> "Int?" to "Int?"
        "any" -> "Any" to "Any"
        "project" -> "Money" to "Money"
        else -> error("Unknown operands in $row")
    }

    /** `x + 0` equals `x - 0`, and `1 < 2` equals `1 <= 2`; the operators of the project follow the same rule. */
    private fun arguments(row: PictRow): String {
        val isEqual = row["Result"] == "equal"
        val (a, b) = if (row["Operator"] == "order") (if (isEqual) 1 else 2) to 2 else 5 to if (isEqual) 0 else 2
        fun value(type: String, n: Int, isTrue: Boolean) = when (type) {
            "Box", "Money" -> "$type($n)"
            "Boolean" -> "$isTrue"
            "String" -> "\"" + "x".repeat(n) + "\""
            else -> "$n"
        }
        val (left, right) = types(row)
        return "${value(left, a, isTrue = row["Operator"] != "order" || !isEqual)}, ${value(right, b, isTrue = row["Operator"] == "order" || !isEqual)}"
    }

    private fun declaration(i: Int, row: PictRow): String {
        val (left, right) = types(row)
        val field = if (row["Operands"] == "fields") ".n" else ""
        val expression = "a$field ${if (row["Operator"] == "order") "<" else "+"} b$field"
        val parameters = "(a: $left, b: $right)"
        fun body(statements: String) = "fun row$i$parameters: String { $statements }"
        return when (row["Position"]) {
            "argument" -> body("return pick($expression)")
            "receiver" -> body("return ($expression).kind()")
            "inferred_local" -> body("val v = $expression; return pick(v)")
            "typed_return" -> "fun helper$i$parameters: Any { return $expression }\nfun row$i$parameters: String = pick(helper$i(a, b))"
            "template" -> body("return \"v:\${$expression}\"")
            else -> error("Unknown position in $row")
        }
    }

    private companion object {
        const val DECLARATIONS = """
val log = StringBuilder()
fun <T> logged(name: String, value: T): T { log.append(name); return value }
class Box(val n: Int)
open class Base(val n: Int) { override fun toString() = "b" + n }
class Derived(n: Int) : Base(n)
class Money(val n: Int) {
    operator fun plus(o: Money): Base = logged("+", Base(n + o.n))
    operator fun minus(o: Money): Derived = logged("-", Derived(n - o.n))
    operator fun compareTo(o: Money): Int = logged("<", n - o.n)
}
operator fun Boolean.plus(o: Boolean): Any = logged("+", if (o) "both" else "one")
operator fun Boolean.minus(o: Boolean): String = logged("-", if (o) "none" else "one")
operator fun Int.plus(o: Boolean): Any = logged("+", if (o) "both" else "one")
operator fun Int.minus(o: Boolean): String = logged("-", if (o) "none" else "one")
operator fun Int.compareTo(o: String): Int = logged("<", this - o.length)
operator fun Int?.plus(o: Int?): Any = logged("+", "n" + ((this ?: 0) + (o ?: 0)))
operator fun Int?.minus(o: Int?): String = logged("-", "n" + ((this ?: 0) - (o ?: 0)))
operator fun Int?.compareTo(o: Int?): Int = logged("<", (this ?: 0) - (o ?: 0))
operator fun Any.plus(o: Any): Any = logged("+", "a" + ((this as Int) + (o as Int)))
operator fun Any.minus(o: Any): String = logged("-", "a" + ((this as Int) - (o as Int)))
operator fun Any.compareTo(o: Any): Int = logged("<", (this as Int) - (o as Int))
fun pick(x: Any): String = "any:" + x
fun pick(x: String): String = "string:" + x
fun pick(x: Int): String = "int:" + x
fun pick(x: Boolean): String = "boolean:" + x
fun pick(x: Base): String = "base:" + x
fun pick(x: Derived): String = "derived:" + x
fun Any.kind(): String = "any:" + this
fun String.kind(): String = "string:" + this
fun Base.kind(): String = "base:" + this
fun Derived.kind(): String = "derived:" + this
"""
    }
}
