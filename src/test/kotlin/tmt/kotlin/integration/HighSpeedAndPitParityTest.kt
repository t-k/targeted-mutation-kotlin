package tmt.kotlin.integration

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.ast.MutationCatalog
import tmt.kotlin.campaign.CampaignEngine
import tmt.kotlin.campaign.CampaignOptions
import tmt.kotlin.model.EvidenceTag
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.model.ProbeKind
import tmt.kotlin.nativeaccel.SimdAccelerator
import java.io.File

/**
 * Verifies PIT (Pitest) full operator parity, C/SIMD native acceleration,
 * extended targeted probes (arithmetic, bitwise, logical, condition, elvis),
 * and persistent JUnit worker pool speedup against Gradle --rerun.
 */
class HighSpeedAndPitParityTest {
    @Test
    fun `full profile achieves PIT mutator parity plus Kotlin targeted probes`() {
        val src = """
            package parity

            fun mathAndBits(a: Int, b: Int): Int {
                val x = a * b
                val y = a and b
                val z = a.inv()
                var counter = x - y + z
                counter++
                return -counter
            }

            fun logicAndCond(flag: Boolean, a: Boolean, b: Boolean, s: String?, items: List<Int>, obj: Any): String {
                if (flag) {
                    items.filter { it in 1..10 }
                } else {
                    items.sorted()
                }
                val ok = a && b
                val check = obj is String
                when (items.size) {
                    0 -> println("empty")
                    1 -> println("one")
                    else -> println("many")
                }
                val list = listOf(1, 2, 3)
                return if (ok && check && list.isNotEmpty()) (s ?: "fallback") else "none"
            }

            fun singleExprReturn(n: Int): Boolean = n >= 10
        """.trimIndent()

        val (cands, _) = MutationCatalog.discover("Parity.kt", src, MutationProfile.FULL)
        val rules = cands.map { it.rule }.toSet()

        // Verify PIT mutator parity
        val expectedRules = setOf(
            "comparison-boundary",
            "comparison-negation",
            "integer-threshold",
            "arithmetic-operator",
            "bitwise-operator",
            "remove-bitwise-not",
            "increment-decrement",
            "unary-sign",
            "logical-operator",
            "logical-operand",
            "condition-constant",
            "condition-negation",
            "remove-else",
            "remove-when-branch",
            "statement-remove",
            "return-value",
            "elvis-operator",
            "membership-negation",
            "type-check-negation",
            "range-boundary",
            "empty-collection",
            "remove-collection-element",
            "method-alternative",
        )
        for (r in expectedRules) {
            assertTrue(r in rules, "Missing expected PIT-parity rule '$r' in $rules")
        }

        // Verify conventional rules are promoted to targeted runtime probes!
        val probeKinds = cands.mapNotNull { it.probeSpec?.kind }.toSet()
        assertTrue(ProbeKind.ARITHMETIC in probeKinds, "Arithmetic must have targeted probe")
        assertTrue(ProbeKind.BITWISE in probeKinds, "Bitwise must have targeted probe")
        assertTrue(ProbeKind.LOGICAL_AND in probeKinds, "Logical && must have targeted probe")
        assertTrue(ProbeKind.CONDITION in probeKinds, "if(cond) must have targeted probe")
        assertTrue(ProbeKind.ELVIS in probeKinds, "Elvis ?: must have targeted probe")
    }

    @Test
    fun `const val and smart-cast guards are excluded from runtime probes`() {
        val src = """
            const val LIMIT = 2 * 3
            fun smartCast(x: Any): Int {
                if (x is String) return x.length
                return 0
            }
        """.trimIndent()
        val (cands, _) = MutationCatalog.discover("Guards.kt", src, MutationProfile.FULL)
        val constCands = cands.filter { it.span.startLine == 1 }
        assertTrue(constCands.isNotEmpty())
        assertTrue(constCands.all { it.probeSpec == null }, "const val expressions must never be instrumented with probes")
        val smartCastCands = cands.filter { it.rule == "condition-constant" && it.expression.contains("is String") }
        assertTrue(smartCastCands.all { it.probeSpec == null }, "smart-cast `is` conditions must not be wrapped in probes")
    }

    @Test
    fun `native C SIMD accelerator merges masks and counts newlines accurately across SIMD widths`() {
        for (len in listOf(0, 1, 2, 3, 4, 7, 15, 16, 17, 31, 32, 33)) {
            val dst = LongArray(len) { (it.toLong() + 1L) }
            val src = LongArray(len) { (1L shl (it % 30)) }
            val expected = LongArray(len) { dst[it] or src[it] }
            SimdAccelerator.orMasks(dst, src)
            assertEquals(expected.toList(), dst.toList(), "Mask mismatch at len=$len")

            val bytes = ByteArray(len) { if (it % 3 == 0) '\n'.code.toByte() else 'a'.code.toByte() }
            val expectedNl = bytes.count { it == '\n'.code.toByte() }
            assertEquals(expectedNl, SimdAccelerator.countNewlines(bytes), "Newline count mismatch at len=$len")
        }
        val nativeLib = File("build/native/libtmt_simd.dylib")
        if (nativeLib.isFile) {
            assertTrue(SimdAccelerator.isNativeLoaded, "Compiled native SIMD library must be loaded")
        }
    }

