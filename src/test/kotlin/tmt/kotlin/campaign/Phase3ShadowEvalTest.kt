package tmt.kotlin.campaign

import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.ast.MutationCatalog
import tmt.kotlin.ast.ProbeInstrumenter
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.runner.PersistentWorkerPool
import tmt.kotlin.runner.WorkerReplayResult
import java.io.File

class Phase3ShadowEvalTest {
    @Test fun concurrentMaskModel(@TempDir dir: File) {
        // CI installs and verifies this jar in the TLA+ step before Gradle runs.
        val jar = System.getenv("TLA2TOOLS_JAR") ?: if (System.getenv("GITHUB_ACTIONS") == "true") "/tmp/tla/tla2tools.jar" else null
        val local = File(System.getProperty("user.home"), ".local/bin/tla2tools")
        val command = when {
            jar != null -> listOf(System.getProperty("java.home") + "/bin/java", "-cp", jar, "tlc2.TLC")
            local.canExecute() -> listOf(local.absolutePath)
            else -> return
        }
        val model = File("src/test/kotlin/tmt/kotlin/campaign/phase3")
        model.resolve("Shadow.tla").copyTo(dir.resolve("Shadow.tla"))
        for (cfg in listOf("Shadow.cfg", "Shadow-negative.cfg")) {
            model.resolve(cfg).copyTo(dir.resolve(cfg))
            val process = ProcessBuilder(command + listOf("-metadir", "states-$cfg", "-config", cfg, "Shadow.tla"))
                .directory(dir).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val code = process.waitFor()
            if (cfg == "Shadow.cfg") assertEquals(0, code, output)
            else assertTrue(code != 0 && "Invariant Safe is violated" in output, output)
        }
    }

    @Test fun abnormalResultsRequireReplay() {
        val table = File("src/test/kotlin/tmt/kotlin/campaign/phase3/shadow.tsv")
        for (row in table.readLines().drop(1)) {
            val (result, activation, bit, status) = row.split('\t')
            val trial = WorkerReplayResult(1, 0, activation == "Yes", true, emptyList(),
                timedOut = result == "Timeout", workerBroken = result == "Broken",
                error = if (result == "Error") "crash" else null,
                shadowDivergedMask = when {
                    result == "Legacy" -> -1L
                    bit == "Diverged" -> 1L
                    else -> 0L
                })
            val expected = result == "Normal" && activation == "Yes" && bit == "Equal" && status != "TIMEOUT"
            assertEquals(expected, trial.canShareShadow(FindingStatus.valueOf(status), 0), row)
        }
    }

