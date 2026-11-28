package tmt.kotlin.campaign

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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
import tmt.kotlin.model.ReportCounts
import tmt.kotlin.model.SurvivorBreakdown
import tmt.kotlin.model.ThresholdInterval
import tmt.kotlin.report.OutputFormat
import tmt.kotlin.report.Reporters
import tmt.kotlin.runner.ProjectDiscovery
import tmt.kotlin.runner.ProjectKind
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream

class CheckpointBaselineAndDiscoveryTest {
    @Test
    fun `checkpoint journal appends and reloads findings safely`(@TempDir tmp: File) {
        val journalFile = File(tmp, "campaign.jsonl")
        val journal = CheckpointJournal(journalFile)
        val f1 = sampleFinding("aaaa1111bbbb2222cccc3333dddd4444", FindingStatus.KILLED)
        val f2 = sampleFinding("eeee5555ffff66660000777788889999", FindingStatus.INPUT_GAP)

        journal.append(f1)
        journal.append(f2)
        journalFile.appendText("{corrupted-partial-line\n")

        val loaded = journal.loadCompleted()
        assertEquals(2, loaded.size)
        assertEquals(FindingStatus.KILLED, loaded[f1.id]?.status)
        assertEquals(FindingStatus.INPUT_GAP, loaded[f2.id]?.status)
    }

    @Test
    fun `project discovery detects android, jvm, kmp, and multi-module layouts`(@TempDir tmp: File) {
        // Android app module
        val androidRoot = File(tmp, "android-app").apply { mkdirs() }
        File(androidRoot, "settings.gradle.kts").writeText("""include(":app", ":core")""")
        val appDir = File(androidRoot, "app").apply { mkdirs() }
        File(appDir, "build.gradle.kts").writeText(
            """
            plugins {
                id("com.android.application")
                kotlin("android")
            }
            android { compileSdk = 35 }
            """.trimIndent(),
        )
        val appSrc = File(appDir, "src/main/kotlin/com/example/Main.kt").apply {
            parentFile.mkdirs()
            writeText("fun ok(x: Int) = x >= 1")
        }

        val discovered = ProjectDiscovery.discover(androidRoot, modulePath = ":app", androidVariant = "release")
        assertEquals(ProjectKind.ANDROID_GRADLE, discovered.kind)
        assertEquals(":app:testReleaseUnitTest", discovered.defaultTestTask)
        assertEquals(listOf(appSrc.canonicalFile), discovered.kotlinSourceFiles)

        // KMP project
        val kmpRoot = File(tmp, "kmp-lib").apply { mkdirs() }
        File(kmpRoot, "build.gradle.kts").writeText("""plugins { kotlin("multiplatform") }""")
        File(kmpRoot, "src/commonMain/kotlin/Lib.kt").apply {
            parentFile.mkdirs()
            writeText("fun f(x: Int) = x > 0")
        }
        val kmp = ProjectDiscovery.discover(kmpRoot)
        assertEquals(ProjectKind.KMP_GRADLE, kmp.kind)
        assertEquals("jvmTest", kmp.defaultTestTask)
        assertEquals(1, kmp.kotlinSourceFiles.size)
    }

    @Test
    fun `config loader parses tmt toml settings`() {
        val toml = """
            # project defaults
            profile = "full"
            module = ":app"
            android_variant = "debug"
            timeout = 90
            include = ["app/src/main/kotlin/**"]
            exclude = ["**/generated/**"]
            exclude_rules = ["string-literal", "integer-literal"]
        """.trimIndent()
        val cfg = ConfigLoader.parse(toml)
        assertEquals("full", cfg.profile)
        assertEquals(":app", cfg.module)
        assertEquals("debug", cfg.androidVariant)
        assertEquals(90L, cfg.timeoutSeconds)
        assertEquals(listOf("app/src/main/kotlin/**"), cfg.includeGlobs)
        assertEquals(listOf("**/generated/**"), cfg.excludeGlobs)
        assertEquals(setOf("string-literal", "integer-literal"), cfg.excludeRules)
    }

