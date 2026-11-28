package tmt.kotlin.campaign

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import tmt.kotlin.model.CampaignReport
import tmt.kotlin.model.FindingStatus
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

@Serializable
data class BaselineEntry(
    val id: String,
    val file: String,
    val line: Int,
    val rule: String,
    val expression: String,
    val mutation: String,
    val reason: String = "",
)

@Serializable
data class BaselineFile(
    val schema: Int = 1,
    val tool: String = "targeted-mutation-kotlin",
    val ids: List<String> = emptyList(),
    val entries: List<BaselineEntry> = emptyList(),
)

/**
 * Reads and atomically writes `.tmt-baseline.json` files for incremental CI adoption.
 * Stores human-reviewable metadata (`entries`) alongside `ids` for PR diff reviewability,
 * and enforces the TLA+ safety invariant: never overwrites a baseline when `incomplete > 0`.
 */
object BaselineStore {
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
    }

    fun load(file: File): Set<String> {
        require(file.isFile) { "Baseline file not found: ${file.path}" }
        val parsed = json.decodeFromString<BaselineFile>(file.readText())
        require(parsed.schema == 1) { "Unsupported baseline schema version: ${parsed.schema}" }
        return (parsed.ids + parsed.entries.map { it.id }).toSet()
    }

    /**
     * Writes all unsuppressed gap finding IDs and human-readable metadata from [report] to [file] atomically.
     * Returns false without modifying [file] if `report.counts.incomplete > 0`.
     */
    fun writeIfComplete(file: File, report: CampaignReport): Boolean {
        if (report.counts.incomplete > 0) return false
        val gaps = report.findings
            .filter { it.status.isGap }
            .distinctBy { it.id }
            .sortedWith(compareBy({ it.file }, { it.line }, { it.column }, { it.rule }, { it.id }))
        val existingReasons: Map<String, String> = if (file.isFile) {
            runCatching {
                json.decodeFromString<BaselineFile>(file.readText())
                    .entries
                    .filter { it.reason.isNotBlank() }
                    .associate { it.id to it.reason }
            }.getOrDefault(emptyMap())
        } else {
            emptyMap()
        }
        val gapIds = gaps.map { it.id }
        val entries = gaps.map {
            BaselineEntry(
                id = it.id,
                file = it.file,
                line = it.line,
                rule = it.rule,
                expression = it.expression,
                mutation = it.mutation,
                reason = existingReasons[it.id].orEmpty(),
            )
        }
        val payload = json.encodeToString(BaselineFile(ids = gapIds, entries = entries)) + "\n"
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile ?: File("."), ".${file.name}.tmp")
        tmp.writeText(payload)
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        return true
    }

    /**
     * Loads gap finding IDs from a previous schema-1 JSON or JSONL report for `--replay-survivors`.
     */
    fun loadSurvivorIdsFromReport(file: File): Set<String> {
        require(file.isFile) { "Report file not found: ${file.path}" }
        val text = file.readText().trim()
        if (text.isEmpty()) return emptySet()
        if (text.startsWith("{") && text.contains("\"findings\"")) {
            val report = json.decodeFromString<CampaignReport>(text)
            return report.findings
                .filter { it.status.isGap || it.status == FindingStatus.UNREACHED }
                .map { it.id }
                .toSet()
        }
        val ids = LinkedHashSet<String>()
        for (line in text.lines()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val finding = runCatching { json.decodeFromString<tmt.kotlin.model.Finding>(trimmed) }.getOrNull()
            if (finding != null && (finding.status.isGap || finding.status == FindingStatus.UNREACHED)) {
                ids.add(finding.id)
            }
        }
        return ids
    }
}
