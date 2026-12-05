package tmt.kotlin.campaign

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.cli.CliApp
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Path

class InitialEtaAndScopeDiagnosticsTest {

    @Test
    fun `formatEtaDuration handles seconds, minutes, hours, and non-finite boundaries`() {
        assertEquals("0.0s", CampaignEngine.formatEtaDuration(-5.0))
        assertEquals("0.0s", CampaignEngine.formatEtaDuration(Double.NaN))
        assertEquals("0.0s", CampaignEngine.formatEtaDuration(Double.POSITIVE_INFINITY))
        assertEquals("0.0s", CampaignEngine.formatEtaDuration(0.0))
        assertEquals("12.3s", CampaignEngine.formatEtaDuration(12.34))
        assertEquals("59.9s", CampaignEngine.formatEtaDuration(59.94))
        assertEquals("1m00s", CampaignEngine.formatEtaDuration(59.95))
        assertEquals("1m00s", CampaignEngine.formatEtaDuration(60.0))
        assertEquals("2m05s", CampaignEngine.formatEtaDuration(125.0))
        assertEquals("59m59s", CampaignEngine.formatEtaDuration(3599.4))
        assertEquals("1h00m", CampaignEngine.formatEtaDuration(3599.5))
        assertEquals("1h00m", CampaignEngine.formatEtaDuration(3600.0))
        assertEquals("2h01m", CampaignEngine.formatEtaDuration(7265.0))
    }

    @Test
    fun `formatInitialEtaNotice clamps parallelism to pending count and handles wave prefix`() {
        assertNull(
            CampaignEngine.formatInitialEtaNotice(
                pendingCount = 0,
                phaseLabel = "probe",
                parallelism = 4,
                baselineDurationMs = 2000L,
            ),
        )
        val clamped = CampaignEngine.formatInitialEtaNotice(
            pendingCount = 2,
            phaseLabel = "source-replay",
            parallelism = 8,
            baselineDurationMs = 3000L,
        )
        assertEquals(
            "[tmt] evaluating 2 source-replay mutant(s) (jobs=2, baseline=3.00s, est. ~3.0s)...",
            clamped,
        )
        val waved = CampaignEngine.formatInitialEtaNotice(
            pendingCount = 10,
            phaseLabel = "probe",
            parallelism = 2,
            baselineDurationMs = 1500L,
            wavePrefix = "Wave 2",
        )
        assertEquals(
            "[tmt] Wave 2: evaluating 10 probe mutant(s) (jobs=2, baseline=1.50s, est. ~7.5s for this wave)...",
            waved,
        )
        // Partial final batch must round up via ceil(pending / jobs), not underestimate
        val threeByTwo = CampaignEngine.formatInitialEtaNotice(
            pendingCount = 3,
            phaseLabel = "source-replay",
            parallelism = 2,
            baselineDurationMs = 10_000L,
        )
        assertEquals(
            "[tmt] evaluating 3 source-replay mutant(s) (jobs=2, baseline=10.00s, est. ~20.0s)...",
            threeByTwo,
        )
        val fiveByFour = CampaignEngine.formatInitialEtaNotice(
            pendingCount = 5,
            phaseLabel = "probe",
            parallelism = 4,
            baselineDurationMs = 10_000L,
        )
        assertEquals(
            "[tmt] evaluating 5 probe mutant(s) (jobs=4, baseline=10.00s, est. ~20.0s)...",
            fiveByFour,
        )
    }

