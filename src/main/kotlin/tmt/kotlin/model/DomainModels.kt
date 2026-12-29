package tmt.kotlin.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

const val CURRENT_TMT_VERSION = "0.6.0"

@Serializable
enum class MutationProfile(val cliName: String) {
    @SerialName("targeted")
    TARGETED("targeted"),

    @SerialName("conventional")
    CONVENTIONAL("conventional"),

    @SerialName("full")
    FULL("full"),

    @SerialName("source-only")
    SOURCE_ONLY("source-only"),
    ;

    companion object {
        fun parse(raw: String): MutationProfile? =
            entries.firstOrNull { it.cliName.equals(raw.trim(), ignoreCase = true) }
    }
}

@Serializable
enum class FindingStatus(val jsonName: String, val textLabel: String) {
    @SerialName("input-gap")
    INPUT_GAP("input-gap", "INPUT GAP"),

    @SerialName("assertion-gap")
    ASSERTION_GAP("assertion-gap", "ASSERTION GAP"),

    @SerialName("source-survivor")
    SOURCE_SURVIVOR("source-survivor", "SOURCE SURVIVOR"),

    @SerialName("untested-change")
    UNTESTED_CHANGE("untested-change", "UNTESTED CHANGE"),

    @SerialName("weakened-test")
    WEAKENED_TEST("weakened-test", "WEAKENED TEST"),

    @SerialName("killed")
    KILLED("killed", "KILLED"),

    @SerialName("unreached")
    UNREACHED("unreached", "UNREACHED"),

    @SerialName("non-viable")
    NON_VIABLE("non-viable", "NON VIABLE"),

    @SerialName("timeout")
    TIMEOUT("timeout", "TIMEOUT"),

    @SerialName("unstable")
    UNSTABLE("unstable", "UNSTABLE"),

    @SerialName("build-error")
    BUILD_ERROR("build-error", "BUILD ERROR"),

    @SerialName("error")
    ERROR("error", "ERROR"),

    @SerialName("incomplete")
    INCOMPLETE("incomplete", "INCOMPLETE"),

    @SerialName("not-evaluated")
    NOT_EVALUATED("not-evaluated", "NOT EVALUATED"),

    @SerialName("audit-disagreement")
    AUDIT_DISAGREEMENT("audit-disagreement", "AUDIT DISAGREEMENT"),
    ;

    val isGap: Boolean
        get() = this == INPUT_GAP ||
            this == ASSERTION_GAP ||
            this == SOURCE_SURVIVOR ||
            this == UNTESTED_CHANGE ||
            this == WEAKENED_TEST

    val isIncomplete: Boolean
        get() = this == TIMEOUT ||
            this == UNSTABLE ||
            this == BUILD_ERROR ||
            this == ERROR ||
            this == INCOMPLETE ||
            this == NOT_EVALUATED ||
            this == AUDIT_DISAGREEMENT
}

@Serializable
enum class EvidenceTag(val wireName: String) {
    @SerialName("observed")
    OBSERVED("observed"),

    @SerialName("replayed")
    REPLAYED("replayed"),

    @SerialName("source-replay")
    SOURCE_REPLAY("source-replay"),

    @SerialName("previous-tests")
    PREVIOUS_TESTS("previous-tests"),

    @SerialName("static")
    STATIC("static"),
}

@Serializable
enum class ComparisonOp(val symbol: String) {
    LT("<"),
    LE("<="),
    GT(">"),
    GE(">="),
    EQ("=="),
    NE("!="),
    ;

    val isOrdered: Boolean
        get() = this == LT || this == LE || this == GT || this == GE

    fun boundarySwap(): ComparisonOp? = when (this) {
        LT -> LE
        LE -> LT
        GT -> GE
        GE -> GT
        EQ, NE -> null
    }

    fun negate(): ComparisonOp = when (this) {
        LT -> GE
        LE -> GT
        GT -> LE
        GE -> LT
        EQ -> NE
        NE -> EQ
    }

