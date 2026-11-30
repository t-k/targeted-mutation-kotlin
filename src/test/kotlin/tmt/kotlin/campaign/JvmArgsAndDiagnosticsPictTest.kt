package tmt.kotlin.campaign

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import tmt.kotlin.cli.CliApp
import tmt.kotlin.cli.ConfigLoader
import tmt.kotlin.runner.AndroidE2ERunner
import tmt.kotlin.runner.DiscoveredProject
import tmt.kotlin.runner.GradleTestRunner
import tmt.kotlin.runner.PersistentWorkerPool
import tmt.kotlin.runner.ProjectKind
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files

class JvmArgsAndDiagnosticsPictTest {
    private data class PictRow(
        val jvmArgsSource: String,
        val runnerMode: String,
        val driftHintExample: String,
        val checkpointInvalidation: String,
    )

    private fun loadPictRows(): List<PictRow> {
        val file = File("verification/pict/jvm-args-and-diagnostics.tsv")
        assertTrue(file.isFile, "Missing PICT table: ${file.absolutePath}")
        return file.readLines()
            .drop(1)
            .filter { it.isNotBlank() }
            .map { line ->
                val cols = line.split('\t')
                PictRow(
                    jvmArgsSource = cols[0].trim(),
                    runnerMode = cols[1].trim(),
                    driftHintExample = cols[2].trim(),
                    checkpointInvalidation = cols[3].trim(),
                )
            }
    }

    @TestFactory
    fun `PICT jvm-args-and-diagnostics combinations satisfy v0_2_6 invariants`(): List<DynamicTest> {
        val rows = loadPictRows()
        assertTrue(rows.size >= 30, "Expected at least 30 PICT rows, got ${rows.size}")

        return rows.mapIndexed { idx, row ->
            DynamicTest.dynamicTest(
                "row#${idx + 1}[jvmArgs=${row.jvmArgsSource},runner=${row.runnerMode},drift=${row.driftHintExample},cp=${row.checkpointInvalidation}]",
            ) {
                val resolvedArgs = verifyJvmArgsSource(row.jvmArgsSource)
                verifyRunnerMode(row.runnerMode, resolvedArgs)
                verifyDriftHintExample(row.driftHintExample)
                verifyCheckpointInvalidation(row.checkpointInvalidation, resolvedArgs)
            }
        }
    }

    private fun verifyJvmArgsSource(source: String): List<String> = when (source) {
        "none" -> {
            val cfg = ConfigLoader.parse("profile = \"targeted\"\n", runnerSection = "jvm")
            assertEquals(emptyList<String>(), cfg.jvmArgs)
            assertTrue(cfg.warnings.isEmpty())
            emptyList()
        }
        "config_top" -> {
            val cfg = ConfigLoader.parse(
                "jvm_args = [\"-Djqwik.database=\", \"-Xmx1g\"]\n",
                runnerSection = "jvm",
            )
            assertEquals(listOf("-Djqwik.database=", "-Xmx1g"), cfg.jvmArgs)
            assertTrue(cfg.warnings.isEmpty(), "Unexpected warnings: ${cfg.warnings}")
            cfg.jvmArgs
        }
        "config_section" -> {
            val cfg = ConfigLoader.parse(
                """
                jvm_args = ["-Dcommon=1"]
                [jvm]
                jvm_args = ["-Djqwik.tries.default=50"]
                """.trimIndent() + "\n",
                runnerSection = "jvm",
            )
            assertEquals(listOf("-Dcommon=1", "-Djqwik.tries.default=50"), cfg.jvmArgs)
            assertTrue(cfg.warnings.isEmpty(), "Unexpected warnings: ${cfg.warnings}")
            cfg.jvmArgs
        }
        "cli_only" -> {
            val validated = ConfigLoader.validateJvmArgs(listOf("-Dkotest.proptest.default.iteration.count=25"))
            assertEquals(listOf("-Dkotest.proptest.default.iteration.count=25"), validated)
            validated
        }
        "config_and_cli" -> {
            val cfg = ConfigLoader.parse("jvm_args = [\"-Dprop=from-config\"]\n", runnerSection = "jvm")
            val merged = ConfigLoader.validateJvmArgs(cfg.jvmArgs + listOf("-Dprop=from-cli"))
            // CLI args must come after config args so last-wins JVM flags (-D, -Xmx) prioritize CLI
            assertEquals(listOf("-Dprop=from-config", "-Dprop=from-cli"), merged)
            merged
        }
        "invalid_control_char" -> {
            assertThrows(IllegalArgumentException::class.java) {
                ConfigLoader.validateJvmArgs(listOf("-Dbad=line1\nline2"))
            }
            assertThrows(IllegalArgumentException::class.java) {
                ConfigLoader.validateJvmArgs(listOf("-Dbad=null\u0000byte"))
            }
            assertThrows(IllegalArgumentException::class.java) {
                ConfigLoader.validateJvmArgs(listOf("   "))
            }
            emptyList()
        }
        else -> error("Unknown JvmArgsSource: $source")
    }

