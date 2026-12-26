package tmt.kotlin.campaign

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.model.CURRENT_TMT_VERSION
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.model.ReportCounts
import tmt.kotlin.model.SurvivorBreakdown
import tmt.kotlin.runner.AndroidE2EConfig
import tmt.kotlin.runner.AndroidE2ERunner
import tmt.kotlin.runner.GradleTestRunner
import tmt.kotlin.runner.ProjectDiscovery
import tmt.kotlin.runner.WorkspaceSnapshot
import java.io.File
import java.nio.file.Path
import java.util.Base64

class V036TsCrossCheckPictTest {

    @Test
    fun `all seed rows exist in v036-ts-cross-check PICT table`() {
        val tsv = File("verification/pict/v036-ts-cross-check.tsv").readLines().filter { it.isNotBlank() }
        val seed = File("verification/pict/v036-ts-cross-check.seed.tsv").readLines().filter { it.isNotBlank() }
        assertTrue(tsv.size > 1, "PICT table must have data rows")
        val rowSet = tsv.drop(1).toSet()
        for (s in seed.drop(1)) {
            assertTrue(s in rowSet, "Seed row missing from PICT table: $s")
        }
    }

    @Test
    fun `execute all v036-ts-cross-check PICT combinations`(@TempDir tempDir: Path) {
        val lines = File("verification/pict/v036-ts-cross-check.tsv").readLines().filter { it.isNotBlank() }
        assertEquals(
            listOf("DirLayout", "FilterPattern", "CompileFailureKind", "ReachabilityGate", "AndroidTraceFetch", "CheckpointDelta"),
            lines.first().split('\t'),
        )
        val engine = CampaignEngine()

        for ((idx, raw) in lines.drop(1).withIndex()) {
            val cols = raw.split('\t')
            val dirLayout = cols[0]
            val filterPattern = cols[1]
            val compileFailureKind = cols[2]
            val reachabilityGate = cols[3]
            val androidTraceFetch = cols[4]
            val checkpointDelta = cols[5]

            val caseDir = tempDir.resolve("case-$idx").toFile().apply { mkdirs() }
            verifyDirAndFilter(caseDir, dirLayout, filterPattern, checkpointDelta, engine)
            verifyCompileFailure(compileFailureKind)
            verifyReachabilityGate(caseDir, reachabilityGate, engine)
            verifyAndroidTrace(tempDir.resolve("adb-$idx").toFile().apply { mkdirs() }, androidTraceFetch)
        }
    }

