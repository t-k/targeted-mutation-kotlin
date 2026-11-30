package tmt.kotlin.runner

import tmt.kotlin.ast.ProbeInstrumenter
import java.io.BufferedReader
import java.io.Closeable
import java.io.File
import java.io.InputStreamReader
import java.io.PrintWriter
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

data class WorkerReplayResult(
    val executedCount: Int,
    val failedCount: Int,
    val activated: Boolean,
    val infected: Boolean,
    val flippedTests: List<String>,
    val failedTests: List<String> = emptyList(),
    val timedOut: Boolean = false,
    val forcedKill: Boolean = false,
    val exitCode: Int? = null,
    val lastTest: String? = null,
    val previousMutantId: String? = null,
    val workerBroken: Boolean = false,
    val error: String? = null,
    val durationMs: Long = 0L,
)

/**
 * Manages a pool of persistent in-process JUnit Platform JVM workers running directly on the
 * project's compiled test classpath, eliminating per-mutant Gradle overhead.
 *
 * - Drains worker stderr asynchronously so log output never fills the pipe and stalls replay.
 * - Tracks all spawned workers (including replacements after timeouts) for guaranteed cleanup.
 * - Captures exit code, POSIX signal, stderr tail, and last running test on unexpected worker crashes.
 * - Cleans up already-started workers if pool initialization fails mid-way.
 */
