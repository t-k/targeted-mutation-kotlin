package tmt.kotlin.cli

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import tmt.kotlin.ast.LineRange
import tmt.kotlin.ast.MutationCatalog
import tmt.kotlin.campaign.BaselineFailureException
import tmt.kotlin.campaign.CampaignEngine
import tmt.kotlin.campaign.CampaignOptions
import tmt.kotlin.campaign.JobsPolicy
import tmt.kotlin.campaign.PartialReportCollector
import tmt.kotlin.campaign.ShardSpec
import tmt.kotlin.campaign.VerdictClassifier
import tmt.kotlin.campaign.checkOutputPaths
import tmt.kotlin.campaign.writeReportAtomic
import tmt.kotlin.model.CURRENT_TMT_VERSION
import tmt.kotlin.model.CampaignReport
import tmt.kotlin.model.Finding
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.model.Sanitize
import tmt.kotlin.report.ExplainResolution
import tmt.kotlin.report.OutputFormat
import tmt.kotlin.report.Reporters
import tmt.kotlin.runner.ActiveResourceRegistry
import tmt.kotlin.runner.ProjectDiscovery
import java.io.File
import java.io.InputStream
import java.io.PrintStream
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import kotlin.system.exitProcess

const val TMT_VERSION = CURRENT_TMT_VERSION

fun main(args: Array<String>) {
    val code = CliApp.run(args, System.out, System.err)
    exitProcess(code)
}

object CliApp {
    private val json = Json { prettyPrint = true; encodeDefaults = true; ignoreUnknownKeys = true }

    private val KNOWN_SUBCOMMANDS = setOf("analyze", "list", "baseline", "explain", "version", "help")
    private val KNOWN_FLAGS = setOf(
        "--root", "--module", "--variant", "--gradle-task", "--test", "--filter",
        "--mutators", "--full", "--conventional", "--source-only", "--lines",
        "--include", "--exclude", "--copy-exclude", "--rule", "--exclude-rule",
        "--jvm-arg", "--candidate", "--replay-survivors", "--since", "--undo-changes",
        "--no-weakened-tests", "--baseline", "--write-baseline", "--replace-baseline",
        "--allow-stale-survivors", "--fail-on-gaps", "--no-fail-on-gaps", "--fail-on-empty", "--require-reached", "--fail-on-timeout",
        "--ignore-likely-equivalent", "--markdown-summary",
        "--checkpoint", "--report-only", "--shard", "--audit", "--verify-survivors",
        "--verify-witnesses", "--suggest-assertions", "--timeout", "--build-timeout",
        "--kill-grace", "--infra-retries", "--no-daemon", "-j", "--jobs",
        "--no-worker-pool", "--no-build-cache", "--android-e2e", "--device",
        "--android-clear-data", "--android-runner", "--format", "--out", "--output",
        "--json-out", "--jsonl-out", "--sarif-out", "--markdown-out",
        "--show-unreached", "--show-non-viable", "--progress", "--quiet", "-q", "--verbose", "--no-config",
        "--after-abnormal-exit", "--after-failed-trial", "--emit-todos", "--from",
        "--help", "-h", "--version",
    )

    fun run(
        args: Array<String>,
        out: PrintStream = System.out,
        err: PrintStream = System.err,
        stdin: InputStream = System.`in`,
        workingDir: File = File("."),
    ): Int {
        if (args.isEmpty()) {
            out.print(USAGE)
            return 0
        }

        val cmd = args[0]
        if (cmd == "--help" || cmd == "-h" || cmd == "help") {
            out.print(USAGE)
            return 0
        }
        if (cmd == "--version" || cmd == "version") {
            out.println("targeted-mutation-kotlin $TMT_VERSION")
            return 0
        }

        val subcommand = when (cmd) {
            "analyze", "list", "baseline", "explain" -> cmd
            else -> {
                val hint = MutationCatalog.closestRuleSuggestion(cmd, KNOWN_SUBCOMMANDS)
                    ?.let { " Did you mean '$it'?" }.orEmpty()
                err.println("Error: unknown subcommand '${Sanitize.terminal(cmd)}'.$hint Use 'analyze', 'list', 'baseline', 'explain', or 'version'.")
                return 1
            }
        }

        val subArgs = args.drop(1)
        if (subArgs.any { it == "--help" || it == "-h" }) {
            out.print(USAGE)
            return 0
        }

        if (subcommand == "explain") {
            return runExplain(subArgs, out, err, stdin)
        }

        return try {
            val parsed = parseArgs(subcommand, subArgs, err, workingDir)
            val engine = CampaignEngine()

            when (subcommand) {
                "list" -> {
                    if (parsed.format == OutputFormat.SARIF) {
                        throw IllegalArgumentException(
                            "Unsupported --format 'sarif' for 'list'. Use text, json, jsonl, or markdown.",
                        )
                    }
                    val discovery = engine.discoverCandidatesDetailed(parsed.options)
                    val candidates = discovery.candidates
                    val javaOnlyNotice = if (candidates.isEmpty() && discovery.project.kotlinSourceFiles.isEmpty() && discovery.project.javaSourceFileCount > 0) {
                        "No Kotlin (.kt) source files found in the selected scope under '${discovery.project.rootDir.path}' " +
                            "(found ${discovery.project.javaSourceFileCount} .java file(s); Java sources are not mutated)."
                    } else null
                    if (parsed.options.failOnEmpty && candidates.isEmpty()) {
                        val detail = javaOnlyNotice?.let { " $it" }.orEmpty()
                        throw IllegalArgumentException("No mutation candidates matched the selected scope (--fail-on-empty).$detail")
                    }
                    if (javaOnlyNotice != null) {
                        err.println("Note: ${Sanitize.terminal(javaOnlyNotice)}")
                    }
                    val priorNote = if (discovery.skippedPriorReport > 0) {
                        " (${discovery.skippedPriorReport} skipped from prior report)"
                    } else {
                        ""
                    }
                    val rendered = when (parsed.format) {
                        OutputFormat.JSON -> json.encodeToString(candidates) + "\n"
                        OutputFormat.JSONL -> candidates.joinToString("\n") { Json.encodeToString(it) } +
                            if (candidates.isEmpty()) "" else "\n"
                        OutputFormat.MARKDOWN -> buildString {
                            append("| Location | Rule | ID | Expression -> Mutation |\n")
                            append("| --- | --- | --- | --- |\n")
                            for (c in candidates) {
                                val file = Reporters.escapeMd(c.file)
                                val rule = Reporters.escapeMd(c.rule)
                                val id = Reporters.escapeMd(c.id)
                                val expr = Reporters.escapeMd(c.expression)
                                val mut = Reporters.escapeMd(c.mutation)
                                append("| `$file:${c.span.startLine}:${c.span.startColumn}` | `$rule` | `$id` | `$expr` -> `$mut` |\n")
                            }
                            append("\n${candidates.size} candidates$priorNote\n")
                        }
                        OutputFormat.TEXT -> buildString {
                            for (c in candidates) {
                                append("${Sanitize.terminal(c.file)}:${c.span.startLine}:${c.span.startColumn} ")
                                append("${Sanitize.terminal(c.rule)} [${c.id}] ")
                                append("${Sanitize.terminal(c.expression)} -> ${Sanitize.terminal(c.mutation)}\n")
                            }
                            append("${candidates.size} candidates$priorNote\n")
                        }
                        OutputFormat.SARIF -> error("unreachable")
                    }
                    writeOutput(rendered, parsed.outputFile, out)
                    0
                }
                "baseline" -> {
                    val outBaseline = parsed.options.writeBaselineFile
                        ?: throw IllegalArgumentException("'baseline' requires --out <FILE>")
                    runCampaignWithPartialShutdownHook(
                        parsed = parsed,
                        out = out,
                        err = err,
                        reportOutputFile = null,
                        enableCollector = true,
                        runCampaign = { collector ->
                            engine.run(parsed.options.copy(writeBaselineFile = outBaseline, partialCollector = collector))
                        },
                        exitCodeOf = { report -> if (report.counts.incomplete > 0) 3 else 0 },
                    )
                }
                else -> {
                    runCampaignWithPartialShutdownHook(
                        parsed = parsed,
                        out = out,
                        err = err,
                        reportOutputFile = parsed.outputFile,
                        enableCollector = !parsed.options.reportOnly,
                        runCampaign = { collector ->
                            engine.run(parsed.options.copy(partialCollector = collector))
                        },
                        onComplete = { report ->
                            parsed.emitTodosFile?.let { todoFile ->
                                val todoRes = Reporters.emitJunitTodos(report, todoFile)
                                if (todoRes.written) {
                                    err.println("[tmt] Emitted ${todoRes.count} JUnit todo stub(s) to ${Sanitize.terminal(todoRes.path)}")
                                } else {
                                    err.println("[tmt] Skipped --emit-todos '${Sanitize.terminal(todoRes.path)}' (${todoRes.skippedReason ?: "0 gaps"}).")
                                }
                            }
                        },
                        exitCodeOf = { report -> report.exitCode },
                    )
                }
            }
        } catch (e: IllegalArgumentException) {
            err.println("Error: ${Sanitize.terminal(e.message ?: e.toString())}")
            1
        } catch (e: IllegalStateException) {
            err.println("Error: ${Sanitize.terminal(e.message ?: e.toString())}")
            1
        } catch (e: Throwable) {
            err.println("Fatal error: ${Sanitize.terminal(e.message ?: e.toString())}")
            1
        }
    }

