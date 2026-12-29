package tmt.kotlin.campaign

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.PictTable
import tmt.kotlin.ast.MutationCatalog
import tmt.kotlin.cli.CliApp
import tmt.kotlin.model.*
import tmt.kotlin.runner.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class CrossLangGuardsTest {
    private val xml = """<testsuite><testcase classname="Case" name="test"/></testsuite>"""
    private val reports = "build/test-results/test"

    private fun project(root: File, action: String): CampaignOptions {
        root.resolve("settings.gradle").writeText("")
        root.resolve("build.gradle").writeText("")
        root.resolve("src/main/kotlin/A.kt").apply {
            parentFile.mkdirs()
            writeText("fun f(x: Int) = x < 1")
        }
        root.resolve("gradlew").apply {
            writeText("#!/bin/sh\nset -eu\nmkdir -p $reports\n$action\n")
            setExecutable(true)
        }
        return CampaignOptions(root, includeRules = setOf("comparison-boundary"), useWarmWorkspace = false,
            usePersistentWorkers = false, jobs = 1)
    }

    @Test fun gradleEvidence(@TempDir root: File) {
        val table = "cross-lang-guards"
        PictTable.assertContainsRequiredRows(table)
        for ((index, row) in PictTable.rows(table).withIndex()) {
            val passing = row["Result"] == "pass"
            val merged = row["Xml"] == "merged"
            val source = row["Route"] == "source"
            val active = row["Telemetry"] == "active"
            val limit = row["HitLimit"] == "yes"
            val report = if (merged) {
                val result = if (passing) "<flakyFailure/>" else "<failure/><rerunFailure/>"
                xml.replace("<testsuite>", """<testsuite tests="2">""").replace("/>", ">$result</testcase>")
            } else if (passing) xml else xml.replace("/>", "><failure/></testcase>")
            val action = buildString {
                if (source) {
                    appendLine("if grep -Fxq 'fun f(x: Int) = x < 1' src/main/kotlin/A.kt; then")
                } else {
                    if (row["Overwritten"] == "yes") appendLine("echo '// formatted' >> src/main/kotlin/A.kt")
                    appendLine("if [ \"\$TMT_KOTLIN_MODE\" = trace ]; then")
                    appendLine("printf '1\\t1\\t2\\t1\\t0\\t\\t1\\t1\\t\\t\\tfalse\\tfalse\\tCase.test\\t0\\n#TMT-OBS-COMPLETE\\n' > \"\$TMT_KOTLIN_OBS_DIR/trace.tsv\"")
                }
                appendLine("echo '$xml' > $reports/TEST-case.xml; exit 0; fi")
                if (row["Telemetry"] != "missing") {
                    appendLine("printf 'activated=$active\\nhitLimitExceeded=$limit\\n' > \"\$TMT_KOTLIN_REPLAY_DIR/state.txt\"")
                }
                if (row["Xml"] == "missingModule") {
                    appendLine("echo '> Task :app:test'; echo '> Task :lib:test'")
                    appendLine("mkdir -p app/$reports; echo '$report' > app/$reports/TEST-case.xml")
                }
                if (merged || row["Xml"] in listOf("valid", "partial")) appendLine("echo '$report' > $reports/TEST-good.xml")
                if (row["Xml"] in listOf("broken", "partial")) appendLine("echo '<testsuite>' > $reports/TEST-bad.xml")
                when (row["Result"]) {
                    "executor137", "executor1" -> {
                        val code = row["Result"].removePrefix("executor")
                        appendLine("echo \"Process 'Gradle Test Executor 2' finished with non-zero exit value $code\" >&2; exit 1")
                    }
                    "daemon" -> appendLine("echo 'Daemon disappeared'; exit 1")
                    "fail" -> appendLine("exit 1")
                    "sigkill" -> appendLine("exit 137")
                }
            }
            val checkpoint = root.resolve("checkpoint-$index")
            val options = project(root.resolve("project-$index").apply { mkdirs() }, action).copy(
                profile = if (source) MutationProfile.SOURCE_ONLY else MutationProfile.TARGETED,
                verifySurvivors = true, checkpointFile = checkpoint,
            )
            val finding = CampaignEngine().run(options).findings.single()
            val expected = when {
                row["Result"] in setOf("sigkill", "executor137", "daemon") || (!merged && row["Xml"] != "valid") -> FindingStatus.BUILD_ERROR
                source -> if (passing) FindingStatus.SOURCE_SURVIVOR else FindingStatus.KILLED
                row["Telemetry"] == "missing" -> FindingStatus.ERROR
                !active -> if (passing) FindingStatus.INCOMPLETE else FindingStatus.UNSTABLE
                limit -> FindingStatus.KILLED
                passing -> FindingStatus.INPUT_GAP
                else -> FindingStatus.KILLED
            }
            assertEquals(expected, finding.status, "$row $finding")
            assertEquals(limit && expected == FindingStatus.KILLED, finding.deterministicTimeout, row.toString())
            if (expected == FindingStatus.BUILD_ERROR && (limit || row["Result"] == "executor137")) {
                assertEquals(expected, CheckpointJournal(checkpoint).loadCompleted().getValue(finding.id).status)
                val second = CampaignEngine().run(options)
                assertEquals(0, second.counts.resumed, row.toString())
                assertEquals(expected, second.findings.single().status, row.toString())
            }
        }
    }

    @Test fun declaredSuiteCountsMatchOutcomesAndAttempts(@TempDir root: File) {
        fun checkCounts(counts: String, body: String, valid: Boolean) {
            val report = """<testsuite $counts><testcase name="test">$body</testcase></testsuite>"""
            project(root, "echo '$report' > $reports/TEST-case.xml")
            val result = GradleTestRunner(root, root.resolve("gradlew").path, "test").runTests()
            assertEquals(valid, result.reportError == null, "$report $result")
            if (valid) assertEquals(setOf("test"), result.executedTests)
        }
        checkCounts("""skipped="0"""", "<skipped/>", false)
        checkCounts("""skipped="1"""", "", false)
        checkCounts("""skipped="1"""", "<skipped/><failure/>", false)
        checkCounts("""skipped="1"""", "<skipped/><error/>", false)
        checkCounts("""tests="100" failures="1"""", "<flakyFailure/>", false)
        checkCounts("""tests="1" failures="1"""", "", false)
        checkCounts("""tests="1" errors="1"""", "<failure/>", false)
        checkCounts("""failures="0"""", "<failure/>", false)
        checkCounts("""errors="0"""", "<error/>", false)
        checkCounts("""failures="1" errors="0"""", "<failure/>", true)
        checkCounts("""failures="0" errors="1"""", "<error/>", true)
        checkCounts("""tests="2" failures="1"""", "<flakyFailure/>", true)
        checkCounts("""tests="1" failures="0"""", "<flakyFailure/>", true)
        checkCounts("""tests="3" failures="3"""", "<failure/><rerunFailure/><rerunFailure/>", true)
        checkCounts("""tests="2" failures="3"""", "<failure/><rerunFailure/>", false)
        checkCounts("""tests="2" errors="1"""", "<flakyFailure/>", false)
    }

    @Test fun moduleReportsAreCheckedSeparately(@TempDir root: File) {
        for (other in listOf(" NO-SOURCE", "", " SKIPPED", " FAILED", " UP-TO-DATE")) {
            project(root, """
                echo '> Task :a:test'
                echo '> Task :b:test$other'
                mkdir -p a/$reports
                echo '<testsuite skipped="1"><testcase name="skip"><skipped/></testcase></testsuite>' > a/$reports/TEST-a.xml
            """.trimIndent())
            val result = GradleTestRunner(root, root.resolve("gradlew").path, "test").runTests()
            if (other == " NO-SOURCE") assertEquals(setOf("skip"), result.skippedTests)
            else assertTrue(":b:test" in result.reportError.orEmpty(), result.toString())
        }
    }

    @Test fun realGradleReportsUseActualProjectDirectories(@TempDir root: File) {
        root.resolve("settings.gradle").writeText("include 'app', 'lib'; project(':lib').projectDir = file('custom')")
        for (dir in listOf("app", "custom")) {
            root.resolve("$dir/src/test/java").apply { mkdirs() }.resolve("ExampleTest.java")
                .writeText("public class ExampleTest { @org.junit.Test public void ok() {} }")
        }
        root.resolve("build.gradle").writeText("""
            subprojects {
                apply plugin: 'java'
                repositories { mavenCentral() }
                dependencies { testImplementation 'junit:junit:4.13.2' }
            }
        """.trimIndent())
        val runner = GradleTestRunner(root, File("gradlew").absolutePath, "test")
        val good = runner.runTests()
        assertFalse(good.failed, good.toString())
        root.resolve("app/build.gradle").writeText("test.dependsOn ':lib:test'")
        val qualified = GradleTestRunner(root, File("gradlew").absolutePath, ":app:test").runTests()
        assertFalse(qualified.failed, qualified.toString())
        root.resolve("app/build.gradle").writeText("")
        root.resolve("custom/build.gradle").writeText("test.doLast { delete 'build/test-results/test' }")
        val bad = runner.runTests()
        assertEquals(0, bad.exitCode, bad.toString())
        assertTrue(":lib:test" in bad.reportError.orEmpty(), bad.toString())
    }

    @Test fun exitIsPrimaryWhenXmlIsMissing(@TempDir root: File) {
        project(root, "exit 7")
        val result = GradleTestRunner(root, root.resolve("gradlew").path, "test").runTests()
        val message = result.reportError.orEmpty()
        assertTrue(message.startsWith("Gradle exited 7") && "Missing JUnit XML" in message, message)
    }

    private val trace = """
        echo '$xml' > $reports/TEST-case.xml
        printf '1\t1\t2\t1\t0\t\t1\t1\t\t\tfalse\tfalse\tCase.test\t0\n#TMT-OBS-COMPLETE\n' > "${'$'}TMT_KOTLIN_OBS_DIR/trace.tsv"
    """.trimIndent()

    @Test fun executor137BeforeTimeoutIsNotAKill(@TempDir root: File) {
        for (profile in listOf(MutationProfile.SOURCE_ONLY, MutationProfile.TARGETED)) {
            val options = project(root, """
                if [ "${'$'}{TMT_KOTLIN_MODE:-}" = trace ]; then
                  $trace
                elif [ -z "${'$'}{TMT_KOTLIN_MODE:-}" ] && grep -Fxq 'fun f(x: Int) = x < 1' src/main/kotlin/A.kt; then
                  echo '$xml' > $reports/TEST-case.xml
                else
                  echo "Process 'Gradle Test Executor 3' finished with non-zero exit value 137" >&2
                  printf 'START\t:test\n' > "${'$'}TMT_KOTLIN_TEST_PHASE_FILE"
                  sleep 10
                fi
            """.trimIndent())
            val checkpoint = root.resolve("journal")
            val finding = CampaignEngine().run(options.copy(timeoutSeconds = 1, timeoutExplicit = true,
                profile = profile, verifySurvivors = true, checkpointFile = checkpoint)).findings.single()
            assertEquals(FindingStatus.BUILD_ERROR, finding.status, finding.toString())
            assertTrue("137" in finding.detail.orEmpty())
            assertEquals(finding.status, CheckpointJournal(checkpoint).loadCompleted().getValue(finding.id).status)
        }
    }

    @Test fun executorExitDuringTerminationIsNotAnEarlierCrash(@TempDir root: File) {
        project(root, """
            trap 'echo "Process '\''Gradle Test Executor 2'\'' finished with non-zero exit value 137" >&2; exit 1' TERM
            while :; do sleep 0.1; done
        """.trimIndent())
        val result = GradleTestRunner(root, root.resolve("gradlew").path, "test").runTests(timeoutSeconds = 1)
        assertTrue(result.timedOut)
        assertTrue("exit value 137" in result.stderr, result.toString())
        assertFalse(result.infraFailure)
    }

    @Test fun lateTelemetryDoesNotConfirmTimeout(@TempDir root: File) {
        val options = project(root, """
            if [ "${'$'}TMT_KOTLIN_MODE" = trace ]; then
              $trace
            elif ! test -f previous; then
              echo "${'$'}TMT_KOTLIN_REPLAY_DIR" > previous
              printf 'START\t:test\n' > "${'$'}TMT_KOTLIN_TEST_PHASE_FILE"
              sleep 10
            else
              echo '$xml' > $reports/TEST-case.xml
              printf 'activated=true\nhitLimitExceeded=true\n' > "${'$'}(cat previous)/late.txt"
              echo activated=true > "${'$'}TMT_KOTLIN_REPLAY_DIR/current.txt"
            fi
        """.trimIndent())
        val finding = CampaignEngine().run(options.copy(timeoutSeconds = 1, timeoutExplicit = true,
            verifySurvivors = true)).findings.single()
        assertEquals(FindingStatus.TIMEOUT, finding.status, finding.toString())
        assertTrue("input-gap" in finding.detail.orEmpty(), finding.toString())
    }

    @Test fun auditNeverCopiesCheckpoint(@TempDir root: File) {
        val options = project(root, """
            if [ "${'$'}{TMT_KOTLIN_MODE:-}" = trace ]; then
              $trace
            else
              echo '$xml' > $reports/TEST-case.xml
              if [ "${'$'}{TMT_KOTLIN_MODE:-}" = replay ]; then
                echo activated=true > "${'$'}TMT_KOTLIN_REPLAY_DIR/current.txt"
              else
                test ! -e checkpoint && echo clean > '$root/audit-result'
              fi
            fi
        """.trimIndent())
        CampaignEngine().run(options.copy(verifySurvivors = true, checkpointFile = root.resolve("checkpoint"), auditCount = 1))
        assertTrue(root.resolve("audit-result").isFile)
    }

    @Test fun noSourceMustBeSuccessfulAndTaskSpecific(@TempDir root: File) {
        for ((action, valid) in listOf(
            "echo '> Task :lib:test NO-SOURCE'" to true,
            "echo '> Task :other:test NO-SOURCE'" to false,
            "echo '> Task :lib:compileTestJava NO-SOURCE'" to false,
            "echo '> Task :lib:test NO-SOURCE'; exit 1" to false,
            "echo '> Task :lib:test NO-SOURCE'; echo broken > $reports/TEST-case.xml" to false,
            "echo '<testsuite tests=\"0\"/>' > $reports/TEST-empty.xml" to true,
        )) {
            project(root, action)
            val result = GradleTestRunner(root, root.resolve("gradlew").path, ":lib:test").runTests()
            assertEquals(valid, !result.failed, action)
        }
    }

    @Test fun noSourceRequiresAllSelectedTasksToBeEmpty(@TempDir root: File) {
        for (other in listOf(" NO-SOURCE", "", " SKIPPED")) {
            project(root, "echo '> Task :lib:test NO-SOURCE'; echo '> Task :app:test$other'")
            val result = GradleTestRunner(root, root.resolve("gradlew").path, "test").runTests()
            assertEquals(other == " NO-SOURCE", !result.failed, other)
        }
    }

    @Test fun realEmptyGradleTestTaskNeedsNoXml(@TempDir root: File) {
        root.resolve("settings.gradle").writeText("")
        root.resolve("build.gradle").writeText("plugins { id 'java' }")
        val result = GradleTestRunner(root, File("gradlew").absolutePath, ":test").runTests()
        assertFalse(result.failed, result.stdout + result.stderr + result.reportError)
        assertTrue("> Task :test NO-SOURCE" in result.stdout, result.stdout)
        assertTrue(result.executedTests.isEmpty())
    }

    @Test fun mergedCountsRespectDeclaredBound(@TempDir root: File) {
        for (count in 0..2) for (content in listOf("<flakyFailure/>", "<rerunFailure/>", "<failure/>")) {
            val report = """<testsuite tests="$count"><testcase name="test">$content</testcase></testsuite>"""
            project(root, "echo '$report' > $reports/TEST-case.xml")
            val outcome = GradleTestRunner(root, root.resolve("gradlew").path, "test").runTests()
            if (count == 1 || (count == 2 && content != "<failure/>")) {
                assertNull(outcome.reportError, report)
                assertEquals(setOf("test"), outcome.executedTests)
            } else {
                assertTrue(outcome.reportError.orEmpty().contains("test count mismatch"), report)
            }
        }
    }

    @Test fun sigkillOverridesFailureAndHitLimit(@TempDir root: File) {
        val failed = xml.replace("/>", "><failure/></testcase>")
        for (exit in listOf(137, 1)) {
            val options = project(root, """
                if [ "${'$'}TMT_KOTLIN_MODE" = trace ]; then
                  echo '$xml' > $reports/TEST-case.xml
                  printf '1\t1\t2\t1\t0\t\t1\t1\t\t\tfalse\tfalse\tCase.test\t0\n#TMT-OBS-COMPLETE\n' > "${'$'}TMT_KOTLIN_OBS_DIR/trace.tsv"
                else
                  echo '$failed' > $reports/TEST-case.xml
                  printf 'activated=true\nhitLimitExceeded=true\n' > "${'$'}TMT_KOTLIN_REPLAY_DIR/state.txt"
                  exit $exit
                fi
            """.trimIndent())
            val finding = CampaignEngine().run(options.copy(verifySurvivors = true)).findings.single()
            assertEquals(if (exit == 137) FindingStatus.BUILD_ERROR else FindingStatus.KILLED, finding.status)
            assertEquals(exit == 1, finding.deterministicTimeout)
        }
    }

    @Test fun invalidXmlFailsBaseline(@TempDir root: File) {
        for (action in listOf(":", "echo '<testsuite>'", "echo '<unrelated/>'", "echo '<testsuite tests=\"1\"/>'")) {
            val options = project(root, if (action == ":") action else "$action > $reports/TEST-case.xml")
            val error = assertThrows(BaselineFailureException::class.java) { CampaignEngine().run(options) }
            assertTrue("JUnit XML" in error.info.message, error.info.message)
        }
    }

    @Test fun overwrittenProbeCannotProveNonReachability(@TempDir root: File) {
        val options = project(root, """
            echo '$xml' > $reports/TEST-case.xml
            echo 'fun f(x: Int) = x < 1' > src/main/kotlin/A.kt
            echo '#TMT-OBS-COMPLETE' > "${'$'}TMT_KOTLIN_OBS_DIR/trace.tsv"
        """.trimIndent())
        val report = CampaignEngine().run(options)
        assertEquals(FindingStatus.UNSTABLE, report.findings.single().status)
        assertEquals(3, report.exitCode)
    }

    @Test fun retryDiscardsFailedObservationFiles(@TempDir root: File) {
        val options = project(root, """
            if ! test -f previous; then
              echo "${'$'}TMT_KOTLIN_OBS_DIR" > previous
              echo broken > "${'$'}TMT_KOTLIN_OBS_DIR/stale.tsv"
              exit 1
            fi
            test "${'$'}(cat previous)" != "${'$'}TMT_KOTLIN_OBS_DIR"
            echo '$xml' > $reports/TEST-case.xml
            echo '#TMT-OBS-COMPLETE' > "${'$'}TMT_KOTLIN_OBS_DIR/trace.tsv"
        """.trimIndent())
        val report = CampaignEngine().run(options.copy(infraRetries = 1))
        assertEquals(FindingStatus.UNREACHED, report.findings.single().status)
    }

    @Test fun collisionsAreRejectedBeforeDiscovery(@TempDir tmp: File) {
        val flags = listOf("--out", "--json-out", "--jsonl-out", "--sarif-out", "--markdown-out",
            "--checkpoint", "--write-baseline", "--baseline", "--replay-survivors")
        val target = tmp.resolve("file").apply { writeText("untouched") }
        val peer = Files.createLink(tmp.resolve("peer").toPath(), target.toPath())
        val hard = Files.createLink(tmp.resolve("nested").apply { mkdir() }.resolve("hard").toPath(), target.toPath())
        val alias = Files.createSymbolicLink(tmp.resolve("alias").toPath(), tmp.toPath())
        for ((i, first) in flags.withIndex()) for (second in flags.drop(i + 1)) {
            if (first == "--write-baseline" && second == "--baseline") continue
            if (first == "--baseline" && second == "--replay-survivors") continue
            for ((a, b) in listOf(target.path to peer.toString(), target.path to hard.toString(), tmp.resolve("new").path to "$alias/./new")) {
                val err = ByteArrayOutputStream()
                val rc = CliApp.run(arrayOf("analyze", "--root", tmp.path, first, a, second, b), err = PrintStream(err))
                assertEquals(1, rc)
                assertTrue(first in err.toString() && second in err.toString(), "$first $second: $err")
                assertEquals("untouched", target.readText())
            }
        }
    }

    @Test fun danglingLinkChainCannotAliasAnOutput(@TempDir root: File) {
        val checkpoint = root.resolve("journal")
        val alias = Files.createSymbolicLink(root.resolve("alias").toPath(), checkpoint.toPath().fileName)
        val report = Files.createSymbolicLink(root.resolve("report").toPath(), alias)
        val failure = assertThrows(IllegalArgumentException::class.java) {
            checkOutputPaths(mapOf("report" to report.toFile()), checkpoint, null, null)
        }
        assertTrue("collision" in failure.message.orEmpty())
        assertFalse(checkpoint.exists())
    }

    @Test fun stdoutFailureStillWritesAdditionalReports(@TempDir root: File) {
        project(root, ":")
        root.resolve("src/main/kotlin/A.kt").writeText("")
        val err = ByteArrayOutputStream()
        val broken = PrintStream(ByteArrayOutputStream()).apply { close() }
        val extra = root.resolve("ok.json")
        val rc = CliApp.run(arrayOf("analyze", "--root", root.path, "--json-out", extra.path),
            out = broken, err = PrintStream(err))
        assertTrue(extra.length() > 0)
        assertEquals(1, rc)
        assertTrue("stdout" in err.toString(), err.toString())
    }

    @Test fun baselineLockConflictDoesNotBlock(@TempDir root: File) {
        val file = root.resolve("baseline")
        val probe = root.resolve("Hold.java").apply {
            writeText("""
                class Hold {
                    public static void main(String[] args) throws Exception {
                        try (var f = new java.io.RandomAccessFile(args[0], "rw"); var lock = f.getChannel().lock()) {
                            System.out.println("ready");
                            System.in.read();
                        }
                    }
                }
            """.trimIndent())
        }
        val report = PartialReportCollector(MutationProfile.TARGETED).buildPartialReport()
        val process = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path,
            probe.path, BaselineStore.lockFileFor(file).path).start()
        try {
            assertEquals("ready", process.inputStream.bufferedReader().readLine())
            CheckpointJournal(root.resolve(".other.lock")).withLock(false) {
                assertTimeoutPreemptively(java.time.Duration.ofSeconds(4)) {
                    val error = assertThrows(IllegalStateException::class.java) { BaselineStore.writeIfComplete(file, report) }
                    assertTrue("lock" in error.message.orEmpty())
                }
            }
            assertFalse(file.exists())
        } finally {
            process.outputStream.close()
            if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly().waitFor()
        }
    }

    @Test fun baselineLockIsReserved(@TempDir tmp: File) {
        val baseline = tmp.resolve("baseline.json")
        val lock = tmp.resolve(".baseline.json.lock")
        for (flag in listOf("--checkpoint", "--json-out")) {
            val err = ByteArrayOutputStream()
            val rc = CliApp.run(arrayOf("analyze", "--root", tmp.path, "--write-baseline", baseline.path, flag, lock.path),
                err = PrintStream(err))
            assertEquals(1, rc, err.toString())
            assertTrue("Output path collision" in err.toString() && flag in err.toString(), err.toString())
            assertFalse(lock.exists())
            assertFalse(baseline.exists())
        }
    }

    @Test fun reportFailuresAreAggregatedAfterAllWrites(@TempDir tmp: File) {
        val root = tmp.resolve("project").apply { mkdir() }
        project(root, ":")
        for (baselineFailure in listOf(true, false)) {
            if (!baselineFailure) root.resolve("src/main/kotlin/A.kt").writeText("")
            val blocked = tmp.resolve("blocked").apply { writeText("file") }
            val output = tmp.resolve("ok-$baselineFailure.json")
            val err = ByteArrayOutputStream()
            val rc = CliApp.run(arrayOf("analyze", "--root", root.path, "--no-worker-pool", "--format", "json",
                "--out", blocked.resolve("primary").path, "--sarif-out", blocked.resolve("secondary").path,
                "--json-out", output.path), err = PrintStream(err))
            assertEquals(1, rc)
            assertTrue(output.isFile, err.toString())
            assertEquals(baselineFailure, "baseline-failed" in output.readText())
            assertTrue("primary" in err.toString() && "secondary" in err.toString(), err.toString())
        }
    }

    @Test fun outputCannotBeAnotherOutputsDirectory(@TempDir tmp: File) {
        val parent = tmp.resolve("result")
        val child = parent.resolve("extra.json")
        for ((a, b) in listOf(parent to child, child to parent)) {
            val err = ByteArrayOutputStream()
            CliApp.run(arrayOf("analyze", "--root", tmp.path, "--out", a.path, "--json-out", b.path), err = PrintStream(err))
            assertTrue("Output path collision" in err.toString(), err.toString())
            assertFalse(parent.exists())
        }
        assertEquals(0, CliApp.run(arrayOf("analyze", "--root", tmp.path, "--out", parent.path,
            "--json-out", tmp.resolve("result-extra").path)))
    }

    @Test fun missingOutputsRespectVolumeCaseSensitivity(@TempDir tmp: File) {
        tmp.resolve("probe").writeText("")
        val insensitive = tmp.resolve("PROBE").exists()
        for ((index, relative) in listOf("RESULT.json", "RESULT.json/extra").withIndex()) {
            val dir = tmp.resolve("reports-$index")
            val err = ByteArrayOutputStream()
            val rc = CliApp.run(arrayOf("analyze", "--root", tmp.path, "--out", dir.resolve("result.json").path,
                "--json-out", dir.resolve(relative).path), err = PrintStream(err))
            assertEquals(if (insensitive) 1 else 0, rc, err.toString())
            if (insensitive) {
                assertTrue("Output path collision" in err.toString(), err.toString())
                assertFalse(dir.exists())
            }
        }
    }

    @Test fun baselineUpdateAndAdditionalOutputs(@TempDir tmp: File) {
        val root = tmp.resolve("project").apply { mkdirs() }
        project(root, "exit 1")
        root.resolve("src/main/kotlin/A.kt").writeText("")
        val baseline = tmp.resolve("baseline.json")
        val formats = listOf("json", "jsonl", "markdown", "sarif")
        fun run(vararg extra: String): Int {
            val args = listOf("analyze", "--root", root.path, "--write-baseline", baseline.path) +
                formats.flatMap { listOf("--$it-out", tmp.resolve(it).path) } + extra
            return CliApp.run(args.toTypedArray(), out = PrintStream(ByteArrayOutputStream()))
        }
        assertEquals(0, run("--replace-baseline"))
        assertEquals(0, run("--baseline", baseline.path))
        for (format in formats) assertTrue(tmp.resolve(format).isFile, format)
        assertTrue("2.1.0" in tmp.resolve("sarif").readText())
    }

    @Test fun additionalJsonRecordsBaselineFailure(@TempDir root: File) {
        project(root, ":")
        val file = root.resolve("failure.json")
        val rc = CliApp.run(arrayOf("analyze", "--root", root.path, "--no-worker-pool", "--json-out", file.path))
        assertEquals(1, rc)
        assertTrue("baseline-failed" in file.readText())
        assertTrue("JUnit XML" in file.readText())
    }

    @Test fun lockSurvivesJournalIoAcrossProcesses(@TempDir tmp: File) {
        val file = tmp.resolve(".baseline.lock")
        val journal = CheckpointJournal(file, "own")
        val probe = tmp.resolve("LockProbe.java").apply {
            writeText("""
                class LockProbe {
                    public static void main(String[] args) throws Exception {
                        try (var file = new java.io.RandomAccessFile(args[0], "rw")) {
                            System.out.println(file.getChannel().tryLock() == null ? "locked" : "available");
                        }
                    }
                }
            """.trimIndent())
        }
        fun checkLock(expected: String) {
            val java = File(System.getProperty("java.home"), "bin/java")
            val result = ProcessRunner.run(listOf(java.path, probe.path, file.path), tmp, timeoutSeconds = 30)
            assertEquals(0, result.exitCode, result.stderr)
            assertEquals(expected, result.stdout.trim())
        }
        journal.withLock(readOnly = false) {
            journal.append(Finding("id", FindingStatus.KILLED, EvidenceTag.REPLAYED, "A.kt", 1, 1,
                rule = "r", expression = "x", mutation = "y"))
            assertEquals(setOf("id"), journal.loadCompleted().keys)
            journal.resetIfMismatched()
            val reader = CheckpointJournal(file, "own")
            reader.withLock(readOnly = true) {
                val findings = reader.loadCompleted()
                assertEquals(setOf("id"), findings.keys)
                assertThrows(IllegalStateException::class.java) { reader.append(findings.getValue("id")) }
            }
            val loader = object : ClassLoader(javaClass.classLoader) {
                override fun loadClass(name: String, resolve: Boolean): Class<*> {
                    if (!name.startsWith(CheckpointJournal::class.java.name) && name != CampaignFile::class.java.name) {
                        return super.loadClass(name, resolve)
                    }
                    findLoadedClass(name)?.let { return it }
                    val bytes = getResourceAsStream(name.replace('.', '/') + ".class")!!.use { it.readBytes() }
                    return defineClass(name, bytes, 0, bytes.size)
                }
            }
            val type = loader.loadClass(CheckpointJournal::class.java.name)
            val other = type.getConstructor(File::class.java, String::class.java, Map::class.java)
                .newInstance(file, "other", emptyMap<String, String>())
            val failure = assertThrows(java.lang.reflect.InvocationTargetException::class.java) {
                type.getMethod("resetIfMismatched").invoke(other)
            }
            assertTrue(failure.cause is IllegalStateException, failure.cause.toString())
            checkLock("locked")
            assertThrows(IllegalStateException::class.java) {
                BaselineStore.writeIfComplete(tmp.resolve("baseline"), PartialReportCollector(MutationProfile.TARGETED).buildPartialReport())
            }
            checkLock("locked")
        }
        checkLock("available")
    }

    @Test fun readerInAnotherJvmKeepsItsGenerationAcrossReset(@TempDir tmp: File) {
        val file = tmp.resolve("journal")
        val old = Finding("old", FindingStatus.KILLED, EvidenceTag.REPLAYED, "A.kt", 1, 1,
            rule = "r", expression = "x", mutation = "y")
        CheckpointJournal(file, "old").append(old)
        val permissions = java.nio.file.attribute.PosixFilePermissions.fromString("rw-r-----")
        Files.setPosixFilePermissions(file.toPath(), permissions)
        val reader = tmp.resolve("Reader.java").apply {
            writeText("""
                import java.io.*;
                class Reader {
                    public static void main(String[] args) throws Exception {
                        try (var input = new RandomAccessFile(args[0], "r")) {
                            System.out.println(input.readLine());
                            System.in.read();
                            try (var other = new RandomAccessFile(args[0], "rw")) {
                                System.out.println(other.getChannel().tryLock() == null ? "locked" : "available");
                            }
                            System.out.println(input.readLine());
                        }
                    }
                }
            """.trimIndent())
        }
        val java = File(System.getProperty("java.home"), "bin/java")
        val process = ProcessBuilder(java.path, reader.path, file.path)
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        try {
            val output = process.inputStream.bufferedReader()
            assertEquals("#tmt-context:old", output.readLine())
            val writer = CheckpointJournal(file, "new")
            writer.withLock(false) {
                writer.resetIfMismatched()
                assertEquals(permissions, Files.getPosixFilePermissions(file.toPath()))
                writer.append(old.copy(id = "new"))
                process.outputStream.close()
                assertTrue(process.waitFor(10, TimeUnit.SECONDS))
                assertEquals("locked", output.readLine())
                assertTrue("\"old\"" in output.readLine())
                assertEquals(setOf("new"), writer.loadCompleted().keys)
            }
            assertTrue(CheckpointJournal(file, "old").loadCompleted().isEmpty())
        } finally {
            if (process.isAlive) process.destroyForcibly().waitFor()
        }
    }

    @Test fun closedCampaignCannotAppendEvenAfterAnotherWriterHasLeft(@TempDir tmp: File) {
        val file = tmp.resolve("checkpoint")
        val journal = CheckpointJournal(file)
        val finding = Finding("id", FindingStatus.KILLED, EvidenceTag.REPLAYED, "A.kt", 1, 1,
            rule = "r", expression = "x", mutation = "y")
        journal.withLock(readOnly = false) { journal.append(finding) }
        val next = CheckpointJournal(file)
        next.append(finding.copy(id = "second"))
        next.append(finding.copy(id = "third"))
        assertThrows(IllegalStateException::class.java) { journal.append(finding.copy(id = "late")) }
        assertEquals(setOf("id", "second", "third"), next.loadCompleted().keys)
    }

    @Test fun reportOnlyReadsPastWriterLockAndIgnoresPartialTail(@TempDir tmp: File) {
        val file = tmp.resolve("checkpoint")
        val options = project(tmp, "echo '$xml' > $reports/TEST-case.xml")
            .copy(checkpointFile = file, profile = MutationProfile.SOURCE_ONLY)
        val original = CampaignEngine().run(options).findings.single()
        file.appendText("""{"id":"unfinished""")
        val before = file.readText()
        RandomAccessFile(file, "rw").use { raf ->
            raf.channel.lock().use {
                assertEquals(original, CampaignEngine().run(options.copy(reportOnly = true)).findings.single())
            }
        }
        assertEquals(before, file.readText())
    }

    @Test fun interruptedCampaignKeepsLockUntilWorkersExit(@TempDir tmp: File) {
        val file = tmp.resolve("checkpoint")
        val started = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val release = CountDownLatch(1)
        val options = project(tmp, "echo '$xml' > $reports/TEST-case.xml").copy(
            checkpointFile = file, jobs = 2, jobsExplicit = true, profile = MutationProfile.SOURCE_ONLY,
            progressCallback = { msg ->
                if (msg.startsWith("Source [") && "A.kt:" in msg) {
                    started.countDown()
                    while (release.count > 0) {
                        try {
                            check(release.await(10, TimeUnit.SECONDS))
                        } catch (_: InterruptedException) {
                            cancelled.countDown()
                        }
                    }
                }
            })
        tmp.resolve("src/main/kotlin/B.kt").writeText("fun g(x: Int) = x < 1")
        var interrupted = false
        val owner = thread {
            try {
                CampaignEngine().run(options)
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        try {
            assertTrue(started.await(10, TimeUnit.SECONDS))
            owner.interrupt()
            assertTrue(cancelled.await(5, TimeUnit.SECONDS))
            owner.interrupt()
            owner.join(300)
            assertTrue(owner.isAlive)
            assertThrows(IllegalStateException::class.java) { CheckpointJournal(file).withLock(false) {} }
        } finally {
            release.countDown()
            owner.join(5000)
        }
        assertFalse(owner.isAlive)
        assertTrue(interrupted)
        CheckpointJournal(file).withLock(false) {}
    }

    @Test fun checkpointLockCoversLoadAndReleasesOnFailure(@TempDir tmp: File) {
        val file = tmp.resolve("checkpoint")
        val options = project(tmp, "exit 1").copy(checkpointFile = file)
        RandomAccessFile(file, "rw").use { raf ->
            raf.channel.tryLock().use {
                val error = assertThrows(IllegalStateException::class.java) { CampaignEngine().run(options) }
                assertTrue("lock" in error.message.orEmpty())
            }
        }
        val engine = CampaignEngine(loadCheckpoint = {
            assertThrows(IllegalStateException::class.java) { CampaignEngine().run(options) }
            it.loadCompletedWithDiagnostics()
        }, hostMemoryProvider = { HostMemory(8L shl 30, null) })
        assertThrows(BaselineFailureException::class.java) { engine.run(options) }
        RandomAccessFile(file, "rw").use { raf -> raf.channel.tryLock().use { assertNotNull(it) } }
    }

    @Test fun interruptedWaitReapsDescendants(@TempDir tmp: File) {
        for (phased in listOf(false, true)) {
            val pids = tmp.resolve("pids-$phased")
            val initial = ActiveResourceRegistry.activeProcessCount()
            var restored = false
            val waiter = thread {
                try {
                    ProcessRunner.run(listOf("sh", "-c", "trap '' TERM; sleep 20 & echo \$\$ \$! > ${pids.name}; wait"),
                        tmp, killGraceSeconds = 0, phaseMarkerFile = tmp.resolve("marker"),
                        buildTimeoutSeconds = if (phased) 30 else null)
                } catch (_: InterruptedException) {
                    restored = Thread.currentThread().isInterrupted
                }
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            while (pids.length() == 0L && waiter.isAlive && System.nanoTime() < deadline) Thread.sleep(10)
            waiter.interrupt()
            waiter.join(15000)
            val handles = pids.readText().trim().split(" ").mapNotNull { ProcessHandle.of(it.toLong()).orElse(null) }
            try {
                assertFalse(waiter.isAlive)
                assertTrue(handles.none { it.isAlive })
                assertTrue(restored)
                assertEquals(initial, ActiveResourceRegistry.activeProcessCount())
            } finally {
                handles.filter { it.isAlive }.forEach { it.destroyForcibly() }
            }
        }
    }

    @Test fun cleanupRetainsUnconfirmedProcessesUntilExit() {
        val initial = ActiveResourceRegistry.activeProcessCount()
        val process = ProcessBuilder("sleep", "20").start()
        try {
            ActiveResourceRegistry.retainSurvivors(listOf(process.toHandle()))
            assertEquals(initial + 1, ActiveResourceRegistry.activeProcessCount())
        } finally {
            process.destroyForcibly().waitFor()
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (ActiveResourceRegistry.activeProcessCount() != initial && System.nanoTime() < deadline) Thread.sleep(10)
        assertEquals(initial, ActiveResourceRegistry.activeProcessCount())
    }

    @Test fun failedEnumerationStillSignalsKnownProcesses() {
        val process = ProcessBuilder("sh", "-c", "trap '' TERM; echo ready; exec sleep 15").start()
        try {
            assertEquals("ready", process.inputStream.bufferedReader().readLine())
            val handle = object : ProcessHandle by process.toHandle() {
                override fun descendants(): java.util.stream.Stream<ProcessHandle> = error("enumeration failed")
            }
            ProcessRunner.terminateProcessTrees(listOf(handle), 0, 500)
            assertFalse(process.isAlive)
        } finally {
            if (process.isAlive) process.destroyForcibly().waitFor()
        }
    }

    @Test fun interruptedWaitTracksChildrenSpawnedDuringTerm(@TempDir tmp: File) {
        checkLateChild(tmp, "wait")
    }

    @Test fun parentMayExitBeforeLateChildIsDiscovered(@TempDir tmp: File) {
        checkLateChild(tmp, "exit 0")
    }

    private fun checkLateChild(tmp: File, afterSpawn: String) {
        val child = tmp.resolve("child")
        val waiter = thread {
            try {
                ProcessRunner.run(listOf("sh", "-c",
                    "trap 'sleep 15 & echo \$! > child; $afterSpawn' TERM; echo ready > ready; while :; do sleep 0.1; done"),
                    tmp, killGraceSeconds = 1)
            } catch (_: InterruptedException) {
                // Expected cancellation.
            }
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!tmp.resolve("ready").exists() && waiter.isAlive && System.nanoTime() < deadline) Thread.sleep(10)
        waiter.interrupt()
        waiter.join(6000)
        val handle = ProcessHandle.of(child.readText().trim().toLong()).orElse(null)
        try {
            assertFalse(waiter.isAlive)
            assertFalse(handle?.isAlive == true)
        } finally {
            if (handle?.isAlive == true) handle.destroyForcibly()
        }
    }

    @Test fun queueKeepsWholeFilesAndPrefersOwnWork() {
        val cand = MutationCatalog.discover("A.kt", "fun f(x: Int) = x < 1", MutationProfile.TARGETED).first.first()
        val b = cand.copy(file = "B.kt")
        val c = cand.copy(file = "C.kt")
        val queue = SourceWorkQueue(listOf(listOf(cand, cand, c, c), listOf(b)))
        assertEquals(listOf(cand, cand), queue.take(0))
        assertEquals(listOf(b), queue.take(1))
        assertEquals(listOf(c, c), queue.take(1))
        assertNull(queue.take(0))
        assertNull(queue.take(1))
    }

    @Test fun idleWorkerStealsOnlyUnstartedFiles(@TempDir root: File) {
        val options = project(root, "echo '$xml' > $reports/TEST-case.xml")
        for (name in listOf("B", "C", "D")) {
            root.resolve("src/main/kotlin/$name.kt").writeText("fun f$name(x: Int) = x < 1")
        }
        val stolen = CountDownLatch(1)
        val report = CampaignEngine().run(options.copy(profile = MutationProfile.SOURCE_ONLY,
            jobs = 2, jobsExplicit = true, progressCallback = { msg ->
                if (msg.startsWith("Source [") && "A.kt:" in msg) assertTrue(stolen.await(5, TimeUnit.SECONDS))
                if (msg.startsWith("Source [") && "C.kt:" in msg) stolen.countDown()
            }))
        assertEquals(4, report.counts.sourceRuns)
        assertEquals(4, report.findings.distinctBy { it.id }.size)
        assertTrue(report.findings.all { it.status == FindingStatus.SOURCE_SURVIVOR })
    }

    @Test fun etaSmoothsRecentThroughputAndResetsOnRestart() {
        var now = 1000L
        val buf = ByteArrayOutputStream()
        val reporter = CliApp.ThrottledProgressReporter(PrintStream(buf), 0) { now }
        reporter.onProgress("Source [0/12]")
        now += 4000
        reporter.onProgress("Source [1/12]")
        now += 1000
        reporter.onProgress("Source [2/12]")
        assertTrue("ETA ~23s" in buf.toString(), buf.toString())
        reporter.onProgress("Source [3/12]")
        reporter.onProgress("Source [2/12]")
        now += 1000
        reporter.onProgress("Source [4/12]")
        assertTrue("ETA ~10s" in buf.toString(), buf.toString())
        reporter.onProgress("Source [0/12]")
        now += 1000
        reporter.onProgress("Source [1/12]")
        assertTrue(buf.toString().trim().endsWith("(ETA ~11s)"), buf.toString())
    }
}
