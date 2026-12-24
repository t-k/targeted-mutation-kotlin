package tmt.kotlin.integration

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.campaign.CampaignEngine
import tmt.kotlin.campaign.CampaignOptions
import tmt.kotlin.model.CampaignReport
import tmt.kotlin.model.EvidenceTag
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.MutationProfile
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** Runs whole campaigns for v0.3.9 dogfooding findings F-10 (verdict parity), F-12 (phase markers) and F-13 (fallback reasons). */
class DogfoodingV039DiagnosticsGradleTest {
    private val progress = CopyOnWriteArrayList<String>()

    @Test
    fun `gap classification does not depend on the worker pool`(@TempDir root: File) {
        // `isFloat` hides a side effect no test checks, so its equal value is no proof of a missing input. `flag` is pure.
        root.project(
            main = """
                var lookups = 0
                fun isFloat(name: String): Boolean { lookups++; return name.trim() == "Float" }
                fun pick(flag: Boolean): Int { val r = if (flag) 1 else 2; return r }
                fun label(name: String): Int { val r = if (isFloat(name)) 1 else 2; return r }
                fun orDefault(name: String?): String { val r = name?.trim() ?: "none"; return r }
            """,
            test = """
                @org.junit.Test fun runs() { isFloat("Int"); label("Int"); orDefault(null); pick(true) }
            """,
        )
        val options = CampaignOptions(
            rootDir = root,
            profile = MutationProfile.FULL,
            includeRules = setOf("return-value", "condition-constant", "condition-negation", "elvis-operator"),
        )

        val pooled = run(options)
        val gradle = run(options.copy(usePersistentWorkers = false))

        fun verdicts(report: CampaignReport) = report.findings.associate { "${it.line} ${it.rule} ${it.mutation}" to it.status }
        assertEquals(verdicts(pooled), verdicts(gradle))
        val replayed = gradle.findings.filter { it.evidence == EvidenceTag.REPLAYED }.map { it.status }.toSet()
        fun constantCondition(expression: String, value: String) =
            gradle.findings.single { it.rule == "condition-constant" && it.expression == expression && it.mutation == value }.status
        assertEquals(FindingStatus.INPUT_GAP, constantCondition("flag", "true"))
        assertEquals(FindingStatus.ASSERTION_GAP, constantCondition("isFloat(name)", "false"), "Dropping the call also drops its side effect")
        assertTrue(FindingStatus.ASSERTION_GAP in replayed, "${verdicts(gradle)}")
        for (report in listOf(pooled, gradle)) {
            assertFalse(report.warnings.orEmpty().any { it.contains("worker pool not used") }, "${report.warnings}")
        }
        assertTrue(progress.any { it.startsWith("Wave 1 [0/") }, "$progress")
    }

    @Test
    fun `probe compile fallback, skipped worker pool and empty audit are reported`(@TempDir root: File) {
        // `litInt` returns Int, so instrumenting an Int literal typed as Long does not compile.
        root.project(
            main = "fun zero(): Long { val z: Long = 7; return z }",
            test = "@org.junit.Test fun runs() { zero() }",
        )
        root.resolve("src/main/kotlin/Good.kt").writeText("fun one(): Int { val o = 5; return o }\n")
        val options = CampaignOptions(rootDir = root, profile = MutationProfile.FULL, includeRules = setOf("integer-literal"), testFilter = "AppTest", auditCount = 2)

        val single = run(options.copy(includeGlobs = listOf("**/App.kt")))
        assertEquals(2, single.counts.sourceRuns, "${single.counts}")
        assertWarning(single, "falling back 2 candidates to source replay... First compiler error: e: src/main/kotlin/App.kt:")
        assertWarning(single, "--audit 2 cross-checked 0 verdicts")
        assertTrue(progress.any { it.startsWith("Source [0/2]") }, "$progress")

        val mixed = run(options.copy(auditCount = 0))
        assertWarning(mixed, "failed to compile in 1 file(s); falling back 2 candidate(s)")
        assertWarning(mixed, "First compiler error: e: src/main/kotlin/App.kt:")
        assertWarning(mixed, "Persistent worker pool not used (test filter specified: --test 'AppTest')")
        assertEquals(2, mixed.counts.sourceRuns, "${mixed.counts}")
    }

