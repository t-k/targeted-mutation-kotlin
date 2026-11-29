package tmt.kotlin.campaign

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.ast.LineRange
import tmt.kotlin.ast.MutationCatalog
import tmt.kotlin.cli.CliApp
import tmt.kotlin.cli.ConfigLoader
import tmt.kotlin.model.CampaignReport
import tmt.kotlin.model.EvidenceTag
import tmt.kotlin.model.Finding
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.report.OutputFormat
import tmt.kotlin.report.Reporters
import tmt.kotlin.runner.ProcessRunner
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Path

/**
 * Regression tests for issues identified across the 6 language dogfooding reports
 * (Rust, TypeScript, Swift, Python, Go, FStar/Pulse).
 */
class CrossLangDogfoodingRegressionTest {

    private fun createSimpleProject(dir: File, name: String = "demo"): File {
        File(dir, "settings.gradle.kts").writeText("rootProject.name = \"$name\"\n")
        File(dir, "build.gradle.kts").writeText("plugins { kotlin(\"jvm\") }\n")
        val src = File(dir, "src/main/kotlin/Shipping.kt")
        src.parentFile.mkdirs()
        src.writeText(
            """
            const val FREE_SHIPPING_MIN = 5_000

            fun qualifies(subtotal: Int): Boolean = subtotal >= 5_000
            fun qualifiesConst(subtotal: Int): Boolean = subtotal >= FREE_SHIPPING_MIN
            """.trimIndent() + "\n",
        )
        return src
    }

    @Test
    fun `unknown rule or exclude-rule fails fast with closest-match suggestion`() {
        val ex1 = assertThrows(IllegalArgumentException::class.java) {
            MutationCatalog.validateRules(listOf("comparison-boundry"), "--rule", allowExcludeModifiers = false)
        }
        assertTrue(ex1.message!!.contains("Did you mean 'comparison-boundary'?"), "Got: ${ex1.message}")

        val ex2 = assertThrows(IllegalArgumentException::class.java) {
            MutationCatalog.validateRules(listOf("integer-threshhold"), "--exclude-rule", allowExcludeModifiers = true)
        }
        assertTrue(ex2.message!!.contains("Did you mean 'integer-threshold'?"), "Got: ${ex2.message}")

        // Valid exclude modifier is accepted for --exclude-rule but rejected for --rule
        MutationCatalog.validateRules(listOf("string-literal:messages"), "--exclude-rule", allowExcludeModifiers = true)
        assertThrows(IllegalArgumentException::class.java) {
            MutationCatalog.validateRules(listOf("string-literal:messages"), "--rule", allowExcludeModifiers = false)
        }
    }

    @Test
    fun `unmatched --lines path, out-of-range line, unmatched --include, and unknown --candidate all exit 1`(@TempDir tmp: Path) {
        val root = tmp.toFile()
        createSimpleProject(root)

        val engine = CampaignEngine()

        // 1. Typo in --lines file path
        val pathEx = assertThrows(IllegalArgumentException::class.java) {
            engine.discoverCandidates(
                CampaignOptions(
                    rootDir = root,
                    lineFilters = mapOf("src/main/kotlin/Shiping.kt" to listOf(LineRange(3, 3))),
                ),
            )
        }
        assertTrue(pathEx.message!!.contains("did not match"))

        // 2. Out-of-bounds line number
        val lineEx = assertThrows(IllegalArgumentException::class.java) {
            engine.discoverCandidates(
                CampaignOptions(
                    rootDir = root,
                    lineFilters = mapOf("src/main/kotlin/Shipping.kt" to listOf(LineRange(999, 999))),
                ),
            )
        }
        assertTrue(lineEx.message!!.contains("out of bounds"))

        // 3. Valid line with no mutation candidates returns empty cleanly (unless --fail-on-empty)
        val (_, emptyLineCands) = engine.discoverCandidates(
            CampaignOptions(
                rootDir = root,
                lineFilters = mapOf("src/main/kotlin/Shipping.kt" to listOf(LineRange(1, 1))),
            ),
        )
        assertTrue(emptyLineCands.isEmpty())

        // 4. Unmatched --include glob throws
        val incEx = assertThrows(IllegalArgumentException::class.java) {
            engine.discoverCandidates(
                CampaignOptions(
                    rootDir = root,
                    includeGlobs = listOf("nonexistent/**/*.kt"),
                ),
            )
        }
        assertTrue(incEx.message!!.contains("--include"))

        // 5. Unknown --candidate ID throws
        val candEx = assertThrows(IllegalArgumentException::class.java) {
            engine.discoverCandidates(
                CampaignOptions(
                    rootDir = root,
                    candidateIdFilter = "deadbeef00000000",
                ),
            )
        }
        assertTrue(candEx.message!!.contains("deadbeef00000000"))

        // 6. --fail-on-empty turns valid-but-empty line into exit 1 via CLI
        val outBuf = ByteArrayOutputStream()
        val errBuf = ByteArrayOutputStream()
        val code = CliApp.run(
            arrayOf("list", "--root", root.absolutePath, "--lines", "src/main/kotlin/Shipping.kt:1", "--fail-on-empty"),
            PrintStream(outBuf),
            PrintStream(errBuf),
        )
        assertEquals(1, code)
        assertTrue(errBuf.toString().contains("--fail-on-empty"))
    }

