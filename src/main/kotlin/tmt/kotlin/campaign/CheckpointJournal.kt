package tmt.kotlin.campaign

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import tmt.kotlin.model.Finding
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardOpenOption

/**
 * Crash-safe append-only JSONL checkpoint journal for resumable mutation campaigns.
 * Stores a context fingerprint header so stale checkpoints from different test suites,
 * profiles, or flags are never silently reused.
 */
class CheckpointJournal(
    private val file: File,
    private val contextFingerprint: String? = null,
) {
    private val json = Json { ignoreUnknownKeys = true }

    companion object {
        private const val HEADER_PREFIX = "#tmt-context:"
    }

    fun loadCompleted(): Map<String, Finding> {
        if (!file.isFile) return emptyMap()
        val lines = file.readLines()
        val firstNonEmpty = lines.firstOrNull { it.isNotBlank() }?.trim()
        if (contextFingerprint != null && firstNonEmpty != null && firstNonEmpty.startsWith(HEADER_PREFIX)) {
            val recorded = firstNonEmpty.removePrefix(HEADER_PREFIX).trim()
            if (recorded != contextFingerprint) {
                return emptyMap()
            }
        }
        val result = LinkedHashMap<String, Finding>()
        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val finding = runCatching { json.decodeFromString<Finding>(trimmed) }.getOrNull() ?: continue
            result[finding.id] = finding
        }
        return result
    }

    fun resetIfMismatched() {
        if (!file.isFile || contextFingerprint == null) return
        val firstNonEmpty = file.readLines().firstOrNull { it.isNotBlank() }?.trim()
        if (firstNonEmpty != null && firstNonEmpty.startsWith(HEADER_PREFIX)) {
            val recorded = firstNonEmpty.removePrefix(HEADER_PREFIX).trim()
            if (recorded != contextFingerprint) {
                file.writeText("$HEADER_PREFIX$contextFingerprint\n")
            }
        }
    }

    fun append(finding: Finding) {
        file.parentFile?.mkdirs()
        if (!file.exists() || file.length() == 0L) {
            val header = if (contextFingerprint != null) "$HEADER_PREFIX$contextFingerprint\n" else ""
            file.writeText(header + json.encodeToString(finding) + "\n")
            return
        }
        // Recover from a truncated trailing line without newline before appending
        val needsNewline = try {
            RandomAccessFile(file, "r").use { raf ->
                if (raf.length() > 0L) {
                    raf.seek(raf.length() - 1L)
                    raf.read() != '\n'.code
                } else false
            }
        } catch (_: Throwable) {
            false
        }
        val prefix = if (needsNewline) "\n" else ""
        val line = prefix + json.encodeToString(finding) + "\n"
        Files.writeString(
            file.toPath(),
            line,
            Charsets.UTF_8,
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.APPEND,
        )
    }
}