    private fun runCampaignWithPartialShutdownHook(
        parsed: ParsedCli,
        out: PrintStream,
        err: PrintStream,
        reportOutputFile: File?,
        enableCollector: Boolean,
        runCampaign: (PartialReportCollector?) -> tmt.kotlin.model.CampaignReport,
        onComplete: ((tmt.kotlin.model.CampaignReport) -> Unit)? = null,
        exitCodeOf: (tmt.kotlin.model.CampaignReport) -> Int,
    ): Int {
        val collector = if (enableCollector) {
            PartialReportCollector(
                profile = parsed.options.profile,
                baselineApplied = parsed.options.baselineFile?.path,
            )
        } else null
        val outputLock = Any()
        var outputEmitted = false
        val shutdownHook = collector?.let { col ->
            Thread({
                // Stop new child launches and reclaim active resources independently of report I/O
                // so a stalled stdout pipe can never block subprocess or snapshot cleanup.
                ActiveResourceRegistry.markShuttingDown()
                val cleanupThread = Thread({
                    runCatching { ActiveResourceRegistry.cleanupAllOnShutdown() }
                }, "tmt-shutdown-cleanup").apply {
                    isDaemon = true
                    start()
                }
                synchronized(outputLock) {
                    val shouldEmit = col.hasCandidates() || parsed.additionalOutputs.isNotEmpty() ||
                        parsed.format == OutputFormat.JSON ||
                        parsed.format == OutputFormat.JSONL ||
                        parsed.format == OutputFormat.MARKDOWN ||
                        parsed.format == OutputFormat.SARIF
                    if (!outputEmitted && shouldEmit) {
                        outputEmitted = true
                        runCatching {
                            val reason = if (col.hasCandidates()) {
                                "Interrupted before evaluation completed"
                            } else {
                                "Interrupted before candidate discovery completed"
                            }
                            val partial = col.buildPartialReport(reason = reason)
                            writeReports(partial, parsed, reportOutputFile, out)
                            err.println("[tmt] Received termination signal, flushed partial results.")
                        }.onFailure {
                            err.println("[tmt] " + Sanitize.terminal(it.message ?: it.toString()))
                        }
                        err.flush()
                    }
                }
                runCatching { cleanupThread.join(5_000L) }
            }, "tmt-partial-report-hook")
        }
        if (shutdownHook != null) {
            runCatching { Runtime.getRuntime().addShutdownHook(shutdownHook) }
        }
        return try {
            val report = try {
                runCampaign(collector)
            } catch (e: BaselineFailureException) {
                synchronized(outputLock) {
                    if (ActiveResourceRegistry.isShuttingDown()) return 1
                    if (!outputEmitted) {
                        outputEmitted = true
                        emitBaselineFailureReportIfStructured(e, parsed, out, err)
                    }
                }
                return 1
            }
            parsed.progressReporter?.flushFinal()
            synchronized(outputLock) {
                if (ActiveResourceRegistry.isShuttingDown()) return 1
                if (!outputEmitted) {
                    outputEmitted = true
                    writeReports(report, parsed, reportOutputFile, out)
                }
            }
            onComplete?.invoke(report)
            exitCodeOf(report)
        } finally {
            if (shutdownHook != null) {
                runCatching { Runtime.getRuntime().removeShutdownHook(shutdownHook) }
            }
        }
    }