    @Test
    fun `persistent worker pool + targeted pruning beats gradle rerun in speed with identical verdicts`(
        @TempDir tmp: File,
    ) {
        val projectDir = createBenchmarkProject(tmp)
        val engine = CampaignEngine()

        // 1. Fast path: persistent in-process JUnit worker pool + targeted observation pruning
        val t0 = System.nanoTime()
        val fastReport = engine.run(
            CampaignOptions(
                rootDir = projectDir,
                profile = MutationProfile.TARGETED,
                jobs = 2,
                usePersistentWorkers = true,
            ),
        )
        val fastMs = (System.nanoTime() - t0) / 1_000_000L

        // 2. Fallback path: per-mutant Gradle --rerun without observation pruning (--verify-survivors --no-worker-pool)
        val t1 = System.nanoTime()
        val slowReport = engine.run(
            CampaignOptions(
                rootDir = projectDir,
                profile = MutationProfile.TARGETED,
                jobs = 1,
                usePersistentWorkers = false,
                verifySurvivors = true,
            ),
        )
        val slowMs = (System.nanoTime() - t1) / 1_000_000L

        println("[BENCH] targeted+persistent-workers=${fastMs}ms (replays=${fastReport.counts.mutationReplays}, avoided=${fastReport.counts.avoided}) vs gradle-rerun-all=${slowMs}ms (replays=${slowReport.counts.mutationReplays})")

        fastReport.counts.verifyIdentities()
        slowReport.counts.verifyIdentities()
        assertEquals(0, fastReport.counts.incomplete)
        assertEquals(0, slowReport.counts.incomplete)
        assertEquals(fastReport.counts.killed, slowReport.counts.killed, "Killed count must match exactly")
        assertEquals(fastReport.counts.survived, slowReport.counts.survived, "Survived count must match exactly")
        assertTrue(fastReport.counts.avoided >= 2, "Expected observation pruning to avoid replays")
        assertTrue(fastMs < slowMs, "Persistent worker + targeted pruning (${fastMs}ms) must be faster than Gradle rerun (${slowMs}ms)")

        // 3. Also verify extended targeted probes (arithmetic/logic/condition/elvis) prune cleanly in --full
        val fullProbeReport = engine.run(
            CampaignOptions(
                rootDir = projectDir,
                profile = MutationProfile.FULL,
                includeRules = setOf("arithmetic-operator", "logical-operand", "condition-constant", "elvis-operator"),
                jobs = 2,
                usePersistentWorkers = true,
            ),
        )
        fullProbeReport.counts.verifyIdentities()
        assertEquals(0, fullProbeReport.counts.incomplete)
        assertTrue(
            fullProbeReport.findings.any { it.evidence == EvidenceTag.OBSERVED && it.status == FindingStatus.INPUT_GAP },
            "Expected extended targeted operators to prune observation-equivalent mutants at zero replay cost: ${fullProbeReport.findings}",
        )
    }

    private fun createBenchmarkProject(parent: File): File {
        val dir = File(parent, "bench-proj").apply { mkdirs() }
        File(dir, "settings.gradle.kts").writeText("""rootProject.name = "bench-proj"""")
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
        File(dir, "src/main/kotlin/bench/Rules.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                package bench

                fun tierA(x: Int): Boolean = x >= 100
                fun tierB(x: Int): Boolean = x >= 500
                fun tierC(x: Int): Boolean = x <= 1000
                fun scale(a: Int, b: Int): Int = a * b
                fun guard(ok: Boolean, ready: Boolean): Boolean = ok && ready
                fun flagBranch(enabled: Boolean): Int = if (enabled) 1 else 0
                fun labelOrDefault(label: String?): String = label ?: "default"
                """.trimIndent() + "\n",
            )
        }
        File(dir, "src/test/kotlin/bench/RulesTest.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                package bench

                import org.junit.jupiter.api.Assertions.assertEquals
                import org.junit.jupiter.api.Assertions.assertFalse
                import org.junit.jupiter.api.Assertions.assertTrue
                import org.junit.jupiter.api.Test

                class RulesTest {
                    @Test
                    fun testTiers() {
                        assertFalse(tierA(50))
                        assertTrue(tierA(100))
                        assertFalse(tierB(200))
                        assertTrue(tierB(500))
                        assertTrue(tierC(1000))
                        assertFalse(tierC(1200))
                    }

                    @Test
                    fun testExtendedOperators() {
                        // a=2, b=2 -> a * b == a + b (4 == 4), so * -> + is observation-equivalent!
                        assertEquals(4, scale(2, 2))
                        // Only (true, true) tested -> && -> lhs is observation-equivalent!
                        assertTrue(guard(true, true))
                        // Only enabled=true tested -> if(enabled) -> if(true) is observation-equivalent!
                        assertEquals(1, flagBranch(true))
                        // Only null tested -> label ?: "default" -> "default" is observation-equivalent!
                        assertEquals("default", labelOrDefault(null))
                    }
                }
                """.trimIndent() + "\n",
            )
        }
        return dir
    }
}