    private fun verifyRunnerMode(mode: String, jvmArgs: List<String>) {
        when (mode) {
            "persistent_worker" -> {
                val cmd = PersistentWorkerPool.buildWorkerCommand(
                    javaExecutable = "/usr/bin/java",
                    classpath = "/tmp/classes",
                    jvmArgs = jvmArgs,
                )
                assertEquals("/usr/bin/java", cmd.first())
                assertTrue(cmd.contains("-XX:TieredStopAtLevel=1"))
                val cpIdx = cmd.indexOf("-cp")
                assertTrue(cpIdx > 0)
                for (arg in jvmArgs) {
                    val idx = cmd.indexOf(arg)
                    assertTrue(idx in 1 until cpIdx, "Expected JVM arg '$arg' before -cp in $cmd")
                }
            }
            "gradle_rerun" -> {
                val tmp = Files.createTempDirectory("tmt-pict-gradle-jvm-").toFile()
                try {
                    val runner = GradleTestRunner(
                        snapshotDir = tmp,
                        gradleExecutable = "./gradlew",
                        testTask = "test",
                        jvmArgs = jvmArgs,
                    )
                    var capturedPath: String? = null
                    runner.withJvmArgsEnv { env ->
                        val path = env["TMT_KOTLIN_JVM_ARGS_FILE"]
                        if (jvmArgs.isEmpty()) {
                            assertEquals("", path, "Empty jvmArgs must explicitly clear inherited TMT_KOTLIN_JVM_ARGS_FILE")
                        } else {
                            assertTrue(!path.isNullOrBlank())
                            capturedPath = path
                            val lines = File(path!!).readLines()
                            assertEquals(jvmArgs, lines)
                        }
                    }
                    if (capturedPath != null) {
                        assertFalse(File(capturedPath!!).exists(), "Temporary jvm-args file must be cleaned up after run")
                    }
                } finally {
                    tmp.deleteRecursively()
                }
            }
            "android_e2e_clear_timeout" -> {
                val detail = CampaignEngine.formatAndroidE2EClearDataDetail(
                    clearDataTimedOut = true,
                    clearDataMs = 30_120L,
                    exitCode = -1,
                    killGraceSeconds = 5L,
                    forcedKill = true,
                )
                assertTrue(
                    detail.startsWith("Android E2E pm clear timed out after ${AndroidE2ERunner.CLEAR_DATA_TIMEOUT_SECONDS}s"),
                    "Effective timeout limit must lead the detail: $detail",
                )
                assertTrue(detail.contains("phase=clear_data"))
                assertTrue(detail.contains("elapsed=30.1s"))
                assertTrue(detail.contains("forced_kill=true"))
            }
            "android_e2e_clear_failed" -> {
                val detail = CampaignEngine.formatAndroidE2EClearDataDetail(
                    clearDataTimedOut = false,
                    clearDataMs = 450L,
                    exitCode = 1,
                    killGraceSeconds = 5L,
                    forcedKill = false,
                )
                assertTrue(detail.startsWith("Android E2E pm clear failed before replay"), detail)
                assertTrue(detail.contains("exit=1"), detail)
                assertFalse(detail.contains("timed out after"), detail)
            }
            "android_e2e_instrument_timeout" -> {
                val detail = CampaignEngine.formatAndroidE2ETimeoutDetail(
                    timeoutSeconds = 180L,
                    clearDataMs = 320L,
                    instrumentMs = 180_200L,
                    killGraceSeconds = 5L,
                    forcedKill = false,
                )
                assertTrue(detail.startsWith("Android E2E replay exceeded timeout (180s;"), detail)
                assertTrue(detail.contains("phase=instrument"), detail)
            }
            else -> error("Unknown RunnerMode: $mode")
        }
    }

