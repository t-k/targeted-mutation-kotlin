package tmt.kotlin.campaign

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import tmt.kotlin.model.CampaignReport
import tmt.kotlin.model.EvidenceTag
import tmt.kotlin.model.Finding
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.MutationCandidate
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.model.SourceSpan
import tmt.kotlin.report.OutputFormat
import tmt.kotlin.report.Reporters
import tmt.kotlin.runner.ActiveResourceRegistry
import java.io.File
import java.nio.file.Files

class DriftSigtermCheckpointPictTest {
    private val json = Json { ignoreUnknownKeys = true }

    private data class PictRow(
        val driftTokenKind: String,
        val shutdownStage: String,
        val outputTarget: String,
        val checkpointEvent: String,
    )

    private fun loadPictRows(): List<PictRow> {
        val file = File("verification/pict/drift-sigterm-checkpoint.tsv")
        assertTrue(file.isFile, "Missing PICT table: ${file.absolutePath}")
        return file.readLines()
            .drop(1)
            .filter { it.isNotBlank() }
            .map { line ->
                val cols = line.split('\t')
                PictRow(
                    driftTokenKind = cols[0].trim(),
                    shutdownStage = cols[1].trim(),
                    outputTarget = cols[2].trim(),
                    checkpointEvent = cols[3].trim(),
                )
            }
    }

    @TestFactory
    fun `PICT drift-sigterm-checkpoint combinations satisfy v0_2_5 invariants`(): List<DynamicTest> {
        val rows = loadPictRows()
        assertTrue(rows.size >= 12, "Expected at least 12 PICT rows, got ${rows.size}")

        return rows.mapIndexed { idx, row ->
            DynamicTest.dynamicTest(
                "row#${idx + 1}[drift=${row.driftTokenKind},shutdown=${row.shutdownStage},out=${row.outputTarget},cp=${row.checkpointEvent}]",
            ) {
                verifyDrift(row.driftTokenKind)
                verifyShutdownAndOutput(row.shutdownStage, row.outputTarget)
                verifyCheckpoint(row.checkpointEvent)
            }
        }
    }

    private fun verifyDrift(kind: String) {
        when (kind) {
            "none" -> {
                val detail = CampaignEngine.formatInventoryDriftDetail(
                    baselineInventory = setOf("pkg.AuthTest.testLogin", "pkg.AuthTest.testLogout"),
                    actualInventory = setOf("pkg.AuthTest.testLogin"),
                )
                assertFalse(detail.contains("run-specific values"), "Unexpected hint for plain missing test: $detail")
            }
            "uuid" -> {
                val detail = CampaignEngine.formatInventoryDriftDetail(
                    baselineInventory = setOf("pkg.RoutesTest.DELETE /v1/passkeys/6059dae8-1234-4abc-9def-0123456789ab"),
                    actualInventory = setOf("pkg.RoutesTest.DELETE /v1/passkeys/9911aabb-5678-4def-8abc-fedcba987654"),
                )
                assertTrue(detail.contains("run-specific values (UUID)"), "Expected UUID hint: $detail")
            }
            "hex" -> {
                val detail = CampaignEngine.formatInventoryDriftDetail(
                    baselineInventory = setOf("pkg.TokenTest.verify[token=a1b2c3d4e5f6]"),
                    actualInventory = setOf("pkg.TokenTest.verify[token=9f8e7d6c5b4a]"),
                )
                assertTrue(detail.contains("run-specific values (hex token)"), "Expected hex hint: $detail")
            }
            "numeric_id" -> {
                val detail = CampaignEngine.formatInventoryDriftDetail(
                    baselineInventory = setOf("pkg.OrderTest.create[ts=1732920001234]"),
                    actualInventory = setOf("pkg.OrderTest.create[ts=1732920009876]"),
                )
                assertTrue(detail.contains("run-specific values (numeric ID/timestamp)"), "Expected numeric hint: $detail")
            }
            "mixed_uuid_numeric" -> {
                val detail = CampaignEngine.formatInventoryDriftDetail(
                    baselineInventory = setOf("pkg.MixTest.run[id=6059dae8-1234-4abc-9def-0123456789ab,ts=1732920001234]"),
                    actualInventory = setOf("pkg.MixTest.run[id=9911aabb-5678-4def-8abc-fedcba987654,ts=1732920009999]"),
                )
                assertTrue(detail.contains("UUID") && detail.contains("numeric ID/timestamp"), "Expected mixed hint: $detail")
            }
            "short_counter_no_match" -> {
                val detail = CampaignEngine.formatInventoryDriftDetail(
                    baselineInventory = setOf("pkg.CalcTest.case1", "pkg.CalcTest.deadbeef"),
                    actualInventory = setOf("pkg.CalcTest.case2", "pkg.CalcTest.cafebabe"),
                )
                assertFalse(detail.contains("run-specific values"), "Short counters or plain alpha words should not trigger hint: $detail")
            }
            else -> error("Unknown DriftTokenKind: $kind")
        }
    }