    private data class ParsedCli(
        val options: CampaignOptions,
        val format: OutputFormat,
        val outputFile: File?,
        val additionalOutputs: Map<OutputFormat, File>,
        val showUnreached: Boolean,
        val showNonViable: Boolean,
        val compactMarkdown: Boolean = false,
        val emitTodosFile: File? = null,
        val progressReporter: ThrottledProgressReporter? = null,
    )

    private fun parseArgs(subcommand: String, args: List<String>, err: PrintStream, workingDir: File = File(".")): ParsedCli {
        var rootDir = workingDir
        var rootExplicit = false
        var profileOverride: MutationProfile? = null
        var modulePath: String? = null
        var androidVariant: String? = null
        var gradleTask: String? = null
        var testFilter: String? = null
        val explicitPaths = mutableListOf<String>()
        val lineFilters = mutableMapOf<String, MutableList<LineRange>>()
        val includeGlobs = mutableListOf<String>()
        val excludeGlobs = mutableListOf<String>()
        val copyExcludes = mutableListOf<String>()
        val includeRules = mutableSetOf<String>()
        val excludeRules = mutableSetOf<String>()
        val cliJvmArgs = mutableListOf<String>()
        var candidateId: String? = null
        var replaySurvivors: File? = null
        var sinceRev: String? = null
        var undoChanges = false
        var checkWeakenedTests = true
        var baselineFile: File? = null
        var writeBaselineFile: File? = null
        var checkpointFile: File? = null
        var shard: ShardSpec? = null
        var auditCount = 0
        var verifySurvivors = false
        var verifyWitnesses = false
        var suggestAssertions = false
        var timeoutSeconds: Long? = null
        var buildTimeoutSeconds: Long? = null
        var killGraceSeconds: Long? = null
        var infraRetries: Int? = null
        var noDaemon = false
        var jobs: Int? = null
        var noWorkerPool = false
        var noBuildCache = false
        var androidE2E = false
        val androidDevices = mutableListOf<String>()
        var androidClearData: Boolean? = null
        var androidRunner: String? = null
        var format = OutputFormat.TEXT
        var formatExplicit = false
        var compactMarkdown = false
        var outputFile: File? = null
        val additionalOutputs = linkedMapOf<OutputFormat, File>()
        var showUnreached = false
        var showNonViable = false
        var progress = false
        var replaceBaseline = false
        var allowStaleSurvivors = false
        var failOnGaps: Boolean? = null
        var failOnEmpty: Boolean? = null
        var requireReached: Boolean? = null
        var failOnTimeout: Boolean? = null
        var ignoreLikelyEquivalent: Boolean? = null
        var reportOnly = false
        var afterAbnormalExit: String? = null
        var afterFailedTrial: String? = null
        var noConfig = false
        var verbose = false
        var quiet = false
        var emitTodosFile: File? = null

        var i = 0
        fun nextValue(flag: String): String {
            if (i + 1 >= args.size) throw IllegalArgumentException("Missing value for $flag")
            i++
            return args[i]
        }

        while (i < args.size) {
            val arg = args[i]
            when (arg) {
                "--root" -> {
                    val rawRoot = nextValue(arg)
                    val f = File(rawRoot)
                    rootDir = if (f.isAbsolute) f else File(workingDir, rawRoot)
                    rootExplicit = true
                }
                "--module" -> modulePath = nextValue(arg)
                "--variant" -> androidVariant = nextValue(arg)
                "--gradle-task" -> gradleTask = nextValue(arg)
                "--test", "--filter" -> testFilter = nextValue(arg)
                "--mutators" -> {
                    val raw = nextValue(arg)
                    profileOverride = MutationProfile.parse(raw)
                        ?: throw IllegalArgumentException("Unknown profile '$raw'. Use targeted, conventional, full, or source-only.")
                }
                "--full" -> profileOverride = MutationProfile.FULL
                "--conventional" -> profileOverride = MutationProfile.CONVENTIONAL
                "--source-only" -> profileOverride = MutationProfile.SOURCE_ONLY
                "--lines" -> {
                    val spec = nextValue(arg)
                    val (file, range) = parseLineSpec(spec)
                    lineFilters.getOrPut(file) { mutableListOf() }.add(range)
                }
                "--include" -> includeGlobs.add(nextValue(arg))
                "--exclude" -> excludeGlobs.add(nextValue(arg))
                "--copy-exclude" -> copyExcludes.add(nextValue(arg))
                "--rule" -> includeRules.add(nextValue(arg))
                "--exclude-rule" -> excludeRules.add(nextValue(arg))
                "--jvm-arg" -> cliJvmArgs.add(nextValue(arg))
                "--candidate" -> candidateId = nextValue(arg)
                "--replay-survivors" -> replaySurvivors = File(nextValue(arg))
                "--since" -> sinceRev = nextValue(arg)
                "--undo-changes" -> undoChanges = true
                "--no-weakened-tests" -> {
                    checkWeakenedTests = false
                    System.err.println("Warning: --no-weakened-tests is deprecated and currently a no-op.")
                }
                "--baseline" -> baselineFile = File(nextValue(arg))
                "--write-baseline" -> writeBaselineFile = File(nextValue(arg))
                "--replace-baseline" -> replaceBaseline = true
                "--allow-stale-survivors" -> allowStaleSurvivors = true
                "--fail-on-gaps" -> failOnGaps = true
                "--no-fail-on-gaps" -> failOnGaps = false
                "--fail-on-empty" -> failOnEmpty = true
                "--require-reached" -> requireReached = true
                "--fail-on-timeout" -> failOnTimeout = true
                "--ignore-likely-equivalent" -> ignoreLikelyEquivalent = true
                "--markdown-summary" -> compactMarkdown = true
                "--checkpoint" -> checkpointFile = File(nextValue(arg))
                "--report-only" -> reportOnly = true
                "--shard" -> shard = ShardSpec.parse(nextValue(arg))
                "--audit" -> {
                    val maybeNum = args.getOrNull(i + 1)?.toIntOrNull()
                    if (maybeNum != null) {
                        i++
                        auditCount = maybeNum
                    } else {
                        auditCount = Int.MAX_VALUE
                    }
                }
                "--verify-survivors" -> verifySurvivors = true
                "--verify-witnesses" -> verifyWitnesses = true
                "--suggest-assertions" -> suggestAssertions = true
                "--timeout" -> timeoutSeconds = nextValue(arg).toLongOrNull()
                    ?: throw IllegalArgumentException("Invalid --timeout integer")
                "--build-timeout" -> buildTimeoutSeconds = nextValue(arg).toLongOrNull()
                    ?: throw IllegalArgumentException("Invalid --build-timeout integer")
                "--kill-grace" -> {
                    val g = nextValue(arg).toLongOrNull()
                        ?: throw IllegalArgumentException("Invalid --kill-grace integer")
                    require(g >= 0) { "--kill-grace must be >= 0" }
                    killGraceSeconds = g
                }
                "--infra-retries" -> {
                    val r = nextValue(arg).toIntOrNull()
                        ?: throw IllegalArgumentException("Invalid --infra-retries integer")
                    require(r >= 0) { "--infra-retries must be >= 0" }
                    infraRetries = r
                }
                "--no-daemon" -> noDaemon = true
                "-j", "--jobs" -> {
                    val j = nextValue(arg).toIntOrNull()
                        ?: throw IllegalArgumentException("Invalid --jobs integer")
                    require(j >= 1) { "--jobs must be >= 1" }
                    jobs = j
                }
                "--no-worker-pool" -> noWorkerPool = true
                "--no-build-cache" -> noBuildCache = true
                "--android-e2e" -> androidE2E = true
                "--device" -> androidDevices.addAll(nextValue(arg).split(',').map { it.trim() }.filter { it.isNotEmpty() })
                "--android-clear-data" -> androidClearData = true
                "--android-runner" -> androidRunner = nextValue(arg)
                "--format" -> {
                    val raw = nextValue(arg)
                    format = OutputFormat.parse(raw)
                        ?: throw IllegalArgumentException("Unknown format '$raw'. Use text, json, jsonl, sarif, or markdown.")
                    formatExplicit = true
                }
                "--json-out", "--jsonl-out", "--sarif-out", "--markdown-out" -> {
                    require(subcommand != "list") { "Use --format and --out for 'list'." }
                    val formatName = arg.removePrefix("--").removeSuffix("-out")
                    additionalOutputs[requireNotNull(OutputFormat.parse(formatName))] = File(nextValue(arg))
                }
                "--out", "--output" -> {
                    val f = File(nextValue(arg))
                    if (subcommand == "baseline") writeBaselineFile = f else outputFile = f
                }
                "--show-unreached" -> showUnreached = true
                "--show-non-viable" -> showNonViable = true
                "--progress" -> progress = true
                "--quiet", "-q" -> quiet = true
                "--verbose" -> verbose = true
                "--no-config" -> noConfig = true
                "--after-abnormal-exit" -> afterAbnormalExit = nextValue(arg).takeIf { it.isNotBlank() }
                "--after-failed-trial" -> afterFailedTrial = nextValue(arg).takeIf { it.isNotBlank() }
                "--emit-todos" -> emitTodosFile = File(nextValue(arg))
                else -> {
                    if (arg.startsWith("-")) {
                        if (subcommand == "analyze" && arg == "--list") {
                            throw IllegalArgumentException("Unknown option: --list. Use the 'list' subcommand instead (e.g., targeted-mutation-kotlin list ...)")
                        }
                        val suggestion = MutationCatalog.closestRuleSuggestion(arg, KNOWN_FLAGS)
                        val hint = if (suggestion != null) " Did you mean '$suggestion'?" else ""
                        throw IllegalArgumentException("Unknown option: $arg.$hint")
                    }
                    explicitPaths.add(arg)
                }
            }
            i++
        }

        checkOutputPaths(buildMap {
            outputFile?.let { put("--out", it) }
            additionalOutputs.forEach { (format, file) -> put("--${format.cliName}-out", file) }
            emitTodosFile?.let { put("--emit-todos", it) }
        }, checkpointFile, baselineFile, writeBaselineFile, replaySurvivors)
        if (undoChanges && sinceRev == null) {
            throw IllegalArgumentException("--undo-changes requires --since <REV>")
        }
        if (reportOnly && checkpointFile == null) {
            throw IllegalArgumentException("--report-only requires --checkpoint <FILE>")
        }

        if (!rootExplicit && explicitPaths.size == 1) {
            val rawPos = explicitPaths.first()
            val rawPosFile = File(rawPos)
            val posFile = if (rawPosFile.isAbsolute) rawPosFile else File(workingDir, rawPos)
            if (posFile.isDirectory && ProjectDiscovery.hasGradleProjectMarker(posFile)) {
                val cwdCanonical = rootDir.canonicalFile
                val posCanonical = posFile.canonicalFile
                val isInsideCwd = posCanonical.toPath().startsWith(cwdCanonical.toPath())
                // Never auto-promote a symlink inside cwd that escapes outside cwd (even under OS path aliases like /var -> /private/var).
                val escapesViaSymlink = isPathLexicallyInside(posFile, cwdCanonical) && !isInsideCwd
                if (!escapesViaSymlink) {
                    val cwdIsGradle = ProjectDiscovery.hasGradleProjectMarker(cwdCanonical)
                    val hasOwnSettings = ProjectDiscovery.hasOwnSettingsFile(posCanonical)
                    val isIncludedSubmodule = cwdIsGradle &&
                        isInsideCwd &&
                        posCanonical != cwdCanonical &&
                        ProjectDiscovery.isIncludedModuleDir(cwdCanonical, posCanonical)
                    if (!cwdIsGradle || !isInsideCwd || posCanonical == cwdCanonical || (hasOwnSettings && !isIncludedSubmodule)) {
                        rootDir = posFile
                        explicitPaths.clear()
                        if (posCanonical != cwdCanonical) {
                            err.println("Note: treating positional Gradle project path '${Sanitize.terminal(rawPos)}' as --root.")
                        }
                    }
                }
            }
        }

        val runnerSection = if (androidE2E) "android_e2e" else "jvm"
        val cfg = if (noConfig) ProjectConfig() else ConfigLoader.load(rootDir, runnerSection = runnerSection)
        val effectiveProfile = profileOverride
            ?: cfg.profile?.let { MutationProfile.parse(it) }
            ?: MutationProfile.TARGETED

        if (effectiveProfile == MutationProfile.SOURCE_ONLY && (suggestAssertions || verifyWitnesses)) {
            err.println("Note: --suggest-assertions / --verify-witnesses require runtime probe observations and have no effect under --source-only.")
        }

        ConfigLoader.validateJvmArgs(cliJvmArgs, "--jvm-arg")

        val progressReporter = if (progress && !quiet) ThrottledProgressReporter(err) else null

        val options = CampaignOptions(
            rootDir = rootDir,
            profile = effectiveProfile,
            modulePath = modulePath ?: cfg.module,
            androidVariant = androidVariant ?: cfg.androidVariant ?: "debug",
            gradleTask = gradleTask ?: cfg.gradleTask,
            testFilter = testFilter ?: cfg.testFilter,
            explicitPaths = explicitPaths,
            lineFilters = lineFilters,
            includeGlobs = includeGlobs.ifEmpty { cfg.includeGlobs },
            requireEachIncludeMatch = includeGlobs.isNotEmpty(),
            excludeGlobs = excludeGlobs + cfg.excludeGlobs,
            copyExcludes = copyExcludes + cfg.copyExcludes,
            checkpointFiles = cfg.checkpointFiles,
            checkpointEnv = cfg.checkpointEnv,
            includeRules = includeRules,
            excludeRules = excludeRules + cfg.excludeRules,
            jvmArgs = cfg.jvmArgs + cliJvmArgs,
            candidateIdFilter = candidateId,
            replaySurvivorsFile = replaySurvivors,
            sinceRev = sinceRev,
            undoChanges = undoChanges,
            checkWeakenedTests = checkWeakenedTests,
            baselineFile = baselineFile,
            writeBaselineFile = writeBaselineFile,
            checkpointFile = checkpointFile,
            shard = shard,
            auditCount = auditCount,
            verifySurvivors = verifySurvivors,
            verifyWitnesses = verifyWitnesses,
            suggestAssertions = suggestAssertions,
            timeoutExplicit = timeoutSeconds != null || cfg.timeoutExplicit,
            timeoutSeconds = timeoutSeconds ?: cfg.timeoutSeconds ?: 120L,
            buildTimeoutSeconds = buildTimeoutSeconds ?: cfg.buildTimeoutSeconds ?: 300L,
            killGraceSeconds = killGraceSeconds ?: cfg.killGraceSeconds ?: 5L,
            infraRetries = infraRetries ?: cfg.infraRetries ?: 0,
            noDaemon = noDaemon,
            jobs = jobs ?: cfg.jobs ?: JobsPolicy.cpuDefaultJobs(),
            jobsExplicit = jobs != null || cfg.jobs != null,
            usePersistentWorkers = !noWorkerPool,
            useWarmWorkspace = !noBuildCache,
            androidE2E = androidE2E,
            androidDevices = androidDevices.ifEmpty { cfg.androidDevices }.distinct(),
            androidClearData = androidClearData ?: cfg.androidClearData ?: false,
            androidRunner = androidRunner ?: cfg.androidRunner,
            replaceBaseline = replaceBaseline,
            allowStaleSurvivors = allowStaleSurvivors,
            failOnGaps = failOnGaps ?: cfg.failOnGaps ?: true,
            failOnEmpty = failOnEmpty ?: cfg.failOnEmpty ?: false,
            requireReached = requireReached ?: cfg.requireReached ?: false,
            failOnTimeout = failOnTimeout ?: cfg.failOnTimeout ?: false,
            ignoreLikelyEquivalent = ignoreLikelyEquivalent ?: cfg.ignoreLikelyEquivalent ?: false,
            reportOnly = reportOnly,
            afterAbnormalExit = afterAbnormalExit ?: cfg.afterAbnormalExit,
            afterFailedTrial = afterFailedTrial ?: cfg.afterFailedTrial,
            verbose = verbose,
            quiet = quiet,
            outputFileForExclude = outputFile,
            additionalOutputFiles = additionalOutputs.values.toList(),
            progressCallback = progressReporter?.let { rep -> { msg -> rep.onProgress(msg) } },
            statusCallback = { msg -> err.println(Sanitize.terminal(msg)) },
        )

        val effectiveFormat = if (compactMarkdown && !formatExplicit) OutputFormat.MARKDOWN else format
        return ParsedCli(
            options = options,
            format = effectiveFormat,
            outputFile = outputFile,
            additionalOutputs = additionalOutputs,
            showUnreached = showUnreached,
            showNonViable = showNonViable,
            compactMarkdown = compactMarkdown,
            emitTodosFile = emitTodosFile,
            progressReporter = progressReporter,
        )
    }

