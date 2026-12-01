package tmt.kotlin.campaign

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.ast.MutationCatalog
import tmt.kotlin.cli.CliApp
import tmt.kotlin.cli.TMT_VERSION
import tmt.kotlin.model.CURRENT_TMT_VERSION
import tmt.kotlin.model.CampaignReport
import tmt.kotlin.model.ComparisonInfo
import tmt.kotlin.model.EvidenceTag
import tmt.kotlin.model.Finding
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.InlineIgnoreSelector
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.model.ProbeKind
import tmt.kotlin.model.ProbeSpec
import tmt.kotlin.model.SiteObservation
import tmt.kotlin.model.WorkerDiagnostic
import tmt.kotlin.report.ExplainResolution
import tmt.kotlin.report.OutputFormat
import tmt.kotlin.report.Reporters
import tmt.kotlin.runner.ProcessRunner
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path

/**
 * Regression tests for all v0.3.0 cross-language dogfooding feedback items (OB-38 through OB-47).
 */
class DogfoodingV030RegressionTest {

    @Test
    fun `OB-38 chained logical expressions assign distinct columns for logic rhs and accept both selector orders`() {
        val src = """
            package demo
            fun check(a: Boolean, b: Boolean, c: Boolean): Boolean = a && b && c
        """.trimIndent()

        val disc = MutationCatalog.discoverDetailed("src/Demo.kt", src, MutationProfile.FULL)
        val rhsDrops = disc.candidates.filter { it.rule == "logical-operand" && it.mutantTag == "logic:rhs" }
        assertEquals(2, rhsDrops.size, "Expected 2 logic:rhs candidates in `a && b && c`")
        assertTrue(
            rhsDrops[0].span.startColumn != rhsDrops[1].span.startColumn,
            "Chained logic:rhs candidates must have distinct columns: ${rhsDrops.map { it.span.startColumn }}",
        )

        // Both rule@col:mutation and rule:mutation@col work
        val selA = InlineIgnoreSelector.parse("logical-operator@60:||")
        val selB = InlineIgnoreSelector.parse("logical-operator:||@60")
        assertFalse(selA.invalid)
        assertFalse(selB.invalid)
        assertEquals(60, selA.column)
        assertEquals(60, selB.column)
        assertEquals("||", selA.mutationFilter)
        assertEquals("||", selB.mutationFilter)
    }

    @Test
    fun `OB-38 natural alias boundary regex does not conflate == null with === null and supports no-space`() {
        val eqNull = InlineIgnoreSelector.parse("comparison-negation:== null")
        assertTrue(eqNull.matches("comparison-negation", "x == null", "op:==", 10))
        assertTrue(eqNull.matches("comparison-negation", "x==null", "op:==", 10))
        assertFalse(eqNull.matches("comparison-negation", "x === null", "op:===", 10))
        assertFalse(eqNull.matches("comparison-negation", "x != null", "op:!=", 10))

        val strictEqNull = InlineIgnoreSelector.parse("comparison-negation:=== null")
        assertTrue(strictEqNull.matches("comparison-negation", "x === null", null, 10))
        assertFalse(strictEqNull.matches("comparison-negation", "x == null", null, 10))
    }

    @Test
    fun `OB-38 unmatched inline ignore lists available selectors and typo hint, while auto-suppressed emits Redundant`() {
        val src = """
            package demo
            import kotlin.math.truncate
            fun f(x: Int, d: Double): Double {
                val a = d.coerceAtLeast(0.0)
                val t = truncate(a / 100.0) // tmt:ignore[method-alternative:floor] non-negative
                val c = x >= 10 // tmt:ignore[comparison-boundary:>=] typo
                return t + if (c) 1.0 else 0.0
            }
        """.trimIndent()

        val disc = MutationCatalog.discoverDetailed("src/Demo.kt", src, MutationProfile.FULL)
        val warns = MutationCatalog.validateInlineDirectives("src/Demo.kt", src, disc.candidates, false, disc.autoSuppressed)
        assertTrue(
            warns.any { it.contains("Redundant") && it.contains("already auto-suppressed as equivalent") },
            "Expected Redundant auto-suppressed warning, got: $warns",
        )
        assertTrue(
            warns.any { it.contains("Available on line 6:") && it.contains("comparison-boundary@") },
            "Expected available selector hint on line 6, got: $warns",
        )

        // Nested `(a || b) || c` outer swap to `&&` must NOT be matched by `:||`
        val nestedSrc = "fun g(a: Boolean, b: Boolean, c: Boolean): Boolean = (a || b) || c\n"
        val nestedDisc = MutationCatalog.discoverDetailed("src/Nested.kt", nestedSrc, MutationProfile.FULL)
        val outerSwap = nestedDisc.candidates.first { it.rule == "logical-operator" && it.mutation == "(a || b) && c" }
        val orSel = InlineIgnoreSelector.parse("logical-operator:||")
        val andSel = InlineIgnoreSelector.parse("logical-operator:&&")
        assertFalse(orSel.matches(outerSwap.rule, outerSwap.mutation, outerSwap.mutantTag, outerSwap.span.startColumn))
        assertTrue(andSel.matches(outerSwap.rule, outerSwap.mutation, outerSwap.mutantTag, outerSwap.span.startColumn))
    }

