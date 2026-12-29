package tmt.kotlin.campaign

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.ast.InstrumentedSource
import tmt.kotlin.ast.ProbeInstrumenter
import tmt.kotlin.cli.CliApp
import tmt.kotlin.model.*
import tmt.kotlin.runner.GradleTestRunner

class DogfoodR1KacheFixTest {
    @Test fun inventory(@TempDir root: File) {
        val runner = GradleTestRunner(root, "gradle", ":kache:jvmTest")
        val expected = setOf("A.f[1]", "A.f[2]")
        val xml = expected.map { "$it[jvm]" }.toSet()
        assertTrue(runner.matchesInventory(xml, expected))
        assertFalse(runner.matchesInventory(xml.take(1).toSet(), expected))
        assertFalse(runner.matchesInventory(setOf("A.f[1]", "A.f[1][jvm]"), expected))
        assertFalse(runner.matchesInventory(setOf("A.f[1]"), setOf("A.f")))
        assertFalse(runner.matchesInventory(setOf("A.f[js]"), setOf("A.f")))
        assertTrue(runner.matchesInventory(xml, xml))
        // KMP KotlinJvmTest replaces '$' with '.' in nested class names when appending [target]
        assertTrue(runner.matchesInventory(setOf("pkg.Outer.Inner.f()[jvm]"), setOf("pkg.Outer\$Inner.f()")))
        assertFalse(runner.matchesInventory(setOf("pkg.Outer.Inner.f()[jvm]", "pkg.Outer.Inner.f()"), setOf("pkg.Outer\$Inner.f()", "pkg.Outer.Inner.f()")))
    }

    @Test fun partialAndAudit() {
        val col = PartialReportCollector(MutationProfile.FULL)
        val c = MutationCandidate(id = "a", file = "A.kt", span = SourceSpan(1, 1, 1, 2, 0, 1),
            rule = "r", expression = "a", mutation = "b", replacementText = "b", enclosingScope = "A")
        col.setCandidates(listOf(c, c.copy(id = "b")))
        col.record(Finding("a", FindingStatus.UNSTABLE, EvidenceTag.REPLAYED, "A.kt", 1, 1,
            rule = "r", expression = "a", mutation = "b"))
        col.metrics.worker.incrementAndGet()
        col.metrics.fallbacks["probe-compile-fallback"] = 1
        col.metrics.diagnostics.record("worker-crash", "test", "a", null)
        for (status in listOf(FindingStatus.UNSTABLE, FindingStatus.ERROR, FindingStatus.KILLED)) {
            col.recordAudit()
            col.metrics.auditResult(status)
        }
        val report = col.buildPartialReport()
        assertEquals(2, report.counts.auditInconclusive)
        assertTrue(report.warnings.orEmpty().any { "Audit inconclusive for 2" in it })
        assertTrue(report.warnings.orEmpty().any { "(1 unevaluated)" in it })
        assertNotNull(report.phaseTimingsMs)
        assertNotNull(report.workerPoolStats)
        assertEquals(1, report.counts.sourceFallbackReasons?.get("probe-compile-fallback"))
        assertEquals(1, report.workerDiagnostics?.size)
    }

    @Test fun timeoutAndHeap(@TempDir root: File) {
        val options = CampaignOptions(root, timeoutSeconds = 120)
        assertEquals(120L, sourceReplayTimeout(options, 0))
        assertEquals(15L, sourceReplayTimeout(options, 1))
        assertEquals(16L, sourceReplayTimeout(options, 3001))
        assertEquals(120L, sourceReplayTimeout(options, 30000))
        assertEquals(120L, sourceReplayTimeout(options.copy(timeoutExplicit = true), 1))
        val memory = HostMemory(6L shl 30, null)
        for (heap in listOf("8192m", "8G", "1g -Xmx8388608k")) {
            root.resolve("gradle.properties").writeText("org.gradle.jvmargs=-ea -Xmx$heap -Dfoo=true")
            assertEquals(1, JobsPolicy.plan(8, false, memory, root).sourceReplayJobs)
            assertEquals(3, JobsPolicy.plan(3, true, memory, root).sourceReplayJobs)
        }
        root.resolve("gradle.properties").writeText("org.gradle.jvmargs=-Xmx0m")
        assertTrue(JobsPolicy.plan(4, false, memory, root).sourceReplayJobs >= 1)
    }

    @Test fun listHint() {
        val err = ByteArrayOutputStream()
        assertNotEquals(0, CliApp.run(arrayOf("analyze", "--list"), err = PrintStream(err)))
        assertTrue("Use the 'list' subcommand" in err.toString())
    }

    @Test fun nearest() {
        val src = InstrumentedSource("abc\nxxx def", setOf(1, 2), mapOf(1 to 0..2, 2 to 8..10))
        assertEquals(2, ProbeCompileErrors.nearestSite("e: file:///tmp/A.kt:2:4 error", mapOf("A.kt" to src)))
    }

    @Test fun gradleLimit(@TempDir root: File) {
        root.resolve("settings.gradle").writeText("rootProject.name = 'limit'")
        root.resolve("build.gradle").writeText(
            """
            plugins { id 'org.jetbrains.kotlin.jvm' version '2.0.21' }
            repositories { mavenCentral() }
            dependencies { testImplementation 'junit:junit:4.13.2' }
            test {
                environment 'TMT_KOTLIN_HIT_LIMIT', '0'
                reports.junitXml.required.set(false)
                reports.junitXml.outputLocation.set(file("custom-results"))
            }
            """.trimIndent(),
        )
        val sources = root.resolve("src/test/kotlin").apply { mkdirs() }
        sources.resolve("Runtime.kt").writeText(ProbeInstrumenter.generateRuntimeSource(includeWorker = false))
        sources.resolve("LimitTest.kt").writeText(
            """
            import tmt_runtime.__TmtKotlinRuntime__ as Runtime
            class LimitTest {
                @org.junit.Test fun limit() {
                    check(Runtime.switched(1))
                    val failure = runCatching { Runtime.switched(1) }.exceptionOrNull()
                    check(failure?.javaClass?.simpleName == "__TmtLoopLimitError__")
                }
            }
            """.trimIndent(),
        )
        val replay = root.resolve("replay")
        val outcome = GradleTestRunner(root, File("gradlew").absolutePath, "test").runTests(
            env = mapOf(
                "TMT_KOTLIN_MODE" to "replay",
                "TMT_KOTLIN_ACTIVE_SITE" to "1",
                "TMT_KOTLIN_HIT_LIMIT" to "1",
                "TMT_KOTLIN_REPLAY_DIR" to replay.absolutePath,
            ),
        )
        assertEquals(0, outcome.exitCode, outcome.stdout + outcome.stderr)
        assertTrue(outcome.executedTests.isNotEmpty())
        assertTrue(GradleTestRunner.parseReplayTelemetryDir(replay).limitExceeded)
        root.resolve("legacy.txt").writeText("limitExceeded=true\n")
        assertTrue(GradleTestRunner.parseReplayTelemetryDir(root).limitExceeded)
    }
}
