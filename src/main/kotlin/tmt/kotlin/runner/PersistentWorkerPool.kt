package tmt.kotlin.runner

import tmt.kotlin.ast.ProbeInstrumenter
import java.io.BufferedReader
import java.io.Closeable
import java.io.File
import java.io.InputStreamReader
import java.io.PrintWriter
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

data class WorkerReplayResult(
    val executedCount: Int,
    val failedCount: Int,
    val activated: Boolean,
    val infected: Boolean,
    val flippedTests: List<String>,
    val timedOut: Boolean = false,
    val error: String? = null,
)

/**
 * Manages a pool of persistent in-process JUnit Platform JVM workers running directly on the
 * project's compiled test classpath, eliminating per-mutant Gradle overhead (100x-500x faster).
 *
 * Each worker executes only the test classes relevant to the mutated site (`targetClasses`)
 * and is automatically recycled if a mutant triggers a timeout or JVM crash.
 */
class PersistentWorkerPool(
    private val workingDir: File,
    private val classpath: String,
    private val workerCount: Int,
    private val javaExecutable: String = defaultJavaExecutable(),
) : Closeable {
    private val workers = ArrayBlockingQueue<WorkerHandle>(maxOf(1, workerCount))
    private val allHandles = mutableListOf<WorkerHandle>()
    private val ioExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "tmt-worker-io").apply { isDaemon = true }
    }

    init {
        val count = maxOf(1, workerCount)
        for (i in 0 until count) {
            val handle = spawnWorker()
            allHandles.add(handle)
            workers.put(handle)
        }
    }

    fun replay(
        siteId: Int,
        mutantSpec: String,
        targetClasses: List<String>,
        timeoutSeconds: Long,
    ): WorkerReplayResult {
        if (targetClasses.isEmpty()) {
            return WorkerReplayResult(0, 0, activated = false, infected = false, flippedTests = emptyList(), error = "No target test classes")
        }
        var handle = workers.take()
        try {
            if (!handle.isAlive()) {
                handle.close()
                handle = spawnWorker()
            }
            val result = handle.execute(siteId, mutantSpec, targetClasses, timeoutSeconds, ioExecutor)
            if (result.timedOut || !handle.isAlive()) {
                handle.close()
                handle = spawnWorker()
            }
            return result
        } finally {
            workers.put(handle)
        }
    }

    override fun close() {
        for (h in allHandles) {
            runCatching { h.close() }
        }
        ioExecutor.shutdownNow()
    }

    private fun spawnWorker(): WorkerHandle {
        val pb = ProcessBuilder(
            javaExecutable,
            "-cp",
            classpath,
            ProbeInstrumenter.WORKER_FQN,
        ).directory(workingDir)
        val process = pb.start()
        val reader = BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8))
        val writer = PrintWriter(process.outputStream, true, Charsets.UTF_8)

        // Wait for READY banner
        val readyFuture: Future<String?> = ioExecutor.submit(Callable { reader.readLine() })
        val banner = try {
            readyFuture.get(30, TimeUnit.SECONDS)
        } catch (_: Throwable) {
            runCatching { process.destroyForcibly() }
            null
        }
        if (banner != "READY") {
            val err = runCatching { process.errorStream.readAllBytes().toString(Charsets.UTF_8) }.getOrDefault("")
            runCatching { process.destroyForcibly() }
            throw IllegalStateException("Persistent JUnit worker failed to initialize (banner=$banner): ${err.take(500)}")
        }
        return WorkerHandle(process, reader, writer)
    }

    private class WorkerHandle(
        private val process: Process,
        private val reader: BufferedReader,
        private val writer: PrintWriter,
    ) : Closeable {
        fun isAlive(): Boolean = process.isAlive

        fun execute(
            siteId: Int,
            mutantSpec: String,
            targetClasses: List<String>,
            timeoutSeconds: Long,
            executor: java.util.concurrent.ExecutorService,
        ): WorkerReplayResult {
            val req = "RUN\t$siteId\t$mutantSpec\t${targetClasses.joinToString(",")}"
            writer.println(req)
            val future = executor.submit(Callable {
                while (true) {
                    val line = reader.readLine() ?: return@Callable null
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
                terminate()
                return WorkerReplayResult(0, 0, activated = true, infected = true, flippedTests = emptyList(), timedOut = true)
            } catch (t: Throwable) {
                terminate()
                return WorkerReplayResult(0, 0, activated = false, infected = false, flippedTests = emptyList(), error = t.message)
            }

            if (line == null) {
                return WorkerReplayResult(0, 0, activated = false, infected = false, flippedTests = emptyList(), error = "Worker exited unexpectedly")
            }
            if (line.startsWith("ERROR\t")) {
                return WorkerReplayResult(0, 0, activated = false, infected = false, flippedTests = emptyList(), error = line.removePrefix("ERROR\t"))
            }
            val p = line.split('\t')
            if (p.size < 6) {
                return WorkerReplayResult(0, 0, activated = false, infected = false, flippedTests = emptyList(), error = "Malformed worker reply: $line")
            }
            return WorkerReplayResult(
                executedCount = p[1].toIntOrNull() ?: 0,
                failedCount = p[2].toIntOrNull() ?: 0,
                activated = p[3].toBoolean(),
                infected = p[4].toBoolean(),
                flippedTests = p[5].split(',').filter { it.isNotBlank() },
            )
        }

        private fun terminate() {
            runCatching {
                val h = process.toHandle()
                h.descendants().forEach { runCatching { it.destroyForcibly() } }
                h.destroyForcibly()
            }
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
        }
    }

    companion object {
        fun defaultJavaExecutable(): String {
            val home = System.getProperty("java.home")
            val bin = File(home, if (System.getProperty("os.name").lowercase().contains("win")) "bin/java.exe" else "bin/java")
            return if (bin.isFile) bin.absolutePath else "java"
        }
    }
}