    @Test
    fun `list rejects unsupported --format sarif and supports --format markdown`(@TempDir tmp: Path) {
        val root = tmp.toFile()
        createSimpleProject(root)

        val sarifOut = ByteArrayOutputStream()
        val sarifErr = ByteArrayOutputStream()
        val sarifCode = CliApp.run(
            arrayOf("list", "--root", root.absolutePath, "--format", "sarif"),
            PrintStream(sarifOut),
            PrintStream(sarifErr),
        )
        assertEquals(1, sarifCode)
        assertTrue(sarifErr.toString().contains("Unsupported --format 'sarif'"), "Got: ${sarifErr}")

        val mdOut = ByteArrayOutputStream()
        val mdErr = ByteArrayOutputStream()
        val mdCode = CliApp.run(
            arrayOf("list", "--root", root.absolutePath, "--format", "markdown"),
            PrintStream(mdOut),
            PrintStream(mdErr),
        )
        assertEquals(0, mdCode)
        val mdText = mdOut.toString()
        assertTrue(mdText.contains("| Location | Rule | ID | Expression -> Mutation |"))
        assertTrue(mdText.contains("comparison-boundary"))
    }

    @Test
    fun `replay-survivors reports stale IDs with original location and respects --allow-stale-survivors`(@TempDir tmp: Path) {
        val root = tmp.toFile()
        val src = createSimpleProject(root)
        val engine = CampaignEngine()

        val (_, initialCands) = engine.discoverCandidates(CampaignOptions(rootDir = root))
        assertTrue(initialCands.size >= 2)
        val findings = initialCands.take(2).map { c ->
            Finding(
                id = c.id,
                status = FindingStatus.INPUT_GAP,
                evidence = EvidenceTag.OBSERVED,
                file = c.file,
                line = c.span.startLine,
                column = c.span.startColumn,
                rule = c.rule,
                expression = c.expression,
                mutation = c.mutation,
            )
        }
        val counts = VerdictClassifier.buildCounts(2, findings, 0, 0, 2, 0, 0)
        val report = CampaignReport(profile = MutationProfile.TARGETED, exitCode = 2, counts = counts, findings = findings)
        val reportFile = File(root, "prev-report.json")
        reportFile.writeText(Reporters.formatJson(report))

        // Mutate the threshold in source so the first candidate IDs become stale
        src.writeText(src.readText().replace("subtotal >= 5_000", "subtotal >= 6_000"))

        val staleEx = assertThrows(IllegalArgumentException::class.java) {
            engine.discoverCandidates(CampaignOptions(rootDir = root, replaySurvivorsFile = reportFile))
        }
        assertTrue(staleEx.message!!.contains("Shipping.kt"), "Must include original file: ${staleEx.message}")
        assertTrue(staleEx.message!!.contains("--allow-stale-survivors"))

        // With --allow-stale-survivors, does not throw
        val (_, remaining) = engine.discoverCandidates(
            CampaignOptions(rootDir = root, replaySurvivorsFile = reportFile, allowStaleSurvivors = true),
        )
        assertTrue(remaining.size < findings.size)
    }

