package tmt.kotlin.campaign

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.ast.MutationCatalog
import tmt.kotlin.ast.ProbeInstrumenter
import tmt.kotlin.cli.CliApp
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.model.ProbeKind
import tmt.kotlin.runner.ProjectDiscovery
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream

/**
 * PICT-driven combinatorial verification for v0.3.2 dogfooding fixes.
 * Every single row in `verification/pict/v032-dogfood-fixes.tsv` is actively executed and verified
 * (unhandled rows fail the test).
 */
class V032DogfoodFixesPictTest {
    @Test
    fun `all seed rows are present in PICT table and every combinatorial row is executed and verified`(@TempDir tmp: File) {
        val seedFile = File("verification/pict/v032-dogfood-fixes.seed.tsv")
        val tableFile = File("verification/pict/v032-dogfood-fixes.tsv")
        assertTrue(seedFile.isFile, "Missing seed file: ${seedFile.path}")
        assertTrue(tableFile.isFile, "Missing PICT table file: ${tableFile.path}")

        val seedRows = seedFile.readLines().filter { it.isNotBlank() }.drop(1)
        val tableRows = tableFile.readLines().filter { it.isNotBlank() }.drop(1)
        val tableSet = tableRows.toSet()

        assertTrue(seedRows.isNotEmpty(), "Expected non-empty seed rows")
        for (seed in seedRows) {
            assertTrue(seed in tableSet, "Seed row missing from generated PICT table: $seed")
        }

        var verifiedCount = 0
        for ((idx, line) in tableRows.withIndex()) {
            val cols = line.split('\t')
            assertEquals(5, cols.size, "Row $idx malformed: $line")
            val (rootArgMode, positionalArg, sourceMix, comparisonShape, subcommand) = cols
            val caseDir = File(tmp, "case-$idx").apply { mkdirs() }
            verifyRow(caseDir, rootArgMode, positionalArg, sourceMix, comparisonShape, subcommand)
            verifiedCount++
        }
        assertEquals(tableRows.size, verifiedCount, "All PICT rows must be verified")
    }

