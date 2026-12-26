package tmt.kotlin.integration

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tmt.kotlin.campaign.CampaignEngine
import tmt.kotlin.campaign.CampaignOptions
import tmt.kotlin.campaign.CheckpointJournal
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.MutationProfile
import java.io.File

/** Mutants that time out always, only in their first run, or at first and then fail, on every JVM replay path. */
class TimeoutRecheckGradleTest {
    @ParameterizedTest
    @ValueSource(strings = ["worker", "gradle_probe", "source"])
    fun `only confirmed timeouts count as killed`(path: String, @TempDir tmp: File) {
        val root = tmp.resolve("project").apply { mkdirs() }
        val markers = tmp.resolve("markers").apply { mkdirs() }
        createProject(root, markers)
        val checkpoint = tmp.resolve("cp.jsonl")

        val report = CampaignEngine().run(
            CampaignOptions(
                rootDir = root,
                profile = if (path == "source") MutationProfile.SOURCE_ONLY else MutationProfile.TARGETED,
                includeRules = setOf("comparison-boundary"),
                usePersistentWorkers = path == "worker",
                useWarmWorkspace = false,
                timeoutSeconds = 5L,
                killGraceSeconds = 1L,
                jobs = 3,
                jobsExplicit = true,
                checkpointFile = checkpoint,
            ),
        )

        val byLine = report.findings.associateBy { it.line }
        assertEquals(setOf(1, 2, 3), byLine.keys, "${report.findings}")
        val (loops, slowOnce, slowThenFails) = listOf(1, 2, 3).map { byLine.getValue(it) }
        assertEquals(FindingStatus.KILLED to true, loops.status to loops.timedOut, "$loops")
        assertEquals(FindingStatus.TIMEOUT to true, slowOnce.status to slowOnce.timedOut, "$slowOnce")
        assertEquals(FindingStatus.KILLED to false, slowThenFails.status to slowThenFails.timedOut, "$slowThenFails")
        assertTrue(report.findings.all { "serial recheck" in it.detail.orEmpty() }, "${report.findings}")
        assertEquals(3, report.exitCode)
        if (path == "source") {
            assertEquals(6, report.counts.sourceRuns)
        } else {
            assertEquals(3, report.counts.mutationReplays)
            val stats = requireNotNull(report.workerPoolStats)
            assertEquals(6, if (path == "worker") stats.probeReplaysViaWorker else stats.probeReplaysViaGradle)
        }

        val recorded = CheckpointJournal(checkpoint).loadCompleted()
        assertEquals(report.findings.associate { it.id to it.status }, recorded.mapValues { it.value.status })
        assertEquals(3, checkpoint.readLines().count { it.startsWith("{") }, "an unconfirmed verdict must not be journaled")
    }

    private fun createProject(root: File, markers: File) {
        root.resolve("settings.gradle.kts").writeText("rootProject.name = \"recheck\"\n")
        root.resolve("build.gradle.kts").writeText(
            """
            plugins { kotlin("jvm") version "2.0.21" }
            repositories { mavenCentral() }
            dependencies { testImplementation("junit:junit:4.13.2") }
            """.trimIndent(),
        )
        root.resolve("src/main/kotlin/Limits.kt").apply { parentFile.mkdirs() }.writeText(
            "fun loops(x: Int): Boolean = x > 0\nfun slowOnce(x: Int): Boolean = x > 0\nfun slowThenFails(x: Int): Boolean = x > 0\n",
        )
        root.resolve("src/test/kotlin/LimitsTest.kt").apply { parentFile.mkdirs() }.writeText(
            """
            import java.io.File

            class LimitsTest {
                private fun isFirstRun(name: String) = File("${markers.invariantSeparatorsPath}", name).createNewFile()

                @org.junit.Test fun loops() { if (loops(0)) Thread.sleep(120_000) }
                @org.junit.Test fun slowOnce() { if (slowOnce(0) && isFirstRun("slowOnce")) Thread.sleep(120_000) }
                @org.junit.Test fun slowThenFails() {
                    if (slowThenFails(0)) {
                        if (isFirstRun("slowThenFails")) Thread.sleep(120_000)
                        org.junit.Assert.fail()
                    }
                }
            }
            """.trimIndent(),
        )
    }
}
