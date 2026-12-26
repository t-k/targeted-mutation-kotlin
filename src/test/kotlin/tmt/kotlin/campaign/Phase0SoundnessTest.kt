package tmt.kotlin.campaign

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.model.*
import tmt.kotlin.runner.GradleTestRunner
import java.io.File
import org.junit.jupiter.api.Assertions.*
import tmt.kotlin.runner.TestMetaExport
import tmt.kotlin.runner.WorkerReplayResult
import tmt.kotlin.ast.MutationCatalog

class Phase0SoundnessTest {
    @Test
    fun unqualifiedTestReadsAndClearsEveryModule(@TempDir dir: File) {
        val script = dir.resolve("gradlew").apply {
            writeText("""#!/bin/sh
                set -eu
                test ! -f sub/build/test-results/test/TEST-stale.xml
                echo '<testsuite><testcase classname="Sub" name="case"/></testsuite>' > sub/build/test-results/test/TEST-sub.xml
            """.trimIndent())
            setExecutable(true)
        }
        dir.resolve("build/test-results/test").mkdirs()
        val sub = dir.resolve("sub/build/test-results/test").apply { mkdirs() }
        sub.resolve("TEST-stale.xml").writeText("stale")
        val result = GradleTestRunner(dir, script.absolutePath, "test").runTests()
        assertEquals(setOf("Sub.case"), result.executedTests, result.toString())
        assertTrue(GradleTestRunner(dir, script.absolutePath, ":test").runTests().executedTests.isEmpty())
    }

    @Test
    fun observationIntegrity(@TempDir dir: File) {
        val row = mutableListOf("1", "1", "0", "0", "", "", "", "", "", "", "false", "true", "", "0")
        val file = dir.resolve("a.tsv")
        fun complete(fields: List<String>): Boolean {
            file.writeText(fields.joinToString("\t"))
            return GradleTestRunner.parseObservationsDirWithIntegrity(dir).second
        }
        assertFalse(complete(emptyList()))
        assertTrue(complete(listOf("#TMT-OBS-COMPLETE")))
        assertTrue(GradleTestRunner.parseObservationsDir(dir).isEmpty())
        dir.resolve("b.tsv").writeText("")
        assertFalse(complete(row))
        dir.resolve("b.tsv").writeText("#TMT-OBS-COMPLETE")
        assertTrue(complete(row))
        assertFalse(complete(row.dropLast(1)))
        assertFalse(complete(row.toMutableList().apply { this[1] = "-1" }))
        for (i in listOf(4, 5, 6, 7, 8, 9, 10, 11, 13, 15)) {
            assertFalse(complete((row + listOf("", "false")).toMutableList().apply { this[i] = "invalid" }))
        }
        assertTrue(complete(row + listOf((1..65).joinToString(",") { "Test$it" }, "false")))
        dir.resolve("b.tsv").writeText((row + listOf("Test66", "true")).joinToString("\t"))
        val obs = GradleTestRunner.parseObservationsDirWithIntegrity(dir).first.getValue(1)
        assertEquals(66, obs.observedTestClasses.size)
        assertTrue(obs.hasUnattributedHit)
    }

    @Test
    fun returnPruning() {
        val engine = CampaignEngine()
        fun pruned(code: String) = engine.isObservationEquivalent(
            ProbeSpec(1, ProbeKind.RETURN_VALUE, mutantCode = "ret:$code", sideEffectFree = true, diffBitIndex = 2),
            SiteObservation(1, 1),
        )
        for (code in listOf("0", "1", "0L", "1L", "true", "false", "0.0", "0.0f")) assertTrue(pruned(code))
        for (code in listOf("\"\"", "null", "empty", "empty_string")) assertFalse(pruned(code))
    }

    @Test
    fun frameworkMetadata(@TempDir dir: File) {
        val runner = GradleTestRunner(dir, "gradle", "test")
        val file = dir.resolve("meta")
        for (framework in listOf("auto", "junit4", "junit-platform")) {
            file.writeText(if (framework == "auto") "" else "FRAMEWORK\t$framework")
            assertEquals(framework, (runner.parseWorkerEnvFile(file, dir) as TestMetaExport.Ready).workerEnv.testFramework)
        }
        file.writeText("FRAMEWORK\tother")
        assertEquals(TestMetaExport.Unavailable("unsupported Gradle test framework"), runner.parseWorkerEnvFile(file, dir))
    }

