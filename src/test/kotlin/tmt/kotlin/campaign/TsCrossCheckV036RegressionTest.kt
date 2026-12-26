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
import tmt.kotlin.model.EvidenceTag
import tmt.kotlin.model.Finding
import tmt.kotlin.model.FindingStatus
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

class TsCrossCheckV036RegressionTest {

    // --- Finding A: Root/module-scoped directory exclusions ---

    @Test
    fun `A - ProjectDiscovery includes packages named build, out, states, docs_local while omitting real output dirs`(@TempDir tempDir: Path) {
        val root = tempDir.toFile()
        File(root, "settings.gradle.kts").writeText("rootProject.name = \"demo\"\ninclude(\":submod\", \":scriptless\")\n")
        File(root, "build.gradle.kts").writeText("plugins { kotlin(\"jvm\") }\n")
        File(root, "submod/build.gradle.kts").apply { parentFile.mkdirs(); writeText("plugins { kotlin(\"jvm\") }\n") }
        File(root, "scriptless/src/main/kotlin/Core.kt").apply { parentFile.mkdirs(); writeText("fun core(x: Int) = x > 0\n") }
        File(root, "scriptless/build/generated/ScriptlessGen.kt").apply { parentFile.mkdirs(); writeText("fun sg() = 1\n") }

        // Legitimate production packages whose names collide with output dir names
        val pkgBuild = File(root, "src/main/kotlin/build/Pricing.kt").apply { parentFile.mkdirs(); writeText("package build\nfun p(x: Int) = x > 0\n") }
        val pkgOut = File(root, "src/main/kotlin/out/Writer.kt").apply { parentFile.mkdirs(); writeText("package out\nfun w(x: Int) = x > 0\n") }
        val pkgStates = File(root, "src/main/kotlin/states/AppState.kt").apply { parentFile.mkdirs(); writeText("package states\nfun s(x: Int) = x > 0\n") }
        val pkgSubBuild = File(root, "submod/src/main/kotlin/build/SubPricing.kt").apply { parentFile.mkdirs(); writeText("package build\nfun sp(x: Int) = x > 0\n") }

        // Real output / tool directories that MUST remain excluded
        File(root, "build/generated/Gen.kt").apply { parentFile.mkdirs(); writeText("fun g() = 1\n") }
        File(root, "out/production/OutGen.kt").apply { parentFile.mkdirs(); writeText("fun g() = 1\n") }
        File(root, "docs.local/Scratch.kt").apply { parentFile.mkdirs(); writeText("fun g() = 1\n") }
        File(root, "states/Saved.kt").apply { parentFile.mkdirs(); writeText("fun g() = 1\n") }
        File(root, "submod/build/generated/SubGen.kt").apply { parentFile.mkdirs(); writeText("fun g() = 1\n") }

        val discovered = ProjectDiscovery.discover(rootDir = root)
        val relPaths = discovered.kotlinSourceFiles.map {
            discovered.rootDir.toPath().relativize(it.toPath()).toString().replace('\\', '/')
        }.toSet()

        assertTrue("src/main/kotlin/build/Pricing.kt" in relPaths, "Expected pkgBuild in $relPaths")
        assertTrue("src/main/kotlin/out/Writer.kt" in relPaths, "Expected pkgOut in $relPaths")
        assertTrue("src/main/kotlin/states/AppState.kt" in relPaths, "Expected pkgStates in $relPaths")
        assertTrue("submod/src/main/kotlin/build/SubPricing.kt" in relPaths, "Expected pkgSubBuild in $relPaths")
        assertTrue("scriptless/src/main/kotlin/Core.kt" in relPaths, "Expected scriptless Core.kt in $relPaths")
        assertFalse(relPaths.any { it.startsWith("build/") || it.startsWith("out/") || it.startsWith("docs.local/") || it.startsWith("states/") || it.startsWith("submod/build/") || it.startsWith("scriptless/build/") })

        // Verify WorkspaceSnapshot also copies legitimate build/out/states dirs and omits real output dirs (including scriptless submodule build/)
        WorkspaceSnapshot.create(root).use { snap ->
            assertTrue(snap.fileFor("src/main/kotlin/build/Pricing.kt").isFile)
            assertTrue(snap.fileFor("src/main/kotlin/out/Writer.kt").isFile)
            assertTrue(snap.fileFor("src/main/kotlin/states/AppState.kt").isFile)
            assertTrue(snap.fileFor("submod/src/main/kotlin/build/SubPricing.kt").isFile)
            assertTrue(snap.fileFor("scriptless/src/main/kotlin/Core.kt").isFile)
            assertFalse(snap.fileFor("build/generated/Gen.kt").exists())
            assertFalse(snap.fileFor("out/production/OutGen.kt").exists())
            assertFalse(snap.fileFor("docs.local/Scratch.kt").exists())
            assertFalse(snap.fileFor("states/Saved.kt").exists())
            assertFalse(snap.fileFor("submod/build/generated/SubGen.kt").exists())
            assertFalse(snap.fileFor("scriptless/build/generated/ScriptlessGen.kt").exists())
        }
        assertEquals(pkgBuild.canonicalFile, discovered.kotlinSourceFiles.first { it.name == "Pricing.kt" })
        assertEquals(pkgOut.canonicalFile, discovered.kotlinSourceFiles.first { it.name == "Writer.kt" })
        assertEquals(pkgStates.canonicalFile, discovered.kotlinSourceFiles.first { it.name == "AppState.kt" })
        assertEquals(pkgSubBuild.canonicalFile, discovered.kotlinSourceFiles.first { it.name == "SubPricing.kt" })
    }