    @Test
    fun `OB-39 logical swap and logic rhs are pruned only when operands are pure and observed values never differ`() {
        val engine = CampaignEngine()
        val pureSwapOr = ProbeSpec(siteId = 1, kind = ProbeKind.LOGICAL_OR, constraintTag = "pure-both", mutantCode = "logic:swap")
        val pureRhsOr = ProbeSpec(siteId = 1, kind = ProbeKind.LOGICAL_OR, constraintTag = "pure-both", mutantCode = "logic:rhs")
        val impureSwapOr = ProbeSpec(siteId = 1, kind = ProbeKind.LOGICAL_OR, constraintTag = "pure-lhs", mutantCode = "logic:swap")
        val impureRhsOr = ProbeSpec(siteId = 1, kind = ProbeKind.LOGICAL_OR, constraintTag = "pure-rhs", mutantCode = "logic:rhs")

        // For `a || b`, bit 2 (4) means `(a=false, b=false)` -> both `a || b` and `a && b` evaluate to `false`
        val onlyFalseFalse = SiteObservation(siteId = 1, hitCount = 3, orderMask = 4)
        assertTrue(engine.isObservationEquivalent(pureSwapOr, onlyFalseFalse))
        assertTrue(engine.isObservationEquivalent(pureRhsOr, onlyFalseFalse))
        // Impure operands must NEVER be pruned even when boolean results match
        assertFalse(engine.isObservationEquivalent(impureSwapOr, onlyFalseFalse))
        assertFalse(engine.isObservationEquivalent(impureRhsOr, onlyFalseFalse))

        // Once `(a=false, b=true)` (bit 1 = 2) is observed, `||` and `&&` differ -> must NOT prune swap
        val sawFalseTrue = SiteObservation(siteId = 1, hitCount = 4, orderMask = 4 or 2)
        assertFalse(engine.isObservationEquivalent(pureSwapOr, sawFalseTrue))
        // `logic:rhs` (`a || b` -> `b`) still agrees when `a=false` always (bit 0 == 0) and lhs is pure
        assertTrue(engine.isObservationEquivalent(pureRhsOr, sawFalseTrue))

        // Once `a=true` (bit 0 = 1) is observed, `logic:rhs` can differ -> must NOT prune
        val sawTrue = SiteObservation(siteId = 1, hitCount = 5, orderMask = 1)
        assertFalse(engine.isObservationEquivalent(pureRhsOr, sawTrue))
    }

