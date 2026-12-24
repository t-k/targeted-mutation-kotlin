package tmt.kotlin.campaign

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import tmt.kotlin.model.Finding
import tmt.kotlin.model.FindingStatus
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardOpenOption

/**
 * Revision of the rules that turn test runs into verdicts. Change it whenever an engine change can alter a recorded
 * verdict, even within one TMT version, so that checkpoints written under other rules are discarded.
 */
internal const val CHECKPOINT_COMPAT_VERSION = "v039-r3"

data class CheckpointLoadResult(
    val completed: Map<String, Finding>,
    val mismatchReasons: List<String> = emptyList(),
    /** True only when the file starts with a context header and every header in it matches the current campaign. */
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
    private val appendLock = Any()

    companion object {
        private const val HEADER_PREFIX = "#tmt-context:"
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
        val lines = file.readLines()
        val firstNonEmpty = lines.firstOrNull { it.isNotBlank() }?.trim()
        if (contextFingerprint != null && firstNonEmpty != null && firstNonEmpty.startsWith(HEADER_PREFIX)) {
            val (recordedFp, recordedComps) = parseHeaderLine(firstNonEmpty)
            if (recordedFp != contextFingerprint) {
                return CheckpointLoadResult(
                    completed = emptyMap(),
                    mismatchReasons = diffComponents(recordedComps),
                )
            }
        }
        val result = LinkedHashMap<String, Finding>()
        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val finding = runCatching { json.decodeFromString<Finding>(trimmed) }.getOrNull() ?: continue
            result[finding.id] = finding
        }
        val headers = lines.map { it.trim() }.filter { it.startsWith(HEADER_PREFIX) }
        val isContextVerified = contextFingerprint != null &&
            firstNonEmpty?.startsWith(HEADER_PREFIX) == true &&
            headers.all { parseHeaderLine(it).first == contextFingerprint }
        return CheckpointLoadResult(completed = result, isContextVerified = isContextVerified)
    }

    fun loadCompleted(): Map<String, Finding> = loadCompletedWithDiagnostics().completed

    fun resetIfMismatched() {
        if (!file.isFile || contextFingerprint == null) return
        val firstNonEmpty = file.readLines().firstOrNull { it.isNotBlank() }?.trim()
        if (firstNonEmpty != null && firstNonEmpty.startsWith(HEADER_PREFIX)) {
            val (recordedFp, _) = parseHeaderLine(firstNonEmpty)
            if (recordedFp != contextFingerprint) {
                file.writeText(formatHeader())
            }
        }
    }

    fun append(finding: Finding) {
        synchronized(appendLock) {
            file.parentFile?.mkdirs()
            if (!file.exists() || file.length() == 0L) {
                file.writeText(formatHeader() + json.encodeToString(finding) + "\n")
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
}