    @Test
    fun `CLI rejects partial unmatched --include while allowing multi-module config include`(@TempDir tmp: Path) {
        val root = tmp.toFile()
        File(root, "settings.gradle.kts").writeText("rootProject.name = \"demo\"\ninclude(\":core\", \":app\")\n")
        File(root, "build.gradle.kts").writeText("")
        File(root, ".tmt.toml").writeText("include = [\"core/src/main/kotlin/**\", \"app/src/main/kotlin/**\"]\n")
        File(root, "core/build.gradle.kts").apply {
            parentFile.mkdirs()
            writeText("plugins { kotlin(\"jvm\") }\n")
        }
        File(root, "core/src/main/kotlin/Core.kt").apply {
            parentFile.mkdirs()
            writeText("fun ok(n: Int): Boolean = n >= 10\n")
        }
        File(root, "app/build.gradle.kts").apply {
            parentFile.mkdirs()
            writeText("plugins { kotlin(\"jvm\") }\n")
        }
        File(root, "app/src/main/kotlin/App.kt").apply {
            parentFile.mkdirs()
            writeText("fun ok2(n: Int): Boolean = n >= 20\n")
        }

        // 1. CLI with one valid and one typo --include fails fast with exit 1
        val out1 = ByteArrayOutputStream()
        val err1 = ByteArrayOutputStream()
        val rc1 = CliApp.run(
            arrayOf(
                "list",
                "--root", root.absolutePath,
                "--include", "./core/src/main/kotlin/Core.kt",
                "--include", "core/src/main/kotlin/DoesNotExist.kt",
            ),
            PrintStream(out1),
            PrintStream(err1),
        )
        assertEquals(1, rc1)
        assertTrue(err1.toString().contains("DoesNotExist.kt"), "stderr=$err1")
        assertFalse(err1.toString().contains("Core.kt"), "stderr=$err1")

        // 2. CLI with ./-prefixed valid --include succeeds
        val out2 = ByteArrayOutputStream()
        val err2 = ByteArrayOutputStream()
        val rc2 = CliApp.run(
            arrayOf("list", "--root", root.absolutePath, "--include", "./core/src/main/kotlin/Core.kt"),
            PrintStream(out2),
            PrintStream(err2),
        )
        assertEquals(0, rc2, "stderr=$err2")
        assertTrue(out2.toString().contains("Core.kt"))

        // 3. Config-based multi-module include with --module :core succeeds even though app/** doesn't match :core
        val out3 = ByteArrayOutputStream()
        val err3 = ByteArrayOutputStream()
        val rc3 = CliApp.run(
            arrayOf("list", "--root", root.absolutePath, "--module", ":core"),
            PrintStream(out3),
            PrintStream(err3),
        )
        assertEquals(0, rc3, "stderr=$err3")
        assertTrue(out3.toString().contains("Core.kt"))

        // 4. Valid --include excluded by --exclude yields clean 0 candidates (exit 0)
        val out4 = ByteArrayOutputStream()
        val err4 = ByteArrayOutputStream()
        val rc4 = CliApp.run(
            arrayOf(
                "list",
                "--root", root.absolutePath,
                "--include", "core/src/main/kotlin/Core.kt",
                "--exclude", "core/src/main/kotlin/Core.kt",
            ),
            PrintStream(out4),
            PrintStream(err4),
        )
        assertEquals(0, rc4, "stderr=$err4")
        assertTrue(out4.toString().contains("0 candidates"), "stdout=$out4")

        // 5. Excluded valid --include combined with another unmatched CLI --include still exits 1
        val out5 = ByteArrayOutputStream()
        val err5 = ByteArrayOutputStream()
        val rc5 = CliApp.run(
            arrayOf(
                "list",
                "--root", root.absolutePath,
                "--include", "core/src/main/kotlin/Core.kt",
                "--include", "core/src/main/kotlin/Ghost.kt",
                "--exclude", "core/src/main/kotlin/Core.kt",
            ),
            PrintStream(out5),
            PrintStream(err5),
        )
        assertEquals(1, rc5)
        assertTrue(err5.toString().contains("Ghost.kt"), "stderr=$err5")

        // 6. Control characters / ANSI escapes in unmatched --include and --lines are sanitized on stderr
        // Use valid glob syntax (no unclosed '[') so the test exercises the unmatched --include diagnostic path itself.
        val out6 = ByteArrayOutputStream()
        val err6 = ByteArrayOutputStream()
        val rc6 = CliApp.run(
            arrayOf("list", "--root", root.absolutePath, "--include", "bad\u001b7\u009b31m\npath.kt"),
            PrintStream(out6),
            PrintStream(err6),
        )
        assertEquals(1, rc6)
        val err6Text = err6.toString()
        assertTrue(err6Text.contains("No Kotlin source files matched --include pattern(s):"), "Expected unmatched include diagnostic, got: $err6Text")
        assertFalse(err6Text.contains("\u001b"), "ESC must be stripped: $err6Text")
        assertFalse(err6Text.contains("\u009b"), "8-bit CSI must be stripped: $err6Text")
        assertEquals(1, err6Text.trim().lines().size, "Error diagnostic must stay single-line: $err6Text")

        val out7 = ByteArrayOutputStream()
        val err7 = ByteArrayOutputStream()
        val rc7 = CliApp.run(
            arrayOf("list", "--root", root.absolutePath, "--lines", "bad\u001b[31m\npath.kt:1"),
            PrintStream(out7),
            PrintStream(err7),
        )
        assertEquals(1, rc7)
        val err7Text = err7.toString()
        assertTrue(err7Text.contains("did not match any discovered Kotlin source file"), "Expected unmatched lines diagnostic, got: $err7Text")
        assertFalse(err7Text.contains("\u001b"), "ANSI escape must be stripped: $err7Text")
        assertEquals(1, err7Text.trim().lines().size, "Error diagnostic must stay single-line: $err7Text")
    }

