package tmt.kotlin.campaign

import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import tmt.kotlin.ast.MutationCatalog
import tmt.kotlin.ast.ProbeInstrumenter
import tmt.kotlin.cli.CliApp
import tmt.kotlin.model.EvidenceTag
import tmt.kotlin.model.Finding
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.MutationCandidate
import tmt.kotlin.model.MutationProfile
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.net.URLClassLoader

/**
 * Unit-level regression tests for v0.3.9 dogfooding findings F-08 (probe guards), F-11 (test names) and F-13 (CLI diagnostics).
 * The PICT matrix is in [V039DogfoodFixesPictTest]; whole campaigns are in `DogfoodingV039DiagnosticsGradleTest`.
 */
class DogfoodingV039DiagnosticsTest {
    // --- F-08: probe guards ---

    @ParameterizedTest
    @ValueSource(
        strings = [
            "contract { returns(true) implies (x != null) }",
            "kotlin.contracts.contract { returns(true) implies (x != null) }",
        ],
    )
    fun `contract blocks yield no mutants`(contract: String) {
        val candidates = full("import kotlin.contracts.contract\nfun f(x: String?): Boolean {\n$contract\nreturn x != null\n}")
        assertEquals(setOf(4), candidates.map { it.span.startLine }.toSet(), "$candidates")
    }

    @Test
    fun `user-defined contract functions are still mutated`() {
        val candidates = full("import pact.contract\nfun f() {\ncontract { verify(1) }\n}\nfun g(p: Pact) {\np.contract { verify(2) }\n}")
        assertEquals(setOf(3, 6), candidates.filter { it.rule == "statement-remove" }.map { it.span.startLine }.toSet())
    }

    @ParameterizedTest(name = "{0} | {1} -> {2}")
    @CsvSource(
        delimiter = '|',
        value = [
            "x: Int, y: Int            | x and y                    | true",
            "x: Long                   | x and 0xFF                 | true",
            "x: Long, n: Int           | x ushr n                   | true",
            "s: String                 | s.hashCode() xor 31        | true",
            "x: Int, y: Int            | (x > 1) and (y > 2)        | false",
            "a: Boolean                | a or true                  | false",
            "a: Boolean                | !a xor a                   | false",
            "x: UInt                   | x shl 3                    | false",
            "x: Byte, y: Byte          | x and y                    | false",
            "x: Int?                   | x!! and 1                  | false",
            "x: Int                    | listOf(true).map { x -> x and true } | false",
            "x: java.math.BigInteger   | x and x                    | false",
            "x: Int                    | 0..x                       | true",
            "xs: List<Int>             | 0 until xs.size            | true",
            "x: Long                   | 0..x                       | false",
            "x: Foo                    | 0 until x.size             | false",
            "a: Char, b: Char          | a..b                       | false",
            "a: Float, b: Float        | a..b                       | false",
            "a: String, b: String      | a..b                       | false",
        ],
    )
    fun `bitwise and range probes need proven operand types`(params: String, expression: String, expected: Boolean) {
        val candidates = full("fun f($params) {\nval r = $expression\n}").filter { it.rule in setOf("bitwise-operator", "range-boundary") }
        assertTrue(candidates.isNotEmpty())
        assertEquals(setOf(expected), candidates.map { it.probeSpec != null }.toSet(), "$candidates")
    }

    @Test
    fun `operand types resolve through loops, class members and constants but not implicit receivers`() {
        val source = """
            private const val MASK = 0xFF
            class Bits(private val width: Int) {
                private val limit = 8
                fun member() { val r = width and limit }
                fun constant() { val r = MASK and limit }
                fun loop(n: Int) { for (i in 0 until n step 2) { val r = i and 1 } }
                fun receiver(o: Other) { with(o) { val r = width and limit } }
                fun Other.extension() { val r = width and limit }
            }
            class Derived : Base() { fun inherited() { val r = MASK and 1 } }
        """.trimIndent()
        val probed = full(source).filter { it.rule == "bitwise-operator" }.groupBy({ it.enclosingScope.removeSuffix(".r").substringAfterLast('.') }, { it.probeSpec != null })
        assertEquals(
            mapOf("member" to true, "constant" to true, "loop" to true, "receiver" to false, "extension" to false, "inherited" to false),
            probed.mapValues { (_, values) -> values.toSet().single() },
        )
    }

    @ParameterizedTest(name = "{0}; {1} -> {2}")
    @CsvSource(
        delimiter = '|',
        value = [
            "var t = 0                         | t += x       | true",
            "var t: Double = 0.5               | t *= x       | true",
            "var t = x                         | t -= 1       | true",
            "val t = mutableListOf<Int>()      | t += x       | false",
            "var t = listOf<Int>()             | t += x       | false",
            "val t = mutableMapOf<Int, Int>()  | t += extra   | false",
            "var t = \"\"                      | t += x       | false",
            "var t: Short = 1                  | t += x       | false",
            "var t by delegate                 | t += x       | false",
            "val unused = 0                    | field += x   | false",
        ],
    )
    fun `compound assignment probes need a local numeric var`(declaration: String, assignment: String, expected: Boolean) {
        val candidates = full("class C {\nvar field = 0\nfun f(x: Int, extra: Map<Int, Int>) {\n$declaration\n$assignment\n}\n}")
            .filter { it.rule == "compound-assignment" }
        assertTrue(candidates.isNotEmpty())
        assertEquals(setOf(expected), candidates.map { it.probeSpec != null }.toSet())
    }

