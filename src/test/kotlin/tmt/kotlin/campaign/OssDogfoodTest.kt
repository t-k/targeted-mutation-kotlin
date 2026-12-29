package tmt.kotlin.campaign

import org.jetbrains.kotlin.cli.common.ExitCode
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.ast.InProcessKotlin
import tmt.kotlin.ast.MutationCatalog
import tmt.kotlin.ast.ProbeInstrumenter
import tmt.kotlin.cli.CliApp
import tmt.kotlin.model.*
import tmt.kotlin.runner.ReplayTelemetry
import tmt.kotlin.runner.TestRunOutcome
import tmt.kotlin.runner.WorkerReplayResult
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions

class OssDogfoodTest {
    @Test fun specialFilesFailPreflight(@TempDir root: File) {
        val fifo = root.resolve("fifo")
        assertEquals(0, ProcessBuilder("mkfifo", fifo.path).start().waitFor())
        val link = Files.createSymbolicLink(root.resolve("link").toPath(), fifo.toPath()).toFile()
        for (file in listOf(fifo, link, root, File("/dev/null"))) {
            // Only exercise preflight on real devices, even if the guard regresses.
            assertThrows(IllegalArgumentException::class.java) { checkOutputPaths(mapOf("--out" to file), null, null, null) }
        }
        for (flag in listOf("--out", "--json-out", "--checkpoint", "--write-baseline")) {
            val err = ByteArrayOutputStream()
            val rc = CliApp.run(arrayOf("analyze", "--root", root.path, flag, fifo.path), err = PrintStream(err))
            assertEquals(1, rc)
            assertTrue(flag in err.toString() && "regular file" in err.toString(), err.toString())
        }
        assertTrue(Files.isSymbolicLink(link.toPath()))
        assertTrue(Files.readAttributes(fifo.toPath(), BasicFileAttributes::class.java).isOther)
    }

    @Test fun lateFifoIsNeverReplaced(@TempDir root: File) {
        val fifo = root.resolve("fifo")
        checkOutputPaths(mapOf("--out" to fifo), null, null, null)
        assertEquals(0, ProcessBuilder("mkfifo", fifo.path).start().waitFor())
        assertThrows(IllegalArgumentException::class.java) { writeReportAtomic(fifo, "report") }
        assertTrue(Files.readAttributes(fifo.toPath(), BasicFileAttributes::class.java).isOther)
        assertEquals(listOf(fifo), root.listFiles()!!.toList())
    }

    @Test fun reportsRespectUmaskAndPreserveExistingMode(@TempDir root: File) {
        val ordinary = root.resolve("reference").apply { writeText("sample") }
        val report = root.resolve("report")
        writeReportAtomic(report, "first")
        assertEquals(Files.getPosixFilePermissions(ordinary.toPath()), Files.getPosixFilePermissions(report.toPath()))
        for (mode in listOf("rw-rw----", "rw-------", "r--r-----")) {
            val expected = PosixFilePermissions.fromString(mode)
            Files.setPosixFilePermissions(report.toPath(), expected)
            writeReportAtomic(report, mode)
            assertEquals(mode, report.readText())
            assertEquals(expected, Files.getPosixFilePermissions(report.toPath()))
        }
    }

