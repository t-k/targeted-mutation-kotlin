package tmt.kotlin.runner

import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions

/**
 * Creates a private (0700) isolated workspace snapshot so mutation edits and runtime probes
 * never modify the user's checkout.
 */
class WorkspaceSnapshot private constructor(
    val snapshotDir: File,
    val sourceRootDir: File,
) : Closeable {

    fun fileFor(relativePath: String): File {
        val rootPath = snapshotDir.toPath().toAbsolutePath().normalize()
        val resolved = rootPath.resolve(relativePath).normalize()
        require(resolved.startsWith(rootPath)) {
            "Path escapes snapshot root: $relativePath"
        }
        return resolved.toFile()
    }

    override fun close() {
        // Delete without following symbolic links so symlinks created during builds
        // cannot cause deletion outside the snapshot directory.
        val root = snapshotDir.toPath()
        if (!Files.exists(root)) return
        Files.walkFileTree(
            root,
            object : java.nio.file.SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
                    runCatching { Files.deleteIfExists(file) }
                    return java.nio.file.FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: java.io.IOException?): java.nio.file.FileVisitResult {
                    runCatching { Files.deleteIfExists(dir) }
                    return java.nio.file.FileVisitResult.CONTINUE
                }
            },
        )
    }

    companion object {
        private val DEFAULT_OMIT_DIRS = setOf(
            ".git", ".gradle", ".idea", ".kotlin", ".worktree", ".superpowers",
            "build", "out", "node_modules", "docs.local", "states",
        )

        fun create(
            sourceRootDir: File,
            extraCopyExcludes: List<String> = emptyList(),
        ): WorkspaceSnapshot {
            val canonicalSource = sourceRootDir.canonicalFile
            val tmpPath: Path = try {
                val perms = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
                Files.createTempDirectory("tmt-kotlin-snap-", perms)
            } catch (_: UnsupportedOperationException) {
                Files.createTempDirectory("tmt-kotlin-snap-")
            }
            val tmpDir = tmpPath.toFile()

            copyTree(canonicalSource, tmpDir, canonicalSource.toPath(), extraCopyExcludes)
            return WorkspaceSnapshot(tmpDir, canonicalSource)
        }

        private fun copyTree(
            src: File,
            dst: File,
            rootPath: Path,
            extraExcludes: List<String>,
        ) {
            val children = src.listFiles() ?: return
            for (child in children) {
                val childPath = child.toPath()
                if (Files.isSymbolicLink(childPath)) continue
                val rel = rootPath.relativize(childPath).toString().replace('\\', '/')
                if (child.isDirectory && child.name in DEFAULT_OMIT_DIRS) continue
                if (extraExcludes.any { ProjectDiscovery.matchesGlob(rel, it) }) continue

                val target = File(dst, child.name)
                if (child.isDirectory) {
                    target.mkdirs()
                    copyTree(child, target, rootPath, extraExcludes)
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
    }
}
