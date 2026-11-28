package tmt.kotlin.campaign

import tmt.kotlin.ast.LineRange
import tmt.kotlin.ast.MutationCatalog
import tmt.kotlin.ast.ProbeInstrumenter
import tmt.kotlin.model.ComparisonAnalysis
import tmt.kotlin.model.ComparisonOp
import tmt.kotlin.model.DomainConstraint
import tmt.kotlin.model.EvidenceTag
import tmt.kotlin.model.Finding
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.MutationCandidate
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.model.ProbeKind
import tmt.kotlin.model.ReportCounts
import tmt.kotlin.model.SiteObservation
import tmt.kotlin.model.SurvivorBreakdown
import tmt.kotlin.model.ThresholdInterval
import tmt.kotlin.model.CampaignReport
import tmt.kotlin.runner.DiscoveredProject
import tmt.kotlin.runner.GradleTestRunner
import tmt.kotlin.runner.ProjectDiscovery
import tmt.kotlin.runner.TestRunOutcome
import tmt.kotlin.runner.WorkspaceSnapshot
import java.io.File

data class ShardSpec(val index: Int, val total: Int) {
    init {
        require(total >= 1) { "Shard total must be >= 1, got $total" }
        require(index in 0 until total) { "Shard index $index out of bounds for total $total" }
    }

    fun includes(candidateId: String): Boolean {
        val hash = candidateId.take(8).toLong(16)
        return ((hash % total).toInt() + total) % total == index
    }

    companion object {
        fun parse(raw: String): ShardSpec {
            val parts = raw.split('/')
            require(parts.size == 2) { "Invalid --shard format '$raw', expected K/N (e.g. 0/4)" }
            return ShardSpec(parts[0].toInt(), parts[1].toInt())
        }
    }
}

data class CampaignOptions(
    val rootDir: File,
    val profile: MutationProfile = MutationProfile.TARGETED,
    val modulePath: String? = null,
    val androidVariant: String = "debug",
    val gradleTask: String? = null,
    val testFilter: String? = null,
    val explicitPaths: List<String> = emptyList(),
    val lineFilters: Map<String, List<LineRange>> = emptyMap(),
    val includeGlobs: List<String> = emptyList(),
    val excludeGlobs: List<String> = emptyList(),
    val includeRules: Set<String> = emptySet(),
    val excludeRules: Set<String> = emptySet(),
    val candidateIdFilter: String? = null,
    val replaySurvivorsFile: File? = null,
    val sinceRev: String? = null,
    val undoChanges: Boolean = false,
    val checkWeakenedTests: Boolean = true,
    val baselineFile: File? = null,
    val writeBaselineFile: File? = null,
    val checkpointFile: File? = null,
    val shard: ShardSpec? = null,
    val auditCount: Int = 0,
    val verifySurvivors: Boolean = false,
    val verifyWitnesses: Boolean = false,
    val suggestAssertions: Boolean = false,
    val timeoutSeconds: Long = 120L,
    val buildTimeoutSeconds: Long = 300L,
    val noDaemon: Boolean = false,
    val progressCallback: ((String) -> Unit)? = null,
)

/**
 * Pure verdict classification logic modeled in `verification/pict/campaign-verdict.pict`
 * and `verification/tla/Campaign.tla`.
 */
object VerdictClassifier {
    data class Classification(
        val status: FindingStatus,
        val evidence: EvidenceTag,
        val suppression: String? = null,
        val timedOut: Boolean = false,
    )

    fun applySuppression(
        status: FindingStatus,
        inlineSuppression: String?,
        inBaseline: Boolean,
    ): String? {
        // Incomplete verdicts are never suppressed away from exit code 3
        if (!status.isGap) return null
        return when {
            inlineSuppression != null -> inlineSuppression
            inBaseline -> "baseline"
            else -> null
        }
    }