    @Test
    fun `A - warm workspace removes deleted nested dot-tmt fixtures and cleans deep newly-included module build dirs`(@TempDir tempDir: Path) {
        val root = tempDir.toFile()
        File(root, "settings.gradle.kts").writeText("rootProject.name = \"warm-clean\"\n")
        File(root, "build.gradle.kts").writeText("plugins { kotlin(\"jvm\") }\n")
        val nestedDotTmt = File(root, "testdata/build/.tmt-expected.json").apply { parentFile.mkdirs(); writeText("1") }
        val deepFixture = File(root, "a/b/c/build/stale.txt").apply { parentFile.mkdirs(); writeText("old") }

        WorkspaceSnapshot.acquireWarm(root).use { snap ->
            assertTrue(snap.fileFor("testdata/build/.tmt-expected.json").isFile)
            assertTrue(snap.fileFor("a/b/c/build/stale.txt").isFile)
        }

        // Delete nested .tmt-* fixture and promote a/b/c into an included Gradle module
        assertTrue(nestedDotTmt.delete())
        File(root, "settings.gradle.kts").writeText("rootProject.name = \"warm-clean\"\ninclude(\":a:b:c\")\n")
        assertTrue(deepFixture.isFile)

        WorkspaceSnapshot.acquireWarm(root).use { snap ->
            assertFalse(snap.fileFor("testdata/build/.tmt-expected.json").exists(), "Deleted nested .tmt-* file must be removed from warm slot")
            assertFalse(snap.fileFor("a/b/c/build/stale.txt").exists(), "Deep newly-included module build/ must be cleaned from warm slot")
            assertTrue(File(snap.snapshotDir, ".tmt-build-fp").isFile, "Slot-root .tmt-build-fp must be preserved")
        }
    }

    // --- Finding B: Checkpoint fingerprint covers fixtures under build/ and toolVersion ---

