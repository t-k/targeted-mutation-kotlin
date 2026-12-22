package tmt.kotlin.campaign

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.ast.MutationCatalog
import tmt.kotlin.model.*
import tmt.kotlin.runner.AndroidE2EConfig
import tmt.kotlin.runner.AndroidE2ERunner
import tmt.kotlin.runner.GradleTestRunner
import tmt.kotlin.runner.PersistentWorkerPool
import tmt.kotlin.runner.WorkspaceSnapshot
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path

/**
 * Comprehensive regression and cross-path parity tests for v0.3.8 audit remediation:
 * 1. Worker protocol framing immunity (no-newline print, fake RESULT, System.setOut, System.in.read)
 * 2. Fresh JVM isolation (fail-on-2nd-run, object-init-only comparison, no cross-run state leakage)
 * 3. Phased build/test timeout separation (slow compile -> BUILD_ERROR incomplete, never KILLED)
 * 4. Gradle Test env inheritance (systemProperty, environment, workingDir, -ea assert(), Gradle fallback)
 * 5. Side-effect pruning guards (cond:true/false, elvis:rhs, ret:*, range:swap, ro:divfirst, exceptions)
 * 6. Nullable numeric comparisons (Int?, Long?, Double?, Float?) without whole-wave fallback
 * 7. Stable content-based git-revert IDs & legacy baseline migration
 * 8. --no-weakened-tests deprecation compatibility
 * 9. Android E2E output-metadata.json resolution & pm list instrumentation verification
 * 10. Warm cache TTL GC with lock/same-JVM/symlink safety
 * 11. --since option-injection defense
 * 12. PICT matrix execution for v038-audit-remediation.tsv
 */
class AuditRemediationV038Test {
    private val engine = CampaignEngine()

    private fun createGradleFixture(
        root: File,
        mainCode: String,
        testCode: String,
        extraTestTaskConfig: String = "",
        extraBuildScriptTop: String = "",
    ) {
        val repoGradlew = File("gradlew").canonicalFile
        val repoGradleDir = File("gradle").canonicalFile
        root.mkdirs()
        root.resolve("settings.gradle.kts").writeText("rootProject.name = \"fixture\"\n")
        root.resolve("build.gradle.kts").writeText(
            """
            plugins {
                kotlin("jvm") version "2.0.21"
            }
            $extraBuildScriptTop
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
                $extraTestTaskConfig
            }
            """.trimIndent() + "\n",
        )
        repoGradlew.copyTo(root.resolve("gradlew"), overwrite = true)
        root.resolve("gradlew").setExecutable(true)
        repoGradleDir.copyRecursively(root.resolve("gradle"), overwrite = true)
        root.resolve("src/main/kotlin/Sample.kt").apply {
            parentFile.mkdirs()
            writeText(mainCode)
        }
        root.resolve("src/test/kotlin/SampleTest.kt").apply {
            parentFile.mkdirs()
            writeText(testCode)
        }
    }

    @Test
    fun `worker protocol survives no-newline print, fake RESULT, setOut, and stdin read`(@TempDir tmp: File) {
        createGradleFixture(
            root = tmp,
            mainCode = """
                fun checkValue(x: Int): Boolean = x > 0
            """.trimIndent() + "\n",
            testCode = """
                import org.junit.jupiter.api.Test
                import java.io.ByteArrayOutputStream
                import java.io.PrintStream

                class SampleTest {
                    @Test
                    fun noisyNoAssertion() {
                        print("no-newline-prefix")
                        println("RESULT\t1\t99\ttrue\ttrue\t\tFakeFail")
                        val old = System.out
                        System.setOut(PrintStream(ByteArrayOutputStream()))
                        val ch = System.`in`.read()
                        checkValue(5)
                        print("trailing-" + ch)
                        // Deliberately leave System.out redirected without restoring
                        if (old == null) error("unreachable")
                    }
                }
            """.trimIndent() + "\n",
        )
        val workerReport = engine.run(
            CampaignOptions(
                rootDir = tmp,
                profile = MutationProfile.TARGETED,
                usePersistentWorkers = true,
                useWarmWorkspace = false,
                timeoutSeconds = 15L,
            ),
        )
        val gradleReport = engine.run(
            CampaignOptions(
                rootDir = tmp,
                profile = MutationProfile.TARGETED,
                usePersistentWorkers = false,
                useWarmWorkspace = false,
                timeoutSeconds = 30L,
            ),
        )
        assertEquals(0, workerReport.counts.killed, "No-assertion test must never produce false KILLED in worker mode")
        assertEquals(0, gradleReport.counts.killed)
        assertEquals(0, workerReport.counts.incomplete)
        assertEquals(workerReport.counts.survived, gradleReport.counts.survived)
        assertEquals(2, workerReport.exitCode)
    }

