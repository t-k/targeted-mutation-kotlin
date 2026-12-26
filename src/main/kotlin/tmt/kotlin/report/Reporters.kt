package tmt.kotlin.report

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import tmt.kotlin.ast.MutationCatalog
import tmt.kotlin.model.CampaignReport
import tmt.kotlin.model.Finding
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.Sanitize
import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption

enum class OutputFormat(val cliName: String) {
    TEXT("text"),
    JSON("json"),
    JSONL("jsonl"),
    SARIF("sarif"),
    MARKDOWN("markdown"),
    ;

    companion object {
        fun parse(raw: String): OutputFormat? = when (raw.trim().lowercase()) {
            "md", "markdown" -> MARKDOWN
            else -> entries.firstOrNull { it.cliName.equals(raw.trim(), ignoreCase = true) }
        }
    }
}

sealed interface ExplainResolution {
    data class Matched(val finding: Finding) : ExplainResolution
    data class Ambiguous(val matches: List<Finding>) : ExplainResolution
    data object NotFound : ExplainResolution
}

data class EmitTodosResult(
    val written: Boolean,
    val count: Int,
    val path: String,
    val skippedReason: String? = null,
)

data class FileSummaryRow(
    val file: String,
    val killed: Int,
    val reportedGaps: Int,
    val suppressedGaps: Int,
    val unreached: Int,
    val incomplete: Int,
)

object Reporters {
    private val prettyJson = Json {
        prettyPrint = true
        encodeDefaults = true
        explicitNulls = false
    }

    private val compactJson = Json {
        prettyPrint = false
        encodeDefaults = true
        explicitNulls = false
    }

    fun format(
        report: CampaignReport,
        format: OutputFormat,
        showUnreached: Boolean = false,
        showNonViable: Boolean = false,
        compactMarkdown: Boolean = false,
    ): String = when (format) {
        OutputFormat.TEXT -> formatText(report, showUnreached, showNonViable)
        OutputFormat.JSON -> formatJson(report)
        OutputFormat.JSONL -> formatJsonl(report)
        OutputFormat.SARIF -> formatSarif(report)
        OutputFormat.MARKDOWN -> formatMarkdown(report, showUnreached, showNonViable, compactSummary = compactMarkdown)
    }

    internal fun visibleFindings(
        report: CampaignReport,
        showUnreached: Boolean = false,
        showNonViable: Boolean = false,
    ): List<Finding> = report.findings
        .filter { f ->
            when {
                f.status == FindingStatus.KILLED -> false
                f.status == FindingStatus.UNREACHED -> showUnreached
                f.status == FindingStatus.NON_VIABLE -> showNonViable
                f.status.isGap && f.suppression != null -> false
                else -> true
            }
        }
        .sortedWith(compareBy({ it.file }, { it.line }, { it.column }, { it.rule }, { it.mutation }))

    internal fun unloadedFiles(report: CampaignReport): List<Pair<String, Int>> {
        val byFile = report.findings.groupBy { it.file }
        return byFile.entries
            .filter { (_, list) -> list.isNotEmpty() && list.all { it.status == FindingStatus.UNREACHED } }
            .map { (file, list) -> file to list.size }
            .sortedBy { it.first }
    }

    internal fun fileSummaryRows(report: CampaignReport): List<FileSummaryRow> {
        val byFile = report.findings.groupBy { it.file }
        return byFile.entries
            .sortedBy { it.key }
            .map { (file, list) ->
                FileSummaryRow(
                    file = file,
                    killed = list.count { it.status == FindingStatus.KILLED },
                    reportedGaps = list.count { it.status.isGap && it.suppression == null },
                    suppressedGaps = list.count { it.status.isGap && it.suppression != null },
                    unreached = list.count { it.status == FindingStatus.UNREACHED },
                    incomplete = list.count { it.status.isIncomplete },
                )
            }
    }

