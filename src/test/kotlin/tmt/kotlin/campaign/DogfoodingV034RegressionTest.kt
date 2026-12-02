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
import tmt.kotlin.ast.LineRange
import tmt.kotlin.ast.MutationCatalog
import tmt.kotlin.cli.CliApp
import tmt.kotlin.cli.ConfigLoader
import tmt.kotlin.model.BaselineFailureInfo
import tmt.kotlin.model.CampaignReport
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
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Path

class DogfoodingV034RegressionTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val encodeJson = Json { encodeDefaults = true; explicitNulls = false }

    @Test
    fun `OB-67 git diff ignores binary gitattributes and diff noprefix config`(@TempDir tempDir: Path) {
        val repo = tempDir.toFile()
        assertEquals(0, ProcessRunner.run(listOf("git", "init", "-q"), repo, timeoutSeconds = 15L).exitCode)
        assertEquals(0, ProcessRunner.run(listOf("git", "config", "user.email", "t@example.com"), repo, timeoutSeconds = 15L).exitCode)
        assertEquals(0, ProcessRunner.run(listOf("git", "config", "user.name", "Test"), repo, timeoutSeconds = 15L).exitCode)
        assertEquals(0, ProcessRunner.run(listOf("git", "config", "diff.noprefix", "true"), repo, timeoutSeconds = 15L).exitCode)
        assertEquals(0, ProcessRunner.run(listOf("git", "config", "diff.mnemonicPrefix", "true"), repo, timeoutSeconds = 15L).exitCode)
        assertEquals(0, ProcessRunner.run(listOf("git", "config", "diff.dstPrefix", "custom/"), repo, timeoutSeconds = 15L).exitCode)

        File(repo, ".gitattributes").writeText("*.kt binary\n")
        val file = File(repo, "src/main/kotlin/料金.kt").apply {
            parentFile.mkdirs()
            writeText("fun freeShipping(price: Int): Boolean = price >= 5000\n")
        }
        val apk = File(repo, "app.apk").apply { writeBytes(byteArrayOf(0, 1, 2, 3)) }
        assertEquals(0, ProcessRunner.run(listOf("git", "add", "."), repo, timeoutSeconds = 15L).exitCode)
        assertEquals(0, ProcessRunner.run(listOf("git", "commit", "-q", "-m", "initial"), repo, timeoutSeconds = 15L).exitCode)

        file.writeText("fun freeShipping(price: Int): Boolean = price >= 3000\n")
        apk.writeBytes(byteArrayOf(0, 1, 2, 4))
        File(repo, "src/main/kotlin/新規.kt").writeText("fun added(x: Int): Boolean = x > 0\n")

        val scope = GitIntegration.computeDiffScope(repo, "HEAD")
        assertTrue("src/main/kotlin/料金.kt" in scope.changedLineRangesByFile)
        assertEquals(listOf(LineRange(1, 1)), scope.changedLineRangesByFile["src/main/kotlin/料金.kt"])
        assertTrue("src/main/kotlin/新規.kt" in scope.untrackedKotlinFiles)
        assertFalse("app.apk" in scope.changedLineRangesByFile)

        val undo = GitIntegration.buildUndoChangeCandidates(repo, "HEAD", listOf("src/main/kotlin/料金.kt"))
        assertEquals(1, undo.size)
        assertEquals("fun freeShipping(price: Int): Boolean = price >= 5000", undo.first().replacementText)
    }

    @Test
    fun `OB-68 checkpoint invalidates on test resource fixture and checkpoint_files and checkpoint_env without plaintext leak`(@TempDir tempDir: Path) {
        val root = tempDir.toFile()
        val src = File(root, "src/main/kotlin/Ticket.kt").apply {
            parentFile.mkdirs()
            writeText("fun isAdult(age: Int): Boolean = age >= 18\n")
        }
        val test = File(root, "src/test/kotlin/TicketTest.kt").apply {
            parentFile.mkdirs()
            writeText("class TicketTest\n")
        }
        val fixture = File(root, "src/test/resources/ages.txt").apply {
            parentFile.mkdirs()
            writeText("17\n18\n21\n")
        }
        val customData = File(root, "data/rules.csv").apply {
            parentFile.mkdirs()
            writeText("adult,18\n")
        }

        val cfg = ConfigLoader.parse(
            """
            checkpoint_files = ["data/*.{csv,json}"]
            checkpoint_env = ["SECRET_GATE_FLAG"]
            """.trimIndent(),
        )
        assertEquals(listOf("data/*.{csv,json}"), cfg.checkpointFiles)
        assertEquals(listOf("SECRET_GATE_FLAG"), cfg.checkpointEnv)
        assertTrue(cfg.warnings.isEmpty())

        // Invalid non-array value for checkpoint_env must fail strictly
        val badErr = runCatching { ConfigLoader.parse("""checkpoint_env = "MODE"""") }.exceptionOrNull()
        assertTrue(badErr is IllegalArgumentException, "Expected IllegalArgumentException for non-array checkpoint_env")

        val project = DiscoveredProject(
            rootDir = root,
            kind = ProjectKind.JVM_GRADLE,
            gradleExecutable = File(root, "gradlew").path,
            defaultTestTask = "test",
            modulePath = null,
            mainSourceRoot = File(root, "src/main/kotlin"),
            kotlinSourceFiles = listOf(src),
            testSourceFiles = listOf(test),
        )
        val options = CampaignOptions(
            rootDir = root,
            checkpointFiles = cfg.checkpointFiles,
            checkpointEnv = cfg.checkpointEnv,
        )
        val engine = CampaignEngine()
        val srcMap = mapOf("src/main/kotlin/Ticket.kt" to src.readText())
        val envSecret = "super-secret-token-value-123"

        val (fpBase, compsBase) = engine.computeContextFingerprintAndComponents(project, options, srcMap) {
            if (it == "SECRET_GATE_FLAG") envSecret else null
        }
        assertFalse(compsBase.values.any { it.contains(envSecret) }, "Env value must be hashed, never stored in plaintext")

        // 1. Mutate resource fixture
        fixture.writeText("21\n")
        val (fpRes, compsRes) = engine.computeContextFingerprintAndComponents(project, options, srcMap) {
            if (it == "SECRET_GATE_FLAG") envSecret else null
        }
        assertNotEquals(fpBase, fpRes)
        assertNotEquals(compsBase["resources"], compsRes["resources"])

        // Restore fixture, mutate configured checkpoint_files
        fixture.writeText("17\n18\n21\n")
        customData.writeText("adult,21\n")
        val (fpExtra, compsExtra) = engine.computeContextFingerprintAndComponents(project, options, srcMap) {
            if (it == "SECRET_GATE_FLAG") envSecret else null
        }
        assertNotEquals(fpBase, fpExtra)
        assertNotEquals(compsBase["checkpointFiles"], compsExtra["checkpointFiles"])

        // Restore customData, mutate configured checkpoint_env
        customData.writeText("adult,18\n")
        val (fpEnv, compsEnv) = engine.computeContextFingerprintAndComponents(project, options, srcMap) {
            if (it == "SECRET_GATE_FLAG") "other-value" else null
        }
        assertNotEquals(fpBase, fpEnv)
        assertNotEquals(compsBase["checkpointEnv"], compsEnv["checkpointEnv"])

        // Android src/main/res/raw AND nested src/mobile/app/src/main/res/raw change invalidates checkpoint
        val androidRaw = File(root, "app/src/main/res/raw/cases.json").apply {
            parentFile.mkdirs()
            writeText("""{"v":1}""")
        }
        val (fpAndroid1, _) = engine.computeContextFingerprintAndComponents(project, options, srcMap) { envSecret }
        androidRaw.writeText("""{"v":2}""")
        val (fpAndroid2, _) = engine.computeContextFingerprintAndComponents(project, options, srcMap) { envSecret }
        assertNotEquals(fpAndroid1, fpAndroid2)

        val nestedAndroidRaw = File(root, "src/mobile/app/src/main/res/raw/cases.json").apply {
            parentFile.mkdirs()
            writeText("""{"v":1}""")
        }
        val (fpNested1, _) = engine.computeContextFingerprintAndComponents(project, options, srcMap) { envSecret }
        nestedAndroidRaw.writeText("""{"v":2}""")
        val (fpNested2, _) = engine.computeContextFingerprintAndComponents(project, options, srcMap) { envSecret }
        assertNotEquals(fpNested1, fpNested2)

        // copy_exclude directory (with leading ./): editing inside excluded dir does not change fp; removing copy_exclude invalidates fp
        val privFile = File(root, "src/test/resources/private/input.json").apply {
            parentFile.mkdirs()
            writeText("a")
        }
        val optsExcl = options.copy(copyExcludes = listOf("./src/test/resources/private"))
        val (fpExcl1, _) = engine.computeContextFingerprintAndComponents(project, optsExcl, srcMap) { envSecret }
        privFile.writeText("b")
        val (fpExcl2, _) = engine.computeContextFingerprintAndComponents(project, optsExcl, srcMap) { envSecret }
        assertEquals(fpExcl1, fpExcl2, "Excluded directory content changes must not affect fingerprint")
        val (fpUnexcl, _) = engine.computeContextFingerprintAndComponents(project, options, srcMap) { envSecret }
        assertNotEquals(fpExcl2, fpUnexcl, "Removing directory copy_exclude must invalidate checkpoint")

        // copy_exclude on a test source file invalidates testsHash when toggled
        val optsExclTest = options.copy(copyExcludes = listOf("src/test/kotlin/TicketTest.kt"))
        val (fpExclTest, _) = engine.computeContextFingerprintAndComponents(project, optsExclTest, srcMap) { envSecret }
        assertNotEquals(fpUnexcl, fpExclTest, "Excluding a test source via copy_exclude must change tests fingerprint")

        // Warm workspace syncTree must delete previously-copied directory when newly excluded by copy_exclude
        tmt.kotlin.runner.WorkspaceSnapshot.acquireWarm(root, emptyList()).use { snap ->
            assertTrue(snap.fileFor("src/test/resources/private/input.json").isFile)
        }
        tmt.kotlin.runner.WorkspaceSnapshot.acquireWarm(root, listOf("./src/test/resources/private")).use { snap ->
            assertFalse(
                snap.fileFor("src/test/resources/private/input.json").exists(),
                "Warm workspace syncTree must remove newly copy_exclude-d directory from warm slot",
            )
        }
        tmt.kotlin.runner.WorkspaceSnapshot.acquireWarm(root, emptyList()).use { snap ->
            assertTrue(snap.fileFor("src/test/resources/private/input.json").isFile)
        }

        // checkpoint_files = ["**"] must NOT include the checkpoint file itself
        val cpFile = File(root, ".tmt-self-cp.jsonl")
        val optsSelf = options.copy(checkpointFile = cpFile, checkpointFiles = listOf("**"))
        val (fpBeforeCp, _) = engine.computeContextFingerprintAndComponents(project, optsSelf, srcMap) { envSecret }
        cpFile.writeText("#tmt-context:$fpBeforeCp\n")
        val (fpAfterCp, _) = engine.computeContextFingerprintAndComponents(project, optsSelf, srcMap) { envSecret }
        assertEquals(fpBeforeCp, fpAfterCp, "Checkpoint file itself must be excluded from checkpoint_files glob")

        // Binary fixtures with NUL bytes cannot collide across file boundaries
        val binA = File(root, "src/test/resources/bin/a.bin").apply { parentFile.mkdirs(); writeBytes(byteArrayOf(1, 0)) }
        val binB = File(root, "src/test/resources/bin/b.bin").apply { parentFile.mkdirs(); writeBytes(byteArrayOf(2)) }
        val (fpBin1, _) = engine.computeContextFingerprintAndComponents(project, options, srcMap) { envSecret }
        binA.writeBytes(byteArrayOf(1))
        binB.writeBytes(byteArrayOf(0, 2))
        val (fpBin2, _) = engine.computeContextFingerprintAndComponents(project, options, srcMap) { envSecret }
        assertNotEquals(fpBin1, fpBin2)
    }

    @Test
    fun `OB-69 SARIF baseline failure sets executionSuccessful false and emits error notification`() {
        val report = CampaignReport(
            profile = MutationProfile.TARGETED,
            exitCode = 1,
            evaluation = "baseline-failed",
            counts = VerdictClassifier.buildCounts(0, emptyList(), 0, 0, 0, 0, 0),
            findings = emptyList(),
            baselineFailure = BaselineFailureInfo(
                task = "test",
                timedOut = false,
                durationMs = 500L,
                executedTests = 2,
                failedTests = listOf("com.example.AppTest.broken"),
                message = "Baseline test suite failed: test (0.5s, exit=1; 1/2 failed)\nAPI_KEY=leaked-secret-value",
            ),
            warnings = listOf("Example warning with {braces}"),
        )

        val sarifText = Reporters.formatSarif(report)
        assertFalse(sarifText.contains("leaked-secret-value"), "Raw stderr/stdout excerpts must not leak into uploaded SARIF")
        val root = json.parseToJsonElement(sarifText).jsonObject
        val run = root["runs"]!!.jsonArray[0].jsonObject
        val invocation = run["invocations"]!!.jsonArray[0].jsonObject
        assertFalse(invocation["executionSuccessful"]!!.jsonPrimitive.boolean)
        val notifications = invocation["toolExecutionNotifications"]!!.jsonArray
        assertEquals(2, notifications.size)
        val errNote = notifications[0].jsonObject
        assertEquals("error", errNote["level"]!!.jsonPrimitive.content)
        assertEquals("baseline-failed", errNote["descriptor"]!!.jsonObject["id"]!!.jsonPrimitive.content)
        assertTrue(errNote["message"]!!.jsonObject["text"]!!.jsonPrimitive.content.contains("Baseline failed for task 'test'"))
        val warnNote = notifications[1].jsonObject
        assertEquals("warning", warnNote["level"]!!.jsonPrimitive.content)
        assertTrue(warnNote["message"]!!.jsonObject["text"]!!.jsonPrimitive.content.contains("{{braces}}"))
    }

    @Test
    fun `OB-70 Markdown distinguishes no-sites and all-unreached from clean pass`() {
        val noSites = CampaignReport(
            profile = MutationProfile.TARGETED,
            exitCode = 0,
            counts = VerdictClassifier.buildCounts(0, emptyList(), 0, 0, 0, 0, 0),
            findings = emptyList(),
        )
        val mdNoSites = Reporters.formatMarkdown(noSites)
        assertTrue(mdNoSites.contains("NO SITES (0 candidates)"))
        assertTrue(mdNoSites.contains("No mutation candidates matched the selected scope."))
        assertFalse(mdNoSites.contains("No unsuppressed mutation gaps found."))

        val unreachedFinding = Finding(
            id = "unr1",
            status = FindingStatus.UNREACHED,
            evidence = EvidenceTag.OBSERVED,
            file = "src/main/kotlin/Dead.kt",
            line = 2,
            column = 10,
            rule = "comparison-boundary",
            expression = "x >= 0",
            mutation = "x > 0",
        )
        val allUnreached = CampaignReport(
            profile = MutationProfile.TARGETED,
            exitCode = 0,
            counts = VerdictClassifier.buildCounts(1, listOf(unreachedFinding), 0, 0, 0, 0, 0),
            findings = listOf(unreachedFinding),
        )
        val mdUnreached = Reporters.formatMarkdown(allUnreached)
        assertTrue(mdUnreached.contains("UNREACHED (0 mutants evaluated, 1 unreached)"))
        assertTrue(mdUnreached.contains("No mutation sites were reached by tests"))
        assertFalse(mdUnreached.contains("No unsuppressed mutation gaps found."))

        val nonViableFinding = unreachedFinding.copy(id = "nv1", status = FindingStatus.NON_VIABLE)
        val allNonViable = CampaignReport(
            profile = MutationProfile.TARGETED,
            exitCode = 0,
            counts = VerdictClassifier.buildCounts(1, listOf(nonViableFinding), 0, 0, 0, 0, 0),
            findings = listOf(nonViableFinding),
        )
        val mdNonViable = Reporters.formatMarkdown(allNonViable)
        assertTrue(mdNonViable.contains("NO VIABLE MUTANTS (0 evaluated, 1 non-viable)"))
        assertFalse(mdNonViable.contains("No unsuppressed mutation gaps found."))
    }

    @Test
    fun `OB-71 constant even multiplication infers trailing-zero constraint only for provable Int or Long and respects Int32 bounds`() {
        val src = """
            class Box(val n: Int) { operator fun times(k: Int): Int = n * k + 1 }
            fun evenRhs(v: Int): Boolean = v * 2 >= 5
            fun evenLhs(v: Int): Boolean = 4 * v >= 10
            fun even6(v: Int): Boolean = v * 6 >= 5
            fun negEven(v: Int): Boolean = v * -2 >= 5
            fun oddRhs(v: Int): Boolean = v * 3 >= 5
            fun dblMul(v: Double): Boolean = v * 2 >= 5
            fun customMul(b: Box): Boolean = b * 2 >= 5
            fun intOverflow(v: Int): Boolean = v * 4 >= 2147483646
            fun longMul(v: Long): Boolean = v * 4L >= 2147483646L
            fun unsuffixedLong(v: Int): Boolean = v * 2147483650 >= 2147483650L
            val shadowed: Int = 0
            fun shadowedDouble(): Boolean {
                val shadowed = 2.5
                return shadowed * 2 >= 5
            }
            infix fun Int.and(s: String): Int = s.length
            fun customInfixAnd(s: String): Boolean = (4 and s) >= 5
        """.trimIndent()
        val cands = MutationCatalog.discover("src/main/kotlin/Mul.kt", src, MutationProfile.TARGETED).first
        val byExpr = cands.filter { it.rule == "integer-threshold" }.groupBy { it.expression }

        assertEquals("shl:1;int32", byExpr["v * 2 >= 5"]!!.first().probeSpec!!.constraintTag)
        assertEquals("shl:2;int32", byExpr["4 * v >= 10"]!!.first().probeSpec!!.constraintTag)
        assertEquals("shl:1;int32", byExpr["v * 6 >= 5"]!!.first().probeSpec!!.constraintTag)
        assertEquals("shl:1;int32", byExpr["v * -2 >= 5"]!!.first().probeSpec!!.constraintTag)
        assertEquals(null, byExpr["v * 3 >= 5"]!!.first().probeSpec!!.constraintTag)
        val dblCands = cands.filter { it.rule == "integer-threshold" && it.span.startLine == 7 }
        assertTrue(dblCands.all { it.probeSpec?.constraintTag == null }, "Double * 2 must not get integer shl constraint")
        assertTrue(dblCands.any { it.mutation == "v * 2 >= 6" }, "Double * 2 >= 5 must keep >= 6 threshold")
        val boxCands = cands.filter { it.rule == "integer-threshold" && it.span.startLine == 8 }
        assertTrue(boxCands.all { it.probeSpec?.constraintTag == null }, "Custom operator fun times must not get shl constraint")

        val intOvMuts = byExpr["v * 4 >= 2147483646"]!!.map { it.mutation }
        assertTrue("v * 4 >= 2147483644" in intOvMuts, "Lower Int32 multiple 2147483644 should be synthesized: $intOvMuts")
        assertFalse(intOvMuts.any { it.contains("2147483649") }, "Int32 product must not synthesize out-of-range 2147483649: $intOvMuts")

        val longMuts = byExpr["v * 4L >= 2147483646L"]!!.map { it.mutation }
        assertTrue("v * 4L >= 2147483649L" in longMuts, "Long product should synthesize 2147483649L: $longMuts")

        val unsuffixedLongMuts = byExpr["v * 2147483650 >= 2147483650L"]!!.map { it.mutation }
        assertTrue("v * 2147483650 >= 2147483651L" in unsuffixedLongMuts, "Unsuffixed Long literal must not get int32 clamp: $unsuffixedLongMuts")

        val shadowedMuts = byExpr["shadowed * 2 >= 5"]!!.map { it.mutation }
        assertTrue("shadowed * 2 >= 6" in shadowedMuts, "Local Double shadowing top-level Int must not get shl constraint: $shadowedMuts")

        val customAndMuts = byExpr["(4 and s) >= 5"]!!.map { it.mutation }
        assertTrue("(4 and s) >= 6" in customAndMuts, "Custom infix Int.and(String) must not get mask:4 constraint: $customAndMuts")
    }

    @Test
    fun `OB-72 explain normalizes Windows and dot-slash paths and parses single JSONL finding`() {
        val f = Finding(
            id = "cafe1234babe",
            status = FindingStatus.INPUT_GAP,
            evidence = EvidenceTag.OBSERVED,
            file = "src/main/kotlin/App.kt",
            line = 7,
            column = 15,
            rule = "integer-threshold",
            expression = "n >= 10",
            mutation = "n >= 9",
        )
        val singleJsonlLine = encodeJson.encodeToString(Finding.serializer(), f) + "\n"

        val parsed = CliApp.parseReportText(singleJsonlLine)
        assertEquals(1, parsed.findings.size)
        assertEquals("cafe1234babe", parsed.findings.first().id)

        assertTrue(Reporters.resolveExplainTarget(parsed, "src\\main\\kotlin\\App.kt:7") is ExplainResolution.Matched)
        assertTrue(Reporters.resolveExplainTarget(parsed, "./src/main/kotlin/App.kt:7:15") is ExplainResolution.Matched)

        // Symmetric normalization when stored file also has leading ./
        val dotStoredReport = parsed.copy(findings = listOf(f.copy(file = "./src/main/kotlin/App.kt")))
        assertTrue(Reporters.resolveExplainTarget(dotStoredReport, "./src/main/kotlin/App.kt:7") is ExplainResolution.Matched)
        assertTrue(Reporters.resolveExplainTarget(dotStoredReport, "src/main/kotlin/App.kt:7") is ExplainResolution.Matched)
        assertTrue(Reporters.resolveExplainTarget(dotStoredReport, "src\\main\\kotlin\\App.kt:7") is ExplainResolution.Matched)

        val outBuf = ByteArrayOutputStream()
        val errBuf = ByteArrayOutputStream()
        val exitCode = CliApp.run(
            args = arrayOf("explain", "src\\main\\kotlin\\App.kt:7"),
            out = PrintStream(outBuf),
            err = PrintStream(errBuf),
            stdin = ByteArrayInputStream(singleJsonlLine.toByteArray(Charsets.UTF_8)),
        )
        assertEquals(0, exitCode, "stderr=${errBuf.toString(Charsets.UTF_8)}")
        assertTrue(outBuf.toString(Charsets.UTF_8).contains("cafe1234babe"))
    }

    @Test
    fun `OB-73 multiline logical-operand chain preserves candidate and ID under single-line --lines filter`() {
        val src = """
            fun canRun(ready: Boolean, active: Boolean, paused: Boolean): Boolean {
                return ready &&
                    active &&
                    !paused
            }
        """.trimIndent()
        val fullCands = MutationCatalog.discover("src/main/kotlin/Sched.kt", src, MutationProfile.FULL).first
            .filter { it.rule == "logical-operand" }
        assertTrue(fullCands.isNotEmpty())

        for (lineNum in listOf(2, 3, 4)) {
            val focused = MutationCatalog.discover(
                relativeFile = "src/main/kotlin/Sched.kt",
                sourceText = src,
                profile = MutationProfile.FULL,
                lineRanges = listOf(LineRange(lineNum, lineNum)),
            ).first.filter { it.rule == "logical-operand" }
            assertTrue(focused.isNotEmpty(), "Expected logical-operand candidates on line $lineNum")
            val fullIds = fullCands.map { it.id }.toSet()
            for (c in focused) {
                assertTrue(c.id in fullIds, "Focused candidate ID ${c.id} on line $lineNum must match unscoped ID")
            }
        }
    }
}
