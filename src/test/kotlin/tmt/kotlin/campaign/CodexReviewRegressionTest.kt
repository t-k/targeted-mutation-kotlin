package tmt.kotlin.campaign

import kotlinx.serialization.json.Json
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
import tmt.kotlin.ast.ProbeInstrumenter
import tmt.kotlin.model.CampaignReport
import tmt.kotlin.model.ComparisonAnalysis
import tmt.kotlin.model.ComparisonOp
import tmt.kotlin.model.DomainConstraint
import tmt.kotlin.model.EvidenceTag
import tmt.kotlin.model.Finding
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.model.ReportCounts
import tmt.kotlin.model.SurvivorBreakdown
import tmt.kotlin.report.Reporters
import tmt.kotlin.runner.GradleTestRunner
import tmt.kotlin.runner.ProcessRunner
import tmt.kotlin.runner.WorkspaceSnapshot
import java.io.File
import java.nio.file.Files

class CodexReviewRegressionTest {
    @Test
    fun `float 32-bit threshold synthesis produces distinct Float literals`() {
        val src = "fun warm(x: Float): Boolean = x >= 1.0f"
        val (cands, _) = MutationCatalog.discover("Warm.kt", src, MutationProfile.TARGETED)
        val floats = cands.filter { it.rule == "float-threshold" }.map { it.mutation }
        assertEquals(2, floats.size)
        assertTrue(floats.none { it == "x >= 1.0f" }, "Float mutations must differ from 1.0f: $floats")
    }

    @Test
    fun `bitmask gt threshold synthesis jumps to separating value`() {
        val c = DomainConstraint.BitMask(6L) // possible values: 0, 2, 4, 6
        val thresholds = ComparisonAnalysis.synthesizeAdjacentThresholds(ComparisonOp.GT, 5L, c)
        // Largest possible <= 5 is 4, so lower threshold separating 4 is 3 (`> 3`)
        assertTrue(3L in thresholds, "Expected 3 in $thresholds")
    }

    @Test
    fun `multi-jvm observation and replay directories merge union of results`(@TempDir tmp: File) {
        val obsDir = File(tmp, "obs").apply { mkdirs() }
        File(obsDir, "jvm-1.tsv").writeText("1\t2\t1\t1\t\t-10\t90\t90\t\t\tfalse\tfalse\tTestA.m1\n")
        File(obsDir, "jvm-2.tsv").writeText("1\t3\t2\t2\t0\t\t100\t100\t\t\tfalse\tfalse\tTestB.m2\n")

        val merged = GradleTestRunner.parseObservationsDir(obsDir)
        val obs = merged[1]!!
        assertEquals(5L, obs.hitCount)
        assertEquals(3, obs.orderMask) // LT | EQ
        assertEquals(3, obs.boolMask) // FALSE | TRUE
        assertEquals(0L, obs.minNonNegativeDiff)
        assertEquals(-10L, obs.maxNegativeDiff)
        assertEquals(listOf("TestA.m1", "TestB.m2"), obs.observedTests)

        val replayDir = File(tmp, "replay").apply { mkdirs() }
        assertFalse(GradleTestRunner.parseReplayTelemetryDir(replayDir).hasTelemetry)

        File(replayDir, "jvm-1.txt").writeText("activated=true\ninfected=false\nflippedTests=\n")
        File(replayDir, "jvm-2.txt").writeText("activated=true\ninfected=true\nflippedTests=TestB.m2\n")
        val telemetry = GradleTestRunner.parseReplayTelemetryDir(replayDir)
        assertTrue(telemetry.hasTelemetry)
        assertTrue(telemetry.activated)
        assertTrue(telemetry.infected)
        assertEquals(listOf("TestB.m2"), telemetry.flippedTests)
    }

    @Test
    fun `workspace snapshot close does not delete targets of symlinks pointing outside`(@TempDir tmp: File) {
        val srcRoot = File(tmp, "proj").apply { mkdirs() }
        File(srcRoot, "a.txt").writeText("hello")
        val externalDir = File(tmp, "external-secret").apply { mkdirs() }
        val externalFile = File(externalDir, "keep.txt").apply { writeText("important") }

        WorkspaceSnapshot.create(srcRoot).use { snap ->
            val linkPath = snap.snapshotDir.toPath().resolve("build-symlink")
            Files.createSymbolicLink(linkPath, externalDir.toPath())
        }

        assertTrue(externalFile.isFile, "External file behind symlink must not be deleted")
        assertEquals("important", externalFile.readText())
    }

