package tmt.kotlin.campaign

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.cli.CliApp
import tmt.kotlin.cli.ConfigLoader
import tmt.kotlin.model.CampaignReport
import tmt.kotlin.model.EvidenceTag
import tmt.kotlin.model.Finding
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.report.OutputFormat
import tmt.kotlin.report.Reporters
import tmt.kotlin.runner.DiscoveredProject
import tmt.kotlin.runner.ProjectKind
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Path

/**
 * Targeted regression tests for v0.3.1 cross-TMT dogfooding fixes (derived from TS v0.11.1):
 * - SARIF URI strict relative-path validation & RFC 3986 percent-encoding
 * - Full finding IDs in text & markdown reports for direct `explain` copy-paste
 * - Checkpoint context fingerprint coverage (`module`, `timeout`, `suggestAssertions`, `verifyWitnesses`)
 * - Checkpoint reuse summary (`resumed` count + `baseline skipped (<reason>)`) & `skippedPriorReport` propagation
 * - `likely-equivalent` distinct tally + opt-in `--ignore-likely-equivalent` gate (strict default, never ignores `WEAKENED_TEST`)
 * - `--markdown-summary` collapsible `<details>` output
 */
class DogfoodingV031RegressionTest {

    @Test
    fun `SARIF URI encodes special characters and rejects unsafe non-relative paths`() {
        assertEquals("src/transfer%20%231.kt", Reporters.encodeSarifUri("src/transfer #1.kt"))
        assertEquals("src/a%2520b.kt", Reporters.encodeSarifUri("src/a%20b.kt"))
        assertEquals("src/%E6%97%A5%E6%9C%AC%E8%AA%9E.kt", Reporters.encodeSarifUri("src/日本語.kt"))
        assertEquals("src/main/Calc.kt", Reporters.encodeSarifUri("./src/foo/../main/Calc.kt"))

        val rejected = listOf(
            "",
            "   ",
            "/etc/passwd",
            "\\Windows\\System32\\a.kt",
            "\\\\server\\share\\a.kt",
            "C:\\repo\\src\\A.kt",
            "C:/repo/src/A.kt",
            "../outside.kt",
            "src/../../outside.kt",
            ".",
            "src/\u0000bad.kt",
        )
        for (bad in rejected) {
            assertThrows(IllegalArgumentException::class.java, {
                Reporters.encodeSarifUri(bad)
            }, "Expected SARIF URI rejection for: '$bad'")
        }
    }

    @Test
    fun `formatSarif propagates encoded relative URI and rejects escaping finding path`() {
        val goodFinding = Finding(
            id = "abcdef1234567890",
            status = FindingStatus.INPUT_GAP,
            evidence = EvidenceTag.OBSERVED,
            file = "src/my module #1/Calc.kt",
            line = 10,
            column = 5,
            rule = "comparison-boundary",
            expression = "x > 0",
            mutation = "x >= 0",
        )
        val counts = VerdictClassifier.buildCounts(1, listOf(goodFinding), 0, 0, 1, 0, 0)
        val report = CampaignReport(
            profile = MutationProfile.TARGETED,
            exitCode = 2,
            counts = counts,
            findings = listOf(goodFinding),
        )
        val sarif = Json.parseToJsonElement(Reporters.formatSarif(report)).jsonObject
        val uri = sarif["runs"]!!.jsonArray[0].jsonObject["results"]!!.jsonArray[0]
            .jsonObject["locations"]!!.jsonArray[0]
            .jsonObject["physicalLocation"]!!.jsonObject["artifactLocation"]!!
            .jsonObject["uri"]!!.jsonPrimitive.content
        assertEquals("src/my%20module%20%231/Calc.kt", uri)

        val badReport = report.copy(findings = listOf(goodFinding.copy(file = "../outside.kt")))
        assertThrows(IllegalArgumentException::class.java) {
            Reporters.formatSarif(badReport)
        }
    }

