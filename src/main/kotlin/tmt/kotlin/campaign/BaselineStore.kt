package tmt.kotlin.campaign

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import tmt.kotlin.model.CampaignReport
import tmt.kotlin.model.ComparisonInfo
import tmt.kotlin.model.FindingStatus
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class BaselineEntry(
    val id: String,
    val file: String,
    val line: Int,
    val rule: String,
    val expression: String,
    val mutation: String,
    val reason: String = "",
    val replacement: String? = null,
    val comparison: ComparisonInfo? = null,
)

@Serializable
data class BaselineFile(
    val schema: Int = 1,
    val tool: String = "targeted-mutation-kotlin",
    val projectName: String? = null,
    val modulePath: String? = null,
    val ids: List<String> = emptyList(),
    val entries: List<BaselineEntry> = emptyList(),
)

data class BaselineWriteResult(
    val written: Boolean,
    val totalCount: Int,
    val keptCount: Int = 0,
    val removedCount: Int = 0,
    val skippedReason: String? = null,
)

data class SurvivorReportEntry(
    val id: String,
    val file: String,
    val line: Int,
    val rule: String,
    val expression: String,
    val mutation: String,
)

/**
 * Reads and atomically writes `.tmt-baseline.json` files for incremental CI adoption.
 * Stores human-reviewable metadata (`entries`) alongside `ids` for PR diff reviewability,
 * enforces the TLA+ safety invariant (never overwrites a baseline when `incomplete > 0`),
 * protects existing entries from accidental empty-scope/partial-scope deletion, validates
 * project/module metadata on both read and write, and serializes concurrent writes via file lock.
 */
object BaselineStore {
    const val ROOT_MODULE_SENTINEL = "<root>"

