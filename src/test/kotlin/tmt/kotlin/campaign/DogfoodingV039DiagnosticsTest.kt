package tmt.kotlin.campaign

import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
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
import tmt.kotlin.model.ProbeKind
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.net.URLClassLoader
import java.security.MessageDigest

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

    @ParameterizedTest(name = "{0} {1} -> skipped={2}")
    @CsvSource(
        delimiter = '|',
        value = [
            "import kotlin.contracts.*                                  | contract { returns() implies x }                  | true",
            "import kotlin.contracts.*                                  | contract { helper() }                             | true",
            "''                                                         | contract { returns() implies x }                  | false",
            "''                                                         | contract { callsInPlace(block) }                  | false",
            "''                                                         | contract { returnsNotNull() implies x }           | false",
            "''                                                         | contract { helper() }                             | false",
            "''                                                         | contract { api.returns(1) }                       | false",
            "import pact.contract                                       | contract { returns() implies x }                  | false",
            "fun contract(b: () -> Unit) = b()                          | contract { helper() }                             | false",
            "import kotlin.contracts.*; fun contract(b: () -> Unit) = b() | contract { helper() }                           | false",
            "import kotlin.contracts.contract                           | helper(); contract { helper() }                   | false",
            "import kotlin.contracts.contract as promise                | contract { returns() implies x }                  | false",
            "import kotlin.contracts.contract; fun contract(b: () -> Unit) = b() | contract { returns() implies x }         | false",
        ],
    )
    fun `only standard contracts are skipped`(header: String, body: String, skipped: Boolean) {
        val candidates = full("${header.replace("; ", "\n")}\nfun f(x: Boolean, block: () -> Unit) {\n${body.replace("; ", "\n")}\n}")
        assertEquals(skipped, candidates.none { it.rule == "statement-remove" && it.expression.startsWith("contract") }, "$candidates")
    }

    // Not part of the PICT table, whose rows are compiled with K2: only K1 accepts a contract under an alias.
    @ParameterizedTest(name = "{0} -> skipped={1}")
    @CsvSource(
        delimiter = '|',
        value = [
            "import kotlin.contracts.contract as promise                               | true",
            "import kotlin.contracts.contract as promise; import pact.contract         | true",
            "import kotlin.contracts.contract as `promise`                             | true",
            "import kotlin.contracts.contract                                          | false",
            "import kotlin.contracts.*                                                 | false",
            "import pact.contract as promise                                           | false",
            "import kotlin.contracts.contract as promise; fun promise(b: () -> Unit) = b() | false",
        ],
    )
    fun `aliased contracts are resolved through their import`(header: String, skipped: Boolean) {
        val candidates = full("${header.replace("; ", "\n")}\nfun f(x: Boolean) {\npromise { returns() implies x }\n}")
        assertEquals(skipped, candidates.none { it.rule == "statement-remove" && it.expression.startsWith("promise") }, "$candidates")
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "class C {\nfun NAME(b: () -> Unit) = b()\nBODY\n}",
            "class C {\nBODY\ncompanion object { fun NAME(b: () -> Unit) = b() }\n}",
            "open class Base { fun NAME(b: () -> Unit) = b() }\nclass C : Base() {\nBODY\n}",
            "fun outer(NAME: (() -> Unit) -> Unit) {\nBODY\n}",
            "fun outer() {\nval NAME: (() -> Unit) -> Unit = { it() }\nBODY\n}",
            "fun outer(p: Pair<(() -> Unit) -> Unit, Int>) {\nval (NAME, n) = p\nBODY\n}",
            "class C(val NAME: (() -> Unit) -> Unit) {\nBODY\n}",
            "class C {\nval NAME: (() -> Unit) -> Unit = { it() }\nBODY\n}",
            "open class Base { val NAME: (() -> Unit) -> Unit = { it() } }\nclass C : Base() {\nBODY\n}",
            "val NAME: (() -> Unit) -> Unit = { it() }\nBODY",
        ],
    )
    fun `declarations in the file shadow the imported contract`(template: String) {
        for ((import, name) in listOf("contract" to "contract", "*" to "contract", "contract as promise" to "promise")) {
            fun candidatesFor(source: String) = full("import kotlin.contracts.$import\n" + source.replace("BODY", "fun f(x: Boolean) {\n$name { returns() implies x }\n}"))
                .filter { it.rule == "statement-remove" && it.expression.startsWith(name) }
            assertEquals(1, candidatesFor(template.replace("NAME", name)).size, "$import: $template")
            assertEquals(0, candidatesFor(template.replace("NAME", "other")).size, "$import: $template")
        }
    }

    @Test
    fun `a parameter of the calling function shadows the imported contract`() {
        for ((import, name) in listOf("contract" to "contract", "*" to "contract", "contract as promise" to "promise")) {
            fun rulesFor(parameter: String) = full("import kotlin.contracts.$import\nfun f(x: Int, $parameter: (() -> Unit) -> Unit) {\nvar n = 0\n}\nfun g(x: Int, $parameter: (() -> Unit) -> Unit) {\n$name { helper(x + 1) }\n}")
                .map { it.rule }.toSet()
            assertTrue(rulesFor(name).containsAll(setOf("statement-remove", "arithmetic-operator")), "$import: ${rulesFor(name)}")
            assertEquals(emptySet<String>(), rulesFor("other") intersect setOf("statement-remove", "arithmetic-operator"), import)
        }
    }

    @ParameterizedTest(name = "{0} | {1} -> {2}")
    @CsvSource(
        delimiter = '|',
        value = [
            "a: Int, b: Int, c: Int                | (a * b) / c   | true",
            "a: Long, b: Long, c: Long             | (a * b) / c   | true",
            "a: Long                               | (a * 100) / 3 | true",
            "a: Int                                | (a * 100) / 3 | true",
            "a: Int, b: Long                       | (a * b) / b   | false",
            "a: Int                                | (a * 100L) / 3 | false",
            "a: Float, b: Float                    | (a * b) / 2f  | false",
            "a: Double, b: Double                  | (a * b) / b   | false",
            "a: java.math.BigDecimal, b: java.math.BigDecimal | (a * b) / b | false",
            "a: Short, b: Short                    | (a * b) / b   | false",
            "a: Int                                | -a            | true",
            "a: Long, b: Int                       | -(a + b)      | true",
            "a: Float                              | -a            | false",
            "a: Double                             | -a            | false",
            "a: java.math.BigDecimal               | -a            | false",
            "a: Foo                                | -a.value      | false",
        ],
    )
    fun `rounding and sign probes need Int or Long operands`(params: String, expression: String, expected: Boolean) {
        val candidates = full("fun f($params) {\nval r = $expression\n}").filter { it.rule in setOf("integer-rounding-order", "unary-sign") }
        assertEquals(listOf(expected), candidates.map { it.probeSpec != null }, "$candidates")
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
            "val unused = 0                    | field += x   | true",
            "val field = mutableListOf<Int>()  | field += x   | false",
            "val unused = 0                    | total += x   | true",
            "val unused = 0                    | shared += x  | true",
            "val unused = 0                    | items += x   | false",
            "val unused = 0                    | names += x   | false",
            "val unused = 0                    | lazySum += x | false",
            "val unused = 0                    | inherited += x | false",
        ],
    )
    fun `compound assignment probes need a numeric var of the same file`(declaration: String, assignment: String, expected: Boolean) {
        val candidates = full("var shared = 0\nclass C {\nvar field = 0\nprivate var total: Long = 0L\nval items = mutableListOf<Int>()\n" +
            "var names = listOf<Int>()\nvar lazySum by delegate\nfun f(x: Int, extra: Map<Int, Int>) {\n$declaration\n$assignment\n}\n}")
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
            "suspend fun f(a: Boolean): Boolean                              | a && coroutineContext.isActive | false",
            "suspend fun f(a: Boolean): Boolean                              | a && kotlin.coroutines.coroutineContext.isActive | false",
            "suspend fun f(a: Boolean): Boolean                              | a && currentCoroutineContext().isActive | false",
            "fun f(a: Boolean)                                               | external { a && coroutineContext.isActive } | false",
            "suspend fun f(a: Boolean, s: CoroutineScope): Boolean           | a && s.coroutineContext.isActive | true",
            "fun f(a: Boolean, coroutineContext: CoroutineContext)           | a && coroutineContext.isActive | true",
        ],
    )
    fun `logical probes stay out of lambdas for inline parameters and suspend calls`(signature: String, expression: String, inLambda: Boolean) {
        val source = "fun regular(): Boolean = true\nsuspend fun suspending(): Boolean = true\nfun onStart(block: suspend () -> Boolean) {}\n" +
            "$signature {\nval r = $expression\nreturn r\n}"
        val candidates = full(source).filter { it.rule == "logical-operator" }
        assertEquals(listOf(if (inLambda) ProbeKind.LOGICAL_AND else ProbeKind.SWITCH), candidates.map { it.probeSpec?.kind })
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
                class FlowSpec { init { start { Rt.litInt(7, 5) } } }
                class GridTests { fun fill() = start { Rt.litInt(8, 5) } }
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
                        FlowSpec()
                        GridTests().fill()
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
        assertEquals("fixture.FlowSpec", testsBySite[7], tsv)
        assertEquals("fixture.GridTests.fill", testsBySite[8], tsv)
        assertEquals("", testsBySite[4], tsv)
        assertEquals("", testsBySite[5], tsv)
    }

    // --- F-13: CLI diagnostics ---

    @Test
    fun `report-only writes the baseline from a complete checkpoint and keeps it for a partial or unverified one`(@TempDir root: File, @TempDir out: File) {
        root.resolve("settings.gradle.kts").writeText("rootProject.name = \"cp\"\n")
        root.resolve("build.gradle.kts").writeText("plugins { kotlin(\"jvm\") }\n")
        root.resolve("src/main/kotlin/Calc.kt").apply { parentFile.mkdirs() }.writeText("fun isPositive(x: Int): Boolean = x > 0\n")
        val candidates = CampaignEngine().discoverCandidates(CampaignOptions(rootDir = root)).second
        val checkpoint = root.resolve("cp.jsonl")
        val baseline = out.resolve("baseline.json")
        fun currentJournal(): CheckpointJournal {
            val (project, _) = CampaignEngine().discoverCandidates(CampaignOptions(rootDir = root))
            val sources = project.kotlinSourceFiles.associate { it.relativeTo(root.canonicalFile).path to it.readText() }
            val options = CampaignOptions(rootDir = root, checkpointFile = checkpoint, writeBaselineFile = baseline, suggestAssertions = true)
            val (fingerprint, components) = CampaignEngine().computeContextFingerprintAndComponents(project, options, sources)
            return CheckpointJournal(checkpoint, fingerprint, components)
        }
        fun run(vararg extra: String): Pair<Int, String> {
            val err = ByteArrayOutputStream()
            val args = arrayOf("analyze", "--root", root.path, "--checkpoint", checkpoint.path, "--report-only", *extra)
            return CliApp.run(args, out = PrintStream(ByteArrayOutputStream()), err = PrintStream(err)) to err.toString()
        }

        // Verdicts without a header may come from any campaign.
        candidates.forEach { CheckpointJournal(checkpoint).append(gapFinding(it)) }
        val (headerlessExit, headerlessErr) = run("--write-baseline", baseline.path)
        assertEquals(1, headerlessExit, headerlessErr)
        assertTrue(headerlessErr.contains("no campaign context header"), headerlessErr)
        assertFalse(baseline.exists())
        assertEquals(2, run().first, "Reading a checkpoint without a header is still allowed")

        checkpoint.delete()
        val journal = currentJournal()
        journal.append(gapFinding(candidates.first()))
        assertEquals(3, run("--write-baseline", baseline.path).first)
        assertFalse(baseline.exists(), "A partial checkpoint must not create a baseline")

        candidates.drop(1).forEach { journal.append(gapFinding(it)) }
        val (exit, err) = run("--write-baseline", baseline.path)
        assertEquals(2, exit, err)
        val text = baseline.readText()
        assertTrue(candidates.all { it.id in text }, text)
        assertEquals(0, run("--baseline", baseline.path).first, "The written baseline must suppress the same gaps")

        // A stale section behind a current header is rejected as well.
        val current = checkpoint.readText()
        checkpoint.appendText("#tmt-context:0123|tests=old\n")
        assertEquals(1, run("--write-baseline", baseline.path).first)
        checkpoint.writeText(current)

        root.resolve("src/test/kotlin/CalcTest.kt").apply { parentFile.mkdirs() }.writeText("class CalcTest\n")
        for (extra in listOf(emptyArray(), arrayOf("--exclude", "**/*.kt", "--replace-baseline"))) {
            val (staleExit, staleErr) = run("--write-baseline", baseline.path, *extra)
            assertEquals(1, staleExit, staleErr)
            assertTrue(staleErr.contains("test files changed"), staleErr)
            assertEquals(text, baseline.readText(), "A stale checkpoint must not change the baseline")
        }
    }

    @Test
    fun `a normal run writes the baseline from reused verdicts only when the checkpoint is verified`(@TempDir root: File, @TempDir out: File) {
        val fixture = CheckpointFixture(root, out)
        fixture.baseline.writeText("untouched")
        fun run(vararg extra: String): Pair<Int, String> {
            val err = ByteArrayOutputStream()
            val args = arrayOf("analyze", "--root", root.path, "--checkpoint", fixture.checkpoint.path, *extra)
            return CliApp.run(args, out = PrintStream(ByteArrayOutputStream()), err = PrintStream(err)) to err.toString()
        }

        // Partly reused verdicts are rejected before Gradle starts, fully reused ones before the baseline is replaced.
        val headerless = CheckpointJournal(fixture.checkpoint)
        for (candidate in fixture.candidates) {
            headerless.append(gapFinding(candidate))
            val recorded = fixture.checkpoint.readText()
            val (exit, err) = run("--write-baseline", fixture.baseline.path)
            assertEquals(1, exit, err)
            assertTrue(err.contains("was not modified") && err.contains("no campaign context header"), err)
            assertEquals("untouched", fixture.baseline.readText())
            assertEquals(recorded, fixture.checkpoint.readText())
        }
        assertFalse(root.resolve("gradle-started").exists())
        assertEquals(2, run().first, "Resuming without --write-baseline is still allowed")

        fixture.checkpoint.delete()
        fixture.baseline.delete()
        fixture.candidates.forEach { fixture.currentJournal().append(gapFinding(it)) }
        val (exit, err) = run("--write-baseline", fixture.baseline.path)
        assertEquals(2, exit, err)
        val text = fixture.baseline.readText()
        assertTrue(fixture.candidates.all { it.id in text }, text)
    }

    @ParameterizedTest(name = "reportOnly={0}")
    @ValueSource(booleans = [true, false])
    fun `the verified checkpoint content is the one that reaches the baseline`(reportOnly: Boolean, @TempDir root: File, @TempDir out: File) {
        val fixture = CheckpointFixture(root, out)
        fixture.candidates.forEach { fixture.currentJournal().append(gapFinding(it)) }
        var loads = 0
        // Another process replaces the checkpoint right after it was read.
        val engine = CampaignEngine(
            loadCheckpoint = { journal ->
                loads++
                journal.loadCompletedWithDiagnostics().also { fixture.checkpoint.writeText("") }
            },
            hostMemoryProvider = { HostMemory(8L shl 30, null) },
        )

        val report = engine.run(fixture.options.copy(reportOnly = reportOnly))

        assertEquals(1, loads)
        assertEquals(setOf(FindingStatus.INPUT_GAP), report.findings.map { it.status }.toSet())
        val text = fixture.baseline.readText()
        assertTrue(fixture.candidates.all { it.id in text }, text)
    }

    @Test
    fun `verdicts recorded before the current verdict rules never reach a baseline`(@TempDir root: File, @TempDir out: File) {
        val fixture = CheckpointFixture(root, out)
        fixture.baseline.writeText("untouched")
        val (fingerprint, components) = fixture.context()
        fun fingerprintOf(parts: Map<String, String>): String = MessageDigest.getInstance("SHA-256")
            .digest(parts.entries.joinToString("") { (key, value) -> "$key=$value\u0000" }.toByteArray())
            .take(16).joinToString("") { "%02x".format(it) }
        assertEquals(fingerprint, fingerprintOf(components), "The test must reproduce how the engine computes a fingerprint")

        // v0.3.8 wrote the same header without the rules, and this branch still reports that tool version.
        val legacy = components - "verdictRules"
        assertEquals(CHECKPOINT_COMPAT_VERSION, components["verdictRules"])
        val writer = CheckpointJournal(fixture.checkpoint, fingerprintOf(legacy), legacy)
        fixture.candidates.forEach { writer.append(gapFinding(it)) }

        val loaded = CheckpointJournal(fixture.checkpoint, fingerprint, components).loadCompletedWithDiagnostics()
        assertEquals(CheckpointLoadResult(emptyMap(), listOf("verdict rules changed (<none> -> $CHECKPOINT_COMPAT_VERSION)")), loaded)
        val error = assertThrows(IllegalArgumentException::class.java) { CampaignEngine().run(fixture.options.copy(reportOnly = true)) }
        assertTrue(error.message!!.contains("verdict rules changed"), error.message)
        // A normal run evaluates everything again: it starts Gradle, whose failing stub ends the campaign.
        assertThrows(Exception::class.java) { CampaignEngine().run(fixture.options) }
        assertTrue(root.resolve("gradle-started").exists())
        assertEquals("untouched", fixture.baseline.readText())
    }

    /** A project whose `gradlew` only leaves a marker, so a test notices when a campaign starts Gradle. */
    private class CheckpointFixture(root: File, out: File) {
        val checkpoint: File = root.resolve("cp.jsonl")
        val baseline: File = out.resolve("baseline.json")
        val options = CampaignOptions(rootDir = root, checkpointFile = checkpoint, writeBaselineFile = baseline, suggestAssertions = true)
        val candidates: List<MutationCandidate>

        init {
            root.resolve("settings.gradle.kts").writeText("rootProject.name = \"cp\"\n")
            root.resolve("build.gradle.kts").writeText("plugins { kotlin(\"jvm\") }\n")
            root.resolve("gradlew").apply { writeText("#!/bin/sh\ntouch '${root.path}/gradle-started'\nexit 1\n") }.setExecutable(true)
            root.resolve("src/main/kotlin/Calc.kt").apply { parentFile.mkdirs() }.writeText("fun isPositive(x: Int): Boolean = x > 0\n")
            candidates = CampaignEngine().discoverCandidates(options).second
            check(candidates.size > 1)
        }

        fun currentJournal(): CheckpointJournal = context().let { (fingerprint, components) -> CheckpointJournal(checkpoint, fingerprint, components) }

        fun context(): Pair<String, Map<String, String>> {
            val project = CampaignEngine().discoverCandidates(options).first
            val sources = project.kotlinSourceFiles.associate { it.relativeTo(project.rootDir).path to it.readText() }
            return CampaignEngine().computeContextFingerprintAndComponents(project, options, sources)
        }
    }

    @Test
    fun `progress drops counts that arrive after a higher one`() {
        val buffer = ByteArrayOutputStream()
        val reporter = CliApp.ThrottledProgressReporter(PrintStream(buffer), minIntervalMs = 0L) { 1_000L }
        val sent = listOf("Wave 1 [0/3]", "Wave 1 [2/3]", "Wave 1 [1/3]", "Wave 1 [3/3]", "Wave 1 [2/3]", "note", "Wave 2 [0/2]", "Wave 2 [1/2]", "Wave 2 [0/2]", "Wave 2 [1/2]")
        sent.forEach(reporter::onProgress)
        reporter.flushFinal()
        val shown = buffer.toString().trim().lines().map { it.removePrefix("[tmt] ").substringBefore(" (") }
        assertEquals(sent.filterIndexed { index, _ -> index != 2 && index != 4 }, shown)
    }

    @Test
    fun `failure excerpt keeps the failed task and the compiler error next to long lines`() {
        val error = "e: file:///w/A.kt:3:1 Unresolved reference"
        val cause = "* What went wrong:\n${"c".repeat(5_000)}\nshort cause\n\n* Try:\n> Run with --info"
        val noisy = (1..20).joinToString("\n") { "> Task :lib$it:compileKotlin FAILED" }
        for (stdout in listOf("> Task :compileKotlin FAILED\n$error", "$noisy\n$error", "${"Exception ".repeat(500)}\n> Task :a:b FAILED\n$error")) {
            val excerpt = CampaignEngine.formatConciseFailureExcerpt(stdout, cause)
            assertTrue(excerpt.lines().contains(error) && excerpt.contains("short cause") && excerpt.contains(" FAILED"), excerpt)
            assertTrue(excerpt.length <= 800 && excerpt.lines().size <= 10, excerpt)
            assertFalse(excerpt.contains("--info"), excerpt)
        }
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
