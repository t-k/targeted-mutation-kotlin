package tmt.kotlin.integration

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import tmt.kotlin.campaign.BaselineFailureException
import tmt.kotlin.campaign.CampaignEngine
import tmt.kotlin.campaign.CampaignOptions
import tmt.kotlin.campaign.JobsPolicy
import tmt.kotlin.model.CampaignReport
import tmt.kotlin.model.FindingStatus
import java.io.File
import java.util.Base64

/** Runs a whole Android campaign against a fake Gradle and a fake `adb` with two devices. */
class AndroidE2ERecheckTest {
    @ParameterizedTest
    @CsvSource(
        "tests_failed, false, KILLED", "tests_failed, true, KILLED",
        "test_timeout, false, KILLED", "test_timeout, true, TIMEOUT",
        "tests_passed, false, TIMEOUT", "tests_passed, true, TIMEOUT",
    )
    fun `the recheck runs on the device of the first run`(recheck: String, failOnTimeout: Boolean, expected: FindingStatus, @TempDir tmp: File) {
        val root = tmp.resolve("project").apply { mkdirs() }
        createProject(root)
        val replays = tmp.resolve("replays.txt")
        val adb = createAdb(tmp, replays, recheck)

        val report = CampaignEngine(adbExecutable = { adb.path }, hostMemoryProvider = { JobsPolicy.probeHostMemory() }).run(
            CampaignOptions(
                rootDir = root,
                includeRules = setOf("comparison-boundary"),
                androidE2E = true,
                androidDevices = listOf("device-1", "device-2"),
                useWarmWorkspace = false,
                timeoutSeconds = 8L,
                killGraceSeconds = 1L,
                failOnTimeout = failOnTimeout,
            ),
        )

        val finding = report.findings.single()
        assertEquals(expected, finding.status, "$finding")
        assertTrue("serial recheck" in finding.detail.orEmpty(), "$finding")
        // The first replay leaves the other device at the head of the queue, so an unpinned recheck would move there.
        val serials = replays.readLines()
        assertEquals(2, serials.size, "$serials")
        assertEquals(1, serials.toSet().size, "$serials")
        assertEquals(2, report.counts.mutationReplays)
        assertEquals(if (expected == FindingStatus.KILLED) 0 else 3, report.exitCode)
    }

    @ParameterizedTest
    @CsvSource(
        "- __tmtR, false, NON_VIABLE", ".arithOf(, false, NOT_EVALUATED",
        // No other probe is left, so the APK is built from the original source.
        "- __tmtR, true, NON_VIABLE", ".arithOf(, true, NOT_EVALUATED",
    )
    fun `a probe that does not compile is left out of the APK`(errorAt: String, isOnlyProbe: Boolean, expected: FindingStatus, @TempDir tmp: File) {
        val root = tmp.resolve("project").apply { mkdirs() }
        createProject(root, "fun f(x: Int): Boolean = x > 0\nfun g(a: Money, b: Money): Money = a + b\n")
        root.resolve("gradlew").apply {
            // Reports the position of the first match, like the Kotlin compiler does for a wrong guess of an operand type.
            writeText(
                readText().replaceFirst(
                    "#!/bin/sh\n",
                    """
                    #!/bin/sh
                    awk -v text='$errorAt' '{ at = index(${'$'}0, text); if (at) { print "e: file://" FILENAME ":" NR ":" at " Unresolved reference: minus"; found = 1; exit } } END { exit found }' "${'$'}PWD/src/main/kotlin/Lib.kt" >&2 || exit 1
                    """.trimIndent() + "\n",
                ),
            )
        }
        val adb = createAdb(tmp, tmp.resolve("replays.txt"), "tests_failed", hangFirst = false, emptyTrace = isOnlyProbe)
        val report = run(root, adb, if (isOnlyProbe) setOf("arithmetic-operator") else emptySet())

        assertEquals(expected, report.findings.single { it.rule == "arithmetic-operator" }.status, "${report.findings}")
        val comparisons = report.findings.filter { it.rule.startsWith("comparison-") }
        assertTrue(comparisons.isEmpty() == isOnlyProbe && comparisons.all { it.status == FindingStatus.KILLED }, "$comparisons")
        assertEquals(expected == FindingStatus.NOT_EVALUATED, report.warnings.orEmpty().any { "left out of the Android E2E APK" in it }, "${report.warnings}")
    }