    @Test
    fun `B - checkpoint fingerprint invalidates on fixture under build dir edit and on toolVersion change`(@TempDir tempDir: Path) {
        val root = tempDir.toFile()
        File(root, "settings.gradle.kts").writeText("rootProject.name = \"cp-demo\"\n")
        File(root, "build.gradle.kts").writeText("plugins { kotlin(\"jvm\") }\n")
        val src = File(root, "src/main/kotlin/App.kt").apply { parentFile.mkdirs(); writeText("fun ok(x: Int) = x > 0\n") }
        val fixture = File(root, "fixtures/build/expected.json").apply { parentFile.mkdirs(); writeText("""{"v":1}""") }

        val project = ProjectDiscovery.discover(rootDir = root)
        val engine = CampaignEngine()
        val options = CampaignOptions(rootDir = root)
        val sourceMap = mapOf("src/main/kotlin/App.kt" to src.readText())

        val (fp1, comps1) = engine.computeContextFingerprintAndComponents(project, options, sourceMap)
        assertEquals(CURRENT_TMT_VERSION, comps1["toolVersion"], "Checkpoint components must include toolVersion")

        fixture.writeText("""{"v":2}""")
        val (fp2, comps2) = engine.computeContextFingerprintAndComponents(project, options, sourceMap)
        assertNotEquals(fp1, fp2, "Editing fixtures/build/expected.json must invalidate checkpoint fingerprint")
        assertNotEquals(comps1["resources"], comps2["resources"])

        // Editing a copied non-standard fixture (e.g. testdata/build/expected.json or testdata/build/.tmt-expected.json) must also invalidate checkpoint
        val testdataFile = File(root, "testdata/build/expected.json").apply { parentFile.mkdirs(); writeText("""{"a":1}""") }
        val (fpTd1, _) = engine.computeContextFingerprintAndComponents(project, options, sourceMap)
        testdataFile.writeText("""{"a":2}""")
        val (fpTd2, _) = engine.computeContextFingerprintAndComponents(project, options, sourceMap)
        assertNotEquals(fpTd1, fpTd2, "Editing testdata/build/expected.json must invalidate checkpoint fingerprint")

        val dotTmtFixture = File(root, "testdata/build/.tmt-expected.json").apply { writeText("""{"b":1}""") }
        val (fpDot1, _) = engine.computeContextFingerprintAndComponents(project, options, sourceMap)
        dotTmtFixture.writeText("""{"b":2}""")
        val (fpDot2, _) = engine.computeContextFingerprintAndComponents(project, options, sourceMap)
        assertNotEquals(fpDot1, fpDot2, "Editing nested testdata/build/.tmt-expected.json must invalidate checkpoint fingerprint")

        // Verify CheckpointJournal reports toolVersion mismatch when upgraded
        val cpFile = File(root, ".tmt-cp.jsonl")
        val oldJournal = CheckpointJournal(
            file = cpFile,
            contextFingerprint = "old-fp",
            contextComponents = comps1 + ("toolVersion" to "0.3.5-old"),
        )
        oldJournal.append(
            Finding(
                id = "tmt-1",
                status = FindingStatus.KILLED,
                evidence = EvidenceTag.REPLAYED,
                file = "src/main/kotlin/App.kt",
                line = 1,
                column = 1,
                rule = "comparison-boundary",
                expression = "x > 0",
                mutation = "x >= 0",
            ),
        )
        val newJournal = CheckpointJournal(
            file = cpFile,
            contextFingerprint = fp2,
            contextComponents = comps2,
        )
        val loaded = newJournal.loadCompletedWithDiagnostics()
        assertTrue(loaded.completed.isEmpty(), "Stale checkpoint from older toolVersion must not be reused")
        assertTrue(
            loaded.mismatchReasons.any { it.contains("toolVersion", ignoreCase = true) || it.contains("version", ignoreCase = true) },
            "Expected tool version mismatch reason, got: ${loaded.mismatchReasons}",
        )
    }

    // --- Finding E: Literal path matching for existing files containing [, ], {, } ---

