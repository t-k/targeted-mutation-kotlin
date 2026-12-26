package tmt.kotlin.runner

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Isolated workspace snapshot so mutation edits and runtime probes never modify the user's checkout.
 *
 * Supports two modes:
 * - Ephemeral (`create`): fresh `0700` temp directory deleted on close.
 * - Warm shadow (`acquireWarm`): persistent `0700` shadow workspace under `~/.cache/tmt-kotlin/ws/<hash>/`
 *   protected by an OS file lock and build-script SHA-256 fingerprint, preserving Gradle & Kotlin
 *   incremental build caches across runs for dramatic speedup!
 */
class WorkspaceSnapshot private constructor(
    val snapshotDir: File,
    val sourceRootDir: File,
    private val ephemeral: Boolean,
    private val lockFile: RandomAccessFile? = null,
    private val fileLock: FileLock? = null,
    private val activeSlotKey: String? = null,
) : Closeable {

    private val lifecycleLock = Any()
    private var closed = false

    fun fileFor(relativePath: String): File {
        val rootPath = snapshotDir.toPath().toAbsolutePath().normalize()
        val resolved = rootPath.resolve(relativePath).normalize()
        require(resolved.startsWith(rootPath)) {
            "Path escapes snapshot root: $relativePath"
        }
        return resolved.toFile()
    }

    override fun close() {
        synchronized(lifecycleLock) {
            if (closed) return
            closed = true
            try {
                if (ephemeral) {
                    deleteRecursivelyNoFollow(snapshotDir.toPath())
                }
            } finally {
                if (ephemeral) {
                    ActiveResourceRegistry.unregisterSnapshot(this)
                }
                runCatching { fileLock?.release() }
                runCatching { lockFile?.close() }
                activeSlotKey?.let { activeJvmSlots.remove(it) }
            }
        }
    }

    companion object {
        private val activeJvmSlots = ConcurrentHashMap.newKeySet<String>()
        private val REPO_HASH_REGEX = Regex("^[0-9a-f]{16}$")
        private val SLOT_NAME_REGEX = Regex("^(?:(?:source|audit)-)?slot-[0-9]+$")
        internal const val DEFAULT_WARM_CACHE_TTL_MS = 14L * 24L * 60L * 60L * 1000L
        private const val GC_INTERVAL_MS = 24L * 60L * 60L * 1000L
        private val BUILD_CONFIG_FILES = setOf(
            "build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts",
            "gradle.properties", "libs.versions.toml", "gradle.lockfile",
        )

        fun create(
            sourceRootDir: File,
            extraCopyExcludes: List<String> = emptyList(),
        ): WorkspaceSnapshot {
            val canonicalSource = sourceRootDir.canonicalFile
            val snap = ActiveResourceRegistry.createAndRegisterSnapshot {
                val tmpPath: Path = try {
                    val perms = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
                    Files.createTempDirectory("tmt-kotlin-snap-", perms)
                } catch (_: UnsupportedOperationException) {
                    Files.createTempDirectory("tmt-kotlin-snap-")
                }
                WorkspaceSnapshot(tmpPath.toFile(), canonicalSource, ephemeral = true)
            }
            try {
                synchronized(snap.lifecycleLock) {
                    if (ActiveResourceRegistry.isShuttingDown()) {
                        throw IllegalStateException("Snapshot copy aborted because shutdown is in progress")
                    }
                    val modulePaths = ProjectDiscovery.discoverModuleDirPaths(canonicalSource)
                    copyTree(canonicalSource, snap.snapshotDir, canonicalSource.toPath(), extraCopyExcludes, modulePaths)
                }
            } catch (t: Throwable) {
                runCatching { snap.close() }
                throw t
            }
            return snap
        }

        /**
         * Acquires a warm shadow workspace preserving Gradle/Kotlin incremental build caches when
         * build scripts match the recorded SHA-256 fingerprint. Falls back cleanly to an ephemeral
         * snapshot if no cache slot lock can be acquired.
         */
        fun acquireWarm(
            sourceRootDir: File,
            extraCopyExcludes: List<String> = emptyList(),
            role: String = "probe",
            maxSlots: Int = 8,
        ): WorkspaceSnapshot {
            val prefix = when (role) {
                "probe" -> ""
                "source", "audit" -> "$role-"
                else -> throw IllegalArgumentException("Unknown workspace role: $role")
            }
            val canonicalSource = sourceRootDir.canonicalFile
            val repoHash = sha256Hex(canonicalSource.absolutePath).take(16)
            val wsRoot = File(System.getProperty("user.home"), ".cache/tmt-kotlin/ws")
            val cacheBase = File(wsRoot, repoHash)
            runCatching {
                cacheBase.mkdirs()
                runCatching {
                    Files.setPosixFilePermissions(cacheBase.toPath(), PosixFilePermissions.fromString("rwx------"))
                }
            }
            runCatching { maybePruneStaleWarmCaches(wsRoot) }

            for (slot in 0 until maxSlots) {
                val slotDir = File(cacheBase, "${prefix}slot-$slot")
                val lockPath = File(cacheBase, "${prefix}slot-$slot.lock")
                if (Files.isSymbolicLink(lockPath.toPath()) || Files.isSymbolicLink(slotDir.toPath())) continue
                val slotKey = lockPath.toPath().toAbsolutePath().normalize().toString()
                // Guard against POSIX same-JVM FileLock release when reopening an already-locked file
                if (!activeJvmSlots.add(slotKey)) continue
                val raf = runCatching { RandomAccessFile(lockPath, "rw") }.getOrNull()
                if (raf == null) {
                    activeJvmSlots.remove(slotKey)
                    continue
                }
                val lock = runCatching { raf.channel.tryLock() }.getOrNull()
                if (lock == null) {
                    runCatching { raf.close() }
                    activeJvmSlots.remove(slotKey)
                    continue
                }
                try {
                    slotDir.mkdirs()
                    val buildFp = computeBuildFingerprint(canonicalSource)
                    val fpFile = File(slotDir, ".tmt-build-fp")
                    val prevFp = if (fpFile.isFile) fpFile.readText().trim() else ""
                    val srcModulePaths = ProjectDiscovery.discoverModuleDirPaths(canonicalSource)
                    val mappedSlotModulePaths = srcModulePaths.map { modPath ->
                        val rel = canonicalSource.toPath().relativize(modPath)
                        slotDir.toPath().resolve(rel).toAbsolutePath().normalize()
                    }.toSet()
                    if (prevFp != buildFp) {
                        // Build config changed: wipe build/ and stale files for a clean rebuild
                        deleteBuildDirs(slotDir, mappedSlotModulePaths)
                        fpFile.writeText(buildFp)
                    }
                    // Clean any stale injected tmt_runtime files and leftover observation/replay dirs
                    cleanInjectedRuntimeFiles(slotDir)
                    cleanStaleTmtTempDirs(slotDir)
                    // Sync source tree differentially (only copies files whose size or mtime changed!)
                    syncTree(canonicalSource, slotDir, canonicalSource.toPath(), slotDir.toPath(), extraCopyExcludes, srcModulePaths, mappedSlotModulePaths)
                    runCatching { File(slotDir, ".tmt-last-used").writeText(System.currentTimeMillis().toString()) }
                    return WorkspaceSnapshot(slotDir, canonicalSource, ephemeral = false, lockFile = raf, fileLock = lock, activeSlotKey = slotKey)
                } catch (_: Throwable) {
                    runCatching { lock.release() }
                    runCatching { raf.close() }
                    activeJvmSlots.remove(slotKey)
                }
            }
            return create(sourceRootDir, extraCopyExcludes)
        }

        private fun cleanStaleTmtTempDirs(slotDir: File) {
            slotDir.listFiles()?.forEach { child ->
                val n = child.name
                if (child.isDirectory && !Files.isSymbolicLink(child.toPath()) &&
                    (n.startsWith(".tmt-obs-") || n.startsWith(".tmt-replay-"))
                ) {
                    runCatching { deleteRecursivelyNoFollow(child.toPath()) }
                }
            }
        }

        private fun maybePruneStaleWarmCaches(wsRoot: File) {
            if (!wsRoot.isDirectory) return
            val marker = File(wsRoot, ".tmt-gc-last")
            val now = System.currentTimeMillis()
            val lastGc = if (marker.isFile) marker.readText().trim().toLongOrNull() ?: 0L else 0L
            if (now - lastGc < GC_INTERVAL_MS) return
            runCatching { marker.writeText(now.toString()) }
            pruneStaleWarmCaches(wsRoot, ttlMillis = DEFAULT_WARM_CACHE_TTL_MS, nowMillis = now)
        }

        /**
         * Safely removes expired warm cache slots under [wsRoot] whose last-used timestamp is older
         * than [ttlMillis]. Only deletes slots whose external `.lock` can be acquired and that are
         * not active in the current JVM; never follows symlinks and never deletes `.lock` files.
         */
        internal fun pruneStaleWarmCaches(
            wsRoot: File,
            ttlMillis: Long = DEFAULT_WARM_CACHE_TTL_MS,
            nowMillis: Long = System.currentTimeMillis(),
            maxRemovals: Int = 32,
        ): Int {
            if (!wsRoot.isDirectory || Files.isSymbolicLink(wsRoot.toPath())) return 0
            var removed = 0
            val repoDirs = wsRoot.listFiles() ?: return 0
            for (repoDir in repoDirs) {
                if (removed >= maxRemovals) break
                if (!repoDir.isDirectory || Files.isSymbolicLink(repoDir.toPath())) continue
                if (!REPO_HASH_REGEX.matches(repoDir.name)) continue
                val children = repoDir.listFiles() ?: continue
                for (slotDir in children) {
                    if (removed >= maxRemovals) break
                    if (Files.isSymbolicLink(slotDir.toPath())) continue
                    if (slotDir.isDirectory && slotDir.name.startsWith(".trash-")) {
                        runCatching { deleteRecursivelyNoFollow(slotDir.toPath()) }
                        continue
                    }
                    if (!slotDir.isDirectory || !SLOT_NAME_REGEX.matches(slotDir.name)) continue
                    val lockFile = File(repoDir, "${slotDir.name}.lock")
                    if (Files.isSymbolicLink(lockFile.toPath())) continue
                    val slotKey = lockFile.toPath().toAbsolutePath().normalize().toString()
                    if (!activeJvmSlots.add(slotKey)) continue
                    val raf = runCatching { RandomAccessFile(lockFile, "rw") }.getOrNull()
                    if (raf == null) {
                        activeJvmSlots.remove(slotKey)
                        continue
                    }
                    val lock = runCatching { raf.channel.tryLock() }.getOrNull()
                    if (lock == null) {
                        runCatching { raf.close() }
                        activeJvmSlots.remove(slotKey)
                        continue
                    }
                    try {
                        if (!slotDir.isDirectory || Files.isSymbolicLink(slotDir.toPath())) continue
                        val tsFile = File(slotDir, ".tmt-last-used")
                        val lastUsed = if (tsFile.isFile) {
                            tsFile.readText().trim().toLongOrNull() ?: slotDir.lastModified()
                        } else {
                            slotDir.lastModified()
                        }
                        if (nowMillis - lastUsed >= ttlMillis) {
                            val trashDir = File(repoDir, ".trash-${UUID.randomUUID()}")
                            if (slotDir.renameTo(trashDir)) {
                                runCatching { deleteRecursivelyNoFollow(trashDir.toPath()) }
                                removed++
                            }
                        }
                    } finally {
                        runCatching { lock.release() }
                        runCatching { raf.close() }
                        activeJvmSlots.remove(slotKey)
                    }
                }
            }
            return removed
        }

        private fun computeBuildFingerprint(root: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val modulePaths = ProjectDiscovery.discoverModuleDirPaths(root)
            root.walkTopDown()
                .onEnter { d -> !ProjectDiscovery.isOmittedDirectory(d, root, modulePaths) && !Files.isSymbolicLink(d.toPath()) }
                .filter { it.isFile && it.name in BUILD_CONFIG_FILES }
                .sortedBy { it.path }
                .forEach { f ->
                    digest.update(root.toPath().relativize(f.toPath()).toString().toByteArray(Charsets.UTF_8))
                    digest.update(0)
                    digest.update(f.readBytes())
                    digest.update(0)
                }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        private fun deleteBuildDirs(slotDir: File, modulePaths: Set<Path> = ProjectDiscovery.discoverModuleDirPaths(slotDir)) {
            val slotRootPath = slotDir.toPath().toAbsolutePath().normalize()
            slotDir.walkTopDown()
                .onEnter { d ->
                    val dp = d.toPath().toAbsolutePath().normalize()
                    dp.startsWith(slotRootPath) && !Files.isSymbolicLink(d.toPath())
                }
                .filter { d ->
                    d.isDirectory && (
                        d.name == ".gradle" ||
                            ((d.name == "build" || d.name == "out") &&
                                ProjectDiscovery.isOmittedDirectory(d, slotDir, modulePaths))
                        )
                }
                .toList()
                .forEach { deleteRecursivelyNoFollow(it.toPath()) }
        }

        private fun cleanInjectedRuntimeFiles(slotDir: File) {
            val modulePaths = ProjectDiscovery.discoverModuleDirPaths(slotDir)
            slotDir.walkTopDown()
                .onEnter { d -> !ProjectDiscovery.isOmittedDirectory(d, slotDir, modulePaths) && !Files.isSymbolicLink(d.toPath()) }
                .filter { it.isDirectory && it.name == "tmt_runtime" }
                .toList()
                .forEach { deleteRecursivelyNoFollow(it.toPath()) }
        }

        fun matchesCopyExclude(
            relativePath: String,
            excludePatterns: List<String>,
            canonicalRoot: File? = null,
        ): Boolean {
            if (excludePatterns.isEmpty()) return false
            val normRel = relativePath.replace('\\', '/').removePrefix("./")
            return excludePatterns.any { raw ->
                val normPat = raw.replace('\\', '/').removePrefix("./").removeSuffix("/")
                if (normPat.isEmpty()) {
                    false
                } else if (canonicalRoot != null) {
                    ProjectDiscovery.matchesPathFilter(normRel, raw, canonicalRoot)
                } else {
                    normRel == normPat || ProjectDiscovery.matchesGlob(normRel, normPat)
                }
            }
        }

        private fun syncTree(
            src: File,
            dst: File,
            rootPath: Path,
            slotRootPath: Path,
            extraExcludes: List<String>,
            srcModulePaths: Set<Path>,
            slotModulePaths: Set<Path>,
        ) {
            val srcChildren = src.listFiles()?.associateBy { it.name } ?: emptyMap()
            val dstChildren = dst.listFiles() ?: emptyArray()
            val srcRootFile = rootPath.toFile()
            val slotRootFile = slotRootPath.toFile()

            // Remove deleted files/dirs from shadow (preserving root/module build/, .gradle/, and slot-root .tmt-* caches)
            val isSlotRoot = dst.toPath().toAbsolutePath().normalize() == slotRootPath.toAbsolutePath().normalize()
            for (dc in dstChildren) {
                if ((dc.isDirectory && ProjectDiscovery.isOmittedDirectory(dc, slotRootFile, slotModulePaths)) ||
                    (isSlotRoot && dc.name.startsWith(".tmt-"))
                ) {
                    continue
                }
                if (dc.name !in srcChildren) {
                    deleteRecursivelyNoFollow(dc.toPath())
                }
            }

            for ((name, child) in srcChildren) {
                val childPath = child.toPath()
                val target = File(dst, name)
                if (Files.isSymbolicLink(childPath)) {
                    // If a previously synced regular file/dir was replaced by a symlink, remove the stale slot entry.
                    if (Files.exists(target.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                        deleteRecursivelyNoFollow(target.toPath())
                    }
                    continue
                }
                val rel = rootPath.relativize(childPath).toString().replace('\\', '/')
                if (child.isDirectory && ProjectDiscovery.isOmittedDirectory(child, srcRootFile, srcModulePaths)) continue
                if (matchesCopyExclude(rel, extraExcludes, srcRootFile)) {
                    // Remove previously synced files/dirs that are now excluded by copy_exclude
                    if (Files.exists(target.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                        deleteRecursivelyNoFollow(target.toPath())
                    }
                    continue
                }
                if (child.isDirectory) {
                    target.mkdirs()
                    syncTree(child, target, rootPath, slotRootPath, extraExcludes, srcModulePaths, slotModulePaths)
                } else if (child.isFile) {
                    val needsCopy = !target.isFile ||
                        target.length() != child.length() ||
                        target.lastModified() != child.lastModified() ||
                        (child.length() <= 1024 * 1024 && Files.mismatch(childPath, target.toPath()) != -1L)
                    if (needsCopy) {
                        Files.copy(
                            childPath,
                            target.toPath(),
                            StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.COPY_ATTRIBUTES,
                        )
                    }
                }
            }
        }

        private fun copyTree(
            src: File,
            dst: File,
            rootPath: Path,
            extraExcludes: List<String>,
            modulePaths: Set<Path>,
        ) {
            val children = src.listFiles() ?: return
            val srcRootFile = rootPath.toFile()
            for (child in children) {
                if (ActiveResourceRegistry.isShuttingDown()) {
                    throw IllegalStateException("Snapshot copy aborted because shutdown is in progress")
                }
                val childPath = child.toPath()
                if (Files.isSymbolicLink(childPath)) continue
                val rel = rootPath.relativize(childPath).toString().replace('\\', '/')
                if (child.isDirectory && ProjectDiscovery.isOmittedDirectory(child, srcRootFile, modulePaths)) continue
                if (matchesCopyExclude(rel, extraExcludes, srcRootFile)) continue

                val target = File(dst, child.name)
                if (child.isDirectory) {
                    target.mkdirs()
                    copyTree(child, target, rootPath, extraExcludes, modulePaths)
                } else if (child.isFile) {
                    Files.copy(
                        childPath,
                        target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.COPY_ATTRIBUTES,
                    )
                }
            }
        }

        private fun deleteRecursivelyNoFollow(root: Path) {
            if (!Files.exists(root)) return
            Files.walkFileTree(
                root,
                object : SimpleFileVisitor<Path>() {
                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        runCatching { Files.deleteIfExists(file) }
                        return FileVisitResult.CONTINUE
                    }

                    override fun postVisitDirectory(dir: Path, exc: java.io.IOException?): FileVisitResult {
                        runCatching { Files.deleteIfExists(dir) }
                        return FileVisitResult.CONTINUE
                    }
                },
            )
        }

        private fun sha256Hex(input: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(input.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }
}
