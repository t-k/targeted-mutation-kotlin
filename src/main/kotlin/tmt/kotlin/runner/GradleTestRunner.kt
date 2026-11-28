package tmt.kotlin.runner

import tmt.kotlin.model.SiteObservation
import java.io.File
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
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
    val hasTelemetry: Boolean,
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

    /**
     * Compiles main + test classes and exports test classpath + compiled test class names
     * without launching Gradle's test JVM, allowing persistent in-process JUnit workers
     * to execute both baseline trace and all mutant replays in the same warmed JVM.
     */
    fun compileTestClassesAndExportMeta(
        classpathFile: File,
        testClassesFile: File,
        timeoutSeconds: Long = 300L,
    ): Boolean {
        val compileTask = if (testTask.endsWith(":test") || testTask == "test") {
            testTask.removeSuffix("test") + "tmtExportTestMeta"
        } else {
            return false
        }
        val cmd = buildList {
            add(gradleExecutable)
            add("--init-script")
            add(initScriptFile.absolutePath)
            add("--console=plain")
            add("--build-cache")
            if (noDaemon) add("--no-daemon")
            add(compileTask)
        }
        val result = ProcessRunner.run(
            command = cmd,
            workingDir = snapshotDir,
            env = mapOf(
                "TMT_KOTLIN_CLASSPATH_FILE" to classpathFile.absolutePath,
                "TMT_KOTLIN_TEST_CLASSES_FILE" to testClassesFile.absolutePath,
            ),
            timeoutSeconds = timeoutSeconds,
        )
        return result.exitCode == 0 && !result.timedOut && classpathFile.isFile && testClassesFile.isFile
    }

    fun runTests(
        env: Map<String, String> = emptyMap(),
        timeoutSeconds: Long = 120L,
        rerunTestOnly: Boolean = false,
    ): TestRunOutcome {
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
        val root = snapshotDir.toPath()
        if (!Files.exists(root)) return
        // Walk without following symlinks
        Files.walkFileTree(
            root,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (attrs.isSymbolicLink) return FileVisitResult.SKIP_SUBTREE
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (attrs.isSymbolicLink) return FileVisitResult.CONTINUE
                    val name = file.fileName?.toString().orEmpty()
                    if (name.startsWith("TEST-") && name.endsWith(".xml") &&
                        file.toString().replace('\\', '/').contains("/build/test-results/")
                    ) {
                        runCatching { Files.deleteIfExists(file) }
                    }
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }

    private fun parseJunitXmlReports(): Pair<Set<String>, Set<String>> {
        val executed = LinkedHashSet<String>()
        val failed = LinkedHashSet<String>()
        val dbf = DocumentBuilderFactory.newInstance().apply {
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        }
        val xmlFiles = mutableListOf<File>()
        val root = snapshotDir.toPath()
        if (Files.exists(root)) {
            Files.walkFileTree(
                root,
                object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (attrs.isSymbolicLink) return FileVisitResult.SKIP_SUBTREE
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (attrs.isSymbolicLink) return FileVisitResult.CONTINUE
                        val name = file.fileName?.toString().orEmpty()
                        if (name.startsWith("TEST-") && name.endsWith(".xml") &&
                            file.toString().replace('\\', '/').contains("/build/test-results/")
                        ) {
                            xmlFiles.add(file.toFile())
                        }
                        return FileVisitResult.CONTINUE
                    }
                },
            )
        }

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
        /**
         * Aggregates per-JVM observation TSV files from [obsDir] (handles `maxParallelForks`, `forkEvery`, etc.).
         */
        fun parseObservationsDir(obsDir: File): Map<Int, SiteObservation> {
            if (!obsDir.isDirectory) return emptyMap()
            val merged = mutableMapOf<Int, SiteObservation>()
            val files = obsDir.listFiles { f -> f.isFile && f.extension == "tsv" } ?: return emptyMap()
            for (file in files.sortedBy { it.name }) {
                for (line in file.readLines()) {
                    if (line.isBlank()) continue
                    val parts = line.split('\t')
                    if (parts.size < 13) continue
                    val siteId = parts[0].toIntOrNull() ?: continue
                    val incoming = SiteObservation(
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
                        diffMask = parts.getOrNull(13)?.toLongOrNull() ?: 0L,
                        observedTestClasses = parts.getOrNull(14).orEmpty().split(',').filter { it.isNotBlank() },
                    )
                    val prev = merged[siteId]
                    merged[siteId] = if (prev == null) incoming else mergeObservation(prev, incoming)
                }
            }
            return merged
        }

        private fun mergeObservation(a: SiteObservation, b: SiteObservation): SiteObservation {
            val dstMasks = longArrayOf(a.orderMask.toLong(), a.boolMask.toLong(), a.diffMask)
            val srcMasks = longArrayOf(b.orderMask.toLong(), b.boolMask.toLong(), b.diffMask)
            tmt.kotlin.nativeaccel.SimdAccelerator.orMasks(dstMasks, srcMasks)
            return SiteObservation(
                siteId = a.siteId,
                hitCount = a.hitCount + b.hitCount,
                orderMask = dstMasks[0].toInt(),
                boolMask = dstMasks[1].toInt(),
                minNonNegativeDiff = minNullable(a.minNonNegativeDiff, b.minNonNegativeDiff),
                maxNegativeDiff = maxNullable(a.maxNegativeDiff, b.maxNegativeDiff),
                minLhs = minNullable(a.minLhs, b.minLhs),
                maxLhs = maxNullable(a.maxLhs, b.maxLhs),
                maxFloatLtRhs = maxDoubleNullable(a.maxFloatLtRhs, b.maxFloatLtRhs),
                minFloatGtRhs = minDoubleNullable(a.minFloatGtRhs, b.minFloatGtRhs),
                observedEqualFloat = a.observedEqualFloat || b.observedEqualFloat,
                observedNaN = a.observedNaN || b.observedNaN,
                observedTests = (a.observedTests + b.observedTests).distinct().take(32),
                diffMask = dstMasks[2],
                observedTestClasses = (a.observedTestClasses + b.observedTestClasses).distinct().take(64),
            )
        }

        private fun minNullable(x: Long?, y: Long?): Long? = when {
            x == null -> y
            y == null -> x
            else -> minOf(x, y)
        }

        private fun maxNullable(x: Long?, y: Long?): Long? = when {
            x == null -> y
            y == null -> x
            else -> maxOf(x, y)
        }

        private fun minDoubleNullable(x: Double?, y: Double?): Double? = when {
            x == null -> y
            y == null -> x
            else -> minOf(x, y)
        }

        private fun maxDoubleNullable(x: Double?, y: Double?): Double? = when {
            x == null -> y
            y == null -> x
            else -> maxOf(x, y)
        }

        /**
         * Aggregates per-JVM replay telemetry files from [replayDir].
         */
        fun parseReplayTelemetryDir(replayDir: File): ReplayTelemetry {
            if (!replayDir.isDirectory) {
                return ReplayTelemetry(hasTelemetry = false, activated = false, infected = false, flippedTests = emptyList())
            }
            val files = replayDir.listFiles { f -> f.isFile && f.extension == "txt" } ?: emptyArray()
            if (files.isEmpty()) {
                return ReplayTelemetry(hasTelemetry = false, activated = false, infected = false, flippedTests = emptyList())
            }
            var activated = false
            var infected = false
            val flipped = LinkedHashSet<String>()
            for (file in files.sortedBy { it.name }) {
                val map = file.readLines()
                    .filter { '=' in it }
                    .associate {
                        val idx = it.indexOf('=')
                        it.substring(0, idx) to it.substring(idx + 1)
                    }
                if (map["activated"]?.toBoolean() == true) activated = true
                if (map["infected"]?.toBoolean() == true) infected = true
                map["flippedTests"].orEmpty().split(',').filter { it.isNotBlank() }.forEach { flipped.add(it) }
            }
            return ReplayTelemetry(
                hasTelemetry = true,
                activated = activated,
                infected = infected,
                flippedTests = flipped.toList(),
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
                        "TMT_KOTLIN_OBS_DIR",
                        "TMT_KOTLIN_REPLAY_DIR"
                    ].each { key ->
                        def val = System.getenv(key)
                        if (val != null) {
                            environment(key, val)
                        }
                    }
                    doFirst {
                        def cpOut = System.getenv("TMT_KOTLIN_CLASSPATH_FILE")
                        if (cpOut != null && !cpOut.isEmpty()) {
                            def f = new File(cpOut)
                            f.parentFile?.mkdirs()
                            f.text = classpath.asPath
                        }
                    }
                }
                afterEvaluate {
                    def testTaskObj = tasks.findByName("test")
                    def testClassesTask = tasks.findByName("testClasses")
                    if (testTaskObj instanceof org.gradle.api.tasks.testing.Test && testClassesTask != null && tasks.findByName("tmtExportTestMeta") == null) {
                        tasks.register("tmtExportTestMeta") {
                            dependsOn(testClassesTask)
                            doLast {
                                def cpOut = System.getenv("TMT_KOTLIN_CLASSPATH_FILE")
                                if (cpOut != null && !cpOut.isEmpty()) {
                                    def f = new File(cpOut)
                                    f.parentFile?.mkdirs()
                                    f.text = testTaskObj.classpath.asPath
                                }
                                def clsOut = System.getenv("TMT_KOTLIN_TEST_CLASSES_FILE")
                                if (clsOut != null && !clsOut.isEmpty()) {
                                    def classes = new LinkedHashSet<String>()
                                    testTaskObj.testClassesDirs.files.each { rootDir ->
                                        if (rootDir.exists()) {
                                            rootDir.eachFileRecurse { file ->
                                                if (file.isFile() && file.name.endsWith(".class") && !file.name.contains('${'$'}')) {
                                                    def rel = rootDir.toPath().relativize(file.toPath()).toString()
                                                    def fqcn = rel.replace(File.separator, ".").replace("/", ".").replace(".class", "")
                                                    classes.add(fqcn)
                                                }
                                            }
                                        }
                                    }
                                    def f = new File(clsOut)
                                    f.parentFile?.mkdirs()
                                    f.text = classes.join("\n")
                                }
                            }
                        }
                    }
                }
            }
        """.trimIndent() + "\n"
    }
}