    fun buildCounts(
        sites: Int,
        findings: List<Finding>,
        mutationReplays: Int,
        sourceRuns: Int,
        avoided: Int,
        auditRuns: Int,
        resumed: Int,
    ): ReportCounts {
        var killed = 0
        var timedOut = 0
        var reported = 0
        var suppressed = 0
        var unreached = 0
        var nonViable = 0
        var incomplete = 0

        for (f in findings) {
            when {
                f.status == FindingStatus.KILLED -> {
                    killed++
                    if (f.timedOut) timedOut++
                }
                f.status.isGap -> {
                    if (f.suppression != null) suppressed++ else reported++
                }
                f.status == FindingStatus.UNREACHED -> unreached++
                f.status == FindingStatus.NON_VIABLE -> nonViable++
                f.status.isIncomplete -> incomplete++
            }
        }
        val survived = reported + suppressed
        val mutantsRun = killed + survived
        return ReportCounts(
            sites = sites,
            mutantsRun = mutantsRun,
            killed = killed,
            survived = survived,
            survivorBreakdown = SurvivorBreakdown(reported = reported, suppressed = suppressed),
            unreached = unreached,
            nonViable = nonViable,
            incomplete = incomplete,
            timedOut = if (timedOut > 0) timedOut else null,
            mutationReplays = mutationReplays,
            sourceRuns = sourceRuns,
            avoided = avoided,
            auditRuns = auditRuns,
            resumed = resumed,
        ).also { it.verifyIdentities() }
    }
}

/**
 * Orchestrates discovery, isolated snapshot instrumentation, baseline observation,
 * observation-based pruning, 1-build shared probe replay, isolated source replay,
 * checkpointing, auditing, and baseline storage.
 */
class CampaignEngine {
    fun discoverCandidates(options: CampaignOptions): Pair<DiscoveredProject, List<MutationCandidate>> {
        val project = ProjectDiscovery.discover(
            rootDir = options.rootDir,
            modulePath = options.modulePath,
            androidVariant = options.androidVariant,
            explicitGradleTask = options.gradleTask,
            explicitPaths = options.explicitPaths,
            includeGlobs = options.includeGlobs,
            excludeGlobs = options.excludeGlobs,
        )

        val effectiveProfile = if (options.replaySurvivorsFile != null) MutationProfile.FULL else options.profile
        val gitScope = options.sinceRev?.let { GitIntegration.computeDiffScope(project.rootDir, it) }

        val allCandidates = mutableListOf<MutationCandidate>()
        var nextSiteId = 1

        for (file in project.kotlinSourceFiles) {
            val rel = project.rootDir.toPath().relativize(file.toPath()).toString().replace('\\', '/')
            val explicitRanges = options.lineFilters[rel]
            val gitRanges = if (gitScope != null) {
                if (rel in gitScope.untrackedKotlinFiles) null
                else gitScope.changedLineRangesByFile[rel] ?: continue
            } else {
                null
            }
            val mergedRanges = intersectLineRanges(explicitRanges, gitRanges)
            if (options.lineFilters.isNotEmpty() && rel !in options.lineFilters) continue

            val sourceText = file.readText()
            val (fileCandidates, updatedSiteId) = MutationCatalog.discover(
                relativeFile = rel,
                sourceText = sourceText,
                profile = effectiveProfile,
                lineRanges = mergedRanges,
                includeRules = options.includeRules,
                excludeRules = options.excludeRules,
                startingSiteId = nextSiteId,
            )
            allCandidates.addAll(fileCandidates)
            nextSiteId = updatedSiteId
        }

        if (options.undoChanges && options.sinceRev != null) {
            val targetRels = project.kotlinSourceFiles.map {
                project.rootDir.toPath().relativize(it.toPath()).toString().replace('\\', '/')
            }
            allCandidates.addAll(GitIntegration.buildUndoChangeCandidates(project.rootDir, options.sinceRev, targetRels))
        }

        var filtered: List<MutationCandidate> = allCandidates
        if (options.replaySurvivorsFile != null) {
            val survivorIds = BaselineStore.loadSurvivorIdsFromReport(options.replaySurvivorsFile)
            filtered = filtered.filter { it.id in survivorIds }
        }
        if (options.candidateIdFilter != null) {
            filtered = filtered.filter { it.id == options.candidateIdFilter }
        }
        if (options.shard != null) {
            filtered = filtered.filter { options.shard.includes(it.id) }
        }

        return project to filtered
    }