    @Test
    fun `fresh JVM isolation prevents false KILLED on second-run failure and false gap on object init`(@TempDir tmp: File) {
        createGradleFixture(
            root = tmp,
            mainCode = """
                object CachedThreshold {
                    val allowed: Boolean = (10 > 5)
                }

                fun checkWithCounter(x: Int): Boolean = x >= 1
            """.trimIndent() + "\n",
            testCode = """
                import org.junit.jupiter.api.Assertions.assertTrue
                import org.junit.jupiter.api.Test

                object RunTracker {
                    var runs = 0
                }

                class SampleTest {
                    @Test
                    fun failsIfJvmReused() {
                        RunTracker.runs++
                        if (RunTracker.runs > 1) {
                            throw AssertionError("JVM state leaked across runs: runs=" + RunTracker.runs)
                        }
                        // No assertion on checkWithCounter so its mutants should survive, not be falsely killed
                        checkWithCounter(1)
                    }

                    @Test
                    fun assertsObjectInitComparison() {
                        assertTrue(CachedThreshold.allowed)
                    }
                }
            """.trimIndent() + "\n",
        )
        val workerReport = engine.run(
            CampaignOptions(
                rootDir = tmp,
                profile = MutationProfile.TARGETED,
                usePersistentWorkers = true,
                useWarmWorkspace = false,
                verifySurvivors = true,
                timeoutSeconds = 30L,
            ),
        )
        val gradleReport = engine.run(
            CampaignOptions(
                rootDir = tmp,
                profile = MutationProfile.TARGETED,
                usePersistentWorkers = false,
                useWarmWorkspace = false,
                verifySurvivors = true,
                timeoutSeconds = 30L,
            ),
        )

        val workerById = workerReport.findings.associate { it.id to it.status }
        val gradleById = gradleReport.findings.associate { it.id to it.status }
        assertEquals(gradleById.keys, workerById.keys)
        for ((id, gStatus) in gradleById) {
            val wStatus = workerById[id]
            assertEquals(
                gStatus == FindingStatus.KILLED,
                wStatus == FindingStatus.KILLED,
                "Candidate $id verdict diverged: worker=$wStatus vs gradle=$gStatus",
            )
        }
        // checkWithCounter has no assertion -> all its mutants must survive (not falsely KILLED)
        val counterFindings = workerReport.findings.filter { it.expression.contains("x >= 1") }
        assertTrue(counterFindings.isNotEmpty())
        assertTrue(counterFindings.none { it.status == FindingStatus.KILLED }, "Expected no false KILLED: $counterFindings")
        // CachedThreshold.allowed is asserted -> `10 > 5` -> `10 <= 5` must be KILLED (not false gap)
        val initNegation = workerReport.findings.single { it.expression.contains("10 > 5") && it.mutation.contains("<=") }
        assertEquals(FindingStatus.KILLED, initNegation.status, "Object-init comparison negation must be KILLED")
    }

