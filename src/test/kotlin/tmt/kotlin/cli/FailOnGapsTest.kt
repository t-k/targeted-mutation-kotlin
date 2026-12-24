package tmt.kotlin.cli

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.MethodSource
import tmt.kotlin.PictRow
import tmt.kotlin.PictTable
import tmt.kotlin.campaign.CheckpointJournal
import tmt.kotlin.campaign.VerdictClassifier
import tmt.kotlin.ast.MutationCatalog
import tmt.kotlin.model.CampaignReport
import tmt.kotlin.model.EvidenceTag
import tmt.kotlin.model.Finding
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.MutationCandidate
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.report.OutputFormat
import tmt.kotlin.report.Reporters
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream

class FailOnGapsTest {
    @Test
    fun `table contains all required rows`() = PictTable.assertContainsRequiredRows("fail-on-gaps")

    /** Renders a prepared checkpoint through the CLI, so flags, config, and exit code are exercised without Gradle. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `exit code follows flags and remaining gaps`(row: PictRow, @TempDir root: File) {
        val isIncomplete = row["Incomplete"] == "yes"
        val gap = row["Gaps"]
        val source = if (gap == "suppressed") {
            "fun f(x: Int): Boolean = x > 0 // tmt:ignore intended\n"
        } else {
            "fun f(x: Int): Boolean = x > 0\n"
        }
        root.resolve("settings.gradle.kts").writeText("rootProject.name = \"demo\"\n")
        root.resolve("build.gradle.kts").writeText("plugins { kotlin(\"jvm\") }\n")
        root.resolve("src/main/kotlin").mkdirs()
        root.resolve("src/main/kotlin/Lib.kt").writeText(source)
        when (row["ConfigValue"]) {
            "on" -> root.resolve("tmt.toml").writeText("fail_on_gaps = true\n")
            "off" -> root.resolve("tmt.toml").writeText("fail_on_gaps = false\n")
        }
        val candidates = MutationCatalog.discover("src/main/kotlin/Lib.kt", source, MutationProfile.TARGETED).first
        assertTrue(candidates.size > 1)
        val checkpoint = root.resolve("cp.jsonl")
        val journal = CheckpointJournal(checkpoint)
        candidates.forEachIndexed { i, cand ->
            val status = when {
                i == 0 && gap != "none" -> FindingStatus.INPUT_GAP
                i == 1 && isIncomplete -> FindingStatus.TIMEOUT
                else -> FindingStatus.KILLED
            }
            journal.append(finding(cand, status, likelyEquivalent = i == 0 && gap == "likely_equivalent"))
        }

        val args = buildList {
            addAll(listOf("analyze", "--root", root.path, "--checkpoint", checkpoint.path, "--report-only", "--format", "json"))
            when (row["CliFlag"]) {
                "fail" -> add("--fail-on-gaps")
                "no_fail" -> add("--no-fail-on-gaps")
                "no_fail_then_fail" -> addAll(listOf("--no-fail-on-gaps", "--fail-on-gaps"))
            }
            if (row["IgnoreLikely"] == "yes") add("--ignore-likely-equivalent")
        }
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val code = CliApp.run(args.toTypedArray(), PrintStream(out), PrintStream(err), workingDir = root)

        val failsOnGaps = when (row["CliFlag"]) {
            "none" -> row["ConfigValue"] != "off"
            "no_fail" -> false
            else -> true
        }
        val hasActionableGap = gap == "reported" || (gap == "likely_equivalent" && row["IgnoreLikely"] == "no")
        val expected = when {
            isIncomplete -> 3
            failsOnGaps && hasActionableGap -> 2
            else -> 0
        }
        assertEquals(expected, code, "$out$err")
        val report = CliApp.parseReportText(out.toString(Charsets.UTF_8))
        assertEquals(expected, report.exitCode)
        assertEquals(if (gap == "reported" || gap == "likely_equivalent") 1 else 0, report.counts.survivorBreakdown.reported)
    }

    @Test
    fun `markdown still announces gaps that do not fail the run`() {
        val source = "fun f(x: Int): Boolean = x > 0\n"
        val cand = MutationCatalog.discover("Lib.kt", source, MutationProfile.TARGETED).first.first()
        val findings = listOf(finding(cand, FindingStatus.INPUT_GAP, likelyEquivalent = false))
        val counts = VerdictClassifier.buildCounts(1, findings, 1, 0, 0, 0, 0)
        val exitCode = CampaignReport.computeExitCode(counts, failOnGaps = false)
        assertEquals(0, exitCode)
        val report = CampaignReport(profile = MutationProfile.TARGETED, exitCode = exitCode, counts = counts, findings = findings)
        val markdown = Reporters.format(report, OutputFormat.MARKDOWN)
        assertTrue("GAPS FOUND (1)" in markdown, markdown)
        assertFalse("PASS" in markdown, markdown)
    }

    /** `--no-fail-on-gaps` alone must not claim that likely-equivalent gaps were ignored. */
    @ParameterizedTest
    @CsvSource("true, true", "false, true", "true, false", "false, false")
    fun `markdown calls likely-equivalent gaps ignored only when they are`(failOnGaps: Boolean, ignoreLikely: Boolean, @TempDir root: File) {
        val source = "fun f(x: Int): Boolean = x > 0\n"
        root.resolve("settings.gradle.kts").writeText("rootProject.name = \"demo\"\n")
        root.resolve("build.gradle.kts").writeText("plugins { kotlin(\"jvm\") }\n")
        root.resolve("src/main/kotlin/Lib.kt").apply { parentFile.mkdirs() }.writeText(source)
        val checkpoint = root.resolve("cp.jsonl")
        val candidates = MutationCatalog.discover("src/main/kotlin/Lib.kt", source, MutationProfile.TARGETED).first
        candidates.forEachIndexed { i, cand ->
            val status = if (i == 0) FindingStatus.INPUT_GAP else FindingStatus.KILLED
            CheckpointJournal(checkpoint).append(finding(cand, status, likelyEquivalent = i == 0))
        }
        val args = listOf(
            "analyze", "--root", root.path, "--checkpoint", checkpoint.path, "--report-only", "--format", "markdown",
            if (failOnGaps) "--fail-on-gaps" else "--no-fail-on-gaps",
        ) + (if (ignoreLikely) listOf("--ignore-likely-equivalent") else emptyList())
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val code = CliApp.run(args.toTypedArray(), PrintStream(out), PrintStream(err), workingDir = root)

        assertEquals(if (failOnGaps && !ignoreLikely) 2 else 0, code, "$err")
        val markdown = out.toString(Charsets.UTF_8)
        assertEquals(ignoreLikely, "PASS (0 actionable gaps, 1 likely-equivalent ignored)" in markdown, markdown)
        assertEquals(!ignoreLikely, "GAPS FOUND (1)" in markdown, markdown)
    }

    @Test
    fun `errors still exit 1`(@TempDir root: File) {
        val err = ByteArrayOutputStream()
        val args = arrayOf("analyze", "--root", root.path, "--no-fail-on-gaps", "--jobs", "0")
        assertEquals(1, CliApp.run(args, PrintStream(ByteArrayOutputStream()), PrintStream(err), workingDir = root))
    }

    private fun finding(cand: MutationCandidate, status: FindingStatus, likelyEquivalent: Boolean) = Finding(
        id = cand.id,
        status = status,
        evidence = EvidenceTag.REPLAYED,
        file = cand.file,
        line = cand.span.startLine,
        column = cand.span.startColumn,
        rule = cand.rule,
        expression = cand.expression,
        mutation = cand.mutation,
        timedOut = status == FindingStatus.TIMEOUT,
        likelyEquivalentReason = if (likelyEquivalent) "same result" else null,
    )

    companion object {
        @JvmStatic
        fun rows() = PictTable.rows("fail-on-gaps")
    }
}