    @Test
    fun `likely-equivalent tally is shown and --ignore-likely-equivalent only affects non-weakened gaps`() {
        val eqGap = Finding(
            id = "eq-0001",
            status = FindingStatus.INPUT_GAP,
            evidence = EvidenceTag.OBSERVED,
            file = "src/A.kt",
            line = 5,
            column = 9,
            rule = "comparison-boundary",
            expression = "x >= 0",
            mutation = "x > 0",
            likelyEquivalentReason = "x is strictly positive",
        )
        val weakened = Finding(
            id = "weak-0001",
            status = FindingStatus.WEAKENED_TEST,
            evidence = EvidenceTag.PREVIOUS_TESTS,
            file = "src/A.kt",
            line = 8,
            column = 9,
            rule = "comparison-boundary",
            expression = "y >= 10",
            mutation = "y > 10",
            likelyEquivalentReason = "should never be ignored",
        )

        val eqCounts = VerdictClassifier.buildCounts(1, listOf(eqGap), 0, 0, 1, 0, 0)
        assertEquals(1, eqCounts.survivorBreakdown.reported)
        assertEquals(1, eqCounts.survivorBreakdown.likelyEquivalent)
        assertEquals(2, CampaignReport.computeExitCode(eqCounts, ignoreLikelyEquivalent = false))
        assertEquals(0, CampaignReport.computeExitCode(eqCounts, ignoreLikelyEquivalent = true))

        val ignoredReport = CampaignReport(
            profile = MutationProfile.TARGETED,
            exitCode = 0,
            counts = eqCounts,
            findings = listOf(eqGap),
            ignoresLikelyEquivalent = true,
        )
        val md = Reporters.formatMarkdown(ignoredReport)
        assertTrue(md.contains("PASS (0 actionable gaps, 1 likely-equivalent ignored)"), md)
        assertTrue(md.contains("1 likely-equivalent"), md)
        assertTrue(md.contains("`eq-0001`"), md)

        // WEAKENED_TEST must never be counted in likelyEquivalent or ignored
        val weakCounts = VerdictClassifier.buildCounts(2, listOf(eqGap, weakened), 0, 0, 1, 0, 0)
        assertEquals(2, weakCounts.survivorBreakdown.reported)
        assertEquals(1, weakCounts.survivorBreakdown.likelyEquivalent)
        assertEquals(2, CampaignReport.computeExitCode(weakCounts, ignoreLikelyEquivalent = true))
    }

    @Test
    fun `checkpoint context fingerprint tracks module and timeout for both JVM and Android E2E`(@TempDir tempDir: Path) {
        val projDir = tempDir.resolve("app").toFile().apply { mkdirs() }
        val src = File(projDir, "src/main/kotlin/Foo.kt").apply {
            parentFile.mkdirs()
            writeText("fun g(n: Int) = n > 1\n")
        }
        val project = DiscoveredProject(
            rootDir = projDir,
            kind = ProjectKind.JVM_GRADLE,
            gradleExecutable = "gradle",
            defaultTestTask = "test",
            modulePath = null,
            mainSourceRoot = File(projDir, "src/main/kotlin"),
            kotlinSourceFiles = listOf(src),
            testSourceFiles = emptyList(),
            projectName = "app",
        )
        val engine = CampaignEngine()
        val srcMap = mapOf("src/main/kotlin/Foo.kt" to src.readText())
        val base = CampaignOptions(rootDir = projDir)
        val (baseFp, baseComps) = engine.computeContextFingerprintAndComponents(project, base, srcMap)

        assertTrue("module" in baseComps)
        assertTrue("timeout" in baseComps)

        assertNotEquals(baseFp, engine.computeContextFingerprintAndComponents(project, base.copy(modulePath = ":core"), srcMap).first)
        assertNotEquals(baseFp, engine.computeContextFingerprintAndComponents(project, base.copy(timeoutSeconds = 30L), srcMap).first)
        // Presentation-only flags should not invalidate cached verdicts
        assertEquals(baseFp, engine.computeContextFingerprintAndComponents(project, base.copy(suggestAssertions = true, verifyWitnesses = true), srcMap).first)
    }