    @Test
    fun `E - existing literal paths with brackets or braces are matched literally in exclude, include, and copyExclude`(@TempDir tempDir: Path) {
        val root = tempDir.toFile()
        File(root, "settings.gradle.kts").writeText("rootProject.name = \"bracket-demo\"\n")
        File(root, "build.gradle.kts").writeText("plugins { kotlin(\"jvm\") }\n")
        File(root, "src/main/kotlin/Price[old].kt").apply { parentFile.mkdirs(); writeText("fun a(x: Int) = x > 0\n") }
        File(root, "src/main/kotlin/Priceo.kt").apply { parentFile.mkdirs(); writeText("fun b(x: Int) = x > 0\n") }
        File(root, "src/main/kotlin/Price{v1}.kt").apply { parentFile.mkdirs(); writeText("fun c(x: Int) = x > 0\n") }
        File(root, "src/main/kotlin/Pricev1.kt").apply { parentFile.mkdirs(); writeText("fun d(x: Int) = x > 0\n") }
        File(root, "fixtures/data[1].json").apply { parentFile.mkdirs(); writeText("1") }
        File(root, "fixtures/data1.json").apply { parentFile.mkdirs(); writeText("2") }

        val excluded = ProjectDiscovery.discover(
            rootDir = root,
            excludeGlobs = listOf("src/main/kotlin/Price[old].kt", "src/main/kotlin/Price{v1}.kt"),
        )
        val excludedNames = excluded.kotlinSourceFiles.map { it.name }.toSet()
        assertEquals(setOf("Priceo.kt", "Pricev1.kt"), excludedNames)

        val included = ProjectDiscovery.discover(
            rootDir = root,
            includeGlobs = listOf("src/main/kotlin/Price[old].kt"),
            requireEachIncludeMatch = true,
        )
        assertEquals(listOf("Price[old].kt"), included.kotlinSourceFiles.map { it.name })

        WorkspaceSnapshot.create(root, extraCopyExcludes = listOf("fixtures/data[1].json")).use { snap ->
            assertFalse(snap.fileFor("fixtures/data[1].json").exists(), "Literal copy_exclude path must be omitted")
            assertTrue(snap.fileFor("fixtures/data1.json").isFile, "Sibling non-matching file must be kept")
        }

        // Excluding a symlink name containing brackets must NOT resolve and exclude its target directory
        val realDir = File(root, "src/main/kotlin/real").apply { mkdirs() }
        File(realDir, "Keep.kt").writeText("fun keep(x: Int) = x > 0\n")
        val aliasLink = root.toPath().resolve("alias[old]")
        java.nio.file.Files.createSymbolicLink(aliasLink, realDir.toPath())
        WorkspaceSnapshot.create(root, extraCopyExcludes = listOf("alias[old]")).use { snap ->
            assertTrue(snap.fileFor("src/main/kotlin/real/Keep.kt").isFile, "Symlink target must remain copied")
        }
    }

    // --- Finding G: Infrastructure failures in compile tasks must not become NON_VIABLE ---