    fun evalOrderClass(cmp: Int): Boolean = when (this) {
        LT -> cmp < 0
        LE -> cmp <= 0
        GT -> cmp > 0
        GE -> cmp >= 0
        EQ -> cmp == 0
        NE -> cmp != 0
    }

    fun evalLong(lhs: Long, rhs: Long): Boolean = evalOrderClass(lhs.compareTo(rhs))

    fun evalDouble(lhs: Double, rhs: Double): Boolean = when (this) {
        LT -> lhs < rhs
        LE -> lhs <= rhs
        GT -> lhs > rhs
        GE -> lhs >= rhs
        EQ -> lhs == rhs
        NE -> lhs != rhs
    }

    companion object {
        fun fromSymbol(symbol: String): ComparisonOp? =
            entries.firstOrNull { it.symbol == symbol }
    }
}

@Serializable
data class SourceSpan(
    val startLine: Int,
    val startColumn: Int,
    val endLine: Int,
    val endColumn: Int,
    val startOffset: Int,
    val endOffset: Int,
)

@Serializable
enum class ProbeKind {
    INT_CONST_COMPARISON,
    INT_VAR_COMPARISON,
    FLOAT_CONST_COMPARISON,
    GENERIC_COMPARISON,
    ARITHMETIC,
    BITWISE,
    LOGICAL_AND,
    LOGICAL_OR,
    CONDITION,
    ELVIS,
    LITERAL_INT,
    LITERAL_ARGUMENT,
    LITERAL_LONG,
    LITERAL_BOOL,
    LITERAL_STRING,
    RETURN_VALUE,
    UNARY_NOT,
    UNARY_NEG,
    RANGE_INCLUSIVE,
    RANGE_UNTIL,
    ROUNDING_ORDER,
    COMPOUND_ASSIGN,
    SKIP_STATEMENT,

    /** Arithmetic on operands whose types only the compiler knows. */
    GENERIC_ARITHMETIC,

    /** `<`, `<=`, `>`, or `>=` on operands whose types only the compiler knows. */
    GENERIC_ORDER,

    /** `&&` / `||` whose operands must stay in place: smart casts, `suspend` calls, or jumps. */
    LOGICAL_IN_PLACE,

    /** The whole mutated expression next to the original one; a flag picks the branch. */
    SWITCH,

    /** `return` / `throw` that leaves early. */
    GUARD,

    /** Start of a `catch` block. */
    CATCH,
}

@Serializable
data class ProbeSpec(
    val siteId: Int,
    val kind: ProbeKind,
    val op: ComparisonOp = ComparisonOp.EQ,
    val lhsExpr: String = "",
    val rhsExpr: String = "",
    val rhsLongLiteral: Long? = null,
    val rhsDoubleLiteral: Double? = null,
    val constraintTag: String? = null,
    val mutantCode: String = "",
    val opToken: String = "",
    val diffBitIndex: Int = -1,
    val opStartOffset: Int = -1,
    val opEndOffset: Int = -1,
    val sideEffectFree: Boolean = false,
    /** Which optional parts of the probe the instrumenter may insert; the meaning depends on [kind]. */
    val variant: String = "",
)

@Serializable
data class MutationCandidate(
    val id: String,
    val file: String,
    val span: SourceSpan,
    val enclosingScope: String,
    val rule: String,
    val expression: String,
    val mutation: String,
    val replacementText: String,
    val probeSpec: ProbeSpec? = null,
    val comparison: ComparisonInfo? = null,
    val legacyId: String? = null,
    val inlineSuppression: String? = null,
    val inlineSuppressionLine: Int? = null,
    val inlineSuppressionDirective: String? = null,
    val mutantTag: String? = null,
    val likelyEquivalentReason: String? = null,
)