    fun formatMarkdown(
        report: CampaignReport,
        showUnreached: Boolean = false,
        showNonViable: Boolean = false,
        compactSummary: Boolean = false,
    ): String {
        val sb = StringBuilder()
        val c = report.counts
        val statusBadge = when {
            report.evaluation == "baseline-failed" || report.baselineFailure != null || report.exitCode == 1 ->
                "BASELINE FAILED"
            report.interrupted == true ->
                "INTERRUPTED (${c.incomplete} incomplete, ${c.survivorBreakdown.reported} gaps)"
            report.exitCode == 0 && c.sites == 0 ->
                "NO SITES (0 candidates)"
            report.exitCode == 0 && c.mutantsRun == 0 && c.unreached > 0 ->
                "UNREACHED (0 mutants evaluated, ${c.unreached} unreached)"
            report.exitCode == 0 && c.mutantsRun == 0 && c.nonViable > 0 ->
                "NO VIABLE MUTANTS (0 evaluated, ${c.nonViable} non-viable)"
            // --no-fail-on-gaps exits 0 although gaps remain.
            report.exitCode == 0 && c.survivorBreakdown.reported > 0 &&
                !(report.ignoresLikelyEquivalent && c.survivorBreakdown.reported == c.survivorBreakdown.likelyEquivalent) ->
                "GAPS FOUND (${c.survivorBreakdown.reported})"
            report.exitCode == 0 && c.survivorBreakdown.reported > 0 ->
                "PASS (0 actionable gaps, ${c.survivorBreakdown.likelyEquivalent} likely-equivalent ignored)"
            report.exitCode == 0 -> "PASS (0 gaps)"
            report.exitCode == 2 -> "GAPS FOUND (${c.survivorBreakdown.reported})"
            else -> "INCOMPLETE (${c.incomplete})"
        }
        sb.append("## targeted-mutation-kotlin: $statusBadge\n\n")

        if (report.baselineFailure != null) {
            val bf = report.baselineFailure
            sb.append("- **Task:** `${escapeMd(bf.task)}` | **Timed out:** ${bf.timedOut} | **Duration:** ${bf.durationMs}ms | **Executed tests:** ${bf.executedTests}\n")
            sb.append("- **Message:** ${escapeMdText(bf.message)}\n")
            if (bf.failedTests.isNotEmpty()) {
                sb.append("- **Failed tests:** ${bf.failedTests.take(10).joinToString(", ") { "`${escapeMd(it)}`" }}\n")
            }
            sb.append("\n")
            appendMarkdownDiagnosticsAndWarnings(sb, report)
            return sb.toString()
        }

        val likelyEqPart = if (c.survivorBreakdown.likelyEquivalent > 0) ", ${c.survivorBreakdown.likelyEquivalent} likely-equivalent" else ""
        val timedOutPart = if (c.timedOut > 0) " | **Timed out:** ${c.timedOut}" else ""
        val priorPart = if (c.skippedPriorReport > 0) " | **Skipped (prior report):** ${c.skippedPriorReport}" else ""
        val resumedPart = if (c.resumed > 0) " | **Resumed (checkpoint):** ${c.resumed}" else ""
        val baselinePart = report.baselineSkippedReason?.let { " | **Baseline run:** skipped (`${escapeMd(it)}`)" }.orEmpty()
        sb.append(
            "- **Profile:** `${report.profile.cliName}` | **Sites:** ${c.sites} | **Killed:** ${c.killed} | " +
                "**Survived:** ${c.survived} (${c.survivorBreakdown.reported} reported, ${c.survivorBreakdown.suppressed} suppressed$likelyEqPart) | " +
                "**Unreached:** ${c.unreached} | **Non-viable:** ${c.nonViable} | **Incomplete:** ${c.incomplete}$timedOutPart$priorPart$resumedPart$baselinePart | " +
                "**Replays:** ${c.mutationReplays} (${c.avoided} avoided) | **Source runs:** ${c.sourceRuns}\n\n",
        )
        val visible = visibleFindings(report, showUnreached, showNonViable)

        if (visible.isEmpty()) {
            when {
                c.sites == 0 -> sb.append("No mutation candidates matched the selected scope.\n")
                c.mutantsRun == 0 && c.unreached > 0 ->
                    sb.append("No mutation sites were reached by tests (0 mutants evaluated; ${c.unreached} unreached).\n")
                c.mutantsRun == 0 && c.nonViable > 0 ->
                    sb.append("All mutation candidates were non-viable (0 mutants evaluated; ${c.nonViable} non-viable).\n")
                else -> sb.append("No unsuppressed mutation gaps found.\n")
            }
        } else {
            if (compactSummary) {
                sb.append("<details>\n<summary>Findings (${visible.size})</summary>\n\n")
            }
            sb.append("| Status | Location | Rule | ID | Expression -> Mutation | Guidance |\n")
            sb.append("| --- | --- | --- | --- | --- | --- |\n")
            for (f in visible) {
                val loc = "`${escapeMd(formatLocation(f.file, f.line, f.column))}`"
                val idCell = "`${escapeMd(f.id)}`"
                val exprMut = "`${escapeMd(f.expression)}` -> `${escapeMd(f.mutation)}` `[${f.evidence.wireName}]`"
                val guide = buildList {
                    f.thresholdInterval?.let { add("interval `${escapeMd(it.low ?: "-inf")}..${escapeMd(it.high ?: "+inf")}`") }
                    f.distinguishingInput?.let { add("try `${escapeMd(it)}`") }
                    f.likelyEquivalentReason?.let { add("likely-equivalent: ${escapeMdText(it)}") }
                    f.ignoreSnippet?.let { add("suppress: `${escapeMd(it)}`") }
                    if (f.likelyEquivalentReason == null || f.status != FindingStatus.ASSERTION_GAP) {
                        f.suggestion?.let { add("`${escapeMd(it.code)}`") }
                    }
                    if (f.status == FindingStatus.ASSERTION_GAP && f.observedTests.isNotEmpty()) {
                        add("observed in ${f.observedTests.take(2).joinToString(", ") { "`${escapeMd(it)}`" }}")
                    } else if (f.status == FindingStatus.INPUT_GAP && f.observedTests.isNotEmpty()) {
                        add("reached by ${f.observedTests.take(2).joinToString(", ") { "`${escapeMd(it)}`" }}")
                    }
                    f.detail?.let { add(escapeMdText(it)) }
                }.joinToString("; ")
                sb.append("| **${f.status.textLabel}** | $loc | `${escapeMd(f.rule)}` | $idCell | $exprMut | $guide |\n")
            }
            if (compactSummary) {
                sb.append("\n</details>\n")
            }
        }

        val unloaded = unloadedFiles(report)
        if (unloaded.isNotEmpty()) {
            sb.append("\n### Unloaded by Tests\n\n")
            for ((file, count) in unloaded) {
                sb.append("- `${escapeMd(file)}` ($count unreached edits; consider `--exclude`)\n")
            }
        }

        val rows = fileSummaryRows(report)
        if (rows.size > 1 || rows.any { it.reportedGaps > 0 || it.incomplete > 0 }) {
            if (compactSummary) {
                sb.append("\n<details>\n<summary>Summary by File (${rows.size})</summary>\n\n")
            } else {
                sb.append("\n### Summary by File\n\n")
            }
            sb.append("| File | Killed | Gaps | Suppressed | Unreached | Incomplete |\n")
            sb.append("| --- | ---: | ---: | ---: | ---: | ---: |\n")
            for (r in rows) {
                sb.append("| `${escapeMd(r.file)}` | ${r.killed} | ${r.reportedGaps} | ${r.suppressedGaps} | ${r.unreached} | ${r.incomplete} |\n")
            }
            if (compactSummary) {
                sb.append("\n</details>\n")
            }
        }

        appendMarkdownDiagnosticsAndWarnings(sb, report)
        return sb.toString()
    }