    @Test
    fun `G - GradleTestRunner classifies infrastructure compile failures as BUILD_ERROR rather than NON_VIABLE`() {
        val realCompileError = """
            > Task :compileKotlin FAILED
            e: file:///tmp/Pricing.kt:12:15 Unresolved reference: unknownVar
            FAILURE: Build failed with an exception.
            * What went wrong:
            Execution failed for task ':compileKotlin'.
            > A failure occurred while executing org.jetbrains.kotlin.compilerRunner.GradleCompilerRunnerWithWorkers
               > Compilation error. See log for more details
        """.trimIndent()
        assertTrue(GradleTestRunner.isCompilationFailure(realCompileError, emptySet()))

        val daemonFailure = """
            > Task :compileKotlin FAILED
            FAILURE: Build failed with an exception.
            * What went wrong:
            Execution failed for task ':compileKotlin'.
            > Could not connect to Kotlin compile daemon
        """.trimIndent()
        assertFalse(GradleTestRunner.isCompilationFailure(daemonFailure, emptySet()))

        val oomFailure = """
            > Task :compileKotlin FAILED
            FAILURE: Build failed with an exception.
            * What went wrong:
            Execution failed for task ':compileKotlin'.
            > java.lang.OutOfMemoryError: Metaspace
        """.trimIndent()
        assertFalse(GradleTestRunner.isCompilationFailure(oomFailure, emptySet()))

        val workerCrash = """
            > Task :compileKotlin FAILED
            FAILURE: Build failed with an exception.
            * What went wrong:
            Execution failed for task ':compileKotlin'.
            > Process 'Gradle Worker Daemon 2' finished with non-zero exit value 137
        """.trimIndent()
        assertFalse(GradleTestRunner.isCompilationFailure(workerCrash, emptySet()))

        val javacError = """
            > Task :compileJava FAILED
            /tmp/SwitchUse.java:14: error: duplicate case label
            FAILURE: Build failed with an exception.
            * What went wrong:
            Execution failed for task ':compileJava'.
            > Compilation failed; see the compiler error output for details.
        """.trimIndent()
        assertTrue(GradleTestRunner.isCompilationFailure(javacError, emptySet()))

        val daemonFallbackToRealCompileError = """
            > Task :compileKotlin FAILED
            w: Could not connect to Kotlin compile daemon
            e: file:///tmp/Pricing.kt:8:5 Type mismatch: inferred type is Boolean but Int was expected
            FAILURE: Build failed with an exception.
            * What went wrong:
            Execution failed for task ':compileKotlin'.
            > Compilation error. See log for more details
        """.trimIndent()
        assertTrue(GradleTestRunner.isCompilationFailure(daemonFallbackToRealCompileError, emptySet()))

        val mixedDiagnosticAndWorkerCrash = """
            > Task :compileKotlin FAILED
            e: file:///tmp/Pricing.kt:8:5 Type mismatch: inferred type is Boolean but Int was expected
            FAILURE: Build failed with an exception.
            * What went wrong:
            Execution failed for task ':compileKotlin'.
            > Process 'Gradle Worker Daemon 1' finished with non-zero exit value 137
        """.trimIndent()
        assertFalse(GradleTestRunner.isCompilationFailure(mixedDiagnosticAndWorkerCrash, emptySet()))
    }

    // --- Finding H: --source-only --require-reached requires at least one KILLED mutant ---

    @Test
    fun `H - enforceRequireReached fails under source-only when zero mutants were killed`(@TempDir tempDir: Path) {
        val engine = CampaignEngine()
        val sourceOnlyOpts = CampaignOptions(
            rootDir = tempDir.toFile(),
            profile = MutationProfile.SOURCE_ONLY,
            requireReached = true,
        )
        val survivorOnlyCounts = ReportCounts(
            sites = 1,
            mutantsRun = 1,
            killed = 0,
            survived = 1,
            survivorBreakdown = SurvivorBreakdown(reported = 0, suppressed = 1),
            unreached = 0,
            nonViable = 0,
            incomplete = 0,
            timedOut = 0,
        )
        assertThrows(IllegalStateException::class.java) {
            engine.enforceRequireReached(sourceOnlyOpts, survivorOnlyCounts)
        }

        val killedCounts = ReportCounts(
            sites = 2,
            mutantsRun = 2,
            killed = 1,
            survived = 1,
            survivorBreakdown = SurvivorBreakdown(reported = 1, suppressed = 0),
            unreached = 0,
            nonViable = 0,
            incomplete = 0,
            timedOut = 0,
        )
        engine.enforceRequireReached(sourceOnlyOpts, killedCounts)

        // All NON_VIABLE or timeout-only kills must NOT satisfy --source-only --require-reached
        val allNonViable = ReportCounts(
            sites = 1,
            mutantsRun = 0,
            killed = 0,
            survived = 0,
            survivorBreakdown = SurvivorBreakdown(reported = 0, suppressed = 0),
            unreached = 0,
            nonViable = 1,
            incomplete = 0,
            timedOut = 0,
        )
        assertThrows(IllegalStateException::class.java) {
            engine.enforceRequireReached(sourceOnlyOpts, allNonViable)
        }
        val timeoutOnlyKill = ReportCounts(
            sites = 1,
            mutantsRun = 1,
            killed = 1,
            survived = 0,
            survivorBreakdown = SurvivorBreakdown(reported = 0, suppressed = 0),
            unreached = 0,
            nonViable = 0,
            incomplete = 0,
            timedOut = 1,
            killGraceExited = 1,
        )
        assertThrows(IllegalStateException::class.java) {
            engine.enforceRequireReached(sourceOnlyOpts, timeoutOnlyKill)
        }
    }