    @ParameterizedTest(name = "{0} -> {2}")
    @CsvSource(
        delimiter = '|',
        value = [
            "inline fun f(a: Boolean, p: () -> Boolean): Boolean             | a && p()                | false",
            "inline fun f(a: Boolean, p: () -> Boolean): Boolean             | a && listOf(1).any { p() } | false",
            "inline fun f(a: Boolean, p: Predicate): Boolean                 | a && p()                | false",
            "inline fun f(a: Boolean, p: () -> Boolean): Boolean             | a && helper(p)          | false",
            "inline fun f(a: Boolean, crossinline p: () -> Boolean): Boolean | a && p()                | true",
            "inline fun f(a: Boolean, noinline p: () -> Boolean): Boolean    | a && p()                | true",
            "inline fun f(a: Boolean, b: Boolean): Boolean                   | a && b                  | true",
            "fun f(a: Boolean, p: () -> Boolean): Boolean                    | a && p()                | true",
            "suspend fun f(a: Boolean, api: Api): Boolean                    | a && api.load()         | false",
            "suspend fun f(a: Boolean, b: Boolean): Boolean                  | a && b                  | true",
            "suspend fun f(a: Boolean, s: String): Boolean                   | a && s.startsWith(\"x\") | true",
            "suspend fun f(a: Boolean): Boolean                              | a && regular()          | true",
            "suspend fun f(a: Boolean): Boolean                              | a && suspending()       | false",
            "fun f(a: Boolean, d: Deferred<Boolean>)                         | a && d.await()          | false",
            "fun f(a: Boolean, api: Api)                                     | runBlocking { a && api.load() } | false",
            "fun f(a: Boolean, api: Api)                                     | onStart { a && api.load() } | false",
        ],
    )
    fun `lambda-wrapping probes skip inline parameters and suspend calls`(signature: String, expression: String, expected: Boolean) {
        val source = "fun regular(): Boolean = true\nsuspend fun suspending(): Boolean = true\nfun onStart(block: suspend () -> Boolean) {}\n" +
            "$signature {\nval r = $expression\nreturn r\n}"
        val candidates = full(source).filter { it.rule == "logical-operator" }
        assertEquals(listOf(expected), candidates.map { it.probeSpec != null })
    }

    private fun full(source: String): List<MutationCandidate> = MutationCatalog.discover("F.kt", source, MutationProfile.FULL).first

    // --- F-11: stack-based test names ---

    @Test
    fun `stack attribution skips framework frames and names the enclosing test method`(@TempDir tmp: File) {
        val sources = mapOf(
            "Runtime.kt" to ProbeInstrumenter.generateRuntimeSource(),
            "Engine.kt" to "package io.kotest.engine.test\nobject InterceptorTest { fun run(body: () -> Unit) = body() }\n",
            "Coroutines.kt" to "package kotlinx.coroutines.test\nobject BuildersTest { fun run(body: () -> Unit) = body() }\n",
            "Fixture.kt" to """
                package fixture
                import tmt_runtime.__TmtKotlinRuntime__ as Rt
                import kotlin.coroutines.*

                fun start(body: suspend () -> Unit) = body.startCoroutine(Continuation(EmptyCoroutineContext) { it.getOrThrow() })
                class PlainTest { fun direct() { Rt.litInt(1, 5) } }
                class CoroTest {
                    fun resize() = start { Rt.litInt(2, 5) }
                    class Nested { fun shrink() { val body: suspend () -> Unit = { Rt.litInt(6, 5) }; start(body) } }
                }
                class AcronymsTest { init { start { Rt.litInt(3, 5) } } }
                object Main {
                    // A fresh thread keeps the frames of the surrounding test class off the inspected stack.
                    @JvmStatic fun run(): String {
                        var failure: Throwable? = null
                        Thread { trace() }.apply { setUncaughtExceptionHandler { _, t -> failure = t }; start(); join() }
                        failure?.let { throw it }
                        return Rt.exportObservationsTsv()
                    }
                    private fun trace() {
                        Rt.configureInProcessTrace()
                        PlainTest().direct()
                        CoroTest().resize()
                        CoroTest.Nested().shrink()
                        AcronymsTest()
                        io.kotest.engine.test.InterceptorTest.run { Rt.litInt(4, 5) }
                        kotlinx.coroutines.test.BuildersTest.run { Rt.litInt(5, 5) }
                    }
                }
            """.trimIndent(),
        ).map { (name, text) -> tmp.resolve(name).apply { writeText(text) } }
        val classes = tmp.resolve("classes")
        val buffer = ByteArrayOutputStream()
        val args = listOf("-no-stdlib", "-no-reflect", "-nowarn", "-classpath", System.getProperty("java.class.path"), "-d", classes.path) + sources.map { it.path }
        assertEquals(ExitCode.OK, PrintStream(buffer).use { K2JVMCompiler().exec(it, *args.toTypedArray()) }, "$buffer")

        val main = URLClassLoader(arrayOf(classes.toURI().toURL()), javaClass.classLoader).loadClass("fixture.Main")
        val tsv = main.getMethod("run").invoke(null) as String
        val testsBySite = tsv.lines().filter { it.isNotBlank() }.associate { line -> line.split('\t').let { it[0].toInt() to it[12] } }
        assertEquals("fixture.PlainTest.direct", testsBySite[1], tsv)
        assertEquals("fixture.CoroTest.resize", testsBySite[2], tsv)
        assertEquals("fixture.AcronymsTest", testsBySite[3], tsv)
        assertEquals("fixture.CoroTest\$Nested.shrink", testsBySite[6], tsv)
        assertEquals("", testsBySite[4], tsv)
        assertEquals("", testsBySite[5], tsv)
    }