    private fun appendMarkdownDiagnosticsAndWarnings(sb: StringBuilder, report: CampaignReport) {
        report.workerDiagnostics?.takeIf { it.isNotEmpty() }?.let { diags ->
            sb.append("\n### Worker Diagnostics\n\n")
            for (d in diags) {
                val locPart = if (d.file != null && d.line != null) " at=`${escapeMd(d.file)}:${d.line}`" else ""
                val testPart = d.testName?.let { " test=`${escapeMd(it)}`" }.orEmpty()
                val mutPart = d.sampleMutantId?.let { " mutant=`${escapeMd(it)}`" }.orEmpty()
                val prevPart = d.previousMutantId?.let { " after=`${escapeMd(it)}`" }.orEmpty()
                sb.append("- **${escapeMd(d.reason)}** (${d.count}x)$locPart$testPart$mutPart$prevPart\n")
            }
        }
        report.warnings?.takeIf { it.isNotEmpty() }?.let { warns ->
            sb.append("\n### Warnings\n\n")
            for (w in warns) {
                sb.append("- ${escapeMdText(w)}\n")
            }
        }
    }

    internal fun formatLocation(file: String, line: Int, column: Int): String =
        if (column >= 1) "$file:$line:$column" else "$file:$line"

    internal fun escapeMd(s: String): String =
        s.replace("|", "\\|").replace("\r\n", " ").replace("\n", " ").replace("\r", " ").replace("`", "'")

    internal fun escapeMdText(s: String): String =
        escapeMd(s).replace("<", "&lt;").replace(">", "&gt;")

