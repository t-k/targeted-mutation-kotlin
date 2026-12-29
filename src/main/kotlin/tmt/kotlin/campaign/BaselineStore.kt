package tmt.kotlin.campaign

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import tmt.kotlin.model.CampaignReport
import tmt.kotlin.model.ComparisonInfo
import tmt.kotlin.model.FindingId
import tmt.kotlin.model.FindingStatus
import java.io.File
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

data class BaselineMatchResult(
    val matched: Boolean,
    val mismatchReason: String? = null,
    val migratedFromId: String? = null,
)

data class BaselineIndex(
    val ids: Set<String> = emptySet(),
    val entriesById: Map<String, BaselineEntry> = emptyMap(),
) {
    val allIds: Set<String>
        get() = if (entriesById.isEmpty()) ids else ids + entriesById.keys

    fun isEmpty(): Boolean = ids.isEmpty() && entriesById.isEmpty()

    /**
     * Checks whether a candidate/finding matches a baseline entry.
     *
     * Legacy ID-only entries (present in `ids` without structured metadata) remain accepted for
     * exact-ID backward compatibility. Entries with structured metadata (`file`, `rule`,
     * `expression`, `mutation`, `replacement`, `comparison`) are guard-verified so a colliding
     * or stale entry can never silently suppress a different gap. When [legacyId] differs from
     * [id] (e.g. expressions containing consecutive whitespace inside string literals), migration
     * from [legacyId] is allowed only when structured metadata matches exactly.
     */
    fun checkMatch(
        id: String,
        file: String,
        rule: String,
        expression: String,
        mutation: String,
        replacement: String? = null,
        comparison: ComparisonInfo? = null,
        legacyId: String? = null,
    ): BaselineMatchResult {
        if (id in ids || id in entriesById) {
            val entry = entriesById[id] ?: return BaselineMatchResult(matched = true)
            if (!hasStructuredMetadata(entry)) {
                return BaselineMatchResult(matched = true)
            }
            val diffs = compareMetadata(entry, file, rule, expression, mutation, replacement, comparison)
            return if (diffs.isEmpty()) {
                BaselineMatchResult(matched = true)
            } else {
                BaselineMatchResult(
                    matched = false,
                    mismatchReason = "Baseline entry '$id' did not match current finding metadata (${diffs.joinToString(", ")}) and was not applied.",
                )
            }
        }

        if (legacyId != null && legacyId != id && (legacyId in ids || legacyId in entriesById)) {
            val legacyEntry = entriesById[legacyId]
            if (legacyEntry == null || !hasCompleteMigrationMetadata(legacyEntry)) {
                return BaselineMatchResult(
                    matched = false,
                    mismatchReason = "Legacy baseline entry '$legacyId' cannot be safely migrated for finding '$id' (requires complete file/rule/expression/mutation metadata); regenerate the baseline with --write-baseline.",
                )
            }
            val diffs = compareMetadata(legacyEntry, file, rule, expression, mutation, replacement, comparison)
            return if (diffs.isEmpty()) {
                BaselineMatchResult(matched = true, migratedFromId = legacyId)
            } else {
                BaselineMatchResult(
                    matched = false,
                    mismatchReason = "Legacy baseline entry '$legacyId' did not match current finding '$id' metadata (${diffs.joinToString(", ")}) and was not applied.",
                )
            }
        }

        return BaselineMatchResult(matched = false)
    }

    companion object {
        val EMPTY = BaselineIndex()

        internal fun hasStructuredMetadata(entry: BaselineEntry): Boolean =
            entry.file.isNotEmpty() ||
                entry.rule.isNotEmpty() ||
                entry.expression.isNotEmpty() ||
                entry.mutation.isNotEmpty() ||
                entry.replacement != null ||
                entry.comparison != null

        internal fun hasCompleteMigrationMetadata(entry: BaselineEntry): Boolean =
            entry.file.isNotEmpty() &&
                entry.rule.isNotEmpty() &&
                entry.expression.isNotEmpty() &&
                entry.mutation.isNotEmpty()

        private fun normalizeLineEndings(s: String): String =
            s.replace("\r\n", "\n").replace("\r", "\n")

        private fun compareMetadata(
            entry: BaselineEntry,
            file: String,
            rule: String,
            expression: String,
            mutation: String,
            replacement: String?,
            comparison: ComparisonInfo?,
        ): List<String> {
            val diffs = mutableListOf<String>()
            if (entry.file.isNotEmpty() && entry.file.replace('\\', '/') != file.replace('\\', '/')) {
                diffs.add("file '${entry.file}' != '$file'")
            }
            if (entry.rule.isNotEmpty() && entry.rule != rule) {
                diffs.add("rule '${entry.rule}' != '$rule'")
            }
            if (entry.expression.isNotEmpty() &&
                FindingId.normalizeCodePreservingLiterals(entry.expression) != FindingId.normalizeCodePreservingLiterals(expression)
            ) {
                diffs.add("expression '${entry.expression}' != '$expression'")
            }
            if (entry.mutation.isNotEmpty()) {
                val normEntryMut = FindingId.normalizeCodePreservingLiterals(entry.mutation)
                val normMut = FindingId.normalizeCodePreservingLiterals(mutation)
                val gitRevertLegacyCompat = (rule == "git-revert" || entry.rule == "git-revert") && (
                    (entry.mutation.startsWith("revert hunk") && mutation.startsWith("revert hunk")) ||
                        (entry.mutation.startsWith("remove added lines (addedOnly") && mutation.startsWith("remove added lines (addedOnly"))
                    )
                if (normEntryMut != normMut && !gitRevertLegacyCompat) {
                    diffs.add("mutation '${entry.mutation}' != '$mutation'")
                }
            }
            if (entry.replacement != null) {
                if (replacement == null) {
                    diffs.add("replacement '${entry.replacement}' missing")
                } else {
                    val repMatches = if (rule == "git-revert" || entry.rule == "git-revert") {
                        normalizeLineEndings(entry.replacement) == normalizeLineEndings(replacement)
                    } else {
                        FindingId.normalizeCodePreservingLiterals(entry.replacement) ==
                            FindingId.normalizeCodePreservingLiterals(replacement)
                    }
                    if (!repMatches) {
                        diffs.add("replacement '${entry.replacement}' != '$replacement'")
                    }
                }
            }
            if (entry.comparison != null) {
                val expectedCmp = entry.comparison
                if (comparison == null) {
                    diffs.add("comparison '${expectedCmp.lhs} ${expectedCmp.op} ${expectedCmp.rhs}' missing")
                } else {
                    val lhsMatch = FindingId.normalizeCodePreservingLiterals(expectedCmp.lhs) ==
                        FindingId.normalizeCodePreservingLiterals(comparison.lhs)
                    val opMatch = expectedCmp.op.trim() == comparison.op.trim()
                    val rhsMatch = FindingId.normalizeCodePreservingLiterals(expectedCmp.rhs) ==
                        FindingId.normalizeCodePreservingLiterals(comparison.rhs)
                    if (!lhsMatch || !opMatch || !rhsMatch) {
                        diffs.add(
                            "comparison '${expectedCmp.lhs} ${expectedCmp.op} ${expectedCmp.rhs}' != " +
                                "'${comparison.lhs} ${comparison.op} ${comparison.rhs}'",
                        )
                    }
                }
            }
            return diffs
        }
    }
}