    private fun isPathLexicallyInside(target: File, ancestorCanonical: File): Boolean {
        var cur: File? = target.toPath().toAbsolutePath().normalize().toFile()
        var depth = 0
        while (cur != null && depth < 64) {
            val parent = cur.parentFile
            if (parent != null && parent.canonicalFile == ancestorCanonical) return true
            if (!Files.isSymbolicLink(cur.toPath()) && cur.canonicalFile == ancestorCanonical) return true
            cur = parent
            depth++
        }
        return false
    }

    private fun parseLineSpec(spec: String): Pair<String, LineRange> {
        val colon = spec.lastIndexOf(':')
        if (colon <= 0) {
            return spec.replace('\\', '/') to LineRange(1, Int.MAX_VALUE)
        }
        val file = spec.substring(0, colon).replace('\\', '/')
        val rangePart = spec.substring(colon + 1)
        val dash = rangePart.indexOf('-')
        val range = if (dash < 0) {
            val line = rangePart.toIntOrNull() ?: throw IllegalArgumentException("Invalid --lines spec: $spec")
            LineRange(line, line)
        } else {
            val start = rangePart.substring(0, dash).toIntOrNull()
                ?: throw IllegalArgumentException("Invalid --lines start: $spec")
            val end = rangePart.substring(dash + 1).toIntOrNull()
                ?: throw IllegalArgumentException("Invalid --lines end: $spec")
            require(start <= end) { "Invalid --lines range ($start > $end): $spec" }
            LineRange(start, end)
        }
        return file to range
    }

