package tmt.kotlin.runner

import tmt.kotlin.model.SiteObservation
import java.io.File
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64
import javax.xml.parsers.DocumentBuilderFactory

data class WorkerEnvMetadata(
    val workingDir: File,
    val javaExecutable: String,
    val jvmArgs: List<String>,
    val envOverrides: Map<String, String>,
    val removedEnvKeys: Set<String>,
    val testFramework: String = "auto",
)

data class TaskWorkerMeta(
    val taskPath: String,
    val classpath: String,
    val testClasses: List<String>,
    val workerEnv: WorkerEnvMetadata,
)

/** Result of exporting the test classpath and classes that a persistent worker needs. */
sealed interface TestMetaExport {
    data class ReadyMulti(val tasks: List<TaskWorkerMeta>) : TestMetaExport
    data class CompilationFailed(val stdout: String, val stderr: String) : TestMetaExport
    data class Ready(val workerEnv: WorkerEnvMetadata) : TestMetaExport

    /** Only Gradle can run the baseline and replays; [reason] is shown to the user. */
    data class Unavailable(val reason: String) : TestMetaExport
}

internal const val SIGKILL_EXIT_CODE = 137

data class TestRunOutcome(
    val exitCode: Int,
    val timedOut: Boolean,
    val compilationFailed: Boolean,
    val executedTests: Set<String>,
    val failedTests: Set<String>,
    val stdout: String,
    val stderr: String,
    val durationMs: Long,
    val skippedTests: Set<String> = emptySet(),
    val forcedKill: Boolean = false,
    val infraFailure: Boolean = false,
    val timedOutInBuild: Boolean = false,
    val executedTestClasses: Set<String> = emptySet(),
    val reportError: String? = null,
) {
    // Gradle's ignoreFailures can produce a successful process with failing JUnit XML.
    val failed: Boolean get() = exitCode != 0 || failedTests.isNotEmpty() || infraFailure
}

