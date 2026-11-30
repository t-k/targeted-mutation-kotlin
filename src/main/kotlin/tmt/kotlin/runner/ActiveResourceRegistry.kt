package tmt.kotlin.runner

import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.TimeUnit

/**
 * Tracks active child processes and ephemeral snapshots so a SIGTERM/SIGINT shutdown hook
 * can terminate in-flight Gradle/worker/adb subprocesses and reclaim temporary directories
 * cleanly instead of leaving orphans behind.
 *
 * Process launch ([startProcess]) and snapshot registration ([createAndRegisterSnapshot]) are
 * synchronized against [markShuttingDown] and [cleanupAllOnShutdown] so no resource can be
 * created in a window missed by shutdown cleanup.
 */
object ActiveResourceRegistry {
    private val lock = Any()
    private val activeProcesses: MutableSet<Process> = Collections.newSetFromMap(IdentityHashMap())
    private val activeSnapshots: MutableSet<WorkspaceSnapshot> = Collections.newSetFromMap(IdentityHashMap())
    @Volatile
    private var shuttingDown: Boolean = false

    fun isShuttingDown(): Boolean = shuttingDown

    fun markShuttingDown() {
        synchronized(lock) {
            shuttingDown = true
        }
    }

    /**
     * Atomically checks shutdown state, starts [pb], and registers the resulting [Process].
     */
    fun startProcess(pb: ProcessBuilder): Process = synchronized(lock) {
        if (shuttingDown) {
            throw IllegalStateException("Process launch rejected because shutdown is in progress")
        }
        val process = pb.start()
        activeProcesses.add(process)
        process
    }

    /**
     * Registers an already-started [process] for shutdown tracking. If shutdown has already started,
     * immediately terminates [process] and its descendants and throws [IllegalStateException].
     */
    fun registerProcess(process: Process) {
        val rejected = synchronized(lock) {
            if (shuttingDown) {
                true
            } else {
                activeProcesses.add(process)
                false
            }
        }
        if (rejected) {
            forceTerminateProcessTree(process)
            throw IllegalStateException("Process launch rejected because shutdown is in progress")
        }
    }

    fun unregisterProcess(process: Process) {
        synchronized(lock) {
            activeProcesses.remove(process)
        }
    }

    /**
     * Atomically checks shutdown state, creates the ephemeral snapshot directory via [creator],
     * and registers the snapshot before any file copying begins.
     */
    fun createAndRegisterSnapshot(creator: () -> WorkspaceSnapshot): WorkspaceSnapshot = synchronized(lock) {
        if (shuttingDown) {
            throw IllegalStateException("Snapshot creation rejected because shutdown is in progress")
        }
        val snapshot = creator()
        activeSnapshots.add(snapshot)
        snapshot
    }

    fun registerSnapshot(snapshot: WorkspaceSnapshot) {
        val rejected = synchronized(lock) {
            if (shuttingDown) {
                true
            } else {
                activeSnapshots.add(snapshot)
                false
            }
        }
        if (rejected) {
            runCatching { snapshot.close() }
            throw IllegalStateException("Snapshot creation rejected because shutdown is in progress")
        }
    }

    fun unregisterSnapshot(snapshot: WorkspaceSnapshot) {
        synchronized(lock) {
            activeSnapshots.remove(snapshot)
        }
    }

    internal fun activeProcessCount(): Int = synchronized(lock) { activeProcesses.size }

    internal fun activeSnapshotCount(): Int = synchronized(lock) { activeSnapshots.size }

    internal fun resetForTesting() {
        synchronized(lock) {
            shuttingDown = false
            activeProcesses.clear()
            activeSnapshots.clear()
        }
    }

    private fun forceTerminateProcessTree(process: Process) {
        val handle = runCatching { process.toHandle() }.getOrNull()
        val descendants = handle?.let { runCatching { it.descendants().toList() }.getOrDefault(emptyList()) }.orEmpty()
        descendants.forEach { runCatching { it.destroyForcibly() } }
        runCatching { process.destroyForcibly() }
    }

    /**
     * Marks shutdown, terminates all registered child processes (SIGTERM first, then SIGKILL after
     * [graceMs] with a brief exit wait), and closes all registered ephemeral snapshots.
     * Bounded in time so JVM shutdown completes promptly.
     */
    fun cleanupAllOnShutdown(graceMs: Long = 1_500L) {
        val procs: List<Process>
        val snaps: List<WorkspaceSnapshot>
        synchronized(lock) {
            shuttingDown = true
            procs = activeProcesses.toList()
            activeProcesses.clear()
            snaps = activeSnapshots.toList()
            activeSnapshots.clear()
        }

        val handles = procs.mapNotNull { proc ->
            runCatching { proc.toHandle() }.getOrNull()
        }
        val descendants = handles.flatMap { h ->
            runCatching { h.descendants().toList() }.getOrDefault(emptyList())
        }

        descendants.forEach { runCatching { it.destroy() } }
        handles.forEach { runCatching { it.destroy() } }

        val boundedGrace = graceMs.coerceAtLeast(0L)
        if (boundedGrace > 0L && (handles.any { it.isAlive } || descendants.any { it.isAlive })) {
            val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(boundedGrace)
            while (System.nanoTime() < deadlineNanos) {
                if (handles.none { it.isAlive } && descendants.none { it.isAlive }) break
                runCatching { Thread.sleep(25L) }
            }
        }

        val stillAliveDescendants = descendants.filter { it.isAlive }
        val stillAliveHandles = handles.filter { it.isAlive }
        stillAliveDescendants.forEach { runCatching { it.destroyForcibly() } }
        stillAliveHandles.forEach { runCatching { it.destroyForcibly() } }

        // Wait briefly for forced-killed processes to actually exit before deleting snapshots
        if (stillAliveDescendants.isNotEmpty() || stillAliveHandles.isNotEmpty()) {
            val killWaitDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500L)
            while (System.nanoTime() < killWaitDeadline) {
                if (stillAliveHandles.none { it.isAlive } && stillAliveDescendants.none { it.isAlive }) break
                runCatching { Thread.sleep(20L) }
            }
        }

        for (snap in snaps) {
            runCatching { snap.close() }
        }
    }
}