    @Test fun workerChecksEveryVisit(@TempDir dir: File) {
        val runtime = dir.resolve("Runtime.kt").apply { writeText(ProbeInstrumenter.generateRuntimeSource()) }
        val fixture = dir.resolve("Case.kt").apply {
            writeText("""
                package fixture
                import tmt_runtime.__TmtKotlinRuntime__ as R
                class Kill { @org.junit.Test fun test() { check(!R.cmp(Integer.getInteger("site", 1), 7, 7, 0)) } }
                class Gap { @org.junit.Test fun test() { R.cmp(Integer.getInteger("site", 1), 7L, 7L, 0) } }
                class Loop {
                    @org.junit.Test fun test() {
                        var x = 7
                        repeat(2) { if (R.cmp(Integer.getInteger("site", 1), x, 7, 0)) x++ }
                        check(x != 9)
                    }
                }
                class Original {
                    @org.junit.Test fun test() {
                        var x = 7
                        repeat(2) { if (x < 7) x++ }
                        check(x != 9)
                    }
                }
                class SourceBoundary {
                    @org.junit.Test fun test() {
                        var x = 7
                        repeat(2) { if (x <= 7) x++ }
                        check(x != 9)
                    }
                }
                class SourceNegation {
                    @org.junit.Test fun test() {
                        var x = 7
                        repeat(2) { if (x >= 7) x++ }
                        check(x != 9)
                    }
                }
            """.trimIndent())
        }
        val cp = System.getProperty("java.class.path")
        assertEquals(ExitCode.OK, K2JVMCompiler().exec(System.err, "-no-stdlib", "-no-reflect", "-classpath", cp,
            "-d", dir.path, runtime.path, fixture.path))
        PersistentWorkerPool(dir, dir.path + File.pathSeparator + cp, 1, testFramework = "junit4").use { pool ->
            fun run(name: String, code: String = "op:<=", siblings: List<String> = emptyList()) =
                pool.replay(1, code, listOf("fixture.$name"), 20, shadowSiblings = siblings)
            for ((name, status) in listOf("Kill" to FindingStatus.KILLED, "Gap" to FindingStatus.ASSERTION_GAP)) {
                val result = run(name, siblings = listOf("op:>=", "margin:1"))
                assertEquals(status == FindingStatus.KILLED, result.failedCount > 0)
                assertTrue(result.infected)
                assertTrue(result.canShareShadow(status, 0))
                assertTrue(result.canShareShadow(status, 1))
            }
            val first = run("Loop", siblings = List(62) { "thresh:8" } + "op:>=")
            assertEquals(1L shl 62, first.shadowDivergedMask)
            assertFalse(first.canShareShadow(FindingStatus.ASSERTION_GAP, 62))
            val second = run("Loop", "op:>=")
            assertEquals(0, first.failedCount)
            assertEquals(1, second.failedCount)
            assertEquals(run("SourceBoundary").failedCount, first.failedCount)
            assertEquals(run("SourceNegation").failedCount, second.failedCount)
        }
        // Stand in for Gradle metadata export. The worker executes the compiled fixture above.
        val root = dir.resolve("project").apply { mkdirs() }
        root.resolve("settings.gradle.kts").writeText("rootProject.name = \"shadow\"")
        root.resolve("build.gradle.kts").writeText("")
        val source = root.resolve("src/main/kotlin/Calc.kt").apply { parentFile.mkdirs() }
        val rules = setOf("comparison-boundary", "comparison-negation")
        fun campaign(profile: MutationProfile = MutationProfile.FULL, verify: Boolean = false) =
            CampaignEngine().run(CampaignOptions(root, profile = profile, useWarmWorkspace = false,
                verifySurvivors = verify, includeRules = rules,
                jvmArgs = listOf("-Dsite=" + MutationCatalog.discover("Calc.kt", source.readText(), MutationProfile.FULL,
                    includeRules = rules).first.first().probeSpec!!.siteId)))
        for (name in listOf("Kill", "Gap", "Loop")) {
            source.writeText(when (name) {
                "Loop" -> "fun f(): Int { var x = 7; repeat(2) { if (x < 7) x++ }; return x }"
                "Gap" -> "fun f(x: Long): Boolean = x < 7"
                else -> "fun f(x: Int): Boolean = x < 7"
            })
            root.resolve("gradlew").apply {
                writeText("""
                    #!/bin/sh
                    set -eu
                    cp='${dir.path}${File.pathSeparator}$cp'
                    if [ -n "${'$'}{TMT_KOTLIN_TEST_CLASSES_FILE:-}" ]; then
                      echo "${'$'}cp" > "${'$'}TMT_KOTLIN_CLASSPATH_FILE"
                      echo 'fixture/$name.class' > "${'$'}TMT_KOTLIN_TEST_CLASSES_FILE"
                      printf 'FRAMEWORK\tjunit4\n' > "${'$'}TMT_KOTLIN_WORKER_ENV_FILE"
                      exit 0
                    fi
                    case "${'$'}(cat src/main/kotlin/Calc.kt)" in
                      *'x <= 7'*) cls=SourceBoundary ;;
                      *'x >= 7'*) cls=SourceNegation ;;
                      *) cls=Original ;;
                    esac
                    mkdir -p build/test-results/test
                    failure=''
                    '${System.getProperty("java.home")}/bin/java' -cp "${'$'}cp" org.junit.runner.JUnitCore fixture.${'$'}cls || failure='<failure/>'
                    echo "<testsuite><testcase classname='fixture.Loop' name='test'>${'$'}failure</testcase></testsuite>" > build/test-results/test/TEST-Loop.xml
                    test -z "${'$'}failure"
                """.trimIndent())
                setExecutable(true)
            }
            val report = campaign()
            assertEquals(2, report.findings.size)
            assertEquals(2, report.findings.map { it.id }.distinct().size)
            assertEquals(2, report.findings.map { it.mutation }.distinct().size, report.findings.toString())
            if (name == "Loop") {
                assertEquals(2, report.counts.mutationReplays)
                val sourceReport = campaign(MutationProfile.SOURCE_ONLY)
                assertEquals(setOf(FindingStatus.KILLED, FindingStatus.SOURCE_SURVIVOR), sourceReport.findings.map { it.status }.toSet())
                assertEquals(sourceReport.findings.associate { it.rule to (it.status == FindingStatus.KILLED) },
                    report.findings.associate { it.rule to (it.status == FindingStatus.KILLED) })
            } else {
                val status = if (name == "Kill") FindingStatus.KILLED else FindingStatus.ASSERTION_GAP
                assertEquals(listOf(status, status), report.findings.map { it.status })
                assertEquals(1, report.counts.mutationReplays)
                assertEquals(1, report.counts.avoided)
                if (name == "Gap") assertEquals(2, campaign(verify = true).counts.mutationReplays)
            }
        }
    }
}