    private fun verifyDriftHintExample(kind: String) {
        when (kind) {
            "no_drift" -> {
                val detail = CampaignEngine.formatInventoryDriftDetail(
                    baselineInventory = setOf("pkg.A.t1", "pkg.A.t2"),
                    actualInventory = setOf("pkg.A.t1"),
                )
                assertFalse(detail.contains("e.g."), detail)
            }
            "uuid_template" -> {
                val detail = CampaignEngine.formatInventoryDriftDetail(
                    baselineInventory = setOf("pkg.RoutesTest.route/6059dae8-1234-4abc-9def-0123456789ab"),
                    actualInventory = setOf("pkg.RoutesTest.route/9911aabb-5678-4def-8abc-fedcba987654"),
                )
                assertTrue(detail.contains("(e.g. pkg.RoutesTest.route/<UUID>)"), "Missing redacted UUID example: $detail")
            }
            "hex_template" -> {
                val detail = CampaignEngine.formatInventoryDriftDetail(
                    baselineInventory = setOf("pkg.TokenTest.verify[a1b2c3d4e5f6]"),
                    actualInventory = setOf("pkg.TokenTest.verify[9f8e7d6c5b4a]"),
                )
                assertTrue(detail.contains("(e.g. pkg.TokenTest.verify[<HEX>])"), "Missing redacted HEX example: $detail")
            }
            "numeric_template" -> {
                val detail = CampaignEngine.formatInventoryDriftDetail(
                    baselineInventory = setOf("pkg.ClockTest.run[ts=1732920001234]"),
                    actualInventory = setOf("pkg.ClockTest.run[ts=1732920009999]"),
                )
                assertTrue(detail.contains("(e.g. pkg.ClockTest.run[ts=<NUM>])"), "Missing redacted NUM example: $detail")
            }
            "fixed_counter" -> {
                val detail = CampaignEngine.formatInventoryDriftDetail(
                    baselineInventory = setOf("pkg.CalcTest.case1"),
                    actualInventory = setOf("pkg.CalcTest.case2"),
                )
                assertFalse(detail.contains("run-specific values"), detail)
                assertFalse(detail.contains("e.g."), detail)
            }
            else -> error("Unknown DriftHintExample: $kind")
        }
    }

    private fun verifyCheckpointInvalidation(mode: String, jvmArgs: List<String>) {
        val tmp = Files.createTempDirectory("tmt-pict-cp-").toFile()
        try {
            val project = DiscoveredProject(
                rootDir = tmp,
                kind = ProjectKind.JVM_GRADLE,
                gradleExecutable = "./gradlew",
                defaultTestTask = "test",
                modulePath = null,
                mainSourceRoot = File(tmp, "src/main/kotlin"),
                kotlinSourceFiles = emptyList(),
                testSourceFiles = emptyList(),
                projectName = "demo",
            )
            val engine = CampaignEngine()
            val (fp1, comp1) = engine.computeContextFingerprintAndComponents(
                project = project,
                options = CampaignOptions(rootDir = tmp, jvmArgs = jvmArgs),
                sourceTextByRel = emptyMap(),
            )
            val otherArgs = if (mode == "same_jvm_args") jvmArgs else jvmArgs + "-Ddifferent=1"
            val (fp2, comp2) = engine.computeContextFingerprintAndComponents(
                project = project,
                options = CampaignOptions(rootDir = tmp, jvmArgs = otherArgs),
                sourceTextByRel = emptyMap(),
            )
            if (mode == "same_jvm_args") {
                assertEquals(fp1, fp2)
                assertEquals(comp1["jvmArgs"], comp2["jvmArgs"])
            } else {
                assertFalse(fp1 == fp2, "Changed jvmArgs must invalidate checkpoint fingerprint")
                assertFalse(comp1["jvmArgs"] == comp2["jvmArgs"])
            }
        } finally {
            tmp.deleteRecursively()
        }
    }
}