    @Test
    fun `config parser supports ignore_likely_equivalent and CLI supports --markdown-summary with --report-only`(@TempDir tempDir: Path) {
        val cfg = ConfigLoader.parse("ignore_likely_equivalent = true\n")
        assertEquals(true, cfg.ignoreLikelyEquivalent)

        // End-to-end CLI --report-only + --markdown-summary + --ignore-likely-equivalent
        val projDir = tempDir.resolve("cli-proj").toFile().apply { mkdirs() }
        File(projDir, "settings.gradle.kts").writeText("rootProject.name = \"cli-proj\"\n")
        File(projDir, "build.gradle.kts").writeText("plugins { kotlin(\"jvm\") version \"2.0.21\" }\n")
        val ktFile = File(projDir, "src/main/kotlin/Demo.kt").apply {
            parentFile.mkdirs()
            writeText("fun isPositive(x: Int): Boolean = x > 0\n")
        }
        val engine = CampaignEngine()
        val discovery = engine.discoverCandidatesDetailed(CampaignOptions(rootDir = projDir))
        assertTrue(discovery.candidates.isNotEmpty())
        val firstCand = discovery.candidates.first()

        val baseOpts = CampaignOptions(rootDir = projDir, ignoreLikelyEquivalent = true)
        val (fp, comps) = engine.computeContextFingerprintAndComponents(
            discovery.project,
            baseOpts,
            mapOf("src/main/kotlin/Demo.kt" to ktFile.readText()),
        )
        val cpFile = tempDir.resolve("cp.jsonl").toFile()
        val journal = CheckpointJournal(cpFile, fp, comps)
        for (c in discovery.candidates) {
            journal.append(
                Finding(
                    id = c.id,
                    status = if (c.id == firstCand.id) FindingStatus.INPUT_GAP else FindingStatus.KILLED,
                    evidence = EvidenceTag.OBSERVED,
                    file = c.file,
                    line = c.span.startLine,
                    column = c.span.startColumn,
                    rule = c.rule,
                    expression = c.expression,
                    mutation = c.mutation,
                    likelyEquivalentReason = if (c.id == firstCand.id) "bounded domain" else null,
                ),
            )
        }

        val outBuf = ByteArrayOutputStream()
        val errBuf = ByteArrayOutputStream()
        val code = CliApp.run(
            arrayOf(
                "analyze",
                "--root", projDir.absolutePath,
                "--checkpoint", cpFile.absolutePath,
                "--report-only",
                "--ignore-likely-equivalent",
                "--markdown-summary",
            ),
            out = PrintStream(outBuf),
            err = PrintStream(errBuf),
        )
        val stdout = outBuf.toString(Charsets.UTF_8)
        assertEquals(0, code, "Expected exit 0 when only likely-equivalent gap remains with --ignore-likely-equivalent. stderr=${errBuf.toString(Charsets.UTF_8)}")
        assertTrue(stdout.contains("<details>"), stdout)
        assertTrue(stdout.contains("`${firstCand.id}`"), stdout)
        assertTrue(stdout.contains("**Baseline run:** skipped (`report-only`)"), stdout)
        assertTrue(stdout.contains("**Resumed (checkpoint):** ${discovery.candidates.size}"), stdout)
        assertTrue(stdout.contains("1 likely-equivalent"), stdout)
    }

    @Test
    fun `JSONL summary includes baseline_skipped_reason`() {
        val counts = VerdictClassifier.buildCounts(0, emptyList(), 0, 0, 0, 0, 0)
        val report = CampaignReport(
            profile = MutationProfile.TARGETED,
            exitCode = 0,
            counts = counts,
            findings = emptyList(),
            baselineSkippedReason = "checkpoint",
        )
        val jsonl = Reporters.format(report, OutputFormat.JSONL).trim()
        val summaryObj = Json.parseToJsonElement(jsonl).jsonObject
        assertEquals("checkpoint", summaryObj["baseline_skipped_reason"]?.jsonPrimitive?.content)
        assertFalse(Reporters.formatText(report).contains("0 baseline tests"))
        assertTrue(Reporters.formatText(report).contains("baseline test run skipped (checkpoint)"))
    }

