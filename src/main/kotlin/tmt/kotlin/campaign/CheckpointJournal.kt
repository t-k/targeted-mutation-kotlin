package tmt.kotlin.campaign

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import tmt.kotlin.model.Finding
import java.io.File
import java.nio.file.StandardOpenOption
import java.nio.file.Files

/**
 * Crash-safe append-only JSONL checkpoint journal for resumable mutation campaigns.
 * Each line stores one completed [Finding]. On resume, previously evaluated candidate IDs
 * are reloaded without double counting.
 */
class CheckpointJournal(private val file: File) {
    private val json = Json { ignoreUnknownKeys = true }

    fun loadCompleted(): Map<String, Finding> {
        if (!file.isFile) return emptyMap()
        val result = LinkedHashMap<String, Finding>()
        for (line in file.readLines()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val finding = runCatching { json.decodeFromString<Finding>(trimmed) }.getOrNull() ?: continue
            result[finding.id] = finding
        }
        return result
    }

    fun append(finding: Finding) {
        file.parentFile?.mkdirs()
        val line = json.encodeToString(finding) + "\n"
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
