package tmt.kotlin.campaign

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.ast.MutationCatalog
import tmt.kotlin.model.BaselineFailureInfo
import tmt.kotlin.model.CampaignReport
import tmt.kotlin.model.ComparisonAnalysis
import tmt.kotlin.model.ComparisonOp
import tmt.kotlin.model.DomainConstraint
import tmt.kotlin.model.EvidenceTag
import tmt.kotlin.model.Finding
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.report.ExplainResolution
import tmt.kotlin.report.OutputFormat
import tmt.kotlin.report.Reporters
import tmt.kotlin.runner.DiscoveredProject
import tmt.kotlin.runner.ProcessRunner
import tmt.kotlin.runner.ProjectKind
import java.io.File
import java.nio.file.Path

class V034DogfoodFixesPictTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `all seed rows exist in v034-dogfood-fixes PICT table`() {
        val tsv = File("verification/pict/v034-dogfood-fixes.tsv").readLines().filter { it.isNotBlank() }
        val seed = File("verification/pict/v034-dogfood-fixes.seed.tsv").readLines().filter { it.isNotBlank() }
        assertTrue(tsv.size > 1, "PICT table must have data rows")
        val rowSet = tsv.drop(1).toSet()
        for (s in seed.drop(1)) {
            assertTrue(s in rowSet, "Seed row missing from PICT table: $s")
        }
    }

    @Test
    fun `execute all v034-dogfood-fixes PICT combinations`(@TempDir tempDir: Path) {
        val lines = File("verification/pict/v034-dogfood-fixes.tsv").readLines().filter { it.isNotBlank() }
        val header = lines.first().split('\t')
        assertEquals(
            listOf("GitDiffAttr", "CheckpointChange", "ReportOutcome", "OutputFmt", "MulFactor", "ExplainQuery"),
            header,
        )

        for ((idx, raw) in lines.drop(1).withIndex()) {
            val cols = raw.split('\t')
            val gitDiffAttr = cols[0]
            val checkpointChange = cols[1]
            val reportOutcome = cols[2]
            val outputFmt = cols[3]
            val mulFactor = cols[4]
            val explainQuery = cols[5]

            // 1. GitDiffAttr verification
            val repoDir = tempDir.resolve("repo-$idx").toFile().apply { mkdirs() }
            verifyGitDiffAttr(repoDir, gitDiffAttr)

            // 2. CheckpointChange verification
            val cpProjectDir = tempDir.resolve("cp-$idx").toFile().apply { mkdirs() }
            verifyCheckpointChange(cpProjectDir, checkpointChange)

            // 3. ReportOutcome + OutputFmt verification
            verifyReportOutput(reportOutcome, outputFmt)

            // 4. MulFactor attainability verification
            verifyMulFactor(mulFactor)

            // 5. ExplainQuery resolution verification
            verifyExplainQuery(explainQuery)
        }
    }

    private fun verifyGitDiffAttr(repoDir: File, mode: String) {
        assertEquals(0, ProcessRunner.run(listOf("git", "init", "-q"), repoDir, timeoutSeconds = 15L).exitCode)
        assertEquals(0, ProcessRunner.run(listOf("git", "config", "user.email", "t@example.com"), repoDir, timeoutSeconds = 15L).exitCode)
        assertEquals(0, ProcessRunner.run(listOf("git", "config", "user.name", "Test"), repoDir, timeoutSeconds = 15L).exitCode)
        if (mode == "noprefix_config") {
            assertEquals(0, ProcessRunner.run(listOf("git", "config", "diff.noprefix", "true"), repoDir, timeoutSeconds = 15L).exitCode)
        }
        val attrs = when (mode) {
            "binary_attr" -> "*.kt binary\n"
            "minus_diff_attr" -> "*.kt -diff\n"
            else -> ""
        }
        if (attrs.isNotEmpty()) {
            File(repoDir, ".gitattributes").writeText(attrs)
        }
        val ktFile = File(repoDir, "src/main/kotlin/Calc.kt").apply {
            parentFile.mkdirs()
            writeText("fun ok(x: Int): Boolean = x >= 10\n")
        }
        assertEquals(0, ProcessRunner.run(listOf("git", "add", "."), repoDir, timeoutSeconds = 15L).exitCode)
        assertEquals(0, ProcessRunner.run(listOf("git", "commit", "-q", "-m", "init"), repoDir, timeoutSeconds = 15L).exitCode)

        ktFile.writeText("fun ok(x: Int): Boolean = x >= 20\n")
        val scope = GitIntegration.computeDiffScope(repoDir, "HEAD")
        val ranges = scope.changedLineRangesByFile["src/main/kotlin/Calc.kt"]
        assertTrue(ranges != null && ranges.any { it.contains(1) }, "GitDiffAttr=$mode must detect line 1 change")

        val undo = GitIntegration.buildUndoChangeCandidates(repoDir, "HEAD", listOf("src/main/kotlin/Calc.kt"))
        assertEquals(1, undo.size, "GitDiffAttr=$mode must produce undo candidate")
    }

    private fun verifyCheckpointChange(projectDir: File, change: String) {
        val srcFile = File(projectDir, "src/main/kotlin/App.kt").apply {
            parentFile.mkdirs()
            writeText("fun ok(x: Int): Boolean = x >= 10\n")
        }
        val testFile = File(projectDir, "src/test/kotlin/AppTest.kt").apply {
            parentFile.mkdirs()
            writeText("class AppTest\n")
        }
        val resFile = File(projectDir, "src/test/resources/ages.txt").apply {
            parentFile.mkdirs()
            writeText("17\n18\n21\n")
        }
        val extraFile = File(projectDir, "testdata/cases.csv").apply {
            parentFile.mkdirs()
            writeText("10,true\n")
        }
        val project = DiscoveredProject(
            rootDir = projectDir,
            kind = ProjectKind.JVM_GRADLE,
            gradleExecutable = File(projectDir, "gradlew").path,
            defaultTestTask = "test",
            modulePath = null,
            mainSourceRoot = File(projectDir, "src/main/kotlin"),
            kotlinSourceFiles = listOf(srcFile),
            testSourceFiles = listOf(testFile),
        )
        val opts = CampaignOptions(
            rootDir = projectDir,
            checkpointFiles = if (change == "checkpoint_files_glob") listOf("testdata/**") else emptyList(),
            checkpointEnv = if (change == "checkpoint_env_val") listOf("TMT_TEST_MODE") else emptyList(),
        )
        val engine = CampaignEngine()
        val srcMap = mapOf("src/main/kotlin/App.kt" to srcFile.readText())
        val env1 = mapOf("TMT_TEST_MODE" to "strict")
        val (fp1, comps1) = engine.computeContextFingerprintAndComponents(project, opts, srcMap) { env1[it] }

        val cpFile = File(projectDir, ".tmt-cp.jsonl")
        val journal1 = CheckpointJournal(cpFile, fp1, comps1)
        journal1.append(
            Finding(
                id = "f1",
                status = FindingStatus.KILLED,
                evidence = EvidenceTag.REPLAYED,
                file = "src/main/kotlin/App.kt",
                line = 1,
                column = 27,
                rule = "comparison-boundary",
                expression = "x >= 10",
                mutation = "x > 10",
            ),
        )

        var env2 = env1
        when (change) {
            "resource_fixture" -> resFile.writeText("21\n")
            "checkpoint_files_glob" -> extraFile.writeText("10,false\n")
            "checkpoint_env_val" -> env2 = mapOf("TMT_TEST_MODE" to "relaxed")
        }

        val (fp2, comps2) = engine.computeContextFingerprintAndComponents(project, opts, srcMap) { env2[it] }
        val loadRes = CheckpointJournal(cpFile, fp2, comps2).loadCompletedWithDiagnostics()

        if (change == "unchanged") {
            assertEquals(fp1, fp2)
            assertTrue(loadRes.mismatchReasons.isEmpty())
            assertEquals(1, loadRes.completed.size)
        } else {
            assertNotEquals(fp1, fp2, "CheckpointChange=$change must invalidate fingerprint")
            assertTrue(loadRes.completed.isEmpty(), "CheckpointChange=$change must not reuse stale entries")
            assertTrue(loadRes.mismatchReasons.isNotEmpty())
            val expectedReason = when (change) {
                "resource_fixture" -> "resource/fixture files changed"
                "checkpoint_files_glob" -> "configured checkpoint_files changed"
                "checkpoint_env_val" -> "configured checkpoint_env changed"
                else -> error("unexpected")
            }
            assertTrue(expectedReason in loadRes.mismatchReasons, "Expected '$expectedReason' in ${loadRes.mismatchReasons}")
            assertFalse(cpFile.readText().contains("strict"), "Plaintext env value must never appear in checkpoint header")
        }
    }

    private fun verifyReportOutput(outcome: String, fmtName: String) {
        val format = OutputFormat.parse(fmtName)!!
        val report = when (outcome) {
            "baseline_failed" -> CampaignReport(
                profile = MutationProfile.TARGETED,
                exitCode = 1,
                evaluation = "baseline-failed",
                counts = VerdictClassifier.buildCounts(0, emptyList(), 0, 0, 0, 0, 0),
                findings = emptyList(),
                baselineFailure = BaselineFailureInfo("test", false, 120L, 1, listOf("AppTest.bad"), "Baseline test suite failed"),
            )
            "no_sites" -> CampaignReport(
                profile = MutationProfile.TARGETED,
                exitCode = 0,
                counts = VerdictClassifier.buildCounts(0, emptyList(), 0, 0, 0, 0, 0),
                findings = emptyList(),
            )
            "all_unreached" -> {
                val u = Finding(
                    id = "u1",
                    status = FindingStatus.UNREACHED,
                    evidence = EvidenceTag.OBSERVED,
                    file = "src/main/kotlin/A.kt",
                    line = 1,
                    column = 10,
                    rule = "comparison-boundary",
                    expression = "x >= 1",
                    mutation = "x > 1",
                )
                CampaignReport(
                    profile = MutationProfile.TARGETED,
                    exitCode = 0,
                    counts = VerdictClassifier.buildCounts(1, listOf(u), 0, 0, 0, 0, 0),
                    findings = listOf(u),
                )
            }
            else -> {
                val k = Finding(
                    id = "k1",
                    status = FindingStatus.KILLED,
                    evidence = EvidenceTag.REPLAYED,
                    file = "src/main/kotlin/A.kt",
                    line = 1,
                    column = 10,
                    rule = "comparison-boundary",
                    expression = "x >= 1",
                    mutation = "x > 1",
                )
                CampaignReport(
                    profile = MutationProfile.TARGETED,
                    exitCode = 0,
                    counts = VerdictClassifier.buildCounts(1, listOf(k), 1, 0, 0, 0, 0),
                    findings = listOf(k),
                )
            }
        }
        val rendered = Reporters.format(report, format)
        when (format) {
            OutputFormat.SARIF -> {
                val root = json.parseToJsonElement(rendered).jsonObject
                val inv = root["runs"]!!.jsonArray[0].jsonObject["invocations"]!!.jsonArray[0].jsonObject
                if (outcome == "baseline_failed") {
                    assertFalse(inv["executionSuccessful"]!!.jsonPrimitive.boolean)
                    val notes = inv["toolExecutionNotifications"]!!.jsonArray
                    assertTrue(notes.any { it.jsonObject["level"]!!.jsonPrimitive.content == "error" })
                } else {
                    assertTrue(inv["executionSuccessful"]!!.jsonPrimitive.boolean)
                }
            }
            OutputFormat.MARKDOWN -> {
                when (outcome) {
                    "baseline_failed" -> assertTrue(rendered.contains("BASELINE FAILED"))
                    "no_sites" -> {
                        assertTrue(rendered.contains("NO SITES"))
                        assertFalse(rendered.contains("No unsuppressed mutation gaps found."))
                    }
                    "all_unreached" -> {
                        assertTrue(rendered.contains("UNREACHED"))
                        assertFalse(rendered.contains("No unsuppressed mutation gaps found."))
                    }
                    "clean_pass" -> assertTrue(rendered.contains("PASS (0 gaps)"))
                }
            }
            OutputFormat.JSON -> {
                val parsed = json.decodeFromString<CampaignReport>(rendered)
                assertEquals(report.exitCode, parsed.exitCode)
            }
            else -> Unit
        }
    }

    private fun verifyMulFactor(mulFactor: String) {
        val expr = when (mulFactor) {
            "even_rhs_2" -> "v * 2 >= 5"
            "even_lhs_4" -> "4 * v >= 10"
            "odd_rhs_3" -> "v * 3 >= 5"
            else -> "v >= 5"
        }
        val src = "fun check(v: Int): Boolean = $expr\n"
        val cands = MutationCatalog.discover("src/main/kotlin/M.kt", src, MutationProfile.TARGETED).first
        val threshCands = cands.filter { it.rule == "integer-threshold" }
        val tag = threshCands.firstOrNull()?.probeSpec?.constraintTag
        when (mulFactor) {
            "even_rhs_2" -> {
                assertEquals("shl:1;int32", tag)
                val synthesized = ComparisonAnalysis.synthesizeAdjacentThresholds(ComparisonOp.GE, 5L, DomainConstraint.fromTag(tag))
                assertTrue(4L in synthesized && 7L in synthesized, "v*2 >= 5 should jump across unreachable 5 to 4 and 7, got $synthesized")
            }
            "even_lhs_4" -> {
                assertEquals("shl:2;int32", tag)
                val synthesized = ComparisonAnalysis.synthesizeAdjacentThresholds(ComparisonOp.GE, 10L, DomainConstraint.fromTag(tag))
                assertTrue(8L in synthesized && 13L in synthesized, "4*v >= 10 should jump across unreachable 10 to 8 and 13, got $synthesized")
            }
            "odd_rhs_3", "none" -> {
                assertEquals(null, tag)
            }
        }
    }

    private fun verifyExplainQuery(queryKind: String) {
        val finding = Finding(
            id = "deadbeef1234",
            status = FindingStatus.INPUT_GAP,
            evidence = EvidenceTag.OBSERVED,
            file = "src/main/kotlin/Foo.kt",
            line = 4,
            column = 12,
            rule = "integer-threshold",
            expression = "x >= 10",
            mutation = "x >= 9",
        )
        val report = CampaignReport(
            profile = MutationProfile.TARGETED,
            exitCode = 2,
            counts = VerdictClassifier.buildCounts(1, listOf(finding), 0, 0, 1, 0, 0),
            findings = listOf(finding),
        )
        val query = when (queryKind) {
            "posix_site" -> "src/main/kotlin/Foo.kt:4"
            "windows_site" -> "src\\main\\kotlin\\Foo.kt:4"
            "dot_slash_site" -> "./src/main/kotlin/Foo.kt:4:12"
            else -> "deadbeef1234"
        }
        val res = Reporters.resolveExplainTarget(report, query)
        assertTrue(res is ExplainResolution.Matched && res.finding.id == "deadbeef1234", "ExplainQuery=$queryKind failed: $res")
    }
}