    @Test
    fun auditAndActivation() {
        val engine = CampaignEngine()
        for (status in listOf(FindingStatus.KILLED, FindingStatus.INPUT_GAP, FindingStatus.ASSERTION_GAP)) {
            assertTrue(engine.auditDisagrees(status, FindingStatus.NON_VIABLE))
        }
        assertFalse(engine.auditDisagrees(FindingStatus.TIMEOUT, FindingStatus.NON_VIABLE))
        val candidate = MutationCatalog.discover("Lib.kt", "fun f(x: Int): Boolean = x > 0\n", MutationProfile.TARGETED).first.first()
        val missed = engine.classifyWorkerReplay(
            candidate, SiteObservation(1, 1), DomainConstraint.Unconstrained,
            WorkerReplayResult(1, 0, activated = false, infected = false, flippedTests = emptyList()),
            false, "", CampaignOptions(rootDir = File(".")),
        )
        assertEquals(FindingStatus.INCOMPLETE, missed.status)
        assertTrue(missed.status.isIncomplete)
        assertTrue(missed.detail.orEmpty().contains("activate"))
    }

    @Test
    fun incompleteTraceForcesGradleReplayWithoutCheckpoint(@TempDir tmp: File) {
        val root = tmp.resolve("project").apply { mkdirs() }
        root.resolve("settings.gradle.kts").writeText("rootProject.name = \"phase0\"")
        root.resolve("build.gradle.kts").writeText("")
        root.resolve("src/main/kotlin/Calc.kt").apply { parentFile.mkdirs() }.writeText("fun f(x: Int): Boolean = x > 0\n")
        root.resolve("gradlew").apply {
            writeText(
                """
                #!/bin/sh
                set -eu
                mkdir -p build/test-results/test
                echo '<testsuite><testcase classname="CalcTest" name="test"/></testsuite>' > build/test-results/test/TEST-CalcTest.xml
                if [ "${'$'}{TMT_KOTLIN_MODE:-}" = trace ]; then
                  printf '1\t1\t4\t0\t5\t\t5\t5\t\t\tfalse\tfalse\tCalcTest.test\tbad\n' > "${'$'}TMT_KOTLIN_OBS_DIR/obs.tsv"
                fi
                """.trimIndent(),
            )
            setExecutable(true)
        }
        val cp = tmp.resolve("checkpoint.jsonl")
        val report = CampaignEngine().run(
            CampaignOptions(
                rootDir = root, checkpointFile = cp, usePersistentWorkers = false, useWarmWorkspace = false,
                profile = MutationProfile.TARGETED, includeRules = setOf("comparison-boundary"), jobs = 1,
            ),
        )
        assertTrue(report.findings.isNotEmpty())
        assertTrue(CheckpointJournal(cp).loadCompleted().isEmpty())
        val stats = requireNotNull(report.workerPoolStats)
        assertFalse(stats.used)
        assertNotNull(stats.skipReason)
        assertEquals(0, stats.probeReplaysViaWorker)
        assertEquals(1, stats.probeReplaysViaGradle)
        val times = requireNotNull(report.phaseTimingsMs)
        assertTrue(times.totalMs >= times.discoveryMs + times.buildAndTraceMs + times.probeReplayMs + times.sourceReplayMs)
        val json = kotlinx.serialization.json.Json
        val encoded = json.encodeToString(CampaignReport.serializer(), report)
        assertTrue(encoded.contains("\"phaseTimingsMs\"") && encoded.contains("\"workerPoolStats\""))
        val legacy = json.encodeToString(CampaignReport.serializer(), report.copy(phaseTimingsMs = null, workerPoolStats = null))
        assertNull(json.decodeFromString(CampaignReport.serializer(), legacy).workerPoolStats)
    }
}
