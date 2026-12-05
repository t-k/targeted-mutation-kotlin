package tmt.kotlin.campaign

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.cli.CliApp
import tmt.kotlin.runner.ProcessRunner
import tmt.kotlin.runner.ProjectDiscovery
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Path

class InitialEtaAndScopeDiagnosticsPictTest {

    @Test
    fun `all seed rows exist in initial-eta-and-scope-diagnostics PICT table`() {
        val tsv = File("verification/pict/initial-eta-and-scope-diagnostics.tsv").readLines().filter { it.isNotBlank() }
        val seed = File("verification/pict/initial-eta-and-scope-diagnostics.seed.tsv").readLines().filter { it.isNotBlank() }
        assertTrue(tsv.size > 1, "PICT table must have data rows")
        val rowSet = tsv.drop(1).toSet()
        for (s in seed.drop(1)) {
            assertTrue(s in rowSet, "Seed row missing from PICT table: $s")
        }
    }

    @Test
    fun `execute all initial-eta-and-scope-diagnostics PICT combinations`(@TempDir tempDir: Path) {
        val lines = File("verification/pict/initial-eta-and-scope-diagnostics.tsv").readLines().filter { it.isNotBlank() }
        val header = lines.first().split('\t')
        assertEquals(
            listOf("OutputMode", "EvalPhase", "BaselineSec", "IncludeScope", "LinesScope"),
            header,
        )

        val sharedProject = createMultiModuleProject(tempDir.resolve("shared-project").toFile())
        val sharedGitProject = createGitProjectWithEmptyDiff(tempDir.resolve("git-project").toFile())

        for ((idx, raw) in lines.drop(1).withIndex()) {
            val cols = raw.split('\t')
            val outputMode = cols[0]
            val evalPhase = cols[1]
            val baselineSec = cols[2]
            val includeScope = cols[3]
            val linesScope = cols[4]

            verifyInitialEtaFormatting(outputMode, evalPhase, baselineSec, idx)
            verifyIncludeScope(sharedProject, includeScope, idx)
            verifyLinesScope(sharedProject, sharedGitProject, linesScope, idx)
        }
    }

    private fun verifyInitialEtaFormatting(
        outputMode: String,
        evalPhase: String,
        baselineSec: String,
        idx: Int,
    ) {
        val baselineMs = when (baselineSec) {
            "zero_ms" -> 0L
            "sub_minute" -> 1_500L
            "minutes" -> 45_000L
            "hours" -> 120_000L
            else -> error("Unknown BaselineSec: $baselineSec")
        }
        val pendingCount = if (evalPhase == "zero_pending") 0 else 60
        val phaseLabel = when (evalPhase) {
            "probe_worker", "probe_gradle" -> "probe"
            "source_replay" -> "source-replay"
            "android_e2e" -> "android-e2e"
            "zero_pending" -> "probe"
            else -> error("Unknown EvalPhase: $evalPhase")
        }
        val parallelism = when (evalPhase) {
            "probe_worker" -> 4
            "probe_gradle" -> 1
            "source_replay" -> 2
            "android_e2e" -> 2
            "zero_pending" -> 1
            else -> 1
        }
        val parallelismLabel = if (evalPhase == "android_e2e") "devices" else "jobs"
        val quiet = outputMode == "quiet" || outputMode == "quiet_and_progress"

        val formatted = CampaignEngine.formatInitialEtaNotice(
            pendingCount = pendingCount,
            phaseLabel = phaseLabel,
            parallelism = parallelism,
            parallelismLabel = parallelismLabel,
            baselineDurationMs = baselineMs,
        )
        if (evalPhase == "zero_pending") {
            assertNull(formatted, "Row $idx: zero_pending must not produce an ETA notice")
            return
        }
        assertNotNull(formatted, "Row $idx: expected ETA notice")
        val msg = formatted!!
        assertTrue(msg.startsWith("[tmt] evaluating $pendingCount $phaseLabel mutant(s)"), "Row $idx: $msg")
        assertTrue(msg.contains("$parallelismLabel=$parallelism"), "Row $idx: $msg")
        assertTrue(msg.contains("est. ~"), "Row $idx: $msg")

        when (baselineSec) {
            "zero_ms" -> assertTrue(msg.contains("est. ~0.0s"), "Row $idx: $msg")
            "sub_minute" -> {
                if (evalPhase == "probe_worker") {
                    assertTrue(msg.contains("est. ~22.5s"), "Row $idx: $msg")
                } else if (evalPhase == "probe_gradle") {
                    assertTrue(msg.contains("est. ~1m30s"), "Row $idx: $msg")
                } else {
                    assertTrue(msg.contains("est. ~45.0s"), "Row $idx: $msg")
                }
            }
            "minutes" -> assertTrue(msg.contains("m") || msg.contains("h"), "Row $idx: $msg")
            "hours" -> {
                if (evalPhase == "probe_worker") {
                    assertTrue(msg.contains("est. ~30m00s"), "Row $idx: $msg")
                } else {
                    assertTrue(msg.contains("h"), "Row $idx: $msg")
                }
            }
        }

        // Verify quiet suppression contract through CampaignEngine.emitInitialEta
        val emitted = mutableListOf<String>()
        val opts = CampaignOptions(
            rootDir = File("."),
            quiet = quiet,
            statusCallback = { emitted.add(it) },
        )
        CampaignEngine.emitInitialEta(
            options = opts,
            pendingCount = pendingCount,
            phaseLabel = phaseLabel,
            parallelism = parallelism,
            parallelismLabel = parallelismLabel,
            baselineDurationMs = baselineMs,
        )
        if (quiet) {
            assertTrue(emitted.isEmpty(), "Row $idx: quiet mode must suppress initial ETA")
        } else {
            assertEquals(listOf(msg), emitted, "Row $idx: non-quiet mode must emit initial ETA")
        }
    }

