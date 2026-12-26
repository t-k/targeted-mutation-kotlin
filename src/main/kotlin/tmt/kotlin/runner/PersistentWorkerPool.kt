package tmt.kotlin.runner

import tmt.kotlin.ast.ProbeInstrumenter
import java.io.BufferedReader
import java.io.Closeable
import java.io.File
import java.io.InputStreamReader
import java.io.PrintWriter
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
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
    val deterministicTimeout: Boolean = false,
    // Older workers supply no proof of agreement.
    val shadowDivergedMask: Long = -1L,
    val cancelled: Boolean = false,
)

/** [testClasses] are the requested classes that ran or skipped tests, in the requested order. */
internal data class WorkerTraceResult(
    val executedCount: Int,
    val failedCount: Int,
    val testClasses: List<String>,
    val executedTests: Set<String> = emptySet(),
    val legacyTests: Set<String> = executedTests,
)

/**
 * Manages a pool of pre-warmed, single-use JUnit Platform JVM workers running directly on the
 * project's compiled test classpath, eliminating per-mutant Gradle overhead while guaranteeing
 * fresh JVM isolation per trace/replay (no leaked `object`/static state across runs).
 *
 * - Uses per-process random nonce + sequence-numbered frames on the original FileDescriptor.out
 *   while isolating test `System.out`/`System.in`, preventing stdout/stdin protocol corruption.
 * - Retires every worker after a single trace or replay and asynchronously pre-warms a fresh
 *   replacement JVM in the background to hide startup latency.
 * - Drains worker stderr asynchronously so log output never fills the pipe and stalls replay.
 * - Tracks all spawned workers for guaranteed cleanup on close.
 */
