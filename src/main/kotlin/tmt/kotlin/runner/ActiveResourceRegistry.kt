package tmt.kotlin.runner

import java.util.Collections
import java.util.IdentityHashMap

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
    private val processGroups = mutableSetOf<Long>()
    private val survivors = mutableSetOf<ProcessHandle>()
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
    fun startProcess(pb: ProcessBuilder): Process = startProcess(pb, ownGroup = false)

    internal fun startProcess(pb: ProcessBuilder, ownGroup: Boolean): Process = synchronized(lock) {
        if (shuttingDown) {
            throw IllegalStateException("Process launch rejected because shutdown is in progress")
        }
        val process = pb.start()
        activeProcesses.add(process)
        if (ownGroup) processGroups.add(process.pid())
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
            if (processGroups.isNotEmpty()) processGroups.remove(process.pid())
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

    internal fun retainSurvivors(handles: List<ProcessHandle>) {
        for (handle in handles) {
            if (!synchronized(lock) { survivors.add(handle) }) continue
            System.err.println("[tmt] Process ${handle.pid()} still alive after forced termination, retaining for cleanup")
            handle.onExit().thenRun { synchronized(lock) { survivors.remove(handle) } }
        }
    }

    internal fun activeProcessCount(): Int = synchronized(lock) { activeProcesses.size + survivors.size }

    internal fun activeSnapshotCount(): Int = synchronized(lock) { activeSnapshots.size }

    internal fun resetForTesting() {
        synchronized(lock) {
            shuttingDown = false
            activeProcesses.clear()
            processGroups.clear()
            survivors.clear()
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
        val handles: List<ProcessHandle>
        val snaps: List<WorkspaceSnapshot>
        val groups: Set<Long>
        synchronized(lock) {
            shuttingDown = true
            handles = activeProcesses.mapNotNull { runCatching { it.toHandle() }.getOrNull() } + survivors
            activeProcesses.clear()
            groups = processGroups.toSet()
            processGroups.clear()
            snaps = activeSnapshots.toList()
            activeSnapshots.clear()
        }

        try {
            ProcessRunner.terminateProcessTrees(handles, graceMs, killWaitMs = 500L, groups = groups)
        } finally {
            for (snap in snaps) runCatching { snap.close() }
        }
    }
}