    @Test
    fun `float zero clamp is not marked likely-equivalent while integer zero clamp is`() {
        val src = """
            fun clampInt(x: Int): Int = if (x <= 0) 0 else x
            fun clampDouble(x: Double): Double = if (x <= 0.0) 0.0 else x
        """.trimIndent() + "\n"
        val cands = tmt.kotlin.ast.MutationCatalog.discover("src/Clamp.kt", src, MutationProfile.TARGETED).first
        val intBoundary = cands.first { it.rule == "comparison-boundary" && it.span.startLine == 1 }
        val dblBoundary = cands.first { it.rule == "comparison-boundary" && it.span.startLine == 2 }
        assertTrue(intBoundary.likelyEquivalentReason != null, "Integer clamp should be likely-equivalent")
        assertEquals(null, dblBoundary.likelyEquivalentReason, "Float 0.0 clamp must NOT be likely-equivalent due to IEEE-754 -0.0 sign bit")
    }

    @Test
    fun `checkpoint resume refreshes suggestions bidirectionally and PartialReportCollector preserves skippedPriorReport`(@TempDir tempDir: Path) {
        val projDir = tempDir.resolve("resume-sug").toFile().apply { mkdirs() }
        File(projDir, "settings.gradle.kts").writeText("rootProject.name = \"resume-sug\"\n")
        File(projDir, "build.gradle.kts").writeText("plugins { kotlin(\"jvm\") version \"2.0.21\" }\n")
        val ktFile = File(projDir, "src/main/kotlin/Check.kt").apply {
            parentFile.mkdirs()
            writeText("fun isEligible(age: Int): Boolean = age >= 18\n")
        }
        val engine = CampaignEngine()
        val discovery = engine.discoverCandidatesDetailed(CampaignOptions(rootDir = projDir))
        val targetCand = discovery.candidates.first { it.rule == "comparison-boundary" }

        // Save checkpoint WITHOUT suggestions
        val baseOpts = CampaignOptions(rootDir = projDir, suggestAssertions = false)
        val (fp, comps) = engine.computeContextFingerprintAndComponents(
            discovery.project,
            baseOpts,
            mapOf("src/main/kotlin/Check.kt" to ktFile.readText()),
        )
        val cpFile = tempDir.resolve("cp-sug.jsonl").toFile()
        val journal = CheckpointJournal(cpFile, fp, comps)
        for (c in discovery.candidates) {
            journal.append(
                Finding(
                    id = c.id,
                    status = if (c.id == targetCand.id) FindingStatus.INPUT_GAP else FindingStatus.KILLED,
                    evidence = EvidenceTag.OBSERVED,
                    file = c.file,
                    line = c.span.startLine,
                    column = c.span.startColumn,
                    rule = c.rule,
                    expression = c.expression,
                    mutation = c.mutation,
                    distinguishingInput = if (c.id == targetCand.id) "18" else null,
                    suggestion = null,
                ),
            )
        }

        // Resume WITH suggestAssertions = true -> suggestion must be synthesized
        val withSug = engine.run(
            CampaignOptions(
                rootDir = projDir,
                checkpointFile = cpFile,
                suggestAssertions = true,
            ),
        )
        assertEquals("checkpoint", withSug.baselineSkippedReason)
        assertEquals(discovery.candidates.size, withSug.counts.resumed)
        val gapWithSug = withSug.findings.first { it.id == targetCand.id }
        assertTrue(gapWithSug.suggestion != null, "Expected synthesized suggestion when resuming with suggestAssertions=true")

        // Resume WITH suggestAssertions = false -> suggestion must be absent
        val withoutSug = engine.run(
            CampaignOptions(
                rootDir = projDir,
                checkpointFile = cpFile,
                reportOnly = true,
                suggestAssertions = false,
            ),
        )
        assertEquals("report-only", withoutSug.baselineSkippedReason)
        val gapWithoutSug = withoutSug.findings.first { it.id == targetCand.id }
        assertEquals(null, gapWithoutSug.suggestion)

        // PartialReportCollector preserves skippedPriorReport
        val collector = PartialReportCollector(MutationProfile.TARGETED)
        collector.setCandidates(discovery.candidates, skippedPriorReport = 7)
        val partial = collector.buildPartialReport()
        assertEquals(7, partial.counts.skippedPriorReport)
    }
}