class PersistentWorkerPool(
    private val workingDir: File,
    private val classpath: String,
    private val workerCount: Int,
    private val javaExecutable: String = defaultJavaExecutable(),
    private val killGraceSeconds: Long = 5L,
    private val jvmArgs: List<String> = emptyList(),
    private val envOverrides: Map<String, String> = emptyMap(),
    private val removedEnvKeys: Set<String> = emptySet(),
    private val testFramework: String = "auto",
    private val remainingTasks: AtomicInteger? = null,
    private val preloadClasses: List<String> = emptyList(),
    private val runtimeClasses: List<String> = emptyList(),
    allowWarmSpare: Boolean = true,
) : Closeable {
    private val maxWorkers = maxOf(1, workerCount)
    private val lifecycleLock = Object()
    private val concurrency = Semaphore(maxWorkers, true)
    private val warming = ArrayDeque<Future<WorkerHandle>>()
    private val live = AtomicInteger()
    private val capacity = if (allowWarmSpare) maxWorkers * 2 else maxWorkers
    private val preloadDisabled = AtomicBoolean(false)
    private val allHandles = ConcurrentHashMap.newKeySet<WorkerHandle>()
    private val spawningProcesses = LinkedHashSet<Process>()
    private val closed = AtomicBoolean(false)
    private val ioExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "tmt-worker-io").apply { isDaemon = true }
    }

    init {
        try {
            // Spawn initial fresh workers in parallel to minimize startup latency
            val initial = minOf(maxWorkers, remainingTasks?.get()?.coerceAtLeast(1) ?: maxWorkers)
            synchronized(lifecycleLock) {
                repeat(initial) { warming.addLast(checkNotNull(reserveSpawn())) }
            }
            for (future in warming) future.get()
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    private fun spawnReserved(): WorkerHandle = try {
        spawnWorker()
    } catch (failure: Throwable) {
        releaseSlot()
        throw failure
    }

    private fun releaseSlot() = synchronized(lifecycleLock) {
        live.decrementAndGet()
        if (!closed.get()) scheduleReplenish()
        lifecycleLock.notifyAll()
    }

    private fun acquireFreshWorker(): WorkerHandle {
        while (true) {
            val next = synchronized(lifecycleLock) {
                while (!closed.get() && warming.isEmpty() && live.get() >= capacity) {
                    lifecycleLock.wait()
                }
                check(!closed.get())
                warming.removeFirstOrNull() ?: checkNotNull(reserveSpawn())
            }
            val handle = try {
                next.get()
            } catch (interrupted: InterruptedException) {
                // A sibling task killed the mutant while this worker was still warming.
                synchronized(lifecycleLock) {
                    if (!closed.get()) {
                        warming.addFirst(next)
                        lifecycleLock.notifyAll()
                    }
                }
                throw interrupted
            }
            if (handle.isAlive()) {
                scheduleReplenish()
                return handle
            }
            retireWorker(handle)
        }
    }

    // Called under lifecycleLock. Reservations include startup, execution and retirement.
    private fun reserveSpawn(): Future<WorkerHandle>? {
        if (live.get() >= capacity) return null
        live.incrementAndGet()
        return ioExecutor.submit(Callable { spawnReserved() })
    }

    private fun scheduleReplenish() = synchronized(lifecycleLock) {
        if (!closed.get() && warming.size < minOf(maxWorkers, remainingTasks?.get() ?: maxWorkers)) {
            reserveSpawn()?.let { warming.addLast(it) }
            lifecycleLock.notifyAll()
        }
    }

    fun runTrace(
        obsFile: File,
        testClasses: List<String>,
        timeoutSeconds: Long,
    ): Pair<Int, Int> = runTraceDetailed(obsFile, testClasses, timeoutSeconds).let { it.executedCount to it.failedCount }

    internal fun runTraceDetailed(
        obsFile: File,
        testClasses: List<String>,
        timeoutSeconds: Long,
    ): WorkerTraceResult {
        concurrency.acquire()
        var handle: WorkerHandle? = null
        try {
            handle = acquireFreshWorker()
            return handle.executeTrace(obsFile, testClasses, timeoutSeconds, ioExecutor)
        } finally {
            // Always retire trace JVM so static/object state never leaks into subsequent replays
            handle?.let { retireWorker(it) }
            scheduleReplenish()
            concurrency.release()
        }
    }

    fun replay(
        siteId: Int,
        mutantSpec: String,
        targetClasses: List<String>,
        timeoutSeconds: Long,
        mutantId: String = "",
        onAbnormalExit: ((reason: String, lastTest: String?) -> Unit)? = null,
        hitLimit: Long = Long.MAX_VALUE,
        shadowSiblings: List<String> = emptyList(),
        onFailedTrial: ((outcome: String, lastTest: String?) -> Unit)? = null,
    ): WorkerReplayResult {
        if (targetClasses.isEmpty()) {
            return WorkerReplayResult(0, 0, activated = false, infected = false, flippedTests = emptyList(), error = "No target test classes")
        }
        concurrency.acquire()
        var handle: WorkerHandle? = null
        try {
            remainingTasks?.updateAndGet { maxOf(0, it - 1) }
            handle = runCatching { acquireFreshWorker() }.getOrElse { err ->
                if (err is InterruptedException) {
                    Thread.currentThread().interrupt()
                    return WorkerReplayResult(0, 0, false, false, emptyList(), cancelled = true)
                }
                return WorkerReplayResult(
                    0, 0, activated = false, infected = false, flippedTests = emptyList(),
                    workerBroken = true,
                    error = "Worker spawn failed: ${err.message}",
                )
            }
            val result = handle.execute(siteId, mutantSpec, targetClasses, timeoutSeconds, ioExecutor, mutantId, hitLimit, shadowSiblings)
            if (onAbnormalExit == null && onFailedTrial == null) return result
            val contaminated = result.failedCount > 0 && !result.activated
            if (result.timedOut) {
                retireWorker(handle)
                handle = null
                val reason = if (result.forcedKill) "worker-forced-kill" else "worker-timeout"
                onAbnormalExit?.invoke(reason, result.lastTest)
                onFailedTrial?.invoke(if (result.forcedKill) "forced-kill" else "timeout", result.lastTest)
            } else if (result.workerBroken) {
                retireWorker(handle)
                handle = null
                onAbnormalExit?.invoke("worker-crash", result.lastTest)
                onFailedTrial?.invoke("crash", result.lastTest)
            } else if (contaminated) {
                retireWorker(handle)
                handle = null
                onFailedTrial?.invoke("unactivated-failure", result.failedTests.firstOrNull() ?: result.lastTest)
            } else if (result.failedCount > 0) {
                retireWorker(handle)
                handle = null
                onFailedTrial?.invoke("killed", result.failedTests.firstOrNull() ?: result.lastTest)
            }
            return result
        } finally {
            // Always retire worker after replay so each candidate executes in a clean JVM
            val retiring = handle
            concurrency.release()
            if (retiring != null) {
                if (onAbnormalExit == null && onFailedTrial == null) {
                    runCatching { ioExecutor.execute { retireWorker(retiring) } }.onFailure { retireWorker(retiring) }
                } else retireWorker(retiring)
            }
            scheduleReplenish()
        }
    }

    private fun retireWorker(handle: WorkerHandle) {
        runCatching { handle.close() }
        if (allHandles.remove(handle)) {
            if (handle.isAlive()) handle.onExit { releaseSlot() } else releaseSlot()
        }
    }

    override fun close() {
        val handlesToClose: List<WorkerHandle>
        val procsToKill: List<Process>
        synchronized(lifecycleLock) {
            closed.set(true)
            lifecycleLock.notifyAll()
            warming.clear()
            handlesToClose = allHandles.toList()
            allHandles.clear()
            procsToKill = spawningProcesses.toList()
            spawningProcesses.clear()
        }
        for (h in handlesToClose) {
            runCatching { h.close() }
        }
        for (p in procsToKill) {
            runCatching {
                p.toHandle().descendants().forEach { d -> runCatching { d.destroyForcibly() } }
                p.destroyForcibly()
            }
            unregisterAfterExit(p)
        }
        ioExecutor.shutdownNow()
    }

    private fun spawnWorker(): WorkerHandle {
        if (closed.get()) {
            throw IllegalStateException("Worker pool is closed")
        }
        val nonce = generateNonce()
        val pb = ProcessBuilder(buildWorkerCommand(javaExecutable, classpath, jvmArgs))
            .directory(workingDir)
        val env = pb.environment()
        for (k in removedEnvKeys) {
            env.remove(k)
        }
        env.putAll(envOverrides)
        env["TMT_KOTLIN_RUNTIME_CLASSES"] = runtimeClasses.joinToString(",")
        val preload = if (preloadDisabled.get()) emptyList() else preloadClasses
        env["TMT_KOTLIN_PRELOAD_CLASSES"] = encodeClassNames(preload).takeIf { it.length < 100_000 }.orEmpty()
        env["TMT_KOTLIN_TEST_FRAMEWORK"] = testFramework
        env["TMT_KOTLIN_WORKER_NONCE"] = nonce
        val process = ActiveResourceRegistry.startProcess(pb)
        val registered = synchronized(lifecycleLock) {
            if (closed.get()) false else {
                spawningProcesses.add(process)
                true
            }
        }
        if (!registered) {
            runCatching { process.destroyForcibly().waitFor() }
            unregisterAfterExit(process)
            throw IllegalStateException("Worker pool closed during spawn")
        }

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

        val readyFrame: ParsedFrame? = try {
            val readyFuture: Future<ParsedFrame?> = ioExecutor.submit(Callable {
                readUntilFrame(reader, nonce, expectedSeq = 0L, acceptedTypes = setOf("READY", "READY_POLLUTED"))
            })
            try {
                readyFuture.get(30, TimeUnit.SECONDS)
            } catch (_: Throwable) {
                readyFuture.cancel(true)
                null
            }
        } catch (_: Throwable) {
            null
        }
        if (readyFrame == null || readyFrame.type != "READY") {
            synchronized(lifecycleLock) { spawningProcesses.remove(process) }
            runCatching {
                process.toHandle().descendants().forEach { d -> runCatching { d.destroyForcibly() } }
                process.destroyForcibly().waitFor()
            }
            unregisterAfterExit(process)
            stderrThread.join(500)
            if (readyFrame?.type == "READY_POLLUTED" && preload.isNotEmpty() && !process.isAlive) {
                preloadDisabled.set(true)
                return spawnWorker()
            }
            val errMsg = synchronized(errRing) { errRing.toString() }
            throw IllegalStateException("Persistent JUnit worker failed to initialize (frame=$readyFrame): ${errMsg.take(500)}")
        }
        val handle = WorkerHandle(process, reader, writer, errRing, killGraceSeconds, nonce)
        val kept = synchronized(lifecycleLock) {
            spawningProcesses.remove(process)
            if (closed.get()) false else {
                allHandles.add(handle)
                true
            }
        }
        if (!kept) {
            runCatching { handle.close() }
            throw IllegalStateException("Worker pool closed during spawn")
        }
        return handle
    }

    internal data class ParsedFrame(
        val seq: Long,
        val type: String,
        val payload: String,
    )

    private class WorkerHandle(
        private val process: Process,
        private val reader: BufferedReader,
        private val writer: PrintWriter,
        private val errRing: StringBuilder,
        private val killGraceSeconds: Long,
        private val nonce: String,
    ) : Closeable {
        private val seqCounter = AtomicLong(0L)
        private var lastMutantId: String? = null

        fun isAlive(): Boolean = process.isAlive
        fun onExit(action: () -> Unit) { process.onExit().thenRun(action) }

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
        ): WorkerTraceResult {
            clearStderr()
            val seq = seqCounter.incrementAndGet()
            val future = executor.submit(Callable {
                writer.println("TRACE\t$seq\t${obsFile.absolutePath}\t${encodeClassNames(targetClasses)}")
                readUntilFrame(reader, nonce, expectedSeq = seq, acceptedTypes = setOf("TRACED", "ERROR"))
            })
            val frame = try {
                future.get(timeoutSeconds, TimeUnit.SECONDS)
            } catch (_: TimeoutException) {
                future.cancel(true)
                terminate()
                throw IllegalStateException("In-process baseline trace timed out after ${timeoutSeconds}s (increase with --build-timeout <SEC>)")
            }
            if (frame == null) {
                throw IllegalStateException("In-process baseline trace failed: unexpected EOF (${snapshotStderr().take(300)})")
            }
            if (frame.type == "ERROR") {
                val msg = decodeBase64Url(frame.payload) ?: frame.payload
                throw IllegalStateException("In-process baseline trace failed: $msg")
            }
            val p = frame.payload.split('\t')
            val execCount = p.getOrNull(0)?.toIntOrNull()
                ?: throw IllegalStateException("Malformed TRACED frame: ${frame.payload}")
            val failCount = p.getOrNull(1)?.toIntOrNull()
                ?: throw IllegalStateException("Malformed TRACED frame: ${frame.payload}")
            val testClasses = p.getOrNull(2)?.let(::decodeClassNames)
                ?: throw IllegalStateException("Malformed TRACED frame: ${frame.payload}")
            val executedTests = p.getOrNull(3)?.let {
                requireNotNull(decodeClassNames(it)) { "Malformed TRACED inventory" }.toSet()
            }.orEmpty()
            val legacy = p.getOrNull(4)?.let {
                requireNotNull(decodeClassNames(it)) { "Malformed TRACED legacy inventory" }.toSet()
            } ?: executedTests
            return WorkerTraceResult(execCount, failCount, testClasses, executedTests, legacy)
        }

        fun execute(
            siteId: Int,
            mutantSpec: String,
            targetClasses: List<String>,
            timeoutSeconds: Long,
            executor: java.util.concurrent.ExecutorService,
            mutantId: String = "",
            hitLimit: Long,
            shadowSiblings: List<String>,
        ): WorkerReplayResult {
            val startNanos = System.nanoTime()
            fun elapsedMs(): Long = (System.nanoTime() - startNanos) / 1_000_000L
            clearStderr()
            val seq = seqCounter.incrementAndGet()
            val prevMutantId = lastMutantId
            lastMutantId = mutantId.ifBlank { null }
            val lastTestRef = AtomicReference<String?>(null)
            val req = "RUN\t$seq\t$siteId\t$mutantSpec\t${encodeClassNames(targetClasses)}\t$hitLimit" +
                if (shadowSiblings.isEmpty()) "" else "\t" + shadowSiblings.take(63).joinToString(",")
            val future = executor.submit(Callable {
                writer.println(req)
                readUntilFrame(
                    reader = reader,
                    nonce = nonce,
                    expectedSeq = seq,
                    acceptedTypes = setOf("RESULT", "ERROR", "LIMIT"),
                    onRunning = { runningPayload ->
                        val decoded = decodeBase64Url(runningPayload)?.trim()
                        if (!decoded.isNullOrEmpty()) {
                            lastTestRef.set(decoded)
                        }
                    },
                )
            })
            val frame = try {
                future.get(timeoutSeconds, TimeUnit.SECONDS)
            } catch (_: TimeoutException) {
                future.cancel(true)
                val forced = terminate()
                return WorkerReplayResult(
                    0, 0, activated = true, infected = true, flippedTests = emptyList(),
                    timedOut = true, forcedKill = forced, lastTest = lastTestRef.get(),
                    previousMutantId = prevMutantId, durationMs = elapsedMs(),
                )
            } catch (_: InterruptedException) {
                future.cancel(true)
                terminate()
                Thread.currentThread().interrupt()
                return WorkerReplayResult(0, 0, false, false, emptyList(), cancelled = true, durationMs = elapsedMs())
            } catch (t: Throwable) {
                terminate()
                return WorkerReplayResult(
                    0, 0, activated = false, infected = false, flippedTests = emptyList(),
                    lastTest = lastTestRef.get(), previousMutantId = prevMutantId,
                    workerBroken = true, error = t.message, durationMs = elapsedMs(),
                )
            }

            val lastTest = lastTestRef.get()
            if (frame?.type == "LIMIT") {
                return WorkerReplayResult(0, 0, true, true, emptyList(), timedOut = true,
                    deterministicTimeout = true, lastTest = lastTest, durationMs = elapsedMs())
            }
            if (frame == null) {
                runCatching { process.waitFor(500, TimeUnit.MILLISECONDS) }
                val code = runCatching { process.exitValue() }.getOrNull()
                val errDetail = formatCrashReason(code, lastTest, snapshotStderr())
                return WorkerReplayResult(
                    0, 0, activated = false, infected = false, flippedTests = emptyList(),
                    exitCode = code, lastTest = lastTest, previousMutantId = prevMutantId,
                    workerBroken = true, error = errDetail, durationMs = elapsedMs(),
                )
            }
            if (frame.type == "ERROR") {
                val rawErr = decodeBase64Url(frame.payload) ?: frame.payload
                val suffix = if (lastTest != null) " (lastTest=$lastTest)" else ""
                return WorkerReplayResult(
                    0, 0, activated = false, infected = false, flippedTests = emptyList(),
                    lastTest = lastTest, previousMutantId = prevMutantId, workerBroken = true, error = "$rawErr$suffix",
                    durationMs = elapsedMs(),
                )
            }
            val p = frame.payload.split('\t')
            val execCount = p.getOrNull(0)?.toIntOrNull()
            val failCount = p.getOrNull(1)?.toIntOrNull()
            val activated = p.getOrNull(2)?.toBooleanStrictOrNull()
            val infected = p.getOrNull(3)?.toBooleanStrictOrNull()
            val flippedRaw = p.getOrNull(4)?.let { decodeBase64Url(it) }
            val failedRaw = p.getOrNull(5)?.let { decodeBase64Url(it) }
            if (p.size < 6 || execCount == null || failCount == null || activated == null || infected == null || flippedRaw == null || failedRaw == null) {
                return WorkerReplayResult(
                    0, 0, activated = false, infected = false, flippedTests = emptyList(),
                    lastTest = lastTest, previousMutantId = prevMutantId,
                    workerBroken = true,
                    error = "Malformed worker reply: ${frame.payload.take(200)}",
                    durationMs = elapsedMs(),
                )
            }
            return WorkerReplayResult(
                executedCount = execCount,
                failedCount = failCount,
                shadowDivergedMask = p.getOrNull(6)?.toLongOrNull()?.takeIf { it >= 0L } ?: -1L,
                activated = activated,
                infected = infected,
                flippedTests = flippedRaw.split(',').filter { it.isNotBlank() },
                failedTests = failedRaw.split(',').filter { it.isNotBlank() },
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
                try {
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
                } catch (_: InterruptedException) {
                    forced = true
                    descendants.forEach { runCatching { it.destroyForcibly() } }
                    runCatching { h.destroyForcibly() }
                    Thread.currentThread().interrupt()
                    return@runCatching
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
            }.onFailure {
                forced = true
                process.destroyForcibly()
                if (it is InterruptedException) Thread.currentThread().interrupt()
            }
            if (!process.isAlive) ActiveResourceRegistry.unregisterProcess(process)
            return forced
        }

        @Synchronized override fun close() {
            try {
                if (process.isAlive) {
                    writer.println("QUIT")
                    if (!process.waitFor(1, TimeUnit.SECONDS)) {
                        terminate()
                    }
                }
            } catch (_: InterruptedException) {
                terminate()
                Thread.currentThread().interrupt()
            } finally {
                unregisterAfterExit(process)
            }
        }
    }

    companion object {
        private fun unregisterAfterExit(process: Process) {
            if (!process.isAlive) ActiveResourceRegistry.unregisterProcess(process)
            else process.onExit().thenRun { ActiveResourceRegistry.unregisterProcess(process) }
        }

        private val secureRandom = SecureRandom()

        private fun generateNonce(): String {
            val bytes = ByteArray(16)
            secureRandom.nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }

        internal fun decodeBase64Url(encoded: String): String? {
            if (encoded.isEmpty()) return ""
            return runCatching {
                String(Base64.getUrlDecoder().decode(encoded), Charsets.UTF_8)
            }.getOrNull()
        }

        /** Kotlin class names may contain commas and spaces, so every name is encoded before joining. */
        internal fun encodeClassNames(classNames: List<String>): String {
            val encoder = Base64.getUrlEncoder().withoutPadding()
            return classNames.joinToString(",") { encoder.encodeToString(it.toByteArray(Charsets.UTF_8)) }
        }

        /** Returns null when any entry is malformed. */
        internal fun decodeClassNames(encoded: String): List<String>? {
            val entries = encoded.split(',').filter { it.isNotEmpty() }
            return entries.mapNotNull(::decodeBase64Url).takeIf { it.size == entries.size }
        }

        internal fun parseFrameFromLine(line: String, nonce: String): ParsedFrame? {
            val marker = "@@TMT:$nonce:"
            val idx = line.indexOf(marker)
            if (idx < 0) return null
            val rest = line.substring(idx + marker.length)
            val c1 = rest.indexOf(':')
            if (c1 <= 0) return null
            val seq = rest.substring(0, c1).toLongOrNull() ?: return null
            val c2 = rest.indexOf(':', c1 + 1)
            if (c2 <= c1 + 1) return null
            val type = rest.substring(c1 + 1, c2)
            val payload = rest.substring(c2 + 1)
            return ParsedFrame(seq = seq, type = type, payload = payload)
        }

        private fun readUntilFrame(
            reader: BufferedReader,
            nonce: String,
            expectedSeq: Long,
            acceptedTypes: Set<String>,
            onRunning: ((String) -> Unit)? = null,
        ): ParsedFrame? {
            while (true) {
                val line = reader.readLine() ?: return null
                val frame = parseFrameFromLine(line, nonce) ?: continue
                if (frame.seq != expectedSeq) continue
                if (frame.type == "RUNNING" && onRunning != null) {
                    onRunning(frame.payload)
                    continue
                }
                if (frame.type in acceptedTypes) {
                    return frame
                }
            }
        }

        internal fun buildWorkerCommand(
            javaExecutable: String,
            classpath: String,
            jvmArgs: List<String> = emptyList(),
        ): List<String> = buildList {
            add(javaExecutable)
            add("-XX:TieredStopAtLevel=1")
            val hasAssertionFlag = jvmArgs.any {
                it == "-ea" || it == "-enableassertions" || it == "-da" || it == "-disableassertions"
            }
            if (!hasAssertionFlag) {
                add("-ea")
            }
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
