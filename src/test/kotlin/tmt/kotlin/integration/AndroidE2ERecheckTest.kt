package tmt.kotlin.integration

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import tmt.kotlin.campaign.CampaignEngine
import tmt.kotlin.campaign.CampaignOptions
import tmt.kotlin.campaign.JobsPolicy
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

    private fun createProject(root: File) {
        root.resolve("settings.gradle.kts").writeText("rootProject.name = \"demo\"\n")
        root.resolve("build.gradle.kts").writeText("plugins { id(\"com.android.application\"); kotlin(\"android\") }\nandroid { compileSdk = 35 }\n")
        root.resolve("src/main/kotlin/Lib.kt").apply { parentFile.mkdirs() }.writeText("fun f(x: Int): Boolean = x > 0\n")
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

    private fun createAdb(tmp: File, replays: File, recheck: String): File {
        val observations = (0..3).joinToString("\n") { "$it\t1\t7\t3\t0\t-1\t-1\t1\t\t\tfalse\tfalse\tAppTest.t" }
        val chunk = Base64.getEncoder().encodeToString(observations.toByteArray())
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
                    status tmt_chunks=1; status tmt_chunk_b64_0=$chunk; status tmt_done=true; echo 'OK (1 test)' ;;
                  *"tmt_mode replay"*)
                    echo "${'$'}2" >> '${replays.path}'
                    if [ "${'$'}(wc -l < '${replays.path}')" -eq 1 ]; then exec sleep 60; fi
                    $recheckAction ;;
                esac
                """.trimIndent() + "\n",
            )
            setExecutable(true)
        }
    }
}