    @Test
    fun `checkpoint journal recovers from truncated trailing line and invalidates mismatched context`(@TempDir tmp: File) {
        val file = File(tmp, "cp.jsonl")
        val j1 = CheckpointJournal(file, contextFingerprint = "fp-1")
        val f1 = Finding(
            id = "aaaa1111bbbb2222cccc3333dddd4444",
            status = FindingStatus.KILLED,
            evidence = EvidenceTag.REPLAYED,
            file = "A.kt",
            line = 1,
            column = 1,
            rule = "comparison-boundary",
            expression = "x >= 1",
            mutation = "x > 1",
        )
        j1.append(f1)
        // Simulate crash mid-line without trailing newline
        file.appendText("{\"id\":\"truncated")

        val f2 = f1.copy(id = "eeee5555ffff66660000777788889999")
        j1.append(f2)
        val reloaded = j1.loadCompleted()
        assertEquals(2, reloaded.size)

        // Different context fingerprint must not reuse stale findings
        val j2 = CheckpointJournal(file, contextFingerprint = "fp-2")
        assertTrue(j2.loadCompleted().isEmpty())
    }

    @Test
    fun `git undo-changes accurately reverts pure deletion and insertion hunks`(@TempDir tmp: File) {
        val repo = File(tmp, "repo").apply { mkdirs() }
        ProcessRunner.run(listOf("git", "init", "-b", "main"), repo)
        ProcessRunner.run(listOf("git", "config", "user.email", "test@example.com"), repo)
        ProcessRunner.run(listOf("git", "config", "user.name", "Test"), repo)
        ProcessRunner.run(listOf("git", "config", "commit.gpgsign", "false"), repo)

        val kt = File(repo, "Demo.kt")
        val v1 = "fun a() = 1\nfun deleted() = 2\nfun b() = 3\n"
        kt.writeText(v1)
        ProcessRunner.run(listOf("git", "add", "Demo.kt"), repo)
        ProcessRunner.run(listOf("git", "commit", "-m", "v1"), repo)

        // Pure deletion of line 2
        val v2 = "fun a() = 1\nfun b() = 3\n"
        kt.writeText(v2)
        val delCands = GitIntegration.buildUndoChangeCandidates(repo, "HEAD", listOf("Demo.kt"))
        assertEquals(1, delCands.size)
        val revertedDel = ProbeInstrumenter.applySourceEdit(v2, delCands[0].span, delCands[0].replacementText)
        assertEquals(v1, revertedDel)

        // Pure insertion of a new line
        val v3 = "fun a() = 1\nfun deleted() = 2\nfun added() = 9\nfun b() = 3\n"
        kt.writeText(v3)
        val insCands = GitIntegration.buildUndoChangeCandidates(repo, "HEAD", listOf("Demo.kt"))
        assertEquals(1, insCands.size)
        val revertedIns = ProbeInstrumenter.applySourceEdit(v3, insCands[0].span, insCands[0].replacementText)
        assertEquals(v1, revertedIns)
    }

    @Test
    fun `sarif encodes spaces, hash, and percent in artifact URIs`() {
        val f = Finding(
            id = "11112222333344445555666677778888",
            status = FindingStatus.INPUT_GAP,
            evidence = EvidenceTag.OBSERVED,
            file = "src/main/kotlin/my dir/File#1%2.kt",
            line = 1,
            column = 1,
            rule = "integer-threshold",
            expression = "x >= 1",
            mutation = "x >= 0",
        )
        val counts = ReportCounts(
            sites = 1,
            mutantsRun = 1,
            killed = 0,
            survived = 1,
            survivorBreakdown = SurvivorBreakdown(1, 0),
            unreached = 0,
            nonViable = 0,
            incomplete = 0,
        )
        val sarif = Json.parseToJsonElement(
            Reporters.formatSarif(CampaignReport(profile = MutationProfile.TARGETED, exitCode = 2, counts = counts, findings = listOf(f))),
        ).jsonObject
        val uri = sarif["runs"]!!.jsonArray[0].jsonObject["results"]!!.jsonArray[0].jsonObject["locations"]!!
            .jsonArray[0].jsonObject["physicalLocation"]!!.jsonObject["artifactLocation"]!!.jsonObject["uri"]!!
            .jsonPrimitive.content
        assertEquals("src/main/kotlin/my%20dir/File%231%252.kt", uri)
        assertNotEquals(f.file, uri)
    }
}
