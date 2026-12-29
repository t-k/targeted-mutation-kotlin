package tmt.kotlin.ast

import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import tmt.kotlin.model.MutationCandidate
import tmt.kotlin.model.SiteObservation
import tmt.kotlin.runner.GradleTestRunner
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.net.URLClassLoader

/** Compiles and runs generated Kotlin inside the test JVM, which is far faster than a Gradle build. */
internal object InProcessKotlin {
    fun compile(dir: File, texts: Map<String, String>): Pair<ExitCode, String> {
        val sources = (texts + ("Runtime.kt" to ProbeInstrumenter.generateRuntimeSource(includeWorker = false))).map { (name, text) ->
            dir.resolve("src/$name").apply { parentFile.mkdirs() }.apply { writeText(text) }.path
        }
        val buffer = ByteArrayOutputStream()
        val args = listOf(
            "-no-stdlib", "-no-reflect", "-nowarn", "-classpath", System.getProperty("java.class.path"), "-d", dir.resolve("classes").path,
        ) + sources
        return PrintStream(buffer).use { K2JVMCompiler().exec(it, *args.toTypedArray()) } to buffer.toString()
    }

    fun mutate(source: String, candidate: MutationCandidate): String =
        source.replaceRange(candidate.span.startOffset, candidate.span.endOffset, candidate.replacementText)

    /** The compiler prints `App.kt:3:33: error: message`, Gradle `e: file:///path/App.kt:3:33 message`. */
    fun asGradleOutput(output: String): String = output.replace(Regex("""(?m)^(.+\.kt:\d+:\d+): error: """), "e: file://$1 ")

    /** Runs `Main.run()` of compiled variants, each in its package `fixture.<variant>`. */
    class Runner(dir: File) : AutoCloseable {
        private val observations = dir.resolve("observations")
        private val loader = URLClassLoader(arrayOf(dir.resolve("classes").toURI().toURL()), javaClass.classLoader)
        private val runtime = loader.loadClass("tmt_runtime.__TmtKotlinRuntime__")
        private val instance: Any = runtime.getField("INSTANCE").get(null)

        /** All calls of the fixture, or only the one at [index]. */
        fun run(variant: String, index: Int? = null): String {
            val main = loader.loadClass("fixture.$variant.Main")
            return (if (index == null) main.getMethod("run").invoke(null) else main.getMethod("runOnly", Int::class.java).invoke(null, index)) as String
        }

        fun replay(siteId: Int, mutantCode: String, variant: String, index: Int? = null): String {
            runtime.getMethod("configureInProcessReplay", Int::class.java, String::class.java).invoke(instance, siteId, mutantCode)
            return run(variant, index)
        }

        /** Runs like the baseline of a campaign, which records observations. */
        fun trace(variant: String, index: Int? = null): String {
            runtime.getMethod("configureInProcessTrace").invoke(instance)
            return run(variant, index)
        }

        fun isInfected(): Boolean = (runtime.getMethod("snapshotReplayState").invoke(instance) as Triple<*, *, *>).second == true

        fun flippedTests(): List<String> =
            ((runtime.getMethod("snapshotReplayState").invoke(instance) as Triple<*, *, *>).third as List<*>).map { it as String }

        fun isActivated(): Boolean = (runtime.getMethod("snapshotReplayState").invoke(instance) as Triple<*, *, *>).first == true

        fun observe(variant: String, index: Int? = null): Map<Int, SiteObservation> {
            trace(variant, index)
            observations.resolve("trace.tsv").apply { parentFile.mkdirs() }.writeText(runtime.getMethod("exportObservationsTsv").invoke(instance) as String)
            return GradleTestRunner.parseObservationsDirWithIntegrity(observations).first
        }

        override fun close() = loader.close()
    }
}