    private fun emitBaselineFailureReportIfStructured(
        e: BaselineFailureException,
        parsed: ParsedCli,
        out: PrintStream,
        err: PrintStream,
    ) {
        err.println("Error: ${Sanitize.terminal(e.info.message)}")
        for (w in e.warnings) {
            err.println("Warning: ${Sanitize.terminal(w)}")
        }
        if (parsed.options.verbose && e.verboseOutput.isNotBlank()) {
            err.println("--- verbose baseline output ---")
            err.println(e.verboseOutput)
        } else if (!parsed.options.verbose && e.verboseOutput.isNotBlank()) {
            err.println("Hint: re-run with --verbose to see full baseline output.")
        }
        if (parsed.format != OutputFormat.TEXT || parsed.additionalOutputs.isNotEmpty()) {
            val emptyCounts = VerdictClassifier.buildCounts(
                sites = 0,
                findings = emptyList(),
                mutationReplays = 0,
                sourceRuns = 0,
                avoided = 0,
                auditRuns = 0,
                resumed = 0,
            )
            val failureReport = CampaignReport(
                profile = parsed.options.profile,
                capabilities = CampaignEngine.buildCapabilities(e.projectKind, parsed.options),
                exitCode = 1,
                evaluation = "baseline-failed",
                counts = emptyCounts,
                findings = emptyList(),
                baselineApplied = parsed.options.baselineFile?.path,
                baselineFailure = e.info,
                warnings = e.warnings.takeIf { it.isNotEmpty() },
            )
            writeReports(failureReport, parsed, parsed.outputFile, out, includePrimary = parsed.format != OutputFormat.TEXT)
        }
    }

