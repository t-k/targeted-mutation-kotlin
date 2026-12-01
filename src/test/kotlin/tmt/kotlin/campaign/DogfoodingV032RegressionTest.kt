package tmt.kotlin.campaign

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.ast.MutationCatalog
import tmt.kotlin.ast.ProbeInstrumenter
import tmt.kotlin.cli.CliApp
import tmt.kotlin.model.CampaignReport
import tmt.kotlin.model.EvidenceTag
import tmt.kotlin.model.Finding
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.model.ProbeKind
import tmt.kotlin.report.OutputFormat
import tmt.kotlin.report.Reporters
import tmt.kotlin.runner.ProjectDiscovery
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files

/**
 * Targeted regression and E2E tests for v0.3.2 dogfooding fixes:
 * - OB-54/OB-55: Positional Gradle project root promotion (independent nested build vs included submodule vs symlink),
 *   absolute paths, and accurate outside-root errors
 * - OB-56: Java-only Gradle project diagnostics in list, analyze (text/markdown/json/sarif), and --fail-on-empty
 * - OB-57/OB-58: Generic equality (`eqBool`) shared-replay probes preserving Kotlin static typing,
 *   nullable Float?/Double? IEEE-754 semantics, smart casts, and BigDecimal/Instant soundness
 * - OB-59: Markdown summary `Timed out` count display
 */
