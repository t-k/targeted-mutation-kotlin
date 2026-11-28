package tmt.kotlin.runner

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

data class ProcessResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean,
    val durationMs: Long,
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
    ): ProcessResult {
        val startNanos = System.nanoTime()
        val pb = ProcessBuilder(command)
            .directory(workingDir)
        pb.environment().putAll(env)

        val process = pb.start()
        val stdoutBuf = ByteArrayOutputStream()
        val stderrBuf = ByteArrayOutputStream()

        val outThread = thread(start = true, isDaemon = true, name = "tmt-proc-stdout") {
            drain(process.inputStream, stdoutBuf)
        }
        val errThread = thread(start = true, isDaemon = true, name = "tmt-proc-stderr") {
            drain(process.errorStream, stderrBuf)
        }

        val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!finished) {
            terminateProcessTree(process, killGraceSeconds)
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
        )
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

    private fun terminateProcessTree(process: Process, killGraceSeconds: Long) {
        try {
            val grace = killGraceSeconds.coerceAtLeast(0L)
            val handle = process.toHandle()
            val descendants = handle.descendants().toList()
            descendants.forEach { runCatching { it.destroy() } }
            runCatching { handle.destroy() }
            if (grace > 0L) {
                process.waitFor(grace, TimeUnit.SECONDS)
            }
            // Force-kill any surviving descendants even if the parent already exited
            descendants.filter { it.isAlive }.forEach { runCatching { it.destroyForcibly() } }
            if (handle.isAlive) {
                runCatching { handle.destroyForcibly() }
                process.waitFor(2, TimeUnit.SECONDS)
            }
        } catch (_: Throwable) {
            runCatching { process.destroyForcibly() }
        }
    }
}