    private fun writeReports(
        report: CampaignReport,
        parsed: ParsedCli,
        primary: File?,
        out: PrintStream,
        includePrimary: Boolean = true,
    ) {
        val errors = mutableListOf<String>()
        fun emit(format: OutputFormat, file: File?) {
            try {
                val content = Reporters.format(report, format, parsed.showUnreached, parsed.showNonViable, parsed.compactMarkdown)
                writeOutput(content, file, out)
            } catch (e: Exception) {
                errors.add("${format.cliName} (${file ?: "stdout"}): ${e.message ?: e}")
            }
        }
        if (includePrimary) emit(parsed.format, primary)
        parsed.additionalOutputs.forEach { (format, file) -> emit(format, file) }
        check(errors.isEmpty()) { "Failed to write reports: " + errors.joinToString("; ") }
    }

    private fun writeOutput(content: String, outputFile: File?, out: PrintStream) {
        if (outputFile != null) {
            writeReportAtomic(outputFile, content)
        } else {
            out.print(content)
            check(!out.checkError()) { "Failed to write to stdout" }
        }
    }

    private fun runExplain(
        args: List<String>,
        out: PrintStream,
        err: PrintStream,
        stdin: InputStream,
    ): Int {
        var targetId: String? = null
        var fromFile: File? = null
        var i = 0
        while (i < args.size) {
            val arg = args[i]
            when (arg) {
                "--from" -> {
                    if (i + 1 >= args.size) {
                        err.println("Error: Missing value for --from")
                        return 1
                    }
                    fromFile = File(args[++i])
                }
                else -> {
                    if (arg.startsWith("-")) {
                        val suggestion = MutationCatalog.closestRuleSuggestion(arg, setOf("--from", "--help", "-h"))
                        val hint = if (suggestion != null) " Did you mean '$suggestion'?" else ""
                        err.println("Error: Unknown option for explain: ${Sanitize.terminal(arg)}.$hint")
                        return 1
                    }
                    if (targetId == null) {
                        targetId = arg
                    } else {
                        err.println("Error: Unexpected extra argument for explain: ${Sanitize.terminal(arg)}")
                        return 1
                    }
                }
            }
            i++
        }
        val query = targetId?.takeIf { it.isNotBlank() }
        if (query == null) {
            err.println("Error: 'explain' requires a finding ID, site (file:line[:col]), or unique ID prefix.")
            return 1
        }
        val raw = try {
            if (fromFile != null) {
                if (!fromFile.isFile) {
                    err.println("Error: Report file not found: ${Sanitize.terminal(fromFile.path)}")
                    return 1
                }
                fromFile.readText(Charsets.UTF_8)
            } else {
                val maxBytes = 64 * 1024 * 1024 // 64 MiB safety cap for stdin pipe
                val buf = java.io.ByteArrayOutputStream()
                val chunk = ByteArray(8192)
                var total = 0
                while (true) {
                    val read = stdin.read(chunk)
                    if (read <= 0) break
                    total += read
                    if (total > maxBytes) {
                        err.println("Error: Stdin report exceeds 64 MiB limit; pass --from <FILE> instead.")
                        return 1
                    }
                    buf.write(chunk, 0, read)
                }
                buf.toString(Charsets.UTF_8)
            }
        } catch (e: Throwable) {
            err.println("Error: Failed to read report input: ${Sanitize.terminal(e.message ?: e.toString())}")
            return 1
        }
        if (raw.isBlank()) {
            err.println("Error: Empty report input. Pass --from <report.json|jsonl> or pipe JSON/JSONL on stdin.")
            return 1
        }
        val report = try {
            parseReportText(raw)
        } catch (e: Throwable) {
            err.println("Error: Failed to parse JSON/JSONL report: ${Sanitize.terminal(e.message ?: e.toString())}")
            return 1
        }
        return when (val res = Reporters.resolveExplainTarget(report, query)) {
            is ExplainResolution.Matched -> {
                out.print(Reporters.formatExplain(res.finding))
                0
            }
            is ExplainResolution.Ambiguous -> {
                err.println("Error: Ambiguous query '${Sanitize.terminal(query)}' matched ${res.matches.size} findings:")
                for (m in res.matches.take(10)) {
                    err.println("  ${Sanitize.terminal(m.id)}  ${Sanitize.terminal(m.file)}:${m.line}:${m.column} [${Sanitize.terminal(m.rule)}] ${Sanitize.terminal(m.mutation)}")
                }
                1
            }
            ExplainResolution.NotFound -> {
                err.println("Error: No finding matched '${Sanitize.terminal(query)}' in report (${report.findings.size} finding(s)).")
                1
            }
        }
    }

