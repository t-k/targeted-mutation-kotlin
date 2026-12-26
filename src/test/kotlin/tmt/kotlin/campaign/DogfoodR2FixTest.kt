package tmt.kotlin.campaign

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.cli.CliApp
import tmt.kotlin.model.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream

class DogfoodR2FixTest {
    @Test fun diagnosticsUseInstrumentedLinesAndStayInsideTheFunction() {
        val text = "fun f(): Int {\n  first()\n  second()\n}\nfun g() { rt.markReached(4); other() }"
        fun span(name: String) = text.indexOf(name).let { it until it + name.length }
        val ranges = mapOf(1 to span("first"), 2 to span("second"), 3 to span("other"))
        val sources = mapOf("A.kt" to tmt.kotlin.ast.InstrumentedSource(text, ranges.keys, ranges))
        val missing = "e: file:///tmp/A.kt:4:1 Missing return statement"
        assertEquals(setOf(1, 2), ProbeCompileErrors.retrySites(missing, sources))
        assertFalse(ProbeCompileErrors.hasGateError(missing, sources))
        assertTrue(ProbeCompileErrors.hasGateError("e: /tmp/A.kt: (5, 3): Type mismatch", sources))
        assertTrue(ProbeCompileErrors.hasGateError("e: Unresolved reference: markReached", sources))
        assertFalse(ProbeCompileErrors.hasGateError("e: /tmp/B.kt:5:3 Type mismatch", sources))
    }

    @Test fun waveNoticeDistinguishesReplaysFromTotal() {
        val notice = CampaignEngine.formatInitialEtaNotice(2, "probe", 1, baselineDurationMs = 1000, waveTotal = 5)
        assertTrue(notice!!.contains("2 probe mutant(s) (5 total in wave)"))
    }

    @Test fun auditTimeIsExcluded() {
        var now = 1000L
        val output = ByteArrayOutputStream()
        val reporter = CliApp.ThrottledProgressReporter(PrintStream(output), 0) { now }
        reporter.onProgress("Wave 1 [0/3]")
        now += 2000
        reporter.onProgress("Auditing A.kt:1...")
        now += 60000
        reporter.onProgress("Audit complete")
        now += 1000
        reporter.onProgress("Wave 1 [1/3]")
        assertTrue(output.toString().contains("ETA ~6s"), output.toString())
    }

    @Test fun retryGroupsLineAndKeepsExpressionGate(@TempDir root: File) {
        root.resolve("settings.gradle.kts").writeText("rootProject.name = \"retry\"")
        root.resolve("build.gradle.kts").writeText("")
        root.resolve("src/main/kotlin/A.kt").apply {
            parentFile.mkdirs()
            writeText("""
                fun broken(x: Int) = x < 1 || x > 3
                fun unused(x: Int): CharRange = if (x < 7) 'a'..'z' else CharRange.EMPTY
                fun inferred() = 'a'..'z'
                inline fun inlined(): CharRange = 'a'..'z'
            """.trimIndent())
        }
        root.resolve("gradlew").apply {
            writeText("""
                #!/bin/sh
                set -eu
                mkdir -p build/test-results/test
                if [ "${'$'}{TMT_KOTLIN_MODE:-}" = trace ]; then
                  grep -q 'fun unused.*kotlin.run { .*markReached(.*; .*tmt_runtime.* }$' src/main/kotlin/A.kt
                  if grep -E 'fun (inferred|inlined).*markReached' src/main/kotlin/A.kt; then exit 1; fi
                  if head -1 src/main/kotlin/A.kt | grep -q tmt_runtime; then
                    echo "e: file://${'$'}PWD/src/main/kotlin/A.kt:1:22 Return type mismatch" >&2
                    echo "Execution failed for task ':compileKotlin'. Compilation error"
                    exit 1
                  fi
                  printf '1\t0\t0\t0\t0\t\t\t\t\t\tfalse\tfalse\t\t0\n' > "${'$'}TMT_KOTLIN_OBS_DIR/obs.tsv"
                fi
                echo '<testsuite><testcase classname="Case" name="test"/></testsuite>' > build/test-results/test/TEST-Case.xml
            """.trimIndent())
            setExecutable(true)
        }
        val progress = mutableListOf<String>()
        val result = CampaignEngine().run(CampaignOptions(root, profile = MutationProfile.FULL, usePersistentWorkers = false,
            includeRules = setOf("comparison-boundary", "range-boundary"), progressCallback = { progress.add(it) }))
        assertFalse(progress.any { "without source reachability gates" in it }, progress.toString())
        assertEquals(2, progress.count { "Running baseline/trace wave" in it }, progress.toString())
        val ranges = result.findings.filter { it.rule == "range-boundary" }.associate { it.line to it.status }
        assertEquals(mapOf(2 to FindingStatus.UNREACHED, 3 to FindingStatus.SOURCE_SURVIVOR, 4 to FindingStatus.SOURCE_SURVIVOR), ranges)
    }

    @Test fun prioritizedSurvivorCountsOnce() {
        val collector = PartialReportCollector(MutationProfile.FULL)
        val record = oncePerCandidate { collector.recordReplay() }
        val calls = mutableListOf<List<String>>()
        replayPrioritized(listOf("A", "B"), setOf("B"), java.util.concurrent.ConcurrentHashMap()) { classes, control ->
            assertFalse(control)
            calls.add(classes)
            record()
            tmt.kotlin.runner.WorkerReplayResult(1, 0, true, false, emptyList())
        }
        assertEquals(listOf(listOf("B", "A"), listOf("A", "B")), calls)
        assertEquals(1, collector.buildPartialReport().counts.mutationReplays)
    }
}
