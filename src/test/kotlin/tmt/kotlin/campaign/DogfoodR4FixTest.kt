package tmt.kotlin.campaign

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.ast.MutationCatalog
import tmt.kotlin.cli.CliApp
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.runner.GradleTestRunner

class DogfoodR4FixTest {
    private fun project(root: File, action: String): CampaignOptions {
        root.resolve("settings.gradle.kts").writeText("")
        root.resolve("build.gradle.kts").writeText("")
        val original = "fun f(x: Int) = x < 1 || x > 3"
        root.resolve("src/main/kotlin/A.kt").apply {
            parentFile.mkdirs()
            writeText(original)
        }
        root.resolve("gradlew").apply {
            writeText("""
                #!/bin/sh
                set -eu
                mkdir -p build/test-results/test
                echo '<testsuite><testcase classname="Case" name="test"/></testsuite>' > build/test-results/test/TEST-Case.xml
                if ! grep -Fxq '$original' src/main/kotlin/A.kt; then
                    $action
                fi
            """.trimIndent())
            setExecutable(true)
        }
        return CampaignOptions(root, profile = MutationProfile.SOURCE_ONLY, usePersistentWorkers = false,
            includeRules = setOf("comparison-boundary"))
    }

    @Test fun testOom(@TempDir root: File) {
        val output = "java.lang.OutOfMemoryError There were failing tests."
        assertTrue(GradleTestRunner.hasFatalInfraFailure(output))
        val failed = setOf("Case.test")
        assertFalse(GradleTestRunner.hasFatalInfraFailure(output, failed))
        assertTrue(GradleTestRunner.hasFatalInfraFailure("OutOfMemoryError", failed))
        assertFalse(GradleTestRunner.hasFatalInfraFailure("AssertionError: Could not resolve host There were failing tests.", failed))
        for (fatal in listOf("Gradle build daemon disappeared", "Daemon disappeared", "Could not resolve all files", "Could not download")) {
            assertTrue(GradleTestRunner.hasFatalInfraFailure("$output $fatal", failed))
        }
        val report = CampaignEngine().run(project(root,
            """echo '<testsuite><testcase classname="Case" name="test"><failure type="java.lang.OutOfMemoryError"/></testcase></testsuite>' > build/test-results/test/TEST-Case.xml; echo '$output'; exit 1"""))
        assertEquals(listOf(FindingStatus.KILLED, FindingStatus.KILLED), report.findings.map { it.status })
    }

    @Test fun overwrite(@TempDir root: File) {
        val options = project(root, "printf '%s' 'fun f(x: Int) = x < 1 || x > 3' > src/main/kotlin/A.kt")
        val report = CampaignEngine().run(options)
        assertEquals(2, report.findings.size)
        assertTrue(report.findings.all { it.status == FindingStatus.UNSTABLE && "--exclude" in it.detail.orEmpty() })
        assertEquals(1, report.warnings.orEmpty().count { it == report.findings.first().detail })
    }

    @Test fun priorScope(@TempDir root: File) {
        val options = project(root, ":")
        val engine = CampaignEngine()
        val id = engine.discoverCandidates(options).second.first().id
        val report = engine.run(options.copy(candidateIdFilter = id))
        val prior = root.resolve("prior.json").apply { writeText(tmt.kotlin.report.Reporters.formatJson(report)) }
        val result = engine.discoverCandidatesDetailed(options.copy(replaySurvivorsFile = prior))
        assertEquals(1, result.candidates.size)
        assertEquals(0, result.skippedPriorReport)
        val killed = report.findings.single().copy(id = "other", status = FindingStatus.KILLED)
        prior.writeText(tmt.kotlin.report.Reporters.formatJson(report.copy(findings = report.findings + killed)))
        assertEquals(1, engine.discoverCandidatesDetailed(options.copy(replaySurvivorsFile = prior)).skippedPriorReport)
    }

    @Test fun findPredicates() {
        val source = """
            fun f() {
                regex.find("")
                matcher.find()
                list.find { it > 0 }
                list.find({ it > 0 })
                list.find(::positive)
                list.find(fun(x: Int) = x > 0)
            }
        """.trimIndent()
        val candidates = MutationCatalog.discover("A.kt", source, MutationProfile.FULL, includeRules = setOf("sequence-end")).first
        assertEquals(listOf(4, 5, 6, 7), candidates.map { it.span.startLine }.sorted())
    }

    @Test fun sourceTimeout(@TempDir root: File) {
        val options = CampaignOptions(root)
        var now = 0L
        val metrics = CampaignEngine.CampaignMetrics { now }
        metrics.beginPhase()
        now += 10_000_000_000L
        val traceMs = metrics.startTraceTimer()
        now += 300_000_000L
        assertEquals(300L, traceMs())
        assertEquals(15L, sourceReplayTimeout(options, traceMs()))
        now += 19_700_000_000L
        assertEquals(100L, sourceReplayTimeout(options, traceMs()))
    }

    @Test fun interruptedPhases() {
        val report = PartialReportCollector(MutationProfile.FULL).buildPartialReport()
        var now = 0L
        val metrics = CampaignEngine.CampaignMetrics { now }
        for ((index, phase) in listOf("build", "probe", "source").withIndex()) {
            metrics.beginPhase(phase)
            now += 5_000_000L
            val timing = metrics.finish(report).phaseTimingsMs!!
            assertEquals(List(3) { if (it <= index) 5L else 0L },
                listOf(timing.buildAndTraceMs, timing.probeReplayMs, timing.sourceReplayMs))
            metrics.endPhase()
            assertEquals(timing, metrics.finish(report).phaseTimingsMs)
        }
    }

    @Test fun help() {
        val out = ByteArrayOutputStream()
        CliApp.run(arrayOf("--help"), out = PrintStream(out))
        assertTrue("15-120s" in out.toString())
    }
}
