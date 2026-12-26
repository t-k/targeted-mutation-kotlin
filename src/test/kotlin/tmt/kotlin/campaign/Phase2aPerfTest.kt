package tmt.kotlin.campaign

import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.ast.MutationCatalog
import tmt.kotlin.ast.ProbeInstrumenter
import tmt.kotlin.model.*
import tmt.kotlin.runner.*
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class Phase2aPerfTest {
    @Test fun distinctNames() {
        val prefix = "long-common-module-prefix-over-24/"
        assertNotEquals(runtimeClassNameFor(prefix + "a"), runtimeClassNameFor(prefix + "b"))
    }

    @Test fun skipAndInnerExpression() {
        val src = "fun f(x: Int) { println(x + 1); println(x) }"
        val candidates = MutationCatalog.discover("F.kt", src, MutationProfile.FULL).first
        val (text, ids) = ProbeInstrumenter.instrumentFileQualified(src, candidates)
        val skip = candidates.first { it.probeSpec?.kind == ProbeKind.SKIP_STATEMENT }.probeSpec!!
        assertTrue(skip.siteId in ids, text)
        assertTrue(candidates.any { it.probeSpec?.siteId in ids && it.span.startOffset == src.indexOf("x +") }, text)
    }

    @Test fun numericWrappersShareWave() {
        val src = "fun f(x: Int, y: Int) { var n = x; n += -(x + y); println((x * y) / 10) }"
        val candidates = MutationCatalog.discover("F.kt", src, MutationProfile.FULL).first
        val (text, ids) = ProbeInstrumenter.instrumentFileQualified(src, candidates)
        for (kind in listOf(ProbeKind.UNARY_NEG, ProbeKind.COMPOUND_ASSIGN, ProbeKind.ROUNDING_ORDER, ProbeKind.ARITHMETIC)) {
            val sites = candidates.mapNotNull { it.probeSpec }.filter { it.kind == kind }
            assertTrue(sites.isNotEmpty() && sites.all { it.siteId in ids }, "$kind: $text")
        }
    }

    @Test fun orderControl() {
        val original = listOf("Prepare", "Reach", "Verify")
        val ordered = listOf("Reach", "Prepare", "Verify")
        val pass = WorkerReplayResult(3, 0, true, false, emptyList())
        val kill = pass.copy(failedCount = 1)
        val table = File("src/test/kotlin/tmt/kotlin/campaign/phase2a/order.tsv")
        for (row in table.readLines().drop(1)) {
            val (reach, mutant, control) = row.split('\t')
            val reached = when (reach) {
                "None" -> emptySet()
                "First" -> setOf("Prepare")
                "Later" -> setOf("Reach")
                "All" -> original.toSet()
                else -> error(row)
            }
            val trial = when (mutant) {
                "Kill" -> kill
                "Pass" -> pass
                "Inactive" -> kill.copy(activated = false)
                else -> error(row)
            }
            val checkOrder = reach == "Later" && mutant == "Kill"
            val fallback = checkOrder && control != "Pass"
            val cache = ConcurrentHashMap<List<String>, Boolean>()
            var controls = 0
            var baselineRuns = 0
            repeat(2) {
                val result = replayPrioritized(original, reached, cache) { classes, isControl ->
                    when {
                        isControl -> {
                            controls++
                            assertEquals(ordered, classes, row)
                            when (control) {
                                "Pass" -> pass
                                "Fail" -> kill
                                "Timeout" -> pass.copy(timedOut = true)
                                else -> error(row)
                            }
                        }
                        classes == ordered -> trial
                        else -> {
                            assertEquals(original, classes, row)
                            baselineRuns++
                            pass
                        }
                    }
                }
                assertEquals(if (fallback || reach != "Later") pass else trial, result, row)
            }
            assertEquals(if (checkOrder) 1 else 0, controls, row)
            assertEquals(if (fallback || reach != "Later") 2 else 0, baselineRuns, row)
        }
    }

    @Test fun platformPreloadAndEarlyExit(@TempDir dir: File) {
        val runtime = dir.resolve("Runtime.kt").apply { writeText(ProbeInstrumenter.generateRuntimeSource()) }
        val fixture = dir.resolve("Case.kt").apply {
            writeText("""
                package fixture
                class Order : org.junit.jupiter.api.ClassOrderer {
                    override fun orderClasses(context: org.junit.jupiter.api.ClassOrdererContext) {
                        java.io.File("discovery").appendText("D")
                        if (java.io.File("hit").exists()) tmt_runtime.__TmtKotlinRuntime__.cmp(1, 7, 7, 0)
                    }
                }
                class First {
                    @org.junit.jupiter.api.Test fun boundary() { check(!tmt_runtime.__TmtKotlinRuntime__.cmp(1, 7, 7, 0)) }
                    @org.junit.jupiter.api.Test fun sameClass() {}
                }
                class Last { @org.junit.jupiter.api.Test fun verify() { java.io.File("last").createNewFile() } }
            """.trimIndent())
        }
        val cp = System.getProperty("java.class.path")
        assertEquals(ExitCode.OK, K2JVMCompiler().exec(System.err, "-no-stdlib", "-no-reflect", "-classpath", cp,
            "-d", dir.path, runtime.path, fixture.path))
        val names = listOf("fixture.First", "fixture.Last")
        PersistentWorkerPool(dir, dir.path + File.pathSeparator + cp, 1, testFramework = "junit-platform",
            jvmArgs = listOf("-Djunit.jupiter.testclass.order.default=fixture.Order"),
            remainingTasks = java.util.concurrent.atomic.AtomicInteger(0), preloadClasses = names).use {
            val discovery = dir.resolve("discovery")
            assertEquals("D", discovery.readText())
            val killed = it.replay(1, "op:<=", names, 20)
            assertEquals(1, killed.failedCount, killed.toString())
            assertEquals(2, killed.executedCount)
            assertEquals("D", discovery.readText())
            assertFalse(dir.resolve("last").exists())
            assertEquals(3, it.replay(-1, "none", names, 20).executedCount)
            assertTrue(dir.resolve("last").exists())
            assertEquals(1, it.replay(-1, "none", names.takeLast(1), 20).executedCount)
            dir.resolve("hit").createNewFile()
            val before = discovery.length()
            assertEquals(3, it.replay(-1, "none", names, 20).executedCount)
            assertEquals(before + 2, discovery.length())
        }
    }

    @Test fun appKillsCore(@TempDir tmp: File) {
        val root = tmp.resolve("project").apply { mkdirs() }
        fun write(path: String, text: String) = root.resolve(path).apply { parentFile.mkdirs(); writeText(text) }
        File("gradlew").copyTo(root.resolve("gradlew")).setExecutable(true)
        File("gradle/wrapper").copyRecursively(root.resolve("gradle/wrapper"))
        write("settings.gradle.kts", """include(":core", ":app")""")
        write("build.gradle.kts", """plugins { kotlin("jvm") version "2.0.21" apply false }
            subprojects { repositories { mavenCentral() } }""")
        for (module in listOf("core", "app")) {
            write("$module/build.gradle.kts", """plugins { kotlin("jvm") }
                dependencies { testImplementation("junit:junit:4.13.2") }
            """).also { if (module == "app") it.appendText("\ndependencies { implementation(project(\":core\")) }") }
            write("$module/src/main/kotlin/Rule.kt", "package $module\nfun rule(x: Int): Boolean = x >= 18")
        }
        write("core/src/test/kotlin/Smoke.kt", "class Smoke { @org.junit.Test fun smoke() { core.rule(18) } }")
        write("app/src/test/kotlin/Case.kt", "class Case { @org.junit.Test fun verify() { check(core.rule(18)); check(app.rule(18)) } }")
        val options = CampaignOptions(root, includeRules = setOf("comparison-boundary"))
        val report = CampaignEngine().run(options)
        assertTrue(report.workerPoolStats!!.used, report.warnings.toString())
        assertTrue(report.workerPoolStats!!.probeReplaysViaWorker >= 2)
        assertEquals(0, report.workerPoolStats!!.probeReplaysViaGradle)
        val gradle = CampaignEngine().run(options.copy(usePersistentWorkers = false))
        assertEquals(gradle.findings.associate { it.id to it.status }, report.findings.associate { it.id to it.status })
        assertEquals(setOf("core", "app"), report.findings.map { it.file.substringBefore('/') }.toSet())
        assertEquals(setOf(FindingStatus.KILLED), report.findings.map { it.status }.toSet(), report.findings.toString())
    }
}