    @Test
    fun `OB-40 lexical val propagation infers non-negative safely and blocks abs MIN_VALUE, negative double bound, var, destructuring, and shadowing`() {
        val src = """
            package demo
            import kotlin.math.abs
            fun okVal(x: Int): Boolean {
                val a = x.coerceAtLeast(0)
                return a >= 0
            }
            fun unsafeAbs(x: Int): Boolean {
                val a = abs(x)
                return a >= 0
            }
            fun negDoubleCoerce(x: Double): Boolean {
                val a = x.coerceAtLeast(-0.5)
                return a >= 0.0
            }
            fun badVar(x: Int): Boolean {
                var a = x.coerceAtLeast(0)
                a = -5
                return a >= 0
            }
            fun badDestructure(x: Int, p: Pair<Int, Int>): Boolean {
                val a = x.coerceAtLeast(0)
                if (x > 0) {
                    val (a) = p
                    return a >= 0
                }
                return false
            }
            fun badShadow(x: Int): Boolean {
                val a = x.coerceAtLeast(0)
                if (x > 0) {
                    val a = x
                    return a >= 0
                }
                return false
            }
        """.trimIndent()

        val disc = MutationCatalog.discoverDetailed("src/Demo.kt", src, MutationProfile.TARGETED)
        val okThresh = disc.candidates.filter { it.enclosingScope == "okVal" && it.rule == "integer-threshold" }
        assertTrue(okThresh.none { it.mutation.contains("-1") }, "okVal must skip unreachable -1 threshold: $okThresh")

        val absThresh = disc.candidates.filter { it.enclosingScope == "unsafeAbs" && it.rule == "integer-threshold" }
        assertTrue(absThresh.any { it.mutation.contains("-1") }, "abs(Int.MIN_VALUE) can be negative so must NOT auto-drop -1")

        val negCoerce = disc.candidates.first { it.enclosingScope == "negDoubleCoerce" && it.rule == "comparison-boundary" }
        assertNull(negCoerce.probeSpec?.constraintTag, "coerceAtLeast(-0.5) must NOT be classified non-negative")

        val badVarThresh = disc.candidates.filter { it.enclosingScope == "badVar" && it.rule == "integer-threshold" }
        assertTrue(badVarThresh.any { it.mutation.contains("-1") }, "badVar must NOT assume non-negative for var")

        val badDestrThresh = disc.candidates.filter { it.enclosingScope == "badDestructure" && it.rule == "integer-threshold" }
        assertTrue(badDestrThresh.any { it.mutation.contains("-1") }, "badDestructure must NOT leak outer val past destructuring")

        val badShadowThresh = disc.candidates.filter { it.enclosingScope == "badShadow" && it.rule == "integer-threshold" }
        assertTrue(badShadowThresh.any { it.mutation.contains("-1") }, "badShadow must NOT leak outer val past inner shadowing")
    }

    @Test
    fun `OB-41 likely-equivalent annotation covers clamp and immutable zero-diff guard while excluding +1 offset and mutated var`() {
        val src = """
            package demo
            fun clampZero(days: Int): Int = if (days <= 0) 0 else days
            fun zeroDiffGuard(days: Int, grace: Int): Int {
                if (days <= grace) return 0
                val billable = days - grace
                return billable
            }
            fun nonEquivOffset(days: Int, grace: Int): Int {
                if (days <= grace) return 0
                val billable = days - grace
                return billable + 1
            }
            fun nonEquivVar(days: Int, grace: Int): Int {
                if (days <= grace) return 0
                var billable = days - grace
                billable = 1
                return billable
            }
        """.trimIndent()

        val disc = MutationCatalog.discoverDetailed("src/Demo.kt", src, MutationProfile.FULL)

        val clampCand = disc.candidates.first { it.enclosingScope == "clampZero" && it.rule == "comparison-boundary" }
        assertNotNull(clampCand.likelyEquivalentReason, "clampZero should have likelyEquivalentReason")

        val guardCand = disc.candidates.first { it.enclosingScope == "zeroDiffGuard" && it.rule == "comparison-boundary" }
        assertNotNull(guardCand.likelyEquivalentReason, "zeroDiffGuard should have likelyEquivalentReason")

        val offsetCand = disc.candidates.first { it.enclosingScope == "nonEquivOffset" && it.rule == "comparison-boundary" }
        assertNull(offsetCand.likelyEquivalentReason, "nonEquivOffset with +1 must NOT be marked likely-equivalent")

        val varCand = disc.candidates.first { it.enclosingScope == "nonEquivVar" && it.rule == "comparison-boundary" }
        assertNull(varCand.likelyEquivalentReason, "nonEquivVar with reassignment must NOT be marked likely-equivalent")
    }

