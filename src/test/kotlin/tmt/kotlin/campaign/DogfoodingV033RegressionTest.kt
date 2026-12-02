package tmt.kotlin.campaign

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.cli.CliApp
import tmt.kotlin.model.CampaignReport
import tmt.kotlin.model.ComparisonInfo
import tmt.kotlin.model.EvidenceTag
import tmt.kotlin.model.Finding
import tmt.kotlin.model.FindingId
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.model.ThresholdInterval
import tmt.kotlin.model.WitnessSuggestion
import tmt.kotlin.report.OutputFormat
import tmt.kotlin.report.Reporters
import tmt.kotlin.runner.ProjectDiscovery
import tmt.kotlin.runner.ProjectKind
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Path

/**
 * Targeted regression tests for v0.3.3 cross-TMT dogfooding findings.
 */
class DogfoodingV033RegressionTest {
    @Test
    fun `FindingId preserves whitespace inside double-quoted raw and char literals while collapsing outside`() {
        assertEquals(
            "x == \"a  b\"",
            FindingId.normalizeCodePreservingLiterals("  x   ==   \"a  b\"  "),
        )
        assertEquals(
            "x == \"\"\"a   b\"\"\"",
            FindingId.normalizeCodePreservingLiterals("x   ==   \"\"\"a   b\"\"\""),
        )
        assertEquals(
            "c == ' '",
            FindingId.normalizeCodePreservingLiterals("c   ==   ' '"),
        )
        assertEquals(
            "x == \"a \\\"  b\"",
            FindingId.normalizeCodePreservingLiterals("x  ==  \"a \\\"  b\""),
        )

        val singleSpaceId = FindingId.compute("src/A.kt", "f", "string-literal", "s == \"a b\"", "s == \"\"", 0)
        val doubleSpaceId = FindingId.compute("src/A.kt", "f", "string-literal", "s == \"a  b\"", "s == \"\"", 0)
        assertNotEquals(singleSpaceId, doubleSpaceId)

        // Nested Kotlin string templates (`${...}`) preserve inner literal whitespace
        val tplSingle = "x == \"\${if (flag) \"a b\" else \"c\"}\""
        val tplDouble = "x == \"\${if (flag) \"a  b\" else \"c\"}\""
        assertNotEquals(
            FindingId.normalizeCodePreservingLiterals(tplSingle),
            FindingId.normalizeCodePreservingLiterals(tplDouble),
        )
        assertNotEquals(
            FindingId.compute("src/A.kt", "f", "string-literal", tplSingle, "x == \"\"", 0),
            FindingId.compute("src/A.kt", "f", "string-literal", tplDouble, "x == \"\"", 0),
        )
        val rawTplSingle = "x == \"\"\"\${\"a b\"}\"\"\""
        val rawTplDouble = "x == \"\"\"\${\"a  b\"}\"\"\""
        assertNotEquals(
            FindingId.normalizeCodePreservingLiterals(rawTplSingle),
            FindingId.normalizeCodePreservingLiterals(rawTplDouble),
        )
    }