@Serializable
data class SiteObservation(
    val siteId: Int,
    val hitCount: Long = 0L,
    val orderMask: Int = 0,
    val boolMask: Int = 0,
    val minNonNegativeDiff: Long? = null,
    val maxNegativeDiff: Long? = null,
    val minLhs: Long? = null,
    val maxLhs: Long? = null,
    val maxFloatLtRhs: Double? = null,
    val minFloatGtRhs: Double? = null,
    val observedEqualFloat: Boolean = false,
    val observedNaN: Boolean = false,
    val observedTests: List<String> = emptyList(),
    val diffMask: Long = 0L,
    val observedTestClasses: List<String> = emptyList(),
    val hasUnattributedHit: Boolean = false,
    val logicalMasks: Map<String, Int> = emptyMap(),
)

@Serializable
data class ThresholdInterval(
    val low: String? = null,
    val high: String? = null,
)

@Serializable
data class WitnessSuggestion(
    val code: String,
    val description: String,
    val verified: Boolean = false,
)

@Serializable
data class ComparisonInfo(
    val lhs: String,
    val op: String,
    val rhs: String,
)

@Serializable
data class Finding(
    val id: String,
    val status: FindingStatus,
    val evidence: EvidenceTag,
    val file: String,
    val line: Int,
    val column: Int,
    val endLine: Int = line,
    val endColumn: Int = column,
    val rule: String,
    val expression: String,
    val mutation: String,
    val replacement: String? = null,
    @SerialName("mutant_tag")
    val mutantTag: String? = null,
    val comparison: ComparisonInfo? = null,
    val suppression: String? = null,
    val thresholdInterval: ThresholdInterval? = null,
    val distinguishingInput: String? = null,
    val observedTests: List<String> = emptyList(),
    val suggestion: WitnessSuggestion? = null,
    @SerialName("likely_equivalent_reason")
    val likelyEquivalentReason: String? = null,
    @SerialName("ignore_snippet")
    val ignoreSnippet: String? = null,
    val detail: String? = null,
    val timedOut: Boolean = false,
    val forcedKill: Boolean = false,
    val deterministicTimeout: Boolean = false,
)

@Serializable
data class SurvivorBreakdown(
    val reported: Int,
    val suppressed: Int,
    @SerialName("likely_equivalent")
    val likelyEquivalent: Int = 0,
)

@Serializable
data class ReportCounts(
    val sites: Int,
    @SerialName("mutants_run")
    val mutantsRun: Int,
    val killed: Int,
    val survived: Int,
    @SerialName("survivor_breakdown")
    val survivorBreakdown: SurvivorBreakdown,
    val unreached: Int,
    @SerialName("non_viable")
    val nonViable: Int,
    val incomplete: Int,
    @SerialName("timed_out")
    val timedOut: Int = 0,
    @SerialName("kill_grace_exited")
    val killGraceExited: Int = 0,
    @SerialName("forced_kills")
    val forcedKills: Int = 0,
    @SerialName("mutation_replays")
    val mutationReplays: Int = 0,
    @SerialName("source_runs")
    val sourceRuns: Int = 0,
    val avoided: Int = 0,
    @SerialName("audit_runs")
    val auditRuns: Int = 0,
    val resumed: Int = 0,
    @SerialName("skipped_prior_report")
    val skippedPriorReport: Int = 0,
    @SerialName("source_fallback_reasons")
    val sourceFallbackReasons: Map<String, Int>? = null,
    @SerialName("audit_inconclusive")
    val auditInconclusive: Int = 0,
    @SerialName("audit_matched")
    val auditMatched: Int = 0,
) {
    fun verifyIdentities() {
        require(mutantsRun == killed + survived) {
            "Accounting identity violated: mutantsRun ($mutantsRun) != killed ($killed) + survived ($survived)"
        }
        require(timedOut <= killed + incomplete) {
            "Accounting identity violated: timedOut ($timedOut) > killed ($killed) + incomplete ($incomplete)"
        }
        require(killGraceExited + forcedKills <= timedOut) {
            "Accounting identity violated: killGraceExited ($killGraceExited) + forcedKills ($forcedKills) > timedOut ($timedOut)"
        }
        require(survived == survivorBreakdown.reported + survivorBreakdown.suppressed) {
            "Accounting identity violated: survived ($survived) != reported (${survivorBreakdown.reported}) + suppressed (${survivorBreakdown.suppressed})"
        }
        require(survivorBreakdown.likelyEquivalent in 0..survivorBreakdown.reported) {
            "Accounting identity violated: likelyEquivalent (${survivorBreakdown.likelyEquivalent}) out of range 0..${survivorBreakdown.reported}"
        }
    }
}