    @Test
    fun `OB-42 text and markdown share exact counts, group unloaded files, and hide redundant assertion hint on likely-equivalent`() {
        val f1 = Finding(
            id = "aaaa1111bbbb2222",
            status = FindingStatus.ASSERTION_GAP,
            evidence = EvidenceTag.REPLAYED,
            file = "src/Pricing.kt",
            line = 12,
            column = 9,
            rule = "comparison-boundary",
            expression = "days <= 0",
            mutation = "days < 0",
            comparison = ComparisonInfo("days", "<=", "0"),
            observedTests = listOf("PricingTest.t1"),
            likelyEquivalentReason = "clamp boundary: both branches return 0 when days == 0",
            ignoreSnippet = "// tmt:ignore[comparison-boundary@9:<] clamp boundary",
        )
        val f2 = Finding(
            id = "cccc3333dddd4444",
            status = FindingStatus.UNREACHED,
            evidence = EvidenceTag.OBSERVED,
            file = "src/Main.kt",
            line = 5,
            column = 1,
            rule = "comparison-boundary",
            expression = "args.size >= 1",
            mutation = "args.size > 1",
        )
        val counts = VerdictClassifier.buildCounts(2, listOf(f1, f2), 1, 0, 0, 0, 0, skippedPriorReport = 4)
        val report = CampaignReport(
            profile = MutationProfile.TARGETED,
            exitCode = 2,
            counts = counts,
            findings = listOf(f1, f2),
            workerDiagnostics = listOf(WorkerDiagnostic("unactivated-failure", 1, "PricingTest.t1", f1.id, null, "src/Pricing.kt", 12)),
        )

        assertEquals(CURRENT_TMT_VERSION, report.version)
        assertEquals(CURRENT_TMT_VERSION, TMT_VERSION)

        val text = Reporters.formatText(report)
        assertTrue(text.contains("likely-equivalent: clamp boundary"))
        assertTrue(text.contains("suppress: // tmt:ignore[comparison-boundary@9:<]"))
        assertTrue(text.contains("tests that observed the change: PricingTest.t1"), "Must preserve observed tests on ASSERTION GAP")
        assertTrue(text.contains("Unloaded by tests: src/Main.kt (1 unreached edits; consider --exclude)"))
        assertTrue(text.contains("summary by file:"))
        assertTrue(text.contains("4 skipped (prior report)"))
        assertTrue(text.contains("at=src/Pricing.kt:12"))

        val md = Reporters.formatMarkdown(report)
        assertTrue(md.contains("### Unloaded by Tests"))
        assertTrue(md.contains("### Summary by File"))
        assertTrue(md.contains("Skipped (prior report)"))
        assertTrue(md.contains("at=`src/Pricing.kt:12`"))

        // Markdown escaping for pipe and backtick in file path and test name
        val tricky = f1.copy(file = "src/A|B`C.kt", observedTests = listOf("Test|`Name"))
        val trickyReport = report.copy(findings = listOf(tricky))
        val trickyMd = Reporters.formatMarkdown(trickyReport)
        val tableRow = trickyMd.lines().first { it.startsWith("| **ASSERTION GAP**") }
        assertTrue(tableRow.contains("src/A\\|B'C.kt"), "Pipe and backtick in file must be escaped: $tableRow")
        assertTrue(tableRow.contains("Test\\|'Name"), "Pipe and backtick in test name must be escaped: $tableRow")
    }

    @Test
    fun `OB-42 CLI suggests Did you mean for unknown subcommand and flag typos`() {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val codeSub = CliApp.run(arrayOf("analize"), PrintStream(out), PrintStream(err))
        assertEquals(1, codeSub)
        assertTrue(err.toString().contains("Did you mean 'analyze'?"), "Expected subcommand typo hint: ${err}")

        err.reset()
        val codeFlag = CliApp.run(arrayOf("analyze", "--formt", "json"), PrintStream(out), PrintStream(err))
        assertEquals(1, codeFlag)
        assertTrue(err.toString().contains("Did you mean '--format'?"), "Expected flag typo hint: ${err}")
    }

    @Test
    fun `OB-44 explain resolves exact id over site over prefix and reads from stdin pipe`() {
        val f1 = Finding(
            id = "deadbeef00001111",
            status = FindingStatus.INPUT_GAP,
            evidence = EvidenceTag.OBSERVED,
            file = "src/Calc.kt",
            line = 10,
            column = 5,
            rule = "comparison-boundary",
            expression = "x >= 10",
            mutation = "x > 10",
            replacement = "x > 10",
            comparison = ComparisonInfo("x", ">=", "10"),
            distinguishingInput = "10",
        )
        val f2 = Finding(
            id = "deadbeef99992222",
            status = FindingStatus.ASSERTION_GAP,
            evidence = EvidenceTag.REPLAYED,
            file = "src/Calc.kt",
            line = 10,
            column = 5,
            rule = "comparison-negation",
            expression = "x >= 10",
            mutation = "x < 10",
            observedTests = listOf("CalcTest.basic"),
        )
        val counts = VerdictClassifier.buildCounts(2, listOf(f1, f2), 1, 0, 1, 0, 0)
        val report = CampaignReport(profile = MutationProfile.TARGETED, exitCode = 2, counts = counts, findings = listOf(f1, f2))

        // Exact ID takes priority even when site collides
        assertEquals(ExplainResolution.Matched(f1), Reporters.resolveExplainTarget(report, "deadbeef00001111"))
        // Ambiguous prefix returns Ambiguous
        assertTrue(Reporters.resolveExplainTarget(report, "deadbeef") is ExplainResolution.Ambiguous)
        // Unique prefix resolves
        assertEquals(ExplainResolution.Matched(f2), Reporters.resolveExplainTarget(report, "deadbeef9999"))

        // CLI explain reading JSON from stdin pipe
        val reportJson = Reporters.formatJson(report)
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val code = CliApp.run(
            args = arrayOf("explain", "deadbeef0000"),
            out = PrintStream(out),
            err = PrintStream(err),
            stdin = ByteArrayInputStream(reportJson.toByteArray(Charsets.UTF_8)),
        )
        assertEquals(0, code, "Expected exit 0, stderr: $err")
        val stdoutStr = out.toString()
        assertTrue(stdoutStr.contains("id: deadbeef00001111"))
        assertTrue(stdoutStr.contains("comparison: lhs=x, op=>=, rhs=10"))
        assertTrue(stdoutStr.contains("copyable ignore: // tmt:ignore[comparison-boundary@5"))
    }