    @Test
    fun `baseline rejects cross-project mix-up and text output shows baseline path when suppressing`(@TempDir tmp: Path) {
        val f = tmp.resolve("pricing-baseline.json").toFile()
        val finding = Finding(
            id = "abc12345",
            status = FindingStatus.INPUT_GAP,
            evidence = EvidenceTag.OBSERVED,
            file = "src/main/kotlin/Shipping.kt",
            line = 3,
            column = 40,
            rule = "comparison-boundary",
            expression = "subtotal >= 5_000",
            mutation = "subtotal > 5_000",
            suppression = "baseline",
        )
        val counts = VerdictClassifier.buildCounts(1, listOf(finding), 0, 0, 1, 0, 0)
        val report = CampaignReport(
            profile = MutationProfile.TARGETED,
            exitCode = 0,
            counts = counts,
            findings = listOf(finding),
            baselineApplied = f.path,
        )
        BaselineStore.writeIfCompleteDetailed(f, report, projectName = "pricing", modulePath = null)

        // Same project loads fine
        assertEquals(setOf("abc12345"), BaselineStore.load(f, expectedProjectName = "pricing"))

        // Different project is rejected
        val ex = assertThrows(IllegalArgumentException::class.java) {
            BaselineStore.load(f, expectedProjectName = "returns")
        }
        assertTrue(ex.message!!.contains("pricing") && ex.message!!.contains("returns"))

        // Text reporter prints applied baseline path when suppressed > 0
        val rendered = Reporters.formatText(report)
        assertTrue(rendered.contains("baseline applied:"), "Expected baseline path in text output:\n$rendered")
    }

    @Test
    fun `checkpoint journal reports specific mismatch reasons when context changes`(@TempDir tmp: Path) {
        val cp = tmp.resolve("campaign.jsonl").toFile()
        val f1 = Finding(
            id = "id1",
            status = FindingStatus.KILLED,
            evidence = EvidenceTag.REPLAYED,
            file = "src/main/kotlin/A.kt",
            line = 1,
            column = 1,
            rule = "comparison-boundary",
            expression = "a >= 1",
            mutation = "a > 1",
        )
        val j1 = CheckpointJournal(
            file = cp,
            contextFingerprint = "fp1",
            contextComponents = mapOf(
                "profile" to "targeted",
                "sources" to "aaa",
                "tests" to "bbb",
                "build" to "ccc",
            ),
        )
        j1.append(f1)

        // Same fingerprint reuses entry
        val hit = j1.loadCompletedWithDiagnostics()
        assertEquals(1, hit.completed.size)
        assertTrue(hit.mismatchReasons.isEmpty())

        // Changed build config and test files reports both causes
        val j2 = CheckpointJournal(
            file = cp,
            contextFingerprint = "fp2",
            contextComponents = mapOf(
                "profile" to "full",
                "sources" to "aaa",
                "tests" to "ddd",
                "build" to "eee",
            ),
        )
        val miss = j2.loadCompletedWithDiagnostics()
        assertTrue(miss.completed.isEmpty())
        assertTrue(miss.mismatchReasons.any { it.contains("profile") })
        assertTrue(miss.mismatchReasons.any { it.contains("test files changed") })
        assertTrue(miss.mismatchReasons.any { it.contains("build configuration changed") })
    }

    @Test
    fun `witness synthesizer resolves file-level integer constant threshold`() {
        val source = """
            const val FREE_SHIPPING_MIN = 5_000

            fun qualifies(subtotal: Int): Boolean = subtotal >= FREE_SHIPPING_MIN
        """.trimIndent()
        val (cands, _) = MutationCatalog.discover("src/main/kotlin/Shipping.kt", source)
        val boundary = cands.first { it.rule == "comparison-boundary" }
        val suggestion = WitnessSynthesizer.suggestForComparison(source, boundary, 5_000L)
        assertNotNull(suggestion, "Expected suggestion for constant-threshold comparison")
        assertEquals("assertTrue(qualifies(5000))", suggestion!!.code)
    }