    fun run(options: CampaignOptions): CampaignReport {
        val (project, candidates) = discoverCandidates(options)
        val baselineIds = options.baselineFile?.let { BaselineStore.load(it) } ?: emptySet()
        val journal = options.checkpointFile?.let { CheckpointJournal(it) }
        val resumedMap = journal?.loadCompleted() ?: emptyMap()

        if (candidates.isEmpty()) {
            val counts = VerdictClassifier.buildCounts(
                sites = 0,
                findings = emptyList(),
                mutationReplays = 0,
                sourceRuns = 0,
                avoided = 0,
                auditRuns = 0,
                resumed = 0,
            )
            val report = CampaignReport(
                profile = options.profile,
                exitCode = CampaignReport.computeExitCode(counts),
                counts = counts,
                findings = emptyList(),
            )
            options.writeBaselineFile?.let { BaselineStore.writeIfComplete(it, report) }
            return report
        }

        val probeCandidates = candidates.filter { it.probeSpec != null && options.profile != MutationProfile.SOURCE_ONLY }
        val sourceCandidates = candidates.filter { it.probeSpec == null || options.profile == MutationProfile.SOURCE_ONLY }

        val findings = mutableListOf<Finding>()
        var mutationReplays = 0
        var sourceRuns = 0
        var avoided = 0
        var auditRuns = 0
        var resumed = 0

        val sourceTextByRel = project.kotlinSourceFiles.associate { f ->
            val rel = project.rootDir.toPath().relativize(f.toPath()).toString().replace('\\', '/')
            rel to f.readText()
        }

        val useProbes = probeCandidates.isNotEmpty() && options.profile != MutationProfile.SOURCE_ONLY

        WorkspaceSnapshot.create(project.rootDir).use { snapshot ->
            val runner = GradleTestRunner(
                snapshotDir = snapshot.snapshotDir,
                gradleExecutable = project.gradleExecutable,
                testTask = project.defaultTestTask,
                testFilter = options.testFilter,
                noDaemon = options.noDaemon,
            )

            // 1. Instrument probe sites and inject runtime helper if probes are used
            val instrumentedSiteIds = mutableSetOf<Int>()
            val runtimeRelPath = project.rootDir.toPath()
                .relativize(File(project.mainSourceRoot, "tmt_runtime/__TmtKotlinRuntime__.kt").toPath())
                .toString()
                .replace('\\', '/')

            if (useProbes) {
                val runtimeFile = snapshot.fileFor(runtimeRelPath)
                runtimeFile.parentFile?.mkdirs()
                runtimeFile.writeText(ProbeInstrumenter.generateRuntimeSource())

                val byFile = probeCandidates.groupBy { it.file }
                for ((rel, fileCands) in byFile) {
                    val originalText = sourceTextByRel[rel] ?: continue
                    val (instrumented, ids) = ProbeInstrumenter.instrumentFileQualified(originalText, fileCands)
                    snapshot.fileFor(rel).writeText(instrumented)
                    instrumentedSiteIds.addAll(ids)
                }
            }

            // 2. Run baseline (+ trace if probes are enabled)
            options.progressCallback?.invoke("Running baseline tests (${project.defaultTestTask})...")
            val obsFile = File(snapshot.snapshotDir, ".tmt-obs.tsv")
            val baselineEnv = if (useProbes) {
                mapOf(
                    "TMT_KOTLIN_MODE" to "trace",
                    "TMT_KOTLIN_OBS_FILE" to obsFile.absolutePath,
                )
            } else {
                emptyMap()
            }
            val baselineOutcome = runner.runTests(
                env = baselineEnv,
                timeoutSeconds = options.buildTimeoutSeconds,
                rerunTestOnly = false,
            )
            if (baselineOutcome.timedOut || baselineOutcome.exitCode != 0) {
                throw IllegalStateException(
                    "Baseline test suite failed (exit=${baselineOutcome.exitCode}, timedOut=${baselineOutcome.timedOut}). " +
                        "Fix failing tests before running mutation analysis.\n${baselineOutcome.stderr.take(1000)}",
                )
            }
            val baselineInventory = baselineOutcome.executedTests
            val observations = if (useProbes) GradleTestRunner.parseObservations(obsFile) else emptyMap()

            var auditBudget = options.auditCount

            // 3. Evaluate probe candidates using 1-build shared replay + observation pruning
            for ((idx, cand) in probeCandidates.withIndex()) {
                val cached = resumedMap[cand.id]
                if (cached != null) {
                    findings.add(cached)
                    resumed++
                    continue
                }
                val spec = cand.probeSpec!!
                if (spec.siteId !in instrumentedSiteIds) {
                    // Fallback to source replay if overlapping site wasn't instrumented
                    val f = evaluateSourceCandidate(
                        cand = cand,
                        sourceTextByRel = sourceTextByRel,
                        project = project,
                        options = options,
                        baselineInventory = baselineInventory,
                        baselineIds = baselineIds,
                    )
                    sourceRuns++
                    findings.add(f)
                    journal?.append(f)
                    continue
                }

                options.progressCallback?.invoke("Evaluating probe ${idx + 1}/${probeCandidates.size}: ${cand.file}:${cand.span.startLine} (${cand.rule})")
                val obs = observations[spec.siteId]
                val constraint = DomainConstraint.fromTag(spec.constraintTag)
                val inBaseline = cand.id in baselineIds

                if (obs == null || obs.hitCount == 0L) {
                    val f = Finding(
                        id = cand.id,
                        status = FindingStatus.UNREACHED,
                        evidence = EvidenceTag.OBSERVED,
                        file = cand.file,
                        line = cand.span.startLine,
                        column = cand.span.startColumn,
                        endLine = cand.span.endLine,
                        endColumn = cand.span.endColumn,
                        rule = cand.rule,
                        expression = cand.expression,
                        mutation = cand.mutation,
                    )
                    findings.add(f)
                    journal?.append(f)
                    continue
                }

                // Check observation-based pruning in TARGETED / FULL mode (unless --verify-survivors)
                val canPrune = (options.profile == MutationProfile.TARGETED || options.profile == MutationProfile.FULL) &&
                    !options.verifySurvivors &&
                    isObservationEquivalent(spec, obs)

                var finding: Finding
                if (canPrune) {
                    avoided++
                    val (interval, distinguishing) = computeGapDetails(spec, obs, constraint)
                    val suggestion = if (options.verifyWitnesses || options.suggestAssertions) {
                        WitnessSynthesizer.suggestForComparison(sourceTextByRel[cand.file].orEmpty(), cand, distinguishing)
                    } else null
                    val suppression = VerdictClassifier.applySuppression(FindingStatus.INPUT_GAP, cand.inlineSuppression, inBaseline)
                    finding = Finding(
                        id = cand.id,
                        status = FindingStatus.INPUT_GAP,
                        evidence = EvidenceTag.OBSERVED,
                        file = cand.file,
                        line = cand.span.startLine,
                        column = cand.span.startColumn,
                        endLine = cand.span.endLine,
                        endColumn = cand.span.endColumn,
                        rule = cand.rule,
                        expression = cand.expression,
                        mutation = cand.mutation,
                        suppression = suppression,
                        thresholdInterval = interval,
                        distinguishingInput = distinguishing?.toString(),
                        observedTests = obs.observedTests,
                        suggestion = suggestion,
                    )
                } else {
                    // Shared-build replay (no recompilation!)
                    val replayFile = File(snapshot.snapshotDir, ".tmt-replay-${cand.id}.txt")
                    replayFile.delete()
                    val replayOutcome = runner.runTests(
                        env = mapOf(
                            "TMT_KOTLIN_MODE" to "replay",
                            "TMT_KOTLIN_ACTIVE_SITE" to spec.siteId.toString(),
                            "TMT_KOTLIN_MUTANT" to spec.mutantCode,
                            "TMT_KOTLIN_REPLAY_FILE" to replayFile.absolutePath,
                        ),
                        timeoutSeconds = options.timeoutSeconds,
                        rerunTestOnly = true,
                    )
                    mutationReplays++
                    val telemetry = GradleTestRunner.parseReplayTelemetry(replayFile)
                    finding = classifyProbeReplay(
                        cand = cand,
                        obs = obs,
                        constraint = constraint,
                        outcome = replayOutcome,
                        telemetry = telemetry,
                        baselineInventory = baselineInventory,
                        inBaseline = inBaseline,
                        sourceText = sourceTextByRel[cand.file].orEmpty(),
                        options = options,
                    )
                }

                // Self-audit against independent physical source edit
                if (auditBudget > 0 && !finding.status.isIncomplete) {
                    auditBudget--
                    auditRuns++
                    val audited = evaluateSourceCandidate(
                        cand = cand,
                        sourceTextByRel = sourceTextByRel,
                        project = project,
                        options = options,
                        baselineInventory = baselineInventory,
                        baselineIds = baselineIds,
                    )
                    val probeKilled = finding.status == FindingStatus.KILLED
                    val sourceKilled = audited.status == FindingStatus.KILLED
                    if (probeKilled != sourceKilled && !audited.status.isIncomplete && audited.status != FindingStatus.NON_VIABLE) {
                        finding = finding.copy(
                            status = FindingStatus.AUDIT_DISAGREEMENT,
                            suppression = null,
                            detail = "Probe verdict (${finding.status.jsonName}) disagreed with source verdict (${audited.status.jsonName})",
                        )
                    }
                }

                findings.add(finding)
                journal?.append(finding)
            }
        }

        // 4. Evaluate source-only / non-probe candidates in isolated snapshots
        for ((idx, cand) in sourceCandidates.withIndex()) {
            val cached = resumedMap[cand.id]
            if (cached != null) {
                findings.add(cached)
                resumed++
                continue
            }
            options.progressCallback?.invoke("Evaluating source edit ${idx + 1}/${sourceCandidates.size}: ${cand.file}:${cand.span.startLine} (${cand.rule})")
            val f = evaluateSourceCandidate(
                cand = cand,
                sourceTextByRel = sourceTextByRel,
                project = project,
                options = options,
                baselineInventory = emptySet(),
                baselineIds = baselineIds,
            )
            sourceRuns++
            findings.add(f)
            journal?.append(f)
        }

        val distinctSites = candidates.map { "${it.file}:${it.span.startOffset}:${it.span.endOffset}" }.toSet().size
        val counts = VerdictClassifier.buildCounts(
            sites = distinctSites,
            findings = findings,
            mutationReplays = mutationReplays,
            sourceRuns = sourceRuns,
            avoided = avoided,
            auditRuns = auditRuns,
            resumed = resumed,
        )
        val report = CampaignReport(
            profile = options.profile,
            exitCode = CampaignReport.computeExitCode(counts),
            counts = counts,
            findings = findings,
        )
        options.writeBaselineFile?.let { BaselineStore.writeIfComplete(it, report) }
        return report
    }