    @Test
    fun `BaselineStore safely migrates structured legacy literal-whitespace IDs and rejects legacy ID-only entries`(@TempDir tmp: Path) {
        val expr = "label == \"a  b\""
        val mut = "label != \"a  b\""
        val newId = FindingId.compute("src/Label.kt", "check", "comparison-negation", expr, mut, 0)
        val legacyId = FindingId.computeLegacy("src/Label.kt", "check", "comparison-negation", expr, mut, 0)
        assertNotEquals(newId, legacyId)

        // 1. Structured legacy entry with matching metadata migrates safely and preserves reason on rewrite
        val structuredFile = tmp.resolve("structured-legacy.json").toFile()
        structuredFile.writeText(
            """
            {
              "schema": 1,
              "tool": "targeted-mutation-kotlin",
              "ids": ["$legacyId"],
              "entries": [
                {
                  "id": "$legacyId",
                  "file": "src/Label.kt",
                  "line": 5,
                  "rule": "comparison-negation",
                  "expression": "label == \"a  b\"",
                  "mutation": "label != \"a  b\"",
                  "replacement": "label != \"a  b\"",
                  "reason": "legacy-approved"
                },
                {
                  "id": "$legacyId",
                  "file": "",
                  "line": 0,
                  "rule": "",
                  "expression": "",
                  "mutation": ""
                }
              ]
            }
            """.trimIndent(),
        )
        val structuredIndex = BaselineStore.loadDetailed(structuredFile)
        val migrated = structuredIndex.checkMatch(
            id = newId,
            file = "src/Label.kt",
            rule = "comparison-negation",
            expression = expr,
            mutation = mut,
            replacement = "label != \"a  b\"",
            legacyId = legacyId,
        )
        assertTrue(migrated.matched)
        assertEquals(legacyId, migrated.migratedFromId)
        assertNull(migrated.mismatchReason)

        // Missing replacement when baseline records one must fail match
        val missingRep = structuredIndex.checkMatch(
            id = newId,
            file = "src/Label.kt",
            rule = "comparison-negation",
            expression = expr,
            mutation = mut,
            replacement = null,
            legacyId = legacyId,
        )
        assertFalse(missingRep.matched)
        assertTrue(missingRep.mismatchReason!!.contains("replacement"))

        // 2. Legacy ID-only entry without structured metadata is NOT silently migrated
        val idOnlyFile = tmp.resolve("id-only-legacy.json").toFile()
        idOnlyFile.writeText("""{"schema":1,"tool":"targeted-mutation-kotlin","ids":["$legacyId"],"entries":[]}""")
        val idOnlyIndex = BaselineStore.loadDetailed(idOnlyFile)
        val idOnlyRes = idOnlyIndex.checkMatch(
            id = newId,
            file = "src/Label.kt",
            rule = "comparison-negation",
            expression = expr,
            mutation = mut,
            replacement = "label != \"a  b\"",
            legacyId = legacyId,
        )
        assertFalse(idOnlyRes.matched)
        assertNotNull(idOnlyRes.mismatchReason)
        assertTrue(idOnlyRes.mismatchReason!!.contains("--write-baseline"))
    }

    @Test
    fun `git-revert replacement guard preserves newlines and inline block comments match`() {
        val id = "0011223344556677"
        val index = BaselineIndex(
            ids = setOf(id),
            entriesById = mapOf(
                id to BaselineEntry(
                    id = id,
                    file = "src/App.kt",
                    line = 4,
                    rule = "git-revert",
                    expression = "<deleted>",
                    mutation = "revert hunk to HEAD",
                    replacement = "foo() // note\nbar()\n",
                ),
            ),
        )
        val sameLines = index.checkMatch(
            id = id,
            file = "src/App.kt",
            rule = "git-revert",
            expression = "<deleted>",
            mutation = "revert hunk to HEAD",
            replacement = "foo() // note\r\nbar()\r\n",
        )
        assertTrue(sameLines.matched)

        val collapsedComment = index.checkMatch(
            id = id,
            file = "src/App.kt",
            rule = "git-revert",
            expression = "<deleted>",
            mutation = "revert hunk to HEAD",
            replacement = "foo() // note bar()\n",
        )
        assertFalse(collapsedComment.matched)
        assertNotNull(collapsedComment.mismatchReason)

        // Same-line inline block comment with rule=git-revert and column=null matches
        val inlineBlock = listOf("val x = /* tmt:ignore[git-revert] intentional */ compute()")
        assertEquals(
            "intentional",
            FindingId.findInlineSuppression(inlineBlock, 1, rule = "git-revert", column = null),
        )
    }