    private fun verifyIncludeScope(projectDir: File, includeScope: String, idx: Int) {
        when (includeScope) {
            "none" -> {
                val proj = ProjectDiscovery.discover(rootDir = projectDir)
                assertEquals(2, proj.kotlinSourceFiles.size, "Row $idx")
            }
            "single_match" -> {
                val proj = ProjectDiscovery.discover(
                    rootDir = projectDir,
                    includeGlobs = listOf("core/src/main/kotlin/Core.kt"),
                    requireEachIncludeMatch = true,
                )
                assertEquals(1, proj.kotlinSourceFiles.size, "Row $idx")
            }
            "single_unmatched" -> {
                val ex = assertThrows(IllegalArgumentException::class.java) {
                    ProjectDiscovery.discover(
                        rootDir = projectDir,
                        includeGlobs = listOf("core/src/main/kotlin/Missing.kt"),
                        requireEachIncludeMatch = true,
                    )
                }
                assertTrue(ex.message!!.contains("Missing.kt"), "Row $idx: ${ex.message}")
            }
            "multi_partial_unmatched" -> {
                val ex = assertThrows(IllegalArgumentException::class.java) {
                    ProjectDiscovery.discover(
                        rootDir = projectDir,
                        includeGlobs = listOf("core/src/main/kotlin/Core.kt", "core/src/main/kotlin/Typo.kt"),
                        requireEachIncludeMatch = true,
                    )
                }
                assertTrue(ex.message!!.contains("Typo.kt"), "Row $idx: ${ex.message}")
                assertFalse(ex.message!!.contains("Core.kt"), "Row $idx: only unmatched pattern should be listed: ${ex.message}")
            }
            "dot_slash_match" -> {
                val proj = ProjectDiscovery.discover(
                    rootDir = projectDir,
                    includeGlobs = listOf("./core/src/main/kotlin/Core.kt"),
                    requireEachIncludeMatch = true,
                )
                assertEquals(1, proj.kotlinSourceFiles.size, "Row $idx")
            }
            "java_only_unmatched" -> {
                val ex = assertThrows(IllegalArgumentException::class.java) {
                    ProjectDiscovery.discover(
                        rootDir = projectDir,
                        includeGlobs = listOf("core/src/main/java/Legacy.java"),
                        requireEachIncludeMatch = true,
                    )
                }
                assertTrue(ex.message!!.contains("Java sources are not mutated"), "Row $idx: ${ex.message}")
            }
            "config_multi_partial_module" -> {
                // .tmt.toml lists both modules, while --module :core only discovers :core -> allowed when requireEachIncludeMatch=false
                val proj = ProjectDiscovery.discover(
                    rootDir = projectDir,
                    modulePath = ":core",
                    includeGlobs = listOf("core/src/main/kotlin/**", "app/src/main/kotlin/**"),
                    requireEachIncludeMatch = false,
                )
                assertEquals(1, proj.kotlinSourceFiles.size, "Row $idx")
            }
            else -> error("Unknown IncludeScope: $includeScope")
        }
    }