class PersistentWorkerPool(
    private val workingDir: File,
    private val classpath: String,
    private val workerCount: Int,
    private val javaExecutable: String = defaultJavaExecutable(),
    private val killGraceSeconds: Long = 5L,
    private val jvmArgs: List<String> = emptyList(),
) : Closeable {
    private val workers = ArrayBlockingQueue<WorkerHandle>(maxOf(1, workerCount))
    private val allHandles = CopyOnWriteArrayList<WorkerHandle>()
    private val ioExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "tmt-worker-io").apply { isDaemon = true }
    }

    init {
        val count = maxOf(1, workerCount)
        try {
            // Spawn workers in parallel to minimize startup latency
            val futures = (0 until count).map {
                ioExecutor.submit(Callable { spawnWorker() })
            }
            for (f in futures) {
                workers.put(f.get())
            }
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    fun runTrace(
        obsFile: File,
        testClasses: List<String>,
        timeoutSeconds: Long,
    ): Pair<Int, Int> {
        val handle = workers.take()
        try {
            return handle.executeTrace(obsFile, testClasses, timeoutSeconds, ioExecutor)
        } finally {
            workers.put(handle)
        }
    }

    fun replay(
        siteId: Int,
        mutantSpec: String,
        targetClasses: List<String>,
        timeoutSeconds: Long,
        mutantId: String = "",
        onAbnormalExit: ((reason: String, lastTest: String?) -> Unit)? = null,
        onFailedTrial: ((outcome: String, lastTest: String?) -> Unit)? = null,
    ): WorkerReplayResult {
        if (targetClasses.isEmpty()) {
            return WorkerReplayResult(0, 0, activated = false, infected = false, flippedTests = emptyList(), error = "No target test classes")
        }
        var handle = workers.take()
        try {
            if (!handle.isAlive()) {
                retireWorker(handle)
                val respawned = runCatching { spawnWorker() }.getOrElse { err ->
                    return WorkerReplayResult(
                        0, 0, activated = false, infected = false, flippedTests = emptyList(),
                        error = "Worker respawn failed: ${err.message}",
                    )
                }
                handle = respawned
            }
            val result = handle.execute(siteId, mutantSpec, targetClasses, timeoutSeconds, ioExecutor, mutantId)
            val contaminated = result.failedCount > 0 && !result.activated
            if (result.timedOut || result.workerBroken || contaminated || !handle.isAlive()) {
                retireWorker(handle)
                // Run abnormal-exit cleanup BEFORE returning a replacement worker to the pool
                if (result.timedOut) {
                    val reason = if (result.forcedKill) "worker-forced-kill" else "worker-timeout"
                    onAbnormalExit?.invoke(reason, result.lastTest)
                    onFailedTrial?.invoke(if (result.forcedKill) "forced-kill" else "timeout", result.lastTest)
                } else if (result.workerBroken) {
                    onAbnormalExit?.invoke("worker-crash", result.lastTest)
                    onFailedTrial?.invoke("crash", result.lastTest)
                } else if (contaminated) {
                    onFailedTrial?.invoke("unactivated-failure", result.failedTests.firstOrNull() ?: result.lastTest)
                }
                val respawned = runCatching { spawnWorker() }.getOrNull()
                if (respawned != null) {
                    handle = respawned
                }
            } else if (result.failedCount > 0) {
                onFailedTrial?.invoke("killed", result.failedTests.firstOrNull() ?: result.lastTest)
            }
            return result
        } finally {
            workers.put(handle)
        }
    }

    private fun retireWorker(handle: WorkerHandle) {
        runCatching { handle.close() }
        allHandles.remove(handle)
    }

    override fun close() {
        for (h in allHandles) {
            runCatching { h.close() }
        }
        allHandles.clear()
        ioExecutor.shutdownNow()
    }

    private fun spawnWorker(): WorkerHandle {
        val pb = ProcessBuilder(buildWorkerCommand(javaExecutable, classpath, jvmArgs))
            .directory(workingDir)
        val process = ActiveResourceRegistry.startProcess(pb)
        val reader = BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8))
        val writer = PrintWriter(process.outputStream, true, Charsets.UTF_8)

        // Continuously drain stderr so verbose test logging cannot deadlock the worker pipe
        val errRing = StringBuilder()
        val stderrThread = thread(start = true, isDaemon = true, name = "tmt-worker-stderr") {
            try {
                val buf = CharArray(1024)
                val er = InputStreamReader(process.errorStream, Charsets.UTF_8)
                while (true) {
                    val n = er.read(buf)
                    if (n <= 0) break
                    synchronized(errRing) {
                        errRing.append(buf, 0, n)
                        if (errRing.length > 4096) {
                            errRing.delete(0, errRing.length - 4096)
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }

        val readyFuture: Future<String?> = ioExecutor.submit(Callable { reader.readLine() })
        val banner = try {
            readyFuture.get(30, TimeUnit.SECONDS)
        } catch (_: Throwable) {
            runCatching { process.destroyForcibly() }
            null
        }
        if (banner != "READY") {
            runCatching { process.destroyForcibly() }
            ActiveResourceRegistry.unregisterProcess(process)
            stderrThread.join(500)
            val errMsg = synchronized(errRing) { errRing.toString() }
            throw IllegalStateException("Persistent JUnit worker failed to initialize (banner=$banner): ${errMsg.take(500)}")
        }
        val handle = WorkerHandle(process, reader, writer, errRing, killGraceSeconds)
        allHandles.add(handle)
        return handle
    }

    private class WorkerHandle(
        private val process: Process,
        private val reader: BufferedReader,
        private val writer: PrintWriter,
        private val errRing: StringBuilder,
        private val killGraceSeconds: Long,
    ) : Closeable {
        private var lastMutantId: String? = null

        fun isAlive(): Boolean = process.isAlive

        private fun clearStderr() {
            synchronized(errRing) { errRing.setLength(0) }
        }

        private fun snapshotStderr(): String =
            synchronized(errRing) { errRing.toString().trim() }

        fun executeTrace(
            obsFile: File,
            targetClasses: List<String>,
            timeoutSeconds: Long,
            executor: java.util.concurrent.ExecutorService,
        ): Pair<Int, Int> {
            clearStderr()
            writer.println("TRACE\t${obsFile.absolutePath}\t${targetClasses.joinToString(",")}")
            val future = executor.submit(Callable {
                while (true) {
                    val line = reader.readLine() ?: return@Callable null
                    if (line.startsWith("TRACED\t") || line.startsWith("ERROR\t")) {
                        return@Callable line
                    }
                }
                @Suppress("UNREACHABLE_CODE")
                null
            })
            val line = try {
                future.get(timeoutSeconds, TimeUnit.SECONDS)
            } catch (_: TimeoutException) {
                future.cancel(true)
                terminate()
                throw IllegalStateException("In-process baseline trace timed out after ${timeoutSeconds}s (increase with --build-timeout <SEC>)")
            }
            if (line == null || line.startsWith("ERROR\t")) {
                throw IllegalStateException("In-process baseline trace failed: $line")
            }
            val p = line.split('\t')
            return (p.getOrNull(1)?.toIntOrNull() ?: 0) to (p.getOrNull(2)?.toIntOrNull() ?: 0)
        }

        fun execute(
            siteId: Int,
            mutantSpec: String,
            targetClasses: List<String>,
            timeoutSeconds: Long,
            executor: java.util.concurrent.ExecutorService,
            mutantId: String = "",
        ): WorkerReplayResult {
            val startNanos = System.nanoTime()
            fun elapsedMs(): Long = (System.nanoTime() - startNanos) / 1_000_000L
            clearStderr()
            val prevMutantId = lastMutantId
            lastMutantId = mutantId.ifBlank { null }
            val lastTestRef = AtomicReference<String?>(null)
            val req = "RUN\t$siteId\t$mutantSpec\t${targetClasses.joinToString(",")}"
            writer.println(req)
            val future = executor.submit(Callable {
                while (true) {
                    val line = reader.readLine() ?: return@Callable null
                    if (line.startsWith("RUNNING\t")) {
                        lastTestRef.set(line.removePrefix("RUNNING\t").trim().takeIf { it.isNotEmpty() })
                        continue
                    }
                    if (line.startsWith("RESULT\t") || line.startsWith("ERROR\t")) {
                        return@Callable line
                    }
                }
                @Suppress("UNREACHABLE_CODE")
                null
            })
            val line = try {
                future.get(timeoutSeconds, TimeUnit.SECONDS)
            } catch (_: TimeoutException) {
                future.cancel(true)
                val forced = terminate()
                return WorkerReplayResult(
                    0, 0, activated = true, infected = true, flippedTests = emptyList(),
                    timedOut = true, forcedKill = forced, lastTest = lastTestRef.get(),
                    previousMutantId = prevMutantId, durationMs = elapsedMs(),
                )
            } catch (t: Throwable) {
                terminate()
                return WorkerReplayResult(
                    0, 0, activated = false, infected = false, flippedTests = emptyList(),
                    lastTest = lastTestRef.get(), previousMutantId = prevMutantId,
                    workerBroken = true, error = t.message, durationMs = elapsedMs(),
                )
            }

            val lastTest = lastTestRef.get()
            if (line == null) {
                runCatching { process.waitFor(500, TimeUnit.MILLISECONDS) }
                val code = runCatching { process.exitValue() }.getOrNull()
                val errDetail = formatCrashReason(code, lastTest, snapshotStderr())
                return WorkerReplayResult(
                    0, 0, activated = false, infected = false, flippedTests = emptyList(),
                    exitCode = code, lastTest = lastTest, previousMutantId = prevMutantId,
                    workerBroken = true, error = errDetail, durationMs = elapsedMs(),
                )
            }
            if (line.startsWith("ERROR\t")) {
                val rawErr = line.removePrefix("ERROR\t")
                val suffix = if (lastTest != null) " (lastTest=$lastTest)" else ""
                return WorkerReplayResult(
                    0, 0, activated = false, infected = false, flippedTests = emptyList(),
                    lastTest = lastTest, previousMutantId = prevMutantId, workerBroken = true, error = "$rawErr$suffix",
                    durationMs = elapsedMs(),
                )
            }
            val p = line.split('\t')
            if (p.size < 6) {
                return WorkerReplayResult(
                    0, 0, activated = false, infected = false, flippedTests = emptyList(),
                    lastTest = lastTest, previousMutantId = prevMutantId, error = "Malformed worker reply: $line",
                    durationMs = elapsedMs(),
                )
            }
            return WorkerReplayResult(
                executedCount = p[1].toIntOrNull() ?: 0,
                failedCount = p[2].toIntOrNull() ?: 0,
                activated = p[3].toBoolean(),
                infected = p[4].toBoolean(),
                flippedTests = p[5].split(',').filter { it.isNotBlank() },
                failedTests = p.getOrNull(6).orEmpty().split(',').filter { it.isNotBlank() },
                lastTest = lastTest,
                previousMutantId = prevMutantId,
                durationMs = elapsedMs(),
            )
        }

        private fun terminate(): Boolean {
            var forced = false
            runCatching {
                val grace = killGraceSeconds.coerceAtLeast(0L)
                val h = process.toHandle()
                val descendants = h.descendants().toList()
                // Send SIGTERM first so JVM shutdown hooks / Testcontainers / DB pools can clean up
                descendants.forEach { runCatching { it.destroy() } }
                runCatching { h.destroy() }
                if (grace > 0L) {
                    val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(grace)
                    while (System.nanoTime() < deadlineNanos) {
                        if (!h.isAlive && descendants.none { it.isAlive }) break
                        val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()).coerceIn(1L, 50L)
                        if (h.isAlive) {
                            process.waitFor(remainingMs, TimeUnit.MILLISECONDS)
                        } else {
                            Thread.sleep(remainingMs)
                        }
                    }
                }
                val survivingDescendants = descendants.filter { it.isAlive }
                if (survivingDescendants.isNotEmpty()) {
                    forced = true
                    survivingDescendants.forEach { runCatching { it.destroyForcibly() } }
                }
                if (h.isAlive) {
                    forced = true
                    runCatching { h.destroyForcibly() }
                    process.waitFor(2, TimeUnit.SECONDS)
                }
            }.onFailure { forced = true }
            ActiveResourceRegistry.unregisterProcess(process)
            return forced
        }

        override fun close() {
            runCatching {
                if (process.isAlive) {
                    writer.println("QUIT")
                    if (!process.waitFor(1, TimeUnit.SECONDS)) {
                        terminate()
                    }
                }
            }
            ActiveResourceRegistry.unregisterProcess(process)
        }
    }

    companion object {
        internal fun buildWorkerCommand(
            javaExecutable: String,
            classpath: String,
            jvmArgs: List<String> = emptyList(),
        ): List<String> = buildList {
            add(javaExecutable)
            add("-XX:TieredStopAtLevel=1")
            addAll(jvmArgs)
            add("-cp")
            add(classpath)
            add(ProbeInstrumenter.WORKER_FQN)
        }

        internal fun decodeSignal(exitCode: Int): String? = when (exitCode) {
            129 -> "SIGHUP"
            130 -> "SIGINT"
            134 -> "SIGABRT"
            137 -> "SIGKILL"
            139 -> "SIGSEGV"
            143 -> "SIGTERM"
            else -> if (exitCode > 128 && exitCode <= 192) "SIG+${exitCode - 128}" else null
        }

        internal fun formatCrashReason(exitCode: Int?, lastTest: String?, stderr: String): String {
            val parts = mutableListOf<String>()
            if (exitCode != null) {
                val sig = decodeSignal(exitCode)
                parts.add(if (sig != null) "exit=$exitCode ($sig)" else "exit=$exitCode")
            }
            if (!lastTest.isNullOrBlank()) {
                parts.add("lastTest=$lastTest")
            }
            val stderrExcerpt = stderr.replace(Regex("\\s+"), " ").trim().take(240)
            if (stderrExcerpt.isNotEmpty()) {
                parts.add("stderr=$stderrExcerpt")
            }
            return if (parts.isEmpty()) {
                "Worker exited unexpectedly"
            } else {
                "Worker exited unexpectedly (${parts.joinToString(", ")})"
            }
        }

        fun defaultJavaExecutable(): String {
            val home = System.getProperty("java.home")
            val bin = File(home, if (System.getProperty("os.name").lowercase().contains("win")) "bin/java.exe" else "bin/java")
            return if (bin.isFile) bin.absolutePath else "java"
        }
    }
}