    // --- F-13: CLI diagnostics ---

    @Test
    fun `report-only writes the baseline from a complete checkpoint and keeps it for a partial one`(@TempDir root: File) {
        root.resolve("settings.gradle.kts").writeText("rootProject.name = \"cp\"\n")
        root.resolve("build.gradle.kts").writeText("plugins { kotlin(\"jvm\") }\n")
        root.resolve("src/main/kotlin/Calc.kt").apply { parentFile.mkdirs() }.writeText("fun isPositive(x: Int): Boolean = x > 0\n")
        val candidates = CampaignEngine().discoverCandidates(CampaignOptions(rootDir = root)).second
        val checkpoint = root.resolve("cp.jsonl")
        val journal = CheckpointJournal(checkpoint)
        val baseline = root.resolve("baseline.json")
        fun run(vararg extra: String): Pair<Int, String> {
            val err = ByteArrayOutputStream()
            val args = arrayOf("analyze", "--root", root.path, "--checkpoint", checkpoint.path, "--report-only", *extra)
            return CliApp.run(args, out = PrintStream(ByteArrayOutputStream()), err = PrintStream(err)) to err.toString()
        }

        journal.append(gapFinding(candidates.first()))
        assertEquals(3, run("--write-baseline", baseline.path).first)
        assertFalse(baseline.exists(), "A partial checkpoint must not create a baseline")

        candidates.drop(1).forEach { journal.append(gapFinding(it)) }
        val (exit, err) = run("--write-baseline", baseline.path)
        assertEquals(2, exit, err)
        val text = baseline.readText()
        assertTrue(candidates.all { it.id in text }, text)
        assertEquals(0, run("--baseline", baseline.path).first, "The written baseline must suppress the same gaps")
    }

    private fun gapFinding(c: MutationCandidate) = Finding(
        id = c.id, status = FindingStatus.INPUT_GAP, evidence = EvidenceTag.OBSERVED, file = c.file,
        line = c.span.startLine, column = c.span.startColumn, rule = c.rule, expression = c.expression, mutation = c.mutation,
    )

    @Test
    fun `since reports a missing repository separately from an unknown revision`(@TempDir root: File) {
        root.resolve("settings.gradle.kts").writeText("rootProject.name = \"nogit\"\n")
        root.resolve("build.gradle.kts").writeText("plugins { kotlin(\"jvm\") }\n")
        fun run(): Pair<Int, String> {
            val err = ByteArrayOutputStream()
            return CliApp.run(arrayOf("list", "--root", root.path, "--since", "HEAD"), out = PrintStream(ByteArrayOutputStream()), err = PrintStream(err)) to err.toString()
        }
        val (outsideExit, outside) = run()
        assertEquals(1, outsideExit)
        assertTrue(outside.contains("Not a Git repository"), outside)

        assertEquals(0, ProcessBuilder("git", "init", "-q").directory(root).start().waitFor())
        val (emptyExit, empty) = run()
        assertEquals(1, emptyExit)
        assertTrue(empty.contains("unable to resolve commit"), empty)
        assertFalse(empty.contains("Not a Git repository"), empty)
    }

    @Test
    fun `first compile error is one line with a project-relative path`(@TempDir snapshot: File) {
        val stdout = "> Task :compileKotlin FAILED\nw: unused\ne: file://${snapshot.canonicalPath}/src/A.kt:3:5 Argument   type mismatch\ne: second\n"
        assertEquals("e: src/A.kt:3:5 Argument type mismatch", CampaignEngine.firstCompileErrorLine(stdout, "", snapshot))
        assertEquals("src/A.java:3: error: ';' expected", CampaignEngine.firstCompileErrorLine("", "${snapshot.absolutePath}/src/A.java:3: error: ';' expected", snapshot))
        assertNull(CampaignEngine.firstCompileErrorLine("> Task :compileKotlin FAILED", "FAILURE: Build failed", snapshot))
        assertEquals(303, CampaignEngine.firstCompileErrorLine("e: " + "x".repeat(900), "", snapshot)!!.length)
    }
}