    internal fun parseReportText(raw: String): CampaignReport {
        val trimmed = raw.trim()
        // Try full JSON CampaignReport first
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            runCatching { return json.decodeFromString<CampaignReport>(trimmed) }
        }
        // Fallback: JSONL (each finding on its own line + optional summary line)
        val findings = mutableListOf<Finding>()
        for ((idx, line) in trimmed.lines().withIndex()) {
            val l = line.trim()
            if (l.isEmpty()) continue
            val elem = try {
                json.parseToJsonElement(l)
            } catch (e: Throwable) {
                throw IllegalArgumentException("Malformed JSONL at line ${idx + 1}: ${e.message}", e)
            }
            val obj = elem as? kotlinx.serialization.json.JsonObject
                ?: throw IllegalArgumentException("Expected JSON object at line ${idx + 1}")
            val typeStr = (obj["type"] as? kotlinx.serialization.json.JsonPrimitive)?.content
            if (typeStr == "summary") continue
            val parsedFinding = try {
                json.decodeFromString<Finding>(l)
            } catch (e: Throwable) {
                throw IllegalArgumentException("Invalid finding JSONL at line ${idx + 1}: ${e.message}", e)
            }
            findings.add(parsedFinding)
        }
        if (findings.isEmpty()) {
            throw IllegalArgumentException("Input is neither a CampaignReport JSON nor JSONL findings stream.")
        }
        val counts = VerdictClassifier.buildCounts(
            sites = findings.map { "${it.file}:${it.line}:${it.column}" }.toSet().size,
            findings = findings,
            mutationReplays = 0,
            sourceRuns = 0,
            avoided = 0,
            auditRuns = 0,
            resumed = 0,
        )
        return CampaignReport(
            profile = MutationProfile.TARGETED,
            exitCode = CampaignReport.computeExitCode(counts),
            counts = counts,
            findings = findings,
        )
    }

    internal class ThrottledProgressReporter(
        private val err: PrintStream,
        private val minIntervalMs: Long = 250L,
        private val clockMs: () -> Long = System::currentTimeMillis,
    ) {
        /** `Wave 1`, `Source`, ...: counters restart in each phase, so its clock must restart as well. */
        private var phase: String? = null
        private var phaseStartedAtMs = clockMs()
        private var lastMessageAtMs = phaseStartedAtMs
        private var activeAudits = 0
        private var auditStartedAtMs = 0L
        private var phaseTotal: String? = null
        private var highestCount = 0L
        private var sampleElapsedMs = 0L
        private var sampleCount = 0
        private var ratePerMs = 0.0
        private val lastPrintedAtMs = AtomicLong(0L)
        @Volatile
        private var lastPendingMsg: String? = null
        @Volatile
        private var lastPrintedMsg: String? = null

        private val progressCountRegex = Regex("""\[(\d+)/(\d+)]""")

        @Synchronized
        fun onProgress(msg: String) {
            val now = clockMs()
            if (msg.startsWith("Auditing ") && activeAudits++ == 0) auditStartedAtMs = now
            if (msg == "Audit complete" && activeAudits > 0) {
                if (--activeAudits == 0) phaseStartedAtMs += (now - auditStartedAtMs).coerceAtLeast(0L)
                return
            }
            val m = progressCountRegex.find(msg)
            if (m != null) {
                val currentPhase = msg.substring(0, m.range.first).trim()
                if (currentPhase != phase) {
                    // Without a `[0/N]` start message, the phase began at the latest when the previous message arrived.
                    phaseStartedAtMs = if (m.groupValues[1] == "0") now else lastMessageAtMs
                    phase = currentPhase
                    phaseTotal = null
                    activeAudits = 0
                    auditStartedAtMs = 0L
                }
                // Parallel replays number their results before reporting them, so a lower count may arrive late.
                val count = m.groupValues[1].toLongOrNull() ?: 0L
                val total = m.groupValues[2]
                val isRestart = count == 0L || total != phaseTotal
                if (isRestart) {
                    if (count == 0L || phaseTotal != null) phaseStartedAtMs = now
                    sampleElapsedMs = 0L
                    sampleCount = 0
                    ratePerMs = 0.0
                }
                if (!isRestart && count < highestCount) {
                    lastMessageAtMs = now
                    return
                }
                if (activeAudits > 0 && !isRestart && count > highestCount) {
                    // Other workers kept advancing during concurrent audit; do not exclude overlapping progress time.
                    auditStartedAtMs = now
                }
                phaseTotal = total
                highestCount = count
            }
            lastMessageAtMs = now
            val formatted = formatWithEta(msg, now)
            val done = m?.groupValues?.get(1)?.toIntOrNull()
            val total = m?.groupValues?.get(2)?.toIntOrNull()
            val isTerminal = done != null && total != null && done >= total
            val elapsedSinceLast = now - lastPrintedAtMs.get()
            if (msg.startsWith("Auditing ") || isTerminal || lastPrintedAtMs.get() == 0L || elapsedSinceLast >= minIntervalMs) {
                err.println("[tmt] ${Sanitize.terminal(formatted)}")
                lastPrintedAtMs.set(now)
                lastPrintedMsg = formatted
                lastPendingMsg = null
            } else {
                lastPendingMsg = formatted
            }
        }

        @Synchronized
        fun flushFinal() {
            val pending = lastPendingMsg
            if (pending != null && pending != lastPrintedMsg) {
                err.println("[tmt] ${Sanitize.terminal(pending)}")
                lastPrintedMsg = pending
                lastPendingMsg = null
            }
        }

        private fun formatWithEta(msg: String, nowMs: Long): String {
            val m = progressCountRegex.find(msg) ?: return msg
            val done = m.groupValues[1].toIntOrNull() ?: return msg
            val total = m.groupValues[2].toIntOrNull() ?: return msg
            if (done <= 0 || total <= 0 || done > total) return msg
            val elapsedMs = ((if (activeAudits > 0) auditStartedAtMs else nowMs) - phaseStartedAtMs).coerceAtLeast(1L)
            if (done == total) {
                val sec = elapsedMs / 1000.0
                return "$msg (${"%.1f".format(sec)}s elapsed)"
            }
            // Batch bursts of parallel completions into one rate sample per reporting interval.
            val delta = elapsedMs - sampleElapsedMs
            if (done > sampleCount && delta >= minIntervalMs.coerceAtLeast(1L)) {
                val recent = (done - sampleCount).toDouble() / delta
                ratePerMs = if (ratePerMs == 0.0) recent else 0.75 * ratePerMs + 0.25 * recent
                sampleCount = done
                sampleElapsedMs = elapsedMs
            }
            val rate = ratePerMs.takeIf { it > 0.0 } ?: (done.toDouble() / elapsedMs)
            val remainingMs = ((total - done) / rate).toLong()
            val etaSec = (remainingMs + 500L) / 1000L
            return "$msg (ETA ~${etaSec}s)"
        }
    }

    private val USAGE = """
        targeted-mutation-kotlin $TMT_VERSION — Targeted mutation testing for Kotlin (JVM & Android)

        Usage:
          targeted-mutation-kotlin analyze [options] [paths...]
          targeted-mutation-kotlin list [options] [paths...]
          targeted-mutation-kotlin baseline --out <FILE> [options] [paths...]
          targeted-mutation-kotlin explain <ID|SITE> [--from <FILE>]
          targeted-mutation-kotlin version

        Target & Gradle/Android Options:
          --root <DIR>             Target Gradle project root (default: .)
          --module <PATH>          Gradle subproject path (e.g. :app or :core:domain)
          --variant <NAME>         Android variant (default: debug -> testDebugUnitTest / assembleDebugAndroidTest)
          --android-e2e            Run 1-build Android E2E (Instrumented / Espresso / Compose UI Test) via adb
          --device <SERIAL>        Android device/emulator serial(s), comma-separated or repeatable
          --android-clear-data     Run `pm clear` on the app between Android E2E replays
          --android-runner <FQCN>  Custom Android InstrumentationTestRunner class name
          --gradle-task <TASK>     Explicit Gradle test task (e.g. test, testDebugUnitTest, jvmTest)
          --test <PATTERN>         Gradle --tests filter pattern
          --jvm-arg <ARG>          Extra JVM argument passed to test JVMs (repeatable, e.g. -Djqwik.database=)
          --lines <FILE:S[-E]>     Restrict mutations to 1-based line ranges (repeatable)
          --include <GLOB>         Include matching repo-relative paths (repeatable)
          --exclude <GLOB>         Exclude matching repo-relative paths (repeatable)
          --copy-exclude <GLOB>    Exclude matching repo-relative paths from workspace snapshot copy (repeatable)

        Profiles & Filtering:
          --mutators <PROFILE>     targeted (default), conventional, full, source-only
                                   targeted: comparisons, logic, arithmetic, min/max, order, any/all, first/last,
                                   null fallbacks, catch blocks, and guards; conventional: comparison swaps only
          --full                   Shorthand for --mutators full (includes Kotlin, Coroutines, Android, Compose rules)
          --conventional           Shorthand for --mutators conventional
          --source-only            Shorthand for --mutators source-only
          --rule <RULE>            Only include candidates matching RULE of the selected profile (repeatable)
          --exclude-rule <RULE>    Exclude matching RULE (repeatable; e.g. string-literal:messages)
          --candidate <ID>         Evaluate only the specified candidate ID
          --replay-survivors <F>   Re-evaluate only gap/unreached IDs from a previous JSON/JSONL report
          --allow-stale-survivors  Warn instead of failing when --replay-survivors contains stale IDs

        PR, CI & Verification:
          --since <REV>            Scope to lines changed since Git REV (+ untracked .kt files)
          --undo-changes           Also revert tracked Git hunks to detect UNTESTED CHANGE
          --baseline <FILE>        Suppress known gap IDs from a baseline JSON file
          --write-baseline <FILE>  Atomically record gap IDs if incomplete == 0 (merges on scoped runs)
          --replace-baseline       Replace existing baseline entries instead of merging out-of-scope entries
          --fail-on-gaps           Exit 2 if unsuppressed gaps remain (default)
          --no-fail-on-gaps        Exit 0 even if unsuppressed gaps remain (errors still exit 1, incomplete runs 3)
          --fail-on-empty          Exit 1 if zero mutation candidates match the selected scope
          --require-reached        Exit 1 if candidates exist but zero were reached by tests
          --fail-on-timeout        Treat confirmed mutant timeouts as incomplete (exit 3) instead of killed
          --ignore-likely-equivalent Exclude likely-equivalent gaps from exit-code gating
          --checkpoint <FILE>      Crash-safe JSONL journal for resumable campaigns (re-evaluates incomplete entries)
          --report-only            Render report (and --write-baseline) directly from --checkpoint without running Gradle/tests
          --shard <K/N>            Deterministic CI sharding (0-based shard K of N)
          --audit [N]              Cross-check up to N probe/pruned verdicts against physical source edits
          --verify-survivors       Force replay of observation-pruned survivors
          --verify-witnesses       Generate concrete JUnit assertion suggestions
          --suggest-assertions     Surface observed tests and JUnit assertion suggestions

        Output & Runtime:
          --format <FMT>           text (default), json, jsonl, sarif, markdown (md)
          --markdown-summary       Emit compact Markdown report with collapsible <details> sections for PR comments
          --out <FILE>             Write output to a regular file (devices and pipes are rejected)
          --json-out <FILE>        Also write a JSON campaign report
          --jsonl-out <FILE>       Also write a JSONL campaign report
          --sarif-out <FILE>       Also write a SARIF campaign report
          --markdown-out <FILE>    Also write a Markdown campaign report
          --emit-todos <FILE>      Emit JUnit 5 @Disabled test stubs for unsuppressed gaps (refuses overwrite)
          --show-unreached         Include unreached sites in text output
          --show-non-viable        Include non-viable mutants in text output
          --progress               Print live progress updates to stderr
          -q, --quiet              Suppress initial ETA estimate and live progress output on stderr
          -j, --jobs <N>           Parallel worker count (default: CPU cores up to 8, lowered to fit memory)
          --no-worker-pool         Disable persistent JUnit worker pool and use Gradle --rerun
          --no-build-cache         Use fresh ephemeral snapshot instead of warm shadow workspace cache
          --timeout <SEC>          Fixed per-mutant timeout (default: 5x baseline, 5-120s for probes and 15-120s for source replays)
                                   Wall-clock timeouts are rechecked serially. Probe hit limits are final.
          --build-timeout <SEC>    Baseline build+test timeout in seconds (default: 300)
          --kill-grace <SEC>       Grace period after SIGTERM before SIGKILL on timeout (default: 5)
          --after-abnormal-exit <C> Shell command to run after abnormal worker/test exit (timeout/crash)
          --after-failed-trial <C> Shell command to run after any failed mutant trial (killed/timeout/crash)
          --no-config              Ignore the project .tmt.toml / tmt.toml configuration file
          --infra-retries <N>      Retry baseline runs on transient infrastructure failures (default: 0)
          --verbose                Include full raw output on baseline failure/timeout
          --no-daemon              Pass --no-daemon to Gradle

        Inline Suppressions:
          // tmt:ignore [reason]                     Suppress all findings on this or next line
          // tmt:ignore[rule1,rule2] [reason]        Suppress only specified rule(s)
          // tmt:ignore[rule:mutation@col] [reason]  Narrow to a specific mutation and/or 1-based column
          /* tmt:ignore[rule] */ expr                Suppress only the immediately following subexpression

        Exit Codes:
          0  Complete run with zero unsuppressed gaps, or any gaps with --no-fail-on-gaps (also list, version, --help)
          1  CLI usage error, invalid config/baseline, or failing baseline test suite
          2  Complete run (incomplete == 0) with at least one unsuppressed gap, unless --no-fail-on-gaps is set
          3  Incomplete run (incomplete > 0; baseline file is not overwritten)
    """.trimIndent() + "\n"
}
