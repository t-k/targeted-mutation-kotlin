package tmt.kotlin.runner

import tmt.kotlin.model.SiteObservation
import java.io.File
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class AndroidE2EExecutionException(
    val phase: String,
    val timedOut: Boolean,
    message: String,
    /** Full build output, because [message] holds only its start. */
    val buildOutput: String = "",
) : IllegalStateException(message)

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
    val clearDataMs: Long = 0L,
    val instrumentMs: Long = 0L,
    val clearDataFailed: Boolean = false,
    val clearDataTimedOut: Boolean = false,
    val traceFetchError: String? = null,
)

/** Hands out devices in the order they became free. */
internal class DevicePool(serials: List<String>) {
    private val lock = ReentrantLock(true)
    private val released = lock.newCondition()
    private val free = ArrayDeque(serials)
    private val known = serials.toSet()

    /** Waits for [serial], or for any device when it is null. */
    fun acquire(serial: String? = null): String {
        require(serial == null || serial in known) { "Unknown Android device '$serial'" }
        lock.withLock {
            while (if (serial == null) free.isEmpty() else serial !in free) released.await()
            if (serial == null) return free.removeFirst()
            free.remove(serial)
            return serial
        }
    }

    fun release(serial: String) = lock.withLock {
        free.addLast(serial)
        released.signalAll()
    }
}

/**
 * Executes 1-build Android E2E (Instrumented / Espresso / Compose UI Test) targeted mutation testing
 * directly via `adb shell am instrument`, eliminating per-mutant APK rebuilds and reinstalls.
 *
 * Supports parallel execution across multiple emulators/devices (`--device` / `ANDROID_SERIAL` / auto-detect).
 */
