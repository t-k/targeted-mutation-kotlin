package tmt.kotlin.ast

import org.jetbrains.kotlin.cli.common.ExitCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.PictRow
import tmt.kotlin.PictTable
import tmt.kotlin.campaign.ProbeCompileErrors
import tmt.kotlin.model.MutationCandidate
import tmt.kotlin.model.MutationProfile
import java.io.File

/** Compiles every row of `verification/pict/smart-cast-probes.tsv` with all probes and compares the rejected mutants with their source code. */
class SmartCastProbesPictTest {
    @Test
    fun `table contains the required rows`() = PictTable.assertContainsRequiredRows("smart-cast-probes")

    @Test
    fun `the shared build rejects only mutants whose source code does not compile`(@TempDir tmp: File) {
        val rows = PictTable.rows("smart-cast-probes")
        val decided = mutableSetOf<String>()
        for (profile in listOf(MutationProfile.TARGETED, MutationProfile.FULL)) {
            // One file per row, so that a declaration of its own cannot affect the others.
            val texts = rows.withIndex().filter { it.value["Profile"] == profile.cliName }.associate { (i, row) -> "Row$i.kt" to "package fixture.row$i\n${declaration(row)}\n" }
            val dir = tmp.resolve(profile.cliName)
            val (plainExit, plainOutput) = InProcessKotlin.compile(dir.resolve("plain"), texts)
            assertEquals(ExitCode.OK, plainExit, plainOutput)

            val probed = texts.mapValues { (file, text) -> MutationCatalog.discover(file, text, profile).first.filter { it.probeSpec != null } }
            val sources = texts.mapValues { (file, text) -> ProbeInstrumenter.instrument(text, probed.getValue(file)) }
            val gradleOutput = InProcessKotlin.asGradleOutput(InProcessKotlin.compile(dir.resolve("probed"), sources.mapValues { it.value.text }).second)
            // Site IDs start again in every file.
            fun sitesOf(file: String, find: (String, Map<String, InstrumentedSource>) -> Set<Int>) = find(gradleOutput, mapOf(file to sources.getValue(file)))
            val nonViable = texts.keys.associateWith { sitesOf(it, ProbeCompileErrors::nonViableSites) }
            val failed = texts.keys.associateWith { sitesOf(it, ProbeCompileErrors::sitesWithErrors) }

            val rejected = probed.flatMap { (file, mutants) -> mutants.filter { it.probeSpec!!.siteId in nonViable.getValue(file) } }
            val targets = probed.mapNotNull { (_, mutants) -> mutants.singleOrNull(::isTarget) }
            val changed = (rejected + targets).distinct().withIndex().associate { (n, mutant) ->
                mutant to ("m$n.kt" to InProcessKotlin.mutate(texts.getValue(mutant.file), mutant).replaceFirst("package fixture.", "package fixture.m$n."))
            }
            val changedOutput = InProcessKotlin.compile(dir.resolve("changed"), changed.values.toMap()).second
            fun compiles(mutant: MutationCandidate) = !Regex("(^|/)" + Regex.escape(changed.getValue(mutant).first) + ":", RegexOption.MULTILINE).containsMatchIn(changedOutput)
            assertEquals(emptyList<String>(), rejected.filter(::compiles).map { "${rows[rowOf(it)]}: ${it.expression} -> ${it.mutation}" }, gradleOutput)

            for (mutant in targets) {
                val row = rows[rowOf(mutant)]
                val siteId = mutant.probeSpec!!.siteId
                assertEquals(row["Needs"] != "never", compiles(mutant), "$row\n$changedOutput")
                if (row["Needs"] == "never" && siteId in nonViable.getValue(mutant.file)) decided.add(row["Proof"])
                // The syntax shows these checks, so no probe may come between them and the code that relies on them.
                if (row["Needs"] != "never" && row["Proof"] !in CONTRACTS) assertTrue(siteId !in failed.getValue(mutant.file), "$row\n$gradleOutput")
            }
            assertEquals(texts.size, targets.size, "Every row has a probe for its call")
        }
        assertTrue(decided.isNotEmpty(), "The shared build still settles mutants without a hidden smart cast")
    }

    private fun rowOf(mutant: MutationCandidate) = mutant.file.removePrefix("Row").removeSuffix(".kt").toInt()

    private fun isTarget(mutant: MutationCandidate) = mutant.rule in setOf("sequence-end", "extreme-swap")

    private fun declaration(row: PictRow): String {
        val call = when (row["Needs"]) {
            "nothing" -> "maxOf(on, 2)"
            "mutant" -> "s.first()"
            "both" -> "maxOf(s.radius, 2)"
            "never" -> "s.indexOf(2)"
            else -> error("Unknown need in $row")
        }
        val (setup, proof) = when (row["Proof"]) {
            "is" -> "" to "(s is Circle)"
            "local_is" -> "val ok = s is Circle; " to "ok"
            "local_negated" -> "val bad = s !is Circle; " to "!bad"
            "local_safe_cast" -> "val c = s as? Circle; " to "(c != null)"
            "local_alias" -> "val first = s is Circle; val ok = first; " to "ok"
            "contract" -> "" to "isCircle(s)"
            "local_contract" -> "val ok = isCircle(s); " to "ok"
            else -> error("Unknown proof in $row")
        }
        val body = when (row["Check"]) {
            "guard_not" -> "if (!$proof) return 0; return $call"
            "guard_plain" -> "if ($proof) { return $call }; return 0"
            "and_before" -> "if ($proof && on > 0) return $call; return 0"
            "and_around" -> "val r = $proof && \"\${$call}\" != \"3\"; return if (r) 1 else 0"
            "else_branch" -> "if (!$proof) { return 0 } else { return $call }"
            else -> error("Unknown check in $row")
        }
        return "$DECLARATIONS\nfun row(s: Shape, on: Int): Int { $setup$body }"
    }

    private companion object {
        val CONTRACTS = setOf("contract", "local_contract")

        /** Nothing has a `lastIndexOf`, and only `Circle` a `last`. */
        const val DECLARATIONS = """
import kotlin.contracts.*
interface Shape { fun first(): Int = 1; fun indexOf(n: Int): Int = n }
class Circle(val radius: Int) : Shape { fun last(): Int = 2 }
@OptIn(ExperimentalContracts::class)
fun isCircle(s: Shape): Boolean { contract { returns(true) implies (s is Circle) }; return s is Circle }
"""
    }
}
