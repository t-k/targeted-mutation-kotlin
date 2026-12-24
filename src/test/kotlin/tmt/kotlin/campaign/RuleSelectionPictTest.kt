package tmt.kotlin.campaign

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import tmt.kotlin.PictRow
import tmt.kotlin.PictTable
import tmt.kotlin.ast.MutationCatalog
import tmt.kotlin.model.MutationCandidate
import tmt.kotlin.model.MutationProfile
import java.io.File

/** Executes every row of `verification/pict/rule-selection.tsv`. */
class RuleSelectionPictTest {
    /** One rule per category, a line that only this rule and the filler rules mutate, and the name of the rule up to 0.3.9. */
    private enum class Category(val rule: String, val line: String, val formerRule: String? = null) {
        COMPARISON("comparison-boundary", "fun f(a: Int, b: Int) = a < b"),
        LOGICAL_OPERATOR("logical-operator", "fun f(a: Boolean, b: Boolean) = a && b"),
        LOGICAL_OPERAND("logical-operand", "fun f(a: Boolean, b: Boolean) = a && b"),
        REMOVE_NOT("remove-not", "fun f(a: Boolean) = !a"),
        ARITHMETIC("arithmetic-operator", "fun f(a: Int, b: Int) = a + b"),
        EXTREME("extreme-swap", "fun f(a: Int, b: Int) = minOf(a, b)", "method-alternative"),
        SORT_ORDER("sort-order", "fun f(xs: List<Int>) = xs.sorted()", "method-alternative"),
        QUANTIFIER("quantifier-swap", "fun f(xs: List<Boolean>) = xs.any { it }", "method-alternative"),
        SEQUENCE_END("sequence-end", "fun f(xs: List<Int>) = xs.first()", "method-alternative"),
        NULL_FALLBACK("null-fallback", "fun f(a: String?) = a ?: \"x\"", "elvis-operator"),
        OPTIONAL_EMPTY("optional-empty", "fun f(a: String): String? { return a }", "return-value"),
        CATCH_PATH("catch-path", "fun f(a: String) = try { a.toInt() } catch (e: Exception) { 0 }"),
        GUARD("guard-outcome", "fun f(a: Boolean, log: MutableList<Int>) { if (a) return; log.clear() }"),
    }

    @Test
    fun `table contains the required rows`() = PictTable.assertContainsRequiredRows("rule-selection")

    @ParameterizedTest
    @MethodSource("rows")
    fun `row selects and suppresses as specified`(row: PictRow, @TempDir root: File) {
        val category = Category.valueOf(row["Category"].uppercase())
        val profile = MutationProfile.valueOf(row["Profile"].uppercase())
        fun ruleFor(level: String): String? = when (level) {
            "own" -> category.rule
            "former" -> category.formerRule!!
            "other" -> "comparison-negation"
            else -> null
        }
        val comment = ruleFor(row["Ignore"])?.let { " // tmt:ignore[$it] reviewed" }.orEmpty()
        val options = options(root, "${category.line}$comment\n", profile).copy(
            includeRules = setOfNotNull(ruleFor(row["Include"])),
            excludeRules = setOfNotNull(ruleFor(row["Exclude"])),
        )
        val inProfile = profile != MutationProfile.CONVENTIONAL || category == Category.COMPARISON
        if (!inProfile && row["Include"] in setOf("own", "former")) {
            val message = assertThrows(IllegalArgumentException::class.java) { CampaignEngine().discoverCandidates(options) }.message.orEmpty()
            assertTrue("'${category.rule}'" in message && "--mutators targeted" in message, message)
            return
        }
        val found = CampaignEngine().discoverCandidates(options).second.filter { it.rule == category.rule }
        assertEquals(inProfile && row["Include"] != "other" && row["Exclude"] == "none", found.isNotEmpty(), "$found")
        val suppressed = row["Ignore"] in setOf("own", "former")
        assertTrue(found.all { (it.inlineSuppression != null) == suppressed }, "$found")
    }

    @Test
    fun `the profiles are nested and conventional holds only comparison swaps`(@TempDir root: File) {
        val text = Category.entries.joinToString("\n") { it.line } + "\nfun limit(x: Int, y: Double) = x > 3 || y > 1.5\n"
        fun found(profile: MutationProfile): List<MutationCandidate> = CampaignEngine().discoverCandidates(options(root, text, profile)).second
        fun ids(candidates: List<MutationCandidate>) = candidates.map { it.id }.toSet()
        val conventional = found(MutationProfile.CONVENTIONAL)
        val targeted = found(MutationProfile.TARGETED)
        assertEquals(MutationCatalog.CONVENTIONAL_RULES, conventional.map { it.rule }.toSet())
        assertEquals(ids(targeted.filter { it.rule in MutationCatalog.CONVENTIONAL_RULES }), ids(conventional))
        assertTrue(MutationCatalog.TARGETED_RULES.containsAll(targeted.map { it.rule }))
        assertEquals(emptySet<String>(), ids(targeted) - ids(found(MutationProfile.FULL)))
        assertEquals(emptySet<String>(), MutationCatalog.TARGETED_RULES - MutationCatalog.KNOWN_RULES)
    }

    @Test
    fun `a rule that only the full profile has is an error elsewhere`(@TempDir root: File) {
        val options = options(root, "fun f() = \"x\"\n", MutationProfile.TARGETED).copy(includeRules = setOf("string-literal"))
        val message = assertThrows(IllegalArgumentException::class.java) { CampaignEngine().discoverCandidates(options) }.message.orEmpty()
        assertTrue("--mutators full" in message, message)
        assertTrue(CampaignEngine().discoverCandidates(options.copy(profile = MutationProfile.FULL)).second.isNotEmpty())
    }

    @Test
    fun `a synthesized threshold is an error without probes instead of an empty run`(@TempDir root: File) {
        for (rule in listOf("integer-threshold", "float-threshold", "comparison-margin")) {
            val options = options(root, "fun f(x: Int, y: Double, z: Int) = x > 3 || y > 1.5 || x > z\n", MutationProfile.SOURCE_ONLY).copy(includeRules = setOf(rule))
            val message = assertThrows(IllegalArgumentException::class.java) { CampaignEngine().discoverCandidates(options) }.message.orEmpty()
            assertTrue("'$rule'" in message && "source-only" in message && "--mutators targeted" in message, message)
            assertTrue(CampaignEngine().discoverCandidates(options.copy(profile = MutationProfile.FULL)).second.isNotEmpty())
        }
    }

    private fun options(root: File, text: String, profile: MutationProfile): CampaignOptions {
        root.resolve("settings.gradle.kts").writeText("rootProject.name = \"rules\"\n")
        root.resolve("build.gradle.kts").writeText("plugins { kotlin(\"jvm\") }\n")
        root.resolve("src/main/kotlin/App.kt").apply { parentFile.mkdirs() }.writeText(text)
        return CampaignOptions(rootDir = root, profile = profile)
    }

    private companion object {
        @JvmStatic
        fun rows(): List<PictRow> = PictTable.rows("rule-selection")
    }
}
