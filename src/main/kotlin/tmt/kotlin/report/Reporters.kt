package tmt.kotlin.report

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import tmt.kotlin.model.CampaignReport
import tmt.kotlin.model.Finding
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.Sanitize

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
    ): String = when (format) {
        OutputFormat.TEXT -> formatText(report, showUnreached, showNonViable)
        OutputFormat.JSON -> formatJson(report)
        OutputFormat.JSONL -> formatJsonl(report)
        OutputFormat.SARIF -> formatSarif(report)
        OutputFormat.MARKDOWN -> formatMarkdown(report, showUnreached)
    }

    fun formatMarkdown(
        report: CampaignReport,
        showUnreached: Boolean = false,
    ): String {
        val sb = StringBuilder()
        val c = report.counts
        val statusBadge = when (report.exitCode) {
            0 -> "PASS (0 gaps)"
            2 -> "GAPS FOUND (${c.survivorBreakdown.reported})"
            else -> "INCOMPLETE (${c.incomplete})"
        }
        sb.append("## targeted-mutation-kotlin: $statusBadge\n\n")
        sb.append(
            "- **Profile:** `${report.profile.cliName}` | **Sites:** ${c.sites} | **Killed:** ${c.killed} | " +
                "**Survived:** ${c.survived} (${c.survivorBreakdown.reported} reported, ${c.survivorBreakdown.suppressed} suppressed) | " +
                "**Replays:** ${c.mutationReplays} (${c.avoided} avoided) | **Source runs:** ${c.sourceRuns}\n\n",
        )
        val visible = report.findings
            .filter { f ->
                (f.status.isGap && f.suppression == null) ||
                    f.status.isIncomplete ||
                    (showUnreached && f.status == FindingStatus.UNREACHED)
            }
            .sortedWith(compareBy({ it.file }, { it.line }, { it.column }, { it.rule }, { it.mutation }))

        if (visible.isEmpty()) {
            sb.append("No unsuppressed mutation gaps found.\n")
            appendMarkdownDiagnosticsAndWarnings(sb, report)
            return sb.toString()
        }

        sb.append("| Status | Location | Rule | Expression -> Mutation | Guidance |\n")
        sb.append("| --- | --- | --- | --- | --- |\n")
        for (f in visible) {
            val loc = "`${f.file}:${f.line}:${f.column}`"
            val exprMut = "`${escapeMd(f.expression)}` -> `${escapeMd(f.mutation)}` `[${f.evidence.wireName}]`"
            val guide = buildList {
                f.thresholdInterval?.let { add("interval `${it.low ?: "-inf"}..${it.high ?: "+inf"}`") }
                f.distinguishingInput?.let { add("try `$it`") }
                f.suggestion?.let { add("`${escapeMd(it.code)}`") }
                if (f.status == FindingStatus.ASSERTION_GAP && f.observedTests.isNotEmpty()) {
                    add("assert in ${f.observedTests.take(2).joinToString(", ") { "`$it`" }}")
                }
                f.detail?.let { add(escapeMdText(it)) }
            }.joinToString("; ")
            sb.append("| **${f.status.textLabel}** | $loc | `${f.rule}` | $exprMut | $guide |\n")
        }
        appendMarkdownDiagnosticsAndWarnings(sb, report)
        return sb.toString()
    }

    private fun appendMarkdownDiagnosticsAndWarnings(sb: StringBuilder, report: CampaignReport) {
        report.workerDiagnostics?.takeIf { it.isNotEmpty() }?.let { diags ->
            sb.append("\n### Worker Diagnostics\n\n")
            for (d in diags) {
                val testPart = d.testName?.let { " test=`${escapeMd(it)}`" }.orEmpty()
                val mutPart = d.sampleMutantId?.let { " mutant=`${escapeMd(it)}`" }.orEmpty()
                val prevPart = d.previousMutantId?.let { " after=`${escapeMd(it)}`" }.orEmpty()
                sb.append("- **${escapeMd(d.reason)}** (${d.count}x)$testPart$mutPart$prevPart\n")
            }
        }
        report.warnings?.takeIf { it.isNotEmpty() }?.let { warns ->
            sb.append("\n### Warnings\n\n")
            for (w in warns) {
                sb.append("- ${escapeMdText(w)}\n")
            }
        }
    }

    private fun escapeMd(s: String): String =
        s.replace("|", "\\|").replace("\n", " ").replace("\r", " ").replace("`", "'")

    private fun escapeMdText(s: String): String =
        escapeMd(s).replace("<", "&lt;").replace(">", "&gt;")

    fun formatText(
        report: CampaignReport,
        showUnreached: Boolean = false,
        showNonViable: Boolean = false,
    ): String {
        val sb = StringBuilder()
        val visible = report.findings.filter { f ->
            when {
                f.status == FindingStatus.KILLED -> false
                f.status == FindingStatus.UNREACHED -> showUnreached
                f.status == FindingStatus.NON_VIABLE -> showNonViable
                f.status.isGap && f.suppression != null -> false
                else -> true
            }
        }

        for (f in visible) {
            val file = Sanitize.terminal(f.file)
            val expr = Sanitize.terminal(f.expression)
            val mut = Sanitize.terminal(f.mutation)
            val rule = Sanitize.terminal(f.rule)

            sb.append("${f.status.textLabel} $file:${f.line}:${f.column} [$rule]\n")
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
            f.suggestion?.let { s ->
                val badge = if (s.verified) " [verified]" else ""
                sb.append("  ${Sanitize.terminal(s.description)}$badge\n")
                sb.append("    ${Sanitize.terminal(s.code)}\n")
            }
            if (f.observedTests.isNotEmpty() && f.status == FindingStatus.ASSERTION_GAP) {
                val tests = f.observedTests.joinToString(", ") { Sanitize.terminal(it) }
                sb.append("  tests that observed the change: $tests\n")
            }
            f.detail?.let { d ->
                sb.append("  detail: ${Sanitize.terminal(d)}\n")
            }
            sb.append('\n')
        }

        val c = report.counts
        val auditSuffix = if (c.auditRuns > 0) ", ${c.auditRuns} audited" else ""
        val graceExitSuffix = if (c.killGraceExited > 0) ", ${c.killGraceExited} exited within kill-grace" else ""
        val forcedKillSuffix = if (c.forcedKills > 0) ", ${c.forcedKills} forced kills (raise --kill-grace)" else ""
        val fallbackSuffix = c.sourceFallbackReasons?.takeIf { it.isNotEmpty() }?.let { reasons ->
            " (source fallbacks: " + reasons.entries.sortedBy { it.key }.joinToString(", ") { "${it.key}=${it.value}" } + ")"
        }.orEmpty()
        sb.append(
            "${c.sites} sites, ${c.mutationReplays} probe replays (${c.avoided} avoided), " +
                "${c.sourceRuns} source runs$fallbackSuffix, ${c.killed} killed, ${c.survived} survived " +
                "(${c.survivorBreakdown.reported} reported, ${c.survivorBreakdown.suppressed} suppressed), " +
                "${c.unreached} unreached, ${c.nonViable} non-viable, ${c.incomplete} incomplete$auditSuffix$graceExitSuffix$forcedKillSuffix\n",
        )
        if (c.survivorBreakdown.suppressed > 0 && report.baselineApplied != null) {
            sb.append("baseline applied: ${Sanitize.terminal(report.baselineApplied)}\n")
        }
        report.workerDiagnostics?.takeIf { it.isNotEmpty() }?.let { diags ->
            sb.append("worker diagnostics:\n")
            for (d in diags) {
                val testPart = d.testName?.let { " test=${Sanitize.terminal(it)}" }.orEmpty()
                val mutPart = d.sampleMutantId?.let { " mutant=${Sanitize.terminal(it)}" }.orEmpty()
                val prevPart = d.previousMutantId?.let { " after=${Sanitize.terminal(it)}" }.orEmpty()
                sb.append("  - ${Sanitize.terminal(d.reason)} (${d.count}x)$testPart$mutPart$prevPart\n")
            }
        }
        report.warnings?.forEach { w ->
            sb.append("warning: ${Sanitize.terminal(w)}\n")
        }
        return sb.toString()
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
            put("exit_code", report.exitCode)
            put("evaluation", report.evaluation)
            put("counts", compactJson.parseToJsonElement(compactJson.encodeToString(report.counts)))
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
                            put("executionSuccessful", report.counts.incomplete == 0)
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

    private fun sarifResult(f: Finding): JsonObject {
        val level = if (f.status.isIncomplete) "error" else "warning"
        val message = buildString {
            append("${f.status.textLabel}: `${f.expression}` -> `${f.mutation}` [${f.evidence.wireName}]")
            f.distinguishingInput?.let { append(" (distinguishing input: $it)") }
            f.detail?.let { append(" — $it") }
        }
        return buildJsonObject {
            put("ruleId", f.rule)
            put("level", level)
            put("message", buildJsonObject { put("text", message) })
            put("partialFingerprints", buildJsonObject {
                put("targetedMutationId/v1", f.id)
            })
            put("locations", JsonArray(listOf(
                buildJsonObject {
                    put("physicalLocation", buildJsonObject {
                        put("artifactLocation", buildJsonObject {
                            put("uri", encodeSarifUri(f.file))
                            put("uriBaseId", "%SRCROOT%")
                        })
                        put("region", buildJsonObject {
                            put("startLine", f.line)
                            put("startColumn", f.column)
                            put("endLine", f.endLine)
                            put("endColumn", f.endColumn)
                        })
                    })
                },
            )))
        }
    }

    private fun encodeSarifUri(path: String): String {
        val normalized = path.replace('\\', '/')
        return normalized.split('/').joinToString("/") { segment ->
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