    private fun evaluateSourceCandidate(
        cand: MutationCandidate,
        sourceTextByRel: Map<String, String>,
        project: DiscoveredProject,
        options: CampaignOptions,
        baselineInventory: Set<String>,
        baselineIds: Set<String>,
    ): Finding {
        val originalText = sourceTextByRel[cand.file]
            ?: return Finding(
                id = cand.id,
                status = FindingStatus.ERROR,
                evidence = EvidenceTag.SOURCE_REPLAY,
                file = cand.file,
                line = cand.span.startLine,
                column = cand.span.startColumn,
                endLine = cand.span.endLine,
                endColumn = cand.span.endColumn,
                rule = cand.rule,
                expression = cand.expression,
                mutation = cand.mutation,
                detail = "Source file not found in discovery map: ${cand.file}",
            )

        val mutatedText = ProbeInstrumenter.applySourceEdit(originalText, cand.span, cand.replacementText)
        val inBaseline = cand.id in baselineIds

        WorkspaceSnapshot.create(project.rootDir).use { snap ->
            snap.fileFor(cand.file).writeText(mutatedText)
            val runner = GradleTestRunner(
                snapshotDir = snap.snapshotDir,
                gradleExecutable = project.gradleExecutable,
                testTask = project.defaultTestTask,
                testFilter = options.testFilter,
                noDaemon = options.noDaemon,
            )
            val outcome = runner.runTests(timeoutSeconds = options.timeoutSeconds, rerunTestOnly = false)
            return when {
                outcome.timedOut -> Finding(
                    id = cand.id,
                    status = FindingStatus.KILLED,
                    evidence = EvidenceTag.SOURCE_REPLAY,
                    file = cand.file,
                    line = cand.span.startLine,
                    column = cand.span.startColumn,
                    endLine = cand.span.endLine,
                    endColumn = cand.span.endColumn,
                    rule = cand.rule,
                    expression = cand.expression,
                    mutation = cand.mutation,
                    timedOut = true,
                    detail = "Mutant exceeded test timeout (${options.timeoutSeconds}s)",
                )
                outcome.compilationFailed -> Finding(
                    id = cand.id,
                    status = FindingStatus.NON_VIABLE,
                    evidence = EvidenceTag.SOURCE_REPLAY,
                    file = cand.file,
                    line = cand.span.startLine,
                    column = cand.span.startColumn,
                    endLine = cand.span.endLine,
                    endColumn = cand.span.endColumn,
                    rule = cand.rule,
                    expression = cand.expression,
                    mutation = cand.mutation,
                )
                outcome.exitCode != 0 -> Finding(
                    id = cand.id,
                    status = FindingStatus.KILLED,
                    evidence = EvidenceTag.SOURCE_REPLAY,
                    file = cand.file,
                    line = cand.span.startLine,
                    column = cand.span.startColumn,
                    endLine = cand.span.endLine,
                    endColumn = cand.span.endColumn,
                    rule = cand.rule,
                    expression = cand.expression,
                    mutation = cand.mutation,
                )
                else -> {
                    val gapStatus = if (cand.rule == "git-revert") FindingStatus.UNTESTED_CHANGE else FindingStatus.SOURCE_SURVIVOR
                    val suppression = VerdictClassifier.applySuppression(gapStatus, cand.inlineSuppression, inBaseline)
                    Finding(
                        id = cand.id,
                        status = gapStatus,
                        evidence = EvidenceTag.SOURCE_REPLAY,
                        file = cand.file,
                        line = cand.span.startLine,
                        column = cand.span.startColumn,
                        endLine = cand.span.endLine,
                        endColumn = cand.span.endColumn,
                        rule = cand.rule,
                        expression = cand.expression,
                        mutation = cand.mutation,
                        suppression = suppression,
                    )
                }
            }
        }
    }

