package tmt.kotlin.ast

import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.campaign.ProbeCompileErrors
import tmt.kotlin.model.MutationCandidate
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.model.ProbeKind
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.net.URLClassLoader

/** `7` in `f(7)` is a `Long`, `Short`, or `Int` depending on `f`, which the PSI alone does not tell. */
class IntegerLiteralArgumentProbeTest {
    private val source = """
        package fixture
        fun long(min: Long, max: Long = 100): String = "${'$'}min..${'$'}max"
        fun nullable(x: Long?): String = "L${'$'}x"
        fun short(x: Short): String = "S${'$'}x"
        fun byte(x: Byte): String = "B${'$'}x"
        fun int(x: Int): String = "I${'$'}x"
        fun over(x: Any): String = "any:${'$'}{x::class.simpleName}:${'$'}x"
        fun over(x: Long): String = "long:${'$'}x"
        fun wide(x: Int): String = "int:${'$'}x"
        fun wide(x: Long): String = "long:${'$'}x"
        fun <T> generic(x: T): String = "${'$'}x"
        fun many(vararg xs: Long): String = xs.joinToString()
        class Box(val x: Long)
        object Main {
            @JvmStatic fun run(): String = listOf(
                long(1), long(min = 2), long(min = (3), max = 30), nullable(4), short(5), byte(127), int(6), over(7),
                generic<Long>(8), many(9, 10), Box(11).x, maxOf(12L, 13), listOf<Long>(14).first(), int(2147483647), int(0x10), long(1_000),
                short(32767), wide(2147483647), wide(2147483648),
            ).joinToString(" ")
        }
    """.trimIndent()

    private val candidates: List<MutationCandidate> =
        MutationCatalog.discover("App.kt", source, MutationProfile.FULL, includeRules = setOf("integer-literal")).first

    /** Mutants across a type limit have no probe, but a `tmt:ignore` comment must select them like all others. */
    @Test
    fun `mutants without a probe keep their tag for ignore comments`() {
        for ((literal, tag) in listOf("127" to "plus1", "32767" to "plus1", "2147483647" to "plus1", "2147483648" to "minus1", "7" to "plus1")) {
            val line = "val x = f($literal) // tmt:ignore[integer-literal:$tag] checked by the compiler\n"
            val found = MutationCatalog.discover("App.kt", line, MutationProfile.FULL, includeRules = setOf("integer-literal")).first
            assertEquals(setOf("lit:minus1", "lit:plus1"), found.map { it.mutantTag }.toSet(), line)
            assertEquals(listOf("lit:$tag"), found.filter { it.inlineSuppression != null }.map { it.mutantTag }, line)
            assertEquals(literal == "7", found.single { it.mutantTag == "lit:$tag" }.probeSpec != null, line)
        }
    }

    @Test
    fun `probed arguments keep the type and overload of the plain literal`(@TempDir tmp: File) {
        val instrumented = ProbeInstrumenter.instrument(source, candidates)
        val arguments = candidates.filter { it.probeSpec?.kind == ProbeKind.LITERAL_ARGUMENT }
        assertTrue(arguments.isNotEmpty() && arguments.all { it.probeSpec!!.siteId in instrumented.siteIds })

        // Every shared probe must behave like the source mutant it stands for. One package per variant needs one compilation.
        val compared = arguments.filter { it.expression in setOf("2", "(3)", "3", "4", "5", "7", "9", "13", "0x10", "100", "127", "32767", "2147483647", "2147483648") }
        val texts = mapOf("plain" to source, "probed" to instrumented.text) + compared.mapIndexed { i, candidate ->
            "mutant$i" to source.replaceRange(candidate.span.startOffset, candidate.span.endOffset, candidate.replacementText)
        }
        val files = texts.map { (name, text) -> "$name.kt" to text.replaceFirst("package fixture", "package fixture.$name") }.toMap()
        val (exit, output) = compile(tmp, files)
        assertEquals(ExitCode.OK, exit, output)

        URLClassLoader(arrayOf(tmp.resolve("classes").toURI().toURL()), javaClass.classLoader).use { loader ->
            val runtime = loader.loadClass("tmt_runtime.__TmtKotlinRuntime__")
            fun run(name: String) = loader.loadClass("fixture.$name.Main").getMethod("run").invoke(null) as String
            val expected = run("plain")
            assertEquals("1..100 2..100 3..30 L4 S5 B127 I6 long:7 8 9, 10 11 13 14 I2147483647 I16 1000..100 S32767 int:2147483647 long:2147483648", expected)
            assertEquals(expected, run("probed"))
            assertTrue(compared.size > 10)
            compared.forEachIndexed { i, candidate ->
                val spec = candidate.probeSpec!!
                runtime.getMethod("configureInProcessReplay", Int::class.java, String::class.java)
                    .invoke(runtime.getField("INSTANCE").get(null), spec.siteId, spec.mutantCode)
                val probed = run("probed")
                assertEquals(run("mutant$i"), probed, "$candidate")
                assertNotEquals(expected, probed, "$candidate")
            }
        }
    }