    fun formatText(
        report: CampaignReport,
        showUnreached: Boolean = false,
        showNonViable: Boolean = false,
    ): String {
        val sb = StringBuilder()
        val visible = visibleFindings(report, showUnreached, showNonViable)

        for (f in visible) {
            val file = Sanitize.terminal(f.file)
            val expr = Sanitize.terminal(f.expression)
            val mut = Sanitize.terminal(f.mutation)
            val rule = Sanitize.terminal(f.rule)

            sb.append("${f.status.textLabel} ${formatLocation(file, f.line, f.column)} [$rule] [${Sanitize.terminal(f.id)}]\n")
            sb.append("  expression: $expr\n")
            sb.append("  mutation: $mut [${f.evidence.wireName}]\n")
            f.thresholdInterval?.let { iv ->
                val lo = iv.low ?: "-inf"
                val hi = iv.high ?: "+inf"
                sb.append("  observed-equivalent thresholds: $lo..$hi\n")
            }
            f.distinguishingInput?.let { d ->
                sb.append("  distinguishing input: ${Sanitize.terminal(d)}\n")
            }
            f.likelyEquivalentReason?.let { eq ->
                sb.append("  likely-equivalent: ${Sanitize.terminal(eq)}\n")
            }
            f.ignoreSnippet?.let { ign ->
                sb.append("  suppress: ${Sanitize.terminal(ign)}\n")
            }
            if (f.likelyEquivalentReason == null || f.status != FindingStatus.ASSERTION_GAP) {
                f.suggestion?.let { s ->
                    val badge = if (s.verified) " [verified]" else ""
                    sb.append("  ${Sanitize.terminal(s.description)}$badge\n")
                    sb.append("    ${Sanitize.terminal(s.code)}\n")
                }
            }
            if (f.observedTests.isNotEmpty() && f.status == FindingStatus.ASSERTION_GAP) {
                val tests = f.observedTests.joinToString(", ") { Sanitize.terminal(it) }
                sb.append("  tests that observed the change: $tests\n")
            } else if (f.observedTests.isNotEmpty() && f.status == FindingStatus.INPUT_GAP) {
                val tests = f.observedTests.joinToString(", ") { Sanitize.terminal(it) }
                sb.append("  reached by: $tests\n")
            }
            f.detail?.let { d ->
                sb.append("  detail: ${Sanitize.terminal(d)}\n")
            }
            sb.append('\n')
        }

        val unloaded = unloadedFiles(report)
        if (!showUnreached && unloaded.isNotEmpty()) {
            for ((file, count) in unloaded) {
                sb.append("Unloaded by tests: ${Sanitize.terminal(file)} ($count unreached edits; consider --exclude)\n")
            }
            sb.append('\n')
        }

        val rows = fileSummaryRows(report)
        if (rows.size > 1) {
            sb.append("summary by file:\n")
            for (r in rows) {
                sb.append(
                    "  ${Sanitize.terminal(r.file)}: ${r.killed} killed, ${r.reportedGaps} gaps, " +
                        "${r.suppressedGaps} suppressed, ${r.unreached} unreached, ${r.incomplete} incomplete\n",
                )
            }
        }

        val c = report.counts
        val likelyEqPart = if (c.survivorBreakdown.likelyEquivalent > 0) ", ${c.survivorBreakdown.likelyEquivalent} likely-equivalent" else ""
        val auditSuffix = buildString {
            if (c.auditRuns > 0) append(", ${c.auditRuns} audited (${c.auditMatched} matched)")
            if (c.auditInconclusive > 0) append(", ${c.auditInconclusive} inconclusive")
        }
        val priorSuffix = if (c.skippedPriorReport > 0) ", ${c.skippedPriorReport} skipped (prior report)" else ""
        val resumedSuffix = if (c.resumed > 0) ", ${c.resumed} resumed from checkpoint" else ""
        val graceExitSuffix = if (c.killGraceExited > 0) ", ${c.killGraceExited} exited within kill-grace" else ""
        val forcedKillSuffix = if (c.forcedKills > 0) ", ${c.forcedKills} forced kills (raise --kill-grace)" else ""
        val fallbackSuffix = c.sourceFallbackReasons?.takeIf { it.isNotEmpty() }?.let { reasons ->
            " (source fallbacks: " + reasons.entries.sortedBy { it.key }.joinToString(", ") { "${it.key}=${it.value}" } + ")"
        }.orEmpty()
        sb.append(
            "${c.sites} sites, ${c.mutationReplays} probe replays (${c.avoided} avoided), " +
                "${c.sourceRuns} source runs$fallbackSuffix, ${c.killed} killed, ${c.survived} survived " +
                "(${c.survivorBreakdown.reported} reported, ${c.survivorBreakdown.suppressed} suppressed$likelyEqPart), " +
                "${c.unreached} unreached, ${c.nonViable} non-viable, ${c.incomplete} incomplete$priorSuffix$resumedSuffix$auditSuffix$graceExitSuffix$forcedKillSuffix\n",
        )
        report.baselineSkippedReason?.let { reason ->
            sb.append("baseline test run skipped (${Sanitize.terminal(reason)})\n")
        }
        if (c.survivorBreakdown.suppressed > 0 && report.baselineApplied != null) {
            sb.append("baseline applied: ${Sanitize.terminal(report.baselineApplied)}\n")
        }
        report.workerDiagnostics?.takeIf { it.isNotEmpty() }?.let { diags ->
            sb.append("worker diagnostics:\n")
            for (d in diags) {
                val locPart = if (d.file != null && d.line != null) " at=${Sanitize.terminal(d.file)}:${d.line}" else ""
                val testPart = d.testName?.let { " test=${Sanitize.terminal(it)}" }.orEmpty()
                val mutPart = d.sampleMutantId?.let { " mutant=${Sanitize.terminal(it)}" }.orEmpty()
                val prevPart = d.previousMutantId?.let { " after=${Sanitize.terminal(it)}" }.orEmpty()
                sb.append("  - ${Sanitize.terminal(d.reason)} (${d.count}x)$locPart$testPart$mutPart$prevPart\n")
            }
        }
        report.warnings?.forEach { w ->
            sb.append("warning: ${Sanitize.terminal(w)}\n")
        }
        return sb.toString()
    }