    @Test
    fun `OB-45 emitJunitTodos refuses symlink overwrite and skips empty file on zero gaps`(@TempDir tempDir: Path) {
        val gapFinding = Finding(
            id = "1111222233334444",
            status = FindingStatus.INPUT_GAP,
            evidence = EvidenceTag.OBSERVED,
            file = "src/Foo.kt",
            line = 8,
            column = 12,
            rule = "comparison-boundary",
            expression = "x >= 5",
            mutation = "x > 5",
        )
        val gapReport = CampaignReport(
            profile = MutationProfile.TARGETED,
            exitCode = 2,
            counts = VerdictClassifier.buildCounts(1, listOf(gapFinding), 0, 0, 1, 0, 0),
            findings = listOf(gapFinding),
        )

        // Symlink target (even dangling) must be refused
        val danglingTarget = tempDir.resolve("nonexistent.kt")
        val symlinkPath = tempDir.resolve("SymlinkTodoTest.kt")
        Files.createSymbolicLink(symlinkPath, danglingTarget)
        var threw = false
        try {
            Reporters.emitJunitTodos(gapReport, symlinkPath.toFile())
        } catch (_: FileAlreadyExistsException) {
            threw = true
        }
        assertTrue(threw, "Must refuse writing through a symlink")

        // Kotlin keyword filename (`when.kt`), `$` in path, and CR in expression produce valid escaped Kotlin
        val trickyGap = gapFinding.copy(file = "src/price\$calc.kt", expression = "x >= 5\rbar")
        val trickyReport = gapReport.copy(findings = listOf(trickyGap))
        val keywordOut = tempDir.resolve("when.kt").toFile()
        val kwRes = Reporters.emitJunitTodos(trickyReport, keywordOut)
        assertTrue(kwRes.written)
        val emittedCode = keywordOut.readText()
        assertTrue(emittedCode.contains("class whenTests {"), "Keyword filename must be suffixed: $emittedCode")
        assertTrue(emittedCode.contains("price\\\$calc.kt"), "Dollar sign must be escaped in Kotlin string: $emittedCode")
        assertFalse(emittedCode.contains('\r'), "CR must be stripped from emitted comments/strings")

        // Malformed JSONL line is rejected with line number in explain
        val badJsonl = "${Reporters.formatJsonl(gapReport)}not-valid-json\n"
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val badCode = CliApp.run(
            args = arrayOf("explain", gapFinding.id),
            out = PrintStream(out),
            err = PrintStream(err),
            stdin = ByteArrayInputStream(badJsonl.toByteArray(Charsets.UTF_8)),
        )
        assertEquals(1, badCode)
        assertTrue(err.toString().contains("line 3"), "Expected line-numbered JSONL error, got: $err")

        // Clean report skips file creation
        val cleanReport = CampaignReport(
            profile = MutationProfile.TARGETED,
            exitCode = 0,
            counts = VerdictClassifier.buildCounts(0, emptyList(), 0, 0, 0, 0, 0),
            findings = emptyList(),
        )
        val outClean = tempDir.resolve("ZeroGapTest.kt").toFile()
        val res = Reporters.emitJunitTodos(cleanReport, outClean)
        assertFalse(res.written)
        assertEquals("zero-gaps", res.skippedReason)
        assertFalse(outClean.exists())
    }