    private fun verifyDirAndFilter(
        root: File,
        dirLayout: String,
        filterPattern: String,
        checkpointDelta: String,
        engine: CampaignEngine,
    ) {
        File(root, "settings.gradle.kts").writeText("rootProject.name = \"p\"\ninclude(\":sub\")\n")
        File(root, "build.gradle.kts").writeText("plugins { kotlin(\"jvm\") }\n")
        File(root, "sub/build.gradle.kts").apply { parentFile.mkdirs(); writeText("plugins { kotlin(\"jvm\") }\n") }
        File(root, "src/main/kotlin/Base.kt").apply { parentFile.mkdirs(); writeText("fun base(x: Int) = x > 0\n") }

        val expectedIncludedRel: String? = when (dirLayout) {
            "pkg_named_build" -> "src/main/kotlin/build/Pricing.kt"
            "pkg_named_out" -> "src/main/kotlin/out/Writer.kt"
            "pkg_named_states" -> "src/main/kotlin/states/State.kt"
            else -> null
        }
        if (expectedIncludedRel != null) {
            File(root, expectedIncludedRel).apply { parentFile.mkdirs(); writeText("fun m(x: Int) = x > 0\n") }
        }
        val expectedOmittedRel: String? = when (dirLayout) {
            "root_build_dir" -> "build/gen/Gen.kt"
            "submodule_build_dir" -> "sub/build/gen/Gen.kt"
            else -> null
        }
        if (expectedOmittedRel != null) {
            File(root, expectedOmittedRel).apply { parentFile.mkdirs(); writeText("fun g(x: Int) = x > 0\n") }
        }
        val fixtureFile = File(root, "fixtures/build/data.json").apply {
            parentFile.mkdirs()
            writeText("{\"k\":1}")
        }

        val excludeGlobs = when (filterPattern) {
            "glob_star" -> {
                File(root, "src/main/kotlin/DropMe.kt").writeText("fun d(x: Int) = x > 0\n")
                listOf("**/Drop*.kt")
            }
            "literal_brackets" -> {
                File(root, "src/main/kotlin/Price[old].kt").writeText("fun p1(x: Int) = x > 0\n")
                File(root, "src/main/kotlin/Priceo.kt").writeText("fun p2(x: Int) = x > 0\n")
                listOf("src/main/kotlin/Price[old].kt")
            }
            "literal_braces" -> {
                File(root, "src/main/kotlin/Price{v1}.kt").writeText("fun p1(x: Int) = x > 0\n")
                File(root, "src/main/kotlin/Pricev1.kt").writeText("fun p2(x: Int) = x > 0\n")
                listOf("src/main/kotlin/Price{v1}.kt")
            }
            else -> emptyList()
        }

        val discovered = ProjectDiscovery.discover(rootDir = root, excludeGlobs = excludeGlobs)
        val rels = discovered.kotlinSourceFiles.map {
            discovered.rootDir.toPath().relativize(it.toPath()).toString().replace('\\', '/')
        }.toSet()

        if (expectedIncludedRel != null) assertTrue(expectedIncludedRel in rels, "Expected $expectedIncludedRel in $rels")
        if (expectedOmittedRel != null) assertFalse(expectedOmittedRel in rels, "Did not expect $expectedOmittedRel in $rels")
        when (filterPattern) {
            "glob_star" -> assertFalse("src/main/kotlin/DropMe.kt" in rels)
            "literal_brackets" -> {
                assertFalse("src/main/kotlin/Price[old].kt" in rels)
                assertTrue("src/main/kotlin/Priceo.kt" in rels)
            }
            "literal_braces" -> {
                assertFalse("src/main/kotlin/Price{v1}.kt" in rels)
                assertTrue("src/main/kotlin/Pricev1.kt" in rels)
            }
        }

        WorkspaceSnapshot.create(root).use { snap ->
            if (expectedIncludedRel != null) assertTrue(snap.fileFor(expectedIncludedRel).isFile)
            if (expectedOmittedRel != null) assertFalse(snap.fileFor(expectedOmittedRel).exists())
            assertTrue(snap.fileFor("fixtures/build/data.json").isFile)
        }

        val srcMap = discovered.kotlinSourceFiles.associate { f ->
            val rel = discovered.rootDir.toPath().relativize(f.toPath()).toString().replace('\\', '/')
            rel to f.readText()
        }
        val (fp1, comps1) = engine.computeContextFingerprintAndComponents(discovered, CampaignOptions(rootDir = root), srcMap)
        assertEquals(CURRENT_TMT_VERSION, comps1["toolVersion"])
        when (checkpointDelta) {
            "fixture_build_edited" -> {
                fixtureFile.writeText("{\"k\":2}")
                val (fp2, _) = engine.computeContextFingerprintAndComponents(discovered, CampaignOptions(rootDir = root), srcMap)
                assertNotEquals(fp1, fp2)
            }
            "tool_version_changed" -> {
                assertNotEquals("0.0.0-old", comps1["toolVersion"])
            }
            "unchanged" -> {
                val (fp2, _) = engine.computeContextFingerprintAndComponents(discovered, CampaignOptions(rootDir = root), srcMap)
                assertEquals(fp1, fp2)
            }
        }
    }

    private fun verifyCompileFailure(kind: String) {
        val output = when (kind) {
            "genuine_kotlinc_error" -> "Execution failed for task ':compileKotlin'.\ne: file:///App.kt:1:5 Type mismatch"
            "daemon_connect_failure" -> "Execution failed for task ':compileKotlin'.\n> Could not connect to Kotlin compile daemon"
            "oom_failure" -> "Execution failed for task ':compileKotlin'.\n> java.lang.OutOfMemoryError: Java heap space"
            else -> "Execution failed for task ':compileKotlin'.\n> Worker process exited unexpectedly"
        }
        val expected = kind == "genuine_kotlinc_error"
        assertEquals(expected, GradleTestRunner.isCompilationFailure(output, emptySet()), "kind=$kind")
    }