    fun resolveExplainTarget(report: CampaignReport, query: String): ExplainResolution {
        val q = query.trim()
        if (q.isEmpty()) return ExplainResolution.NotFound

        // 1. Exact findingId match (highest priority even when multiple findings share a site)
        report.findings.firstOrNull { it.id == q }?.let { return ExplainResolution.Matched(it) }

        // 2. Exact site match (`file:line:col` or `file:line`, normalizing Windows separators and leading `./` symmetrically)
        fun normalizeSitePath(p: String): String = p.replace('\\', '/').removePrefix("./")
        val qSite = normalizeSitePath(q)
        val siteColMatches = report.findings.filter { "${normalizeSitePath(it.file)}:${it.line}:${it.column}" == qSite }
        if (siteColMatches.size == 1) return ExplainResolution.Matched(siteColMatches.first())
        if (siteColMatches.size > 1) return ExplainResolution.Ambiguous(siteColMatches)

        val siteLineMatches = report.findings.filter { "${normalizeSitePath(it.file)}:${it.line}" == qSite }
        if (siteLineMatches.size == 1) return ExplainResolution.Matched(siteLineMatches.first())
        if (siteLineMatches.size > 1) return ExplainResolution.Ambiguous(siteLineMatches)

        // 3. Unique findingId prefix match
        val prefixMatches = report.findings.filter { it.id.startsWith(q) }
        return when (prefixMatches.size) {
            0 -> ExplainResolution.NotFound
            1 -> ExplainResolution.Matched(prefixMatches.first())
            else -> ExplainResolution.Ambiguous(prefixMatches)
        }
    }

    fun formatExplain(finding: Finding): String {
        val sb = StringBuilder()
        sb.append("${finding.status.textLabel} ${formatLocation(Sanitize.terminal(finding.file), finding.line, finding.column)} [${Sanitize.terminal(finding.rule)}]\n")
        sb.append("  id: ${Sanitize.terminal(finding.id)}\n")
        sb.append("  evidence: ${finding.evidence.wireName}\n")
        sb.append("  expression: ${Sanitize.terminal(finding.expression)}\n")
        sb.append("  mutation: ${Sanitize.terminal(finding.mutation)}\n")
        finding.replacement?.let {
            sb.append("  replacement: ${Sanitize.terminal(it)}\n")
        }
        finding.comparison?.let { cmp ->
            sb.append("  comparison: lhs=${Sanitize.terminal(cmp.lhs)}, op=${Sanitize.terminal(cmp.op)}, rhs=${Sanitize.terminal(cmp.rhs)}\n")
        }
        finding.thresholdInterval?.let { iv ->
            sb.append("  observed-equivalent thresholds: ${iv.low ?: "-inf"}..${iv.high ?: "+inf"}\n")
        }
        finding.distinguishingInput?.let {
            sb.append("  distinguishing input: ${Sanitize.terminal(it)}\n")
        }
        if (finding.observedTests.isNotEmpty()) {
            sb.append("  reaching tests (${finding.observedTests.size}): ${finding.observedTests.joinToString(", ") { Sanitize.terminal(it) }}\n")
        }
        finding.suppression?.let {
            sb.append("  suppression: ${Sanitize.terminal(it)}\n")
        }
        finding.likelyEquivalentReason?.let {
            sb.append("  likely-equivalent: ${Sanitize.terminal(it)}\n")
        }
        val ignoreCmd = finding.ignoreSnippet ?: MutationCatalog.formatCopyableIgnore(
            rule = finding.rule,
            column = finding.column,
            mutantTag = finding.mutantTag,
            mutation = finding.mutation,
            reason = finding.likelyEquivalentReason ?: "intentional",
        )
        sb.append("  copyable ignore: ${Sanitize.terminal(ignoreCmd)}\n")
        finding.suggestion?.let { s ->
            sb.append("  suggestion: ${Sanitize.terminal(s.description)}\n")
            sb.append("    ${Sanitize.terminal(s.code)}\n")
        }
        finding.detail?.let {
            sb.append("  detail: ${Sanitize.terminal(it)}\n")
        }
        return sb.toString()
    }

    private val KOTLIN_HARD_KEYWORDS = setOf(
        "as", "break", "class", "continue", "do", "else", "false", "for", "fun",
        "if", "in", "interface", "is", "null", "object", "package", "return",
        "super", "this", "throw", "true", "try", "typealias", "typeof", "val",
        "var", "when", "while",
    )

