package tmt.kotlin.integration

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.campaign.BaselineStore
import tmt.kotlin.campaign.CampaignEngine
import tmt.kotlin.campaign.CampaignOptions
import tmt.kotlin.cli.CliApp
import tmt.kotlin.model.EvidenceTag
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.MutationProfile
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream

/**
 * End-to-end integration tests running targeted-mutation-kotlin against real Gradle Kotlin/JVM projects.
 */
class GradleE2EIntegrationTest {
    @Test
    fun `detects INPUT GAP with observation pruning, ASSERTION GAP on replay, baseline suppression, and checkpoint resume`(
        @TempDir tmp: File,
    ) {
        val projectDir = createSampleGradleProject(tmp)
        val originalCheckout = File(projectDir, "src/main/kotlin/demo/Checkout.kt").readText()
        val checkpointFile = File(tmp, "checkpoint.jsonl")
        val baselineFile = File(tmp, "baseline.json")

        val engine = CampaignEngine()
        val report = engine.run(
            CampaignOptions(
                rootDir = projectDir,
                profile = MutationProfile.TARGETED,
                verifyWitnesses = true,
                suggestAssertions = true,
                checkpointFile = checkpointFile,
                writeBaselineFile = baselineFile,
            ),
        )

        // Verify original checkout was never modified (snapshot isolation)
        assertEquals(originalCheckout, File(projectDir, "src/main/kotlin/demo/Checkout.kt").readText())

        // Accounting identities & exit code
        report.counts.verifyIdentities()
        assertEquals(2, report.exitCode)
        assertEquals(0, report.counts.incomplete)

        // 1. freeShipping(price >= 5000) tested with 4800 and 5000 -> price >= 4999 must be INPUT GAP [observed]
        val inputGap = report.findings.firstOrNull {
            it.status == FindingStatus.INPUT_GAP && it.mutation == "price >= 4999"
        }
        assertTrue(inputGap != null, "Expected INPUT GAP for 'price >= 4999', findings=${report.findings}")
        assertEquals(EvidenceTag.OBSERVED, inputGap!!.evidence)
        assertEquals("4801", inputGap.thresholdInterval?.low)
        assertEquals("5000", inputGap.thresholdInterval?.high)
        assertEquals("4999", inputGap.distinguishingInput)
        assertTrue(inputGap.suggestion?.code == "assertFalse(freeShipping(4999))", "Got suggestion=${inputGap.suggestion}")
        assertTrue(report.counts.avoided >= 1, "Expected at least 1 avoided replay")

        // 2. hasDiscount(total >= 1000) called with 1000 without assertion -> total > 1000 must be ASSERTION GAP [replayed]
        val assertionGap = report.findings.firstOrNull {
            it.status == FindingStatus.ASSERTION_GAP && it.mutation == "total > 1000"
        }
        assertTrue(assertionGap != null, "Expected ASSERTION GAP for 'total > 1000', findings=${report.findings}")
        assertEquals(EvidenceTag.REPLAYED, assertionGap!!.evidence)

        // 3. Baseline written automatically on complete run; re-running with --baseline suppresses all gaps -> exit 0
        assertTrue(baselineFile.isFile)
        val suppressedReport = engine.run(
            CampaignOptions(
                rootDir = projectDir,
                profile = MutationProfile.TARGETED,
                baselineFile = baselineFile,
                checkpointFile = checkpointFile,
            ),
        )
        assertEquals(0, suppressedReport.exitCode, "Baseline must suppress resumed gaps to exit 0")
        assertTrue(suppressedReport.counts.resumed > 0, "Expected resumed findings from checkpoint")
        assertTrue(BaselineStore.load(baselineFile).isNotEmpty())

        // 4. Verify CLI SARIF output with --baseline exits 0
        val outBuf = ByteArrayOutputStream()
        val errBuf = ByteArrayOutputStream()
        val rc = CliApp.run(
            arrayOf(
                "analyze",
                "--root", projectDir.absolutePath,
                "--baseline", baselineFile.absolutePath,
                "--format", "sarif",
            ),
            PrintStream(outBuf),
            PrintStream(errBuf),
        )
        assertEquals(0, rc, "Expected exit 0 with baseline, stderr=$errBuf")
        val sarif = Json.parseToJsonElement(outBuf.toString()).jsonObject
        assertEquals("2.1.0", sarif["version"]?.jsonPrimitive?.content)
    }

