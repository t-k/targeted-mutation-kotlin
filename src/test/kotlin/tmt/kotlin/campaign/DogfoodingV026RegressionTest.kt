package tmt.kotlin.campaign

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.cli.CliApp
import tmt.kotlin.cli.ConfigLoader
import tmt.kotlin.model.CampaignReport
import tmt.kotlin.model.EvidenceTag
import tmt.kotlin.model.Finding
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.report.OutputFormat
import tmt.kotlin.report.Reporters
import tmt.kotlin.runner.AndroidE2ERunner
import tmt.kotlin.runner.DiscoveredProject
import tmt.kotlin.runner.ProjectKind
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream

/**
 * End-to-end regression tests for v0.2.6 cross-language dogfooding feedback:
 * - Go v0.8.2 item 15: isolated snapshot keeps user checkout clean even when failing tests write artifacts,
 *   and `jvm_args` / `--jvm-arg` lets users pass property-test/JVM flags across both worker pool and Gradle runner.
 * - Go v0.8.2 item 14 parity: inventory drift hint includes a redacted template example `(e.g. ...)`.
 * - npm 0.10.6 item 17: timeout detail leads with the effective timeout limit (including Android E2E `clear_data` 30s).
 */
class DogfoodingV026RegressionTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun createPropAndArtifactProject(dir: File) {
        File(dir, "settings.gradle.kts").writeText("rootProject.name = \"v026-demo\"\n")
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
        File(dir, "src/main/kotlin/demo/Pricing.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                package demo

                fun qualifies(amount: Int): Boolean = amount >= 100
                """.trimIndent() + "\n",
            )
        }
        File(dir, "src/test/kotlin/demo/PricingTest.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                package demo

                import org.junit.jupiter.api.Assertions.assertEquals
                import org.junit.jupiter.api.Assertions.assertTrue
                import org.junit.jupiter.api.Test
                import java.io.File

                class PricingTest {
                    @Test
                    fun testQualifiesWithJvmArgAndNoCheckoutLeak() {
                        assertEquals("enabled", System.getProperty("tmt.demo.flag"))
                        val labels = System.getProperty("tmt.demo.labels")
                        if (labels != null) {
                            assertEquals("a,b", labels)
                        }
                        val okLow = !qualifies(99)
                        val okHigh = qualifies(100)
                        if (!okLow || !okHigh) {
                            // Simulate property-test failure artifact (like rapid / jqwik writing to cwd)
                            val failFile = File("testdata/prop-fail/repro.fail")
                            failFile.parentFile?.mkdirs()
                            failFile.writeText("mutated failure artifact")
                        }
                        assertTrue(okLow)
                        assertTrue(okHigh)
                    }
                }
                """.trimIndent() + "\n",
            )
        }
    }

    @Test
    fun `jvm-arg propagates to persistent worker pool with CLI override and keeps user checkout clean`(
        @TempDir projectDir: File,
    ) {
        createPropAndArtifactProject(projectDir)
        File(projectDir, ".tmt.toml").writeText(
            """
            [jvm]
            jvm_args = [
                "-Dtmt.demo.flag=from-config",
                "-Dtmt.demo.labels=a,b"
            ]
            """.trimIndent() + "\n",
        )

        val outBuf = ByteArrayOutputStream()
        val errBuf = ByteArrayOutputStream()
        val code = CliApp.run(
            arrayOf(
                "analyze",
                "--root", projectDir.absolutePath,
                "--no-build-cache",
                "--jvm-arg", "-Dtmt.demo.flag=enabled",
                "--format", "json",
            ),
            out = PrintStream(outBuf),
            err = PrintStream(errBuf),
        )
        assertEquals(0, code, "Expected exit 0 when CLI --jvm-arg overrides config. stderr=${errBuf.toString(Charsets.UTF_8)}")
        val root = json.parseToJsonElement(outBuf.toString(Charsets.UTF_8)).jsonObject
        val counts = root["counts"]!!.jsonObject
        assertTrue(counts["killed"]!!.jsonPrimitive.int > 0, "Expected killed mutants in worker pool: $counts")
        assertEquals(0, counts["source_runs"]!!.jsonPrimitive.int, "Expected persistent worker pool (no source fallback): $counts")
        // Failing mutant replays wrote testdata/prop-fail/repro.fail in cwd, but user checkout must remain untouched
        assertFalse(
            File(projectDir, "testdata").exists(),
            "Test-generated failure artifacts must never leak into user checkout",
        )
    }

    @Test
    fun `tmt toml jvm_args with commas propagates to GradleTestRunner when --no-worker-pool is used`(
        @TempDir projectDir: File,
    ) {
        createPropAndArtifactProject(projectDir)
        File(projectDir, ".tmt.toml").writeText(
            """
            [jvm]
            jvm_args = ["-Dtmt.demo.flag=enabled", "-Dtmt.demo.labels=a,b"]
            """.trimIndent() + "\n",
        )

        val outBuf = ByteArrayOutputStream()
        val errBuf = ByteArrayOutputStream()
        val code = CliApp.run(
            arrayOf(
                "analyze",
                "--root", projectDir.absolutePath,
                "--no-build-cache",
                "--no-worker-pool",
                "--format", "json",
            ),
            out = PrintStream(outBuf),
            err = PrintStream(errBuf),
        )
        assertEquals(0, code, "Expected exit 0 when .tmt.toml jvm_args propagates to Gradle test task. stderr=${errBuf.toString(Charsets.UTF_8)}")
        assertFalse(
            File(projectDir, "testdata").exists(),
            "Test-generated failure artifacts must never leak into user checkout in --no-worker-pool mode",
        )
    }

    @Test
    fun `TOML jvm_args preserves commas, quotes, and multiline arrays while rejecting invalid forms`() {
        val parsed = ConfigLoader.parse(
            """
            jvm_args = [
              "-Dlist=a,b,c",
              "-Dmsg=\"hello, world\"",
              '-Dsingle=x,y'
            ]
            """.trimIndent() + "\n",
            runnerSection = "jvm",
        )
        assertEquals(listOf("-Dlist=a,b,c", "-Dmsg=\"hello, world\"", "-Dsingle=x,y"), parsed.jvmArgs)

        // Reject empty string element, non-array type, and launcher flags
        assertThrows(IllegalArgumentException::class.java) {
            ConfigLoader.parse("jvm_args = [\"\"]\n", runnerSection = "jvm")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ConfigLoader.parse("jvm_args = \"-Xmx1g\"\n", runnerSection = "jvm")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ConfigLoader.parse("jvm_args = [\"-jar\"]\n", runnerSection = "jvm")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ConfigLoader.validateJvmArgs(listOf("-cp"), "--jvm-arg")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ConfigLoader.validateJvmArgs(listOf("@args.txt"), "--jvm-arg")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ConfigLoader.validateJvmArgs(listOf("com.example.Main"), "--jvm-arg")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ConfigLoader.parse("jvm_args = [\"-Dfoo=bar\nbaz\"]\n", runnerSection = "jvm")
        }
    }

    @Test
    fun `checkpoint hashes jvmArgs without leaking secrets and preserves argument boundaries`(
        @TempDir tmp: File,
    ) {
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
        val secret1 = "super-secret-token-12345"
        val secret2 = "different-secret-67890"
        val (fp1, comp1) = engine.computeContextFingerprintAndComponents(
            project = project,
            options = CampaignOptions(rootDir = tmp, jvmArgs = listOf("-Dapi.token=$secret1")),
            sourceTextByRel = emptyMap(),
        )
        val (fp2, comp2) = engine.computeContextFingerprintAndComponents(
            project = project,
            options = CampaignOptions(rootDir = tmp, jvmArgs = listOf("-Dapi.token=$secret2")),
            sourceTextByRel = emptyMap(),
        )
        assertNotEquals(fp1, fp2)

        val cpFile = File(tmp, "cp.jsonl")
        val j1 = CheckpointJournal(cpFile, fp1, comp1)
        j1.append(
            Finding(
                id = "cand-1",
                status = FindingStatus.KILLED,
                evidence = EvidenceTag.REPLAYED,
                file = "src/main/kotlin/A.kt",
                line = 1,
                column = 1,
                endLine = 1,
                endColumn = 5,
                rule = "comparison-boundary",
                expression = "a >= 1",
                mutation = "a > 1",
            ),
        )
        val rawHeader = cpFile.readText()
        assertFalse(rawHeader.contains(secret1), "Secret must never be written to checkpoint header: $rawHeader")

        val j2 = CheckpointJournal(cpFile, fp2, comp2)
        val loadRes = j2.loadCompletedWithDiagnostics()
        assertTrue(loadRes.completed.isEmpty(), "Changed jvmArgs must invalidate checkpoint")
        assertEquals(listOf("JVM arguments changed"), loadRes.mismatchReasons)
        assertFalse(loadRes.mismatchReasons.joinToString().contains(secret1))
        assertFalse(loadRes.mismatchReasons.joinToString().contains(secret2))

        // Boundary preservation: ["a\u001fb"] vs ["a", "b"] must produce distinct fingerprints
        val (fpSingle, _) = engine.computeContextFingerprintAndComponents(
            project = project,
            options = CampaignOptions(rootDir = tmp, jvmArgs = listOf("-Dx=a\u001fb")),
            sourceTextByRel = emptyMap(),
        )
        val (fpSplit, _) = engine.computeContextFingerprintAndComponents(
            project = project,
            options = CampaignOptions(rootDir = tmp, jvmArgs = listOf("-Dx=a", "b")),
            sourceTextByRel = emptyMap(),
        )
        assertNotEquals(fpSingle, fpSplit, "Argument boundaries must be preserved in checkpoint hash")
    }

    @Test
    fun `CLI rejects --jvm-arg containing control characters or blank value`(@TempDir projectDir: File) {
        val outBuf = ByteArrayOutputStream()
        val errBuf = ByteArrayOutputStream()
        val code = CliApp.run(
            arrayOf(
                "list",
                "--root", projectDir.absolutePath,
                "--jvm-arg", "-Dfoo=bar\nbaz",
            ),
            out = PrintStream(outBuf),
            err = PrintStream(errBuf),
        )
        assertEquals(1, code)
        assertTrue(errBuf.toString(Charsets.UTF_8).contains("Invalid --jvm-arg"), errBuf.toString(Charsets.UTF_8))
    }

    @Test
    fun `inventory drift hint includes redacted template example and escapes angle brackets in markdown`() {
        val missing = (1..8).map { i ->
            "pkg.SuiteTest.fixedMissing$i"
        } + "pkg.RouteTest.DELETE /v1/keys/6059dae8-1234-4abc-9def-0123456789ab"
        val extra = (1..8).map { i ->
            "pkg.SuiteTest.fixedExtra$i"
        } + "pkg.RouteTest.DELETE /v1/keys/9911aabb-5678-4def-8abc-fedcba987654"

        val detail = CampaignEngine.formatInventoryDriftDetail(
            baselineInventory = missing.toSet(),
            actualInventory = extra.toSet(),
            maxPreview = 2,
        )
        assertTrue(
            detail.contains("hint: test names appear to contain run-specific values (UUID); use stable display names for dynamic/parameterized tests (e.g. pkg.RouteTest.DELETE /v1/keys/<UUID>)"),
            "Expected redacted template example in hint: $detail",
        )

        val finding = Finding(
            id = "cand-drift",
            status = FindingStatus.UNSTABLE,
            evidence = EvidenceTag.REPLAYED,
            file = "src/main/kotlin/A.kt",
            line = 1,
            column = 1,
            endLine = 1,
            endColumn = 5,
            rule = "comparison-boundary",
            expression = "a >= 1",
            mutation = "a > 1",
            detail = detail,
        )
        val counts = VerdictClassifier.buildCounts(1, listOf(finding), 1, 0, 0, 0, 0)
        val report = CampaignReport(profile = MutationProfile.TARGETED, exitCode = 3, counts = counts, findings = listOf(finding))
        val md = Reporters.format(report, OutputFormat.MARKDOWN)
        assertTrue(md.contains("&lt;UUID&gt;"), "Markdown output must escape <UUID> so it isn't swallowed as HTML: $md")
    }

    @Test
    fun `Android E2E clear_data timeout leads with effective 30s limit in both baseline and replay`() {
        val replayTimeout = CampaignEngine.formatAndroidE2EClearDataDetail(
            clearDataTimedOut = true,
            clearDataMs = 30_250L,
            exitCode = -1,
            killGraceSeconds = 5L,
            forcedKill = false,
            stage = "replay",
        )
        assertTrue(
            replayTimeout.startsWith("Android E2E pm clear timed out after ${AndroidE2ERunner.CLEAR_DATA_TIMEOUT_SECONDS}s before replay"),
            replayTimeout,
        )
        assertTrue(replayTimeout.contains("phase=clear_data"), replayTimeout)
        assertTrue(replayTimeout.contains("elapsed=30.3s"), replayTimeout)

        val baselineTimeout = CampaignEngine.formatAndroidE2EClearDataDetail(
            clearDataTimedOut = true,
            clearDataMs = 30_100L,
            exitCode = -1,
            killGraceSeconds = 5L,
            forcedKill = true,
            stage = "baseline trace",
        )
        assertTrue(
            baselineTimeout.startsWith("Android E2E pm clear timed out after ${AndroidE2ERunner.CLEAR_DATA_TIMEOUT_SECONDS}s before baseline trace"),
            baselineTimeout,
        )
        assertTrue(baselineTimeout.contains("forced_kill=true"), baselineTimeout)

        val failDetail = CampaignEngine.formatAndroidE2EClearDataDetail(
            clearDataTimedOut = false,
            clearDataMs = 120L,
            exitCode = 1,
            killGraceSeconds = 5L,
            forcedKill = false,
        )
        assertTrue(failDetail.startsWith("Android E2E pm clear failed before replay"), failDetail)
        assertTrue(failDetail.contains("exit=1"), failDetail)
    }
}
