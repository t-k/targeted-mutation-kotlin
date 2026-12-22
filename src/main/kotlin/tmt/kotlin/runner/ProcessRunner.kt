package tmt.kotlin.runner

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

enum class ProcessPhase {
    BUILD,
    TEST,
}

data class ProcessResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean,
    val durationMs: Long,
    val forcedKill: Boolean = false,
    val timeoutPhase: ProcessPhase? = null,
)

/**
 * Executes external commands with bounded timeouts, concurrent stream draining,
 * and full descendant process cleanup on timeout.
 */
object ProcessRunner {
    fun run(
        command: List<String>,
        workingDir: File,
        env: Map<String, String> = emptyMap(),
        timeoutSeconds: Long = 120L,
        killGraceSeconds: Long = 5L,
        phaseMarkerFile: File? = null,
        buildTimeoutSeconds: Long? = null,
    ): ProcessResult {
        val startNanos = System.nanoTime()
        val pb = ProcessBuilder(command)
            .directory(workingDir)
        pb.environment().putAll(env)

        val process = ActiveResourceRegistry.startProcess(pb)
        try {
            val stdoutBuf = ByteArrayOutputStream()
            val stderrBuf = ByteArrayOutputStream()

            val outThread = thread(start = true, isDaemon = true, name = "tmt-proc-stdout") {
                drain(process.inputStream, stdoutBuf)
            }
            val errThread = thread(start = true, isDaemon = true, name = "tmt-proc-stderr") {
                drain(process.errorStream, stderrBuf)
            }

            var finished = false
            var timeoutPhase: ProcessPhase? = null
            if (phaseMarkerFile != null && buildTimeoutSeconds != null) {
                val buildBudgetNanos = TimeUnit.SECONDS.toNanos(buildTimeoutSeconds.coerceAtLeast(1L))
                val testBudgetNanos = TimeUnit.SECONDS.toNanos(timeoutSeconds.coerceAtLeast(1L))
                var buildDeadlineNanos = startNanos + buildBudgetNanos
                var testDeadlineNanos: Long? = null
                var inTestPhase = false
                var lastMarkerText = ""
                val maxTotalDeadlineNanos = startNanos + TimeUnit.SECONDS.toNanos(
                    (buildTimeoutSeconds.coerceAtLeast(1L) * 2L + timeoutSeconds.coerceAtLeast(1L) * 4L)
                        .coerceAtLeast(buildTimeoutSeconds + timeoutSeconds),
                )
                while (true) {
                    if (process.waitFor(50L, TimeUnit.MILLISECONDS)) {
                        finished = true
                        break
                    }
                    val now = System.nanoTime()
                    if (phaseMarkerFile.isFile && phaseMarkerFile.length() > 0L) {
                        val content = runCatching { phaseMarkerFile.readText(Charsets.UTF_8).trim() }.getOrNull().orEmpty()
                        if (content.isNotEmpty() && content != lastMarkerText) {
                            lastMarkerText = content
                            if (content.startsWith("START\t") || content.startsWith("STARTED\t")) {
                                inTestPhase = true
                                testDeadlineNanos = minOf(now + testBudgetNanos, maxTotalDeadlineNanos)
                            } else if (content.startsWith("END\t")) {
                                // Test task finished; return to BUILD phase for any subsequent compile/finalizer tasks
                                inTestPhase = false
                                buildDeadlineNanos = minOf(now + buildBudgetNanos, maxTotalDeadlineNanos)
                            }
                        }
                    }
                    if (!inTestPhase) {
                        if (now >= buildDeadlineNanos) {
                            timeoutPhase = ProcessPhase.BUILD
                            break
                        }
                    } else {
                        if (now >= (testDeadlineNanos ?: buildDeadlineNanos)) {
                            timeoutPhase = ProcessPhase.TEST
                            break
                        }
                    }
                }
            } else {
                finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
                if (!finished) {
                    timeoutPhase = ProcessPhase.TEST
                }
            }
            var forcedKill = false
            if (!finished) {
                forcedKill = terminateProcessTree(process, killGraceSeconds)
            }

            outThread.join(2_000)
            errThread.join(2_000)

            val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
            return ProcessResult(
                exitCode = if (finished) process.exitValue() else -1,
                stdout = stdoutBuf.toString(Charsets.UTF_8),
                stderr = stderrBuf.toString(Charsets.UTF_8),
                timedOut = !finished,
                durationMs = elapsedMs,
                forcedKill = forcedKill,
                timeoutPhase = timeoutPhase,
            )
        } finally {
            ActiveResourceRegistry.unregisterProcess(process)
        }
    }

    private fun drain(stream: InputStream, out: ByteArrayOutputStream) {
        try {
            val buffer = ByteArray(8192)
            while (true) {
                val n = stream.read(buffer)
                if (n <= 0) break
                out.write(buffer, 0, n)
            }
        } catch (_: Throwable) {
            // Stream closed on termination
        }
    }

    /**
     * Terminates [process] and its descendants with SIGTERM first, waiting up to [killGraceSeconds],
     * then sends SIGKILL to any surviving processes. Returns `true` if forced SIGKILL was required.
     */
    private fun terminateProcessTree(process: Process, killGraceSeconds: Long): Boolean {
        var forced = false
        try {
            val grace = killGraceSeconds.coerceAtLeast(0L)
            val handle = process.toHandle()
            val descendants = handle.descendants().toList()
            descendants.forEach { runCatching { it.destroy() } }
            runCatching { handle.destroy() }
            if (grace > 0L) {
                val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(grace)
                while (System.nanoTime() < deadlineNanos) {
                    if (!handle.isAlive && descendants.none { it.isAlive }) break
                    val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()).coerceIn(1L, 50L)
                    if (handle.isAlive) {
                        process.waitFor(remainingMs, TimeUnit.MILLISECONDS)
                    } else {
                        Thread.sleep(remainingMs)
                    }
                }
            }
            // Force-kill any surviving descendants even if the parent already exited
            val survivingDescendants = descendants.filter { it.isAlive }
            if (survivingDescendants.isNotEmpty()) {
                forced = true
                survivingDescendants.forEach { runCatching { it.destroyForcibly() } }
            }
            if (handle.isAlive) {
                forced = true
                runCatching { handle.destroyForcibly() }
                process.waitFor(2, TimeUnit.SECONDS)
            }
        } catch (_: Throwable) {
            forced = true
            runCatching { process.destroyForcibly() }
        }
        return forced
    }
}