data class ReplayTelemetry(
    val hasTelemetry: Boolean,
    val activated: Boolean,
    val infected: Boolean,
    val flippedTests: List<String>,
    val limitExceeded: Boolean = false,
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
    private val killGraceSeconds: Long = 5L,
    private val jvmArgs: List<String> = emptyList(),
) {
    internal fun matchesInventory(actual: Set<String>, expected: Set<String>): Boolean =
        matchesInventory(actual, expected, testTask)

    private val initScriptFile: File = File(snapshotDir, ".tmt-init.gradle").apply {
        writeText(INIT_SCRIPT_CONTENT)
    }

    internal fun <T> withJvmArgsEnv(block: (Map<String, String>) -> T): T {
        if (jvmArgs.isEmpty()) {
            // Explicitly clear inherited env var so an ambient TMT_KOTLIN_JVM_ARGS_FILE cannot leak into Gradle
            return block(mapOf("TMT_KOTLIN_JVM_ARGS_FILE" to ""))
        }
        val tmpFile = File(snapshotDir, ".tmt-jvm-args-${ProcessHandle.current().pid()}-${System.nanoTime()}.txt")
        return try {
            tmpFile.writeText(jvmArgs.joinToString("\n") + "\n")
            block(mapOf("TMT_KOTLIN_JVM_ARGS_FILE" to tmpFile.absolutePath))
        } finally {
            runCatching { Files.deleteIfExists(tmpFile.toPath()) }
        }
    }

    /**
     * Compiles main + test classes and exports test classpath + compiled test class names
     * for JVM (`test`), Android unit tests (`testDebugUnitTest`), or KMP (`jvmTest`)
     * without launching Gradle's test JVM.
     */
    fun compileTestClassesAndExportMeta(
        classpathFile: File,
        testClassesFile: File,
        timeoutSeconds: Long = 300L,
    ): Boolean = compileTestClassesAndExportMetaDetailed(classpathFile, testClassesFile, timeoutSeconds) is TestMetaExport.Ready

    /**
     * Compiles main + test classes and exports test classpath, compiled test class names,
     * and the effective Gradle `Test` execution environment (workingDir, executable, allJvmArgs,
     * environment diff). Each task writes to a separate directory inside a private temporary
     * directory that is removed after parsing, including on failure.
     */
    fun compileTestClassesAndExportMetaDetailed(
        classpathFile: File,
        testClassesFile: File,
        timeoutSeconds: Long = 300L,
    ): TestMetaExport {
        val lastColon = testTask.lastIndexOf(':')
        val modulePrefix = if (lastColon >= 0) testTask.substring(0, lastColon + 1) else ""
        val bareTaskName = if (lastColon >= 0) testTask.substring(lastColon + 1) else testTask
        Files.deleteIfExists(testClassesFile.toPath())
        Files.deleteIfExists(classpathFile.toPath())
        val exportedModulesFile = File(snapshotDir, ".tmt-exported-modules.txt")
        Files.deleteIfExists(exportedModulesFile.toPath())
        val workerEnvPath: Path = try {
            val perms = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
            Files.createTempFile("tmt-worker-env-", ".tsv", perms)
        } catch (_: UnsupportedOperationException) {
            Files.createTempFile("tmt-worker-env-", ".tsv")
        }
        val workerEnvFile = workerEnvPath.toFile()
        val metaDir = try {
            val permissions = java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")
            Files.createTempDirectory("tmt-tasks-", java.nio.file.attribute.PosixFilePermissions.asFileAttribute(permissions))
        } catch (_: UnsupportedOperationException) {
            Files.createTempDirectory("tmt-tasks-")
        }.toFile()
        try {
            val exportTask = "${modulePrefix}tmtExportTestMeta"
            val cmd = buildList {
                add(gradleExecutable)
                add("--init-script")
                add(initScriptFile.absolutePath)
                add("--console=plain")
                add(NO_CONFIGURATION_CACHE_FLAG)
                add("--build-cache")
                if (noDaemon) add("--no-daemon")
                add(exportTask)
            }
            val result = ProcessRunner.run(
                command = cmd,
                workingDir = snapshotDir,
                env = mapOf(
                    "TMT_KOTLIN_TARGET_TASK" to bareTaskName,
                    "TMT_KOTLIN_MULTI_META_DIR" to metaDir.path,
                    "TMT_KOTLIN_CLASSPATH_FILE" to classpathFile.absolutePath,
                    "TMT_KOTLIN_TEST_CLASSES_FILE" to testClassesFile.absolutePath,
                    "TMT_KOTLIN_WORKER_ENV_FILE" to workerEnvFile.absolutePath,
                    "TMT_KOTLIN_EXPORTED_MODULES_FILE" to exportedModulesFile.absolutePath,
                    "TMT_KOTLIN_JVM_ARGS_FILE" to "",
                ),
                timeoutSeconds = timeoutSeconds,
                killGraceSeconds = killGraceSeconds,
            )
            val exportedModules = if (exportedModulesFile.isFile) {
                exportedModulesFile.readLines().filter { it.isNotBlank() }.distinct().sorted()
            } else {
                emptyList()
            }
            fun noClasses(task: String) = TestMetaExport.Unavailable(
                "no compiled test classes found for task '$task' (use --gradle-task :<test-module>:<testTask> if tests live in another module)"
            )
            if (result.exitCode == 0 && !result.timedOut && exportedModules.isNotEmpty()) {
                val tasks = exportedModules.map { module ->
                    val path = module.trimEnd(':') + ":" + bareTaskName
                    val dir = File(metaDir, Base64.getUrlEncoder().withoutPadding().encodeToString(path.toByteArray()))
                    val files = listOf("env", "classes", "cp").map { File(dir, it) }
                    if (!files.all { it.isFile }) return TestMetaExport.Unavailable(
                        if (exportedModules.size > 1) multipleTestModulesReason(exportedModules)
                        else "tmtExportTestMeta failed: unsupported test selection for $path"
                    )
                    val classes = testClassNamesFromRelativePaths(files[1].readLines())
                    if (classes.isEmpty()) return noClasses(path)
                    val metadata = parseWorkerEnvFile(files[0], snapshotDir)
                    if (metadata !is TestMetaExport.Ready) return metadata
                    TaskWorkerMeta(path, files[2].readText(), classes, metadata.workerEnv)
                }
                if (tasks.size > 1) return TestMetaExport.ReadyMulti(tasks)
                val task = tasks.single()
                classpathFile.writeText(task.classpath)
                testClassesFile.writeText(task.testClasses.joinToString("\n"))
                return TestMetaExport.Ready(task.workerEnv)
            }
            if (result.exitCode != 0 && result.exitCode != SIGKILL_EXIT_CODE && !result.timedOut &&
                isCompilationFailure(result.stdout + "\n" + result.stderr, emptySet())) {
                return TestMetaExport.CompilationFailed(result.stdout, result.stderr)
            }
            if (result.exitCode != 0 || result.timedOut || !classpathFile.isFile || !testClassesFile.isFile) {
                return TestMetaExport.Unavailable("tmtExportTestMeta failed: the test classpath could not be exported")
            }
            val classes = testClassNamesFromRelativePaths(testClassesFile.readLines())
            if (classes.isEmpty()) return noClasses(testTask)
            testClassesFile.writeText(classes.joinToString("\n"))
            return parseWorkerEnvFile(workerEnvFile, snapshotDir)
        } finally {
            metaDir.deleteRecursively()
            runCatching { Files.deleteIfExists(workerEnvPath) }
            runCatching { Files.deleteIfExists(exportedModulesFile.toPath()) }
        }
    }

    private fun multipleTestModulesReason(modules: List<String>): String {
        val omitted = modules.size - MAX_REPORTED_MODULES
        val names = modules.take(MAX_REPORTED_MODULES).joinToString(", ") + if (omitted > 0) ", +$omitted more" else ""
        return "multiple Gradle test modules exported ($names)"
    }

    internal fun parseWorkerEnvFile(file: File, fallbackDir: File): TestMetaExport {
        var framework = "auto"
        var workingDir = fallbackDir
        var javaExe = PersistentWorkerPool.defaultJavaExecutable()
        val jvmArgsList = mutableListOf<String>()
        val envOverrides = LinkedHashMap<String, String>()
        val removedEnvKeys = LinkedHashSet<String>()
        if (file.isFile) {
            val decoder = Base64.getUrlDecoder()
            for (line in file.readLines(Charsets.UTF_8)) {
                val parts = line.split('\t')
                if (parts.isEmpty()) continue
                when (parts[0]) {
                    "FRAMEWORK" -> framework = parts.getOrNull(1).orEmpty()
                    "WORKDIR" -> if (parts.size >= 2) {
                        val decoded = runCatching { String(decoder.decode(parts[1]), Charsets.UTF_8) }.getOrNull()
                        if (!decoded.isNullOrBlank()) {
                            val dir = File(decoded)
                            if (dir.isDirectory) workingDir = dir
                        }
                    }
                    "JAVA" -> if (parts.size >= 2) {
                        val decoded = runCatching { String(decoder.decode(parts[1]), Charsets.UTF_8) }.getOrNull()
                        if (!decoded.isNullOrBlank()) javaExe = decoded
                    }
                    "JVMARG" -> if (parts.size >= 2) {
                        val decoded = runCatching { String(decoder.decode(parts[1]), Charsets.UTF_8) }.getOrNull()
                        if (!decoded.isNullOrBlank()) jvmArgsList.add(decoded)
                    }
                    "ENV_SET" -> if (parts.size >= 3) {
                        val k = runCatching { String(decoder.decode(parts[1]), Charsets.UTF_8) }.getOrNull()
                        val v = runCatching { String(decoder.decode(parts[2]), Charsets.UTF_8) }.getOrNull()
                        if (!k.isNullOrEmpty() && v != null) envOverrides[k] = v
                    }
                    "ENV_DEL" -> if (parts.size >= 2) {
                        val k = runCatching { String(decoder.decode(parts[1]), Charsets.UTF_8) }.getOrNull()
                        if (!k.isNullOrEmpty()) removedEnvKeys.add(k)
                    }
                }
            }
        }
        if (framework !in setOf("auto", "junit4", "junit-platform")) {
            return TestMetaExport.Unavailable("unsupported Gradle test framework")
        }
        return TestMetaExport.Ready(WorkerEnvMetadata(
            testFramework = framework,
            workingDir = workingDir,
            javaExecutable = javaExe,
            jvmArgs = jvmArgsList,
            envOverrides = envOverrides,
            removedEnvKeys = removedEnvKeys,
        ))
    }

    /**
     * Builds the instrumented Android app APK + androidTest APK once for Android E2E mutation testing
     * and discovers applicationId, testApplicationId, runner, and APK file paths.
     */
    fun buildAndroidE2EApks(
        modulePath: String?,
        variant: String,
        explicitRunner: String? = null,
        timeoutSeconds: Long = 300L,
    ): AndroidE2EConfig {
        val capVar = variant.replaceFirstChar { it.uppercaseChar() }
        val prefix = ProjectDiscovery.gradleTaskPrefix(modulePath)
        val metaFile = File(snapshotDir, ".tmt-android-e2e-meta.txt")
        metaFile.delete()

        val cmd = buildList {
            add(gradleExecutable)
            add("--init-script")
            add(initScriptFile.absolutePath)
            add("--console=plain")
            add(NO_CONFIGURATION_CACHE_FLAG)
            add("--build-cache")
            if (noDaemon) add("--no-daemon")
            add("${prefix}assemble$capVar")
            add("${prefix}assemble${capVar}AndroidTest")
            add("${prefix}tmtExportAndroidE2EMeta")
        }
        val res = ProcessRunner.run(
            command = cmd,
            workingDir = snapshotDir,
            env = mapOf(
                "TMT_KOTLIN_ANDROID_META_FILE" to metaFile.absolutePath,
                "TMT_KOTLIN_ANDROID_VARIANT" to variant,
                "TMT_KOTLIN_JVM_ARGS_FILE" to "",
            ),
            timeoutSeconds = timeoutSeconds,
            killGraceSeconds = killGraceSeconds,
        )
        if (res.exitCode != 0 || res.timedOut) {
            val msg = if (res.timedOut) {
                "Android E2E APK build timed out after ${timeoutSeconds}s (increase with --build-timeout <SEC> or build_timeout in .tmt.toml).\n${res.stderr.take(1500)}"
            } else {
                "Failed to build Android E2E APKs (exit=${res.exitCode}):\n${res.stderr.take(1500)}"
            }
            throw AndroidE2EExecutionException(
                phase = "assemble",
                timedOut = res.timedOut,
                message = msg,
                buildOutput = res.stdout + "\n" + res.stderr,
            )
        }

        val meta = if (metaFile.isFile) {
            metaFile.readLines().filter { '=' in it }.associate {
                val i = it.indexOf('=')
                it.substring(0, i).trim() to it.substring(i + 1).trim()
            }
        } else emptyMap()

        val moduleDir = if (modulePath.isNullOrBlank()) snapshotDir else {
            File(snapshotDir, modulePath.removePrefix(":").replace(':', File.separatorChar))
        }
        val buildDir = meta["buildDir"]?.takeIf { it.isNotBlank() }?.let { File(it) } ?: File(moduleDir, "build")
        val apkRoot = File(buildDir, "outputs/apk")
        val resolvedFromMetadata = resolveAndroidArtifactsFromOutputMetadata(apkRoot, variant)

        val testApk = resolvedFromMetadata?.testApk
            ?: throw IllegalStateException(
                "androidTest APK for variant '$variant' not found in output-metadata.json under ${apkRoot.absolutePath}",
            )
        val appApk = resolvedFromMetadata.appApk

        val appId = resolvedFromMetadata.applicationId?.takeIf { it.isNotBlank() }
            ?: meta["applicationId"].orEmpty().ifBlank {
                throw IllegalStateException("Could not resolve Android applicationId for variant '$variant' from output-metadata.json or Gradle build")
            }
        val testAppId = resolvedFromMetadata.testApplicationId?.takeIf { it.isNotBlank() }
            ?: meta["testApplicationId"].orEmpty().ifBlank {
                throw IllegalStateException("Could not resolve Android testApplicationId for variant '$variant' from output-metadata.json or Gradle build")
            }
        val runner = explicitRunner?.takeIf { it.isNotBlank() }
            ?: meta["testInstrumentationRunner"].orEmpty().ifBlank { "androidx.test.runner.AndroidJUnitRunner" }

        return AndroidE2EConfig(
            applicationId = appId,
            testApplicationId = testAppId,
            testRunner = runner,
            appApk = appApk,
            testApk = testApk,
        )
    }

    internal data class ResolvedAndroidArtifacts(
        val applicationId: String?,
        val testApplicationId: String?,
        val appApk: File?,
        val testApk: File?,
    )

    internal fun resolveAndroidArtifactsFromOutputMetadata(
        apkRoot: File,
        variant: String,
    ): ResolvedAndroidArtifacts? {
        if (!apkRoot.isDirectory) return null
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val metaFiles = apkRoot.walkTopDown()
            .filter { it.isFile && it.name == "output-metadata.json" }
            .sortedBy { it.path }
            .toList()
        if (metaFiles.isEmpty()) return null

        var appId: String? = null
        var appApk: File? = null
        var testAppId: String? = null
        var testApk: File? = null
        val expectedTestVariant = "${variant}AndroidTest"

        fun selectSingleApk(dir: File, elements: kotlinx.serialization.json.JsonArray, label: String): File {
            if (elements.isEmpty()) {
                throw IllegalStateException("output-metadata.json for $label has no APK elements")
            }
            val parsed = elements.mapNotNull { el ->
                val obj = el as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
                val fileName = (obj["outputFile"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: return@mapNotNull null
                val filters = obj["filters"] as? kotlinx.serialization.json.JsonArray
                val isUniversal = filters == null || filters.isEmpty()
                File(dir, fileName) to isUniversal
            }
            if (parsed.size == 1) {
                val f = parsed[0].first
                require(f.isFile) { "APK listed in output-metadata.json does not exist: ${f.absolutePath}" }
                return f
            }
            val universals = parsed.filter { it.second }.map { it.first }
            if (universals.size == 1 && universals[0].isFile) {
                return universals[0]
            }
            throw IllegalStateException(
                "Ambiguous split APKs (${parsed.size} entries) for $label in ${dir.absolutePath}; universal APK required.",
            )
        }

        for (mf in metaFiles) {
            val rootObj = runCatching {
                json.parseToJsonElement(mf.readText()) as? kotlinx.serialization.json.JsonObject
            }.getOrNull() ?: continue
            val vName = (rootObj["variantName"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: continue
            val id = (rootObj["applicationId"] as? kotlinx.serialization.json.JsonPrimitive)?.content
            val elements = rootObj["elements"] as? kotlinx.serialization.json.JsonArray ?: continue
            if (vName == variant) {
                appId = id
                appApk = selectSingleApk(mf.parentFile, elements, "variant '$variant'")
            } else if (vName == expectedTestVariant) {
                testAppId = id
                testApk = selectSingleApk(mf.parentFile, elements, "androidTest variant '$expectedTestVariant'")
            }
        }
        if (appApk == null && testApk == null) return null
        return ResolvedAndroidArtifacts(
            applicationId = appId,
            testApplicationId = testAppId,
            appApk = appApk,
            testApk = testApk,
        )
    }

    fun runTests(
        env: Map<String, String> = emptyMap(),
        timeoutSeconds: Long = 120L,
        rerunTestOnly: Boolean = false,
        buildTimeoutSeconds: Long? = null,
    ): TestRunOutcome {
        clearTestResultXmlDirs()

        val cmd = buildList {
            add(gradleExecutable)
            add("--init-script")
            add(initScriptFile.absolutePath)
            add("--console=plain")
            add(NO_CONFIGURATION_CACHE_FLAG)
            if (noDaemon) add("--no-daemon")
            // A failing module must not prevent independent test tasks from producing their reports.
            add("--continue")
            add(testTask)
            if (rerunTestOnly) {
                add("--rerun")
            }
            if (!testFilter.isNullOrBlank()) {
                add("--tests")
                add(testFilter)
            }
        }

        val phaseMarkerFile = if (buildTimeoutSeconds != null) {
            File(snapshotDir, ".tmt-phase-${ProcessHandle.current().pid()}-${System.nanoTime()}.marker").apply {
                delete()
            }
        } else null

        val manifest = Files.createTempFile(snapshotDir.toPath(), ".tmt-reports-", ".tsv")
        val reportDirs = linkedMapOf<String, File>()
        val result = try {
            withJvmArgsEnv { jvmEnv ->
                val phaseEnv = if (phaseMarkerFile != null) {
                    mapOf("TMT_KOTLIN_TEST_PHASE_FILE" to phaseMarkerFile.absolutePath)
                } else {
                    mapOf("TMT_KOTLIN_TEST_PHASE_FILE" to "")
                }
                ProcessRunner.run(
                    command = cmd,
                    workingDir = snapshotDir,
                    env = jvmEnv + phaseEnv + env + ("TMT_KOTLIN_REPORT_MANIFEST" to manifest.toAbsolutePath().toString()),
                    timeoutSeconds = timeoutSeconds,
                    killGraceSeconds = killGraceSeconds,
                    phaseMarkerFile = phaseMarkerFile,
                    buildTimeoutSeconds = buildTimeoutSeconds,
                )
            }.also {
                Files.readAllLines(manifest).forEach { line ->
                    reportDirs[line.substringBefore('\t')] = File(line.substringAfter('\t')).canonicalFile
                }
            }
        } finally {
            Files.deleteIfExists(manifest)
            phaseMarkerFile?.let { runCatching { Files.deleteIfExists(it.toPath()) } }
        }

        val combined = result.stdout + "\n" + result.stderr
        val (executed, failed, skipped, executedClasses, xmlError) = parseJunitXmlReports(
            reportDirs, result.stdout, result.exitCode == 0,
        )
        // A timeout can cause our own KILL to appear in Gradle's final diagnostics.
        val executorKilled = result.timedOut && result.outputBeforeTermination?.let(TEST_EXECUTOR_SIGKILL_REGEX::containsMatchIn) == true
        val infraFailed = executorKilled || result.exitCode == SIGKILL_EXIT_CODE ||
            (result.exitCode != 0 && !result.timedOut && hasFatalInfraFailure(combined, failed))
        val compileFailed = result.exitCode != 0 && !result.timedOut && !infraFailed && isCompilationFailure(combined, executed)
        // A compile error or timeout can legitimately precede report creation.
        val reportError = when {
            executorKilled -> "Gradle Test Executor exited 137 before the Gradle timeout"
            result.timedOut || compileFailed || infraFailed -> null
            result.exitCode != 0 && xmlError != null -> "Gradle exited ${result.exitCode} without reliable test results. $xmlError"
            else -> xmlError
        }
        val timedOutInBuild = result.timedOut && result.timeoutPhase == ProcessPhase.BUILD

        return TestRunOutcome(
            exitCode = result.exitCode,
            timedOut = result.timedOut,
            compilationFailed = compileFailed,
            executedTests = executed,
            failedTests = failed,
            stdout = result.stdout,
            stderr = result.stderr,
            durationMs = result.durationMs,
            skippedTests = skipped,
            forcedKill = result.forcedKill,
            infraFailure = infraFailed || reportError != null,
            reportError = reportError,
            timedOutInBuild = timedOutInBuild,
            executedTestClasses = executedClasses,
        )
    }

    private fun reportRoot(): Path {
        val root = snapshotDir.toPath()
        if (!testTask.startsWith(":")) return root
        val parts = testTask.removePrefix(":").split(':')
        if (parts.any { !it.matches(Regex("[A-Za-z0-9_-]+")) }) return root
        var dir = root
        for (part in parts.dropLast(1) + listOf("build", "test-results", parts.last())) {
            dir = dir.resolve(part)
            if (!Files.isDirectory(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return root
        }
        return dir
    }

    private fun clearTestResultXmlDirs() {
        // A qualified task may depend on tests from a different project, known only after configuration.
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
                        Files.deleteIfExists(file)
                    }
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }

    private data class JunitXmlSummary(
        val executed: Set<String>,
        val failed: Set<String>,
        val skipped: Set<String>,
        val executedClasses: Set<String>,
        val error: String? = null,
    )

    // Wrappers that do not run the init script can still supply Gradle's plain task log.
    private fun loggedTestTasks(stdout: String, selected: Set<String>): Map<String, Boolean> {
        val tasks = mutableMapOf<String, Boolean>()
        for (line in stdout.lineSequence()) {
            if (!line.startsWith("> Task :")) continue
            val task = line.removePrefix("> Task ").trimEnd()
            val path = task.substringBefore(' ')
            val matches = when {
                selected.isNotEmpty() -> path in selected
                ':' in testTask -> path.removePrefix(":") == testTask.removePrefix(":")
                else -> path.substringAfterLast(':') == testTask
            }
            if (matches) tasks[path] = task == "$path NO-SOURCE"
        }
        return tasks
    }

    private fun validateSuiteCounts(suite: org.w3c.dom.Element) {
        val cases = suite.getElementsByTagName("testcase")
        var retries = 0
        var failures = 0
        var errors = 0
        var skipped = 0
        for (i in 0 until cases.length) {
            val test = cases.item(i) as org.w3c.dom.Element
            retries += test.getElementsByTagName("flakyFailure").length + test.getElementsByTagName("rerunFailure").length
            val failure = test.getElementsByTagName("failure").length > 0
            val error = test.getElementsByTagName("error").length > 0
            val skip = test.getElementsByTagName("skipped").length > 0
            require(listOf(failure, error, skip).count { it } <= 1) { "conflicting testcase outcomes" }
            if (failure) failures++
            if (error) errors++
            if (skip) skipped++
        }
        // Gradle can count attempts while emitting a single testcase for all runs.
        val tests = if (suite.hasAttribute("tests") || cases.length == 0) {
            requireNotNull(suite.getAttribute("tests").toIntOrNull()) { "test count mismatch" }.also {
                require(it in cases.length..(cases.length + retries)) { "test count mismatch" }
            }
        } else null
        if (suite.hasAttribute("failures")) {
            val declared = suite.getAttribute("failures").toIntOrNull()
            val attempts = tests?.minus(cases.length) ?: retries
            require(declared == failures || declared == failures + attempts) { "failure count mismatch" }
        }
        if (suite.hasAttribute("skipped")) {
            require(suite.getAttribute("skipped").toIntOrNull() == skipped) { "skipped count mismatch" }
        }
        if (suite.hasAttribute("errors")) {
            require(suite.getAttribute("errors").toIntOrNull() == errors) { "error count mismatch" }
        }
    }

    private fun parseJunitXmlReports(reportDirs: Map<String, File>, stdout: String, success: Boolean): JunitXmlSummary {
        val executed = LinkedHashSet<String>()
        val executedClasses = LinkedHashSet<String>()
        val failed = LinkedHashSet<String>()
        val skipped = LinkedHashSet<String>()
        val dbf = DocumentBuilderFactory.newInstance().apply {
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        }
        val xmlFiles = mutableListOf<File>()
        val root = if (reportDirs.isEmpty()) reportRoot() else snapshotDir.toPath()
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

        fun invalid(message: String) = JunitXmlSummary(emptySet(), emptySet(), emptySet(), emptySet(), message)
        val logged = loggedTestTasks(stdout, reportDirs.keys)
        val expected = reportDirs.ifEmpty {
            logged.keys.associateWith { path ->
                val module = path.substringBeforeLast(':').removePrefix(":").replace(':', '/')
                snapshotDir.resolve(module).resolve("build/test-results/${path.substringAfterLast(':')}").canonicalFile
            }
        }
        val present = xmlFiles.mapTo(mutableSetOf()) { it.parentFile.canonicalFile }
        for ((task, dir) in expected) {
            if (dir !in present && !(logged[task] == true && (success || present.isNotEmpty()))) {
                return invalid("Missing JUnit XML for '$task' in $dir.")
            }
        }
        if (xmlFiles.isEmpty() && expected.isEmpty()) {
            return invalid("Missing JUnit XML for '$testTask'. Check --gradle-task and ensure the task runs tests.")
        }
        for (xml in xmlFiles) {
            if (reportDirs.isNotEmpty() && xml.parentFile.canonicalFile !in reportDirs.values) continue
            try {
                val builder = dbf.newDocumentBuilder()
                builder.setErrorHandler(org.xml.sax.helpers.DefaultHandler())
                val suite = builder.parse(xml).documentElement
                require(suite.tagName == "testsuite" || suite.tagName == "testsuites") { "expected a test suite" }
                val cases = suite.getElementsByTagName("testcase")
                validateSuiteCounts(suite)
                val nested = suite.getElementsByTagName("testsuite")
                for (i in 0 until nested.length) validateSuiteCounts(nested.item(i) as org.w3c.dom.Element)
                for (i in 0 until cases.length) {
                    val elem = cases.item(i) as? org.w3c.dom.Element ?: continue
                    val cls = elem.getAttribute("classname")
                    val name = elem.getAttribute("name")
                    require(name.isNotBlank()) { "missing testcase name" }
                    val id = if (cls.isNotBlank()) "$cls.$name" else name
                    if (elem.getElementsByTagName("skipped").length > 0) {
                        skipped.add(id)
                        continue
                    }
                    executed.add(id)
                    if (cls.isNotBlank()) executedClasses.add(cls)
                    if (elem.getElementsByTagName("failure").length > 0 ||
                        elem.getElementsByTagName("error").length > 0
                    ) {
                        failed.add(id)
                    }
                }
            } catch (e: Exception) {
                return invalid("Invalid JUnit XML in ${xml.name}: ${e.message}")
            }
        }
        return JunitXmlSummary(executed, failed, skipped, executedClasses)
    }

    companion object {
        internal fun matchesInventory(actual: Set<String>, expected: Set<String>, testTask: String): Boolean {
            if (actual == expected) return true
            if (actual.size != expected.size) return false
            val task = testTask.substringAfterLast(':')
            if (!task.endsWith("Test") || task.length == 4) return false
            val suffix = "[${task.removeSuffix("Test")}]"
            var strippedAny = false
            val normalizedActual = actual.mapTo(mutableSetOf()) { id ->
                if (id !in expected && id.endsWith(suffix)) {
                    strippedAny = true
                    id.removeSuffix(suffix)
                } else {
                    id
                }
            }
            if (normalizedActual.size != actual.size) return false
            if (normalizedActual == expected) return true
            if (!strippedAny) return false
            // KGP KotlinJvmTest also replaces '$' with '.' in nested class names when appending [target].
            val normalizedExpected = expected.mapTo(mutableSetOf()) { id ->
                val dot = id.lastIndexOf('.')
                if (dot > 0) id.substring(0, dot).replace('$', '.') + id.substring(dot) else id
            }
            return normalizedExpected.size == expected.size && normalizedActual == normalizedExpected
        }

        /**
         * TMT drives Gradle through an init script whose tasks read live `Project`/`Test` state and per-run
         * `TMT_KOTLIN_*` environment variables, neither of which is compatible with the configuration cache.
         * Overrides `org.gradle.configuration-cache=true` in the target project's `gradle.properties`.
         */
        internal const val NO_CONFIGURATION_CACHE_FLAG = "--no-configuration-cache"

        private const val CLASS_FILE_SUFFIX = ".class"
        private const val SYNTHETIC_CLASS_MARKER = "$$"
        private val DESCRIPTOR_CLASS_NAMES = setOf("module-info", "package-info")

        /**
         * Converts a `.class` file path relative to its classes directory into a binary class name, or returns
         * `null` for descriptors and synthetic (`$$`) classes.
         *
         * Nested classes are kept because JUnit 4 and static JUnit 5 nested classes are only discovered when selected
         * explicitly. A name alone cannot tell an anonymous `$1` from a test class named `404`, or a companion object
         * from a test class named `Companion`, so the worker decides that on the loaded class. Only the trailing
         * extension is stripped, so package names such as `classpath` or `classes` survive.
         */
        internal fun testClassNameFromRelativePath(relativePath: String): String? {
            if (!relativePath.endsWith(CLASS_FILE_SUFFIX)) return null
            val binaryPath = relativePath.dropLast(CLASS_FILE_SUFFIX.length).replace('\\', '/')
            if (binaryPath.startsWith("META-INF/")) return null
            val simpleName = binaryPath.substringAfterLast('/')
            if (simpleName in DESCRIPTOR_CLASS_NAMES || SYNTHETIC_CLASS_MARKER in simpleName) return null
            return binaryPath.replace('/', '.')
        }

        internal fun testClassNamesFromRelativePaths(relativePaths: List<String>): List<String> =
            relativePaths.mapNotNull { testClassNameFromRelativePath(it) }.distinct()

        // Fatal infrastructure failures that invalidate the build regardless of any partial compiler output.
        private val FATAL_INFRA_FAILURE_SIGNATURES = listOf(
            "Daemon disappeared",
            "No space left on device",
            "Could not resolve all ",
            "Could not download",
            "Unable to make progress",
        )

        private val COMPILER_DIAGNOSTIC_SIGNATURES = listOf(
            "Compilation error. See log for more details",
            "Compilation error",
            "Compilation failed; see the compiler error output for details",
            "Compilation failed; see the compiler output below",
            "Unresolved reference",
            "Type mismatch",
            "Argument type mismatch",
            "Return type mismatch",
            "None of the following candidates is applicable",
            "Overload resolution ambiguity",
            "Val cannot be reassigned",
            "Cannot infer",
            "Not enough information to infer",
            "error: cannot find symbol",
            "error: incompatible types",
            "error: duplicate case label",
        )

        private val WORKER_DAEMON_CRASH_REGEX =
            Regex("""Process 'Gradle Worker Daemon[^']*' finished with non-zero exit value""")
        // Other executor exits (e.g. System.exit(1) in a mutant) are not necessarily infrastructure failures.
        private val TEST_EXECUTOR_SIGKILL_REGEX =
            Regex("""Process 'Gradle Test Executor \d+' finished with non-zero exit value 137\b""")
        private val FAILED_COMPILE_TASK_REGEX = Regex("""Execution failed for task '[^']*compile[^']*'""", RegexOption.IGNORE_CASE)
        private val KOTLINC_ERROR_LINE_REGEX = Regex("""(?m)^e:\s+(?:file://|\S+\.kts?:\d+)""")
        private val JAVAC_ERROR_LINE_REGEX = Regex("""(?m)^\S+\.java:\d+:\s+error:""")

        internal fun hasFatalInfraFailure(output: String, failedTests: Set<String> = emptySet()): Boolean =
            FATAL_INFRA_FAILURE_SIGNATURES.any { output.contains(it, ignoreCase = true) } ||
                WORKER_DAEMON_CRASH_REGEX.containsMatchIn(output) ||
                TEST_EXECUTOR_SIGKILL_REGEX.containsMatchIn(output) ||
                (output.contains("OutOfMemoryError", ignoreCase = true) &&
                    (failedTests.isEmpty() || "There were failing tests." !in output))

        /**
         * Distinguishes genuine non-viable mutant compilation errors (Kotlin and Java) from
         * infrastructure failures (e.g. Kotlin compiler daemon connection errors without fallback
         * compilation diagnostics, OOM, disk full, or worker crashes) during compile tasks.
         */
        internal fun isCompilationFailure(output: String, executedTests: Set<String>): Boolean {
            if (executedTests.isNotEmpty()) return false
            if (!FAILED_COMPILE_TASK_REGEX.containsMatchIn(output)) return false
            if (hasFatalInfraFailure(output)) return false
            return COMPILER_DIAGNOSTIC_SIGNATURES.any { output.contains(it) } ||
                KOTLINC_ERROR_LINE_REGEX.containsMatchIn(output) ||
                JAVAC_ERROR_LINE_REGEX.containsMatchIn(output)
        }
        /**
         * Aggregates per-JVM observation TSV files from [obsDir] (handles `maxParallelForks`, `forkEvery`, etc.).
         */
        fun parseObservationsDir(obsDir: File): Map<Int, SiteObservation> =
            parseObservationsDirWithIntegrity(obsDir).first

        /**
         * Parses observation TSV files and returns `(observations, complete)` where `complete` is `false`
         * if files are missing, empty without a completion marker, or malformed.
         */
        fun parseObservationsDirWithIntegrity(obsDir: File): Pair<Map<Int, SiteObservation>, Boolean> {
            if (!obsDir.isDirectory) return emptyMap<Int, SiteObservation>() to false
            val merged = mutableMapOf<Int, SiteObservation>()
            val files = obsDir.listFiles { f -> f.isFile && f.extension == "tsv" }
            if (files == null || files.isEmpty()) return emptyMap<Int, SiteObservation>() to false
            var complete = true
            for (file in files.sortedBy { it.name }) {
                val lines = file.readLines()
                if (lines.none { it.isNotBlank() }) complete = false
                for (line in lines) {
                    if (line.isBlank() || line == "#TMT-OBS-COMPLETE") continue
                    val parts = line.split('\t')
                    if (parts.size < 13) {
                        complete = false
                        continue
                    }
                    if (parts.getOrNull(13)?.toLongOrNull() == null ||
                        parts[10].toBooleanStrictOrNull() == null || parts[11].toBooleanStrictOrNull() == null ||
                        (parts.size > 15 && parts[15].toBooleanStrictOrNull() == null)
                    ) complete = false
                    val siteId = parts[0].toIntOrNull()
                    val hitCount = parts[1].toLongOrNull()
                    val orderMask = parts[2].toIntOrNull()
                    val boolMask = parts[3].toIntOrNull()
                    if (siteId == null || hitCount == null || hitCount < 0 ||
                        (4..7).any { parts[it].isNotEmpty() && parts[it].toLongOrNull() == null } ||
                        (8..9).any { parts[it].isNotEmpty() && parts[it].toDoubleOrNull() == null } ||
                        orderMask == null || boolMask == null) {
                        complete = false
                        continue
                    }
                    val tests = parts[12].split(',').filter { it.isNotBlank() }
                    val masks = parts.getOrNull(16).orEmpty().takeIf { it.isNotEmpty() }?.split(',')?.map { it.toIntOrNull() ?: -1 }
                    if (masks != null && (masks.size != tests.size || masks.any { it !in 0..7 })) {
                        complete = false
                        continue
                    }
                    val incoming = SiteObservation(
                        siteId = siteId,
                        hitCount = hitCount,
                        orderMask = orderMask,
                        boolMask = boolMask,
                        minNonNegativeDiff = parts[4].toLongOrNull(),
                        maxNegativeDiff = parts[5].toLongOrNull(),
                        minLhs = parts[6].toLongOrNull(),
                        maxLhs = parts[7].toLongOrNull(),
                        maxFloatLtRhs = parts[8].toDoubleOrNull(),
                        minFloatGtRhs = parts[9].toDoubleOrNull(),
                        observedEqualFloat = parts[10].toBoolean(),
                        observedNaN = parts[11].toBoolean(),
                        observedTests = tests,
                        logicalMasks = if (masks == null) emptyMap() else tests.zip(masks).toMap(),
                        diffMask = parts.getOrNull(13)?.toLongOrNull() ?: 0L,
                        hasUnattributedHit = parts.getOrNull(15) == "true",
                        observedTestClasses = parts.getOrNull(14).orEmpty().split(',').filter { it.isNotBlank() }
                            .map(::decodeClassListEntry),
                    )
                    val prev = merged[siteId]
                    merged[siteId] = if (prev == null) incoming else mergeObservation(prev, incoming)
                }
            }
            return merged to complete
        }

        /** Reverses `classListEntry` of the injected runtime: Kotlin class names may contain commas. */
        private fun decodeClassListEntry(entry: String): String =
            entry.replace("%2C", ",").replace("%09", "\t").replace("%25", "%")

        private fun mergeObservation(a: SiteObservation, b: SiteObservation): SiteObservation {
            return SiteObservation(
                siteId = a.siteId,
                hitCount = a.hitCount + b.hitCount,
                orderMask = a.orderMask or b.orderMask,
                boolMask = a.boolMask or b.boolMask,
                minNonNegativeDiff = minNullable(a.minNonNegativeDiff, b.minNonNegativeDiff),
                maxNegativeDiff = maxNullable(a.maxNegativeDiff, b.maxNegativeDiff),
                minLhs = minNullable(a.minLhs, b.minLhs),
                maxLhs = maxNullable(a.maxLhs, b.maxLhs),
                maxFloatLtRhs = maxDoubleNullable(a.maxFloatLtRhs, b.maxFloatLtRhs),
                minFloatGtRhs = minDoubleNullable(a.minFloatGtRhs, b.minFloatGtRhs),
                observedEqualFloat = a.observedEqualFloat || b.observedEqualFloat,
                observedNaN = a.observedNaN || b.observedNaN,
                observedTests = (a.observedTests + b.observedTests).distinct().take(32),
                diffMask = a.diffMask or b.diffMask,
                observedTestClasses = (a.observedTestClasses + b.observedTestClasses).distinct(),
                hasUnattributedHit = a.hasUnattributedHit || b.hasUnattributedHit,
                logicalMasks = (a.logicalMasks.keys + b.logicalMasks.keys).associateWith {
                    (a.logicalMasks[it] ?: 0) or (b.logicalMasks[it] ?: 0)
                },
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
            var limitExceeded = false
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
                if (map["hitLimitExceeded"].toBoolean() || map["limitExceeded"].toBoolean()) limitExceeded = true
                if (map["activated"]?.toBoolean() == true) activated = true
                if (map["infected"]?.toBoolean() == true) infected = true
                map["flippedTests"].orEmpty().split(',').filter { it.isNotBlank() }.forEach { flipped.add(it) }
            }
            return ReplayTelemetry(
                hasTelemetry = true,
                activated = activated,
                infected = infected,
                flippedTests = flipped.toList(),
                limitExceeded = limitExceeded,
            )
        }

        private const val MAX_REPORTED_MODULES = 5

        private val INIT_SCRIPT_CONTENT = """
            def manifest = System.getenv("TMT_KOTLIN_REPORT_MANIFEST")
            if (manifest && gradle.parent == null) {
                gradle.taskGraph.whenReady { graph ->
                    new File(manifest).withWriter("UTF-8") { writer ->
                        graph.allTasks.findAll { it instanceof org.gradle.api.tasks.testing.Test }.each { t ->
                            writer.write(t.path + "\t" + t.reports.junitXml.outputLocation.get().asFile.absolutePath + "\n")
                        }
                    }
                }
            }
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
                    def jvmArgsPath = System.getenv("TMT_KOTLIN_JVM_ARGS_FILE")
                    if (jvmArgsPath != null && !jvmArgsPath.isEmpty()) {
                        def jf = new File(jvmArgsPath)
                        if (jf.isFile()) {
                            def extraArgs = jf.readLines("UTF-8").findAll { !it.isEmpty() }
                            if (!extraArgs.isEmpty()) {
                                jvmArgs(extraArgs)
                            }
                        }
                    }
                    doFirst {
                        // Apply after project configuration, which can replace the task environment.
                        def hitLimit = System.getenv("TMT_KOTLIN_HIT_LIMIT")
                        if (hitLimit != null) environment("TMT_KOTLIN_HIT_LIMIT", hitLimit)
                        def phaseOut = System.getenv("TMT_KOTLIN_TEST_PHASE_FILE")
                        if (phaseOut != null && !phaseOut.isEmpty()) {
                            def pf = new File(phaseOut)
                            pf.parentFile?.mkdirs()
                            pf.text = "START\t" + path + "\t" + System.nanoTime() + "\n"
                        }
                        def cpOut = System.getenv("TMT_KOTLIN_CLASSPATH_FILE")
                        if (cpOut != null && !cpOut.isEmpty()) {
                            def f = new File(cpOut)
                            f.parentFile?.mkdirs()
                            f.text = classpath.asPath
                        }
                    }
                    doLast {
                        def phaseOut = System.getenv("TMT_KOTLIN_TEST_PHASE_FILE")
                        if (phaseOut != null && !phaseOut.isEmpty()) {
                            def pf = new File(phaseOut)
                            pf.parentFile?.mkdirs()
                            pf.text = "END\t" + path + "\t" + System.nanoTime() + "\n"
                        }
                    }
                }
                afterEvaluate {
                    tasks.withType(org.gradle.api.tasks.testing.Test).configureEach { t ->
                        t.reports.junitXml.required.set(true)
                        t.reports.junitXml.outputLocation.set(new File(t.project.projectDir, "build/test-results/" + t.name))
                    }
                    def targetTaskName = System.getenv("TMT_KOTLIN_TARGET_TASK") ?: "test"
                    def testTaskObj = tasks.findByName(targetTaskName)
                    def modulePath = project.path
                    if (testTaskObj instanceof org.gradle.api.tasks.testing.Test && tasks.findByName("tmtExportTestMeta") == null) {
                        tasks.register("tmtExportTestMeta") {
                            dependsOn(testTaskObj.taskDependencies)
                            doLast {
                                // Modules without tests must not overwrite the export of the module that has them.
                                def allClasses = testTaskObj.testClassesDirs.asFileTree.matching { include "**/*.class" }.files
                                if (!testTaskObj.enabled || allClasses.empty) return
                                // Recorded before the selection checks: a worker would also miss the tests of a module that fails them.
                                def modulesOut = System.getenv("TMT_KOTLIN_EXPORTED_MODULES_FILE")
                                if (modulesOut != null && !modulesOut.isEmpty()) {
                                    // One appending write per module, because modules may export in parallel.
                                    java.nio.file.Files.write(
                                        new File(modulesOut).toPath(),
                                        (modulePath + "\n").getBytes("UTF-8"),
                                        java.nio.file.StandardOpenOption.CREATE,
                                        java.nio.file.StandardOpenOption.APPEND
                                    )
                                }
                                // Class selectors alone cannot reproduce Gradle's test selection or non-standard execution modes.
                                def selection = testTaskObj.filter
                                def opts = testTaskObj.options
                                if (testTaskObj.debug || testTaskObj.forkEvery > 0 ||
                                    !testTaskObj.includes.empty || !testTaskObj.excludes.empty ||
                                    !selection.includePatterns.empty || !selection.excludePatterns.empty) return
                                def framework = "other"
                                if (opts instanceof org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions) {
                                    framework = "junit-platform"
                                    if (!opts.includeTags.empty || !opts.excludeTags.empty ||
                                        !opts.includeEngines.empty || !opts.excludeEngines.empty) return
                                } else if (opts instanceof org.gradle.api.tasks.testing.junit.JUnitOptions) {
                                    framework = "junit4"
                                    if (!opts.includeCategories.empty || !opts.excludeCategories.empty) return
                                }
                                // Spec-based excludes are absent from the string pattern sets.
                                def selected = testTaskObj.candidateClassFiles.files
                                if (!selected.containsAll(allClasses)) return
                                def metaRoot = System.getenv("TMT_KOTLIN_MULTI_META_DIR")
                                def taskDir = metaRoot ? new File(metaRoot, java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(testTaskObj.path.getBytes("UTF-8"))) : null
                                if (taskDir != null) {
                                    taskDir.mkdirs()
                                    new File(taskDir, "path").text = testTaskObj.path
                                    new File(taskDir, "xmlDir").text = testTaskObj.reports.junitXml.outputLocation.get().asFile.absolutePath
                                }
                                def envOut = taskDir ? new File(taskDir, "env").path : System.getenv("TMT_KOTLIN_WORKER_ENV_FILE")
                                if (envOut != null && !envOut.isEmpty()) {
                                    def enc = java.util.Base64.getUrlEncoder().withoutPadding()
                                    def b64 = { String s -> enc.encodeToString(s.getBytes("UTF-8")) }
                                    def lines = new ArrayList<String>()
                                    lines.add("FRAMEWORK\t" + framework)
                                    if (testTaskObj.workingDir != null) {
                                        lines.add("WORKDIR\t" + b64(testTaskObj.workingDir.absolutePath))
                                    }
                                    def exePath = null
                                    try {
                                        def launcher = testTaskObj.javaLauncher.getOrNull()
                                        if (launcher != null) exePath = launcher.executablePath.asFile.absolutePath
                                    } catch (Throwable ignored) {}
                                    if (exePath == null || exePath.isEmpty()) {
                                        try { exePath = testTaskObj.executable } catch (Throwable ignored) {}
                                    }
                                    if (exePath != null && !exePath.isEmpty()) {
                                        lines.add("JAVA\t" + b64(exePath.toString()))
                                    }
                                    def allArgs = new ArrayList<String>()
                                    try {
                                        allArgs.addAll(testTaskObj.allJvmArgs.collect { it.toString() })
                                    } catch (Throwable ignored) {
                                        try { allArgs.addAll(testTaskObj.jvmArgs.collect { it.toString() }) } catch (Throwable ignored2) {}
                                        try {
                                            testTaskObj.systemProperties.each { k, v ->
                                                if (v != null) allArgs.add("-D" + k + "=" + v)
                                            }
                                        } catch (Throwable ignored3) {}
                                    }
                                    def hasAssertFlag = allArgs.any { it == "-ea" || it == "-enableassertions" || it == "-da" || it == "-disableassertions" }
                                    if (!hasAssertFlag) {
                                        allArgs.add(testTaskObj.enableAssertions ? "-ea" : "-da")
                                    }
                                    allArgs.each { a ->
                                        if (a != null && !a.isEmpty()) lines.add("JVMARG\t" + b64(a))
                                    }
                                    def parentEnv = System.getenv()
                                    def taskEnv = testTaskObj.environment
                                    taskEnv.each { k, v ->
                                        def ks = k.toString()
                                        if (!ks.startsWith("TMT_KOTLIN_")) {
                                            def vs = v == null ? "" : v.toString()
                                            if (!parentEnv.containsKey(ks) || parentEnv.get(ks) != vs) {
                                                lines.add("ENV_SET\t" + b64(ks) + "\t" + b64(vs))
                                            }
                                        }
                                    }
                                    parentEnv.keySet().each { ks ->
                                        if (!ks.startsWith("TMT_KOTLIN_") && !taskEnv.containsKey(ks)) {
                                            lines.add("ENV_DEL\t" + b64(ks))
                                        }
                                    }
                                    def ef = new File(envOut)
                                    ef.parentFile?.mkdirs()
                                    ef.text = lines.join("\n") + "\n"
                                }
                                def cpOut = taskDir ? new File(taskDir, "cp").path : System.getenv("TMT_KOTLIN_CLASSPATH_FILE")
                                if (cpOut != null && !cpOut.isEmpty()) {
                                    def f = new File(cpOut)
                                    f.parentFile?.mkdirs()
                                    f.text = testTaskObj.classpath.asPath
                                }
                                def clsOut = taskDir ? new File(taskDir, "classes").path : System.getenv("TMT_KOTLIN_TEST_CLASSES_FILE")
                                if (clsOut != null && !clsOut.isEmpty()) {
                                    def classes = new LinkedHashSet<String>()
                                    testTaskObj.testClassesDirs.files.each { rootDir ->
                                        if (rootDir.exists()) {
                                            rootDir.eachFileRecurse { file ->
                                                if (file.isFile() && file.name.endsWith(".class")) {
                                                    // Raw relative paths; Kotlin (`testClassNamesFromRelativePaths`) owns the naming/filter rules.
                                                    classes.add(rootDir.toPath().relativize(file.toPath()).toString())
                                                }
                                            }
                                        }
                                    }
                                    def f = new File(clsOut)
                                    f.parentFile?.mkdirs()
                                    f.setText(classes.join("\n"), "UTF-8")
                                }
                            }
                        }
                    }
                    if (tasks.findByName("tmtExportAndroidE2EMeta") == null) {
                        tasks.register("tmtExportAndroidE2EMeta") {
                            doLast {
                                def outPath = System.getenv("TMT_KOTLIN_ANDROID_META_FILE")
                                def targetVariant = System.getenv("TMT_KOTLIN_ANDROID_VARIANT") ?: "debug"
                                if (outPath != null && !outPath.isEmpty()) {
                                    def androidExt = project.extensions.findByName("android")
                                    def appId = ""
                                    def testAppId = ""
                                    def runner = "androidx.test.runner.AndroidJUnitRunner"
                                    def buildDirPath = project.layout.buildDirectory.get().asFile.absolutePath
                                    if (androidExt != null) {
                                        def matched = null
                                        try {
                                            if (androidExt.hasProperty("applicationVariants")) {
                                                matched = androidExt.applicationVariants.find { it.name == targetVariant }
                                            }
                                        } catch (Throwable ignored) {}
                                        try {
                                            if (matched == null && androidExt.hasProperty("libraryVariants")) {
                                                matched = androidExt.libraryVariants.find { it.name == targetVariant }
                                            }
                                        } catch (Throwable ignored) {}
                                        if (matched != null) {
                                            try { appId = matched.applicationId ?: "" } catch (Throwable ignored) {}
                                            try { testAppId = matched.testVariant?.applicationId ?: "" } catch (Throwable ignored) {}
                                            try { runner = matched.mergedFlavor?.testInstrumentationRunner ?: runner } catch (Throwable ignored) {}
                                        }
                                        if (!appId) {
                                            try { appId = androidExt.defaultConfig.applicationId ?: androidExt.namespace ?: "" } catch (Throwable ignored) {}
                                        }
                                        if (!testAppId) {
                                            try { testAppId = androidExt.defaultConfig.testApplicationId ?: "" } catch (Throwable ignored) {}
                                        }
                                        try { runner = runner ?: androidExt.defaultConfig.testInstrumentationRunner ?: "androidx.test.runner.AndroidJUnitRunner" } catch (Throwable ignored) {}
                                    }
                                    def f = new File(outPath)
                                    f.parentFile?.mkdirs()
                                    f.text = "applicationId=" + appId + "\ntestApplicationId=" + testAppId + "\ntestInstrumentationRunner=" + runner + "\nbuildDir=" + buildDirPath + "\n"
                                }
                            }
                        }
                    }
                }
            }
        """.trimIndent() + "\n"
    }
}
