package tmt.kotlin.cli

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import tmt.kotlin.ast.LineRange
import tmt.kotlin.campaign.BaselineFailureException
import tmt.kotlin.campaign.CampaignEngine
import tmt.kotlin.campaign.CampaignOptions
import tmt.kotlin.campaign.PartialReportCollector
import tmt.kotlin.campaign.ShardSpec
import tmt.kotlin.campaign.VerdictClassifier
import tmt.kotlin.model.CampaignReport
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.model.Sanitize
import tmt.kotlin.report.OutputFormat
import tmt.kotlin.report.Reporters
import tmt.kotlin.runner.ActiveResourceRegistry
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.system.exitProcess

const val TMT_VERSION = "0.2.6"

fun main(args: Array<String>) {
    val code = CliApp.run(args, System.out, System.err)
    exitProcess(code)
}

object CliApp {
    private val json = Json { prettyPrint = true; encodeDefaults = true }

    fun run(
        args: Array<String>,
        out: PrintStream = System.out,
        err: PrintStream = System.err,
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
            "analyze", "list", "baseline" -> cmd
            else -> {
                err.println("Error: unknown subcommand '${Sanitize.terminal(cmd)}'. Use 'analyze', 'list', 'baseline', or 'version'.")
                return 1
            }
        }

        val subArgs = args.drop(1)
        if (subArgs.any { it == "--help" || it == "-h" }) {
            out.print(USAGE)
            return 0
        }

