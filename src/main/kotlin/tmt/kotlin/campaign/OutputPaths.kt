package tmt.kotlin.campaign

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions

/** Validate all campaign destinations before opening any of them, including the baseline writer's lock. */
fun checkOutputPaths(
    reports: Map<String, File>,
    checkpoint: File?,
    baseline: File?,
    writeBaseline: File?,
    replaySurvivors: File? = null,
) {
    val paths = buildMap {
        putAll(reports)
        checkpoint?.let { put("--checkpoint", it) }
        baseline?.let { put("--baseline", it) }
        writeBaseline?.let {
            put("--write-baseline", it)
            put("--write-baseline lock", BaselineStore.lockFileFor(it))
        }
        replaySurvivors?.let { put("--replay-survivors", it) }
    }
    val files = paths.map { (flag, file) -> flag to resolveOutputPath(file) }
    for ((index, entry) in files.withIndex()) {
        val (flag, file) = entry
        for ((otherFlag, other) in files.take(index)) {
            val pair = setOf(flag, otherFlag)
            if (pair == setOf("--baseline", "--replay-survivors")) continue
            val depthDiff = file.toPath().nameCount - other.toPath().nameCount
            val same = sameOutputPath(file, other)
            if (same && pair == setOf("--baseline", "--write-baseline")) continue
            val (shorter, longer) = if (depthDiff <= 0) file to other else other to file
            val prefix = generateSequence(longer) { it.parentFile }.elementAt(kotlin.math.abs(depthDiff))
            require(!same && (depthDiff == 0 || !sameOutputPath(shorter, prefix))) {
                "Output path collision: $flag ($file) and $otherFlag ($other) require distinct, non-nested paths."
            }
        }
    }
    for ((flag, file) in paths) {
        if (flag != "--baseline" && flag != "--replay-survivors" && file.exists()) {
            requireRegularOutput(file, flag)
        }
    }
}

/** Follow links for validation only. A report replaces the link itself, never its target. */
internal fun requireRegularOutput(file: File, label: String = "Output"): Boolean {
    val attributes = try {
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
    } catch (_: NoSuchFileException) {
        return false
    }
    require(attributes.isRegularFile) { "$label must be a regular file: $file" }
    return true
}

private fun sameOutputPath(a: File, b: File): Boolean {
    if (a == b) return true
    if (a.exists() && b.exists()) return Files.isSameFile(a.toPath(), b.toPath())
    if (!a.path.equals(b.path, ignoreCase = true)) return false

    // Probe an existing directory without creating anything. A Mac can mount both kinds of volume.
    val dir = generateSequence(a.parentFile) { it.parentFile }.firstOrNull { it.isDirectory } ?: return false
    val store = Files.getFileStore(dir.toPath())
    for (current in generateSequence(dir) { it.parentFile }) {
        val parent = current.parentFile ?: break
        if (Files.getFileStore(parent.toPath()) != store) break
        val alternate = current.name.uppercase().takeIf { it != current.name } ?: current.name.lowercase()
        if (alternate == current.name) continue
        val alias = File(parent, alternate)
        return alias.exists() && Files.isSameFile(current.toPath(), alias.toPath())
    }
    return System.getProperty("os.name").startsWith("Mac") || File.separatorChar == '\\'
}

/** Resolve even dangling links, including relative targets and links in parent directories. */
private fun resolveOutputPath(file: File): File {
    var path = file.toPath().toAbsolutePath()
    repeat(41) {
        var current = path.root
        for ((index, part) in path.withIndex()) {
            current = current.resolve(part)
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(current)) {
                val target = current.resolveSibling(Files.readSymbolicLink(current))
                path = if (index + 1 == path.nameCount) target else target.resolve(path.subpath(index + 1, path.nameCount))
                return@repeat
            }
        }
        return path.toFile().canonicalFile
    }
    throw IllegalArgumentException("Too many symbolic links in output path: $file")
}

/** Replace the destination directory entry without opening an existing link for writing. */
fun writeReportAtomic(file: File, content: String) {
    val dest = file.toPath().toAbsolutePath()
    val existing = requireRegularOutput(file)
    Files.createDirectories(dest.parent)
    val posix = Files.getFileAttributeView(dest, PosixFileAttributeView::class.java)
    val permissions = if (existing) posix?.readAttributes()?.permissions() else null
    // Request ordinary file creation mode so the OS applies the umask. Keep updates private until ready.
    val temp = if (posix != null && !existing) {
        val mode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-rw-rw-"))
        Files.createTempFile(dest.parent, ".tmt-report-", ".tmp", mode)
    } else {
        Files.createTempFile(dest.parent, ".tmt-report-", ".tmp")
    }
    try {
        Files.writeString(temp, content)
        if (permissions != null) Files.setPosixFilePermissions(temp, permissions)
        requireRegularOutput(file)
        try {
            Files.move(temp, dest, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            requireRegularOutput(file)
            Files.move(temp, dest, StandardCopyOption.REPLACE_EXISTING)
        }
    } finally {
        Files.deleteIfExists(temp)
    }
}
