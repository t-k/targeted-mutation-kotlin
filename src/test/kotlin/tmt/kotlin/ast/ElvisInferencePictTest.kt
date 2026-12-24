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

/** Executes every row of `verification/pict/elvis-inference.tsv`: overloads show which type the compiler inferred for `left ?: right`. */
class ElvisInferencePictTest {
    @Test
    fun `table contains the required rows`() = PictTable.assertContainsRequiredRows("elvis-inference")

    @Test
    fun `a probed fallback selects the same overloads as the source mutant`(@TempDir tmp: File) {
        val rows = PictTable.rows("elvis-inference")
        val source = rows.withIndex().joinToString("\n", prefix = "package fixture\n$OVERLOADS\n", postfix = "\n") { (i, row) -> declaration(i, row) } +
            "object Main {\n@JvmStatic fun run(): String = \"\"\n@JvmStatic fun runOnly(index: Int): String = when (index) {\n" +
            rows.withIndex().joinToString("\n") { (i, row) -> "$i -> row$i(${if (row["Input"] == "absent") "null" else "5"}, 7)" } + "\nelse -> \"\"\n}\n}\n"
        val mutants = MutationCatalog.discover("App.kt", source, MutationProfile.TARGETED, includeRules = setOf("null-fallback")).first
        val byRow = rows.indices.map { i -> mutants.single { it.enclosingScope.substringBefore('.') in setOf("row$i", "helper$i") } }
        assertEquals(rows.filter(::keepsType).map { "$it" }, rows.filterIndexed { i, _ -> byRow[i].probeSpec != null }.map { "$it" })

        val probed = byRow.filter { it.probeSpec != null }
        val texts = mapOf("plain" to source, "probed" to ProbeInstrumenter.instrument(source, probed).text) +
            byRow.withIndex().associate { (i, mutant) -> "mutant$i" to InProcessKotlin.mutate(source, mutant) }
        val (exit, output) = InProcessKotlin.compile(tmp, texts.map { (name, text) -> "$name.kt" to text.replaceFirst("package fixture", "package fixture.$name") }.toMap())
        assertEquals(ExitCode.OK, exit, output)
        InProcessKotlin.Runner(tmp).use { runner ->
            var overloadsChanged = 0
            for ((i, row) in rows.withIndex()) {
                val expected = runner.run("plain", i)
                val changed = runner.run("mutant$i", i)
                val spec = byRow[i].probeSpec
                if (spec == null) {
                    if (expected.substringAfter(':') == changed.substringAfter(':') && expected != changed) overloadsChanged++
                    continue
                }
                assertEquals(expected, runner.trace("probed", i), "$row")
                assertEquals(changed, runner.replay(spec.siteId, spec.mutantCode, "probed", i), "$row")
                val observation = runner.observe("probed", i).getValue(spec.siteId)
                if (CampaignEngine().isObservationEquivalent(spec, observation)) assertEquals(expected, changed, "$row must not be pruned")
            }
            assertTrue(overloadsChanged > 0, "The table contains cases that only a source mutant can show")
        }
    }

    private fun keepsType(row: PictRow): Boolean = row["Right"] == "diverging" || row["Position"] in FIXED_TYPE_POSITIONS ||
        // A literal takes the type that an overload expects, so it does not have the type of the left side in every position.
        (row["Left"] == "same" && row["Right"] == "name" && row["Position"] !in setOf("typed_local", "assigned"))

    private fun declaration(i: Int, row: PictRow): String {
        val left = if (row["Left"] == "unknown") "unknown(a)" else "a"
        val right = when (row["Right"]) {
            "literal" -> "1"
            "name" -> "b"
            else -> "return \"left\""
        }
        val elvis = "$left ?: $right"
        val parameters = "(a: ${if (row["Left"] == "same") "Int?" else "Any?"}, b: Int)"
        fun viaHelper(helper: String) = "fun helper$i$parameters$helper\nfun row$i$parameters: String = pick(helper$i(a, b))"
        fun body(statements: String) = "fun row$i$parameters: String { $statements }"
        return when (row["Position"]) {
            "inferred_local" -> body("val v = $elvis; return pick(v)")
            "typed_local" -> body("val v: Any = $elvis; return pick(v)")
            "assigned" -> body("var v: Any = \"s\"; v = $elvis; return pick(v)")
            "argument" -> body("return pick($elvis)")
            "receiver" -> body("return ($elvis).kind()")
            "lambda_result" -> body("return pick(run { $elvis })")
            "branch_local" -> body("val v = if (b > 0) $elvis else b; return pick(v)")
            "inferred_body" -> viaHelper(" = $elvis")
            "typed_return" -> viaHelper(": Any { return $elvis }")
            "typed_body" -> viaHelper(": Any = $elvis")
            "typed_branch" -> viaHelper(": Any { return if (b > 0) $elvis else b }")
            "template" -> body("return \"v:\${$elvis}\"")
            "unused" -> body("$elvis; return \"after\"")
            else -> error("Unknown position in $row")
        }
    }

    private companion object {
        val FIXED_TYPE_POSITIONS = setOf("typed_return", "typed_body", "typed_branch", "template", "unused")

        const val OVERLOADS = """
fun pick(x: Any): String = "any:" + x
fun pick(x: Int): String = "int:" + x
fun Any.kind(): String = "any:" + this
fun Int.kind(): String = "int:" + this
fun unknown(x: Any?): Any? = x
"""
    }
}