    @Test
    fun `CLI prints initial ETA to stderr by default and suppresses it with --quiet on real Gradle analyze`(@TempDir tmp: Path) {
        val projectDir = createRealGradleProject(tmp.toFile())

        // 0. Default (no --progress, no --quiet) probe run prints initial ETA to stderr and valid JSON to stdout
        val outDefault = ByteArrayOutputStream()
        val errDefault = ByteArrayOutputStream()
        val rcDefault = CliApp.run(
            arrayOf("analyze", "--root", projectDir.absolutePath, "--format", "json"),
            PrintStream(outDefault),
            PrintStream(errDefault),
        )
        assertEquals(0, rcDefault, "Expected exit 0, stderr=$errDefault, stdout=$outDefault")
        val errDefaultText = errDefault.toString()
        assertTrue(
            errDefaultText.contains("[tmt] evaluating") && errDefaultText.contains("probe mutant(s)") && errDefaultText.contains("est. ~"),
            "Expected initial probe ETA on stderr by default, got: $errDefaultText",
        )
        assertFalse(
            errDefaultText.contains("[tmt] Running baseline/trace"),
            "Did not expect live progress without --progress, got: $errDefaultText",
        )
        assertTrue(outDefault.toString().trim().startsWith("{"), "Expected JSON on stdout, got: $outDefault")

        // 1. --progress prints both live progress and initial ETA to stderr
        val outProbe = ByteArrayOutputStream()
        val errProbe = ByteArrayOutputStream()
        val rcProbe = CliApp.run(
            arrayOf("analyze", "--root", projectDir.absolutePath, "--progress", "--format", "json"),
            PrintStream(outProbe),
            PrintStream(errProbe),
        )
        assertEquals(0, rcProbe, "Expected exit 0, stderr=$errProbe, stdout=$outProbe")
        val errProbeText = errProbe.toString()
        assertTrue(
            errProbeText.contains("[tmt] evaluating") && errProbeText.contains("probe mutant(s)") && errProbeText.contains("est. ~"),
            "Expected initial probe ETA on stderr, got: $errProbeText",
        )
        assertTrue(
            errProbeText.contains("[tmt] Running baseline/trace"),
            "Expected live progress output with --progress, got: $errProbeText",
        )

        // 2. --quiet and -q suppress both initial ETA and live progress even when --progress is also passed
        for (quietFlag in listOf("--quiet", "-q")) {
            val outQuiet = ByteArrayOutputStream()
            val errQuiet = ByteArrayOutputStream()
            val rcQuiet = CliApp.run(
                arrayOf("analyze", "--root", projectDir.absolutePath, quietFlag, "--progress", "--format", "json"),
                PrintStream(outQuiet),
                PrintStream(errQuiet),
            )
            assertEquals(0, rcQuiet, "Expected exit 0 with $quietFlag, stderr=$errQuiet")
            assertFalse(
                errQuiet.toString().contains("[tmt]"),
                "Expected $quietFlag to suppress initial ETA and progress, got: $errQuiet",
            )
        }

        // 3. --source-only prints source-replay ETA to stderr
        val outSrc = ByteArrayOutputStream()
        val errSrc = ByteArrayOutputStream()
        val rcSrc = CliApp.run(
            arrayOf("analyze", "--root", projectDir.absolutePath, "--source-only", "--format", "json"),
            PrintStream(outSrc),
            PrintStream(errSrc),
        )
        assertTrue(rcSrc == 0 || rcSrc == 2, "Expected completed run (0 or 2), got $rcSrc, stderr=$errSrc")
        val errSrcText = errSrc.toString()
        assertTrue(
            errSrcText.contains("[tmt] evaluating") && errSrcText.contains("source-replay mutant(s)") && errSrcText.contains("est. ~"),
            "Expected initial source-replay ETA on stderr, got: $errSrcText",
        )
    }

    private fun createRealGradleProject(parent: File): File {
        val dir = File(parent, "eta-demo").apply { mkdirs() }
        // Copy repository Gradle Wrapper so the test does not depend on `gradle` being on PATH.
        val repoRoot = File(".").canonicalFile
        val gradlewSrc = File(repoRoot, "gradlew")
        if (gradlewSrc.isFile) {
            val dst = File(dir, "gradlew")
            gradlewSrc.copyTo(dst, overwrite = true)
            dst.setExecutable(true)
        }
        val gradlewBatSrc = File(repoRoot, "gradlew.bat")
        if (gradlewBatSrc.isFile) {
            gradlewBatSrc.copyTo(File(dir, "gradlew.bat"), overwrite = true)
        }
        val wrapperDirSrc = File(repoRoot, "gradle/wrapper")
        if (wrapperDirSrc.isDirectory) {
            wrapperDirSrc.copyRecursively(File(dir, "gradle/wrapper"), overwrite = true)
        }
        File(dir, "settings.gradle.kts").writeText("rootProject.name = \"eta-demo\"\n")
        File(dir, "build.gradle.kts").writeText(
            """
            plugins {
                kotlin("jvm") version "2.0.21"
            }
            repositories {
                mavenCentral()
            }
            dependencies {
                testImplementation(platform("org.junit:junit-bom:5.11.4"))
                testImplementation("org.junit.jupiter:junit-jupiter")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
            }
            tasks.test {
                useJUnitPlatform()
            }
            """.trimIndent() + "\n",
        )
        File(dir, "src/main/kotlin/demo/Bounds.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                package demo

                fun isHigh(x: Int): Boolean = x >= 10
                """.trimIndent() + "\n",
            )
        }
        File(dir, "src/test/kotlin/demo/BoundsTest.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                package demo

                import org.junit.jupiter.api.Assertions.assertFalse
                import org.junit.jupiter.api.Assertions.assertTrue
                import org.junit.jupiter.api.Test

                class BoundsTest {
                    @Test
                    fun boundary() {
                        assertFalse(isHigh(9))
                        assertTrue(isHigh(10))
                    }
                }
                """.trimIndent() + "\n",
            )
        }
        return dir
    }
}