    private fun verifyLinesScope(projectDir: File, gitProjectDir: File, linesScope: String, idx: Int) {
        val outBuf = ByteArrayOutputStream()
        val errBuf = ByteArrayOutputStream()
        when (linesScope) {
            "none" -> {
                val rc = CliApp.run(
                    arrayOf("list", "--root", projectDir.absolutePath),
                    PrintStream(outBuf),
                    PrintStream(errBuf),
                )
                assertEquals(0, rc, "Row $idx: ${errBuf}")
            }
            "valid_match" -> {
                val rc = CliApp.run(
                    arrayOf("list", "--root", projectDir.absolutePath, "--lines", "core/src/main/kotlin/Core.kt:1-1"),
                    PrintStream(outBuf),
                    PrintStream(errBuf),
                )
                assertEquals(0, rc, "Row $idx: $errBuf")
                assertTrue(outBuf.toString().contains("Core.kt"), "Row $idx: $outBuf")
            }
            "unmatched_typo" -> {
                val rc = CliApp.run(
                    arrayOf("list", "--root", projectDir.absolutePath, "--lines", "core/src/main/kotlin/CoreTypo.kt:1-5"),
                    PrintStream(outBuf),
                    PrintStream(errBuf),
                )
                assertEquals(1, rc, "Row $idx")
                assertTrue(errBuf.toString().contains("did not match"), "Row $idx: $errBuf")
            }
            "unmatched_java" -> {
                val rc = CliApp.run(
                    arrayOf("list", "--root", projectDir.absolutePath, "--lines", "core/src/main/java/Legacy.java:1-3"),
                    PrintStream(outBuf),
                    PrintStream(errBuf),
                )
                assertEquals(1, rc, "Row $idx")
                assertTrue(errBuf.toString().contains("Java sources are not mutated"), "Row $idx: $errBuf")
            }
            "valid_with_empty_since" -> {
                val rc = CliApp.run(
                    arrayOf("list", "--root", gitProjectDir.absolutePath, "--since", "HEAD", "--lines", "src/main/kotlin/Sample.kt:1-1"),
                    PrintStream(outBuf),
                    PrintStream(errBuf),
                )
                assertEquals(0, rc, "Row $idx: $errBuf")
                assertTrue(outBuf.toString().contains("0 candidates"), "Row $idx: $outBuf")
            }
            "out_of_bounds" -> {
                val rc = CliApp.run(
                    arrayOf("list", "--root", projectDir.absolutePath, "--lines", "core/src/main/kotlin/Core.kt:999"),
                    PrintStream(outBuf),
                    PrintStream(errBuf),
                )
                assertEquals(1, rc, "Row $idx")
                assertTrue(errBuf.toString().contains("out of bounds"), "Row $idx: $errBuf")
            }
            else -> error("Unknown LinesScope: $linesScope")
        }
    }

    private fun createMultiModuleProject(root: File): File {
        root.mkdirs()
        File(root, "settings.gradle.kts").writeText("rootProject.name = \"multi\"\ninclude(\":core\", \":app\")\n")
        File(root, "build.gradle.kts").writeText("")
        File(root, "core/build.gradle.kts").apply {
            parentFile.mkdirs()
            writeText("plugins { kotlin(\"jvm\") }\n")
        }
        File(root, "core/src/main/kotlin/Core.kt").apply {
            parentFile.mkdirs()
            writeText("fun isEligible(n: Int): Boolean = n >= 10\n")
        }
        File(root, "core/src/main/java/Legacy.java").apply {
            parentFile.mkdirs()
            writeText("public class Legacy { public static boolean ok(int n) { return n >= 10; } }\n")
        }
        File(root, "app/build.gradle.kts").apply {
            parentFile.mkdirs()
            writeText("plugins { kotlin(\"jvm\") }\n")
        }
        File(root, "app/src/main/kotlin/App.kt").apply {
            parentFile.mkdirs()
            writeText("fun isAdult(age: Int): Boolean = age >= 18\n")
        }
        return root
    }

    private fun createGitProjectWithEmptyDiff(root: File): File {
        root.mkdirs()
        File(root, "settings.gradle.kts").writeText("rootProject.name = \"git-empty\"\n")
        File(root, "build.gradle.kts").writeText("plugins { kotlin(\"jvm\") }\n")
        File(root, "src/main/kotlin/Sample.kt").apply {
            parentFile.mkdirs()
            writeText("fun check(x: Int): Boolean = x >= 5\n")
        }
        assertEquals(0, ProcessRunner.run(listOf("git", "init", "-q"), root, timeoutSeconds = 15L).exitCode)
        assertEquals(0, ProcessRunner.run(listOf("git", "config", "user.email", "t@example.com"), root, timeoutSeconds = 15L).exitCode)
        assertEquals(0, ProcessRunner.run(listOf("git", "config", "user.name", "Test"), root, timeoutSeconds = 15L).exitCode)
        assertEquals(0, ProcessRunner.run(listOf("git", "add", "."), root, timeoutSeconds = 15L).exitCode)
        assertEquals(0, ProcessRunner.run(listOf("git", "commit", "--no-gpg-sign", "-q", "-m", "init"), root, timeoutSeconds = 15L).exitCode)
        return root
    }
}