    // --- Finding I: Android E2E trace fetch failure surfaces telemetry error instead of silent UNREACHED ---

    @Test
    fun `I - AndroidE2ERunner reports traceFetchError when adb exec-out fails or returns corrupted TSV`(@TempDir tempDir: Path) {
        val fakeAdbKill = File(tempDir.toFile(), "adb-kill.sh").apply {
            writeText(
                """
                #!/bin/sh
                if [ "$3" = "shell" ]; then
                  echo "INSTRUMENTATION_STATUS: tmt_obs_rel=files/obs.tsv"
                  echo "INSTRUMENTATION_STATUS: tmt_done=true"
                  echo "OK (1 test)"
                  exit 0
                fi
                if [ "$3" = "exec-out" ]; then
                  echo "adb: device offline" >&2
                  exit 137
                fi
                exit 0
                """.trimIndent() + "\n",
            )
            setExecutable(true)
        }
        val cfg = AndroidE2EConfig(
            applicationId = "com.example.app",
            testApplicationId = "com.example.app.test",
            testRunner = "androidx.test.runner.AndroidJUnitRunner",
            appApk = null,
            testApk = File(tempDir.toFile(), "test.apk"),
        )
        val runnerKill = AndroidE2ERunner(adbExecutable = fakeAdbKill.absolutePath, devices = listOf("emu-5554"))
        val (resKill, obsKill) = runnerKill.runTrace(cfg)
        assertTrue(resKill.passed && resKill.doneMarkerSeen)
        assertNotNull(resKill.traceFetchError, "Failed adb exec-out must populate traceFetchError")
        assertTrue(obsKill.isEmpty())

        val fakeAdbCorrupt = File(tempDir.toFile(), "adb-corrupt.sh").apply {
            writeText(
                """
                #!/bin/sh
                if [ "$3" = "shell" ]; then
                  echo "INSTRUMENTATION_STATUS: tmt_obs_rel=files/obs.tsv"
                  echo "INSTRUMENTATION_STATUS: tmt_done=true"
                  echo "OK (1 test)"
                  exit 0
                fi
                if [ "$3" = "exec-out" ]; then
                  printf "1\tnot_a_number\n"
                  exit 0
                fi
                exit 0
                """.trimIndent() + "\n",
            )
            setExecutable(true)
        }
        val runnerCorrupt = AndroidE2ERunner(adbExecutable = fakeAdbCorrupt.absolutePath, devices = listOf("emu-5554"))
        val (resCorrupt, _) = runnerCorrupt.runTrace(cfg)
        assertNotNull(resCorrupt.traceFetchError, "Corrupted TSV must populate traceFetchError")

        val fakeAdbOk = File(tempDir.toFile(), "adb-ok.sh").apply {
            writeText(
                """
                #!/bin/sh
                if [ "$3" = "shell" ]; then
                  echo "INSTRUMENTATION_STATUS: tmt_obs_rel=files/obs.tsv"
                  echo "INSTRUMENTATION_STATUS: tmt_done=true"
                  echo "OK (1 test)"
                  exit 0
                fi
                if [ "$3" = "exec-out" ]; then
                  printf "1\t3\t2\t0\t0\t\t10\t10\t10\t10\tfalse\tfalse\tTest.ok\t0\n"
                  exit 0
                fi
                exit 0
                """.trimIndent() + "\n",
            )
            setExecutable(true)
        }
        val runnerOk = AndroidE2ERunner(adbExecutable = fakeAdbOk.absolutePath, devices = listOf("emu-5554"))
        val (resOk, obsOk) = runnerOk.runTrace(cfg)
        assertNull(resOk.traceFetchError, "Valid trace pull must not set traceFetchError")
        assertEquals(3L, obsOk[1]?.hitCount)

        // Valid empty TSV (0 probe hits) must succeed with emptyMap and NO traceFetchError
        val fakeAdbEmpty = File(tempDir.toFile(), "adb-empty.sh").apply {
            writeText(
                """
                #!/bin/sh
                if [ "$3" = "shell" ]; then
                  echo "INSTRUMENTATION_STATUS: tmt_obs_rel=files/obs.tsv"
                  echo "INSTRUMENTATION_STATUS: tmt_done=true"
                  echo "OK (1 test)"
                  exit 0
                fi
                exit 0
                """.trimIndent() + "\n",
            )
            setExecutable(true)
        }
        val (resEmpty, obsEmpty) = AndroidE2ERunner(adbExecutable = fakeAdbEmpty.absolutePath, devices = listOf("emu-5554")).runTrace(cfg)
        assertNull(resEmpty.traceFetchError, "Legitimate empty TSV (0 hits) must not fail as traceFetchError")
        assertTrue(obsEmpty.isEmpty())

        // Missing inline chunk (declared tmt_chunks=2 but only tmt_chunk_0 received) must set traceFetchError
        val fakeAdbMissingChunk = File(tempDir.toFile(), "adb-chunk.sh").apply {
            writeText(
                """
                #!/bin/sh
                printf "INSTRUMENTATION_STATUS: tmt_chunk_0=1\t3\t2\t0\t0\t\t10\t10\t10\t10\tfalse\tfalse\tTest.ok\t0\n"
                echo "INSTRUMENTATION_STATUS: tmt_chunks=2"
                echo "INSTRUMENTATION_STATUS: tmt_done=true"
                echo "OK (1 test)"
                exit 0
                """.trimIndent() + "\n",
            )
            setExecutable(true)
        }
        val (resChunk, obsChunk) = AndroidE2ERunner(adbExecutable = fakeAdbMissingChunk.absolutePath, devices = listOf("emu-5554")).runTrace(cfg)
        assertNotNull(resChunk.traceFetchError, "Incomplete inline chunks must populate traceFetchError")
        assertTrue(obsChunk.isEmpty())

        // Base64-encoded multiline TSV split across 2 chunks preserves every line across chunk boundary
        val multiLineTsv = "1\t3\t2\t0\t0\t\t10\t10\t10\t10\tfalse\tfalse\tTest.a\t0\n2\t5\t4\t0\t1\t\t20\t20\t20\t20\tfalse\tfalse\tTest.b\t0\n"
        val encodedMulti = java.util.Base64.getEncoder().encodeToString(multiLineTsv.toByteArray(Charsets.UTF_8))
        val half = encodedMulti.length / 2
        val fakeAdbMultiB64 = File(tempDir.toFile(), "adb-multi-b64.sh").apply {
            writeText(
                """
                #!/bin/sh
                printf "INSTRUMENTATION_STATUS: tmt_chunk_b64_0=%s\n" "${encodedMulti.substring(0, half)}"
                printf "INSTRUMENTATION_STATUS: tmt_chunk_b64_1=%s\n" "${encodedMulti.substring(half)}"
                echo "INSTRUMENTATION_STATUS: tmt_chunks=2"
                echo "INSTRUMENTATION_STATUS: tmt_done=true"
                echo "OK (1 test)"
                exit 0
                """.trimIndent() + "\n",
            )
            setExecutable(true)
        }
        val (resMulti, obsMulti) = AndroidE2ERunner(adbExecutable = fakeAdbMultiB64.absolutePath, devices = listOf("emu-5554")).runTrace(cfg)
        assertNull(resMulti.traceFetchError, "Multi-chunk base64 inline TSV must succeed: ${resMulti.traceFetchError}")
        assertEquals(3L, obsMulti[1]?.hitCount)
        assertEquals(5L, obsMulti[2]?.hitCount)

        // Missing tmt_chunks declaration with inline chunks must fail in runTrace
        val fakeAdbNoCount = File(tempDir.toFile(), "adb-nocount.sh").apply {
            writeText(
                """
                #!/bin/sh
                printf "INSTRUMENTATION_STATUS: tmt_chunk_b64_0=%s\n" "${encodedMulti.substring(0, half)}"
                echo "INSTRUMENTATION_STATUS: tmt_done=true"
                echo "OK (1 test)"
                exit 0
                """.trimIndent() + "\n",
            )
            setExecutable(true)
        }
        val (resNoCount, _) = AndroidE2ERunner(adbExecutable = fakeAdbNoCount.absolutePath, devices = listOf("emu-5554")).runTrace(cfg)
        assertNotNull(resNoCount.traceFetchError, "Missing tmt_chunks declaration must populate traceFetchError")
    }