    @Test
    fun `config loader parses CI gate flags from tmt toml`() {
        val cfg = ConfigLoader.parse(
            """
            profile = "targeted"
            fail_on_empty = true
            require_reached = true
            fail_on_timeout = true
            exclude_rules = ["string-literal:messages"]
            """.trimIndent(),
        )
        assertEquals(true, cfg.failOnEmpty)
        assertEquals(true, cfg.requireReached)
        assertEquals(true, cfg.failOnTimeout)
        assertEquals(setOf("string-literal:messages"), cfg.excludeRules)
    }

    @Test
    fun `test-only git diff prints weakened-test note under --since`(@TempDir tmp: Path) {
        val root = tmp.toFile()
        createSimpleProject(root)
        val testFile = File(root, "src/test/kotlin/ShippingTest.kt")
        testFile.parentFile.mkdirs()
        testFile.writeText("class ShippingTest { fun t() {} }\n")

        ProcessRunner.run(listOf("git", "init"), root)
        ProcessRunner.run(listOf("git", "config", "user.email", "test@example.com"), root)
        ProcessRunner.run(listOf("git", "config", "user.name", "Test"), root)
        ProcessRunner.run(listOf("git", "add", "."), root)
        ProcessRunner.run(listOf("git", "commit", "--no-gpg-sign", "-m", "init"), root)

        // Modify only the test file
        testFile.writeText("class ShippingTest { fun t() { /* weakened */ } }\n")

        val prevErr = System.err
        val capture = ByteArrayOutputStream()
        try {
            System.setErr(PrintStream(capture))
            val (_, cands) = CampaignEngine().discoverCandidates(
                CampaignOptions(rootDir = root, sinceRev = "HEAD"),
            )
            assertTrue(cands.isEmpty())
        } finally {
            System.setErr(prevErr)
        }
        val errText = capture.toString()
        assertTrue(errText.contains("test file(s) changed"), "Expected test-only PR warning, got: $errText")
    }

    @Test
    fun `line-scoped discovery preserves identical occurrence IDs for repeated expressions in same scope`() {
        val src = """
            fun classify(x: Int): Int {
                if (x >= 10) return 1
                if (x >= 10) return 2
                return 0
            }
        """.trimIndent()
        val (fullCands, _) = MutationCatalog.discover("src/main/kotlin/Classify.kt", src)
        val secondFull = fullCands.first { it.rule == "comparison-boundary" && it.span.startLine == 3 }

        val (scopedCands, _) = MutationCatalog.discover(
            "src/main/kotlin/Classify.kt",
            src,
            lineRanges = listOf(LineRange(3, 3)),
        )
        val secondScoped = scopedCands.first { it.rule == "comparison-boundary" }
        assertEquals(secondFull.id, secondScoped.id, "Scoped run must produce identical ID to full run")
    }

    @Test
    fun `baseline write rejects mismatched project, module, root-vs-module, and unsupported schema without modifying file`(@TempDir tmp: Path) {
        val bl = tmp.resolve("pricing.json").toFile()
        val finding = Finding(
            id = "id-1",
            status = FindingStatus.INPUT_GAP,
            evidence = EvidenceTag.OBSERVED,
            file = "src/main/kotlin/A.kt",
            line = 1,
            column = 1,
            rule = "comparison-boundary",
            expression = "x >= 1",
            mutation = "x > 1",
        )
        val counts = VerdictClassifier.buildCounts(1, listOf(finding), 0, 0, 1, 0, 0)
        val report = CampaignReport(profile = MutationProfile.TARGETED, exitCode = 2, counts = counts, findings = listOf(finding))

        assertTrue(BaselineStore.writeIfComplete(bl, report, projectName = "orders", modulePath = ":pricing"))
        val originalText = bl.readText()

        // Different module write rejected
        assertThrows(IllegalArgumentException::class.java) {
            BaselineStore.writeIfComplete(bl, report, projectName = "orders", modulePath = ":returns")
        }
        // Root vs module write rejected
        assertThrows(IllegalArgumentException::class.java) {
            BaselineStore.writeIfComplete(bl, report, projectName = "orders", modulePath = null)
        }
        // Different project write rejected
        assertThrows(IllegalArgumentException::class.java) {
            BaselineStore.writeIfComplete(bl, report, projectName = "other-repo", modulePath = ":pricing")
        }
        assertEquals(originalText, bl.readText(), "Rejected writes must leave baseline file byte-identical")
    }

