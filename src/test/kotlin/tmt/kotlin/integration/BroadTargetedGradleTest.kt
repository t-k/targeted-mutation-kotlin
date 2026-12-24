package tmt.kotlin.integration

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.campaign.CampaignEngine
import tmt.kotlin.campaign.CampaignOptions
import tmt.kotlin.model.CampaignReport
import tmt.kotlin.model.ComparisonInfo
import tmt.kotlin.model.Finding
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.MutationProfile
import java.io.File

/** Runs the default profile through a real Gradle build. */
class BroadTargetedGradleTest {
    @Test
    fun `one probe build judges every category like a run without pruning`(@TempDir root: File) {
        createProject(root)
        val pruned = run(root, verifySurvivors = false)
        val verified = run(root, verifySurvivors = true)

        assertEquals(
            setOf(
                "comparison-boundary", "comparison-negation", "integer-threshold", "logical-operator", "logical-operand", "remove-not", "arithmetic-operator",
                "extreme-swap", "sort-order", "quantifier-swap", "sequence-end", "null-fallback", "optional-empty", "catch-path", "guard-outcome",
            ),
            pruned.findings.map { it.rule }.toSet(),
        )
        assertEquals(0, pruned.counts.sourceRuns, "${pruned.counts}")
        assertEquals(0, pruned.counts.incomplete, "${pruned.counts}")
        assertTrue(pruned.counts.avoided > 0, "${pruned.counts}")
        assertEquals(killedIds(verified), killedIds(pruned))

        // `Tag` has no `minus`, so this mutant is settled by the shared build.
        assertEquals(listOf("a + b"), pruned.findings.filter { it.status == FindingStatus.NON_VIABLE }.map { it.expression })
        // Tests that the previous default profile was satisfied with leave these gaps.
        val gaps = pruned.findings.filter { it.status == FindingStatus.INPUT_GAP || it.status == FindingStatus.ASSERTION_GAP }.map { it.rule }.toSet()
        assertTrue(gaps.containsAll(setOf("sort-order", "quantifier-swap", "null-fallback", "guard-outcome")), "$gaps")
        val conventional = CampaignEngine().run(options(root).copy(profile = MutationProfile.CONVENTIONAL))
        assertTrue(conventional.findings.none { it.status == FindingStatus.INPUT_GAP || it.status == FindingStatus.ASSERTION_GAP }, "${conventional.findings}")
    }

    /** Code that a careless probe breaks although the project itself is fine. */
    @Test
    fun `tail recursion, look-alike functions, and rejected probes do not stop a run`(@TempDir root: File) {
        createProject(root)
        root.resolve("src/main/kotlin/App.kt").writeText(
            """
            class Node(val key: Int, val next: Node?)
            class Num(val v: Long) {
                operator fun plus(other: Int) = Num(v + other)
                operator fun minus(other: Long) = Num(v - other)
                operator fun minus(other: String) = Num(v - other.length)
            }
            class Tag(val name: String) { operator fun plus(other: Tag) = Tag(name + other.name) }
            var writes = 0
            fun minOf(a: Int, b: Int): Int = a
            fun maxOf(a: Int, b: Int): Int { writes++; return a }
            tailrec fun find(n: Node?, k: Int): Node? { if (n == null) return null; if (n.key == k) return n; return find(n.next, k) }
            fun lowest(a: Int, b: Int): Int = minOf(a, b)
            fun next(n: Num): Num = n + 1
            fun join(a: Tag, b: Tag): Tag = a + b
            fun ratio(n: Node, d: Node): Int = try { n.key / d.key } catch (e: ArithmeticException) { -1 }
            fun area(n: Node, d: Node): Int = try { n.key * d.key } catch (e: ArithmeticException) { 0 }
            fun product(a: Int, b: Int): Int = try { a * b } catch (e: ArithmeticException) { 0 }
            fun follows(a: String, b: String): Boolean = a >= b
            fun accepted(s: String?): Boolean = s != null && s.isValid()
            """.trimIndent() + "\n",
        )
        root.resolve("src/main/kotlin/Text.kt").writeText("fun String?.isValid(): Boolean = this == null || isNotEmpty()\n")
        root.resolve("src/test/kotlin/AppTest.kt").writeText(
            """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Test

            class AppTest {
                @Test fun values() {
                    var head: Node? = null
                    for (key in 1..200_000) head = Node(key, head)
                    assertEquals(1, find(head, 1)?.key)
                    assertEquals(null, find(head, 0))
                    assertEquals(3, lowest(3, 4))
                    assertEquals(0, writes)
                    assertEquals(6L, next(Num(5)).v)
                    assertEquals("ab", join(Tag("a"), Tag("b")).name)
                    assertEquals(-1, ratio(Node(10, null), Node(0, null)))
                    assertEquals(0, area(Node(5, null), Node(0, null)))
                    assertEquals(0, product(5, 0))
                    follows("b", "b")
                    assertEquals(listOf(false, false, true), listOf(null, "", "a").map(::accepted))
                }
            }
            """.trimIndent() + "\n",
        )
        val checkpoint = root.resolve("cp.jsonl")
        val rules = setOf("optional-empty", "extreme-swap", "arithmetic-operator", "logical-operator", "logical-operand", "comparison-boundary")
        val messages = java.util.concurrent.CopyOnWriteArrayList<String>()
        val options = options(root).copy(includeRules = rules, checkpointFile = checkpoint, progressCallback = { messages.add(it) })
        val report = CampaignEngine().run(options)

        fun CampaignReport.statuses() = findings.associate { "${it.enclosingFunction(root)} ${it.mutation}" to it.status }
        val statuses = report.statuses()
        assertEquals(0, report.counts.incomplete, "$statuses")
        assertEquals(FindingStatus.KILLED, statuses["find null"], "$statuses")
        assertEquals(FindingStatus.KILLED, statuses["lowest maxOf"], "Its effect is only visible to a test, not to the trace: $statuses")
        assertEquals(FindingStatus.KILLED, statuses["next n - 1"], "$statuses")
        assertEquals(FindingStatus.NON_VIABLE, statuses["join a - b"], "$statuses")
        assertEquals(FindingStatus.KILLED, statuses["ratio n.key * d.key"], "$statuses")
        // The mutant divides by zero, which the code swallows: the input is there, only an assertion could notice.
        assertEquals(FindingStatus.ASSERTION_GAP, statuses["area n.key / d.key"], "$statuses")
        assertEquals(FindingStatus.ASSERTION_GAP, statuses["product a / b"], "$statuses")
        val order = report.findings.single { it.expression == "a >= b" }
        assertEquals(FindingStatus.ASSERTION_GAP to ComparisonInfo("a", ">=", "b"), order.status to order.comparison, "$order")
        assertEquals(FindingStatus.KILLED, statuses["accepted s != null || s.isValid()"], "$statuses")
        assertEquals(FindingStatus.KILLED, statuses["accepted s.isValid()"], "$statuses")

        // Resuming evaluates the missing verdict only and does not try the rejected probes again.
        val lost = report.findings.single { it.rule == "extreme-swap" }.id
        checkpoint.writeText(checkpoint.readLines().filter { "\"$lost\"" !in it }.joinToString("\n", postfix = "\n"))
        assertTrue(messages.any { "do not compile" in it } && messages.any { "falling back" in it }, "$messages")
        messages.clear()
        val resumed = CampaignEngine().run(options)
        assertEquals(statuses, resumed.statuses())
        assertEquals(report.findings.size - 1, resumed.counts.resumed)
        assertTrue(messages.none { "do not compile" in it || "falling back" in it || "failed to compile" in it }, "$messages")
        assertTrue(resumed.warnings.orEmpty().none { "failed to compile" in it }, "${resumed.warnings}")
        assertEquals(0, resumed.counts.sourceRuns, "${resumed.counts}")
        assertEquals(null, resumed.counts.sourceFallbackReasons?.get("probe-compile-fallback"), "${resumed.counts}")
    }