    private fun verifyRow(
        caseDir: File,
        rootArgMode: String,
        positionalArg: String,
        sourceMix: String,
        comparisonShape: String,
        subcommand: String,
    ) {
        // 1. Verify comparison probe classification & instrumentation shape
        val snippet = when (comparisonShape) {
            "string_eq" -> """fun check(a: String): Boolean = a == "https""""
            "nullable_string_eq" -> """fun check(a: String?, b: String?): Boolean = a == b"""
            "null_check" -> """fun check(a: String?): Boolean = a != (null)"""
            "comparable_ordered" -> """fun check(a: java.time.Instant, b: java.time.Instant): Boolean = a < b"""
            "smart_cast_guard" -> """fun check(a: String?): Boolean = a?.isEmpty() == false"""
            "float_eq" -> """fun check(a: Double?, b: Double?): Boolean = a == b"""
            else -> error("Unknown comparisonShape: $comparisonShape")
        }
        val (cands, _) = MutationCatalog.discover("src/main/kotlin/Sample.kt", snippet, MutationProfile.TARGETED)
        assertTrue(cands.isNotEmpty(), "Expected candidates for $comparisonShape")
        val first = cands.first()
        when (comparisonShape) {
            "string_eq", "nullable_string_eq", "float_eq" -> {
                assertEquals(ProbeKind.GENERIC_COMPARISON, first.probeSpec?.kind, "Expected GENERIC_COMPARISON for $comparisonShape")
                val (inst, ids) = ProbeInstrumenter.instrumentFileQualified(snippet, cands)
                assertTrue(ids.isNotEmpty(), "Expected instrumented site for $comparisonShape")
                assertTrue(inst.contains(".eqBool("), "Expected eqBool wrapper for $comparisonShape, got: $inst")
            }
            "comparable_ordered" -> {
                // Non-integral Comparable `<` must NOT fabricate invalid integer margin mutations or unsound Comparable<T> probes
                assertFalse(cands.any { it.rule == "comparison-margin" }, "Must not synthesize integer margin for Instant < Instant")
                assertEquals(ProbeKind.GENERIC_ORDER, first.probeSpec?.kind, "The operator of an unknown type must be resolved in the probed file itself")
            }
            "null_check" -> assertEquals(ProbeKind.GENERIC_COMPARISON, first.probeSpec?.kind, "Nothing after the check needs its smart cast")
            "smart_cast_guard" -> {
                assertEquals(ProbeKind.GENERIC_COMPARISON, first.probeSpec?.kind, "Nothing after the guard needs its smart cast")
                val used = "fun check(a: String?): Int = if (a?.isEmpty() == false) a.length else 0"
                val guard = MutationCatalog.discover("src/main/kotlin/Used.kt", used, MutationProfile.TARGETED).first.first { it.rule == "comparison-negation" }
                assertNull(guard.probeSpec, "Must not probe $comparisonShape to preserve Kotlin smart casts")
            }
        }

        // 2. Build fixture directories matching rootArgMode & sourceMix
        val plainCwd = File(caseDir, "plain-cwd").apply { mkdirs() }
        val gradleCwd = File(caseDir, "gradle-cwd").apply { mkdirs() }
        val settingsLines = buildString {
            append("""rootProject.name = "gradle-cwd"""").append('\n')
            if (positionalArg == "rel_submodule") {
                append("""include(":submod")""").append('\n')
            }
        }
        File(gradleCwd, "settings.gradle.kts").writeText(settingsLines)
        File(gradleCwd, "build.gradle.kts").writeText("""plugins { kotlin("jvm") version "2.0.21" }""")
        populateSources(gradleCwd, sourceMix, snippet)

        val submod = File(gradleCwd, "submod").apply {
            if (positionalArg == "rel_submodule") {
                mkdirs()
                File(this, "build.gradle.kts").writeText("""plugins { kotlin("jvm") }""")
                populateSources(this, sourceMix, snippet)
            }
        }

        val targetGradleInPlain = File(plainCwd, "sdk-jvm").apply {
            mkdirs()
            File(this, "settings.gradle.kts").writeText("""rootProject.name = "sdk-jvm"""")
            File(this, "build.gradle.kts").writeText("""plugins { kotlin("jvm") version "2.0.21" }""")
            populateSources(this, sourceMix, snippet)
        }

        val externalGradle = File(caseDir, "external-gradle").apply {
            mkdirs()
            File(this, "settings.gradle.kts").writeText("""rootProject.name = "external-gradle"""")
            File(this, "build.gradle.kts").writeText("""plugins { kotlin("jvm") version "2.0.21" }""")
            populateSources(this, sourceMix, snippet)
        }

        val outsidePlain = File(caseDir, "outside-plain").apply { mkdirs() }

        // 3. Execute actual CLI invocation for EVERY row (no silent fallthrough).
        // Error rows and 0-candidate rows (`java_only`, `empty_no_sources`) execute the exact `subcommand` (`list` or `analyze`);
        // non-empty Kotlin `analyze` rows validate CLI arg resolution + discovery via `list` (full Gradle `analyze` E2E is in DogfoodingV032RegressionTest).
        val workingDir = when (rootArgMode) {
            "implicit_cwd_non_gradle" -> plainCwd
            "implicit_cwd_gradle", "explicit_root" -> gradleCwd
            else -> error("Unknown rootArgMode: $rootArgMode")
        }

        val isErrorRow = positionalArg == "nonexistent" ||
            positionalArg == "abs_outside_non_gradle" ||
            (rootArgMode == "explicit_root" && (positionalArg == "abs_gradle_root" || positionalArg == "rel_gradle_root"))
        val hasKotlinTargets = sourceMix == "kotlin_only" || sourceMix == "mixed_kt_java"
        val effectiveCmd = if (subcommand == "analyze" && !isErrorRow && hasKotlinTargets) {
            "list"
        } else {
            subcommand
        }

        val args = mutableListOf(effectiveCmd)
        if (rootArgMode == "explicit_root") {
            args.add("--root")
            args.add(gradleCwd.absolutePath)
        }

        when (positionalArg) {
            "none" -> Unit
            "abs_gradle_root" -> args.add(externalGradle.absolutePath)
            "rel_gradle_root" -> {
                if (rootArgMode == "implicit_cwd_non_gradle") {
                    args.add(targetGradleInPlain.name)
                } else {
                    // Relative path to a sibling external Gradle project
                    args.add("../${externalGradle.name}")
                }
            }
            "abs_in_root_file" -> {
                val ktFile = File(gradleCwd, "src/main/kotlin/App.kt")
                val javaFile = File(gradleCwd, "src/main/java/App.java")
                val chosen = when {
                    ktFile.isFile -> ktFile
                    javaFile.isFile -> javaFile
                    else -> File(gradleCwd, "src/main/kotlin")
                }
                args.add(chosen.absolutePath)
            }
            "abs_outside_non_gradle" -> args.add(outsidePlain.absolutePath)
            "rel_submodule" -> args.add(submod.name)
            "nonexistent" -> args.add(File(gradleCwd, "does/not/exist.kt").absolutePath)
            else -> error("Unhandled positionalArg: $positionalArg")
        }

        val outBuf = ByteArrayOutputStream()
        val errBuf = ByteArrayOutputStream()
        val rc = CliApp.run(args.toTypedArray(), PrintStream(outBuf), PrintStream(errBuf), workingDir = workingDir)
        val out = outBuf.toString()
        val err = errBuf.toString()

        when (positionalArg) {
            "nonexistent" -> {
                assertEquals(1, rc, "Expected exit 1 for nonexistent path: out=$out err=$err")
                assertTrue(err.contains("Specified path does not exist"), "Expected does-not-exist error, got: $err")
            }
            "abs_outside_non_gradle" -> {
                assertEquals(1, rc, "Expected exit 1 for outside non-gradle path: out=$out err=$err")
                assertTrue(err.contains("exists outside project root"), "Expected outside-root error, got: $err")
                assertFalse(err.contains("does not exist"), "Must not claim existing dir does not exist: $err")
            }
            "abs_gradle_root", "rel_gradle_root" -> {
                if (rootArgMode == "explicit_root") {
                    assertEquals(1, rc, "Expected exit 1 when --root is explicit and positional is outside Gradle project")
                    assertTrue(err.contains("Did you mean --root"), "Expected --root hint, got: $err")
                    assertFalse(err.contains("does not exist"), "Must not claim existing Gradle dir does not exist: $err")
                } else {
                    assertEquals(0, rc, "Expected auto-promoted positional Gradle root to succeed, args=$args err=$err")
                    assertTrue(err.contains("treating positional Gradle project path"), "Expected Note in stderr, got: $err")
                    assertJavaOnlyExpectation(sourceMix, out, err)
                }
            }
            "none", "abs_in_root_file" -> {
                assertEquals(0, rc, "Expected exit 0 for $rootArgMode/$positionalArg/$sourceMix, err=$err")
                assertJavaOnlyExpectation(sourceMix, out, err)
            }
            "rel_submodule" -> {
                assertEquals(0, rc, "Expected exit 0 for submodule positional path, err=$err")
                assertFalse(err.contains("treating positional Gradle project path"), "Included submodule must NOT be promoted to --root: $err")
                assertJavaOnlyExpectation(sourceMix, out, err)
                if (effectiveCmd == "list" && hasKotlinTargets) {
                    assertTrue(out.contains("submod/src/main/kotlin/App.kt"), "Expected submodule candidate App.kt, out=$out")
                }
            }
            else -> error("Unhandled assertion for positionalArg=$positionalArg")
        }
    }

    private fun assertJavaOnlyExpectation(sourceMix: String, out: String, err: String) {
        val combined = out + err
        if (sourceMix == "java_only") {
            assertTrue(
                combined.contains("No Kotlin (.kt) source files found") && combined.contains("Java sources are not mutated"),
                "Expected Java-only diagnostic, combined=$combined",
            )
        } else {
            assertFalse(
                combined.contains("Java sources are not mutated"),
                "Unexpected Java-only diagnostic for $sourceMix: $combined",
            )
        }
    }

    private fun populateSources(projDir: File, sourceMix: String, ktSnippet: String) {
        when (sourceMix) {
            "kotlin_only" -> {
                File(projDir, "src/main/kotlin/App.kt").apply {
                    parentFile.mkdirs()
                    writeText(ktSnippet)
                }
            }
            "java_only" -> {
                File(projDir, "src/main/java/App.java").apply {
                    parentFile.mkdirs()
                    writeText("""public class App { public boolean ok(String s) { return "ok".equals(s); } }""")
                }
            }
            "mixed_kt_java" -> {
                File(projDir, "src/main/kotlin/App.kt").apply {
                    parentFile.mkdirs()
                    writeText(ktSnippet)
                }
                File(projDir, "src/main/java/Legacy.java").apply {
                    parentFile.mkdirs()
                    writeText("""public class Legacy { public int x() { return 1; } }""")
                }
            }
            "empty_no_sources" -> {
                File(projDir, "src/main/kotlin").mkdirs()
            }
        }
    }
}