class DogfoodingV032RegressionTest {
    @Test
    fun `positional absolute Gradle project path works without --root and loads project tmt toml`(@TempDir tmp: File) {
        val projDir = File(tmp, "external-jvm-sdk").apply { mkdirs() }
        File(projDir, "build.gradle.kts").writeText("""plugins { kotlin("jvm") version "2.0.21" }""")
        File(projDir, ".tmt.toml").writeText("""exclude = ["**/Excluded.kt"]""")
        File(projDir, "src/main/kotlin/Included.kt").apply {
            parentFile.mkdirs()
            writeText("""fun ok(scheme: String): Boolean = scheme == "https"""")
        }
        File(projDir, "src/main/kotlin/Excluded.kt").apply {
            parentFile.mkdirs()
            writeText("""fun ignored(n: Int): Boolean = n > 0""")
        }

        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val rc = CliApp.run(arrayOf("list", projDir.absolutePath), PrintStream(out), PrintStream(err))

        assertEquals(0, rc, "Expected exit 0, err=$err")
        assertTrue(err.toString().contains("treating positional Gradle project path"), "Expected Note in stderr: $err")
        assertTrue(out.toString().contains("Included.kt"), "Expected Included.kt candidate: $out")
        assertFalse(out.toString().contains("Excluded.kt"), "Expected .tmt.toml exclude to apply: $out")
    }

    @Test
    fun `distinguishes independent nested Gradle build, included submodule, and symlink escaping cwd`(@TempDir tmp: File) {
        val parentProj = File(tmp, "parent-gradle").apply { mkdirs() }
        File(parentProj, "settings.gradle.kts").writeText(
            """
            rootProject.name = "parent-gradle"
            include(":included-mod")
            """.trimIndent() + "\n",
        )
        File(parentProj, "build.gradle.kts").writeText("""plugins { kotlin("jvm") }""")
        File(parentProj, ".tmt.toml").writeText("""exclude = ["**/ParentExcluded.kt"]""")

        // 1. Included submodule: must NOT be promoted to --root
        val includedMod = File(parentProj, "included-mod").apply {
            mkdirs()
            File(this, "build.gradle.kts").writeText("""plugins { kotlin("jvm") }""")
            File(this, "src/main/kotlin/Mod.kt").apply {
                parentFile.mkdirs()
                writeText("""fun m(x: Int): Boolean = x > 0""")
            }
        }
        val modOut = ByteArrayOutputStream()
        val modErr = ByteArrayOutputStream()
        val modRc = CliApp.run(arrayOf("list", includedMod.name), PrintStream(modOut), PrintStream(modErr), workingDir = parentProj)
        assertEquals(0, modRc, "Included submodule failed: $modErr")
        assertFalse(modErr.toString().contains("treating positional Gradle project path"), "Included submodule must not be promoted: $modErr")
        assertTrue(modOut.toString().contains("included-mod/src/main/kotlin/Mod.kt"), "Expected parent-relative path: $modOut")

        // 2. Independent nested build (own settings.gradle.kts, not included in parent): MUST be promoted & load its own .tmt.toml
        val nestedStandalone = File(parentProj, "nested-standalone").apply {
            mkdirs()
            File(this, "settings.gradle.kts").writeText("""rootProject.name = "nested-standalone"""")
            File(this, "build.gradle.kts").writeText("""plugins { kotlin("jvm") }""")
            File(this, ".tmt.toml").writeText("""exclude = ["**/NestedExcluded.kt"]""")
            File(this, "src/main/kotlin/Keep.kt").apply {
                parentFile.mkdirs()
                writeText("""fun keep(s: String): Boolean = s == "ok"""")
            }
            File(this, "src/main/kotlin/NestedExcluded.kt").apply {
                parentFile.mkdirs()
                writeText("""fun drop(x: Int): Boolean = x > 0""")
            }
        }
        val nestedOut = ByteArrayOutputStream()
        val nestedErr = ByteArrayOutputStream()
        val nestedRc = CliApp.run(arrayOf("list", nestedStandalone.name), PrintStream(nestedOut), PrintStream(nestedErr), workingDir = parentProj)
        assertEquals(0, nestedRc, "Independent nested build failed: $nestedErr")
        assertTrue(nestedErr.toString().contains("treating positional Gradle project path"), "Independent nested build should be promoted: $nestedErr")
        assertTrue(nestedOut.toString().contains("src/main/kotlin/Keep.kt"), "Expected Keep.kt relative to nested root: $nestedOut")
        assertFalse(nestedOut.toString().contains("NestedExcluded.kt"), "Expected nested .tmt.toml exclude to apply: $nestedOut")

        // 3. Symlink inside cwd pointing to external Gradle dir: must NOT be promoted; must be rejected by boundary check
        val externalTarget = File(tmp, "external-target").apply {
            mkdirs()
            File(this, "build.gradle.kts").writeText("""plugins { kotlin("jvm") }""")
        }
        val symlinkInsideCwd = File(parentProj, "escape-link")
        Files.createSymbolicLink(symlinkInsideCwd.toPath(), externalTarget.toPath())
        val linkOut = ByteArrayOutputStream()
        val linkErr = ByteArrayOutputStream()
        val linkRc = CliApp.run(arrayOf("list", symlinkInsideCwd.name), PrintStream(linkOut), PrintStream(linkErr), workingDir = parentProj)
        assertEquals(1, linkRc, "Symlink escaping cwd must be rejected, out=$linkOut err=$linkErr")
        assertFalse(linkErr.toString().contains("treating positional Gradle project path"), "Symlink must not be auto-promoted: $linkErr")
        assertTrue(linkErr.toString().contains("outside project root"), "Expected boundary rejection: $linkErr")
    }

    @Test
    fun `explicit --root with external Gradle project path suggests --root instead of claiming path does not exist`(@TempDir tmp: File) {
        val projA = File(tmp, "proj-a").apply {
            mkdirs()
            File(this, "build.gradle.kts").writeText("""plugins { kotlin("jvm") }""")
        }
        val projB = File(tmp, "proj-b").apply {
            mkdirs()
            File(this, "build.gradle.kts").writeText("""plugins { java }""")
        }

        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val rc = CliApp.run(arrayOf("list", "--root", projA.absolutePath, projB.absolutePath), PrintStream(out), PrintStream(err))

        assertEquals(1, rc)
        assertTrue(err.toString().contains("Did you mean --root"), "Expected --root hint, got: $err")
        assertFalse(err.toString().contains("does not exist"), "Must not report existing directory as missing: $err")
    }

    @Test
    fun `absolute file path inside --root is resolved cleanly`(@TempDir tmp: File) {
        val projDir = File(tmp, "abs-in-root").apply { mkdirs() }
        File(projDir, "build.gradle.kts").writeText("""plugins { kotlin("jvm") }""")
        val targetFile = File(projDir, "src/main/kotlin/Target.kt").apply {
            parentFile.mkdirs()
            writeText("""fun check(x: Int): Boolean = x >= 10""")
        }

        val discovered = ProjectDiscovery.discover(rootDir = projDir, explicitPaths = listOf(targetFile.absolutePath))
        assertEquals(1, discovered.kotlinSourceFiles.size)
        assertEquals(targetFile.canonicalFile, discovered.kotlinSourceFiles.single())
    }

    @Test
    fun `java-only Gradle project emits helpful diagnostic on list, analyze, SARIF, and --fail-on-empty`(@TempDir tmp: File) {
        val javaProj = File(tmp, "sdks-jvm").apply { mkdirs() }
        File(javaProj, "build.gradle").writeText("plugins { id 'java' }\n")
        File(javaProj, "src/main/java/demo/Client.java").apply {
            parentFile.mkdirs()
            writeText("package demo; public class Client { public boolean ok(int code) { return code >= 200; } }\n")
        }

        // 1. list --format json: stdout stays valid empty JSON array, stderr explains Java-only
        val jsonOut = ByteArrayOutputStream()
        val jsonErr = ByteArrayOutputStream()
        val listRc = CliApp.run(arrayOf("list", "--format", "json", javaProj.absolutePath), PrintStream(jsonOut), PrintStream(jsonErr))
        assertEquals(0, listRc, "Expected exit 0, err=$jsonErr")
        val parsedArray = Json.parseToJsonElement(jsonOut.toString()).jsonArray
        assertTrue(parsedArray.isEmpty(), "Expected empty JSON array")
        assertTrue(jsonErr.toString().contains("found 1 .java file(s); Java sources are not mutated"), "Expected Java-only stderr note: $jsonErr")

        // 2. list --fail-on-empty and analyze --fail-on-empty: both exit 1 with Java-only detail
        for (cmd in listOf("list", "analyze")) {
            val failOut = ByteArrayOutputStream()
            val failErr = ByteArrayOutputStream()
            val failRc = CliApp.run(arrayOf(cmd, "--fail-on-empty", "--root", javaProj.absolutePath), PrintStream(failOut), PrintStream(failErr))
            assertEquals(1, failRc, "Expected exit 1 for $cmd --fail-on-empty")
            assertTrue(failOut.toString().isEmpty(), "Expected empty stdout on error for $cmd")
            assertTrue(failErr.toString().contains("Java sources are not mutated"), "Expected Java-only detail in $cmd error: $failErr")
        }

        // 3. analyze: warning present in text, markdown, json, and SARIF toolExecutionNotifications
        val engine = CampaignEngine()
        val report = engine.run(CampaignOptions(rootDir = javaProj))
        assertEquals(0, report.exitCode)
        assertTrue(report.warnings?.any { it.contains("Java sources are not mutated") } == true, "Expected warning in report: ${report.warnings}")
        assertTrue(Reporters.format(report, OutputFormat.TEXT).contains("Java sources are not mutated"))
        assertTrue(Reporters.format(report, OutputFormat.MARKDOWN).contains("Java sources are not mutated"))
        val sarif = Json.parseToJsonElement(Reporters.format(report, OutputFormat.SARIF)).jsonObject
        val notifications = sarif["runs"]!!.jsonArray[0].jsonObject["invocations"]!!.jsonArray[0]
            .jsonObject["toolExecutionNotifications"]!!.jsonArray
        assertTrue(
            notifications.any { it.jsonObject["message"]!!.jsonObject["text"]!!.jsonPrimitive.content.contains("Java sources are not mutated") },
            "Expected Java-only warning in SARIF toolExecutionNotifications: $notifications",
        )
    }

    @Test
    fun `equality comparisons use eqBool wrapper while null checks, safe-call smart casts, and non-integral ordered comparisons stay safe`() {
        val source = """
            import java.math.BigDecimal
            import java.time.Instant

            enum class Mode { FAST, SAFE }

            fun checkAll(
                scheme: String,
                optA: String?,
                optB: String?,
                mode: Mode,
                now: Instant,
                deadline: Instant,
                bd1: BigDecimal,
                bd2: BigDecimal,
                d1: Double?,
                d2: Double?,
                n: Int,
                limit: Int,
            ): Boolean {
                val a = scheme == "https"
                val b = optA == optB
                val c = mode != Mode.SAFE
                val d = now < deadline
                val e = bd1 <= bd2
                val f = d1 == d2
                val g = optA != (null)
                val h = optA?.isEmpty() == false
                val i = n < limit
                return a && b && c && d && e && f && g && h && i
            }
        """.trimIndent()

        val (cands, _) = MutationCatalog.discover("src/main/kotlin/Net.kt", source, MutationProfile.TARGETED)
        val byExpr = cands.groupBy { it.expression }

        // Equality comparisons use GENERIC_COMPARISON (eqBool wrapper)
        assertEquals(ProbeKind.GENERIC_COMPARISON, byExpr["""scheme == "https""""]?.first()?.probeSpec?.kind)
        assertEquals(ProbeKind.GENERIC_COMPARISON, byExpr["optA == optB"]?.first()?.probeSpec?.kind)
        assertEquals(ProbeKind.GENERIC_COMPARISON, byExpr["mode != Mode.SAFE"]?.first()?.probeSpec?.kind)
        assertEquals(ProbeKind.GENERIC_COMPARISON, byExpr["d1 == d2"]?.first()?.probeSpec?.kind)

        // Integral ordered variable comparison still uses INT_VAR_COMPARISON + comparison-margin
        assertEquals(ProbeKind.INT_VAR_COMPARISON, byExpr["n < limit"]?.first()?.probeSpec?.kind)
        assertTrue(byExpr["n < limit"]!!.any { it.rule == "comparison-margin" })

        // Mixed Int/Double, Long/Int, and Short/Short must NOT fabricate unsound integer margins
        val mixedSrc = """
            fun intVsDouble(n: Int, d: Double): Boolean = n < d
            fun longVsInt(x: Long, lim: Int): Boolean = x < lim
            fun shortVsShort(a: Short, b: Short): Boolean = a < b
            enum class Flag { ON, OFF }
            fun nullableEnumSmartCast(m: Flag?): Int = if (m == Flag.ON) m.ordinal else -1
        """.trimIndent()
        val (mixedCands, _) = MutationCatalog.discover("src/main/kotlin/Mixed.kt", mixedSrc, MutationProfile.TARGETED)
        assertFalse(mixedCands.any { it.rule == "comparison-margin" }, "Must not synthesize margin for Int/Double, Long/Int, or Short/Short: $mixedCands")
        assertNull(
            mixedCands.firstOrNull { it.expression == "m == Flag.ON" }?.probeSpec,
            "Nullable enum equality in if-condition must NOT be probed to preserve smart cast on m.ordinal",
        )

        // Non-integral ordered comparisons (Instant, BigDecimal) must NOT fabricate integer margins or unsound Comparable probes
        assertFalse(byExpr["now < deadline"]!!.any { it.rule == "comparison-margin" })
        assertNull(byExpr["now < deadline"]?.first()?.probeSpec)
        assertFalse(byExpr["bd1 <= bd2"]!!.any { it.rule == "comparison-margin" })
        assertNull(byExpr["bd1 <= bd2"]?.first()?.probeSpec)

        // Parenthesized null check & safe-call smart-cast comparison must NOT be probed
        assertNull(byExpr["optA != (null)"]?.first()?.probeSpec)
        assertNull(byExpr["optA?.isEmpty() == false"]?.first()?.probeSpec)

        val (instrumented, ids) = ProbeInstrumenter.instrumentFileQualified(source, cands)
        assertEquals(5, ids.size, "Expected 4 eqBool + 1 int-var cmp sites, got ids=$ids")
        assertTrue(instrumented.contains(".eqBool("), "Expected eqBool wrapper for equality comparisons")
        assertTrue(instrumented.contains(".cmp("), "Expected cmp for integral ordered comparison")
        assertTrue(instrumented.contains("optA != (null)"), "Null check must remain untouched")
        assertTrue(instrumented.contains("optA?.isEmpty() == false"), "Safe-call smart-cast guard must remain untouched")
    }

    @Test
    fun `real Gradle E2E runs String, nullable String, Enum, nullable Double and Float IEEE-754 via eqBool shared-replay with zero source runs`(
        @TempDir tmp: File,
    ) {
        val projectDir = File(tmp, "shared-eq-e2e").apply { mkdirs() }
        File(projectDir, "settings.gradle.kts").writeText("""rootProject.name = "shared-eq-e2e"""")
        File(projectDir, "build.gradle.kts").writeText(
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
        File(projectDir, "src/main/kotlin/demo/Endpoint.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                package demo

                enum class Scope { RUNNABLE, IDLE }

                fun isHttps(scheme: String): Boolean = scheme == "https"

                fun sameScheme(a: String?, b: String?): Boolean = a == b

                fun isRunnable(scope: Scope): Boolean = scope == Scope.RUNNABLE

                fun eqNullableDouble(x: Double?, y: Double?): Boolean = x == y

                fun eqNullableFloat(x: Float?, y: Float?): Boolean = x == y

                fun safeCallSmartCast(s: String?): Int = if (s?.isEmpty() == false) s.length else 0

                fun nullableEnumSmartCast(s: Scope?): Int = if (s == Scope.RUNNABLE) s.ordinal else -1

                fun neverCalled(s: String): Boolean = s == "unused"
                """.trimIndent() + "\n",
            )
        }
        File(projectDir, "src/test/kotlin/demo/EndpointTest.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                package demo

                import org.junit.jupiter.api.Assertions.assertEquals
                import org.junit.jupiter.api.Assertions.assertFalse
                import org.junit.jupiter.api.Assertions.assertTrue
                import org.junit.jupiter.api.Test

                class EndpointTest {
                    @Test
                    fun testEndpointComparisons() {
                        assertTrue(isHttps("https"))
                        assertFalse(isHttps("http"))
                        assertTrue(sameScheme("http", "http"))
                        assertFalse(sameScheme("http", null))
                        assertTrue(isRunnable(Scope.RUNNABLE))
                        // Nullable IEEE-754 semantics MUST be preserved by eqBool wrapper:
                        // Double? / Float? use IEEE-754 equality (-0.0 == 0.0 is true, NaN == NaN is false)
                        assertTrue(eqNullableDouble(-0.0, 0.0))
                        assertFalse(eqNullableDouble(Double.NaN, Double.NaN))
                        assertFalse(eqNullableDouble(null, 0.0))
                        assertTrue(eqNullableFloat(-0.0f, 0.0f))
                        assertFalse(eqNullableFloat(Float.NaN, Float.NaN))
                        assertEquals(3, safeCallSmartCast("abc"))
                        assertEquals(0, safeCallSmartCast(null))
                        assertEquals(0, nullableEnumSmartCast(Scope.RUNNABLE))
                        assertEquals(-1, nullableEnumSmartCast(null))
                    }
                }
                """.trimIndent() + "\n",
            )
        }

        val engine = CampaignEngine()
        val report = engine.run(
            CampaignOptions(
                rootDir = projectDir,
                profile = MutationProfile.TARGETED,
            ),
        )

        report.counts.verifyIdentities()
        assertEquals(0, report.counts.incomplete, "Expected 0 incomplete findings, findings=${report.findings}")
        // safeCallSmartCast and nullableEnumSmartCast use source-replay (2 runs) to preserve smart casts; all 6 equality comparisons use shared-replay!
        assertEquals(2, report.counts.sourceRuns, "Only smart-cast guards should fall back to source-replay, counts=${report.counts}")
        assertEquals(5, report.counts.mutationReplays, "Expected 5 shared-replay executions for reached equality sites, counts=${report.counts}")

        // Candidate-level assertions by line/expression
        fun findByLineAndExpr(expr: String, lineContains: String): Finding? {
            val lines = File(projectDir, "src/main/kotlin/demo/Endpoint.kt").readLines()
            val expectedLine = lines.indexOfFirst { it.contains(lineContains) } + 1
            return report.findings.firstOrNull { it.line == expectedLine && it.expression == expr }
        }

        assertEquals(FindingStatus.KILLED, findByLineAndExpr("""scheme == "https"""", "fun isHttps")?.status)
        assertEquals(FindingStatus.KILLED, findByLineAndExpr("a == b", "fun sameScheme")?.status)
        assertEquals(FindingStatus.KILLED, findByLineAndExpr("scope == Scope.RUNNABLE", "fun isRunnable")?.status)
        assertEquals(FindingStatus.KILLED, findByLineAndExpr("x == y", "fun eqNullableDouble")?.status)
        assertEquals(FindingStatus.KILLED, findByLineAndExpr("x == y", "fun eqNullableFloat")?.status)
        // Mutating `s?.isEmpty() == false` or `s == Scope.RUNNABLE` to `!=` breaks Kotlin smart-cast -> NON_VIABLE (baseline compiles cleanly!)
        assertEquals(FindingStatus.NON_VIABLE, findByLineAndExpr("s?.isEmpty() == false", "fun safeCallSmartCast")?.status)
        assertEquals(FindingStatus.NON_VIABLE, findByLineAndExpr("s == Scope.RUNNABLE", "fun nullableEnumSmartCast")?.status)
        assertEquals(FindingStatus.UNREACHED, findByLineAndExpr("""s == "unused"""", "fun neverCalled")?.status)
    }

    @Test
    fun `markdown report displays Timed out count when timedOut is positive`() {
        val timedOutFinding = Finding(
            id = "to-1",
            status = FindingStatus.KILLED,
            evidence = EvidenceTag.REPLAYED,
            file = "src/main/kotlin/Loop.kt",
            line = 10,
            column = 5,
            rule = "comparison-negation",
            expression = "ready == 1",
            mutation = "ready != 1",
            timedOut = true,
            forcedKill = false,
        )
        val counts = VerdictClassifier.buildCounts(
            sites = 1,
            findings = listOf(timedOutFinding),
            mutationReplays = 1,
            sourceRuns = 0,
            avoided = 0,
            auditRuns = 0,
            resumed = 0,
        )
        val report = CampaignReport(
            profile = MutationProfile.TARGETED,
            exitCode = 0,
            counts = counts,
            findings = listOf(timedOutFinding),
        )
        val md = Reporters.format(report, OutputFormat.MARKDOWN)
        assertTrue(md.contains("**Timed out:** 1"), "Expected Timed out count in markdown, got:\n$md")

        val normalFinding = timedOutFinding.copy(id = "ok-1", timedOut = false)
        val normalCounts = VerdictClassifier.buildCounts(
            sites = 1,
            findings = listOf(normalFinding),
            mutationReplays = 1,
            sourceRuns = 0,
            avoided = 0,
            auditRuns = 0,
            resumed = 0,
        )
        val normalMd = Reporters.format(
            CampaignReport(profile = MutationProfile.TARGETED, exitCode = 0, counts = normalCounts, findings = listOf(normalFinding)),
            OutputFormat.MARKDOWN,
        )
        assertFalse(normalMd.contains("**Timed out:**"), "Should omit Timed out when 0, got:\n$normalMd")
    }
}