        return try {
            val parsed = parseArgs(subcommand, subArgs, err)
            val engine = CampaignEngine()

            when (subcommand) {
                "list" -> {
                    if (parsed.format == OutputFormat.SARIF) {
                        throw IllegalArgumentException(
                            "Unsupported --format 'sarif' for 'list'. Use text, json, jsonl, or markdown.",
                        )
                    }
                    val (_, candidates) = engine.discoverCandidates(parsed.options)
                    if (parsed.options.failOnEmpty && candidates.isEmpty()) {
                        throw IllegalArgumentException("No mutation candidates matched the selected scope (--fail-on-empty).")
                    }
                    val rendered = when (parsed.format) {
                        OutputFormat.JSON -> json.encodeToString(candidates) + "\n"
                        OutputFormat.JSONL -> candidates.joinToString("\n") { Json.encodeToString(it) } +
                            if (candidates.isEmpty()) "" else "\n"
                        OutputFormat.MARKDOWN -> buildString {
                            append("| Location | Rule | ID | Expression -> Mutation |\n")
                            append("| --- | --- | --- | --- |\n")
                            for (c in candidates) {
                                val expr = c.expression.replace("|", "\\|").replace("\n", " ")
                                val mut = c.mutation.replace("|", "\\|").replace("\n", " ")
                                append("| `${c.file}:${c.span.startLine}:${c.span.startColumn}` | `${c.rule}` | `${c.id}` | `$expr` -> `$mut` |\n")
                            }
                            append("\n${candidates.size} candidates\n")
                        }
                        OutputFormat.TEXT -> buildString {
                            for (c in candidates) {
                                append("${Sanitize.terminal(c.file)}:${c.span.startLine}:${c.span.startColumn} ")
                                append("${Sanitize.terminal(c.rule)} [${c.id}] ")
                                append("${Sanitize.terminal(c.expression)} -> ${Sanitize.terminal(c.mutation)}\n")
                            }
                            append("${candidates.size} candidates\n")
                        }
                        OutputFormat.SARIF -> error("unreachable")
                    }
                    writeOutput(rendered, parsed.outputFile, out)
                    0
                }
                "baseline" -> {
                    val outBaseline = parsed.options.writeBaselineFile
                        ?: throw IllegalArgumentException("'baseline' requires --out <FILE>")
                    val opts = parsed.options.copy(writeBaselineFile = outBaseline)
                    val report = try {
                        engine.run(opts)
                    } catch (e: BaselineFailureException) {
                        emitBaselineFailureReportIfStructured(e, parsed, out, err)
                        return 1
                    }
                    val rendered = Reporters.format(report, parsed.format, parsed.showUnreached, parsed.showNonViable)
                    out.print(rendered)
                    if (report.counts.incomplete > 0) 3 else 0
                }
                else -> {
                    val collector = if (!parsed.options.reportOnly) {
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
                                val shouldEmit = col.hasCandidates() ||
                                    parsed.format == OutputFormat.JSON ||
                                    parsed.format == OutputFormat.JSONL
                                if (!outputEmitted && shouldEmit) {
                                    outputEmitted = true
                                    runCatching {
                                        val reason = if (col.hasCandidates()) {
                                            "Interrupted before evaluation completed"
                                        } else {
                                            "Interrupted before candidate discovery completed"
                                        }
                                        val partial = col.buildPartialReport(reason = reason)
                                        val partialRendered = Reporters.format(partial, parsed.format, parsed.showUnreached, parsed.showNonViable)
                                        writeOutputAtomic(partialRendered, parsed.outputFile, out)
                                        err.println("[tmt] Received termination signal, flushed partial results.")
                                        err.flush()
                                    }
                                }
                            }
                            runCatching { cleanupThread.join(5_000L) }
                        }, "tmt-partial-report-hook")
                    }
                    if (shutdownHook != null) {
                        runCatching { Runtime.getRuntime().addShutdownHook(shutdownHook) }
                    }
                    try {
                        val report = try {
                            engine.run(parsed.options.copy(partialCollector = collector))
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
                        val rendered = Reporters.format(report, parsed.format, parsed.showUnreached, parsed.showNonViable)
                        synchronized(outputLock) {
                            if (ActiveResourceRegistry.isShuttingDown()) return 1
                            if (!outputEmitted) {
                                outputEmitted = true
                                writeOutputAtomic(rendered, parsed.outputFile, out)
                            }
                        }
                        report.exitCode
                    } finally {
                        if (shutdownHook != null) {
                            runCatching { Runtime.getRuntime().removeShutdownHook(shutdownHook) }
                        }
                    }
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

    private data class ParsedCli(
        val options: CampaignOptions,
        val format: OutputFormat,
        val outputFile: File?,
        val showUnreached: Boolean,
        val showNonViable: Boolean,
    )

    private fun parseArgs(subcommand: String, args: List<String>, err: PrintStream): ParsedCli {
        var rootDir = File(".")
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
        var outputFile: File? = null
        var showUnreached = false
        var showNonViable = false
        var progress = false
        var replaceBaseline = false
        var allowStaleSurvivors = false
        var failOnEmpty: Boolean? = null
        var requireReached: Boolean? = null
        var failOnTimeout: Boolean? = null
        var reportOnly = false
        var afterAbnormalExit: String? = null
        var afterFailedTrial: String? = null
        var noConfig = false
        var verbose = false

        var i = 0
        fun nextValue(flag: String): String {
            if (i + 1 >= args.size) throw IllegalArgumentException("Missing value for $flag")
            i++
            return args[i]
        }

        while (i < args.size) {
            val arg = args[i]
            when (arg) {
                "--root" -> rootDir = File(nextValue(arg))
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
                "--no-weakened-tests" -> checkWeakenedTests = false
                "--baseline" -> baselineFile = File(nextValue(arg))
                "--write-baseline" -> writeBaselineFile = File(nextValue(arg))
                "--replace-baseline" -> replaceBaseline = true
                "--allow-stale-survivors" -> allowStaleSurvivors = true
                "--fail-on-empty" -> failOnEmpty = true
                "--require-reached" -> requireReached = true
                "--fail-on-timeout" -> failOnTimeout = true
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
                }
                "--out", "--output" -> {
                    val f = File(nextValue(arg))
                    if (subcommand == "baseline") writeBaselineFile = f else outputFile = f
                }
                "--show-unreached" -> showUnreached = true
                "--show-non-viable" -> showNonViable = true
                "--progress" -> progress = true
                "--verbose" -> verbose = true
                "--no-config" -> noConfig = true
                "--after-abnormal-exit" -> afterAbnormalExit = nextValue(arg).takeIf { it.isNotBlank() }
                "--after-failed-trial" -> afterFailedTrial = nextValue(arg).takeIf { it.isNotBlank() }
                else -> {
                    if (arg.startsWith("-")) {
                        throw IllegalArgumentException("Unknown option: $arg")
                    }
                    explicitPaths.add(arg)
                }
            }
            i++
        }

        if (undoChanges && sinceRev == null) {
            throw IllegalArgumentException("--undo-changes requires --since <REV>")
        }
        if (reportOnly && checkpointFile == null) {
            throw IllegalArgumentException("--report-only requires --checkpoint <FILE>")
        }

        val runnerSection = if (androidE2E) "android_e2e" else "jvm"
        val cfg = if (noConfig) ProjectConfig() else ConfigLoader.load(rootDir, runnerSection = runnerSection)
        for (warn in cfg.warnings) {
            err.println("Warning: ${Sanitize.terminal(warn)}")
        }
        val effectiveProfile = profileOverride
            ?: cfg.profile?.let { MutationProfile.parse(it) }
            ?: MutationProfile.TARGETED

        if (effectiveProfile == MutationProfile.SOURCE_ONLY && (suggestAssertions || verifyWitnesses)) {
            err.println("Note: --suggest-assertions / --verify-witnesses require runtime probe observations and have no effect under --source-only.")
        }

        ConfigLoader.validateJvmArgs(cliJvmArgs, "--jvm-arg")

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
            excludeGlobs = excludeGlobs + cfg.excludeGlobs,
            copyExcludes = copyExcludes + cfg.copyExcludes,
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
            timeoutSeconds = timeoutSeconds ?: cfg.timeoutSeconds ?: 120L,
            buildTimeoutSeconds = buildTimeoutSeconds ?: cfg.buildTimeoutSeconds ?: 300L,
            killGraceSeconds = killGraceSeconds ?: cfg.killGraceSeconds ?: 5L,
            infraRetries = infraRetries ?: cfg.infraRetries ?: 0,
            noDaemon = noDaemon,
            jobs = jobs ?: cfg.jobs ?: Runtime.getRuntime().availableProcessors().coerceIn(1, 4),
            usePersistentWorkers = !noWorkerPool,
            useWarmWorkspace = !noBuildCache,
            androidE2E = androidE2E,
            androidDevices = androidDevices.ifEmpty { cfg.androidDevices }.distinct(),
            androidClearData = androidClearData ?: cfg.androidClearData ?: false,
            androidRunner = androidRunner ?: cfg.androidRunner,
            replaceBaseline = replaceBaseline,
            allowStaleSurvivors = allowStaleSurvivors,
            failOnEmpty = failOnEmpty ?: cfg.failOnEmpty ?: false,
            requireReached = requireReached ?: cfg.requireReached ?: false,
            failOnTimeout = failOnTimeout ?: cfg.failOnTimeout ?: false,
            reportOnly = reportOnly,
            afterAbnormalExit = afterAbnormalExit ?: cfg.afterAbnormalExit,
            afterFailedTrial = afterFailedTrial ?: cfg.afterFailedTrial,
            verbose = verbose,
            outputFileForExclude = outputFile,
            progressCallback = if (progress) { msg -> System.err.println("[tmt] ${Sanitize.terminal(msg)}") } else null,
        )