    private fun escapeKotlinString(s: String): String = buildString(s.length) {
        for (ch in s) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '$' -> append("\\$")
                '\r', '\n', '\t' -> append(' ')
                else -> if (ch.code >= 0x20 && ch.code != 0x7F) append(ch)
            }
        }
    }

    private fun sanitizeLineComment(s: String): String =
        s.replace("\r\n", " ").replace("\n", " ").replace("\r", " ").replace("*/", "* /")

    /**
     * Emits JUnit 5 `@Disabled` test stubs for unsuppressed gaps in [report].
     * Safety guarantees:
     * - Skips file creation when there are 0 unsuppressed gaps (avoids empty/broken test suites).
     * - Refuses to overwrite existing files or symlinks (`NOFOLLOW_LINKS` + `CREATE_NEW`).
     * - Also rejects writing through symlinked parent directories.
     */
    fun emitJunitTodos(report: CampaignReport, outFile: File): EmitTodosResult {
        val gaps = report.findings
            .filter { it.status.isGap && it.suppression == null }
            .sortedWith(compareBy({ it.file }, { it.line }, { it.column }, { it.rule }, { it.id }))
        if (gaps.isEmpty()) {
            return EmitTodosResult(
                written = false,
                count = 0,
                path = outFile.path,
                skippedReason = "zero-gaps",
            )
        }

        val path = outFile.toPath().toAbsolutePath().normalize()
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            throw FileAlreadyExistsException(
                outFile.path,
                null,
                "Refusing to overwrite existing file or symlink: ${outFile.path}",
            )
        }
        // Reject symlinked parent directories (ignoring OS-level root symlinks like /var -> /private/var on macOS)
        var parentCheck = outFile.toPath().parent
        while (parentCheck != null && parentCheck.nameCount > 1) {
            if (Files.isSymbolicLink(parentCheck)) {
                throw FileAlreadyExistsException(
                    outFile.path,
                    null,
                    "Refusing to write --emit-todos through symlinked parent directory: $parentCheck",
                )
            }
            parentCheck = parentCheck.parent
        }
        path.parent?.let { Files.createDirectories(it) }

        val rawClass = outFile.nameWithoutExtension
            .replace(Regex("""[^A-Za-z0-9_]"""), "_")
            .let { if (it.isEmpty() || !it[0].isLetter()) "TmtTodoTests" else it }
        val className = if (rawClass in KOTLIN_HARD_KEYWORDS) "${rawClass}Tests" else rawClass

        val sb = StringBuilder()
        sb.append("import org.junit.jupiter.api.Disabled\n")
        sb.append("import org.junit.jupiter.api.Test\n\n")
        sb.append("/**\n")
        sb.append(" * Auto-generated JUnit 5 test stubs from targeted-mutation-kotlin (${gaps.size} gap(s)).\n")
        sb.append(" * Remove @Disabled and implement assertions for each mutation gap.\n")
        sb.append(" */\n")
        sb.append("class $className {\n")
        for ((idx, g) in gaps.withIndex()) {
            val safeName = g.file.substringAfterLast('/').removeSuffix(".kt")
                .replace(Regex("""[^A-Za-z0-9_]"""), "_")
            val colSuffix = if (g.column >= 1) "_C${g.column}" else ""
            val methodName = "gap_${idx + 1}_${safeName}_L${g.line}$colSuffix"
            val loc = formatLocation(g.file, g.line, g.column)
            val escapedReason = escapeKotlinString("${g.status.textLabel} $loc [${g.rule}] [${g.id}]")
            val descComment = sanitizeLineComment("${g.expression} -> ${g.mutation}")
            sb.append("    @Disabled(\"$escapedReason\")\n")
            sb.append("    @Test\n")
            sb.append("    fun $methodName() {\n")
            sb.append("        // $descComment\n")
            g.distinguishingInput?.let { sb.append("        // Distinguishing input: ${sanitizeLineComment(it)}\n") }
            g.suggestion?.let { sb.append("        // Suggested check: ${sanitizeLineComment(it.code)}\n") }
            if (g.observedTests.isNotEmpty()) {
                sb.append("        // Observed in tests: ${sanitizeLineComment(g.observedTests.joinToString(", "))}\n")
            }
            g.likelyEquivalentReason?.let { sb.append("        // Likely equivalent: ${sanitizeLineComment(it)}\n") }
            sb.append("        TODO(\"Cover $escapedReason\")\n")
            sb.append("    }\n\n")
        }
        sb.append("}\n")

        Files.writeString(
            path,
            sb.toString(),
            Charsets.UTF_8,
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE,
        )
        return EmitTodosResult(written = true, count = gaps.size, path = outFile.path)
    }

    fun formatJson(report: CampaignReport): String =
        prettyJson.encodeToString(report) + "\n"

    fun formatJsonl(report: CampaignReport): String {
        val sb = StringBuilder()
        for (f in report.findings) {
            sb.append(compactJson.encodeToString(f)).append('\n')
        }
        val summary = buildJsonObject {
            put("schema", report.schema)
            put("type", "summary")
            put("tool", report.tool)
            put("version", report.version)
            put("profile", report.profile.cliName)
            report.capabilities?.let { caps ->
                put("capabilities", compactJson.parseToJsonElement(compactJson.encodeToString(caps)))
            }
            put("exit_code", report.exitCode)
            put("evaluation", report.evaluation)
            put("counts", compactJson.parseToJsonElement(compactJson.encodeToString(report.counts)))
            report.baselineSkippedReason?.let { reason ->
                put("baseline_skipped_reason", reason)
            }
            report.baselineFailure?.let { bf ->
                put("baseline_failure", compactJson.parseToJsonElement(compactJson.encodeToString(bf)))
            }
            report.workerDiagnostics?.takeIf { it.isNotEmpty() }?.let { diags ->
                put("worker_diagnostics", compactJson.parseToJsonElement(compactJson.encodeToString(diags)))
            }
            if (report.interrupted == true) {
                put("interrupted", true)
            }
            report.warnings?.takeIf { it.isNotEmpty() }?.let { warns ->
                put("warnings", buildJsonArray { warns.forEach { add(JsonPrimitive(it)) } })
            }
        }
        sb.append(compactJson.encodeToString(JsonObject.serializer(), summary)).append('\n')
        return sb.toString()
    }

    fun formatSarif(report: CampaignReport): String {
        val reportable = report.findings.filter { f ->
            (f.status.isGap && f.suppression == null) || f.status.isIncomplete
        }
        val distinctRules = reportable.map { it.rule }.distinct().sorted()

        val sarif = buildJsonObject {
            put("\$schema", "https://json.schemastore.org/sarif-2.1.0.json")
            put("version", "2.1.0")
            put("runs", buildJsonArray {
                add(buildJsonObject {
                    put("tool", buildJsonObject {
                        put("driver", buildJsonObject {
                            put("name", report.tool)
                            put("version", report.version)
                            put("informationUri", "https://github.com/t-k/targeted-mutation-kotlin")
                            put("rules", buildJsonArray {
                                for (ruleId in distinctRules) {
                                    add(buildJsonObject {
                                        put("id", ruleId)
                                        put("shortDescription", buildJsonObject {
                                            put("text", "Targeted mutation rule: $ruleId")
                                        })
                                    })
                                }
                            })
                        })
                    })
                    put("invocations", buildJsonArray {
                        add(buildJsonObject {
                            val execSuccess = report.counts.incomplete == 0 &&
                                report.baselineFailure == null &&
                                report.exitCode != 1
                            put("executionSuccessful", execSuccess)
                            val hasNotifications = report.baselineFailure != null || !report.warnings.isNullOrEmpty()
                            if (hasNotifications) {
                                put("toolExecutionNotifications", buildJsonArray {
                                    report.baselineFailure?.let { bf ->
                                        // Build structured notification text without raw stdout/stderr excerpts to avoid leaking secrets in uploaded SARIF.
                                        val statusKind = if (bf.timedOut) "timed out" else "failed"
                                        val failedPreview = bf.failedTests.take(5).takeIf { it.isNotEmpty() }?.let { list ->
                                            val more = if (bf.failedTests.size > 5) " (+${bf.failedTests.size - 5} more)" else ""
                                            "; failed_tests: ${list.joinToString(", ")}$more"
                                        }.orEmpty()
                                        val safeSummary = "Baseline $statusKind for task '${bf.task}' (${bf.durationMs}ms, executed_tests=${bf.executedTests}$failedPreview)."
                                        add(buildJsonObject {
                                            put("descriptor", buildJsonObject { put("id", "baseline-failed") })
                                            put("level", "error")
                                            put("message", buildJsonObject { put("text", escapeSarifMessageText(safeSummary)) })
                                        })
                                    }
                                    report.warnings?.forEach { w ->
                                        add(buildJsonObject {
                                            put("level", "warning")
                                            put("message", buildJsonObject { put("text", escapeSarifMessageText(w)) })
                                        })
                                    }
                                })
                            }
                        })
                    })
                    put("results", buildJsonArray {
                        for (f in reportable) {
                            add(sarifResult(f))
                        }
                    })
                })
            })
        }
        return prettyJson.encodeToString(JsonObject.serializer(), sarif) + "\n"
    }

    private fun escapeSarifMessageText(text: String): String =
        text.replace("{", "{{").replace("}", "}}")

    private fun sarifResult(f: Finding): JsonObject {
        val level = if (f.status.isIncomplete) "error" else "warning"
        val rawMessage = buildString {
            append("${f.status.textLabel}: `${f.expression}` -> `${f.mutation}` [${f.evidence.wireName}]")
            f.thresholdInterval?.let { iv ->
                append(" (thresholds: ${iv.low ?: "-inf"}..${iv.high ?: "+inf"})")
            }
            f.distinguishingInput?.let { append(" (distinguishing input: $it)") }
            f.suggestion?.let { append(" (try: `${it.code}`)") }
            if (f.observedTests.isNotEmpty() && (f.status == FindingStatus.ASSERTION_GAP || f.status == FindingStatus.INPUT_GAP)) {
                val label = if (f.status == FindingStatus.ASSERTION_GAP) "observed in" else "reached by"
                append(" ($label: ${f.observedTests.take(3).joinToString(", ")})")
            }
            f.detail?.let { append(" — $it") }
        }
        val message = escapeSarifMessageText(rawMessage)
        val properties = buildJsonObject {
            put("findingId", f.id)
            put("status", f.status.jsonName)
            put("evidence", f.evidence.wireName)
            put("rule", f.rule)
            f.replacement?.let { put("replacement", it) }
            f.comparison?.let { cmp ->
                put("comparison", buildJsonObject {
                    put("lhs", cmp.lhs)
                    put("op", cmp.op)
                    put("rhs", cmp.rhs)
                })
            }
            f.thresholdInterval?.let { iv ->
                put("thresholdInterval", buildJsonObject {
                    iv.low?.let { put("low", it) }
                    iv.high?.let { put("high", it) }
                })
            }
            f.distinguishingInput?.let { put("distinguishingInput", it) }
            if (f.observedTests.isNotEmpty()) {
                put("observedTests", buildJsonArray { f.observedTests.forEach { add(JsonPrimitive(it)) } })
            }
            f.suggestion?.let { s ->
                put("suggestion", buildJsonObject {
                    put("code", s.code)
                    put("description", s.description)
                    put("verified", s.verified)
                })
            }
            f.likelyEquivalentReason?.let { put("likelyEquivalentReason", it) }
            f.ignoreSnippet?.let { put("ignoreSnippet", it) }
        }
        return buildJsonObject {
            put("ruleId", f.rule)
            put("level", level)
            put("message", buildJsonObject { put("text", message) })
            put("partialFingerprints", buildJsonObject {
                put("targetedMutationId/v1", f.id)
            })
            put("properties", properties)
            put("locations", JsonArray(listOf(
                buildJsonObject {
                    put("physicalLocation", buildJsonObject {
                        put("artifactLocation", buildJsonObject {
                            put("uri", encodeSarifUri(f.file))
                            put("uriBaseId", "%SRCROOT%")
                        })
                        if (f.line >= 1) {
                            put("region", buildJsonObject {
                                put("startLine", f.line)
                                if (f.column >= 1) {
                                    put("startColumn", f.column)
                                }
                                if (f.endLine >= f.line) {
                                    put("endLine", f.endLine)
                                    if (f.endColumn >= 1 && (f.endLine > f.line || (f.column >= 1 && f.endColumn >= f.column))) {
                                        put("endColumn", f.endColumn)
                                    }
                                }
                            })
                        }
                    })
                },
            )))
        }
    }

    internal fun encodeSarifUri(path: String): String {
        if (path.isBlank() || path.indexOf('\u0000') >= 0) {
            throw IllegalArgumentException("SARIF artifact URI must be a non-empty relative path without NUL characters.")
        }
        if (path.startsWith("/") || path.startsWith("\\")) {
            throw IllegalArgumentException("SARIF artifact URI must be relative to %SRCROOT%, got absolute/UNC/root-relative path: $path")
        }
        if (path.length >= 2 && path[0].isLetter() && path[1] == ':') {
            throw IllegalArgumentException("SARIF artifact URI must not contain a Windows drive letter: $path")
        }
        val normalized = path.replace('\\', '/')
        val resolved = ArrayDeque<String>()
        for (segment in normalized.split('/')) {
            when (segment) {
                "", "." -> continue
                ".." -> {
                    if (resolved.isEmpty()) {
                        throw IllegalArgumentException("SARIF artifact URI escapes %SRCROOT%: $path")
                    }
                    resolved.removeLast()
                }
                else -> resolved.addLast(segment)
            }
        }
        if (resolved.isEmpty()) {
            throw IllegalArgumentException("SARIF artifact URI resolves to an empty relative path: $path")
        }
        return resolved.joinToString("/") { segment ->
            buildString(segment.length) {
                for (b in segment.toByteArray(Charsets.UTF_8)) {
                    val c = b.toInt() and 0xFF
                    val unreserved = (c in 'A'.code..'Z'.code) ||
                        (c in 'a'.code..'z'.code) ||
                        (c in '0'.code..'9'.code) ||
                        c == '-'.code || c == '.'.code || c == '_'.code || c == '~'.code
                    if (unreserved) {
                        append(c.toChar())
                    } else {
                        append("%%%02X".format(c))
                    }
                }
            }
        }
    }
}