    @Test
    fun `witness synthesizer resolves qualified object constant without stealing unrelated same-named constant`() {
        val source = """
            object A {
                const val MIN = 100
            }
            object B {
                const val MIN = 200
            }
            fun check(x: Int): Boolean = x >= A.MIN
        """.trimIndent()
        val (cands, _) = MutationCatalog.discover("src/main/kotlin/Check.kt", source)
        val boundary = cands.first { it.rule == "comparison-boundary" }
        val suggestion = WitnessSynthesizer.suggestForComparison(source, boundary, 100L)
        assertNotNull(suggestion)
        assertEquals("assertTrue(check(100))", suggestion!!.code)
    }

    @Test
    fun `config loader rejects invalid boolean literals and lines rejects out-of-bounds end line`(@TempDir tmp: Path) {
        assertThrows(IllegalArgumentException::class.java) {
            ConfigLoader.parse("fail_on_empty = tru\n")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ConfigLoader.parse("require_reached = \"true\"\n")
        }

        val root = tmp.toFile()
        createSimpleProject(root)
        assertThrows(IllegalArgumentException::class.java) {
            CampaignEngine().discoverCandidates(
                CampaignOptions(
                    rootDir = root,
                    lineFilters = mapOf("src/main/kotlin/Shipping.kt" to listOf(LineRange(1, 999))),
                ),
            )
        }

        // --include matches, then --exclude removes all -> should NOT throw --include error
        val (_, cands) = CampaignEngine().discoverCandidates(
            CampaignOptions(
                rootDir = root,
                includeGlobs = listOf("src/main/kotlin/*.kt"),
                excludeGlobs = listOf("src/main/kotlin/Shipping.kt"),
            ),
        )
        assertTrue(cands.isEmpty())
    }

    @Test
    fun `string-literal messages exclusion preserves occurrence IDs and witness ignores shadowed locals`() {
        val src = """
            fun demo(ok: Boolean): String {
                if (!ok) error("bad")
                return "bad"
            }
        """.trimIndent()
        val (allCands, _) = MutationCatalog.discover("src/main/kotlin/Demo.kt", src, MutationProfile.FULL)
        val (filteredCands, _) = MutationCatalog.discover(
            "src/main/kotlin/Demo.kt",
            src,
            MutationProfile.FULL,
            excludeRules = setOf("string-literal:messages"),
        )
        val returnLitAll = allCands.first { it.rule == "string-literal" && it.span.startLine == 3 }
        val returnLitFiltered = filteredCands.first { it.rule == "string-literal" && it.span.startLine == 3 }
        assertEquals(returnLitAll.id, returnLitFiltered.id, "string-literal:messages must not shift occurrence IDs")

        val shadowedSrc = """
            const val LIMIT = 10
            fun check(x: Int): Boolean {
                val LIMIT = 20
                return x >= LIMIT
            }
        """.trimIndent()
        val (shadowCands, _) = MutationCatalog.discover("src/main/kotlin/Shadow.kt", shadowedSrc)
        val boundary = shadowCands.first { it.rule == "comparison-boundary" }
        val suggestion = WitnessSynthesizer.suggestForComparison(shadowedSrc, boundary, 10L)
        assertEquals(null, suggestion, "Shadowed local val must suppress witness suggestion")
    }
}