    // --- Finding K: README PR CI recipes use merge-base ---

    @Test
    fun `K - README PR CI recipes use git merge-base instead of bare origin main`() {
        val readme = File("README.md").readText()
        assertTrue(
            readme.contains("""--since "$(git merge-base origin/main HEAD)""""),
            "README.md should document merge-base for PR --since recipes",
        )
        assertFalse(
            readme.contains("--since origin/main"),
            "README.md should not use bare --since origin/main in PR recipes",
        )
        assertFalse(
            readme.contains("-Ptmt.since=origin/main"),
            "README.md Gradle example should not use bare -Ptmt.since=origin/main",
        )
    }

    // --- Finding L: baseline subcommand installs shutdown hook and flushes partial report on interruption ---

    @Test
    fun `L - baseline subcommand flushes partial JSON report on SIGTERM without writing incomplete baseline`(@TempDir tempDir: Path) {
        val root = tempDir.toFile()
        File(root, "settings.gradle.kts").writeText("rootProject.name = \"sigterm-baseline\"\n")
        File(root, "build.gradle.kts").writeText("plugins { kotlin(\"jvm\") }\n")
        File(root, "src/main/kotlin/Calc.kt").apply {
            parentFile.mkdirs()
            writeText("fun check(x: Int): Boolean = x > 0\n")
        }
        val readyMarker = File(root, "gradlew.started")
        // Fake gradlew that signals readiness and waits long enough for SIGTERM to arrive during baseline generation
        val fakeGradlew = File(root, "gradlew").apply {
            writeText(
                """
                #!/bin/sh
                touch "${readyMarker.absolutePath}"
                sleep 30
                exit 0
                """.trimIndent() + "\n",
            )
            setExecutable(true)
        }
        assertTrue(fakeGradlew.isFile)

        val existingBaselineContent = """{"schema":1,"entries":[]}"""
        val baselineOut = File(root, "baseline.json").apply { writeText(existingBaselineContent) }
        val stdoutFile = File(root, "stdout.txt")
        val stderrFile = File(root, "stderr.txt")
        val javaBin = File(System.getProperty("java.home"), "bin/java").absolutePath
        val classpath = System.getProperty("java.class.path")
        val proc = ProcessBuilder(
            javaBin,
            "-cp",
            classpath,
            "tmt.kotlin.cli.MainKt",
            "baseline",
            "--root",
            root.absolutePath,
            "--format",
            "json",
            "--out",
            baselineOut.absolutePath,
        )
            .redirectOutput(stdoutFile)
            .redirectError(stderrFile)
            .start()

        try {
            val deadline = System.currentTimeMillis() + 15_000L
            while (!readyMarker.isFile && System.currentTimeMillis() < deadline && proc.isAlive) {
                Thread.sleep(50L)
            }
            assertTrue(readyMarker.isFile, "Fake gradlew should have started before sending SIGTERM")
            proc.destroy() // Sends SIGTERM on POSIX
            val exited = proc.waitFor(15L, java.util.concurrent.TimeUnit.SECONDS)
            assertTrue(exited, "baseline process should exit promptly on SIGTERM")
            val stdout = if (stdoutFile.isFile) stdoutFile.readText() else ""
            val stderr = if (stderrFile.isFile) stderrFile.readText() else ""
            assertTrue(
                stdout.contains("\"interrupted\": true") || stdout.contains("\"interrupted\":true"),
                "Expected partial JSON report with interrupted=true on stdout; stdout=$stdout; stderr=$stderr",
            )
            assertEquals(
                existingBaselineContent,
                baselineOut.readText(),
                "Interrupted baseline run must preserve existing baseline file untouched",
            )
        } finally {
            proc.destroyForcibly()
        }
    }
}