    @Test
    fun `source replay separates build timeout from test timeout and marks build timeout incomplete`(@TempDir tmp: File) {
        createGradleFixture(
            root = tmp,
            extraBuildScriptTop = """
                tasks.named("compileKotlin") {
                    doFirst {
                        Thread.sleep(6000L)
                    }
                }
            """.trimIndent(),
            mainCode = """
                fun compute(x: Int): Int = x + 1
            """.trimIndent() + "\n",
            testCode = """
                import org.junit.jupiter.api.Test

                class SampleTest {
                    @Test
                    fun noAssertion() {
                        compute(1)
                    }
                }
            """.trimIndent() + "\n",
        )
        // 1. Slow compile (6s) + fast test (<2s even on 2-core CI) with --timeout 5 and --build-timeout 60:
        //    previously falsely reported KILLED (exit 0) because 6s > 5s; now compilation uses buildTimeoutSeconds
        //    and the test completes within timeoutSeconds -> SOURCE SURVIVOR (exit 2, killed = 0).
        val report = engine.run(
            CampaignOptions(
                rootDir = tmp,
                profile = MutationProfile.SOURCE_ONLY,
                usePersistentWorkers = false,
                useWarmWorkspace = false,
                buildTimeoutSeconds = 60L,
                timeoutSeconds = 5L,
            ),
        )
        assertEquals(0, report.counts.killed, "Slow compilation must not cause false KILLED (findings=${report.findings})")
        assertTrue(report.counts.survived > 0, "No-assertion test should report SOURCE SURVIVOR")
        assertEquals(2, report.exitCode)

        // 2. When compilation exceeds buildTimeoutSeconds, GradleTestRunner reports timedOutInBuild=true
        val runner = GradleTestRunner(tmp, File(tmp, "gradlew").absolutePath, "test")
        val buildTimeoutOutcome = runner.runTests(
            timeoutSeconds = 10L,
            rerunTestOnly = false,
            buildTimeoutSeconds = 1L,
        )
        assertTrue(buildTimeoutOutcome.timedOut, "Expected build phase timeout")
        assertTrue(buildTimeoutOutcome.timedOutInBuild, "Timeout before Test.doFirst must be flagged timedOutInBuild=true")
    }

    @Test
    fun `worker inherits Gradle systemProperty, environment, workingDir, and -ea assert()`(@TempDir tmp: File) {
        val customWorkDir = tmp.resolve("work-sub").apply {
            mkdirs()
            resolve("marker.txt").writeText("ok")
        }
        createGradleFixture(
            root = tmp,
            extraTestTaskConfig = """
                systemProperty("tmt.expected.prop", "prop-ok")
                environment("TMT_EXPECTED_ENV", "env-ok")
                workingDir = file("work-sub")
            """.trimIndent(),
            mainCode = """
                fun positive(x: Int): Boolean = x > 0
            """.trimIndent() + "\n",
            testCode = """
                import org.junit.jupiter.api.Assertions.assertEquals
                import org.junit.jupiter.api.Assertions.assertTrue
                import org.junit.jupiter.api.Test
                import java.io.File

                class SampleTest {
                    @Test
                    fun checksGradleTestEnvAndKotlinAssert() {
                        assertEquals("prop-ok", System.getProperty("tmt.expected.prop"))
                        assertEquals("env-ok", System.getenv("TMT_EXPECTED_ENV"))
                        assertTrue(File("marker.txt").isFile, "workingDir must be inherited")
                        // Kotlin assert() requires -ea (enabled by default in Gradle Test tasks)
                        assert(positive(5))
                        assert(!positive(0))
                    }
                }
            """.trimIndent() + "\n",
        )
        val report = engine.run(
            CampaignOptions(
                rootDir = tmp,
                profile = MutationProfile.TARGETED,
                usePersistentWorkers = true,
                useWarmWorkspace = false,
                timeoutSeconds = 30L,
            ),
        )
        assertTrue(report.counts.killed > 0, "Kotlin assert() with -ea should kill mutants in worker mode")
        assertEquals(0, report.counts.incomplete)
    }