    @Test
    fun `SARIF escapes braces in message text and omits region when line is unknown`() {
        val finding = Finding(
            id = "fedcba9876543210",
            status = FindingStatus.ASSERTION_GAP,
            evidence = EvidenceTag.REPLAYED,
            file = "src/main/kotlin/Tpl.kt",
            line = 0,
            column = 0,
            endLine = 0,
            endColumn = 0,
            rule = "comparison-boundary",
            expression = "fmt == \"{0}\"",
            mutation = "fmt != \"{0}\"",
            observedTests = listOf("demo.TplTest.case[{0}]"),
            suggestion = WitnessSuggestion("assertEquals(\"{0}\", fmt)", "check braces"),
        )
        val counts = VerdictClassifier.buildCounts(1, listOf(finding), 1, 0, 0, 0, 0)
        val report = CampaignReport(
            profile = MutationProfile.TARGETED,
            exitCode = 2,
            counts = counts,
            findings = listOf(finding),
        )
        val sarif = Json.parseToJsonElement(Reporters.format(report, OutputFormat.SARIF)).jsonObject
        val result = sarif["runs"]!!.jsonArray[0].jsonObject["results"]!!.jsonArray[0].jsonObject
        val msg = result["message"]!!.jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(msg.contains("{{0}}"), "Braces in SARIF message.text must be escaped: $msg")
        val props = result["properties"]!!.jsonObject
        assertEquals("assertEquals(\"{0}\", fmt)", props["suggestion"]!!.jsonObject["code"]!!.jsonPrimitive.content)
        val physLoc = result["locations"]!!.jsonArray[0].jsonObject["physicalLocation"]!!.jsonObject
        assertFalse("region" in physLoc, "Unknown line (<= 0) must omit SARIF region")
    }

    @Test
    fun `BaselineStore loadDetailed rejects mismatched metadata and emits warning instead of false suppression`(@TempDir tmp: Path) {
        val id = FindingId.compute("src/Pricing.kt", "freeShipping", "comparison-boundary", "weightGrams >= 2000", "weightGrams > 2000", 0)
        val baselineFile = tmp.resolve(".tmt-baseline.json").toFile()
        baselineFile.writeText(
            """
            {
              "schema": 1,
              "tool": "targeted-mutation-kotlin",
              "ids": ["$id"],
              "entries": [
                {
                  "id": "$id",
                  "file": "src/Pricing.kt",
                  "line": 10,
                  "rule": "comparison-boundary",
                  "expression": "weightGrams >= 2000",
                  "mutation": "weightGrams > 2000",
                  "comparison": { "lhs": "weightGrams", "op": ">=", "rhs": "2000" }
                }
              ]
            }
            """.trimIndent(),
        )

        val index = BaselineStore.loadDetailed(baselineFile)
        val exact = index.checkMatch(
            id = id,
            file = "src/Pricing.kt",
            rule = "comparison-boundary",
            expression = "weightGrams  >=  2000",
            mutation = "weightGrams > 2000",
            comparison = ComparisonInfo("weightGrams", ">=", "2000"),
        )
        assertTrue(exact.matched)
        assertNull(exact.mismatchReason)

        val mismatched = index.checkMatch(
            id = id,
            file = "src/Pricing.kt",
            rule = "comparison-boundary",
            expression = "delayMinutes >= 30",
            mutation = "delayMinutes > 30",
            comparison = ComparisonInfo("delayMinutes", ">=", "30"),
        )
        assertFalse(mismatched.matched)
        assertNotNull(mismatched.mismatchReason)
        assertTrue(mismatched.mismatchReason!!.contains("expression"))
        assertTrue(mismatched.mismatchReason!!.contains("comparison"))
    }