    private fun verifyReachabilityGate(root: File, mode: String, engine: CampaignEngine) {
        val profile = if (mode.startsWith("source_only")) MutationProfile.SOURCE_ONLY else MutationProfile.TARGETED
        val opts = CampaignOptions(rootDir = root, profile = profile, requireReached = true)
        val counts = when (mode) {
            "targeted_reached" -> ReportCounts(1, 1, 0, 1, SurvivorBreakdown(1, 0), 0, 0, 0, 0)
            "targeted_unreached" -> ReportCounts(1, 0, 0, 0, SurvivorBreakdown(0, 0), 1, 0, 0, 0)
            "source_only_killed" -> ReportCounts(1, 1, 1, 0, SurvivorBreakdown(0, 0), 0, 0, 0, 0)
            else -> ReportCounts(1, 1, 0, 1, SurvivorBreakdown(0, 1), 0, 0, 0, 0)
        }
        val shouldFail = mode == "targeted_unreached" || mode == "source_only_survivor_only"
        if (shouldFail) {
            assertThrows(IllegalStateException::class.java) { engine.enforceRequireReached(opts, counts) }
        } else {
            engine.enforceRequireReached(opts, counts)
        }
    }

    private fun verifyAndroidTrace(dir: File, mode: String) {
        val validLine = "1\t2\t2\t0\t0\t\t5\t5\t5\t5\tfalse\tfalse\tT.a\t0"
        val validB64 = Base64.getEncoder().encodeToString(validLine.toByteArray(Charsets.UTF_8))
        val script = File(dir, "adb.sh").apply {
            val body = when (mode) {
                "ok_inline" -> """
                    #!/bin/sh
                    printf "INSTRUMENTATION_STATUS: tmt_chunk_b64_0=%s\n" "$validB64"
                    echo "INSTRUMENTATION_STATUS: tmt_chunks=1"
                    echo "INSTRUMENTATION_STATUS: tmt_done=true"
                    echo "OK (1 test)"
                    exit 0
                """.trimIndent()
                "ok_run_as" -> """
                    #!/bin/sh
                    if [ "$3" = "shell" ]; then
                      echo "INSTRUMENTATION_STATUS: tmt_obs_rel=files/obs.tsv"
                      echo "INSTRUMENTATION_STATUS: tmt_done=true"
                      echo "OK (1 test)"
                      exit 0
                    fi
                    printf "%s\n" "$validLine"
                    exit 0
                """.trimIndent()
                "adb_exec_killed" -> """
                    #!/bin/sh
                    if [ "$3" = "shell" ]; then
                      echo "INSTRUMENTATION_STATUS: tmt_obs_rel=files/obs.tsv"
                      echo "INSTRUMENTATION_STATUS: tmt_done=true"
                      echo "OK (1 test)"
                      exit 0
                    fi
                    exit 137
                """.trimIndent()
                else -> """
                    #!/bin/sh
                    if [ "$3" = "shell" ]; then
                      echo "INSTRUMENTATION_STATUS: tmt_obs_rel=files/obs.tsv"
                      echo "INSTRUMENTATION_STATUS: tmt_done=true"
                      echo "OK (1 test)"
                      exit 0
                    fi
                    printf "1\tbroken\n"
                    exit 0
                """.trimIndent()
            }
            writeText(body + "\n")
            setExecutable(true)
        }
        val cfg = AndroidE2EConfig("com.ex.app", "com.ex.app.test", "Runner", null, File(dir, "t.apk"))
        val runner = AndroidE2ERunner(adbExecutable = script.absolutePath, devices = listOf("emu-1"))
        val (res, obs) = runner.runTrace(cfg)
        if (mode == "adb_exec_killed" || mode == "corrupted_tsv") {
            assertNotNull(res.traceFetchError, "Expected traceFetchError for $mode")
        } else {
            assertNull(res.traceFetchError, "Unexpected traceFetchError for $mode: ${res.traceFetchError}")
            assertEquals(2L, obs[1]?.hitCount)
        }
    }
}