class AndroidE2ERunner(
    val adbExecutable: String = detectAdbExecutable(),
    devices: List<String>,
    val killGraceSeconds: Long = 5L,
) {
    val devices: List<String> = devices.map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    private val devicePool = DevicePool(this.devices)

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
                        if (r.exitCode != 0 || r.timedOut) {
                            val kind = if (r.timedOut) "timed out after ${timeoutSeconds}s" else "exited ${r.exitCode}"
                            val out = r.stderr.ifBlank { r.stdout }.take(500)
                            throw AndroidE2EExecutionException(
                                phase = "install",
                                timedOut = r.timedOut,
                                message = "Failed to install app APK on device '$serial' ($kind): $out",
                            )
                        }
                    }
                    val tr = ProcessRunner.run(
                        command = listOf(adbExecutable, "-s", serial, "install", "-r", "-t", config.testApk.absolutePath),
                        workingDir = config.testApk.parentFile ?: File("."),
                        timeoutSeconds = timeoutSeconds,
                    )
                    if (tr.exitCode != 0 || tr.timedOut) {
                        val kind = if (tr.timedOut) "timed out after ${timeoutSeconds}s" else "exited ${tr.exitCode}"
                        val out = tr.stderr.ifBlank { tr.stdout }.take(500)
                        throw AndroidE2EExecutionException(
                            phase = "install",
                            timedOut = tr.timedOut,
                            message = "Failed to install androidTest APK on device '$serial' ($kind): $out",
                        )
                    }
                }
            }
            for (f in exec.invokeAll(tasks)) {
                try {
                    f.get()
                } catch (e: java.util.concurrent.ExecutionException) {
                    throw e.cause ?: e
                }
            }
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
        val serial = devicePool.acquire()
        try {
            var clearMs = 0L
            if (clearData) {
                val targetCheck = verifyInstrumentationTarget(serial, config)
                if (!targetCheck.ok) {
                    if (!targetCheck.transientFailure) {
                        throw IllegalStateException(
                            "Refusing to run 'pm clear ${config.applicationId}' on device $serial: ${targetCheck.reason}",
                        )
                    }
                    val failRes = AndroidE2EInstrumentResult(
                        exitCode = 1,
                        timedOut = false,
                        doneMarkerSeen = false,
                        passed = false,
                        failed = true,
                        activated = false,
                        infected = false,
                        flippedTests = emptyList(),
                        obsRelPath = null,
                        inlineObsTsv = null,
                        rawOutput = targetCheck.reason.orEmpty(),
                        forcedKill = false,
                        clearDataMs = 0L,
                        instrumentMs = 0L,
                        clearDataFailed = true,
                        clearDataTimedOut = false,
                    )
                    return failRes to emptyMap()
                }
                val clearStart = System.nanoTime()
                val clearRes = clearAppData(serial, config.applicationId)
                clearMs = (System.nanoTime() - clearStart) / 1_000_000L
                if (clearRes.timedOut || clearRes.exitCode != 0) {
                    val failRes = AndroidE2EInstrumentResult(
                        exitCode = clearRes.exitCode,
                        timedOut = clearRes.timedOut,
                        doneMarkerSeen = false,
                        passed = false,
                        failed = true,
                        activated = false,
                        infected = false,
                        flippedTests = emptyList(),
                        obsRelPath = null,
                        inlineObsTsv = null,
                        rawOutput = (clearRes.stdout + "\n" + clearRes.stderr).trim(),
                        forcedKill = clearRes.forcedKill,
                        clearDataMs = clearMs,
                        instrumentMs = 0L,
                        clearDataFailed = true,
                        clearDataTimedOut = clearRes.timedOut,
                    )
                    return failRes to emptyMap()
                }
            }
            val runId = UUID.randomUUID().toString().take(8)
            val args = buildInstrumentCommand(
                serial = serial,
                config = config,
                mode = "trace",
                runId = runId,
                siteId = null,
                mutantSpec = null,
                testClassFilter = testClassFilter,
                adbExecutable = adbExecutable,
            )
            val instStart = System.nanoTime()
            val proc = ProcessRunner.run(
                args,
                workingDir = File("."),
                timeoutSeconds = timeoutSeconds,
                killGraceSeconds = killGraceSeconds,
            )
            val instMs = (System.nanoTime() - instStart) / 1_000_000L
            val parsed = parseInstrumentOutput(
                exitCode = proc.exitCode,
                timedOut = proc.timedOut,
                raw = proc.stdout + "\n" + proc.stderr,
                forcedKill = proc.forcedKill,
                clearDataMs = clearMs,
                instrumentMs = instMs,
            )
            if (!parsed.doneMarkerSeen || parsed.traceFetchError != null) {
                return parsed to emptyMap()
            }
            val (tsv, fetchError) = when {
                parsed.obsRelPath != null -> pullObservationViaRunAs(serial, config.applicationId, parsed.obsRelPath)
                parsed.inlineObsTsv != null -> parsed.inlineObsTsv to null
                else -> "" to "Android E2E trace completed without observation path or inline observation payload"
            }
            if (fetchError != null) {
                return parsed.copy(traceFetchError = fetchError) to emptyMap()
            }
            // A valid empty TSV means instrumentation succeeded with 0 probe hits (all candidates UNREACHED).
            if (tsv.isBlank()) {
                return parsed to emptyMap()
            }
            val tmpFile = File.createTempFile("tmt-android-obs-", ".tsv")
            try {
                val dir = tmpFile.parentFile
                val obsDir = File(dir, "tmt-android-obs-$runId").apply { mkdirs() }
                File(obsDir, "device.tsv").writeText(tsv)
                val (obs, complete) = GradleTestRunner.parseObservationsDirWithIntegrity(obsDir)
                obsDir.deleteRecursively()
                if (!complete) {
                    return parsed.copy(
                        traceFetchError = "Android E2E observation telemetry was truncated or corrupted",
                    ) to emptyMap()
                }
                return parsed to obs
            } finally {
                tmpFile.delete()
            }
        } finally {
            devicePool.release(serial)
        }
    }

    /** Replays on the next free device, or waits for [pinnedSerial] when it is given. */
    fun runReplay(
        config: AndroidE2EConfig,
        siteId: Int,
        mutantSpec: String,
        testClassFilter: String? = null,
        clearData: Boolean = false,
        timeoutSeconds: Long = 180L,
        pinnedSerial: String? = null,
        onPostReplay: ((serial: String, result: AndroidE2EInstrumentResult) -> Unit)? = null,
    ): AndroidE2EInstrumentResult {
        val serial = devicePool.acquire(pinnedSerial)
        try {
            var clearMs = 0L
            if (clearData) {
                val targetCheck = verifyInstrumentationTarget(serial, config)
                if (!targetCheck.ok) {
                    if (!targetCheck.transientFailure) {
                        throw IllegalStateException(
                            "Refusing to run 'pm clear ${config.applicationId}' on device $serial: ${targetCheck.reason}",
                        )
                    }
                    val failRes = AndroidE2EInstrumentResult(
                        exitCode = 1,
                        timedOut = false,
                        doneMarkerSeen = false,
                        passed = false,
                        failed = true,
                        activated = false,
                        infected = false,
                        flippedTests = emptyList(),
                        obsRelPath = null,
                        inlineObsTsv = null,
                        rawOutput = targetCheck.reason.orEmpty(),
                        forcedKill = false,
                        clearDataMs = 0L,
                        instrumentMs = 0L,
                        clearDataFailed = true,
                        clearDataTimedOut = false,
                    )
                    onPostReplay?.invoke(serial, failRes)
                    return failRes
                }
                val clearStart = System.nanoTime()
                val clearRes = clearAppData(serial, config.applicationId)
                clearMs = (System.nanoTime() - clearStart) / 1_000_000L
                if (clearRes.timedOut || clearRes.exitCode != 0) {
                    val failRes = AndroidE2EInstrumentResult(
                        exitCode = clearRes.exitCode,
                        timedOut = clearRes.timedOut,
                        doneMarkerSeen = false,
                        passed = false,
                        failed = true,
                        activated = false,
                        infected = false,
                        flippedTests = emptyList(),
                        obsRelPath = null,
                        inlineObsTsv = null,
                        rawOutput = (clearRes.stdout + "\n" + clearRes.stderr).trim(),
                        forcedKill = clearRes.forcedKill,
                        clearDataMs = clearMs,
                        instrumentMs = 0L,
                        clearDataFailed = true,
                        clearDataTimedOut = clearRes.timedOut,
                    )
                    onPostReplay?.invoke(serial, failRes)
                    return failRes
                }
            }
            val runId = UUID.randomUUID().toString().take(8)
            val args = buildInstrumentCommand(
                serial = serial,
                config = config,
                mode = "replay",
                runId = runId,
                siteId = siteId,
                mutantSpec = mutantSpec,
                testClassFilter = testClassFilter,
                adbExecutable = adbExecutable,
            )
            val instStart = System.nanoTime()
            val proc = ProcessRunner.run(
                args,
                workingDir = File("."),
                timeoutSeconds = timeoutSeconds,
                killGraceSeconds = killGraceSeconds,
            )
            val instMs = (System.nanoTime() - instStart) / 1_000_000L
            val result = parseInstrumentOutput(
                exitCode = proc.exitCode,
                timedOut = proc.timedOut,
                raw = proc.stdout + "\n" + proc.stderr,
                forcedKill = proc.forcedKill,
                clearDataMs = clearMs,
                instrumentMs = instMs,
            )
            // Invoke post-replay cleanup hooks BEFORE returning the device serial to the pool
            onPostReplay?.invoke(serial, result)
            return result
        } finally {
            devicePool.release(serial)
        }
    }

    internal data class TargetCheckResult(
        val ok: Boolean,
        val transientFailure: Boolean = false,
        val reason: String? = null,
    )

    internal fun verifyInstrumentationTarget(serial: String, config: AndroidE2EConfig): TargetCheckResult {
        val res = ProcessRunner.run(
            command = listOf(adbExecutable, "-s", serial, "shell", "pm", "list", "instrumentation"),
            workingDir = File("."),
            timeoutSeconds = 15L,
            killGraceSeconds = killGraceSeconds,
        )
        if (res.timedOut || res.exitCode != 0) {
            return TargetCheckResult(
                ok = false,
                transientFailure = true,
                reason = "failed to query installed instrumentation packages (exit=${res.exitCode}, timedOut=${res.timedOut})",
            )
        }
        val mismatch = checkInstrumentationListOutput(res.stdout, config)
        return if (mismatch == null) {
            TargetCheckResult(ok = true)
        } else {
            TargetCheckResult(ok = false, transientFailure = false, reason = mismatch)
        }
    }

    private fun clearAppData(serial: String, appId: String): ProcessResult =
        ProcessRunner.run(
            command = listOf(adbExecutable, "-s", serial, "shell", "pm", "clear", appId),
            workingDir = File("."),
            timeoutSeconds = CLEAR_DATA_TIMEOUT_SECONDS,
            killGraceSeconds = killGraceSeconds,
        )

    private fun pullObservationViaRunAs(serial: String, appId: String, relPath: String): Pair<String, String?> {
        val res = ProcessRunner.run(
            command = listOf(adbExecutable, "-s", serial, "exec-out", "run-as", appId, "cat", relPath),
            workingDir = File("."),
            timeoutSeconds = 30L,
        )
        return when {
            res.timedOut -> "" to "adb exec-out run-as timed out after 30s while fetching '$relPath'"
            res.exitCode != 0 -> {
                val errDetail = res.stderr.trim().ifBlank { res.stdout.trim() }.take(200)
                val suffix = if (errDetail.isNotEmpty()) ": $errDetail" else ""
                "" to "adb exec-out run-as exited ${res.exitCode} while fetching '$relPath'$suffix"
            }
            else -> res.stdout to null
        }
    }

    companion object {
        private val INSTRUMENTATION_LINE_REGEX = Regex("""^instrumentation:([^/\s]+)/(\S+)\s+\(target=(\S+)\)$""")

        internal fun checkInstrumentationListOutput(output: String, config: AndroidE2EConfig): String? {
            val expectedRunner = if (config.testRunner.startsWith(".")) {
                "${config.testApplicationId}${config.testRunner}"
            } else {
                config.testRunner
            }
            val matched = output.lines().any { line ->
                val m = INSTRUMENTATION_LINE_REGEX.matchEntire(line.trim()) ?: return@any false
                val pkg = m.groupValues[1]
                val rawRunner = m.groupValues[2]
                val target = m.groupValues[3]
                val resolvedRunner = if (rawRunner.startsWith(".")) "$pkg$rawRunner" else rawRunner
                pkg == config.testApplicationId &&
                    resolvedRunner == expectedRunner &&
                    target == config.applicationId
            }
            if (matched) return null
            return "installed instrumentation '${config.testApplicationId}/$expectedRunner' targeting '${config.applicationId}' was not found in 'pm list instrumentation'"
        }
        const val CLEAR_DATA_TIMEOUT_SECONDS: Long = 30L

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
            adbExecutable: String = detectAdbExecutable(),
        ): List<String> {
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
            return listOf(adbExecutable, "-s", serial, "shell") + innerCmd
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
            clearDataMs: Long = 0L,
            instrumentMs: Long = 0L,
        ): AndroidE2EInstrumentResult {
            val kv = mutableMapOf<String, String>()
            val b64Chunks = sortedMapOf<Int, String>()
            val legacyChunks = sortedMapOf<Int, String>()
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
                        if (k.startsWith("tmt_chunk_b64_")) {
                            k.removePrefix("tmt_chunk_b64_").toIntOrNull()?.let { b64Chunks[it] = v }
                        } else if (k.startsWith("tmt_chunk_")) {
                            k.removePrefix("tmt_chunk_").toIntOrNull()?.let { legacyChunks[it] = v }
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
            val declaredChunksRaw = kv["tmt_chunks"]
            var chunkFetchError: String? = null
            val inlineTsv: String? = if (b64Chunks.isNotEmpty()) {
                val expected = declaredChunksRaw?.toIntOrNull()
                if (declaredChunksRaw == null) {
                    chunkFetchError = "Android E2E inline observation missing tmt_chunks declaration"
                    null
                } else if (expected == null || expected < 0 || b64Chunks.size != expected ||
                    !(0 until expected).all { it in b64Chunks }
                ) {
                    chunkFetchError = "Android E2E inline observation chunks incomplete (declared=$declaredChunksRaw, received=${b64Chunks.keys.sorted()})"
                    null
                } else {
                    val joined = (0 until expected).joinToString("") { b64Chunks[it].orEmpty() }
                    try {
                        String(Base64.getDecoder().decode(joined), Charsets.UTF_8)
                    } catch (e: IllegalArgumentException) {
                        chunkFetchError = "Android E2E inline observation base64 payload corrupted: ${e.message}"
                        null
                    }
                }
            } else if (legacyChunks.isNotEmpty()) {
                if (declaredChunksRaw == null) {
                    chunkFetchError = "Android E2E inline observation missing tmt_chunks declaration"
                    legacyChunks.values.joinToString("")
                } else {
                    val expected = declaredChunksRaw.toIntOrNull()
                    if (expected == null || expected < 0 || legacyChunks.size != expected ||
                        !(0 until expected).all { it in legacyChunks }
                    ) {
                        chunkFetchError = "Android E2E inline observation chunks incomplete (declared=$declaredChunksRaw, received=${legacyChunks.keys.sorted()})"
                        null
                    } else {
                        (0 until expected).joinToString("") { legacyChunks[it].orEmpty() }
                    }
                }
            } else if (declaredChunksRaw != null) {
                val expected = declaredChunksRaw.toIntOrNull()
                if (expected == 0) {
                    ""
                } else {
                    chunkFetchError = "Android E2E inline observation chunks missing (declared=$declaredChunksRaw, received=[])"
                    null
                }
            } else {
                null
            }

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
                clearDataMs = clearDataMs,
                instrumentMs = instrumentMs,
                traceFetchError = chunkFetchError,
            )
        }
    }
}