    @Test
    fun `OB-46 undo-changes marks pure additions as addedOnly and includes deleted code snippet`(@TempDir tempDir: Path) {
        val repo = tempDir.toFile()
        fun git(vararg args: String) {
            val res = ProcessRunner.run(listOf("git") + args.toList(), repo, timeoutSeconds = 15L)
            assertEquals(0, res.exitCode, "git ${args.joinToString(" ")} failed: ${res.stderr}")
        }
        git("init")
        git("config", "user.email", "test@example.com")
        git("config", "user.name", "Test")
        git("config", "commit.gpgsign", "false")

        val ktFile = File(repo, "src/Demo.kt").apply {
            parentFile.mkdirs()
            writeText("fun keep() = 1\nfun removedLine() = 2\n")
        }
        git("add", "src/Demo.kt")
        git("commit", "-m", "initial")

        // Delete one line and add a new line
        ktFile.writeText("fun keep() = 1\nfun brandNew() = 3\n")
        val modCandidates = GitIntegration.buildUndoChangeCandidates(repo, "HEAD", listOf("src/Demo.kt"))
        assertTrue(modCandidates.isNotEmpty())

        // Pure addition hunk
        ktFile.writeText("fun keep() = 1\nfun removedLine() = 2\nfun addedOnlyFn() = 99\n")
        val addCandidates = GitIntegration.buildUndoChangeCandidates(repo, "HEAD", listOf("src/Demo.kt"))
        assertEquals(1, addCandidates.size)
        assertTrue(addCandidates[0].mutation.contains("addedOnly"), "Expected addedOnly wording, got: ${addCandidates[0].mutation}")

        // Pure deletion hunk
        ktFile.writeText("fun keep() = 1\n")
        val delCandidates = GitIntegration.buildUndoChangeCandidates(repo, "HEAD", listOf("src/Demo.kt"))
        assertEquals(1, delCandidates.size)
        assertTrue(delCandidates[0].expression.contains("removedLine"), "Expected deleted snippet, got: ${delCandidates[0].expression}")
    }

    @Test
    fun `OB-47 WitnessSynthesizer blocks early-return same-literal trap and lambda shadowing, and progress throttles with ETA`() {
        val src = """
            package demo
            val LIMIT = 10
            fun withEarlyReturn(x: Int): Boolean {
                if (x < 0) return false
                return x >= 10
            }
            fun withLambdaShadow(x: Int): Boolean {
                listOf(1).forEach { LIMIT -> println(LIMIT) }
                return x >= LIMIT
            }
        """.trimIndent()
        val disc = MutationCatalog.discoverDetailed("src/Demo.kt", src, MutationProfile.TARGETED)
        val earlyCand = disc.candidates.first { it.enclosingScope == "withEarlyReturn" && it.expression == "x >= 10" && it.rule == "comparison-boundary" }
        // Distinguishing input 9 expects false, which matches `return false` early return -> must suppress
        assertNull(WitnessSynthesizer.suggestForComparison(src, earlyCand, 9L))

        val shadowCand = disc.candidates.first { it.enclosingScope == "withLambdaShadow" && it.rule == "comparison-boundary" }
        assertNull(WitnessSynthesizer.suggestForComparison(src, shadowCand, null))

        // ThrottledProgressReporter: throttles intermediate messages, prints ETA, and flushes final pending
        val errBuf = ByteArrayOutputStream()
        var fakeNow = 1000L
        val reporter = CliApp.ThrottledProgressReporter(PrintStream(errBuf), minIntervalMs = 250L) { fakeNow }
        reporter.onProgress("Replay [1/10]: a")
        fakeNow += 50L
        reporter.onProgress("Replay [2/10]: b") // throttled
        fakeNow += 300L
        reporter.onProgress("Replay [3/10]: c") // printed with ETA
        fakeNow += 50L
        reporter.onProgress("Replay [4/10]: d") // throttled, pending
        reporter.flushFinal()

        val lines = errBuf.toString().lines().filter { it.isNotBlank() }
        assertEquals(3, lines.size, "Expected 3 lines (1st, 3rd, final flush), got: $lines")
        assertTrue(lines[1].contains("ETA ~"), "Expected ETA in progress line: ${lines[1]}")
        assertTrue(lines[2].contains("[4/10]"), "Expected final flush of pending message: ${lines[2]}")
    }
}
