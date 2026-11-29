package tmt.kotlin.runner

import tmt.kotlin.model.SiteObservation
import java.io.File
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Callable
import java.util.concurrent.Executors

data class AndroidE2EConfig(
    val applicationId: String,
    val testApplicationId: String,
    val testRunner: String,
    val appApk: File?,
    val testApk: File,
)

data class AndroidE2EInstrumentResult(
    val exitCode: Int,
    val timedOut: Boolean,
    val doneMarkerSeen: Boolean,
    val passed: Boolean,
    val failed: Boolean,
    val activated: Boolean,
    val infected: Boolean,
    val flippedTests: List<String>,
    val obsRelPath: String?,
    val inlineObsTsv: String?,
    val rawOutput: String,
    val forcedKill: Boolean = false,
)

/**
 * Executes 1-build Android E2E (Instrumented / Espresso / Compose UI Test) targeted mutation testing
 * directly via `adb shell am instrument`, eliminating per-mutant APK rebuilds and reinstalls.
 *
 * Supports parallel execution across multiple emulators/devices (`--device` / `ANDROID_SERIAL` / auto-detect).
 */
class AndroidE2ERunner(
    val adbExecutable: String = detectAdbExecutable(),
    val devices: List<String>,
    val killGraceSeconds: Long = 5L,
) {
    private val deviceQueue = ArrayBlockingQueue<String>(maxOf(1, devices.size)).apply {
        devices.forEach { put(it) }
    }

    fun installApksOnAllDevices(config: AndroidE2EConfig, timeoutSeconds: Long = 120L) {
        val exec = Executors.newFixedThreadPool(maxOf(1, devices.size))
        try {
            val tasks = devices.map { serial ->
                Callable<Unit> {
                    config.appApk?.let { apk ->
                        val r = ProcessRunner.run(
                            command = listOf(adbExecutable, "-s", serial, "install", "-r", "-t", "-g", apk.absolutePath),
                            workingDir = apk.parentFile ?: File("."),
                            timeoutSeconds = timeoutSeconds,
                        )
                        require(r.exitCode == 0 && !r.timedOut) {
                            "Failed to install app APK on device '$serial': ${r.stderr.ifBlank { r.stdout }.take(500)}"
                        }
                    }
                    val tr = ProcessRunner.run(
                        command = listOf(adbExecutable, "-s", serial, "install", "-r", "-t", config.testApk.absolutePath),
                        workingDir = config.testApk.parentFile ?: File("."),
                        timeoutSeconds = timeoutSeconds,
                    )
                    require(tr.exitCode == 0 && !tr.timedOut) {
                        "Failed to install androidTest APK on device '$serial': ${tr.stderr.ifBlank { tr.stdout }.take(500)}"
                    }
                }
            }
            exec.invokeAll(tasks).forEach { it.get() }
        } finally {
            exec.shutdown()
        }
    }

    fun runTrace(
        config: AndroidE2EConfig,
        testClassFilter: String? = null,
        clearData: Boolean = false,
        timeoutSeconds: Long = 300L,
    ): Pair<AndroidE2EInstrumentResult, Map<Int, SiteObservation>> {
        val serial = deviceQueue.take()
        try {
            if (clearData) clearAppData(serial, config.applicationId)
            val runId = UUID.randomUUID().toString().take(8)
            val args = buildInstrumentCommand(
                serial = serial,
                config = config,
                mode = "trace",
                runId = runId,
                siteId = null,
                mutantSpec = null,
                testClassFilter = testClassFilter,
            )
            val proc = ProcessRunner.run(
                args,
                workingDir = File("."),
                timeoutSeconds = timeoutSeconds,
                killGraceSeconds = killGraceSeconds,
            )
            val parsed = parseInstrumentOutput(proc.exitCode, proc.timedOut, proc.stdout + "\n" + proc.stderr)
            if (!parsed.doneMarkerSeen) {
                return parsed to emptyMap()
            }
            val tsv = when {
                parsed.obsRelPath != null -> pullObservationViaRunAs(serial, config.applicationId, parsed.obsRelPath)
                parsed.inlineObsTsv != null -> parsed.inlineObsTsv
                else -> ""
            }
            val tmpFile = File.createTempFile("tmt-android-obs-", ".tsv")
            try {
                val dir = tmpFile.parentFile
                val obsDir = File(dir, "tmt-android-obs-$runId").apply { mkdirs() }
                File(obsDir, "device.tsv").writeText(tsv)
                val obs = GradleTestRunner.parseObservationsDir(obsDir)
                obsDir.deleteRecursively()
                return parsed to obs
            } finally {
                tmpFile.delete()
            }
        } finally {
            deviceQueue.put(serial)
        }
    }

    fun runReplay(
        config: AndroidE2EConfig,
        siteId: Int,
        mutantSpec: String,
        testClassFilter: String? = null,
        clearData: Boolean = false,
        timeoutSeconds: Long = 180L,
    ): AndroidE2EInstrumentResult {
        val serial = deviceQueue.take()
        try {
            if (clearData) clearAppData(serial, config.applicationId)
            val runId = UUID.randomUUID().toString().take(8)
            val args = buildInstrumentCommand(
                serial = serial,
                config = config,
                mode = "replay",
                runId = runId,
                siteId = siteId,
                mutantSpec = mutantSpec,
                testClassFilter = testClassFilter,
            )
            val proc = ProcessRunner.run(
                args,
                workingDir = File("."),
                timeoutSeconds = timeoutSeconds,
                killGraceSeconds = killGraceSeconds,
            )
            return parseInstrumentOutput(proc.exitCode, proc.timedOut, proc.stdout + "\n" + proc.stderr, proc.forcedKill)
        } finally {
            deviceQueue.put(serial)
        }
    }

    private fun clearAppData(serial: String, appId: String) {
        ProcessRunner.run(
            command = listOf(adbExecutable, "-s", serial, "shell", "pm", "clear", appId),
            workingDir = File("."),
            timeoutSeconds = 30L,
        )
    }

    private fun pullObservationViaRunAs(serial: String, appId: String, relPath: String): String {
        val res = ProcessRunner.run(
            command = listOf(adbExecutable, "-s", serial, "exec-out", "run-as", appId, "cat", relPath),
            workingDir = File("."),
            timeoutSeconds = 30L,
        )
        return if (res.exitCode == 0) res.stdout else ""
    }

    companion object {
        fun detectAdbExecutable(): String {
            val envHome = System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
            val candidates = listOfNotNull(
                envHome?.let { File(it, "platform-tools/adb") },
                File(System.getProperty("user.home"), "Library/Android/sdk/platform-tools/adb"),
                File(System.getProperty("user.home"), "Android/Sdk/platform-tools/adb"),
            )
            return candidates.firstOrNull { it.isFile }?.absolutePath ?: "adb"
        }

        fun detectConnectedDevices(adbExecutable: String = detectAdbExecutable()): List<String> {
            val envSerial = System.getenv("ANDROID_SERIAL")?.trim()
            if (!envSerial.isNullOrEmpty()) return listOf(envSerial)
            val res = ProcessRunner.run(listOf(adbExecutable, "devices"), File("."), timeoutSeconds = 15L)
            if (res.exitCode != 0) return emptyList()
            return res.stdout.lines()
                .drop(1)
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("*") }
                .mapNotNull { line ->
                    val cols = line.split(Regex("\\s+"))
                    if (cols.size >= 2 && cols[1] == "device") cols[0] else null
                }
        }

        fun encodeBase64Url(raw: String): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(raw.toByteArray(Charsets.UTF_8))

        fun buildInstrumentCommand(
            serial: String,
            config: AndroidE2EConfig,
            mode: String,
            runId: String,
            siteId: Int?,
            mutantSpec: String?,
            testClassFilter: String?,
        ): List<String> {
            val adb = detectAdbExecutable()
            val innerCmd = buildList {
                add("am")
                add("instrument")
                add("-w")
                add("-r")
                add("-e"); add("newRunListenerMode"); add("true")
                add("-e"); add("listener"); add("tmt_runtime.__TmtAndroidRunListener__")
                add("-e"); add("tmt_mode"); add(mode)
                add("-e"); add("tmt_run_id"); add(runId)
                if (siteId != null) {
                    add("-e"); add("tmt_site"); add(siteId.toString())
                }
                if (mutantSpec != null) {
                    add("-e"); add("tmt_mutant_b64"); add(encodeBase64Url(mutantSpec))
                }
                if (!testClassFilter.isNullOrBlank()) {
                    add("-e"); add("class"); add(testClassFilter)
                }
                add("${config.testApplicationId}/${config.testRunner}")
            }
            return listOf(adb, "-s", serial, "shell") + innerCmd
        }

        /**
         * Parses `am instrument -w -r` raw status output, verifying the `tmt_done=true` completion marker
         * so process crashes, SIGKILL, or adb disconnects are never misclassified as UNREACHED or INPUT GAP.
         */
        fun parseInstrumentOutput(
            exitCode: Int,
            timedOut: Boolean,
            raw: String,
            forcedKill: Boolean = false,
        ): AndroidE2EInstrumentResult {
            val kv = mutableMapOf<String, String>()
            val chunks = sortedMapOf<Int, String>()
            var testFailureSeen = false
            var okSeen = false

            for (line in raw.lines()) {
                val trimmed = line.trim()
                if (trimmed.startsWith("INSTRUMENTATION_STATUS: ")) {
                    val body = trimmed.removePrefix("INSTRUMENTATION_STATUS: ")
                    val eq = body.indexOf('=')
                    if (eq > 0) {
                        val k = body.substring(0, eq).trim()
                        val v = body.substring(eq + 1)
                        if (k.startsWith("tmt_chunk_")) {
                            k.removePrefix("tmt_chunk_").toIntOrNull()?.let { chunks[it] = v }
                        } else {
                            kv[k] = v
                        }
                    }
                } else if (trimmed.startsWith("INSTRUMENTATION_STATUS_CODE: -2") ||
                    trimmed.startsWith("INSTRUMENTATION_STATUS_CODE: -1") ||
                    trimmed.startsWith("FAILURES!!!")
                ) {
                    testFailureSeen = true
                } else if (trimmed.startsWith("OK (")) {
                    okSeen = true
                }
            }

            val done = kv["tmt_done"] == "true"
            val crashed = kv["tmt_crashed"] == "true"
            val failed = testFailureSeen || crashed || (exitCode != 0)
            val passed = !timedOut && !failed && (okSeen || done)
            val inlineTsv = if (chunks.isNotEmpty()) chunks.values.joinToString("") else null

            return AndroidE2EInstrumentResult(
                exitCode = exitCode,
                timedOut = timedOut,
                doneMarkerSeen = done,
                passed = passed,
                failed = failed,
                activated = kv["tmt_activated"] == "true",
                infected = kv["tmt_infected"] == "true",
                flippedTests = kv["tmt_flipped"].orEmpty().split(',').filter { it.isNotBlank() },
                obsRelPath = kv["tmt_obs_rel"],
                inlineObsTsv = inlineTsv,
                rawOutput = raw,
                forcedKill = forcedKill,
            )
        }
    }
}
