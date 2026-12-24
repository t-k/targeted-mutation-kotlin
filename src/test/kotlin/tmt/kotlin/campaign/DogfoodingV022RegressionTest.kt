package tmt.kotlin.campaign

import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.ast.MutationCatalog
import tmt.kotlin.cli.CliApp
import tmt.kotlin.cli.ConfigLoader
import tmt.kotlin.cli.TMT_VERSION
import tmt.kotlin.model.CampaignReport
import tmt.kotlin.model.EvidenceTag
import tmt.kotlin.model.Finding
import tmt.kotlin.model.FindingId
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.report.OutputFormat
import tmt.kotlin.report.Reporters
import tmt.kotlin.runner.PersistentWorkerPool
import tmt.kotlin.runner.ProcessRunner
import tmt.kotlin.runner.ProjectDiscovery
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Path

/**
 * Regression tests for v0.2.2 cross-language dogfooding feedback (2026-11-29 Go & npm reports).
 */
class DogfoodingV022RegressionTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `tmt-ignore rule-mutation selector suppresses only matching mutation on same line`() {
        val src = """
            fun gate(referer: String): Boolean {
                if (referer.isNotEmpty()) return true // tmt:ignore[condition-constant:true] always true is equivalent
                return false
            }
        """.trimIndent()

        val (candidates, _) = MutationCatalog.discover("src/main/kotlin/Csrf.kt", src, MutationProfile.FULL)
        val condTrue = candidates.first { it.rule == "condition-constant" && it.mutation == "true" }
        val condFalse = candidates.first { it.rule == "condition-constant" && it.mutation == "false" }