    @Test
    fun `resuming one mutant keeps its verdict when a sibling shares the APK site`(@TempDir tmp: File) {
        val root = tmp.resolve("project").apply { mkdirs() }
        createProject(root)
        val adb = createAdb(tmp, tmp.resolve("replays.txt"), "tests_failed", hangFirst = false)
        val checkpoint = tmp.resolve("checkpoint.jsonl")
        val initial = run(root, adb, checkpoint = checkpoint)
        val lost = initial.findings.single { it.rule == "comparison-boundary" }
        checkpoint.writeText(checkpoint.readLines().filterNot { lost.id in it }.joinToString("\n", postfix = "\n"))
        val resumed = run(root, adb, checkpoint = checkpoint)
        assertTrue(initial.findings.size > 1)
        assertEquals(initial.findings.associate { it.id to it.status }, resumed.findings.associate { it.id to it.status })
        assertEquals(initial.findings.size - 1, resumed.counts.resumed)
        assertEquals(1, resumed.counts.mutationReplays)
    }

    @Test
    fun `Android snapshots exclude the checkpoint for both workspace modes`(@TempDir tmp: File) {
        for (warm in listOf(false, true)) {
            val root = tmp.resolve("project-$warm").apply { mkdirs() }
            createProject(root)
            val journal = root.resolve("checkpoint.jsonl").apply { writeText("") }
            val script = root.resolve("gradlew")
            script.writeText(script.readText().replaceFirst("#!/bin/sh\n", "#!/bin/sh\ntest ! -e checkpoint.jsonl || exit 9\n"))
            val adb = createAdb(tmp, tmp.resolve("replays-$warm"), "tests_failed", hangFirst = false)
            val report = CampaignEngine(adbExecutable = { adb.path }, hostMemoryProvider = { JobsPolicy.probeHostMemory() }).run(
                CampaignOptions(root, includeRules = setOf("comparison-boundary"), checkpointFile = journal,
                    androidE2E = true, androidDevices = listOf("device-1"), useWarmWorkspace = warm),
            )
            assertEquals(FindingStatus.KILLED, report.findings.single().status)
        }
    }

    @Test
    fun `a project that does not compile without probes either is a baseline failure`(@TempDir tmp: File) {
        val root = tmp.resolve("project").apply { mkdirs() }
        createProject(root)
        val builds = tmp.resolve("builds.txt")
        root.resolve("gradlew").writeText(
            "#!/bin/sh\ncp src/main/kotlin/Lib.kt \"${tmp.path}/Lib.kt.last\"\necho build >> '${builds.path}'\n" +
                "echo \"e: file://\$PWD/src/main/kotlin/Lib.kt:1:1 Unresolved reference: broken\" >&2\nexit 1\n",
        )

        val failure = assertThrows<BaselineFailureException> { run(root, createAdb(tmp, tmp.resolve("replays.txt"), "tests_failed")) }
        assertTrue("Unresolved reference: broken" in failure.message.orEmpty(), "$failure")
        assertTrue(failure.warnings.none { "left out" in it }, "The probes were not to blame: ${failure.warnings}")
        assertTrue(builds.readLines().size > 1)
        assertEquals(root.resolve("src/main/kotlin/Lib.kt").readText(), tmp.resolve("Lib.kt.last").readText())
    }