    private val jvmFileLocks = ConcurrentHashMap<String, Any>()

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
    }

    fun load(
        file: File,
        expectedProjectName: String? = null,
        expectedModulePath: String? = null,
    ): Set<String> {
        require(file.isFile) { "Baseline file not found: ${file.path}" }
        val parsed = json.decodeFromString<BaselineFile>(file.readText())
        require(parsed.schema == 1) { "Unsupported baseline schema version: ${parsed.schema}" }
        validateTargetMatch(file, parsed, expectedProjectName, expectedModulePath)
        return (parsed.ids + parsed.entries.map { it.id }).toSet()
    }

    private fun normalizeModulePath(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (trimmed == ROOT_MODULE_SENTINEL) return ROOT_MODULE_SENTINEL
        return if (trimmed.startsWith(":")) trimmed else ":$trimmed"
    }

    private fun validateTargetMatch(
        file: File,
        parsed: BaselineFile,
        expectedProjectName: String?,
        expectedModulePath: String?,
    ) {
        val recordedProject = parsed.projectName?.trim()?.takeIf { it.isNotEmpty() }
        val currentProject = expectedProjectName?.trim()?.takeIf { it.isNotEmpty() }
        if (recordedProject != null && currentProject != null && recordedProject != currentProject) {
            throw IllegalArgumentException(
                "Baseline '${file.path}' belongs to project '$recordedProject', not '$currentProject'.",
            )
        }
        val recordedModule = normalizeModulePath(parsed.modulePath)
        if (recordedModule != null && (currentProject != null || expectedModulePath != null)) {
            val currentModule = normalizeModulePath(expectedModulePath) ?: ROOT_MODULE_SENTINEL
            if (recordedModule != currentModule) {
                throw IllegalArgumentException(
                    "Baseline '${file.path}' belongs to module '$recordedModule', not '$currentModule'.",
                )
            }
        }
    }

    /**
     * Atomically writes gap findings from [report] to [file] under an OS file lock so concurrent
     * shard/process updates never clobber each other.
     *
     * Safety rules:
     * 1. Never modifies [file] if `report.counts.incomplete > 0`.
     * 2. Validates existing file schema and project/module metadata before modifying it.
     * 3. If [evaluatedCandidateIds] is empty and [file] already contains entries, preserves [file]
     *    unless [replace] is explicitly true.
     * 4. When [evaluatedCandidateIds] is non-null (partial/scoped run) and [replace] is false,
     *    merges updates: out-of-scope or unreached existing entries (and their `reason`) are
     *    preserved, while evaluated in-scope entries are updated or removed if fixed.
     */
    fun writeIfCompleteDetailed(
        file: File,
        report: CampaignReport,
        evaluatedCandidateIds: Set<String>? = null,
        replace: Boolean = false,
        projectName: String? = null,
        modulePath: String? = null,
    ): BaselineWriteResult {
        if (report.counts.incomplete > 0) {
            return BaselineWriteResult(written = false, totalCount = 0, skippedReason = "incomplete")
        }

        val parentDir = file.absoluteFile.parentFile ?: File(".")
        parentDir.mkdirs()
        val lockFile = File(parentDir, ".${file.name}.lock")
        val jvmMonitor = jvmFileLocks.computeIfAbsent(lockFile.canonicalPath) { Any() }

        return synchronized(jvmMonitor) {
            RandomAccessFile(lockFile, "rw").use { raf ->
                val lock = raf.channel.lock()
                try {
                val existingFile: BaselineFile? = if (file.isFile) {
                    val parsed = json.decodeFromString<BaselineFile>(file.readText())
                    require(parsed.schema == 1) { "Unsupported baseline schema version: ${parsed.schema}" }
                    validateTargetMatch(file, parsed, projectName, modulePath)
                    parsed
                } else {
                    null
                }
                val existingEntriesById: Map<String, BaselineEntry> = existingFile?.entries
                    ?.associateBy { it.id }
                    .orEmpty()
                val existingAllIds: Set<String> = if (existingFile != null) {
                    (existingFile.ids + existingFile.entries.map { it.id }).toSet()
                } else {
                    emptySet()
                }

                // Protect non-empty baseline from accidental wipe on an empty-scope run
                if (evaluatedCandidateIds != null && evaluatedCandidateIds.isEmpty() && !replace && existingAllIds.isNotEmpty()) {
                    return@use BaselineWriteResult(
                        written = false,
                        totalCount = existingAllIds.size,
                        keptCount = existingAllIds.size,
                        removedCount = 0,
                        skippedReason = "empty-scope",
                    )
                }

                val currentGaps = report.findings
                    .filter { it.status.isGap }
                    .distinctBy { it.id }

                val mergedEntries = LinkedHashMap<String, BaselineEntry>()
                var keptOutOfScope = 0
                if (!replace && evaluatedCandidateIds != null && existingFile != null) {
                    for (entry in existingFile.entries) {
                        if (entry.id !in evaluatedCandidateIds) {
                            mergedEntries[entry.id] = entry
                            keptOutOfScope++
                        }
                    }
                    // Preserve legacy id-only entries outside evaluated scope as minimal entries
                    for (legacyId in existingFile.ids) {
                        if (legacyId !in evaluatedCandidateIds && legacyId !in mergedEntries) {
                            mergedEntries[legacyId] = BaselineEntry(
                                id = legacyId,
                                file = "",
                                line = 0,
                                rule = "",
                                expression = "",
                                mutation = "",
                                reason = "",
                            )
                            keptOutOfScope++
                        }
                    }
                }

                for (g in currentGaps) {
                    val prevReason = existingEntriesById[g.id]?.reason.orEmpty()
                    mergedEntries[g.id] = BaselineEntry(
                        id = g.id,
                        file = g.file,
                        line = g.line,
                        rule = g.rule,
                        expression = g.expression,
                        mutation = g.mutation,
                        reason = prevReason,
                        replacement = g.replacement,
                        comparison = g.comparison,
                    )
                }

                val sortedEntries = mergedEntries.values.sortedWith(
                    compareBy({ it.file }, { it.line }, { it.rule }, { it.id }),
                )
                val newIdSet = sortedEntries.map { it.id }.toSet()
                val removedCount = existingAllIds.count { it !in newIdSet }

                val effectiveProjectName = projectName ?: existingFile?.projectName
                val effectiveModulePath = if (projectName != null || modulePath != null) {
                    normalizeModulePath(modulePath) ?: ROOT_MODULE_SENTINEL
                } else {
                    normalizeModulePath(existingFile?.modulePath)
                }
                val payload = json.encodeToString(
                    BaselineFile(
                        projectName = effectiveProjectName,
                        modulePath = effectiveModulePath,
                        ids = sortedEntries.map { it.id },
                        entries = sortedEntries,
                    ),
                ) + "\n"
                val tmp = File(parentDir, ".${file.name}.${ProcessHandle.current().pid()}.${Thread.currentThread().threadId()}.tmp")
                tmp.writeText(payload)
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                BaselineWriteResult(
                    written = true,
                    totalCount = sortedEntries.size,
                    keptCount = keptOutOfScope,
                    removedCount = removedCount,
                )
                } finally {
                    runCatching { lock.release() }
                }
            }
        }
    }

    /**
     * Backward-compatible wrapper returning whether [file] was written.
     */
    fun writeIfComplete(
        file: File,
        report: CampaignReport,
        evaluatedCandidateIds: Set<String>? = null,
        replace: Boolean = false,
        projectName: String? = null,
        modulePath: String? = null,
    ): Boolean = writeIfCompleteDetailed(
        file = file,
        report = report,
        evaluatedCandidateIds = evaluatedCandidateIds,
        replace = replace,
        projectName = projectName,
        modulePath = modulePath,
    ).written

    /**
     * Loads gap/unreached finding entries (including file, line, rule, expression, mutation)
     * from a previous schema-1 JSON or JSONL report for `--replay-survivors`.
     */
    fun loadSurvivorEntriesFromReport(file: File): List<SurvivorReportEntry> {
        require(file.isFile) { "Report file not found: ${file.path}" }
        val text = file.readText().trim()
        if (text.isEmpty()) return emptyList()
        if (text.startsWith("{") && text.contains("\"findings\"")) {
            val report = json.decodeFromString<CampaignReport>(text)
            return report.findings
                .filter { it.status.isGap || it.status == FindingStatus.UNREACHED }
                .distinctBy { it.id }
                .map {
                    SurvivorReportEntry(
                        id = it.id,
                        file = it.file,
                        line = it.line,
                        rule = it.rule,
                        expression = it.expression,
                        mutation = it.mutation,
                    )
                }
        }
        val entries = LinkedHashMap<String, SurvivorReportEntry>()
        for (line in text.lines()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val finding = runCatching { json.decodeFromString<tmt.kotlin.model.Finding>(trimmed) }.getOrNull()
            if (finding != null && (finding.status.isGap || finding.status == FindingStatus.UNREACHED)) {
                entries[finding.id] = SurvivorReportEntry(
                    id = finding.id,
                    file = finding.file,
                    line = finding.line,
                    rule = finding.rule,
                    expression = finding.expression,
                    mutation = finding.mutation,
                )
            }
        }
        return entries.values.toList()
    }

    /**
     * Loads gap finding IDs from a previous schema-1 JSON or JSONL report for `--replay-survivors`.
     */
    fun loadSurvivorIdsFromReport(file: File): Set<String> =
        loadSurvivorEntriesFromReport(file).map { it.id }.toSet()
}
