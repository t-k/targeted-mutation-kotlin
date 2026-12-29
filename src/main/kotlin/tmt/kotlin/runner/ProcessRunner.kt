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
    val outputBeforeTermination: String? = null,
)

/**
 * Executes external commands with bounded timeouts, concurrent stream draining,
 * and full descendant process cleanup on timeout.
 */
object ProcessRunner {
    // The launcher must exec in place so that the group ID is exactly the PID returned by start().
    // macOS ships Perl but no setsid executable. Pass arguments directly, never via a shell.
    private val groupLauncher = when {
        File.separatorChar != '/' -> emptyList()
        File("/usr/bin/setsid").canExecute() -> listOf("/usr/bin/setsid", "--")
        File("/usr/bin/perl").canExecute() -> listOf("/usr/bin/perl", "-e",
            "setpgrp(0, 0) or die \$!; exec { \$ARGV[0] } @ARGV or die \$!", "--")
        else -> emptyList()
    }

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
        val pb = ProcessBuilder(groupLauncher + command)
            .directory(workingDir)
        pb.environment().putAll(env)

        val process = ActiveResourceRegistry.startProcess(pb, ownGroup = groupLauncher.isNotEmpty())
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
            var beforeTermination: String? = null
            if (!finished) {
                beforeTermination = stdoutBuf.toString(Charsets.UTF_8) + "\n" + stderrBuf.toString(Charsets.UTF_8)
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
                outputBeforeTermination = beforeTermination,
            )
        } catch (interrupted: InterruptedException) {
            try {
                terminateProcessTree(process, killGraceSeconds)
            } finally {
                Thread.currentThread().interrupt()
            }
            throw interrupted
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
    private fun terminateProcessTree(process: Process, killGraceSeconds: Long): Boolean =
        terminateProcessTrees(listOf(process.toHandle()), TimeUnit.SECONDS.toMillis(killGraceSeconds), 2_000L,
            if (groupLauncher.isEmpty()) emptySet() else setOf(process.pid()))

    // A TERM handler can fork and exit between two descendant walks. Only search the dedicated
    // groups of processes we launched, and signal individual handles (never the caller's group).
    private fun groupMembers(groups: Set<Long>): List<ProcessHandle> {
        val ps = ProcessBuilder("/bin/ps", "-axo", "pid=,pgid=").redirectError(ProcessBuilder.Redirect.DISCARD).start()
        try {
            val separator = Regex("\\s+")
            return ps.inputStream.bufferedReader().useLines { lines ->
                lines.mapNotNull { line ->
                    val fields = line.trim().split(separator, limit = 2)
                    if (fields.getOrNull(1)?.toLongOrNull() !in groups) return@mapNotNull null
                    val pid = fields.first().toLongOrNull() ?: return@mapNotNull null
                    ProcessHandle.of(pid).orElse(null)
                }.toList()
            }
        } finally {
            if (ps.isAlive) ps.destroyForcibly()
        }
    }

    internal fun terminateProcessTrees(
        roots: List<ProcessHandle>, graceMs: Long, killWaitMs: Long, groups: Set<Long> = emptySet(),
    ): Boolean {
        val tree = roots.toMutableSet()
        var interrupted = false
        fun refresh(escalating: Boolean) {
            val covered = mutableSetOf<ProcessHandle>()
            for (handle in tree.toList()) {
                if (handle in covered || !handle.isAlive) continue
                runCatching {
                    handle.descendants().use { descendants ->
                        descendants.forEach { child ->
                            covered.add(child)
                            tree.add(child)
                        }
                    }
                }
            }
            tree.removeIf { !it.isAlive }
            if (groups.isNotEmpty() && (tree.isEmpty() || escalating)) {
                runCatching { tree.addAll(groupMembers(groups)) }.onFailure {
                    System.err.println("[tmt] Could not check process groups after termination: ${it.message}")
                }
            }
        }
        fun signalAndWait(force: Boolean, millis: Long) {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis.coerceAtLeast(0L))
            val signalled = mutableSetOf<ProcessHandle>()
            while (true) {
                refresh(escalating = force && signalled.isEmpty())
                if (tree.isEmpty()) return
                for (handle in tree.reversed()) {
                    if (signalled.add(handle)) runCatching {
                        if (force) handle.destroyForcibly() else handle.destroy()
                    }
                }
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0L) return
                try {
                    Thread.sleep(TimeUnit.NANOSECONDS.toMillis(remaining).coerceIn(1L, 25L))
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
        }
        try {
            signalAndWait(false, graceMs)
            if (tree.isEmpty()) return false
            signalAndWait(true, killWaitMs)
            ActiveResourceRegistry.retainSurvivors(tree.filter { it.isAlive })
            return true
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }
}
