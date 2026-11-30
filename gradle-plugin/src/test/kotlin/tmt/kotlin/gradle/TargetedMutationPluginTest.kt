package tmt.kotlin.gradle

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class TargetedMutationPluginTest {
    @Test
    fun `gradle plugin runs tmtList, fails tmtAnalyze on INPUT GAP, records tmtBaseline, and passes with baseline`(
        @TempDir projectDir: File,
    ) {
        File(projectDir, "settings.gradle.kts").writeText(
            """
            pluginManagement {
                repositories {
                    mavenLocal()
                    gradlePluginPortal()
                    mavenCentral()
                }
            }
            rootProject.name = "plugin-demo"
            """.trimIndent() + "\n",
        )
        val pluginVersion = System.getProperty("tmt.version", "0.2.4")
        File(projectDir, "build.gradle.kts").writeText(
            """
            plugins {
                kotlin("jvm") version "2.0.21"
                id("io.github.t-k.targeted-mutation") version "$pluginVersion"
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
            targetedMutation {
                profile.set("targeted")
                suggestAssertions.set(true)
                baselineFile.set(file(".tmt-baseline.json"))
                outputFile.set(layout.buildDirectory.file("reports/tmt/report.md"))
                format.set("markdown")
                jvmArgs.set(listOf("-Dtmt.dsl.prop=active"))
            }
            """.trimIndent() + "\n",
        )
        File(projectDir, "src/main/kotlin/demo/Shipping.kt").apply {
            parentFile.mkdirs()
            writeText("package demo\nfun freeShipping(price: Int): Boolean = price >= 5000\n")
        }
        File(projectDir, "src/test/kotlin/demo/ShippingTest.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                package demo
                import org.junit.jupiter.api.Assertions.assertEquals
                import org.junit.jupiter.api.Assertions.assertFalse
                import org.junit.jupiter.api.Assertions.assertTrue
                import org.junit.jupiter.api.Test
                class ShippingTest {
                    @Test fun testShipping() {
                        assertEquals("active", System.getProperty("tmt.dsl.prop"))
                        assertFalse(freeShipping(4800))
                        assertTrue(freeShipping(5000))
                    }
                }
                """.trimIndent() + "\n",
            )
        }

        // 1. tmtList previews candidates without building
        val listRes = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments("tmtList")
            .build()
        assertEquals(TaskOutcome.SUCCESS, listRes.task(":tmtList")?.outcome)
        assertTrue(listRes.output.contains("price >= 4999"))

        // 2. tmtAnalyze detects INPUT GAP and fails the build (CI gate) + writes Markdown report
        val analyzeFail = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments("tmtAnalyze")
            .buildAndFail()
        assertEquals(TaskOutcome.FAILED, analyzeFail.task(":tmtAnalyze")?.outcome)
        val reportMd = File(projectDir, "build/reports/tmt/report.md")
        assertTrue(reportMd.isFile)
        assertTrue(reportMd.readText().contains("INPUT GAP"))

        // 3. tmtBaseline writes .tmt-baseline.json and succeeds
        val baseRes = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments("tmtBaseline")
            .build()
        assertEquals(TaskOutcome.SUCCESS, baseRes.task(":tmtBaseline")?.outcome)
        assertTrue(File(projectDir, ".tmt-baseline.json").isFile)

        // 4. Re-running tmtAnalyze now passes with 0 unsuppressed gaps!
        val analyzePass = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments("tmtAnalyze")
            .build()
        assertEquals(TaskOutcome.SUCCESS, analyzePass.task(":tmtAnalyze")?.outcome)
    }
}