    @Test
    fun `reporters produce valid text, json, jsonl, and sarif 2_1_0`() {
        val gap = sampleFinding(
            id = "11112222333344445555666677778888",
            status = FindingStatus.INPUT_GAP,
            expression = "price >= 5000\u001B[31m",
        ).copy(
            thresholdInterval = ThresholdInterval("4801", "5000"),
            distinguishingInput = "4999",
        )
        val counts = ReportCounts(
            sites = 1,
            mutantsRun = 1,
            killed = 0,
            survived = 1,
            survivorBreakdown = SurvivorBreakdown(reported = 1, suppressed = 0),
            unreached = 0,
            nonViable = 0,
            incomplete = 0,
            avoided = 1,
        )
        val report = CampaignReport(
            profile = MutationProfile.TARGETED,
            exitCode = 2,
            counts = counts,
            findings = listOf(gap),
        )

        val text = Reporters.format(report, OutputFormat.TEXT)
        assertTrue(text.contains("INPUT GAP"))
        assertTrue(text.contains("4801..5000"))
        assertFalse(text.contains("\u001B"), "Text output must sanitize ANSI sequences")

        val jsonStr = Reporters.format(report, OutputFormat.JSON)
        val parsedJson = Json.parseToJsonElement(jsonStr).jsonObject
        assertEquals(1, parsedJson["schema"]?.jsonPrimitive?.content?.toInt())

        val jsonlLines = Reporters.format(report, OutputFormat.JSONL).trim().lines()
        assertEquals(2, jsonlLines.size)

        val sarifStr = Reporters.format(report, OutputFormat.SARIF)
        val sarif = Json.parseToJsonElement(sarifStr).jsonObject
        assertEquals("2.1.0", sarif["version"]?.jsonPrimitive?.content)
        val run = sarif["runs"]!!.jsonArray[0].jsonObject
        val result = run["results"]!!.jsonArray[0].jsonObject
        assertEquals("warning", result["level"]?.jsonPrimitive?.content)
        assertEquals(
            gap.id,
            result["partialFingerprints"]!!.jsonObject["targetedMutationId/v1"]?.jsonPrimitive?.content,
        )
    }

    @Test
    fun `cli list and version work without building`(@TempDir tmp: File) {
        val src = File(tmp, "src/main/kotlin/Demo.kt").apply {
            parentFile.mkdirs()
            writeText("fun eligible(age: Int): Boolean = age >= 18\n")
        }
        File(tmp, "build.gradle.kts").writeText("""plugins { kotlin("jvm") }""")

        val outBuf = ByteArrayOutputStream()
        val errBuf = ByteArrayOutputStream()
        val rcVer = CliApp.run(arrayOf("version"), PrintStream(outBuf), PrintStream(errBuf))
        assertEquals(0, rcVer)
        assertTrue(outBuf.toString().contains("targeted-mutation-kotlin"))

        outBuf.reset()
        val rcList = CliApp.run(
            arrayOf("list", "--root", tmp.absolutePath, "--format", "json"),
            PrintStream(outBuf),
            PrintStream(errBuf),
        )
        assertEquals(0, rcList, "stderr: $errBuf")
        val listed = Json.parseToJsonElement(outBuf.toString()).jsonArray
        assertTrue(listed.size >= 4)

        val rcBad = CliApp.run(arrayOf("unknown-cmd"), PrintStream(outBuf), PrintStream(errBuf))
        assertEquals(1, rcBad)
    }

    private fun sampleFinding(
        id: String,
        status: FindingStatus,
        expression: String = "price >= 5000",
    ): Finding = Finding(
        id = id,
        status = status,
        evidence = EvidenceTag.OBSERVED,
        file = "src/main/kotlin/Checkout.kt",
        line = 4,
        column = 15,
        rule = "integer-threshold",
        expression = expression,
        mutation = "price >= 4999",
    )
}