    @Test
    fun `mutants that change the types a literal fits have no probe`() {
        fun sourceOnly(literal: String): Set<String> =
            MutationCatalog.discover("App.kt", "fun f() = g($literal)\nfun h(): Any { val x = $literal; return x }\n", MutationProfile.FULL, includeRules = setOf("integer-literal"))
                .first.also { assertEquals(4, it.size, literal) }
                .groupBy { it.mutation }.filterValues { group -> group.all { it.probeSpec == null } }.keys
                .also { mutations -> assertTrue(mutations.size <= 1, "$literal: $mutations") }

        for (max in listOf(Byte.MAX_VALUE.toLong(), Short.MAX_VALUE.toLong(), Int.MAX_VALUE.toLong())) {
            assertEquals(setOf("${max + 1}"), sourceOnly("$max"))
            assertEquals(setOf("$max"), sourceOnly("${max + 1}"))
            assertEquals(emptySet<String>(), sourceOnly("${max - 1}"))
            assertEquals(emptySet<String>(), sourceOnly("${max + 2}"))
            assertEquals(emptySet<String>(), sourceOnly("${max}L"), "The suffix fixes the type")
        }
        assertEquals(setOf("128"), sourceOnly("0x7F"))
        assertEquals(setOf("2147483648"), sourceOnly("2_147_483_647"))
        assertEquals(emptySet<String>(), sourceOnly("0"), "-1 fits every signed type")
    }

    @Test
    fun `source mutants beyond a type limit do not compile or call another overload`(@TempDir tmp: File) {
        fun mutate(call: String): String {
            val start = source.indexOf(call).also { assertTrue(it >= 0, call) }
            val candidate = candidates.single {
                it.span.startOffset in start until start + call.length && it.mutation == "${it.expression.toLong() + 1}"
            }
            assertEquals(null, candidate.probeSpec, call)
            return source.replaceRange(candidate.span.startOffset, candidate.span.endOffset, candidate.replacementText)
        }
        for (call in listOf("byte(127)", "short(32767)", "int(2147483647)")) {
            val (exit, output) = compile(tmp.resolve(call.substringBefore('(')), mapOf("App.kt" to mutate(call)))
            assertEquals(ExitCode.COMPILATION_ERROR, exit, "$call: $output")
        }
        val (exit, output) = compile(tmp.resolve("wide"), mapOf("App.kt" to mutate("wide(2147483647)")))
        assertEquals(ExitCode.OK, exit, output)
        URLClassLoader(arrayOf(tmp.resolve("wide/classes").toURI().toURL()), javaClass.classLoader).use { loader ->
            val result = loader.loadClass("fixture.Main").getMethod("run").invoke(null) as String
            assertTrue(result.endsWith("S32767 long:2147483648 long:2147483648"), result)
        }
    }

    @Test
    fun `an argument literal beyond the Int range stays a Long probe`() {
        val long = MutationCatalog.discover("App.kt", "fun g(x: Long) = x\nfun f() = g(3000000000)\nfun h() = g(5L)\n", MutationProfile.FULL, includeRules = setOf("integer-literal")).first
        assertEquals(setOf(ProbeKind.LITERAL_LONG), long.map { it.probeSpec!!.kind }.toSet())
    }

    @Test
    fun `a compile error is traced to the probe that contains it`(@TempDir tmp: File) {
        val text = "package fixture\nfun ok(): Int { val a = 5; return a }\nfun bad(): Long { val z: Long = 7; return z }\nfun fine(): Int { val b = 6; return b }\n"
        val mutants = MutationCatalog.discover("src/App.kt", text, MutationProfile.FULL, includeRules = setOf("integer-literal")).first
        val instrumented = ProbeInstrumenter.instrument(text, mutants)
        val (exit, output) = compile(tmp, mapOf("App.kt" to instrumented.text))
        assertEquals(ExitCode.COMPILATION_ERROR, exit, output)
        val expected = mutants.filter { it.expression == "7" }.map { it.probeSpec!!.siteId }.toSet()
        // Gradle prints the same positions as `e: file:///path/App.kt:3:33 message`.
        val gradleOutput = output.replace(Regex("""(?m)^(.+\.kt:\d+:\d+): error: """), "e: file://$1 ")
        assertEquals(expected, ProbeCompileErrors.sitesWithErrors(gradleOutput, mapOf("src/App.kt" to instrumented)), gradleOutput)
    }

    private fun compile(dir: File, texts: Map<String, String>): Pair<ExitCode, String> {
        val sources = (texts + ("Runtime.kt" to ProbeInstrumenter.generateRuntimeSource(includeWorker = false))).map { (name, text) ->
            dir.resolve("src/$name").apply { parentFile.mkdirs() }.apply { writeText(text) }.path
        }
        val buffer = ByteArrayOutputStream()
        val args = listOf(
            "-no-stdlib", "-no-reflect", "-nowarn", "-classpath", System.getProperty("java.class.path"), "-d", dir.resolve("classes").path,
        ) + sources
        return PrintStream(buffer).use { K2JVMCompiler().exec(it, *args.toTypedArray()) } to buffer.toString()
    }
}
