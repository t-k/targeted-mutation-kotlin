package tmt.kotlin.campaign

import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import tmt.kotlin.ast.MutationCatalog
import tmt.kotlin.ast.ProbeInstrumenter
import tmt.kotlin.cli.CliApp
import tmt.kotlin.model.DomainConstraint
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.MutationCandidate
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.model.ProbeKind
import tmt.kotlin.model.ProbeSpec
import tmt.kotlin.model.SiteObservation
import tmt.kotlin.runner.ReplayTelemetry
import tmt.kotlin.runner.TestRunOutcome
import tmt.kotlin.runner.WorkerReplayResult
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.net.URLClassLoader

/**
 * Executes every row of `verification/pict/v039-oss-dogfood-fixes.tsv` (F-08 to F-12).
 *
 * The instrumented source of all rows is compiled together with the injected runtime, so a missing type or syntax guard
 * fails with the real compiler error that used to push whole files to source replay.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class V039DogfoodFixesPictTest {
    data class Row(
        val index: Int,
        val operator: String,
        val operands: String,
        val callSite: String,
        val replayPath: String,
        val traceValue: String,
        val original: String,
        val gradleFailure: String,
        val testId: String,
        val phase: String,
    )

    private val table = readTable("verification/pict/v039-oss-dogfood-fixes.tsv")
    private val discovered = mutableMapOf<Int, List<MutationCandidate>>()
    private lateinit var testNameFromUniqueId: (String) -> String

    fun rows(): List<Row> = table.drop(1).mapIndexed { i, c -> Row(i, c[0], c[1], c[2], c[3], c[4], c[5], c[6], c[7], c[8]) }

    @BeforeAll
    fun `compile instrumented sources of all rows`(@TempDir tmp: File) {
        val support = tmp.resolve("Support.kt").apply {
            writeText("package fixture\nsuspend fun fetchBoolean(x: Int): Boolean = x > 0\nsuspend fun fetchInt(x: Int): Int? = x\n")
        }
        val customContract = tmp.resolve("CustomContract.kt").apply {
            writeText("package fixture.custom\nvar updates = 0\nfun contract(block: () -> Unit) = block()\nfun returns(x: Int) { updates += x }\n")
        }
        val runtime = tmp.resolve("Runtime.kt").apply { writeText(ProbeInstrumenter.generateRuntimeSource()) }
        val sources = rows().associate { row -> row.index to sourceFor(row) }
        for ((index, source) in sources) {
            discovered[index] = MutationCatalog.discover("Row$index.kt", source, MutationProfile.FULL).first
        }
        val remaining = discovered.mapValues { (_, candidates) -> candidates.filter { it.probeSpec != null } }.toMutableMap()
        var wave = 0
        var classes = tmp
        // Same schedule as the engine: every probe must compile in one of the waves.
        do {
            wave++
            val files = sources.map { (index, source) ->
                val (instrumented, siteIds) = ProbeInstrumenter.instrumentFileQualified(source, remaining.getValue(index))
                remaining[index] = remaining.getValue(index).filter { it.probeSpec!!.siteId !in siteIds }
                tmp.resolve("wave$wave/Row$index.kt").apply { parentFile.mkdirs(); writeText(instrumented) }
            }
            val outDir = tmp.resolve("classes$wave")
            if (wave == 1) classes = outDir
            val buffer = ByteArrayOutputStream()
            val args = listOf("-no-stdlib", "-no-reflect", "-nowarn", "-classpath", System.getProperty("java.class.path"), "-d", outDir.path) +
                (files + support + customContract + runtime).map { it.path }
            val exit = PrintStream(buffer).use { K2JVMCompiler().exec(it, *args.toTypedArray()) }
            assertEquals(ExitCode.OK, exit, "wave $wave:\n$buffer")
        } while (remaining.values.any { it.isNotEmpty() } && wave < 10)
        assertTrue(remaining.values.all { it.isEmpty() }, "Probes left after $wave waves")

        val worker = URLClassLoader(arrayOf(classes.toURI().toURL()), javaClass.classLoader).loadClass("tmt_runtime.__TmtKotlinWorker__")
        val method = worker.getDeclaredMethod("testNameFromUniqueId", String::class.java).apply { isAccessible = true }
        val instance = worker.getField("INSTANCE").get(null)
        testNameFromUniqueId = { method.invoke(instance, it) as String }
    }

    @Test
    fun `table has the expected factors and all required rows`() {
        val header = listOf("Operator", "Operands", "CallSite", "ReplayPath", "TraceValue", "Original", "GradleFailure", "TestId", "Phase")
        val seed = readTable("verification/pict/v039-oss-dogfood-fixes.seed.tsv")
        assertEquals(header, table.first())
        assertEquals(header, seed.first())
        assertTrue(seed.size > 1)
        assertEquals(emptyList<List<String>>(), seed.drop(1).filter { it !in table })
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `row behaves as specified`(row: Row) {
        verifyInstrumentation(row)
        verifyClassification(row)
        verifyFailureExcerpt(row.gradleFailure)
        verifyTestName(row.testId)
        verifyEta(row.phase)
    }

    private fun verifyInstrumentation(row: Row) {
        val candidates = discovered.getValue(row.index)
        if (row.operator == "contract") {
            assertEquals(emptyList<String>(), candidates.filter { it.expression.contains("callsInPlace") || it.expression.contains("contract") }.map { it.rule })
            assertTrue(candidates.any { it.rule == "arithmetic-operator" && it.probeSpec != null }, "Code after the contract is still probed")
            return
        }
        if (row.operator in setOf("custom_contract", "shadowed_contract", "parameter_contract", "property_contract", "lookalike_contract")) {
            assertTrue(candidates.any { it.rule == "statement-remove" && it.expression.startsWith("contract") }, "$candidates")
            if (row.operator == "lookalike_contract") return
            assertTrue(candidates.any { it.rule == "compound-assignment" }, "The lambda of a project's own contract function is mutated")
            return
        }
        val rule = when (row.operator) {
            "bitwise" -> "bitwise-operator"
            "range" -> "range-boundary"
            "rounding" -> "integer-rounding-order"
            "unary_neg" -> "unary-sign"
            "compound", "member_compound" -> "compound-assignment"
            "logical" -> "logical-operator"
            "elvis" -> "null-fallback"
            "condition" -> "condition-negation"
            else -> "return-value"
        }
        val expectProbe = when (row.operator) {
            "bitwise" -> row.operands != "boolean"
            "range" -> row.operands == "int"
            "rounding", "unary_neg" -> row.operands in setOf("int", "long")
            "compound", "member_compound" -> row.operands != "val_collection"
            "return_value" -> row.callSite in setOf("plain", "noinline_param")
            "logical", "elvis" -> true
            else -> row.callSite !in setOf("inline_param", "suspend_call", "suspend_property")
        }
        val matching = candidates.filter { it.rule == rule && "row${row.index}" in it.enclosingScope.split('.') }
        assertTrue(matching.isNotEmpty(), "Mutant must stay available for source replay: $row")
        assertEquals(setOf(expectProbe), matching.map { it.probeSpec != null }.toSet(), "$row: $matching")
        if (row.operator == "logical") {
            val inLambda = row.callSite !in setOf("inline_param", "suspend_call", "suspend_property")
            assertEquals(setOf(if (inLambda) ProbeKind.LOGICAL_AND else ProbeKind.SWITCH), matching.map { it.probeSpec!!.kind }.toSet(), "$row")
        }
    }

    private fun sourceFor(row: Row): String {
        val name = "row${row.index}"
        fun body(params: String, returnType: String, vararg lines: String) =
            "package fixture\nfun $name($params): $returnType {\n${lines.joinToString("\n")}\n}\n"
        val numeric = mapOf("int" to "Int", "long" to "Long", "boolean" to "Boolean", "char" to "Char", "double" to "Double", "decimal" to "java.math.BigDecimal")
        return when (row.operator) {
            "contract" ->
                "package fixture\nimport kotlin.contracts.*\n@OptIn(ExperimentalContracts::class)\n" +
                    "inline fun $name(x: Int, block: () -> Unit): Int {\n" +
                    "contract { callsInPlace(block, InvocationKind.EXACTLY_ONCE) }\nblock()\nreturn x + 1\n}\n"
            "shadowed_contract" ->
                "package fixture\nimport kotlin.contracts.*\nclass Pact${row.index} {\nvar total = 0\n" +
                    "fun contract(block: () -> Unit) = block()\n" +
                    "fun $name(x: Int): Int {\ncontract { total += x }\nreturn x + 1\n}\n}\n"
            "parameter_contract" ->
                "package fixture\nimport kotlin.contracts.*\n" +
                    "fun $name(x: Int, contract: (() -> Unit) -> Unit): Int {\ncontract { updates${row.index} += x }\nreturn x + 1\n}\n" +
                    "var updates${row.index} = 0\n"
            "property_contract" ->
                "package fixture\nimport kotlin.contracts.*\nclass Pact${row.index}(val contract: (() -> Unit) -> Unit) {\nvar total = 0\n" +
                    "fun $name(x: Int): Int {\ncontract { total += x }\nreturn x + 1\n}\n}\n"
            "lookalike_contract" ->
                "package fixture.custom\nfun $name(x: Int): Int {\ncontract { returns(x) }\nreturn x + 1\n}\n"
            "custom_contract" ->
                "package fixture.custom\nfun $name(x: Int): Int {\ncontract { updates += x }\nreturn x + 1\n}\n"
            "rounding" -> numeric.getValue(row.operands).let { body("a: $it, b: $it, c: $it", it, "val r = (a * b) / c", "return r") }
            "unary_neg" -> numeric.getValue(row.operands).let { body("a: $it", it, "val r = -a", "return r") }
            "bitwise" -> numeric.getValue(row.operands).let { body("a: $it, b: $it", it, "val r = (a and b) xor b", "return r") }
            "range" -> {
                val range = mapOf("int" to "0..9", "long" to "0L..9L", "char" to "'0'..'9'", "double" to "0.0..9.5").getValue(row.operands)
                body("x: ${numeric.getValue(row.operands)}", "Boolean", "val r = x in $range", "return r")
            }
            "compound" -> when (row.operands) {
                "val_collection" -> body("x: Int", "Int", "val t = mutableListOf<Int>()", "t += x", "return t.size")
                else -> {
                    val zero = mapOf("int" to "0", "long" to "0L", "double" to "0.0").getValue(row.operands)
                    body("x: Int", numeric.getValue(row.operands), "var t = $zero", "t += x", "t -= 1", "return t")
                }
            }
            "member_compound" -> {
                val total = mapOf("int" to "var total = 0", "long" to "var total: Long = 0L", "double" to "var total = 0.0", "val_collection" to "val total = mutableListOf<Int>()")
                val lines = if (row.operands == "val_collection") "total += x" else "total += x\ntotal -= 1"
                "package fixture\nclass Counter${row.index} {\n${total.getValue(row.operands)}\nfun $name(x: Int) {\n$lines\n}\n}\n"
            }
            else -> {
                val type = if (row.operands == "boolean") "Boolean" else if (row.operator == "elvis") "Int?" else "Int"
                val regular = "fun local$name(x: Int): $type = ${if (type == "Boolean") "x > 0" else "x"}\n"
                val (declaration, call) = when (row.callSite) {
                    "inline_param" -> "inline fun $name(flag: Boolean, p: (Int) -> $type)" to "p(1)"
                    "noinline_param" -> "inline fun $name(flag: Boolean, noinline p: (Int) -> $type)" to "p(1)"
                    "suspend_call" -> "suspend fun $name(flag: Boolean)" to when (type) {
                        "Boolean" -> "fetchBoolean(1)"
                        "Int?" -> "fetchInt(1)"
                        else -> "fetchInt(1)!!"
                    }
                    "suspend_property" -> "suspend fun $name(flag: Boolean)" to when (type) {
                        "Boolean" -> "coroutineContext == EmptyCoroutineContext"
                        "Int?" -> "(coroutineContext.hashCode() as Int?)"
                        else -> "coroutineContext.hashCode()"
                    }
                    "suspend_regular_call" -> "suspend fun $name(flag: Boolean)" to "local$name(1)"
                    else -> "fun $name(flag: Boolean)" to "local$name(1)"
                }
                val (returnType, lines) = when (row.operator) {
                    "logical" -> "Boolean" to "val r = flag && $call\nreturn r"
                    // Without the declared type, the probe could change the type of `r` when the type of the call is unknown.
                    "elvis" -> "Int" to "val r: Int = $call ?: 7\nreturn r"
                    "condition" -> "Int" to "val r = if ($call) 1 else 2\nreturn r"
                    else -> "Int" to "return $call"
                }
                "package fixture\nimport kotlin.coroutines.*\n$regular$declaration: $returnType {\n$lines\n}\n"
            }
        }
    }

    private fun verifyClassification(row: Row) {
        val engine = CampaignEngine()
        val options = CampaignOptions(rootDir = File("."))
        val base = discovered.values.first { it.isNotEmpty() }.first()
        val differs = row.traceValue != "agreed"
        val nan = row.traceValue == "nan"
        val lazyProbes = listOf(
            ProbeSpec(1, ProbeKind.CONDITION, mutantCode = "cond:true") to SiteObservation(1, 3, boolMask = if (differs) 3 else 2),
            ProbeSpec(1, ProbeKind.CONDITION, mutantCode = "cond:false") to SiteObservation(1, 3, boolMask = if (differs) 3 else 1),
            ProbeSpec(1, ProbeKind.ELVIS, mutantCode = "elvis:rhs") to SiteObservation(1, 3, diffMask = if (differs) 1L else 0L),
            ProbeSpec(1, ProbeKind.RETURN_VALUE, mutantCode = "ret:false", diffBitIndex = 1) to SiteObservation(1, 3, diffMask = if (differs) 2L else 1L),
        )
        for ((spec, rawObs) in lazyProbes) {
            // A NaN or an exception during the trace means that agreement was not proven.
            val obs = if (nan) rawObs.copy(boolMask = 0, diffMask = 0L, observedNaN = true) else rawObs
            val isPure = row.original == "pure"
            val cand = base.copy(probeSpec = spec.copy(sideEffectFree = isPure))
            for (infected in listOf(true, false)) {
                val status = if (row.replayPath == "worker") {
                    val result = WorkerReplayResult(1, 0, activated = true, infected = infected, flippedTests = emptyList())
                    engine.classifyWorkerReplay(cand, obs, DomainConstraint.Unconstrained, result, false, "", options).status
                } else {
                    val outcome = TestRunOutcome(0, false, false, setOf("t"), emptySet(), "", "", 1L)
                    val telemetry = ReplayTelemetry(hasTelemetry = true, activated = true, infected = infected, flippedTests = emptyList())
                    engine.classifyProbeReplay(cand, obs, DomainConstraint.Unconstrained, outcome, telemetry, setOf("t"), false, "", options).status
                }
                val expected = if (infected && (differs || !isPure)) FindingStatus.ASSERTION_GAP else FindingStatus.INPUT_GAP
                assertEquals(expected, status, "${row.replayPath} ${spec.mutantCode} infected=$infected ${row.traceValue} ${row.original}")
            }
        }
    }

    private fun verifyFailureExcerpt(kind: String) {
        val progress = (1..15).joinToString("\n") { "> Task :compile$it UP-TO-DATE" } + "\n> Task :test FAILED\n"
        val advice = """
            * Try:
            > Run with --stacktrace option to get the stack trace.
            > Run with --info or --debug option to get more log output.
            > Run with --scan to get full insights.
            > Get more help at https://help.gradle.org.
        """.trimIndent()
        fun failure(vararg cause: String) = "FAILURE: Build failed with an exception.\n\n* What went wrong:\n${cause.joinToString("\n")}\n\n$advice\n\nBUILD FAILED in 1s"
        val javaCause = "   > Cannot find a Java installation on your machine matching: {languageVersion=11}."
        val taskCause = "Cannot locate tasks that match ':app:jvmTest' as task 'jvmTest' not found in project ':app'."
        val (stdout, stderr, expected) = when (kind) {
            "config_error" -> Triple("", failure(taskCause), listOf(taskCause))
            "long_progress" -> Triple(progress, failure("Could not determine the dependencies of task ':compileKotlin'.", javaCause), listOf(javaCause.trim()))
            "compile_error" -> {
                val errors = (1..12).map { "e: file:///w/A.kt:$it:1 Unresolved reference" }
                Triple(progress + errors.joinToString("\n"), failure("Execution failed for task ':compileKotlin'.", "> Compilation error."), listOf("> Compilation error.", errors[0]))
            }
            "long_cause" -> {
                val error = "e: file:///w/A.kt:3:1 Unresolved reference: total"
                Triple("$progress> Task :compileKotlin FAILED\n$error", failure("Execution failed for ${"x".repeat(2_000)}"), listOf("Execution failed for xxx", "> Task :compileKotlin FAILED", error))
            }
            "test_failure" -> {
                val test = "demo.AppTest > adult() FAILED"
                Triple("$progress$test\n    java.lang.AssertionError: boom", failure("Execution failed for task ':test'."), listOf(test, "AssertionError: boom", "':test'"))
            }
            else -> Triple(
                progress,
                "FAILURE: Build completed with 2 failures.\n\n1: Task failed with an exception.\n-----------\n* What went wrong:\nFirst cause.\n\n$advice\n" +
                    "==============================================================================\n\n" +
                    "2: Task failed with an exception.\n-----------\n* What went wrong:\nSecond cause.\n\n$advice",
                listOf("First cause.", "Second cause."),
            )
        }
        val excerpt = CampaignEngine.formatConciseFailureExcerpt(stdout, stderr)
        for (line in expected) assertTrue(excerpt.contains(line), "$kind must keep '$line':\n$excerpt")
        for (noise in listOf("UP-TO-DATE", "Run with --", "Get more help", "* Try")) assertFalse(excerpt.contains(noise), "$kind:\n$excerpt")
        assertTrue(excerpt.lines().size <= 10 && excerpt.length <= 800, excerpt)
        assertEquals("> Task :test FAILED" in stdout, "> Task :test FAILED" in excerpt, excerpt)
    }

    private fun verifyTestName(kind: String) {
        val (uniqueId, expected) = when (kind) {
            "jupiter" -> "[engine:junit-jupiter]/[class:demo.AppTest]/[method:adult(int)]" to "demo.AppTest.adult"
            "kotest" -> "[engine:kotest]/[spec:demo.AppSpec]/[test:parses a port]" to "demo.AppSpec > parses a port"
            "kotest_nested" -> "[engine:kotest]/[spec:demo.AppSpec]/[test:port]/[test:rejects zero]" to "demo.AppSpec > port > rejects zero"
            "kotest_encoded" -> "[engine:kotest]/[spec:demo.AppSpec]/[test:a%2Fb %5B1%2B1%5D, 100%25\tok]" to "demo.AppSpec > a/b [1+1]; 100% ok"
            else -> "[engine:junit-vintage]/[runner:demo.OldTest]/[test:adult(demo.OldTest)]".let { it to it }
        }
        assertEquals(expected, testNameFromUniqueId(uniqueId))
    }

    private fun verifyEta(phase: String) {
        var now = 0L
        val buffer = ByteArrayOutputStream()
        val reporter = CliApp.ThrottledProgressReporter(PrintStream(buffer), minIntervalMs = 0L) { now }
        if (phase != "first") {
            now = 600_000L
            reporter.onProgress("Wave 1 [5/5]: baseline and probes took ten minutes")
        }
        if (phase == "marked" || phase == "late") {
            now += 60_000L // preparing the source replay snapshot
            reporter.onProgress("Source [0/11]: starting source replay")
        }
        now += 2_000L
        reporter.onProgress("Source [1/11]: a")
        now += 2_000L
        reporter.onProgress("Source [2/11]: b")
        val lines = buffer.toString().lines().filter { it.contains("Source [") && !it.contains("[0/") }
        assertTrue(lines[0].endsWith("(ETA ~20s)"), "$phase: $lines")
        assertTrue(lines[1].endsWith("(ETA ~18s)"), "$phase: $lines")
        if (phase == "late") {
            reporter.onProgress("Source [11/11]: last")
            reporter.onProgress("Source [10/11]: numbered before the last one, reported after it")
            reporter.flushFinal()
            assertTrue(buffer.toString().trimEnd().lines().last().contains("Source [11/11]: last"), "$buffer")
        }
    }

    private fun readTable(path: String): List<List<String>> = File(path).readLines().filter { it.isNotBlank() }.map { it.split('\t') }
}
