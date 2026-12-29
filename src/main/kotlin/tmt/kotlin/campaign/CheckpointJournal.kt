package tmt.kotlin.campaign

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import tmt.kotlin.model.Finding
import tmt.kotlin.model.FindingStatus
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFileAttributeView

/**
 * Revision of the rules that turn test runs into verdicts. Change it whenever an engine change can alter a recorded
 * verdict, even within one TMT version, so that checkpoints written under other rules are discarded.
 */
internal const val CHECKPOINT_COMPAT_VERSION = "logical-evidence-v6"

// Gradle can load two copies of the plugin in one JVM. Claim the inode before opening it:
// closing even a losing descriptor on OverlappingFileLockException drops POSIX locks.
// Keep only a string marker in JVM properties, never a plugin object or a descriptor.
internal class CampaignFile(file: File, readOnly: Boolean = false) : AutoCloseable {
    private val properties = System.getProperties()
    private val key: String
    val handle: RandomAccessFile

    init {
        requireRegularOutput(file, "Campaign file")
        if (!readOnly) file.createNewFile()
        fun identity() = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java).fileKey() ?: file.canonicalPath
        val before = identity()
        key = "tmt.kotlin.lock.${ProcessHandle.current().pid()}.$before"
        val conflict = "File is locked by another campaign: $file"
        check(properties.putIfAbsent(key, "held") == null) { conflict }
        try {
            handle = RandomAccessFile(file, if (readOnly) "r" else "rw")
            try {
                if (!readOnly) {
                    // Never wait here: two checkpoints can each be the other campaign's baseline lock.
                    val lock = try {
                        handle.channel.tryLock()
                    } catch (_: OverlappingFileLockException) {
                        null
                    } catch (e: java.io.IOException) {
                        throw IllegalStateException("Cannot lock $file. Choose a filesystem supporting file locks.", e)
                    }
                    // A competing reset can move the path between open and tryLock.
                    check(lock != null && before == identity()) { conflict }
                }
            } catch (e: Throwable) {
                handle.close()
                throw e
            }
        } catch (e: Throwable) {
            properties.remove(key)
            throw e
        }
    }

    override fun close() {
        try {
            handle.close()
        } finally {
            properties.remove(key)
        }
    }
}

data class CheckpointLoadResult(
    val completed: Map<String, Finding>,
    val mismatchReasons: List<String> = emptyList(),
    /** True only when the file starts with a context header and every header in it is intact and matches the current campaign. */
    val isContextVerified: Boolean = false,
) {
    /**
     * Entries that a campaign may take over. Without a verified context, a `killed` timeout may come from a version
     * that did not confirm timeouts with a serial recheck, so it has to be evaluated again.
     */
    val reusable: Map<String, Finding>
        get() = if (isContextVerified) completed else completed.filterValues { !it.isTimeoutKill }

    val unverifiedTimeoutKills: Set<String>
        get() = completed.keys - reusable.keys

    private val Finding.isTimeoutKill: Boolean get() = status == FindingStatus.KILLED && timedOut
}

/**
 * Crash-safe append-only JSONL checkpoint journal for resumable mutation campaigns.
 * Stores a context fingerprint header (plus per-component summary) so stale checkpoints
 * from different test suites, build configs, profiles, or flags are never silently reused
 * and invalidation causes are clearly reported.
 */