@Serializable
data class BaselineFailureInfo(
    val task: String,
    @SerialName("timed_out")
    val timedOut: Boolean,
    @SerialName("duration_ms")
    val durationMs: Long,
    @SerialName("executed_tests")
    val executedTests: Int = 0,
    @SerialName("failed_tests")
    val failedTests: List<String> = emptyList(),
    val message: String,
)

@Serializable
data class WorkerDiagnostic(
    val reason: String,
    val count: Int,
    @SerialName("test_name")
    val testName: String? = null,
    @SerialName("sample_mutant_id")
    val sampleMutantId: String? = null,
    @SerialName("previous_mutant_id")
    val previousMutantId: String? = null,
    val file: String? = null,
    val line: Int? = null,
)

@Serializable
data class ReportCapabilities(
    @SerialName("tool_version")
    val toolVersion: String = CURRENT_TMT_VERSION,
    val runner: String,
    @SerialName("operand_recording")
    val operandRecording: Boolean,
    @SerialName("threshold_synthesis")
    val thresholdSynthesis: Boolean,
    val reachability: Boolean,
)

@Serializable
data class PhaseTimingsMs(
    val discoveryMs: Long = 0L,
    val buildAndTraceMs: Long = 0L,
    val probeReplayMs: Long = 0L,
    val sourceReplayMs: Long = 0L,
    val totalMs: Long = 0L,
)

@Serializable
data class WorkerPoolStats(
    val used: Boolean = false,
    val skipReason: String? = null,
    val probeReplaysViaWorker: Int = 0,
    val probeReplaysViaGradle: Int = 0,
)

@Serializable
data class CampaignReport(
    val schema: Int = 1,
    val tool: String = "targeted-mutation-kotlin",
    val version: String = CURRENT_TMT_VERSION,
    val profile: MutationProfile,
    val capabilities: ReportCapabilities? = null,
    val exitCode: Int,
    val evaluation: String = defaultEvaluation(exitCode, null),
    val counts: ReportCounts,
    val findings: List<Finding>,
    @SerialName("baseline_applied")
    val baselineApplied: String? = null,
    @SerialName("baseline_skipped_reason")
    val baselineSkippedReason: String? = null,
    @SerialName("baseline_failure")
    val baselineFailure: BaselineFailureInfo? = null,
    @SerialName("worker_diagnostics")
    val workerDiagnostics: List<WorkerDiagnostic>? = null,
    val interrupted: Boolean? = null,
    val warnings: List<String>? = null,
    /** Whether `--ignore-likely-equivalent` was in effect; the exit code alone cannot tell it from `--no-fail-on-gaps`. */
    @Transient
    val ignoresLikelyEquivalent: Boolean = false,
    val phaseTimingsMs: PhaseTimingsMs? = null,
    val workerPoolStats: WorkerPoolStats? = null,
) {
    companion object {
        fun computeExitCode(
            counts: ReportCounts,
            ignoreLikelyEquivalent: Boolean = false,
            failOnGaps: Boolean = true,
        ): Int = when {
            counts.incomplete > 0 -> 3
            !failOnGaps -> 0
            ignoreLikelyEquivalent ->
                if (counts.survivorBreakdown.reported - counts.survivorBreakdown.likelyEquivalent > 0) 2 else 0
            counts.survivorBreakdown.reported > 0 -> 2
            else -> 0
        }

        fun defaultEvaluation(exitCode: Int, baselineFailure: BaselineFailureInfo?): String = when {
            baselineFailure != null || exitCode == 1 -> "baseline-failed"
            exitCode == 3 -> "incomplete"
            else -> "complete"
        }
    }
}
