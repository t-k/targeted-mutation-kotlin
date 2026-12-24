package tmt.kotlin.cli

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tmt.kotlin.campaign.CampaignEngine
import tmt.kotlin.campaign.CampaignOptions
import tmt.kotlin.campaign.MAX_TIMEOUT_SECONDS
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream

/** A zero or overflowing limit would expire at once and turn every mutant into a timeout. */
class TimeoutRangeTest {
    @ParameterizedTest
    @ValueSource(longs = [0, -1, Long.MIN_VALUE, MAX_TIMEOUT_SECONDS + 1, 9_223_372_037, Long.MAX_VALUE])
    fun `out-of-range timeouts stop the run before Gradle starts`(seconds: Long, @TempDir root: File) {
        createProject(root)
        for (option in listOf("--timeout", "--build-timeout")) {
            for (command in listOf("analyze", "list")) {
                val (code, err) = run(root, command, option, "$seconds")
                assertEquals(1, code, err)
                assertTrue("$option must be between 1 and $MAX_TIMEOUT_SECONDS seconds, got $seconds" in err, err)
            }
        }
        // The Gradle plugin and other callers pass options directly.
        val options = CampaignOptions(rootDir = root)
        for (invalid in listOf(options.copy(timeoutSeconds = seconds), options.copy(buildTimeoutSeconds = seconds))) {
            assertThrows(IllegalArgumentException::class.java) { CampaignEngine().run(invalid) }
        }
        for (key in listOf("timeout", "build_timeout")) {
            root.resolve("tmt.toml").writeText("$key = $seconds\n")
            val (code, err) = run(root, "analyze")
            assertEquals(1, code, err)
            assertTrue("tmt.toml:1" in err && key in err, err)
        }
        assertFalse(root.resolve("gradle-started").exists())
    }

    @Test
    fun `both ends of the range are accepted`(@TempDir root: File) {
        createProject(root)
        for (seconds in listOf(1L, MAX_TIMEOUT_SECONDS)) {
            val (code, err) = run(root, "list", "--timeout", "$seconds", "--build-timeout", "$seconds")
            assertEquals(0, code, err)
            assertEquals(seconds, ConfigLoader.parse("timeout = $seconds\n").timeoutSeconds)
        }
    }

    private fun createProject(root: File) {
        root.resolve("settings.gradle.kts").writeText("rootProject.name = \"demo\"\n")
        root.resolve("build.gradle.kts").writeText("plugins { kotlin(\"jvm\") }\n")
        root.resolve("gradlew").apply { writeText("#!/bin/sh\ntouch '${root.path}/gradle-started'\nexit 1\n") }.setExecutable(true)
        root.resolve("src/main/kotlin/Lib.kt").apply { parentFile.mkdirs() }.writeText("fun f(x: Int): Boolean = x > 0\n")
    }

    private fun run(root: File, vararg args: String): Pair<Int, String> {
        val err = ByteArrayOutputStream()
        val all = arrayOf(args.first(), "--root", root.path, *args.drop(1).toTypedArray())
        return CliApp.run(all, PrintStream(ByteArrayOutputStream()), PrintStream(err), workingDir = root) to err.toString(Charsets.UTF_8)
    }
}