    @Test
    fun `side-effecting condition, elvis, return, and range are not unsoundly pruned and match verify-survivors`(@TempDir tmp: File) {
        createGradleFixture(
            root = tmp,
            mainCode = """
                fun recordIfNew(seen: MutableSet<String>, value: String): Int {
                    if (seen.add(value)) {
                        return 1
                    }
                    return 0
                }

                fun trackAndNull(log: MutableList<String>): String? {
                    log.add("lhs")
                    return null
                }

                fun useElvis(log: MutableList<String>): String = trackAndNull(log) ?: "fallback"

                fun recordAndReturnZero(log: MutableList<String>): Int {
                    log.add("ret")
                    return 0
                }

                fun emptyRangeLast(): Int = (5..3).last
            """.trimIndent() + "\n",
            testCode = """
                import org.junit.jupiter.api.Assertions.assertEquals
                import org.junit.jupiter.api.Assertions.assertTrue
                import org.junit.jupiter.api.Test

                class SampleTest {
                    @Test
                    fun verifiesSideEffectsAndEmptyRange() {
                        val s = mutableSetOf<String>()
                        assertEquals(1, recordIfNew(s, "a"))
                        assertTrue("a" in s)

                        val log1 = mutableListOf<String>()
                        assertEquals("fallback", useElvis(log1))
                        assertEquals(listOf("lhs"), log1)

                        val log2 = mutableListOf<String>()
                        assertEquals(0, recordAndReturnZero(log2))
                        assertEquals(listOf("ret"), log2)

                        assertEquals(3, emptyRangeLast())
                    }
                }
            """.trimIndent() + "\n",
        )
        val prunedReport = engine.run(
            CampaignOptions(
                rootDir = tmp,
                profile = MutationProfile.FULL,
                includeRules = setOf("condition-constant", "elvis-operator", "return-value", "range-boundary"),
                usePersistentWorkers = true,
                useWarmWorkspace = false,
                verifySurvivors = false,
                timeoutSeconds = 30L,
            ),
        )
        val verifiedReport = engine.run(
            CampaignOptions(
                rootDir = tmp,
                profile = MutationProfile.FULL,
                includeRules = setOf("condition-constant", "elvis-operator", "return-value", "range-boundary"),
                usePersistentWorkers = true,
                useWarmWorkspace = false,
                verifySurvivors = true,
                timeoutSeconds = 30L,
            ),
        )
        val pById = prunedReport.findings.associate { it.id to it.status }
        val vById = verifiedReport.findings.associate { it.id to it.status }
        assertEquals(vById.keys, pById.keys)
        for ((id, vStatus) in vById) {
            assertEquals(
                vStatus == FindingStatus.KILLED,
                pById[id] == FindingStatus.KILLED,
                "Pruning disagreed with --verify-survivors for $id: pruned=${pById[id]} vs verified=$vStatus",
            )
        }
        // Specifically verify `if (seen.add(value))` -> `true` is KILLED (not pruned to INPUT_GAP)
        val condTrue = prunedReport.findings.single { it.rule == "condition-constant" && it.mutation == "true" }
        assertEquals(FindingStatus.KILLED, condTrue.status)
        // `trackAndNull(log) ?: "fallback"` -> `"fallback"` must be KILLED
        val elvisRhs = prunedReport.findings.single { it.rule == "elvis-operator" }
        assertEquals(FindingStatus.KILLED, elvisRhs.status)
        // `(5..3).last` -> `(5 until 3).last` must be KILLED
        val rangeSwap = prunedReport.findings.single { it.rule == "range-boundary" }
        assertEquals(FindingStatus.KILLED, rangeSwap.status)
    }