    @Test
    fun `an APK build that fails without a probe error is not retried`(@TempDir tmp: File) {
        val root = tmp.resolve("project").apply { mkdirs() }
        createProject(root)
        val builds = tmp.resolve("builds.txt")
        root.resolve("gradlew").writeText("#!/bin/sh\necho build >> '${builds.path}'\necho 'SDK location not found' >&2\nexit 1\n")

        assertThrows<BaselineFailureException> { run(root, createAdb(tmp, tmp.resolve("replays.txt"), "tests_failed")) }
        assertEquals(1, builds.readLines().size)
    }

    private fun run(root: File, adb: File, rules: Set<String> = emptySet(), checkpoint: File? = null): CampaignReport =
        CampaignEngine(adbExecutable = { adb.path }, hostMemoryProvider = { JobsPolicy.probeHostMemory() }).run(
            CampaignOptions(
                rootDir = root, includeRules = rules, checkpointFile = checkpoint, androidE2E = true, androidDevices = listOf("device-1"), useWarmWorkspace = false, timeoutSeconds = 20L,
            ),
        )

    private fun createProject(root: File, source: String = "fun f(x: Int): Boolean = x > 0\n") {
        root.resolve("settings.gradle.kts").writeText("rootProject.name = \"demo\"\n")
        root.resolve("build.gradle.kts").writeText("plugins { id(\"com.android.application\"); kotlin(\"android\") }\nandroid { compileSdk = 35 }\n")
        root.resolve("src/main/kotlin/Lib.kt").apply { parentFile.mkdirs() }.writeText(source)
        fun metadata(id: String, variant: String, apk: String) =
            """{"version":3,"applicationId":"$id","variantName":"$variant","elements":[{"type":"SINGLE","filters":[],"outputFile":"$apk"}]}"""
        root.resolve("gradlew").apply {
            writeText(
                """
                #!/bin/sh
                mkdir -p build/outputs/apk/debug build/outputs/apk/androidTest/debug
                echo '${metadata("com.example.app", "debug", "app.apk")}' > build/outputs/apk/debug/output-metadata.json
                echo '${metadata("com.example.app.test", "debugAndroidTest", "test.apk")}' > build/outputs/apk/androidTest/debug/output-metadata.json
                touch build/outputs/apk/debug/app.apk build/outputs/apk/androidTest/debug/test.apk
                """.trimIndent() + "\n",
            )
        }.setExecutable(true)
    }

    private fun createAdb(tmp: File, replays: File, recheck: String, hangFirst: Boolean = true, emptyTrace: Boolean = false): File {
        val observations = (0..3).joinToString("\n") { "$it\t1\t7\t3\t0\t-1\t-1\t1\t\t\tfalse\tfalse\tAppTest.t\t0\tAppTest\ttrue" }
        val chunk = Base64.getEncoder().encodeToString(observations.toByteArray())
        val trace = if (emptyTrace) "status tmt_chunks=0" else "status tmt_chunks=1; status tmt_chunk_b64_0=$chunk"
        val recheckAction = when (recheck) {
            "tests_failed" -> "status tmt_activated=true; status tmt_infected=true; status tmt_done=true; echo 'FAILURES!!!'"
            "tests_passed" -> "status tmt_activated=true; status tmt_infected=true; status tmt_done=true; echo 'OK (1 test)'"
            else -> "exec sleep 60"
        }
        return tmp.resolve("adb").apply {
            writeText(
                """
                #!/bin/sh
                status() { echo "INSTRUMENTATION_STATUS: ${'$'}1"; }
                case "${'$'}*" in
                  *"tmt_mode trace"*)
                    $trace; status tmt_done=true; echo 'OK (1 test)' ;;
                  *"-e class AppTest"*) exit 1 ;;
                  *"tmt_mode replay"*)
                    echo "${'$'}2" >> '${replays.path}'
                    if $hangFirst && [ "${'$'}(wc -l < '${replays.path}')" -eq 1 ]; then exec sleep 60; fi
                    $recheckAction ;;
                esac
                """.trimIndent() + "\n",
            )
            setExecutable(true)
        }
    }
}
