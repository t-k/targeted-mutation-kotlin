package tmt.kotlin.runner

import tmt.kotlin.model.SiteObservation
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

data class TestRunOutcome(
    val exitCode: Int,
    val timedOut: Boolean,
    val compilationFailed: Boolean,
    val executedTests: Set<String>,
    val failedTests: Set<String>,
    val stdout: String,
    val stderr: String,
    val durationMs: Long,
)

data class ReplayTelemetry(
    val activated: Boolean,
    val infected: Boolean,
    val flippedTests: List<String>,
)

/**
 * Executes Gradle test tasks (JVM `test`, Android `testDebugUnitTest`, KMP `jvmTest`, etc.)
 * inside an isolated snapshot, forwarding `TMT_KOTLIN_*` environment variables via a generated
 * Gradle init script without modifying target build scripts.
 */
class GradleTestRunner(
    private val snapshotDir: File,
    private val gradleExecutable: String,
    private val testTask: String,
    private val testFilter: String? = null,
    private val noDaemon: Boolean = false,
) {
    private val initScriptFile: File = File(snapshotDir, ".tmt-init.gradle").apply {
        writeText(INIT_SCRIPT_CONTENT)
    }

    fun runTests(
        env: Map<String, String> = emptyMap(),
        timeoutSeconds: Long = 120L,
        rerunTestOnly: Boolean = false,
    ): TestRunOutcome {
        // Clear previous JUnit XML reports so inventory reflects only this run
        clearTestResultXmlDirs()

        val cmd = buildList {
            add(gradleExecutable)
            add("--init-script")
            add(initScriptFile.absolutePath)
            add("--console=plain")
            if (noDaemon) add("--no-daemon")
            add(testTask)
            if (rerunTestOnly) {
                add("--rerun")
            }
            if (!testFilter.isNullOrBlank()) {
                add("--tests")
                add(testFilter)
            }
        }

        val result = ProcessRunner.run(
            command = cmd,
            workingDir = snapshotDir,
            env = env,
            timeoutSeconds = timeoutSeconds,
        )

        val (executed, failed) = parseJunitXmlReports()
        val combined = result.stdout + "\n" + result.stderr
        val compileFailed = result.exitCode != 0 && !result.timedOut && isCompilationFailure(combined, executed)

        return TestRunOutcome(
            exitCode = result.exitCode,
            timedOut = result.timedOut,
            compilationFailed = compileFailed,
            executedTests = executed,
            failedTests = failed,
            stdout = result.stdout,
            stderr = result.stderr,
            durationMs = result.durationMs,
        )
    }

    private fun clearTestResultXmlDirs() {
        snapshotDir.walkTopDown()
            .filter { it.isDirectory && it.name == "test-results" && it.parentFile?.name == "build" }
            .forEach { dir ->
                dir.walkTopDown()
                    .filter { it.isFile && it.name.startsWith("TEST-") && it.extension == "xml" }
                    .forEach { it.delete() }
            }
    }

    private fun parseJunitXmlReports(): Pair<Set<String>, Set<String>> {
        val executed = LinkedHashSet<String>()
        val failed = LinkedHashSet<String>()
        val dbf = DocumentBuilderFactory.newInstance().apply {
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        }
        val xmlFiles = snapshotDir.walkTopDown()
            .filter { it.isFile && it.name.startsWith("TEST-") && it.extension == "xml" && it.path.contains("test-results") }
            .toList()

        for (xml in xmlFiles) {
            runCatching {
                val doc = dbf.newDocumentBuilder().parse(xml)
                val cases = doc.getElementsByTagName("testcase")
                for (i in 0 until cases.length) {
                    val elem = cases.item(i) as? org.w3c.dom.Element ?: continue
                    val cls = elem.getAttribute("classname")
                    val name = elem.getAttribute("name")
                    val id = if (cls.isNotBlank()) "$cls.$name" else name
                    executed.add(id)
                    if (elem.getElementsByTagName("failure").length > 0 ||
                        elem.getElementsByTagName("error").length > 0
                    ) {
                        failed.add(id)
                    }
                }
            }
        }
        return executed to failed
    }

    private fun isCompilationFailure(output: String, executedTests: Set<String>): Boolean {
        if (executedTests.isNotEmpty()) return false
        return output.contains("Execution failed for task") &&
            (output.contains("compile", ignoreCase = true) ||
                output.contains("Compilation error") ||
                output.contains("Unresolved reference") ||
                output.contains("Type mismatch"))
    }

    companion object {
        fun parseObservations(obsFile: File): Map<Int, SiteObservation> {
            if (!obsFile.isFile) return emptyMap()
            val result = mutableMapOf<Int, SiteObservation>()
            for (line in obsFile.readLines()) {
                if (line.isBlank()) continue
                val parts = line.split('\t')
                if (parts.size < 13) continue
                val siteId = parts[0].toIntOrNull() ?: continue
                result[siteId] = SiteObservation(
                    siteId = siteId,
                    hitCount = parts[1].toLongOrNull() ?: 0L,
                    orderMask = parts[2].toIntOrNull() ?: 0,
                    boolMask = parts[3].toIntOrNull() ?: 0,
                    minNonNegativeDiff = parts[4].toLongOrNull(),
                    maxNegativeDiff = parts[5].toLongOrNull(),
                    minLhs = parts[6].toLongOrNull(),
                    maxLhs = parts[7].toLongOrNull(),
                    maxFloatLtRhs = parts[8].toDoubleOrNull(),
                    minFloatGtRhs = parts[9].toDoubleOrNull(),
                    observedEqualFloat = parts[10].toBoolean(),
                    observedNaN = parts[11].toBoolean(),
                    observedTests = parts[12].split(',').filter { it.isNotBlank() },
                )
            }
            return result
        }

        fun parseReplayTelemetry(replayFile: File): ReplayTelemetry {
            if (!replayFile.isFile) {
                return ReplayTelemetry(activated = false, infected = false, flippedTests = emptyList())
            }
            val map = replayFile.readLines()
                .filter { '=' in it }
                .associate {
                    val idx = it.indexOf('=')
                    it.substring(0, idx) to it.substring(idx + 1)
                }
            return ReplayTelemetry(
                activated = map["activated"]?.toBoolean() ?: false,
                infected = map["infected"]?.toBoolean() ?: false,
                flippedTests = map["flippedTests"].orEmpty().split(',').filter { it.isNotBlank() },
            )
        }

        private val INIT_SCRIPT_CONTENT = """
            allprojects {
                tasks.withType(org.gradle.api.tasks.testing.Test).configureEach {
                    outputs.upToDateWhen { false }
                    [
                        "TMT_KOTLIN_MODE",
                        "TMT_KOTLIN_ACTIVE_SITE",
                        "TMT_KOTLIN_MUTANT",
                        "TMT_KOTLIN_OBS_FILE",
                        "TMT_KOTLIN_REPLAY_FILE"
                    ].each { key ->
                        def val = System.getenv(key)
                        if (val != null) {
                            environment(key, val)
                        }
                    }
                }
            }
        """.trimIndent() + "\n"
    }
}
