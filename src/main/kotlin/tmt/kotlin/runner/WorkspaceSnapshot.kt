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
) : Closeable {

    private val lifecycleLock = Any()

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
            }
        }
    }

    companion object {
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
        ): WorkspaceSnapshot {
            val canonicalSource = sourceRootDir.canonicalFile
            val repoHash = sha256Hex(canonicalSource.absolutePath).take(16)
            val cacheBase = File(System.getProperty("user.home"), ".cache/tmt-kotlin/ws/$repoHash")
            runCatching {
                cacheBase.mkdirs()
                runCatching {
                    Files.setPosixFilePermissions(cacheBase.toPath(), PosixFilePermissions.fromString("rwx------"))
                }
            }

            // Try up to 4 warm slots; if all busy, fall back to ephemeral snapshot
            for (slot in 0 until 4) {
                val slotDir = File(cacheBase, "slot-$slot")
                val lockPath = File(cacheBase, "slot-$slot.lock")
                val raf = runCatching { RandomAccessFile(lockPath, "rw") }.getOrNull() ?: continue
                val lock = runCatching { raf.channel.tryLock() }.getOrNull()
                if (lock == null) {
                    runCatching { raf.close() }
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
                    // Clean any stale injected tmt_runtime files from previous runs
                    cleanInjectedRuntimeFiles(slotDir)
                    // Sync source tree differentially (only copies files whose size or mtime changed!)
                    syncTree(canonicalSource, slotDir, canonicalSource.toPath(), slotDir.toPath(), extraCopyExcludes, srcModulePaths, mappedSlotModulePaths)
                    return WorkspaceSnapshot(slotDir, canonicalSource, ephemeral = false, lockFile = raf, fileLock = lock)
                } catch (_: Throwable) {
                    runCatching { lock.release() }
                    runCatching { raf.close() }
                }
            }
            return create(sourceRootDir, extraCopyExcludes)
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
                        target.lastModified() != child.lastModified()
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