        return ParsedCli(
            options = options,
            format = format,
            outputFile = outputFile,
            showUnreached = showUnreached,
            showNonViable = showNonViable,
        )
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
        if (parsed.format == OutputFormat.JSON || parsed.format == OutputFormat.JSONL) {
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
                exitCode = 1,
                evaluation = "baseline-failed",
                counts = emptyCounts,
                findings = emptyList(),
                baselineApplied = parsed.options.baselineFile?.path,
                baselineFailure = e.info,
                warnings = e.warnings.takeIf { it.isNotEmpty() },
            )
            val rendered = Reporters.format(failureReport, parsed.format)
            writeOutputAtomic(rendered, parsed.outputFile, out)
        }
    }

    private fun writeOutput(content: String, outputFile: File?, out: PrintStream) {
        if (outputFile != null) {
            outputFile.parentFile?.mkdirs()
            outputFile.writeText(content)
        } else {
            out.print(content)
        }
    }

    private fun writeOutputAtomic(content: String, outputFile: File?, out: PrintStream) {
        if (outputFile != null) {
            outputFile.parentFile?.mkdirs()
            val tmp = File(outputFile.parentFile ?: File("."), ".${outputFile.name}.tmp.${ProcessHandle.current().pid()}.${System.nanoTime()}")
            tmp.writeText(content)
            try {
                Files.move(tmp.toPath(), outputFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Throwable) {
                try {
                    Files.move(tmp.toPath(), outputFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                } catch (_: Throwable) {
                    outputFile.writeText(content)
                    tmp.delete()
                }
            }
        } else {
            out.print(content)
            out.flush()
        }
    }

    private val USAGE = """
        targeted-mutation-kotlin $TMT_VERSION — Targeted mutation testing for Kotlin (JVM & Android)

        Usage:
          targeted-mutation-kotlin analyze [options] [paths...]
          targeted-mutation-kotlin list [options] [paths...]
          targeted-mutation-kotlin baseline --out <FILE> [options] [paths...]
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
          --full                   Shorthand for --mutators full (includes Kotlin, Coroutines, Android, Compose rules)
          --conventional           Shorthand for --mutators conventional
          --source-only            Shorthand for --mutators source-only
          --rule <RULE>            Only include candidates matching RULE (repeatable)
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
          --fail-on-empty          Exit 1 if zero mutation candidates match the selected scope
          --require-reached        Exit 1 if candidates exist but zero were reached by tests
          --fail-on-timeout        Treat mutant timeouts as incomplete (exit 3) instead of killed
          --checkpoint <FILE>      Crash-safe JSONL journal for resumable campaigns (re-evaluates incomplete entries)
          --report-only            Render report directly from --checkpoint without running Gradle/tests
          --shard <K/N>            Deterministic CI sharding (0-based shard K of N)
          --audit [N]              Cross-check up to N probe/pruned verdicts against physical source edits
          --verify-survivors       Force replay of observation-pruned survivors
          --verify-witnesses       Generate concrete JUnit assertion suggestions
          --suggest-assertions     Surface observed tests and JUnit assertion suggestions

        Output & Runtime:
          --format <FMT>           text (default), json, jsonl, sarif, markdown (md)
          --out <FILE>             Write output to FILE instead of stdout
          --show-unreached         Include unreached sites in text output
          --show-non-viable        Include non-viable mutants in text output
          --progress               Print live progress updates to stderr
          -j, --jobs <N>           Parallel worker count (default: CPU cores up to 4)
          --no-worker-pool         Disable persistent JUnit worker pool and use Gradle --rerun
          --no-build-cache         Use fresh ephemeral snapshot instead of warm shadow workspace cache
          --timeout <SEC>          Per-mutant test timeout in seconds (default: 120)
          --build-timeout <SEC>    Baseline build+test timeout in seconds (default: 300)
          --kill-grace <SEC>       Grace period after SIGTERM before SIGKILL on timeout (default: 5)
          --after-abnormal-exit <C> Shell command to run after abnormal worker/test exit (timeout/crash)
          --after-failed-trial <C> Shell command to run after any failed mutant trial (killed/timeout/crash)
          --no-config              Ignore project .tmt.toml configuration file
          --infra-retries <N>      Retry baseline runs on transient infrastructure failures (default: 0)
          --verbose                Include full raw output on baseline failure/timeout
          --no-daemon              Pass --no-daemon to Gradle

        Inline Suppressions:
          // tmt:ignore [reason]                     Suppress all findings on this or next line
          // tmt:ignore[rule1,rule2] [reason]        Suppress only specified rule(s)
          // tmt:ignore[rule:mutation@col] [reason]  Narrow to a specific mutation and/or 1-based column
          /* tmt:ignore[rule] */ expr                Suppress only the immediately following subexpression

        Exit Codes:
          0  Complete run with zero unsuppressed gaps (also list, version, --help)
          1  CLI usage error, invalid config/baseline, or failing baseline test suite
          2  Complete run (incomplete == 0) with at least one unsuppressed gap
          3  Incomplete run (incomplete > 0; baseline file is not overwritten)
    """.trimIndent() + "\n"
}