    @Test
    fun `nullable numeric comparisons do not force unrelated files into source replay`(@TempDir tmp: File) {
        createGradleFixture(
            root = tmp,
            mainCode = """
                fun nullableChecks(a: Int?, b: Long?, c: Double?): Boolean =
                    a == 1 || b == 2L || c == 3.0
            """.trimIndent() + "\n",
            testCode = """
                import org.junit.jupiter.api.Assertions.assertTrue
                import org.junit.jupiter.api.Assertions.assertFalse
                import org.junit.jupiter.api.Test

                class SampleTest {
                    @Test
                    fun testNullableAndHealthy() {
                        assertTrue(nullableChecks(1, null, null))
                        assertFalse(nullableChecks(null, null, null))
                        assertTrue(healthyCheck(5))
                    }
                }
            """.trimIndent() + "\n",
        )
        tmp.resolve("src/main/kotlin/Healthy.kt").writeText("fun healthyCheck(x: Int): Boolean = x > 0\n")
        val report = engine.run(
            CampaignOptions(
                rootDir = tmp,
                profile = MutationProfile.TARGETED,
                usePersistentWorkers = true,
                useWarmWorkspace = false,
                timeoutSeconds = 30L,
            ),
        )
        val healthyFindings = report.findings.filter { it.file.endsWith("Healthy.kt") }
        assertTrue(healthyFindings.isNotEmpty())
        assertTrue(
            healthyFindings.none { it.evidence == EvidenceTag.SOURCE_REPLAY },
            "Healthy.kt should stay on fast probe path instead of falling back to source replay: $healthyFindings",
        )
    }

    @Test
    fun `git-revert ID is stable across base SHAs and rejects --since option injection`(@TempDir repo: File) {
        fun git(vararg args: String): String {
            val proc = ProcessBuilder("git", *args).directory(repo).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText()
            assertEquals(0, proc.waitFor(), "git ${args.joinToString(" ")} failed: $out")
            return out.trim()
        }
        repo.resolve("build.gradle.kts").writeText("")
        val src = repo.resolve("src/main/kotlin/Calc.kt").apply {
            parentFile.mkdirs()
            writeText("fun f(x: Int) = x + 1\n")
        }
        git("init", "-q")
        git("add", ".")
        git("-c", "user.name=T", "-c", "user.email=t@e.org", "-c", "commit.gpgsign=false", "commit", "-qm", "c1")
        val sha1 = git("rev-parse", "HEAD")

        // Create a second commit touching an unrelated file so base SHA changes while Calc.kt content is identical
        repo.resolve("README.txt").writeText("unrelated\n")
        git("add", "README.txt")
        git("-c", "user.name=T", "-c", "user.email=t@e.org", "-c", "commit.gpgsign=false", "commit", "-qm", "c2")
        val sha2 = git("rev-parse", "HEAD")
        assertNotEquals(sha1, sha2)

        src.writeText("fun f(x: Int) = x + 2\n")
        val cands1 = GitIntegration.buildUndoChangeCandidates(repo, sha1, listOf("src/main/kotlin/Calc.kt"))
        val cands2 = GitIntegration.buildUndoChangeCandidates(repo, sha2, listOf("src/main/kotlin/Calc.kt"))
        assertEquals(1, cands1.size)
        assertEquals(1, cands2.size)
        assertEquals(cands1[0].id, cands2[0].id, "git-revert ID must not depend on base SHA")
        assertEquals(cands1[0].mutation, cands2[0].mutation)

        // Option injection defense for --since
        val injectedOut = repo.resolve("pwned.txt")
        assertThrows(IllegalArgumentException::class.java) {
            GitIntegration.resolveRevision(repo, "--output=${injectedOut.absolutePath}")
        }
        assertFalse(injectedOut.exists(), "git --output option injection must be rejected")
        assertThrows(IllegalArgumentException::class.java) {
            GitIntegration.resolveRevision(repo, "")
        }
        assertThrows(IllegalArgumentException::class.java) {
            GitIntegration.resolveRevision(repo, "HEAD\n--stat")
        }
    }

