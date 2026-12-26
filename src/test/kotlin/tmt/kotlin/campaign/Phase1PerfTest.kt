package tmt.kotlin.campaign

import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.ast.ProbeInstrumenter
import tmt.kotlin.cli.ConfigLoader
import tmt.kotlin.model.*
import tmt.kotlin.runner.*
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class Phase1PerfTest {
    @Test fun budgets(@TempDir dir: File) {
        assertTrue(ConfigLoader.parse("timeout = 120").timeoutExplicit)
        assertFalse(ConfigLoader.parse("build_timeout = 120").timeoutExplicit)
        val options = CampaignOptions(dir)
        assertEquals(5L, options.replayTimeout(0))
        assertEquals(6L, options.replayTimeout(1001))
        assertEquals(120L, options.replayTimeout(100000))
        assertEquals(120L, options.copy(timeoutExplicit = true).replayTimeout(1))
        assertEquals(0L, replayLimit(1, observationsComplete = false))
        assertEquals(10000000L, replayLimit(1))
        assertEquals(10000100L, replayLimit(100001))
        assertEquals(Long.MAX_VALUE, replayLimit(Long.MAX_VALUE))
        assertEquals(0, replayWorkers(8, 0))
        assertEquals(3, replayWorkers(8, 3))
        assertEquals(8, replayWorkers(8, 12))
    }

    @Test fun equivalentBoundaries() {
        val spec = ProbeSpec(3, ProbeKind.INT_CONST_COMPARISON, ComparisonOp.LT, rhsLongLiteral = 7)
        fun key(code: String) = ComparisonAnalysis.integerKey(spec.copy(mutantCode = code))
        assertNotNull(key("op:<="))
        assertEquals(key("op:<="), key("thresh:8"))
        assertNotEquals(key("op:>"), key("thresh:8"))
        assertNull(ComparisonAnalysis.integerKey(spec.copy(rhsLongLiteral = Long.MAX_VALUE, mutantCode = "op:<=")))
    }

    @Test fun failedExportSkipsBuild(@TempDir dir: File) {
        val gradle = dir.resolve("gradlew").apply {
            writeText("""
                #!/bin/sh
                echo "Execution failed for task ':compileKotlin'."
                echo 'e: file:///src/Calc.kt:1:1 diagnostic' >&2
                exit 1
            """.trimIndent())
            setExecutable(true)
        }
        val failure = GradleTestRunner(dir, gradle.path, "test")
            .compileTestClassesAndExportMetaDetailed(dir.resolve("cp"), dir.resolve("classes"))
        assertTrue(failure is TestMetaExport.CompilationFailed)
        val result = baselineOrCompileFailure(failure) { error("second build") }
        assertTrue(result.compilationFailed)
        assertTrue(result.stderr.contains("diagnostic"))
    }

    @Test fun campaignReusesOnlyIntegerResults(@TempDir tmp: File) {
        val root = tmp.resolve("project").apply { mkdirs() }
        root.resolve("settings.gradle.kts").writeText("rootProject.name = \"phase1\"")
        root.resolve("build.gradle.kts").writeText("")
        val source = root.resolve("src/main/kotlin/Calc.kt").apply { parentFile.mkdirs() }
        root.resolve("gradlew").apply {
            writeText("""
                #!/bin/sh
                set -eu
                mkdir -p build/test-results/test
                echo '<testsuite><testcase classname="Case" name="boundary"/></testsuite>' > build/test-results/test/TEST-Case.xml
                if [ "${'$'}TMT_KOTLIN_MODE" = trace ]; then
                  case "${'$'}(cat src/main/kotlin/Calc.kt)" in
                    *Double*) lhs='' ;;
                    *) lhs=7 ;;
                  esac
                  printf '1\t1\t2\t1\t0\t\t%s\t%s\t\t\tfalse\tfalse\tCase.boundary\t0\n' "${'$'}lhs" "${'$'}lhs" > "${'$'}TMT_KOTLIN_OBS_DIR/obs.tsv"
                else
                  printf 'activated=true\ninfected=true\n' > "${'$'}TMT_KOTLIN_REPLAY_DIR/state.txt"
                fi
            """.trimIndent())
            setExecutable(true)
        }
        for (type in listOf("Int", "Double")) {
            source.writeText("fun f(x: $type): Boolean = x < 7")
            val report = CampaignEngine().run(CampaignOptions(root, useWarmWorkspace = false, usePersistentWorkers = false,
                verifySurvivors = true, includeRules = setOf("comparison-boundary", "integer-threshold")))
            val findings = report.findings
            val boundary = findings.single { it.rule == "comparison-boundary" }
            val shifted = findings.single { it.mutantTag == "thresh:8" }
            assertNotEquals(boundary.id, shifted.id)
            assertNotEquals(boundary.replacement, shifted.replacement)
            assertEquals(boundary.status, shifted.status)
            assertEquals(findings.size - (if (type == "Int") 1 else 0), report.workerPoolStats!!.probeReplaysViaGradle)
        }
    }

    @Test fun serialControlMustPassAndMutantMustReproduce() {
        val classes = listOf("First", "Stopped")
        val pass = WorkerReplayResult(1, 0, true, false, emptyList())
        val failure = pass.copy(failedCount = 1, infected = true)
        val timeout = pass.copy(timedOut = true)
        for ((control, mutant, expected) in listOf(
            Triple(pass, failure, failure),
            Triple(pass, timeout, timeout),
            Triple(pass, pass, pass),
            Triple(failure, failure, pass),
            Triple(timeout, failure, pass),
        )) {
            val calls = mutableListOf<Pair<List<String>, Boolean>>()
            val result = replayWithControl(classes, "Stopped") { selected, isControl ->
                calls.add(selected to isControl)
                when {
                    selected == classes -> pass
                    isControl -> control
                    else -> mutant
                }
            }
            assertEquals(expected, result)
            assertEquals(listOf("Stopped") to true, calls.first())
            assertEquals(expected == pass, calls.last().first == classes)
            assertEquals(control == pass, (listOf("Stopped") to false) in calls)
        }
    }

    @Test fun junit4AttributionAndLoopLimit(@TempDir dir: File) {
        val runtime = dir.resolve("Runtime.kt").apply { writeText(ProbeInstrumenter.generateRuntimeSource()) }
        val fixture = dir.resolve("Case.kt").apply {
            writeText("""
                package fixture
                class Slow {
                    @org.junit.Test fun waitForCancellation() {
                        java.io.File("started").createNewFile()
                        Thread.sleep(30000)
                    }
                }
                class Skipped {
                    @org.junit.Test fun skipped() { org.junit.Assume.assumeTrue(false) }
                }
                class Case {
                    @org.junit.Test fun skipped() { org.junit.Assume.assumeTrue(false) }
                    @org.junit.Test fun boundary() {
                        repeat(3) { tmt_runtime.__TmtKotlinRuntime__.cmp(1, 7, 7, 0) }
                    }
                }
            """.trimIndent())
        }
        val cp = System.getProperty("java.class.path")
        assertEquals(ExitCode.OK, K2JVMCompiler().exec(System.err, "-no-stdlib", "-no-reflect", "-classpath", cp,
            "-d", dir.path, runtime.path, fixture.path))
        val remaining = AtomicInteger(4)
        PersistentWorkerPool(dir, dir.path + File.pathSeparator + cp, 1, testFramework = "junit4", remainingTasks = remaining).use { pool ->
            val hooks = AtomicInteger()
            val replay = java.util.concurrent.FutureTask {
                pool.replay(1, "op:<=", listOf("fixture.Slow"), 20,
                    onAbnormalExit = { _, _ -> hooks.incrementAndGet() },
                    onFailedTrial = { _, _ -> hooks.incrementAndGet() })
            }
            val thread = Thread(replay).apply { start() }
            try {
                val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10)
                while (!dir.resolve("started").exists() && !replay.isDone && System.nanoTime() < deadline) Thread.sleep(10)
                assertTrue(dir.resolve("started").exists())
            } finally {
                thread.interrupt()
            }
            val cancelled = replay.get(10, java.util.concurrent.TimeUnit.SECONDS)
            assertTrue(cancelled.cancelled && !cancelled.workerBroken)
            assertEquals(0, hooks.get())
            val empty = pool.runTraceDetailed(dir.resolve("empty.tsv"), listOf("fixture.Skipped"), 20)
            assertTrue(empty.executedTests.isEmpty())
            assertEquals("#TMT-OBS-COMPLETE", dir.resolve("empty.tsv").readText().trim())
            val trace = pool.runTraceDetailed(dir.resolve("obs.tsv"), listOf("fixture.Case"), 20)
            assertEquals(setOf("fixture.Case.boundary"), trace.executedTests)
            fun run(limit: Long) = pool.replay(1, "op:<=", listOf("fixture.Case"), 20, hitLimit = limit)
            assertEquals(listOf("fixture.Case.boundary"), run(3).flippedTests)
            assertEquals(listOf("fixture.Case.boundary"), run(0).flippedTests)
            val timeout = run(2)
            assertTrue(timeout.timedOut && timeout.deterministicTimeout)
            assertEquals(0, remaining.get())
            val source = "fun f(x: Int): Boolean = x < 7"
            val candidate = tmt.kotlin.ast.MutationCatalog.discover("Case.kt", source, MutationProfile.TARGETED).first.first()
            val verdict = TimeoutRecheckGate { error("unexpected serial rerun") }.evaluate {
                val finding = CampaignEngine().classifyWorkerReplay(candidate, SiteObservation(1, 3),
                    DomainConstraint.Unconstrained, timeout, false, source, CampaignOptions(dir))
                TrialResult(finding, TimeoutPhase.TEST, timeout.deterministicTimeout)
            }
            assertEquals(FindingStatus.KILLED, verdict.status)
            assertEquals(0, VerdictClassifier.buildCounts(1, listOf(verdict), 1, 0, 0, 0, 0).killGraceExited)
            assertEquals(FindingStatus.TIMEOUT, CampaignEngine().classifyWorkerReplay(candidate, SiteObservation(1, 3),
                DomainConstraint.Unconstrained, timeout, false, source, CampaignOptions(dir, failOnTimeout = true)).status)
        }
    }
}