    @Test
    fun `SARIF includes structured properties actionable message and omits unknown startColumn`() {
        val finding = Finding(
            id = "0123456789abcdef",
            status = FindingStatus.INPUT_GAP,
            evidence = EvidenceTag.OBSERVED,
            file = "src/main/kotlin/Checkout.kt",
            line = 12,
            column = 0,
            endLine = 12,
            endColumn = 0,
            rule = "integer-threshold",
            expression = "price >= 5000",
            mutation = "price >= 4999",
            replacement = "price >= 4999",
            comparison = ComparisonInfo("price", ">=", "5000"),
            thresholdInterval = ThresholdInterval("4801", "5000"),
            distinguishingInput = "4999",
            observedTests = listOf("demo.CheckoutTest.testFreeShipping"),
            suggestion = WitnessSuggestion("assertFalse(freeShipping(4999))", "add check"),
        )
        val counts = VerdictClassifier.buildCounts(1, listOf(finding), 0, 0, 1, 0, 0)
        val caps = CampaignEngine.buildCapabilities(ProjectKind.JVM_GRADLE, CampaignOptions(File(".")))
        val report = CampaignReport(
            profile = MutationProfile.TARGETED,
            capabilities = caps,
            exitCode = 2,
            counts = counts,
            findings = listOf(finding),
        )

        val sarif = Json.parseToJsonElement(Reporters.format(report, OutputFormat.SARIF)).jsonObject
        val result = sarif["runs"]!!.jsonArray[0].jsonObject["results"]!!.jsonArray[0].jsonObject
        val msg = result["message"]!!.jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(msg.contains("4801..5000"))
        assertTrue(msg.contains("4999"))
        assertTrue(msg.contains("assertFalse(freeShipping(4999))"))
        assertTrue(msg.contains("reached by: demo.CheckoutTest.testFreeShipping"))

        val props = result["properties"]!!.jsonObject
        assertEquals("0123456789abcdef", props["findingId"]!!.jsonPrimitive.content)
        assertEquals("price", props["comparison"]!!.jsonObject["lhs"]!!.jsonPrimitive.content)
        assertEquals("4801", props["thresholdInterval"]!!.jsonObject["low"]!!.jsonPrimitive.content)
        assertEquals("assertFalse(freeShipping(4999))", props["suggestion"]!!.jsonObject["code"]!!.jsonPrimitive.content)
        assertEquals("demo.CheckoutTest.testFreeShipping", props["observedTests"]!!.jsonArray[0].jsonPrimitive.content)

        val region = result["locations"]!!.jsonArray[0].jsonObject["physicalLocation"]!!.jsonObject["region"]!!.jsonObject
        assertEquals(12, region["startLine"]!!.jsonPrimitive.content.toInt())
        assertFalse("startColumn" in region)
        assertFalse("endColumn" in region)

        val jsonlLines = Reporters.format(report, OutputFormat.JSONL).trim().lines()
        val summaryObj = Json.parseToJsonElement(jsonlLines.last()).jsonObject
        val summaryCaps = summaryObj["capabilities"]!!.jsonObject
        assertEquals("gradle-jvm", summaryCaps["runner"]!!.jsonPrimitive.content)
        assertTrue(summaryCaps["operand_recording"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test
    fun `emitJunitTodos includes findingId and observedTests traceability`(@TempDir tmp: Path) {
        val finding = Finding(
            id = "deadbeefcafebabe",
            status = FindingStatus.INPUT_GAP,
            evidence = EvidenceTag.OBSERVED,
            file = "src/main/kotlin/Checkout.kt",
            line = 8,
            column = 22,
            rule = "integer-threshold",
            expression = "price >= 5000",
            mutation = "price >= 4999",
            distinguishingInput = "4999",
            observedTests = listOf("demo.CheckoutTest.testFreeShipping"),
            suggestion = WitnessSuggestion("assertFalse(freeShipping(4999))", "add check"),
        )
        val counts = VerdictClassifier.buildCounts(1, listOf(finding), 0, 0, 1, 0, 0)
        val report = CampaignReport(
            profile = MutationProfile.TARGETED,
            exitCode = 2,
            counts = counts,
            findings = listOf(finding),
        )
        val outFile = tmp.resolve("TmtTodoTests.kt").toFile()
        val res = Reporters.emitJunitTodos(report, outFile)
        assertTrue(res.written)
        val content = outFile.readText()
        assertTrue(content.contains("[deadbeefcafebabe]"))
        assertTrue(content.contains("// Observed in tests: demo.CheckoutTest.testFreeShipping"))
    }

    @Test
    fun `git-revert inline ignore matches only git-revert rule and ignores unrelated rule directives`() {
        val lines = listOf(
            "// tmt:ignore[integer-threshold] unrelated rule",
            "val x = price >= 5000",
        )
        assertNull(FindingId.findInlineSuppression(lines, 2, rule = "git-revert", column = 1))

        val matchingLines = listOf(
            "// tmt:ignore[git-revert] intentional refactor",
            "val x = price >= 5000",
        )
        assertEquals(
            "intentional refactor",
            FindingId.findInlineSuppression(matchingLines, 2, rule = "git-revert", column = 1),
        )
    }

    @Test
    fun `explicit empty non-source directory returns empty-scope without falling back to whole project`(@TempDir tmp: Path) {
        val root = tmp.toFile()
        File(root, "settings.gradle.kts").writeText("rootProject.name = \"demo\"\n")
        File(root, "build.gradle.kts").writeText("plugins { kotlin(\"jvm\") version \"2.0.21\" }\n")
        val mainFile = File(root, "src/main/kotlin/App.kt").apply { parentFile.mkdirs() }
        mainFile.writeText("fun check(x: Int): Boolean = x >= 10\n")
        val notesDir = File(root, "notes").apply { mkdirs() }
        File(notesDir, "README.txt").writeText("documentation only\n")

        val discovered = ProjectDiscovery.discover(rootDir = root, explicitPaths = listOf("notes"))
        assertTrue(discovered.kotlinSourceFiles.isEmpty(), "Explicit non-source dir must not fall back to project-wide scan")

        val outBuf = ByteArrayOutputStream()
        val errBuf = ByteArrayOutputStream()
        val exitCode = CliApp.run(
            arrayOf("analyze", "--root", root.absolutePath, "--format", "json", "notes"),
            out = PrintStream(outBuf),
            err = PrintStream(errBuf),
        )
        assertEquals(0, exitCode, "Empty non-source dir should exit 0 with empty-scope, stderr=${errBuf.toString()}")
        val reportJson = Json.parseToJsonElement(outBuf.toString()).jsonObject
        assertEquals("empty-scope", reportJson["baseline_skipped_reason"]!!.jsonPrimitive.content)
        assertEquals(0, reportJson["counts"]!!.jsonObject["sites"]!!.jsonPrimitive.content.toInt())
        assertEquals("gradle-jvm", reportJson["capabilities"]!!.jsonObject["runner"]!!.jsonPrimitive.content)

        val failOut = ByteArrayOutputStream()
        val failErr = ByteArrayOutputStream()
        val failExit = CliApp.run(
            arrayOf("analyze", "--root", root.absolutePath, "--fail-on-empty", "notes"),
            out = PrintStream(failOut),
            err = PrintStream(failErr),
        )
        assertEquals(1, failExit, "--fail-on-empty must fail with exit 1 on empty non-source dir")
    }

    @Test
    fun `line comment newline is preserved during normalization`() {
        val withNewline = "run { // note\n sideEffect()\n}"
        val withoutNewline = "run { // note sideEffect()\n}"
        assertNotEquals(
            FindingId.normalizeCodePreservingLiterals(withNewline),
            FindingId.normalizeCodePreservingLiterals(withoutNewline),
        )
    }

    @Test
    fun `source-only discovery preserves comparison metadata so full-profile baselines still match`() {
        val src = "fun check(price: Int): Boolean = price >= 5000\n"
        val targeted = tmt.kotlin.ast.MutationCatalog.discoverDetailed(
            relativeFile = "src/main/kotlin/Pricing.kt",
            sourceText = src,
            profile = MutationProfile.TARGETED,
        ).candidates.first { it.rule == "comparison-boundary" }
        val sourceOnly = tmt.kotlin.ast.MutationCatalog.discoverDetailed(
            relativeFile = "src/main/kotlin/Pricing.kt",
            sourceText = src,
            profile = MutationProfile.SOURCE_ONLY,
        ).candidates.first { it.rule == "comparison-boundary" }

        assertEquals(targeted.id, sourceOnly.id)
        assertNotNull(targeted.comparison)
        assertEquals(targeted.comparison, sourceOnly.comparison)
    }

    @Test
    fun `partial legacy metadata is rejected and unreached legacy entries are preserved on baseline write`(@TempDir tmp: Path) {
        val expr = "label == \"a  b\""
        val mut = "label != \"a  b\""
        val newId = FindingId.compute("src/Label.kt", "check", "comparison-negation", expr, mut, 0)
        val legacyId = FindingId.computeLegacy("src/Label.kt", "check", "comparison-negation", expr, mut, 0)

        // Partial metadata (file only) must NOT migrate a legacy ID
        val partialIndex = BaselineIndex(
            ids = setOf(legacyId),
            entriesById = mapOf(
                legacyId to BaselineEntry(
                    id = legacyId,
                    file = "src/Label.kt",
                    line = 5,
                    rule = "",
                    expression = "",
                    mutation = "",
                ),
            ),
        )
        val partialRes = partialIndex.checkMatch(
            id = newId,
            file = "src/Label.kt",
            rule = "comparison-negation",
            expression = expr,
            mutation = mut,
            legacyId = legacyId,
        )
        assertFalse(partialRes.matched)
        assertNotNull(partialRes.mismatchReason)

        // Writing a scoped report where `newId` was NOT evaluated (e.g. UNREACHED) must keep `legacyId` and its reason
        val baselineFile = tmp.resolve(".tmt-baseline.json").toFile()
        baselineFile.writeText(
            """
            {
              "schema": 1,
              "tool": "targeted-mutation-kotlin",
              "ids": ["$legacyId"],
              "entries": [
                {
                  "id": "$legacyId",
                  "file": "src/Label.kt",
                  "line": 5,
                  "rule": "comparison-negation",
                  "expression": "label == \"a  b\"",
                  "mutation": "label != \"a  b\"",
                  "reason": "keep-me"
                },
                {
                  "id": "$legacyId",
                  "file": "",
                  "line": 0,
                  "rule": "",
                  "expression": "",
                  "mutation": ""
                }
              ]
            }
            """.trimIndent(),
        )
        val otherFinding = Finding(
            id = "otherid123456789",
            status = FindingStatus.INPUT_GAP,
            evidence = EvidenceTag.OBSERVED,
            file = "src/Other.kt",
            line = 2,
            column = 5,
            rule = "comparison-boundary",
            expression = "x >= 1",
            mutation = "x > 1",
        )
        val counts = VerdictClassifier.buildCounts(1, listOf(otherFinding), 0, 0, 1, 0, 0)
        val report = CampaignReport(
            profile = MutationProfile.TARGETED,
            exitCode = 2,
            counts = counts,
            findings = listOf(otherFinding),
        )
        val writeRes = BaselineStore.writeIfCompleteDetailed(
            file = baselineFile,
            report = report,
            evaluatedCandidateIds = setOf("otherid123456789"),
            migratedLegacyIds = mapOf(newId to legacyId),
        )
        assertTrue(writeRes.written)
        val reloaded = BaselineStore.loadDetailed(baselineFile)
        assertTrue(legacyId in reloaded.entriesById, "Unreached legacy entry must be preserved")
        assertEquals("keep-me", reloaded.entriesById[legacyId]?.reason)
    }
}