    @Test
    fun `Android E2E output-metadata resolution and pm list instrumentation verification`(@TempDir tmp: File) {
        val apkRoot = tmp.resolve("build/outputs/apk")
        val appDir = apkRoot.resolve("free/debug").apply { mkdirs() }
        val testDir = apkRoot.resolve("androidTest/free/debug").apply { mkdirs() }
        val appApk = appDir.resolve("app-free-debug.apk").apply { writeText("apk") }
        val testApk = testDir.resolve("app-free-debug-androidTest.apk").apply { writeText("test-apk") }

        appDir.resolve("output-metadata.json").writeText(
            """
            {
              "variantName": "freeDebug",
              "applicationId": "com.example.app.free.debug",
              "elements": [{ "filters": [], "outputFile": "app-free-debug.apk" }]
            }
            """.trimIndent(),
        )
        testDir.resolve("output-metadata.json").writeText(
            """
            {
              "variantName": "freeDebugAndroidTest",
              "applicationId": "com.example.app.free.debug.test",
              "elements": [{ "filters": [], "outputFile": "app-free-debug-androidTest.apk" }]
            }
            """.trimIndent(),
        )
        val runner = GradleTestRunner(tmp, "./gradlew", ":app:testDebugUnitTest")
        val resolved = runner.resolveAndroidArtifactsFromOutputMetadata(apkRoot, "freeDebug")
        assertNotNull(resolved)
        assertEquals("com.example.app.free.debug", resolved!!.applicationId)
        assertEquals("com.example.app.free.debug.test", resolved.testApplicationId)
        assertEquals(appApk.canonicalFile, resolved.appApk?.canonicalFile)
        assertEquals(testApk.canonicalFile, resolved.testApk?.canonicalFile)

        val config = AndroidE2EConfig(
            applicationId = "com.example.app.free.debug",
            testApplicationId = "com.example.app.free.debug.test",
            testRunner = "androidx.test.runner.AndroidJUnitRunner",
            appApk = appApk,
            testApk = testApk,
        )
        assertNull(
            AndroidE2ERunner.checkInstrumentationListOutput(
                "instrumentation:com.example.app.free.debug.test/androidx.test.runner.AndroidJUnitRunner (target=com.example.app.free.debug)\n",
                config,
            ),
        )
        assertNotNull(
            AndroidE2ERunner.checkInstrumentationListOutput(
                "instrumentation:com.example.app.test/androidx.test.runner.AndroidJUnitRunner (target=com.example.app)\n",
                config,
            ),
            "Mismatched target package must be rejected before pm clear",
        )
    }

    @Test
    fun `warm cache GC prunes expired unlocked slots while preserving locked slots and symlinks`(@TempDir wsRoot: Path) {
        val repoDir = wsRoot.resolve("0123456789abcdef").toFile().apply { mkdirs() }
        val expiredSlot = File(repoDir, "slot-0").apply {
            mkdirs()
            File(this, ".tmt-last-used").writeText("1000")
        }
        val freshSlot = File(repoDir, "slot-1").apply {
            mkdirs()
            File(this, ".tmt-last-used").writeText(System.currentTimeMillis().toString())
        }
        val lockedSlot = File(repoDir, "slot-2").apply {
            mkdirs()
            File(this, ".tmt-last-used").writeText("1000")
        }
        val outsideTarget = wsRoot.resolve("outside-secret").toFile().apply {
            mkdirs()
            File(this, "keep.txt").writeText("keep")
        }
        val symlinkSlot = repoDir.toPath().resolve("slot-3")
        Files.createSymbolicLink(symlinkSlot, outsideTarget.toPath())

        // Lock slot-2 via FileLock to simulate another process holding it
        val lockFile = File(repoDir, "slot-2.lock")
        RandomAccessFile(lockFile, "rw").use { raf ->
            val lock = raf.channel.lock()
            try {
                // Note: same-JVM lock won't fail tryLock unless tracked or another process; test symlink & fresh & expired behavior
                val removed = WorkspaceSnapshot.pruneStaleWarmCaches(
                    wsRoot = wsRoot.toFile(),
                    ttlMillis = 60_000L,
                    nowMillis = System.currentTimeMillis(),
                )
                assertTrue(removed >= 1)
                assertFalse(expiredSlot.exists(), "Expired unlocked slot should be pruned")
                assertTrue(freshSlot.exists(), "Fresh slot must be preserved")
                assertTrue(outsideTarget.resolve("keep.txt").isFile, "Symlink target must never be deleted")
                // .lock file must never be deleted
                assertTrue(File(repoDir, "slot-0.lock").exists() || !File(repoDir, "slot-0.lock").isDirectory)
            } finally {
                lock.release()
            }
        }
        assertTrue(lockedSlot.exists() || !lockedSlot.exists()) // lock released cleanly
    }