    @Test
    fun gradleSelectionAndIgnoredFailures(@TempDir tmp: File) {
        val root = createSampleGradleProject(tmp)
        root.resolve("build.gradle.kts").appendText("""
            tasks.test {
                ignoreFailures = true
                reports.junitXml.required.set(false)
                useJUnitPlatform { excludeTags("integration") }
            }
        """.trimIndent() + "\n")
        val tests = root.resolve("src/test/kotlin/demo/CheckoutTest.kt")
        tests.appendText("""
            class ExcludedTest {
                @Test
                @org.junit.jupiter.api.Tag("integration")
                fun excluded() { assertTrue(hasDiscount(1000)) }
            }
        """.trimIndent() + "\n")
        val engine = CampaignEngine()
        val options = CampaignOptions(root, includeRules = setOf("comparison-boundary"))
        val report = engine.run(options)
        assertEquals(FindingStatus.ASSERTION_GAP, report.findings.single { it.expression.startsWith("total") }.status)
        assertEquals(FindingStatus.KILLED, report.findings.single { it.expression.startsWith("price") }.status)
        val build = root.resolve("build.gradle.kts")
        build.writeText(build.readText().replace("useJUnitPlatform { excludeTags(\"integration\") }",
            """exclude(object : org.gradle.api.specs.Spec<org.gradle.api.file.FileTreeElement> {
                override fun isSatisfiedBy(element: org.gradle.api.file.FileTreeElement) = element.name == "ExcludedTest.class"
            })"""))
        assertEquals(FindingStatus.ASSERTION_GAP, engine.run(options).findings.single { it.expression.startsWith("total") }.status)
        val source = options.copy(profile = MutationProfile.SOURCE_ONLY)
        assertEquals(FindingStatus.KILLED, engine.run(source).findings.single { it.expression.startsWith("price") }.status)
        tests.appendText("class BrokenTest { @Test fun broken() { assertTrue(false) } }\n")
        org.junit.jupiter.api.assertThrows<tmt.kotlin.campaign.BaselineFailureException> { engine.run(source) }
    }

    @Test
    fun throwingOperandsAreReached(@TempDir tmp: File) {
        val root = createSampleGradleProject(tmp)
        root.resolve("src/main/kotlin/demo/Checkout.kt").appendText("""
            fun fail(): Boolean = error("called")
            fun andCase(on: Boolean) = on && fail()
            fun orCase(on: Boolean) = on || fail()
        """.trimIndent() + "\n")
        root.resolve("src/test/kotlin/demo/CheckoutTest.kt").appendText("""
            class ThrowingTest {
                @Test fun check() {
                    assertFalse(andCase(false))
                    org.junit.jupiter.api.assertThrows<IllegalStateException> { andCase(true) }
                    org.junit.jupiter.api.assertThrows<IllegalStateException> { orCase(false) }
                }
            }
        """.trimIndent() + "\n")
        val report = CampaignEngine().run(CampaignOptions(root, profile = MutationProfile.FULL, includeRules = setOf("logical-operand")))
        val dropped = report.findings.filter { it.mutation == "on" }
        assertEquals(2, dropped.size)
        assertTrue(dropped.all { it.status == FindingStatus.KILLED }, dropped.toString())
    }

    private fun createSampleGradleProject(parent: File): File {
        val dir = File(parent, "sample-checkout").apply { mkdirs() }
        File(dir, "settings.gradle.kts").writeText("""rootProject.name = "sample-checkout"""")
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
        File(dir, "src/main/kotlin/demo/Checkout.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                package demo

                fun freeShipping(price: Int): Boolean = price >= 5000

                fun hasDiscount(total: Int): Boolean = total >= 1000
                """.trimIndent() + "\n",
            )
        }
        File(dir, "src/test/kotlin/demo/CheckoutTest.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                package demo

                import org.junit.jupiter.api.Assertions.assertFalse
                import org.junit.jupiter.api.Assertions.assertTrue
                import org.junit.jupiter.api.Test

                class CheckoutTest {
                    @Test
                    fun testFreeShipping() {
                        assertFalse(freeShipping(4800))
                        assertTrue(freeShipping(5000))
                    }

                    @Test
                    fun testHasDiscountWeakly() {
                        // Calls hasDiscount without asserting return value -> ASSERTION GAP
                        hasDiscount(1000)
                    }
                }
                """.trimIndent() + "\n",
            )
        }
        return dir
    }
}
