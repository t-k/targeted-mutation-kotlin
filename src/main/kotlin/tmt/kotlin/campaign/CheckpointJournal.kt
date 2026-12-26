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
internal const val CHECKPOINT_COMPAT_VERSION = "v041-perf"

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
        val lines = file.readLines().map { it.trim() }.filter { it.isNotEmpty() }
        val first = lines.firstOrNull() ?: return
        when {
            first.startsWith(HEADER_PREFIX) && isForeignHeader(first) -> file.writeText(formatHeader())
            lines.asReversed().firstNotNullOfOrNull(::startsForeignSection) == true -> file.appendText("\n" + formatHeader())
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