    private fun verifyShutdownAndOutput(stage: String, outputTarget: String) {
        val col = PartialReportCollector(profile = MutationProfile.TARGETED)
        val cand = MutationCandidate(
            id = "cand-1",
            file = "src/main/kotlin/Foo.kt",
            span = SourceSpan(10, 1, 10, 10, 0, 9),
            rule = "comparison-boundary",
            expression = "x > 0",
            mutation = "x >= 0",
            replacementText = "x >= 0",
            enclosingScope = "Foo",
        )
        if (stage != "sigterm_before_candidates") {
            col.setCandidates(listOf(cand))
        }
        if (stage == "normal_complete") {
            col.record(
                Finding(
                    id = cand.id,
                    status = FindingStatus.KILLED,
                    evidence = EvidenceTag.REPLAYED,
                    file = cand.file,
                    line = 10,
                    column = 1,
                    endLine = 10,
                    endColumn = 10,
                    rule = cand.rule,
                    expression = cand.expression,
                    mutation = cand.mutation,
                ),
            )
        }
        val format = when (outputTarget) {
            "stdout_json", "file_json" -> OutputFormat.JSON
            "stdout_jsonl" -> OutputFormat.JSONL
            "stdout_text" -> OutputFormat.TEXT
            else -> error("Unknown OutputTarget: $outputTarget")
        }

        if (stage == "sigterm_with_active_child") {
            val sleeper = ProcessBuilder("sleep", "30").start()
            ActiveResourceRegistry.registerProcess(sleeper)
            try {
                ActiveResourceRegistry.cleanupAllOnShutdown(graceMs = 500L)
                assertFalse(sleeper.isAlive, "Registered child process should be terminated on shutdown")
            } finally {
                sleeper.destroyForcibly()
                ActiveResourceRegistry.resetForTesting()
            }
        }

        if (stage != "normal_complete") {
            val partial = col.buildPartialReport()
            assertEquals(3, partial.exitCode, "Interrupted partial report must always have exitCode=3")
            assertEquals("incomplete", partial.evaluation, "Interrupted partial report must have evaluation=incomplete")
            assertEquals(true, partial.interrupted)
            val rendered = Reporters.format(partial, format)
            assertTrue(rendered.isNotBlank(), "Rendered partial report must not be empty")
            val textToVerify = if (outputTarget == "file_json") {
                val tmp = Files.createTempFile("tmt-pict-out-", ".json").toFile()
                try {
                    tmp.writeText(rendered)
                    tmp.readText()
                } finally {
                    tmp.delete()
                }
            } else {
                rendered
            }
            if (format == OutputFormat.JSON) {
                val obj = json.parseToJsonElement(textToVerify).jsonObject
                assertEquals("true", obj["interrupted"]?.jsonPrimitive?.content)
                assertEquals("incomplete", obj["evaluation"]?.jsonPrimitive?.content)
                assertEquals("3", obj["exitCode"]?.jsonPrimitive?.content)
            } else if (format == OutputFormat.JSONL) {
                val summary = json.parseToJsonElement(textToVerify.lines().last { it.isNotBlank() }).jsonObject
                assertEquals("true", summary["interrupted"]?.jsonPrimitive?.content)
                assertEquals("incomplete", summary["evaluation"]?.jsonPrimitive?.content)
            }
        } else {
            val finding = Finding(
                id = cand.id,
                status = FindingStatus.KILLED,
                evidence = EvidenceTag.REPLAYED,
                file = cand.file,
                line = 10,
                column = 1,
                endLine = 10,
                endColumn = 10,
                rule = cand.rule,
                expression = cand.expression,
                mutation = cand.mutation,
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
            val normalReport = CampaignReport(
                profile = MutationProfile.TARGETED,
                exitCode = CampaignReport.computeExitCode(counts),
                counts = counts,
                findings = listOf(finding),
            )
            assertEquals("complete", normalReport.evaluation)
            assertNull(normalReport.interrupted)
            val rendered = Reporters.format(normalReport, format)
            assertTrue(rendered.isNotBlank())
            if (format == OutputFormat.JSON) {
                val obj = json.parseToJsonElement(rendered).jsonObject
                assertNull(obj["interrupted"])
                assertEquals("complete", obj["evaluation"]?.jsonPrimitive?.content)
            }
        }
    }

    private fun verifyCheckpoint(event: String) {
        if (event == "none") return
        val tmpDir = Files.createTempDirectory("tmt-pict-cp-").toFile()
        try {
            val cpFile = File(tmpDir, "cp.jsonl")
            val journal = CheckpointJournal(cpFile, contextFingerprint = "fp-1", contextComponents = mapOf("sources" to "a"))
            val (status, evidence) = when (event) {
                "probe_unreached" -> FindingStatus.UNREACHED to EvidenceTag.OBSERVED
                "probe_replayed" -> FindingStatus.KILLED to EvidenceTag.REPLAYED
                "source_replayed" -> FindingStatus.SOURCE_SURVIVOR to EvidenceTag.REPLAYED
                else -> error("Unknown CheckpointEvent: $event")
            }
            val finding = Finding(
                id = "id-$event",
                status = status,
                evidence = evidence,
                file = "src/main/kotlin/Foo.kt",
                line = 5,
                column = 1,
                endLine = 5,
                endColumn = 6,
                rule = "comparison-boundary",
                expression = "a > 0",
                mutation = "a >= 0",
            )
            journal.append(finding)
            val loaded = journal.loadCompleted()
            assertEquals(1, loaded.size, "Finding should be immediately persisted to checkpoint")
            assertEquals(status, loaded[finding.id]?.status)
            assertFalse(loaded[finding.id]!!.status.isIncomplete)
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