/**
 * Reads and atomically writes `.tmt-baseline.json` files for incremental CI adoption.
 * Stores human-reviewable metadata (`entries`) alongside `ids` for PR diff reviewability,
 * enforces the TLA+ safety invariant (never overwrites a baseline when `incomplete > 0`),
 * protects existing entries from accidental empty-scope/partial-scope deletion, validates
 * project/module metadata on both read and write, and serializes concurrent writes via file lock.
 */
object BaselineStore {
    internal fun lockFileFor(file: File): File = File(file.absoluteFile.parentFile, ".${file.name}.lock")

    const val ROOT_MODULE_SENTINEL = "<root>"

    private val jvmFileLocks = ConcurrentHashMap<String, Any>()

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
    }

    private fun deduplicateEntries(entries: List<BaselineEntry>): LinkedHashMap<String, BaselineEntry> {
        val entriesMap = LinkedHashMap<String, BaselineEntry>()
        for (entry in entries) {
            val prev = entriesMap[entry.id]
            // Never let a trailing empty-metadata row erase an earlier structured guard entry
            if (prev == null || BaselineIndex.hasStructuredMetadata(entry) || !BaselineIndex.hasStructuredMetadata(prev)) {
                entriesMap[entry.id] = entry
            }
        }
        return entriesMap
    }

    fun loadDetailed(
        file: File,
        expectedProjectName: String? = null,
        expectedModulePath: String? = null,
    ): BaselineIndex {
        require(file.isFile) { "Baseline file not found: ${file.path}" }
        val parsed = json.decodeFromString<BaselineFile>(file.readText())
        require(parsed.schema == 1) { "Unsupported baseline schema version: ${parsed.schema}" }
        validateTargetMatch(file, parsed, expectedProjectName, expectedModulePath)
        return BaselineIndex(
            ids = parsed.ids.toSet(),
            entriesById = deduplicateEntries(parsed.entries),
        )
    }

    fun load(
        file: File,
        expectedProjectName: String? = null,
        expectedModulePath: String? = null,
    ): Set<String> = loadDetailed(
        file = file,
        expectedProjectName = expectedProjectName,
        expectedModulePath = expectedModulePath,
    ).allIds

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
        migratedLegacyIds: Map<String, String> = emptyMap(),
    ): BaselineWriteResult {
        if (report.counts.incomplete > 0) {
            return BaselineWriteResult(written = false, totalCount = 0, skippedReason = "incomplete")
        }

        val parentDir = file.absoluteFile.parentFile ?: File(".")
        requireRegularOutput(file, "Baseline")
        parentDir.mkdirs()
        val lockFile = lockFileFor(file)
        val jvmMonitor = jvmFileLocks.computeIfAbsent(lockFile.canonicalPath) { Any() }

        return synchronized(jvmMonitor) {
            CampaignFile(lockFile).use {
                val existingFile: BaselineFile? = if (file.isFile) {
                    val parsed = json.decodeFromString<BaselineFile>(file.readText())
                    require(parsed.schema == 1) { "Unsupported baseline schema version: ${parsed.schema}" }
                    validateTargetMatch(file, parsed, projectName, modulePath)
                    parsed
                } else {
                    null
                }
                val existingEntriesById: Map<String, BaselineEntry> = existingFile?.entries
                    ?.let(::deduplicateEntries)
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

                // Only replace migrated legacy IDs whose corresponding new ID was actually evaluated
                // (never drop legacy entries for UNREACHED candidates).
                val effectiveEvaluatedIds = if (evaluatedCandidateIds != null && migratedLegacyIds.isNotEmpty()) {
                    evaluatedCandidateIds + migratedLegacyIds.filterKeys { it in evaluatedCandidateIds }.values
                } else {
                    evaluatedCandidateIds
                }
                val mergedEntries = LinkedHashMap<String, BaselineEntry>()
                var keptOutOfScope = 0
                if (!replace && effectiveEvaluatedIds != null && existingFile != null) {
                    for ((entryId, entry) in existingEntriesById) {
                        if (entryId !in effectiveEvaluatedIds) {
                            mergedEntries[entryId] = entry
                            keptOutOfScope++
                        }
                    }
                    // Preserve legacy id-only entries outside evaluated scope as minimal entries
                    for (legacyId in existingFile.ids) {
                        if (legacyId !in effectiveEvaluatedIds && legacyId !in mergedEntries) {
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
                    val prevReason = existingEntriesById[g.id]?.reason?.ifEmpty { null }
                        ?: migratedLegacyIds[g.id]?.let { existingEntriesById[it]?.reason }
                        ?: ""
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
                try {
                    tmp.writeText(payload)
                    requireRegularOutput(file, "Baseline")
                    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } finally {
                    Files.deleteIfExists(tmp.toPath())
                }
                BaselineWriteResult(
                    written = true,
                    totalCount = sortedEntries.size,
                    keptCount = keptOutOfScope,
                    removedCount = removedCount,
                )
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
    fun loadSurvivorEntriesFromReport(file: File): List<SurvivorReportEntry> =
        loadReplayReport(file).survivors

    internal data class ReplayReport(val survivors: List<SurvivorReportEntry>, val priorReportCount: Int)

    internal fun loadReplayReport(file: File): ReplayReport {
        require(file.isFile) { "Report file not found: ${file.path}" }
        val text = file.readText().trim()
        if (text.isEmpty()) return ReplayReport(emptyList(), 0)
        if (text.startsWith("{") && text.contains("\"findings\"")) {
            val report = json.decodeFromString<CampaignReport>(text)
            val survivors = report.findings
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
            return ReplayReport(survivors, report.findings.map { it.id }.toSet().size)
        }
        val ids = mutableSetOf<String>()
        val entries = LinkedHashMap<String, SurvivorReportEntry>()
        for (line in text.lines()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val finding = runCatching { json.decodeFromString<tmt.kotlin.model.Finding>(trimmed) }.getOrNull()
            if (finding == null) continue
            ids.add(finding.id)
            if (finding.status.isGap || finding.status == FindingStatus.UNREACHED) {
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
        return ReplayReport(entries.values.toList(), ids.size)
    }

    /**
     * Loads gap finding IDs from a previous schema-1 JSON or JSONL report for `--replay-survivors`.
     */
    fun loadSurvivorIdsFromReport(file: File): Set<String> =
        loadSurvivorEntriesFromReport(file).map { it.id }.toSet()
}