    private fun classifyProbeReplay(
        cand: MutationCandidate,
        obs: SiteObservation,
        constraint: DomainConstraint,
        outcome: TestRunOutcome,
        telemetry: tmt.kotlin.runner.ReplayTelemetry,
        baselineInventory: Set<String>,
        inBaseline: Boolean,
        sourceText: String,
        options: CampaignOptions,
    ): Finding {
        val spec = cand.probeSpec!!
        if (outcome.timedOut) {
            return Finding(
                id = cand.id,
                status = FindingStatus.KILLED,
                evidence = EvidenceTag.REPLAYED,
                file = cand.file,
                line = cand.span.startLine,
                column = cand.span.startColumn,
                endLine = cand.span.endLine,
                endColumn = cand.span.endColumn,
                rule = cand.rule,
                expression = cand.expression,
                mutation = cand.mutation,
                timedOut = true,
                detail = "Probe replay exceeded timeout (${options.timeoutSeconds}s)",
            )
        }
        if (outcome.exitCode != 0) {
            // Check inventory drift if tests failed without activation
            if (!telemetry.activated && outcome.failedTests.isNotEmpty()) {
                return Finding(
                    id = cand.id,
                    status = FindingStatus.UNSTABLE,
                    evidence = EvidenceTag.REPLAYED,
                    file = cand.file,
                    line = cand.span.startLine,
                    column = cand.span.startColumn,
                    endLine = cand.span.endLine,
                    endColumn = cand.span.endColumn,
                    rule = cand.rule,
                    expression = cand.expression,
                    mutation = cand.mutation,
                    detail = "Tests failed without activating the mutated site",
                )
            }
            return Finding(
                id = cand.id,
                status = FindingStatus.KILLED,
                evidence = EvidenceTag.REPLAYED,
                file = cand.file,
                line = cand.span.startLine,
                column = cand.span.startColumn,
                endLine = cand.span.endLine,
                endColumn = cand.span.endColumn,
                rule = cand.rule,
                expression = cand.expression,
                mutation = cand.mutation,
            )
        }

        // Tests passed: check inventory drift
        if (baselineInventory.isNotEmpty() && outcome.executedTests.isNotEmpty() && outcome.executedTests != baselineInventory) {
            return Finding(
                id = cand.id,
                status = FindingStatus.UNSTABLE,
                evidence = EvidenceTag.REPLAYED,
                file = cand.file,
                line = cand.span.startLine,
                column = cand.span.startColumn,
                endLine = cand.span.endLine,
                endColumn = cand.span.endColumn,
                rule = cand.rule,
                expression = cand.expression,
                mutation = cand.mutation,
                detail = "Test inventory drifted from baseline (${outcome.executedTests.size} vs ${baselineInventory.size})",
            )
        }

        val status = if (telemetry.infected) FindingStatus.ASSERTION_GAP else FindingStatus.INPUT_GAP
        val (interval, distinguishing) = computeGapDetails(spec, obs, constraint)
        val suggestion = if (options.verifyWitnesses || options.suggestAssertions) {
            WitnessSynthesizer.suggestForComparison(sourceText, cand, distinguishing)
        } else null
        val suppression = VerdictClassifier.applySuppression(status, cand.inlineSuppression, inBaseline)
        val tests = if (telemetry.flippedTests.isNotEmpty()) telemetry.flippedTests else obs.observedTests

        return Finding(
            id = cand.id,
            status = status,
            evidence = EvidenceTag.REPLAYED,
            file = cand.file,
            line = cand.span.startLine,
            column = cand.span.startColumn,
            endLine = cand.span.endLine,
            endColumn = cand.span.endColumn,
            rule = cand.rule,
            expression = cand.expression,
            mutation = cand.mutation,
            suppression = suppression,
            thresholdInterval = if (status == FindingStatus.INPUT_GAP) interval else null,
            distinguishingInput = distinguishing?.toString(),
            observedTests = tests,
            suggestion = suggestion,
        )
    }