class CheckpointJournal(
    private val file: File,
    private val contextFingerprint: String? = null,
    private val contextComponents: Map<String, String> = emptyMap(),
) {
    private val json = Json { ignoreUnknownKeys = true }
    private var campaignStarted = false
    private var session: Writer? = null

    private class Writer(val path: File, var locked: CampaignFile) {
        val handle get() = locked.handle

        // Lock the replacement before publishing it. Readers already holding the old inode
        // can finish their snapshot, and a competing writer cannot enter between generations.
        fun replace(header: String) {
            val temp = Files.createTempFile(path.parentFile.toPath(), ".tmt-journal-", ".tmp")
            try {
                val next = CampaignFile(temp.toFile())
                val previous = locked
                try {
                    next.handle.write(header.toByteArray())
                    Files.getFileAttributeView(path.toPath(), PosixFileAttributeView::class.java)?.let {
                        Files.setPosixFilePermissions(temp, it.readAttributes().permissions())
                    }
                    requireRegularOutput(path, "Checkpoint")
                    Files.move(temp, path.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    locked = next
                } catch (e: Throwable) {
                    next.close()
                    throw e
                }
                previous.close()
            } finally {
                Files.deleteIfExists(temp)
            }
        }
    }

    companion object {
        private const val HEADER_PREFIX = "#tmt-context:"
        private val openJournals = mutableMapOf<File, Writer>()

        private fun openWriter(path: File): Writer? = openJournals.entries.firstOrNull { (other, _) ->
            other == path || (path.exists() && other.exists() && Files.isSameFile(other.toPath(), path.toPath()))
        }?.value
    }

    internal fun <T> withLock(readOnly: Boolean, action: () -> T): T {
        synchronized(this) {
            check(!campaignStarted) { "Checkpoint session already used: $file" }
            campaignStarted = true
        }
        if (readOnly) return action()
        return withWriter { writer ->
            synchronized(this) { session = writer }
            try {
                action()
            } finally {
                synchronized(this) { session = null }
            }
        }
    }

    private fun <T> withWriter(action: (Writer) -> T): T {
        val path = file.canonicalFile
        val conflict = "Checkpoint is locked by another campaign: $path"
        path.parentFile?.mkdirs()
        val writer = synchronized(openJournals) {
            check(openWriter(path) == null) { conflict }
            Writer(path, CampaignFile(path)).also { openJournals[path] = it }
        }
        try {
            return action(writer)
        } finally {
            synchronized(openJournals) {
                openJournals.remove(path)
                writer.locked.close()
            }
        }
    }

    @Synchronized
    private fun <T> write(action: (Writer) -> T): T {
        session?.let { return synchronized(it) { action(it) } }
        // Standalone journals support repeated one-shot writes. A campaign must never reopen after close.
        check(!campaignStarted) { "Checkpoint session is closed or read-only: $file" }
        return withWriter { writer -> synchronized(writer) { action(writer) } }
    }

    // Closing a second descriptor in this JVM could drop the writer's POSIX lock. Borrow its
    // descriptor for the snapshot, or read without a file lock when the writer is in another JVM.
    private fun readLines(): List<String> = synchronized(openJournals) {
        val path = file.canonicalFile
        val writer = openWriter(path)
        if (writer != null) synchronized(writer) { writer.handle.lines() } else CampaignFile(path, readOnly = true).use { it.handle.lines() }
    }

    private fun RandomAccessFile.lines(): List<String> {
        seek(0)
        // An interrupted FileChannel read would close the writer's descriptor and release its lock.
        val input = object : InputStream() {
            override fun read() = this@lines.read()
            override fun read(bytes: ByteArray, offset: Int, length: Int) = this@lines.read(bytes, offset, length)
        }
        return input.bufferedReader().readLines()
    }

    private fun formatHeader(): String {
        if (contextFingerprint == null) return ""
        val meta = if (contextComponents.isEmpty()) {
            ""
        } else {
            "|" + contextComponents.entries.joinToString(";") { (k, v) -> "$k=$v" }
        }
        return "$HEADER_PREFIX$contextFingerprint$meta\n"
    }

    private fun parseHeaderLine(headerLine: String): Pair<String, Map<String, String>> {
        val raw = headerLine.removePrefix(HEADER_PREFIX).trim()
        val pipeIdx = raw.indexOf('|')
        if (pipeIdx < 0) return raw to emptyMap()
        val fp = raw.substring(0, pipeIdx).trim()
        val metaPart = raw.substring(pipeIdx + 1)
        val comps = LinkedHashMap<String, String>()
        for (part in metaPart.split(';')) {
            val eq = part.indexOf('=')
            if (eq > 0) {
                comps[part.substring(0, eq).trim()] = part.substring(eq + 1).trim()
            }
        }
        return fp to comps
    }

    private fun diffComponents(recorded: Map<String, String>): List<String> {
        if (recorded.isEmpty() || contextComponents.isEmpty()) {
            return listOf("context fingerprint changed")
        }
        val reasons = mutableListOf<String>()
        val keys = (recorded.keys + contextComponents.keys).distinct()
        for (k in keys) {
            val prev = recorded[k]
            val curr = contextComponents[k]
            if (prev != curr) {
                val msg = when (k) {
                    "toolVersion" -> "TMT version changed (${prev ?: "<none>"} -> ${curr ?: "<none>"})"
                    "verdictRules" -> "verdict rules changed (${prev ?: "<none>"} -> ${curr ?: "<none>"})"
                    "sources" -> "source files changed"
                    "tests" -> "test files changed"
                    "resources" -> "resource/fixture files changed"
                    "checkpointFiles" -> "configured checkpoint_files changed"
                    "checkpointEnv" -> "configured checkpoint_env changed"
                    "build" -> "build configuration changed"
                    "jvmArgs" -> "JVM arguments changed"
                    else -> "$k changed (${prev ?: "<none>"} -> ${curr ?: "<none>"})"
                }
                reasons.add(msg)
            }
        }
        return reasons.ifEmpty { listOf("context fingerprint changed") }
    }

    fun loadCompletedWithDiagnostics(): CheckpointLoadResult {
        if (!file.isFile) return CheckpointLoadResult(emptyMap())
        val lines = readLines()
        val firstNonEmpty = lines.firstOrNull { it.isNotBlank() }?.trim()
        if (firstNonEmpty != null && firstNonEmpty.startsWith(HEADER_PREFIX) && isForeignHeader(firstNonEmpty)) {
            return CheckpointLoadResult(
                completed = emptyMap(),
                mismatchReasons = diffComponents(parseHeaderLine(firstNonEmpty).second),
            )
        }
        val result = LinkedHashMap<String, Finding>()
        // Concatenated journals hold one section per header. Records below the header of another campaign are stale even
        // when the file starts with a matching one, and must neither be reused nor replace a verdict of this campaign.
        var inForeignSection = false
        var hasForeignSection = false
        for (line in lines) {
            val trimmed = line.trim()
            startsForeignSection(trimmed)?.let {
                inForeignSection = it
                hasForeignSection = hasForeignSection || it
            }
            if (inForeignSection || trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val finding = decode(trimmed) ?: continue
            result[finding.id] = finding
        }
        val isContextVerified = contextFingerprint != null && firstNonEmpty?.startsWith(HEADER_PREFIX) == true && !hasForeignSection
        return CheckpointLoadResult(completed = result, isContextVerified = isContextVerified)
    }

    private fun decode(line: String): Finding? = runCatching { json.decodeFromString<Finding>(line) }.getOrNull()

    fun loadCompleted(): Map<String, Finding> = loadCompletedWithDiagnostics().completed

    /** A header that was cut off and runs into the next one names no campaign for certain. */
    private fun isForeignHeader(headerLine: String): Boolean = contextFingerprint != null &&
        (parseHeaderLine(headerLine).first != contextFingerprint || headerLine.lastIndexOf(HEADER_PREFIX) > 0)

    /**
     * Whether the records below [line] may belong to another campaign, or null if no section starts here. Joining a file that
     * lacks its last line break glues the next header to a record: nothing below it is certain until the next intact header.
     */
    private fun startsForeignSection(line: String): Boolean? = when {
        HEADER_PREFIX !in line -> null
        line.startsWith(HEADER_PREFIX) -> isForeignHeader(line)
        // The source text in an intact record may mention the prefix.
        decode(line) != null -> null
        else -> contextFingerprint != null
    }

    /**
     * Prepares the file for [append]: a journal of another campaign is emptied, and one that merely ends with a section
     * of another campaign gets a new header, because records appended to that section would count as stale.
     */
    fun resetIfMismatched() {
        if (!file.isFile || contextFingerprint == null) return
        write { writer ->
            val raf = writer.handle
            val lines = raf.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val first = lines.firstOrNull() ?: return@write
            when {
                first.startsWith(HEADER_PREFIX) && isForeignHeader(first) -> {
                    writer.replace(formatHeader())
                }
                lines.asReversed().firstNotNullOfOrNull(::startsForeignSection) == true -> {
                    raf.seek(raf.length())
                    raf.write(("\n" + formatHeader()).toByteArray())
                }
            }
        }
    }

    fun append(finding: Finding) {
        write { writer ->
            val raf = writer.handle
            val length = raf.length()
            val prefix = if (length == 0L) formatHeader() else {
                raf.seek(length - 1)
                if (raf.read() == '\n'.code) "" else "\n"
            }
            raf.seek(length)
            raf.write((prefix + json.encodeToString(finding) + "\n").toByteArray())
        }
    }
}