        assertEquals("always true is equivalent", condTrue.inlineSuppression)
        assertNull(condFalse.inlineSuppression, "condition-constant:false must NOT be suppressed")
    }

    @Test
    fun `tmt-ignore applies to comparison rules and supports rule-mutation operator selector`() {
        val src = """
            fun check(offset: Int): Boolean {
                return offset > 0 // tmt:ignore[comparison-boundary:>=,integer-threshold:1] offset 0 handled above
            }
        """.trimIndent()

        val (candidates, _) = MutationCatalog.discover("src/main/kotlin/Serialize.kt", src, MutationProfile.TARGETED)
        val boundary = candidates.first { it.rule == "comparison-boundary" }
        val negation = candidates.first { it.rule == "comparison-negation" }
        val thresh1 = candidates.first { it.rule == "integer-threshold" && it.probeSpec?.mutantCode == "thresh:1" }
        val threshNeg1 = candidates.firstOrNull { it.rule == "integer-threshold" && it.probeSpec?.mutantCode == "thresh:-1" }

        assertNotNull(boundary.inlineSuppression)
        assertNotNull(thresh1.inlineSuppression)
        assertNull(negation.inlineSuppression)
        if (threshNeg1 != null) assertNull(threshNeg1.inlineSuppression)
    }

    @Test
    fun `multiline logical chain reports dropped RHS on its own line so tmt-ignore does not hide earlier operands`() {
        val src = """
            fun isPii(a: Boolean, b: Boolean, c: Boolean, d: Boolean): Boolean {
                return a ||
                    b ||
                    c || // tmt:ignore[logical-operand] subsumed by d
                    d
            }
        """.trimIndent()

        val (candidates, _) = MutationCatalog.discover("src/main/kotlin/Mask.kt", src, MutationProfile.FULL)
        val dropC = candidates.first { it.rule == "logical-operand" && it.probeSpec?.mutantCode == "logic:lhs" && it.mutation.trim().endsWith("b") }
        val dropB = candidates.first { it.rule == "logical-operand" && it.probeSpec?.mutantCode == "logic:lhs" && it.mutation.trim() == "a" }

        assertEquals(4, dropC.span.startLine, "Dropping c should be reported on c's line (line 4)")
        assertNotNull(dropC.inlineSuppression, "Dropping c should be suppressed by line 4's tmt:ignore")
        assertEquals(3, dropB.span.startLine, "Dropping b should be reported on b's line (line 3)")
        assertNull(dropB.inlineSuppression, "Dropping b must NOT be suppressed by line 4's tmt:ignore")
    }

    @Test
    fun `inline block comment before subexpression targets only that subexpression`() {
        val src = """
            fun f(a: Int, b: Int): Boolean {
                return (a > 0) && (/* tmt:ignore[comparison-boundary] */ b > 0)
            }
        """.trimIndent()

        val (candidates, _) = MutationCatalog.discover("src/main/kotlin/Inline.kt", src, MutationProfile.TARGETED)
        val aBoundary = candidates.first { it.rule == "comparison-boundary" && it.expression == "a > 0" }
        val bBoundary = candidates.first { it.rule == "comparison-boundary" && it.expression == "b > 0" }

        assertNull(aBoundary.inlineSuppression, "Inline block comment before b must not suppress a")
        assertNotNull(bBoundary.inlineSuppression, "Inline block comment before b should suppress b")
    }

    @Test
    fun `unknown rule and unmatched tmt-ignore emit diagnostic warnings`() {
        val src = """
            fun f(x: Int): Int {
                // tmt:ignore[comparison-boundry] typo
                // tmt:ignore[elvis-operator] no elvis here
                return x + 1
            }
        """.trimIndent()

        val (candidates, _) = MutationCatalog.discover("src/main/kotlin/Warn.kt", src, MutationProfile.TARGETED)
        val warnings = MutationCatalog.validateInlineDirectives("src/main/kotlin/Warn.kt", src, candidates)

        assertTrue(warnings.any { it.contains("Unknown rule 'comparison-boundry'") && it.contains("comparison-boundary") })
        assertTrue(warnings.any { it.contains("did not match any mutation candidate") && it.contains("elvis-operator") })
    }

    @Test
    fun `unknown config key in tmt-toml is rejected with running version and did-you-mean`() {
        val typo = assertThrows(IllegalArgumentException::class.java) {
            ConfigLoader.parse("profile = \"full\"\nexclud = [\"**/gen/**\"]\n")
        }
        assertTrue(typo.message!!.contains("targeted-mutation-kotlin $TMT_VERSION"), typo.message)
        assertTrue(typo.message!!.contains("Did you mean 'exclude'?"), typo.message)
        val unknown = assertThrows(IllegalArgumentException::class.java) { ConfigLoader.parse("future_flag = true\n") }
        assertTrue(unknown.message!!.contains("Unknown key 'future_flag'"), unknown.message)
    }

    @Test
    fun `ProjectDiscovery rejects non-project subdirectory passed as root with actionable hint`(@TempDir tmp: Path) {
        val root = tmp.toFile()
        File(root, "settings.gradle.kts").writeText("rootProject.name = \"demo\"\n")
        File(root, "build.gradle.kts").writeText("plugins { kotlin(\"jvm\") }\n")
        val sub = File(root, "src/main/kotlin/features/tags").apply { mkdirs() }
        File(sub, "Tag.kt").writeText("fun tag(x: Int) = x > 0\n")

        val ex = assertThrows(IllegalArgumentException::class.java) {
            ProjectDiscovery.discover(rootDir = sub)
        }
        assertTrue(ex.message!!.contains("No Gradle build file found"), "Actual: ${ex.message}")
        assertTrue(ex.message!!.contains("src/main/kotlin/features/tags"), "Actual: ${ex.message}")
    }

    @Test
    fun `report-only renders partial checkpoint as valid JSON without running Gradle`(@TempDir tmp: Path) {
        val root = tmp.toFile()
        File(root, "settings.gradle.kts").writeText("rootProject.name = \"cp-demo\"\n")
        File(root, "build.gradle.kts").writeText("plugins { kotlin(\"jvm\") }\n")
        val srcFile = File(root, "src/main/kotlin/demo/Calc.kt").apply { parentFile.mkdirs() }
        srcFile.writeText(
            """
            package demo
            fun isPositive(x: Int): Boolean = x > 0
            """.trimIndent(),
        )

        val (_, candidates) = CampaignEngine().discoverCandidates(
            CampaignOptions(rootDir = root, profile = MutationProfile.TARGETED),
        )
        assertTrue(candidates.size >= 2)
        val first = candidates.first()

        val cpFile = File(root, "partial.jsonl")
        val journal = CheckpointJournal(cpFile)
        journal.append(
            Finding(
                id = first.id,
                status = FindingStatus.KILLED,
                evidence = EvidenceTag.REPLAYED,
                file = first.file,
                line = first.span.startLine,
                column = first.span.startColumn,
                rule = first.rule,
                expression = first.expression,
                mutation = first.mutation,
            ),
        )

        val outFile = File(root, "out.json")
        val outBuf = ByteArrayOutputStream()
        val errBuf = ByteArrayOutputStream()
        val exitCode = CliApp.run(
            arrayOf(
                "analyze",
                "--root", root.absolutePath,
                "--checkpoint", cpFile.absolutePath,
                "--report-only",
                "--format", "json",
                "--out", outFile.absolutePath,
            ),
            out = PrintStream(outBuf),
            err = PrintStream(errBuf),
        )

        assertEquals(3, exitCode, "Partial checkpoint report-only should exit 3 (incomplete)")
        assertTrue(outFile.isFile && outFile.length() > 0)
        val report = json.decodeFromString<CampaignReport>(outFile.readText())
        assertEquals(1, report.counts.killed)
        assertEquals(candidates.size - 1, report.counts.incomplete)
        assertTrue(report.findings.any { it.status == FindingStatus.NOT_EVALUATED })
    }

    @Test
    fun `ProcessRunner tracks forcedKill when timed-out child ignores SIGTERM`(@TempDir tmp: Path) {
        val isWin = System.getProperty("os.name").lowercase().contains("win")
        if (isWin) return
        val res = ProcessRunner.run(
            command = listOf("sh", "-c", "trap '' TERM; sleep 10"),
            workingDir = tmp.toFile(),
            timeoutSeconds = 1L,
            killGraceSeconds = 1L,
        )
        assertTrue(res.timedOut)
        assertTrue(res.forcedKill, "Process ignoring SIGTERM should record forcedKill=true")
    }

    @Test
    fun `PersistentWorkerPool formats crash reason with exit code, POSIX signal, lastTest, and stderr`() {
        val reason = PersistentWorkerPool.formatCrashReason(
            exitCode = 137,
            lastTest = "demo.CheckoutTest.testFreeShipping",
            stderr = "java.lang.OutOfMemoryError: Java heap space\n\tat demo.Checkout.run",
        )
        assertTrue(reason.contains("exit=137 (SIGKILL)"))
        assertTrue(reason.contains("lastTest=demo.CheckoutTest.testFreeShipping"))
        assertTrue(reason.contains("OutOfMemoryError"))
    }

    @Test
    fun `Reporters include forced_kills and warnings in text and markdown outputs`() {
        val finding = Finding(
            id = "abc123",
            status = FindingStatus.KILLED,
            evidence = EvidenceTag.REPLAYED,
            file = "src/main/kotlin/A.kt",
            line = 10,
            column = 5,
            rule = "comparison-boundary",
            expression = "x > 0",
            mutation = "x >= 0",
            timedOut = true,
            forcedKill = true,
        )
        val counts = VerdictClassifier.buildCounts(
            sites = 1,
            findings = listOf(finding),
            mutationReplays = 1,
            sourceRuns = 0,
            avoided = 0,
            auditRuns = 0,
            resumed = 0,
        )
        val report = CampaignReport(
            profile = MutationProfile.TARGETED,
            exitCode = 0,
            counts = counts,
            findings = listOf(finding),
            warnings = listOf("Inline suppression at A.kt:10 also matched 1 killed mutant(s)."),
        )

        val text = Reporters.format(report, OutputFormat.TEXT)
        assertTrue(text.contains("1 forced kills (raise --kill-grace)"), "Actual:\n$text")
        assertTrue(text.contains("warning: Inline suppression at A.kt:10"), "Actual:\n$text")

        val md = Reporters.format(report, OutputFormat.MARKDOWN)
        assertTrue(md.contains("### Warnings"))
        assertTrue(md.contains("Inline suppression at A.kt:10"))

        val jsonText = Reporters.format(report, OutputFormat.JSON)
        assertTrue(jsonText.contains("\"forced_kills\": 1"))
        assertTrue(jsonText.contains("\"warnings\""))

        val jsonlText = Reporters.format(report, OutputFormat.JSONL)
        assertTrue(jsonlText.contains("\"warnings\""))
    }

    @Test
    fun `same-line inline block comment suppresses only RHS logical operand and not LHS`() {
        val src = """
            fun check(a: Boolean, b: Boolean): Boolean {
                return a || /* tmt:ignore[logical-operand] */ b
            }
        """.trimIndent()

        val (candidates, _) = MutationCatalog.discover("src/main/kotlin/LogicInline.kt", src, MutationProfile.FULL)
        val dropRhs = candidates.first { it.rule == "logical-operand" && it.probeSpec?.mutantCode == "logic:lhs" }
        val dropLhs = candidates.first { it.rule == "logical-operand" && it.probeSpec?.mutantCode == "logic:rhs" }

        assertNotNull(dropRhs.inlineSuppression, "Same-line inline block comment before b must suppress dropping b")
        assertNull(dropLhs.inlineSuppression, "Same-line inline block comment before b must NOT suppress dropping a")
    }

    @Test
    fun `mutation selector does not match unchanged LHS tokens and malformed empty mutation selector does not widen`() {
        val src = """
            fun f(x: Int): Boolean {
                if (1 + x > 0) return true // tmt:ignore[integer-threshold:1,condition-constant:] narrow
                return false
            }
        """.trimIndent()

        val (candidates, _) = MutationCatalog.discover("src/main/kotlin/Selector.kt", src, MutationProfile.FULL)
        val thresh1 = candidates.first { it.rule == "integer-threshold" && it.probeSpec?.mutantCode == "thresh:1" }
        val threshNeg1 = candidates.first { it.rule == "integer-threshold" && it.probeSpec?.mutantCode == "thresh:-1" }
        val condTrue = candidates.first { it.rule == "condition-constant" && it.probeSpec?.mutantCode == "cond:true" }

        assertNotNull(thresh1.inlineSuppression)
        assertNull(threshNeg1.inlineSuppression, "integer-threshold:1 must not match thresh:-1 via unchanged LHS token '1'")
        assertNull(condTrue.inlineSuppression, "Malformed 'condition-constant:' must not widen to whole rule")

        val warnings = MutationCatalog.validateInlineDirectives("src/main/kotlin/Selector.kt", src, candidates)
        assertTrue(warnings.any { it.contains("Invalid inline suppression selector") })
    }

    @Test
    fun `multiline logical expression is kept when line filter targets only LHS line`() {
        val src = """
            fun f(a: Boolean, b: Boolean): Boolean {
                return a ||
                    b
            }
        """.trimIndent()

        val (candidates, _) = MutationCatalog.discover(
            relativeFile = "src/main/kotlin/Multi.kt",
            sourceText = src,
            profile = MutationProfile.FULL,
            lineRanges = listOf(tmt.kotlin.ast.LineRange(2, 2)),
        )
        assertTrue(candidates.any { it.rule == "logical-operand" && it.probeSpec?.mutantCode == "logic:lhs" })
    }

    @Test
    fun `report-only does not return exit 0 on context-mismatched checkpoint`(@TempDir tmp: Path) {
        val root = tmp.toFile()
        File(root, "settings.gradle.kts").writeText("rootProject.name = \"mismatch-demo\"\n")
        File(root, "build.gradle.kts").writeText("plugins { kotlin(\"jvm\") }\n")
        val srcFile = File(root, "src/main/kotlin/demo/Calc.kt").apply { parentFile.mkdirs() }
        srcFile.writeText("package demo\nfun isPositive(x: Int): Boolean = x > 0\n")
        val testFile = File(root, "src/test/kotlin/demo/CalcTest.kt").apply { parentFile.mkdirs() }
        testFile.writeText("package demo\nclass CalcTest\n")

        val (_, candidates) = CampaignEngine().discoverCandidates(
            CampaignOptions(rootDir = root, profile = MutationProfile.TARGETED),
        )
        val cpFile = File(root, "stale.jsonl")
        val staleJournal = CheckpointJournal(cpFile, contextFingerprint = "0000000000000000", contextComponents = mapOf("tests" to "old"))
        for (c in candidates) {
            staleJournal.append(
                Finding(
                    id = c.id,
                    status = FindingStatus.KILLED,
                    evidence = EvidenceTag.REPLAYED,
                    file = c.file,
                    line = c.span.startLine,
                    column = c.span.startColumn,
                    rule = c.rule,
                    expression = c.expression,
                    mutation = c.mutation,
                ),
            )
        }

        val outBuf = ByteArrayOutputStream()
        val errBuf = ByteArrayOutputStream()
        val exitCode = CliApp.run(
            arrayOf(
                "analyze",
                "--root", root.absolutePath,
                "--checkpoint", cpFile.absolutePath,
                "--report-only",
                "--format", "jsonl",
            ),
            out = PrintStream(outBuf),
            err = PrintStream(errBuf),
        )

        assertEquals(3, exitCode, "Mismatched checkpoint must exit 3 (incomplete), never 0")
        val outStr = outBuf.toString(Charsets.UTF_8)
        assertTrue(outStr.contains("context mismatch"), "JSONL summary must include mismatch warning:\n$outStr")
        assertTrue(outStr.contains("\"not-evaluated\""))
    }

    @Test
    fun `mutation selector works consistently across full and source-only profiles including integer-literal`() {
        val src = """
            fun f(x: Int): Int {
                val base = 0 // tmt:ignore[integer-literal:1] keep 1
                if (x > 0) return base // tmt:ignore[comparison-boundary:>=] boundary
                return 0
            }
        """.trimIndent()

        for (profile in listOf(MutationProfile.FULL, MutationProfile.SOURCE_ONLY)) {
            val (candidates, _) = MutationCatalog.discover("src/main/kotlin/Parity.kt", src, profile)
            val lit1 = candidates.first { it.rule == "integer-literal" && it.span.startLine == 2 && it.mutation == "1" }
            val litNeg1 = candidates.first { it.rule == "integer-literal" && it.span.startLine == 2 && it.mutation == "-1" }
            val cmpGe = candidates.first { it.rule == "comparison-boundary" && it.span.startLine == 3 }
            assertNotNull(lit1.inlineSuppression, "integer-literal:1 should suppress mutation '1' in $profile")
            assertNull(litNeg1.inlineSuppression, "integer-literal:1 must not suppress '-1' in $profile")
            assertNotNull(cmpGe.inlineSuppression, "comparison-boundary:>= should suppress in $profile")
        }
    }
}
