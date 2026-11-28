package tmt.kotlin.campaign

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.ast.MutationCatalog
import tmt.kotlin.ast.ProbeInstrumenter
import tmt.kotlin.cli.CliApp
import tmt.kotlin.model.CampaignReport
import tmt.kotlin.model.EvidenceTag
import tmt.kotlin.model.Finding
import tmt.kotlin.model.FindingId
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.model.ReportCounts
import tmt.kotlin.model.SurvivorBreakdown
import tmt.kotlin.report.OutputFormat
import tmt.kotlin.report.Reporters
import tmt.kotlin.runner.ProjectDiscovery
import tmt.kotlin.runner.ProjectKind
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream

/**
 * Regression tests for all Android & JVM dogfooding feedback items.
 */
class DogfoodingFeedbackRegressionTest {
    @Test
    fun `generated runtime helper does not use ProcessHandle for Android SDK compatibility`() {
        val src = ProbeInstrumenter.generateRuntimeSource()
        assertFalse(src.contains("ProcessHandle"), "Runtime helper must be compatible with android.jar (no ProcessHandle)")
    }

    @Test
    fun `version catalog modern android project is detected without --module`(@TempDir tmp: File) {
        File(tmp, "settings.gradle.kts").writeText("""include(":app")""")
        File(tmp, "build.gradle.kts").writeText("""plugins { alias(libs.plugins.android.application) apply false }""")
        File(tmp, "gradle/libs.versions.toml").apply {
            parentFile.mkdirs()
            writeText("""[plugins]\nandroid-application = { id = "com.android.application", version = "8.11.1" }""")
        }
        File(tmp, "app/src/main/java/com/example/App.kt").apply {
            parentFile.mkdirs()
            writeText("fun ok(x: Int) = x >= 1")
        }

        val discovered = ProjectDiscovery.discover(tmp)
        assertEquals(ProjectKind.ANDROID_GRADLE, discovered.kind)
        assertEquals("testDebugUnitTest", discovered.defaultTestTask)
    }

    @Test
    fun `smart-cast contract calls and custom operator overloads are not broken by full probes`() {
        val src = """
            data class Money(val cents: Long) {
                operator fun times(qty: Int): Money = Money(cents * qty)
            }
            fun validate(email: String?): Boolean {
                if (email.isNullOrEmpty() || !email.contains("@")) return false
                return true
            }
            fun total(unit: Money, qty: Int): Money = unit * qty
        """.trimIndent()

        val (cands, _) = MutationCatalog.discover("Billing.kt", src, MutationProfile.FULL)
        val smartCastLogic = cands.filter { it.rule == "logical-operator" && it.expression.contains("isNullOrEmpty") }
        assertTrue(smartCastLogic.all { it.probeSpec == null }, "Smart-cast contract logical expressions must not be probed")

        val customMul = cands.filter { it.rule == "arithmetic-operator" && it.expression == "unit * qty" }
        assertTrue(customMul.all { it.probeSpec == null }, "Custom operator overload `Money * Int` must not be probed")
    }

    @Test
    fun `view visibility return does not emit duplicate return-value 0 or invalid 1`() {
        val src = """
            fun mapVis(show: Boolean): Int {
                if (!show) return View.GONE
                return View.VISIBLE
            }
        """.trimIndent()
        val (cands, _) = MutationCatalog.discover("Vis.kt", src, MutationProfile.FULL)
        assertTrue(cands.any { it.rule == "android-view-visibility" })
        assertFalse(cands.any { it.rule == "return-value" && it.expression.startsWith("View.") })
    }

    @Test
    fun `witness synthesizer rejects class member operator methods and require guards`() {
        val src = """
            data class Money(val minorUnits: Long) {
                operator fun times(multiplier: Int): Money {
                    require(multiplier >= 0)
                    return Money(minorUnits * multiplier)
                }
            }
            object Pricing {
                fun isFree(price: Int): Boolean = price >= 5000
            }
        """.trimIndent()
        val (cands, _) = MutationCatalog.discover("Money.kt", src, MutationProfile.TARGETED)
        val requireCand = cands.first { it.expression == "multiplier >= 0" }
        assertNull(WitnessSynthesizer.suggestForComparison(src, requireCand, 0L))

        val freeCand = cands.first { it.expression == "price >= 5000" && it.mutation == "price >= 4999" }
        val suggestion = WitnessSynthesizer.suggestForComparison(src, freeCand, 4999L)
        assertEquals("assertFalse(Pricing.isFree(4999))", suggestion?.code)
    }

    @Test
    fun `rule-scoped inline suppression ignores only targeted rule`() {
        val lines = listOf(
            "fun demo(x: Int): Boolean {",
            "    // tmt:ignore[integer-threshold] equivalent fast-path",
            "    return x >= 100",
            "}",
        )
        assertEquals("equivalent fast-path", FindingId.findInlineSuppression(lines, 3, "integer-threshold"))
        assertNull(FindingId.findInlineSuppression(lines, 3, "comparison-boundary"))
    }

    @Test
    fun `subcommand --help exits 0 and documents exit codes, markdown format, and baseline metadata`(@TempDir tmp: File) {
        val outBuf = ByteArrayOutputStream()
        val errBuf = ByteArrayOutputStream()
        assertEquals(0, CliApp.run(arrayOf("analyze", "--help"), PrintStream(outBuf), PrintStream(errBuf)))
        assertTrue(outBuf.toString().contains("Exit Codes:"))
        assertTrue(outBuf.toString().contains("markdown"))

        outBuf.reset()
        assertEquals(0, CliApp.run(arrayOf("list", "--help"), PrintStream(outBuf), PrintStream(errBuf)))

        val f = Finding(
            id = "11112222333344445555666677778888",
            status = FindingStatus.INPUT_GAP,
            evidence = EvidenceTag.OBSERVED,
            file = "src/main/kotlin/A.kt",
            line = 10,
            column = 5,
            rule = "integer-threshold",
            expression = "x >= 10",
            mutation = "x >= 9",
            distinguishingInput = "9",
        )
        val counts = ReportCounts(1, 1, 0, 1, SurvivorBreakdown(1, 0), 0, 0, 0, avoided = 1, auditRuns = 1)
        val report = CampaignReport(profile = MutationProfile.TARGETED, exitCode = 2, counts = counts, findings = listOf(f))

        // Markdown format
        val md = Reporters.format(report, OutputFormat.MARKDOWN)
        assertTrue(md.contains("## targeted-mutation-kotlin: GAPS FOUND"))
        assertTrue(md.contains("| **INPUT GAP** |"))

        // Audit count in text summary
        val txt = Reporters.format(report, OutputFormat.TEXT)
        assertTrue(txt.contains("1 audited"))

        // Baseline human-readable metadata entries
        val blFile = File(tmp, "baseline.json")
        assertTrue(BaselineStore.writeIfComplete(blFile, report))
        val parsed = Json.parseToJsonElement(blFile.readText()).jsonObject
        assertEquals(1, parsed["entries"]!!.jsonArray.size)
        assertEquals(setOf(f.id), BaselineStore.load(blFile))
    }
}
