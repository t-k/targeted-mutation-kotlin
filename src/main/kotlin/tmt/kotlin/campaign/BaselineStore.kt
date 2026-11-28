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
data class BaselineFile(
    val schema: Int = 1,
    val tool: String = "targeted-mutation-kotlin",
    val ids: List<String>,
)

/**
 * Reads and atomically writes `.tmt-baseline.json` files for incremental CI adoption.
 * Enforces the TLA+ safety invariant: never overwrites a baseline when `incomplete > 0`.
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
        return parsed.ids.toSet()
    }

    /**
     * Writes all unsuppressed gap finding IDs from [report] to [file] atomically.
     * Returns false without modifying [file] if `report.counts.incomplete > 0`.
     */
    fun writeIfComplete(file: File, report: CampaignReport): Boolean {
        if (report.counts.incomplete > 0) return false
        val gapIds = report.findings
            .filter { it.status.isGap }
            .map { it.id }
            .distinct()
            .sorted()
        val payload = json.encodeToString(BaselineFile(ids = gapIds)) + "\n"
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
        // Try full JSON CampaignReport first
        if (text.startsWith("{") && text.contains("\"findings\"")) {
            val report = json.decodeFromString<CampaignReport>(text)
            return report.findings
                .filter { it.status.isGap || it.status == FindingStatus.UNREACHED }
                .map { it.id }
                .toSet()
        }
        // Fallback to JSONL lines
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