    @Test fun logicalReplay(@TempDir root: File) {
        val source = """
            package fixture.logic
            import tmt_runtime.__TmtKotlinRuntime__ as Rt
            object Main {
                var calls = ""
                fun left(v: Boolean): Boolean { calls += "L"; return v }
                fun right(v: Boolean): Boolean { calls += "R"; return v }
                fun both(a: Boolean, b: Boolean) = left(a) && right(b)
                fun either(a: Boolean, b: Boolean) = left(a) || right(b)
                fun nullable(v: Boolean): Boolean? = if (left(v)) true else null
                fun guardedAnd(andFlag: Boolean, b: Boolean) = nullable(andFlag) != null && right(b)
                fun guardedOr(orFlag: Boolean, b: Boolean) = nullable(orFlag) != null || right(b)
                @JvmStatic fun runOnly(i: Int): String {
                    Rt.setCurrentTest("Case.test", "Case")
                    calls = ""
                    val a = i and 2 != 0
                    val b = i and 1 != 0
                    val v = when (i / 4) {
                        0 -> both(a, b)
                        1 -> either(a, b)
                        2 -> guardedAnd(a, b)
                        else -> guardedOr(a, b)
                    }
                    return v.toString() + calls
                }
            }
        """.trimIndent()
        val candidates = MutationCatalog.discover("App.kt", source, MutationProfile.FULL).first
            .filter { it.rule.startsWith("logical-") }
        assertEquals(12, candidates.size)
        for (candidate in candidates) {
            val kind = when (candidate.enclosingScope) {
                "Main.both" -> ProbeKind.LOGICAL_AND
                "Main.either" -> ProbeKind.LOGICAL_OR
                else -> if (candidate.rule == "logical-operator") ProbeKind.SWITCH else ProbeKind.LOGICAL_IN_PLACE
            }
            assertEquals(kind, candidate.probeSpec?.kind, candidate.toString())
        }
        val (exit, output) = InProcessKotlin.compile(root, mapOf("App.kt" to ProbeInstrumenter.instrument(source, candidates).text))
        assertEquals(ExitCode.OK, exit, output)
        val engine = CampaignEngine()
        val options = CampaignOptions(root)
        InProcessKotlin.Runner(root).use { runner ->
            val errors = mutableListOf<String>()
            for (guarded in listOf(false, true)) for (row in File("verification/pict/logical-replay.tsv").readLines().drop(1)) {
                val (operator, left, right, mutant, route) = row.split('\t')
                val and = operator == "and"
                val a = left.toBoolean()
                val b = right.toBoolean()
                val i = (if (guarded) 8 else 0) + (if (and) 0 else 4) + (if (a) 2 else 0) + (if (b) 1 else 0)
                val scope = listOf("both", "either", "guardedAnd", "guardedOr")[i / 4]
                val cand = candidates.single { it.enclosingScope == "Main.$scope" &&
                    (if (mutant == "swap") it.rule == "logical-operator" else it.mutantTag == "logic:$mutant") }
                val spec = cand.probeSpec!!
                val obs = runner.observe("logic", i).getValue(spec.siteId)
                val orig = if (and) a && b else a || b
                val mut = when (mutant) { "lhs" -> a; "rhs" -> b; else -> if (and) a || b else a && b }
                val calls = when (mutant) { "lhs" -> "L"; "rhs" -> "R"; else -> if (a == and) "L" else "LR" }
                assertEquals("$mut$calls", runner.replay(spec.siteId, spec.mutantCode, "logic", i), row)
                assertTrue(runner.isActivated())
                val infected = runner.isInfected()
                val tests = runner.flippedTests()
                val finding = if (route == "worker") {
                    engine.classifyWorkerReplay(cand, obs, DomainConstraint.Unconstrained,
                        WorkerReplayResult(1, 0, true, infected, tests), false, "", options)
                } else {
                    engine.classifyProbeReplay(cand, obs, DomainConstraint.Unconstrained,
                        TestRunOutcome(0, false, false, setOf("t"), emptySet(), "", "", 1L),
                        ReplayTelemetry(true, true, infected, tests), setOf("t"), false, "", options)
                }
                val expected = if (orig == mut) FindingStatus.INPUT_GAP else FindingStatus.ASSERTION_GAP
                if (finding.status != expected) errors.add("$scope $row -> ${finding.status} expected $expected")
                if (orig != mut) assertEquals(listOf("Case.test"), finding.observedTests, "$scope $row")
                if (mutant == "lhs" && orig != mut) {
                    val mixed = obs.copy(orderMask = 6, observedTests = listOf("Case.same", "Case.test"),
                        logicalMasks = mapOf("Case.same" to 4, "Case.test" to 2))
                    val result = engine.classifyWorkerReplay(cand, mixed, DomainConstraint.Unconstrained,
                        WorkerReplayResult(2, 0, true, infected, tests), false, "", options)
                    assertEquals(listOf("Case.test"), result.observedTests)
                }
            }
            assertTrue(errors.isEmpty(), errors.joinToString("\n"))
        }
    }

    @Test fun stackWalksAreBoundedWithoutDroppingHits(@TempDir root: File) {
        val source = """
            package fixture.hot
            import tmt_runtime.__TmtKotlinRuntime__ as Rt
            object Main {
                @JvmStatic fun run(): String {
                    val thread = object : Thread() {
                        var walks = 0
                        override fun getStackTrace(): Array<StackTraceElement> {
                            walks++
                            return arrayOf(StackTraceElement("FirstTest", "case", "Test.kt", 1))
                        }
                        override fun run() {
                            repeat(10000) { Rt.cmp(1, it, 2, 0) }
                            Rt.setCurrentTest("LaterTest.case", "LaterTest")
                            Rt.cmp(1, 0, 2, 0)
                        }
                    }
                    thread.start()
                    thread.join()
                    return thread.walks.toString()
                }
            }
        """.trimIndent()
        val (exit, output) = InProcessKotlin.compile(root, mapOf("Hot.kt" to source))
        assertEquals(ExitCode.OK, exit, output)
        InProcessKotlin.Runner(root).use { runner ->
            repeat(2) {
                assertTrue(runner.trace("hot").toInt() in 1..64)
                val obs = runner.observe("hot").getValue(1)
                assertEquals(10001L, obs.hitCount)
                assertEquals(7, obs.orderMask)
                assertTrue(obs.hasUnattributedHit)
                assertEquals(setOf("FirstTest", "LaterTest"), obs.observedTestClasses.toSet())
                assertTrue(runner.replay(1, "op:>=", "hot").toInt() in 1..64)
                assertTrue(runner.isInfected())
            }
        }
    }
}