    @Test
    fun `one ill-typed probe does not take the rest of its file to source replay`(@TempDir root: File) {
        // `z` needs a source replay. `wait` takes a Long, but an argument probe keeps the type of the parameter.
        root.project(
            main = """
                fun wait(min: Long): Long = min
                fun waits(): Long = wait(min = 4)
                fun zero(): Long { val z: Long = 7; return z }
                fun one(): Int { val o = 5; return o }
            """,
            test = """
                @org.junit.Test fun runs() {
                    org.junit.Assert.assertEquals(4L, waits())
                    org.junit.Assert.assertEquals(7L, zero())
                    org.junit.Assert.assertEquals(5, one())
                }
            """,
        )
        // `--module :` runs `:test`; this used to build the invalid task name `::test`.
        val report = run(CampaignOptions(rootDir = root, modulePath = ":", profile = MutationProfile.FULL, includeRules = setOf("integer-literal")))
        assertEquals(setOf(FindingStatus.KILLED), report.findings.map { it.status }.toSet(), "${report.findings}")
        assertEquals(setOf(3), report.findings.filter { it.evidence == EvidenceTag.SOURCE_REPLAY }.map { it.line }.toSet(), "${report.findings}")
        assertEquals(listOf(2, 4), listOf(report.counts.sourceRuns, report.counts.mutationReplays), "${report.counts}")
        assertWarning(report, "falling back 2 candidate(s) to source replay and retrying 4 healthy candidate(s)")
    }

    @Test
    fun `literal mutants beyond a type limit get the verdict of the source mutant`(@TempDir root: File) {
        // A probe would pass -128 to `byte` and Int.MIN_VALUE to `wide(Int)`; neither is what the source mutant does.
        root.project(
            main = """
                fun byte(x: Byte): Int = x.toInt()
                fun wide(x: Int): String = "int"
                fun wide(x: Long): String = "long"
                fun limit(): Int = byte(127)
                fun overload(): String = wide(2147483647)
            """,
            test = """
                @org.junit.Test fun runs() {
                    org.junit.Assert.assertEquals(127, limit())
                    org.junit.Assert.assertEquals("int", overload())
                }
            """,
        )
        val report = run(CampaignOptions(rootDir = root, profile = MutationProfile.FULL, includeRules = setOf("integer-literal")))
        assertEquals(
            mapOf(
                "126" to FindingStatus.KILLED,
                "128" to FindingStatus.NON_VIABLE,
                "2147483646" to FindingStatus.ASSERTION_GAP,
                "2147483648" to FindingStatus.KILLED,
            ),
            report.findings.associate { it.mutation to it.status },
            "${report.findings}",
        )
        assertEquals(listOf(2, 2), listOf(report.counts.sourceRuns, report.counts.mutationReplays), "${report.counts}")
    }

    @Test
    fun `failing worker trace is given as the reason for Gradle replays`(@TempDir root: File) {
        root.project(
            main = "fun isAdult(age: Int): Boolean = age >= 18",
            test = """
                @org.junit.Test fun runs() {
                    checkNotNull(System.getProperty("org.gradle.test.worker"))
                    org.junit.Assert.assertTrue(isAdult(18))
                }
            """,
        )
        val report = run(CampaignOptions(rootDir = root, includeRules = setOf("comparison-boundary"), auditCount = 1))
        assertEquals(listOf(FindingStatus.KILLED), report.findings.map { it.status })
        assertWarning(report, "Persistent worker pool not used (worker baseline trace failed: 1 of 1 test(s) failed in the worker)")
        assertEquals(1, report.counts.auditRuns)
        assertFalse(report.warnings.orEmpty().any { it.contains("cross-checked 0") }, "${report.warnings}")
    }

    private fun run(options: CampaignOptions): CampaignReport {
        progress.clear()
        return CampaignEngine().run(options.copy(progressCallback = { progress.add(it) })).also { it.counts.verifyIdentities() }
    }

    private fun assertWarning(report: CampaignReport, text: String) {
        assertTrue(report.warnings.orEmpty().any { it.contains(text) }, "Missing '$text' in ${report.warnings}")
        assertTrue(progress.any { it.contains(text) } || text.startsWith("--audit"), "Missing '$text' in $progress")
    }

    private fun File.project(main: String, test: String) {
        // Pin the wrapper so the fixture does not depend on a system-wide Gradle.
        File("gradlew").copyTo(resolve("gradlew")).setExecutable(true)
        File("gradle/wrapper").copyRecursively(resolve("gradle/wrapper"))
        resolve("settings.gradle.kts").writeText("rootProject.name = \"fixture\"\n")
        resolve("build.gradle.kts").writeText(
            "plugins { kotlin(\"jvm\") version \"2.0.21\" }\nrepositories { mavenCentral() }\ndependencies { testImplementation(\"junit:junit:4.13.2\") }\n",
        )
        resolve("src/main/kotlin/App.kt").apply { parentFile.mkdirs() }.writeText(main.trimIndent() + "\n")
        resolve("src/test/kotlin/AppTest.kt").apply { parentFile.mkdirs() }.writeText("class AppTest {\n${test.trimIndent()}\n}\n")
    }
}
