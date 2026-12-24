package tmt.kotlin.campaign

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tmt.kotlin.model.EvidenceTag
import tmt.kotlin.model.Finding
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.MutationCandidate
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** A `killed` timeout counts only when the checkpoint proves that the current verdict rules confirmed it. */
class UnverifiedTimeoutCheckpointTest {
    @ParameterizedTest
    @ValueSource(strings = ["verified", "headerless", "mixed", "late_header"])
    fun `killed timeouts are taken over only from a verified checkpoint`(kind: String, @TempDir root: File) {
        val started = root.failingProject()
        val checkpoint = root.resolve("cp.jsonl")
        val progress = CopyOnWriteArrayList<String>()
        val options = CampaignOptions(rootDir = root, checkpointFile = checkpoint, progressCallback = { progress.add(it) }, useWarmWorkspace = false)
        val engine = CampaignEngine()
        val (project, candidates) = engine.discoverCandidates(options)
        val sources = project.kotlinSourceFiles.associate { it.relativeTo(root.canonicalFile).path to it.readText() }
        val (fingerprint, components) = engine.computeContextFingerprintAndComponents(project, options, sources)
        val timedOut = candidates.first()

        val verified = CheckpointJournal(checkpoint, fingerprint, components)
        val journal = if (kind == "verified" || kind == "mixed") verified else CheckpointJournal(checkpoint)
        candidates.forEach { journal.append(killed(it, timedOut = it == timedOut)) }
        val header = "#tmt-context:$fingerprint\n"
        when (kind) {
            "mixed" -> checkpoint.appendText("#tmt-context:0123|tests=old\n")
            "late_header" -> checkpoint.appendText(header)
        }

        val report = engine.run(options.copy(reportOnly = true))
        val reported = report.findings.single { it.id == timedOut.id }
        assertTrue(report.findings.filter { it.id != timedOut.id }.all { it.status == FindingStatus.KILLED })
        if (kind == "verified") {
            assertEquals(FindingStatus.KILLED to 0, reported.status to report.exitCode)
            assertEquals(0, engine.run(options).exitCode)
            assertFalse(started.exists(), "Every verdict must be reused")
            return
        }
        assertEquals(FindingStatus.NOT_EVALUATED to 3, reported.status to report.exitCode)
        assertTrue("needs a new evaluation" in reported.detail.orEmpty(), reported.detail)
        assertEquals(candidates.size - 1, report.counts.resumed)

        // The fake Gradle always fails, so reaching it proves that the mutant is evaluated again.
        assertThrows(BaselineFailureException::class.java) { engine.run(options) }
        assertTrue(started.exists())
        assertTrue(progress.any { it.startsWith("Re-evaluating 1 timed-out verdict(s) from checkpoint") }, "$progress")
    }

    @Test
    fun `verdicts below the header of another campaign are not taken over`(@TempDir root: File) {
        root.failingProject()
        val checkpoint = root.resolve("cp.jsonl")
        val options = CampaignOptions(rootDir = root, checkpointFile = checkpoint, useWarmWorkspace = false, reportOnly = true)
        val engine = CampaignEngine()
        val (project, candidates) = engine.discoverCandidates(options)
        val sources = project.kotlinSourceFiles.associate { it.relativeTo(root.canonicalFile).path to it.readText() }
        val (fingerprint, components) = engine.computeContextFingerprintAndComponents(project, options, sources)
        CheckpointJournal(checkpoint, fingerprint, components).append(killed(candidates.first(), timedOut = false))
        checkpoint.appendText("#tmt-context:0123|tests=old\n")
        candidates.forEach { CheckpointJournal(checkpoint).append(killed(it, timedOut = false).copy(status = FindingStatus.ASSERTION_GAP)) }

        val report = engine.run(options)
        assertEquals(1, report.counts.resumed)
        assertEquals(FindingStatus.KILLED, report.findings.single { it.id == candidates.first().id }.status)
        assertTrue(report.findings.filter { it.id != candidates.first().id }.all { it.status == FindingStatus.NOT_EVALUATED })
    }

    @Test
    fun `a baseline can be requested when an unverified checkpoint holds nothing to reuse`(@TempDir root: File) {
        val started = root.failingProject()
        val baseline = root.resolve("baseline.json").apply { writeText("{}") }
        val options = CampaignOptions(rootDir = root, checkpointFile = root.resolve("cp.jsonl"), writeBaselineFile = baseline, useWarmWorkspace = false)
        val candidates = CampaignEngine().discoverCandidates(options).second
        val journal = CheckpointJournal(options.checkpointFile!!)
        candidates.forEach { journal.append(killed(it, timedOut = true)) }

        assertThrows(IllegalArgumentException::class.java) { CampaignEngine().run(options.copy(reportOnly = true)) }
        assertFalse(started.exists())
        // Every verdict is evaluated again, so the run gets as far as the fake Gradle, which always fails.
        assertThrows(BaselineFailureException::class.java) { CampaignEngine().run(options) }
        assertTrue(started.exists())

        started.delete()
        journal.append(killed(candidates.first(), timedOut = false))
        assertThrows(IllegalArgumentException::class.java) { CampaignEngine().run(options) }
        assertFalse(started.exists(), "One reused verdict is enough to refuse")
        assertEquals("{}", baseline.readText())
    }

    /** A project whose Gradle always fails. The returned file exists once Gradle was started. */
    private fun File.failingProject(): File {
        val started = resolve("gradle-started")
        resolve("settings.gradle.kts").writeText("rootProject.name = \"cp\"\n")
        resolve("build.gradle.kts").writeText("plugins { kotlin(\"jvm\") }\n")
        resolve("gradlew").apply { writeText("#!/bin/sh\ntouch '${started.path}'\nexit 1\n") }.setExecutable(true)
        resolve("src/main/kotlin/Calc.kt").apply { parentFile.mkdirs() }.writeText("fun isPositive(x: Int): Boolean = x > 0\n")
        return started
    }

    private fun killed(cand: MutationCandidate, timedOut: Boolean) = Finding(
        id = cand.id, status = FindingStatus.KILLED, evidence = EvidenceTag.REPLAYED, file = cand.file, line = cand.span.startLine,
        column = cand.span.startColumn, rule = cand.rule, expression = cand.expression, mutation = cand.mutation, timedOut = timedOut,
    )
}