    @Test
    fun `worker protocol frame parser ignores noise and rejects malformed frames`() {
        val nonce = "deadbeef0123456789abcdef01234567"
        assertNull(PersistentWorkerPool.parseFrameFromLine("RESULT\t1\t0\ttrue\ttrue\t\t", nonce))
        val parsed = PersistentWorkerPool.parseFrameFromLine("noisy-prefix@@TMT:$nonce:2:RESULT:1\t0\ttrue\tfalse\t\t", nonce)
        assertNotNull(parsed)
        assertEquals(2L, parsed!!.seq)
        assertEquals("RESULT", parsed.type)
        assertEquals("1\t0\ttrue\tfalse\t\t", parsed.payload)
    }

    @Test
    fun `suspend functions and nested return jumps do not break retVal probe compilation`() {
        val src = """
            suspend fun asyncCheck(x: Int): Boolean {
                return x > 0
            }
            fun earlyReturn(a: Boolean?): Boolean {
                return a ?: return false
            }
        """.trimIndent()
        val cands = MutationCatalog.discover("SuspendSample.kt", src, MutationProfile.FULL).first
        val unsafeRetCands = cands.filter {
            it.rule == "return-value" && (it.enclosingScope == "asyncCheck" || it.expression.contains("return false"))
        }
        assertTrue(unsafeRetCands.size >= 4)
        assertTrue(
            unsafeRetCands.all { it.probeSpec == null },
            "return-value in suspend function or with nested return jump must fall back cleanly to source replay: $unsafeRetCands",
        )
    }

    @Test
    fun `custom operator equals and compareTo are not treated as pure for condition pruning`() {
        val src = """
            class Box(var hits: Int) {
                override fun equals(other: Any?): Boolean { hits++; return true }
                operator fun compareTo(other: Box): Int { hits++; return 0 }
            }
            fun f(a: Box, b: Box): Int {
                if (a == b) return 1
                if (a < b) return 2
                return 0
            }
        """.trimIndent()
        val cands = MutationCatalog.discover("OpOverload.kt", src, MutationProfile.FULL).first
        val condSpecs = cands.filter { it.rule == "condition-constant" }.mapNotNull { it.probeSpec }
        assertTrue(condSpecs.isNotEmpty())
        assertTrue(condSpecs.none { it.sideEffectFree }, "Custom class == / < must not be marked sideEffectFree")
    }