    private fun Finding.enclosingFunction(root: File): String =
        root.resolve(file).readLines()[line - 1].substringAfter("fun ").substringBefore('(')

    private fun killedIds(report: CampaignReport) = report.findings.filter { it.status == FindingStatus.KILLED }.map { "${it.line} ${it.rule} ${it.mutation}" }.sorted()

    private fun options(root: File) = CampaignOptions(rootDir = root, jobs = 2, useWarmWorkspace = false)

    private fun run(root: File, verifySurvivors: Boolean): CampaignReport = CampaignEngine().run(options(root).copy(verifySurvivors = verifySurvivors))

    private fun createProject(root: File) {
        root.resolve("settings.gradle.kts").writeText("rootProject.name = \"broad\"\n")
        root.resolve("build.gradle.kts").writeText(
            """
            plugins { kotlin("jvm") version "2.0.21" }
            repositories { mavenCentral() }
            dependencies {
                testImplementation(platform("org.junit:junit-bom:5.11.4"))
                testImplementation("org.junit.jupiter:junit-jupiter")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
            }
            tasks.test { useJUnitPlatform() }
            """.trimIndent() + "\n",
        )
        root.resolve("src/main/kotlin/App.kt").apply { parentFile.mkdirs() }.writeText(
            """
            class Tag(val name: String) { operator fun plus(other: Tag) = Tag(name + other.name) }
            fun join(a: Tag, b: Tag): Tag = a + b
            fun price(unit: Int, count: Int): Int = unit * count
            fun isOpen(paid: Boolean, waived: Boolean): Boolean = !(paid || waived)
            fun isLarge(n: Int): Boolean = n >= 10
            fun cheapest(xs: List<Int>): Int = minOf(xs.first(), xs.last())
            fun ordered(xs: List<Int>): List<Int> = xs.sorted()
            fun allPositive(xs: List<Int>): Boolean = xs.all { it > 0 }
            fun label(name: String?): String = name ?: "guest"
            fun lookup(key: String): String? { return key }
            fun parse(text: String): Int = try { text.toInt() } catch (e: NumberFormatException) { 0 }
            fun record(log: MutableList<Int>, n: Int) {
                if (n == 0) return
                log.add(n)
            }
            """.trimIndent() + "\n",
        )
        root.resolve("src/test/kotlin/AppTest.kt").apply { parentFile.mkdirs() }.writeText(
            """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Test

            class AppTest {
                @Test fun values() {
                    assertEquals("ab", join(Tag("a"), Tag("b")).name)
                    assertEquals(6, price(2, 3))
                    assertEquals(listOf(false, false, true), listOf(isOpen(true, false), isOpen(false, true), isOpen(false, false)))
                    assertEquals(listOf(false, true, true), listOf(9, 10, 11).map(::isLarge))
                    assertEquals(1, cheapest(listOf(1, 5)))
                    assertEquals(listOf(7), ordered(listOf(7)))
                    assertEquals(listOf(true, false, false), listOf(1, 0, -1).map { allPositive(listOf(it)) })
                    assertEquals("guest", label(null))
                    assertEquals("k", lookup("k"))
                    assertEquals(listOf(4, 0), listOf("4", "x").map(::parse))
                    val log = mutableListOf<Int>()
                    record(log, 3)
                    assertEquals(listOf(3), log)
                    record(log, 0)
                    record(log, -1)
                    assertEquals(3, log.first())
                }
            }
            """.trimIndent() + "\n",
        )
    }
}