    private fun isObservationEquivalent(spec: tmt.kotlin.model.ProbeSpec, obs: SiteObservation): Boolean {
        val code = spec.mutantCode
        return when {
            code.startsWith("op:") -> {
                val mutOp = ComparisonOp.fromSymbol(code.removePrefix("op:")) ?: return false
                ComparisonAnalysis.isEquivalentOnObservedMask(spec.op, mutOp, obs.orderMask)
            }
            code.startsWith("thresh:") -> {
                val rhs = spec.rhsLongLiteral ?: return false
                val mutT = code.removePrefix("thresh:").toLongOrNull() ?: return false
                ComparisonAnalysis.isThresholdEquivalentOnObserved(spec.op, rhs, mutT, obs)
            }
            code.startsWith("margin:") -> {
                val delta = code.removePrefix("margin:").toLongOrNull() ?: return false
                ComparisonAnalysis.isMarginEquivalentOnObserved(spec.op, delta, obs)
            }
            code.startsWith("fthresh:") -> {
                val rhs = spec.rhsDoubleLiteral ?: return false
                val mutF = code.removePrefix("fthresh:").toDoubleOrNull() ?: return false
                ComparisonAnalysis.isFloatThresholdEquivalentOnObserved(spec.op, rhs, mutF, obs)
            }
            else -> false
        }
    }

    private fun computeGapDetails(
        spec: tmt.kotlin.model.ProbeSpec,
        obs: SiteObservation,
        constraint: DomainConstraint,
    ): Pair<ThresholdInterval?, Long?> {
        if (spec.kind == ProbeKind.INT_CONST_COMPARISON && spec.rhsLongLiteral != null) {
            val rhs = spec.rhsLongLiteral
            val mutT = if (spec.mutantCode.startsWith("thresh:")) {
                spec.mutantCode.removePrefix("thresh:").toLongOrNull() ?: rhs
            } else {
                rhs
            }
            return ComparisonAnalysis.computeThresholdGap(spec.op, rhs, mutT, obs, constraint)
        }
        return null to null
    }

    private fun intersectLineRanges(a: List<LineRange>?, b: List<LineRange>?): List<LineRange>? {
        if (a == null) return b
        if (b == null) return a
        val result = mutableListOf<LineRange>()
        for (ra in a) {
            for (rb in b) {
                val start = maxOf(ra.start, rb.start)
                val end = minOf(ra.end, rb.end)
                if (start <= end) result.add(LineRange(start, end))
            }
        }
        return result
    }
}