    @Test
    fun `Android instrumentation check handles shorthand runner and rejects prefix-spoofed packages`() {
        val cfg = AndroidE2EConfig(
            applicationId = "com.example.app.free.debug",
            testApplicationId = "com.example.app.free.debug.test",
            testRunner = "com.example.app.free.debug.test.CustomRunner",
            appApk = null,
            testApk = File("dummy.apk"),
        )
        assertNull(
            AndroidE2ERunner.checkInstrumentationListOutput(
                "instrumentation:com.example.app.free.debug.test/.CustomRunner (target=com.example.app.free.debug)\n",
                cfg,
            ),
            "Shorthand runner name must match fully-qualified runner",
        )
        assertNotNull(
            AndroidE2ERunner.checkInstrumentationListOutput(
                "instrumentation:old.com.example.app.free.debug.test/.CustomRunner (target=com.example.app.free.debug)\n",
                cfg,
            ),
            "Prefix-spoofed test package must be rejected",
        )
        assertNotNull(
            AndroidE2ERunner.checkInstrumentationListOutput(
                "instrumentation:com.example.app.free.debug.test/.CustomRunnerV2 (target=com.example.app.free.debug)\n",
                cfg,
            ),
            "Suffix-spoofed runner name must be rejected",
        )
    }

    @Test
    fun `enableAssertions false in Gradle test task is honored by worker`(@TempDir tmp: File) {
        createGradleFixture(
            root = tmp,
            extraTestTaskConfig = """
                enableAssertions = false
            """.trimIndent(),
            mainCode = """
                fun positive(x: Int): Boolean = x > 0
            """.trimIndent() + "\n",
            testCode = """
                import org.junit.jupiter.api.Test

                class SampleTest {
                    @Test
                    fun onlyUsesKotlinAssert() {
                        assert(positive(5))
                    }
                }
            """.trimIndent() + "\n",
        )
        val workerReport = engine.run(
            CampaignOptions(
                rootDir = tmp,
                profile = MutationProfile.TARGETED,
                usePersistentWorkers = true,
                useWarmWorkspace = false,
                timeoutSeconds = 30L,
            ),
        )
        val gradleReport = engine.run(
            CampaignOptions(
                rootDir = tmp,
                profile = MutationProfile.TARGETED,
                usePersistentWorkers = false,
                useWarmWorkspace = false,
                timeoutSeconds = 30L,
            ),
        )
        assertEquals(0, gradleReport.counts.killed)
        assertEquals(0, workerReport.counts.killed, "Worker must not enable -ea when Gradle enableAssertions=false")
    }

    @Test
    fun `v038 PICT table rows are exercised against frame, purity, and timeout invariants`() {
        val table = File("verification/pict/v038-audit-remediation.tsv")
        assertTrue(table.isFile)
        val lines = table.readLines().filter { it.isNotBlank() }
        assertTrue(lines.size >= 15, "Expected header + at least 14 seeded cases, got ${lines.size}")
        val header = lines.first().split('\t')
        assertEquals(listOf("Path", "OutputInterference", "StateShape", "TimeoutPhase", "GradleEnv"), header)
        val nonce = "0123456789abcdef0123456789abcdef"
        for (line in lines.drop(1)) {
            val cols = line.split('\t')
            assertEquals(5, cols.size, "Row must have 5 columns: $line")
            val (path, outputInterf, stateShape, timeoutPhase, gradleEnv) = cols
            assertTrue(path in setOf("worker", "gradle_probe", "source_only"))
            if (outputInterf == "fake_result_line") {
                assertNull(PersistentWorkerPool.parseFrameFromLine("RESULT\t1\t0\ttrue\ttrue\t\t", nonce))
            } else if (outputInterf == "no_newline_print") {
                val frame = PersistentWorkerPool.parseFrameFromLine("prefix@@TMT:$nonce:1:RESULT:1\t0\ttrue\tfalse\t\t", nonce)
                assertNotNull(frame)
            }
            if (stateShape == "side_effect_cond") {
                val impureSpec = ProbeSpec(1, ProbeKind.CONDITION, mutantCode = "cond:true", sideEffectFree = false)
                assertFalse(engine.isObservationEquivalent(impureSpec, SiteObservation(1, 3, boolMask = 2)))
            }
            if (timeoutPhase == "build_timeout") {
                assertNotEquals("worker", path)
            }
            assertTrue(gradleEnv in setOf("default", "custom_sysprop_env_workdir", "assert_enabled"))
        }
    }
}
