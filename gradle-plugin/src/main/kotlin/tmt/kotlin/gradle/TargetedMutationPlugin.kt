package tmt.kotlin.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import tmt.kotlin.ast.LineRange
import tmt.kotlin.campaign.BaselineFailureException
import tmt.kotlin.campaign.checkOutputPaths
import tmt.kotlin.campaign.writeReportAtomic
import tmt.kotlin.campaign.CampaignEngine
import tmt.kotlin.campaign.CampaignOptions
import tmt.kotlin.campaign.VerdictClassifier
import tmt.kotlin.model.CampaignReport
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.report.OutputFormat
import tmt.kotlin.report.Reporters
import java.io.File
import javax.inject.Inject

/**
 * Gradle DSL extension (`targetedMutation { ... }`) for configuring targeted-mutation-kotlin.
 */
abstract class TargetedMutationExtension @Inject constructor(objects: ObjectFactory) {
    val profile: Property<String> = objects.property(String::class.java).convention("targeted")
    val format: Property<String> = objects.property(String::class.java).convention("text")
    /** The report must be a regular file. Devices, pipes and directories are rejected before analysis. */
    val outputFile: RegularFileProperty = objects.fileProperty()
    val modulePath: Property<String> = objects.property(String::class.java)
    val androidVariant: Property<String> = objects.property(String::class.java).convention("debug")
    val androidE2E: Property<Boolean> = objects.property(Boolean::class.java).convention(false)
    val devices: ListProperty<String> = objects.listProperty(String::class.java).convention(emptyList())
    val androidClearData: Property<Boolean> = objects.property(Boolean::class.java).convention(false)
    val androidRunner: Property<String> = objects.property(String::class.java)
    val gradleTask: Property<String> = objects.property(String::class.java)
    val testFilter: Property<String> = objects.property(String::class.java)
    val suggestAssertions: Property<Boolean> = objects.property(Boolean::class.java).convention(true)
    val verifyWitnesses: Property<Boolean> = objects.property(Boolean::class.java).convention(false)
    val verifySurvivors: Property<Boolean> = objects.property(Boolean::class.java).convention(false)
    val baselineFile: RegularFileProperty = objects.fileProperty()
    val writeBaselineFile: RegularFileProperty = objects.fileProperty()
    val checkpointFile: RegularFileProperty = objects.fileProperty()
    val since: Property<String> = objects.property(String::class.java)
    val undoChanges: Property<Boolean> = objects.property(Boolean::class.java).convention(false)

    /** Unset by default: the engine then picks a value from the CPU count and lowers it to fit memory. */
    val jobs: Property<Int> = objects.property(Int::class.java)
    val includeGlobs: ListProperty<String> = objects.listProperty(String::class.java).convention(emptyList())
    val excludeGlobs: ListProperty<String> = objects.listProperty(String::class.java).convention(emptyList())
    val checkpointFiles: ListProperty<String> = objects.listProperty(String::class.java).convention(emptyList())
    val checkpointEnv: ListProperty<String> = objects.listProperty(String::class.java).convention(emptyList())
    val excludeRules: SetProperty<String> = objects.setProperty(String::class.java).convention(emptySet())
    val jvmArgs: ListProperty<String> = objects.listProperty(String::class.java).convention(emptyList())
    val useWarmWorkspace: Property<Boolean> = objects.property(Boolean::class.java).convention(true)
    val failOnGaps: Property<Boolean> = objects.property(Boolean::class.java).convention(true)
    val failOnEmpty: Property<Boolean> = objects.property(Boolean::class.java).convention(false)
    val requireReached: Property<Boolean> = objects.property(Boolean::class.java).convention(false)
    val failOnTimeout: Property<Boolean> = objects.property(Boolean::class.java).convention(false)
    val ignoreLikelyEquivalent: Property<Boolean> = objects.property(Boolean::class.java).convention(false)
    val markdownSummary: Property<Boolean> = objects.property(Boolean::class.java).convention(false)
    val replaceBaseline: Property<Boolean> = objects.property(Boolean::class.java).convention(false)
    val showUnreached: Property<Boolean> = objects.property(Boolean::class.java).convention(false)
    val timeoutSeconds: Property<Long> = objects.property(Long::class.java)
    val buildTimeoutSeconds: Property<Long> = objects.property(Long::class.java).convention(300L)
    val afterAbnormalExit: Property<String> = objects.property(String::class.java)
    val afterFailedTrial: Property<String> = objects.property(String::class.java)
    val verbose: Property<Boolean> = objects.property(Boolean::class.java).convention(false)
}

/**
 * Gradle plugin (`id("io.github.t-k.targeted-mutation")`) registering `tmtAnalyze`, `tmtList`,
 * `tmtBaseline`, and `tmtAndroidE2e` verification tasks.
 */
class TargetedMutationPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        val ext = project.extensions.create("targetedMutation", TargetedMutationExtension::class.java)
        val defaultModule = if (project == project.rootProject) null else project.path

        project.tasks.register("tmtList", TmtListTask::class.java) { task ->
            task.group = "verification"
            task.description = "List targeted mutation candidates without building or running tests."
            task.configureFrom(project, ext, defaultModule)
        }

        project.tasks.register("tmtAnalyze", TmtAnalyzeTask::class.java) { task ->
            task.group = "verification"
            task.description = "Run targeted mutation analysis and fail on unsuppressed gaps."
            task.configureFrom(project, ext, defaultModule, forceAndroidE2E = false, baselineOnly = false)
        }

        project.tasks.register("tmtBaseline", TmtAnalyzeTask::class.java) { task ->
            task.group = "verification"
            task.description = "Record current mutation gaps into a baseline JSON file."
            task.configureFrom(project, ext, defaultModule, forceAndroidE2E = false, baselineOnly = true)
        }

        project.tasks.register("tmtAndroidE2e", TmtAnalyzeTask::class.java) { task ->
            task.group = "verification"
            task.description = "Run 1-build Android E2E (Instrumented / Espresso / Compose UI Test) targeted mutation testing."
            task.configureFrom(project, ext, defaultModule, forceAndroidE2E = true, baselineOnly = false)
        }
    }
}

abstract class BaseTmtTask : DefaultTask() {
    @get:Input
    abstract val projectRootPath: Property<String>

    @get:Input
    abstract val profileName: Property<String>

    @get:Input
    @get:Optional
    abstract val modulePath: Property<String>

    @get:Input
    abstract val androidVariant: Property<String>

    @get:Input
    @get:Optional
    abstract val gradleTaskName: Property<String>

    @get:Input
    @get:Optional
    abstract val testFilter: Property<String>

    @get:Input
    abstract val includeGlobs: ListProperty<String>

    @get:Input
    abstract val excludeGlobs: ListProperty<String>

    @get:Input
    abstract val excludeRules: SetProperty<String>

    @get:Input
    @get:Optional
    abstract val sinceRev: Property<String>

    @get:Input
    abstract val undoChanges: Property<Boolean>

    @get:Input
    @get:Optional
    abstract val linesSpec: Property<String>

    protected fun bindCommon(project: Project, ext: TargetedMutationExtension, defaultModule: String?) {
        projectRootPath.set(project.rootDir.absolutePath)
        val propFull = project.findProperty("tmt.full")?.toString()?.toBoolean() == true
        val propProfile = project.findProperty("tmt.profile")?.toString()
        profileName.set(
            when {
                propFull -> project.provider { "full" }
                propProfile != null -> project.provider { propProfile }
                else -> ext.profile
            },
        )
        modulePath.set(ext.modulePath.orElse(project.provider { defaultModule }))
        androidVariant.set(
            project.findProperty("tmt.variant")?.toString()?.let { v -> project.provider { v } } ?: ext.androidVariant,
        )
        gradleTaskName.set(ext.gradleTask)
        testFilter.set(
            project.findProperty("tmt.test")?.toString()?.let { v -> project.provider { v } } ?: ext.testFilter,
        )
        includeGlobs.set(ext.includeGlobs)
        excludeGlobs.set(ext.excludeGlobs)
        excludeRules.set(ext.excludeRules)
        sinceRev.set(
            project.findProperty("tmt.since")?.toString()?.takeIf { it.isNotBlank() }?.let { v -> project.provider { v } }
                ?: ext.since,
        )
        undoChanges.set(
            project.findProperty("tmt.undoChanges")?.toString()?.toBoolean()?.let { v -> project.provider { v } }
                ?: ext.undoChanges,
        )
        project.findProperty("tmt.lines")?.toString()?.takeIf { it.isNotBlank() }?.let { linesSpec.set(it) }
    }

    protected fun parseLinesSpec(spec: String?): Map<String, List<LineRange>> {
        if (spec.isNullOrBlank()) return emptyMap()
        val out = mutableMapOf<String, MutableList<LineRange>>()
        for (part in spec.split(',').map { it.trim() }.filter { it.isNotEmpty() }) {
            val colon = part.lastIndexOf(':')
            if (colon <= 0) {
                out.getOrPut(part.replace('\\', '/')) { mutableListOf() }.add(LineRange(1, Int.MAX_VALUE))
            } else {
                val file = part.substring(0, colon).replace('\\', '/')
                val rangePart = part.substring(colon + 1)
                val dash = rangePart.indexOf('-')
                val range = if (dash < 0) {
                    val l = rangePart.toInt()
                    LineRange(l, l)
                } else {
                    LineRange(rangePart.substring(0, dash).toInt(), rangePart.substring(dash + 1).toInt())
                }
                out.getOrPut(file) { mutableListOf() }.add(range)
            }
        }
        return out
    }
}

abstract class TmtListTask : BaseTmtTask() {
    fun configureFrom(project: Project, ext: TargetedMutationExtension, defaultModule: String?) {
        bindCommon(project, ext, defaultModule)
    }

    @TaskAction
    fun execute() {
        val profile = MutationProfile.parse(profileName.get())
            ?: throw GradleException("Unknown targetedMutation profile: ${profileName.get()}")
        val opts = CampaignOptions(
            rootDir = File(projectRootPath.get()),
            profile = profile,
            modulePath = modulePath.orNull,
            androidVariant = androidVariant.get(),
            gradleTask = gradleTaskName.orNull,
            testFilter = testFilter.orNull,
            lineFilters = parseLinesSpec(linesSpec.orNull),
            includeGlobs = includeGlobs.get(),
            excludeGlobs = excludeGlobs.get(),
            excludeRules = excludeRules.get(),
            sinceRev = sinceRev.orNull,
            undoChanges = undoChanges.get(),
        )
        val (_, candidates) = CampaignEngine().discoverCandidates(opts)
        for (c in candidates) {
            logger.lifecycle("${c.file}:${c.span.startLine}:${c.span.startColumn} ${c.rule} [${c.id}] ${c.expression} -> ${c.mutation}")
        }
        logger.lifecycle("${candidates.size} candidates")
    }
}

abstract class TmtAnalyzeTask : BaseTmtTask() {
    init {
        outputs.upToDateWhen { false }
    }

    @get:Input
    abstract val formatName: Property<String>

    @get:OutputFile
    @get:Optional
    abstract val outputFile: RegularFileProperty

    @get:Input
    abstract val androidE2E: Property<Boolean>

    @get:Input
    abstract val devices: ListProperty<String>

    @get:Input
    abstract val androidClearData: Property<Boolean>

    @get:Input
    @get:Optional
    abstract val androidRunner: Property<String>

    @get:Input
    abstract val suggestAssertions: Property<Boolean>

    @get:Input
    abstract val verifyWitnesses: Property<Boolean>

    @get:Input
    abstract val verifySurvivors: Property<Boolean>

    @get:Input
    @get:Optional
    abstract val baselinePath: Property<String>

    @get:OutputFile
    @get:Optional
    abstract val writeBaselineFile: RegularFileProperty

    @get:OutputFile
    @get:Optional
    abstract val checkpointFile: RegularFileProperty

    @get:Input
    abstract val checkpointFiles: ListProperty<String>

    @get:Input
    abstract val checkpointEnv: ListProperty<String>

    @get:Input
    @get:Optional
    abstract val jobs: Property<Int>

    @get:Input
    abstract val jvmArgs: ListProperty<String>

    @get:Input
    abstract val useWarmWorkspace: Property<Boolean>

    @get:Input
    abstract val failOnGaps: Property<Boolean>

    @get:Input
    abstract val failOnEmpty: Property<Boolean>

    @get:Input
    abstract val requireReached: Property<Boolean>

    @get:Input
    abstract val failOnTimeout: Property<Boolean>

    @get:Input
    abstract val ignoreLikelyEquivalent: Property<Boolean>

    @get:Input
    abstract val markdownSummary: Property<Boolean>

    @get:Input
    abstract val replaceBaseline: Property<Boolean>

    @get:Input
    abstract val showUnreached: Property<Boolean>

    @get:Input
    @get:Optional
    abstract val timeoutSeconds: Property<Long>

    @get:Input
    abstract val buildTimeoutSeconds: Property<Long>

    @get:Input
    @get:Optional
    abstract val afterAbnormalExit: Property<String>

    @get:Input
    @get:Optional
    abstract val afterFailedTrial: Property<String>

    @get:Input
    abstract val verbose: Property<Boolean>

    @get:Input
    abstract val baselineMode: Property<Boolean>

    fun configureFrom(
        project: Project,
        ext: TargetedMutationExtension,
        defaultModule: String?,
        forceAndroidE2E: Boolean,
        baselineOnly: Boolean,
    ) {
        bindCommon(project, ext, defaultModule)
        formatName.set(
            project.findProperty("tmt.format")?.toString()?.let { v -> project.provider { v } } ?: ext.format,
        )
        outputFile.set(ext.outputFile)
        androidE2E.set(if (forceAndroidE2E) project.provider { true } else ext.androidE2E)
        devices.set(ext.devices)
        androidClearData.set(ext.androidClearData)
        androidRunner.set(ext.androidRunner)
        suggestAssertions.set(ext.suggestAssertions)
        verifyWitnesses.set(ext.verifyWitnesses)
        verifySurvivors.set(ext.verifySurvivors)
        if (!baselineOnly) {
            baselinePath.set(ext.baselineFile.map { it.asFile.absolutePath })
            writeBaselineFile.set(ext.writeBaselineFile)
        } else {
            writeBaselineFile.set(
                ext.writeBaselineFile.orElse(ext.baselineFile).orElse(
                    project.layout.projectDirectory.file(".tmt-baseline.json"),
                ),
            )
        }
        checkpointFile.set(ext.checkpointFile)
        checkpointFiles.set(ext.checkpointFiles)
        checkpointEnv.set(ext.checkpointEnv)
        jobs.set(ext.jobs)
        jvmArgs.set(ext.jvmArgs)
        useWarmWorkspace.set(ext.useWarmWorkspace)
        val propFail = project.findProperty("tmt.failOnGaps")?.toString()?.toBoolean()
        failOnGaps.set(
            when {
                baselineOnly -> project.provider { false }
                propFail != null -> project.provider { propFail }
                else -> ext.failOnGaps
            },
        )
        failOnEmpty.set(ext.failOnEmpty)
        requireReached.set(ext.requireReached)
        failOnTimeout.set(ext.failOnTimeout)
        ignoreLikelyEquivalent.set(ext.ignoreLikelyEquivalent)
        markdownSummary.set(ext.markdownSummary)
        replaceBaseline.set(ext.replaceBaseline)
        showUnreached.set(ext.showUnreached)
        timeoutSeconds.set(ext.timeoutSeconds)
        buildTimeoutSeconds.set(ext.buildTimeoutSeconds)
        afterAbnormalExit.set(ext.afterAbnormalExit)
        afterFailedTrial.set(ext.afterFailedTrial)
        verbose.set(ext.verbose)
        baselineMode.set(baselineOnly)
    }

    internal fun campaignOptions(profile: MutationProfile): CampaignOptions {
        val options = CampaignOptions(
            rootDir = File(projectRootPath.get()),
            profile = profile,
            modulePath = modulePath.orNull,
            androidVariant = androidVariant.get(),
            gradleTask = gradleTaskName.orNull,
            testFilter = testFilter.orNull,
            lineFilters = parseLinesSpec(linesSpec.orNull),
            includeGlobs = includeGlobs.get(),
            excludeGlobs = excludeGlobs.get(),
            checkpointFiles = checkpointFiles.get(),
            checkpointEnv = checkpointEnv.get(),
            excludeRules = excludeRules.get(),
            jvmArgs = jvmArgs.get(),
            sinceRev = sinceRev.orNull,
            undoChanges = undoChanges.get(),
            baselineFile = baselinePath.orNull?.let { File(it) }?.takeIf { it.isFile },
            writeBaselineFile = writeBaselineFile.orNull?.asFile,
            checkpointFile = checkpointFile.orNull?.asFile,
            verifySurvivors = verifySurvivors.get(),
            verifyWitnesses = verifyWitnesses.get(),
            suggestAssertions = suggestAssertions.get(),
            timeoutSeconds = timeoutSeconds.getOrElse(120L),
            timeoutExplicit = timeoutSeconds.isPresent,
            buildTimeoutSeconds = buildTimeoutSeconds.get(),
            useWarmWorkspace = useWarmWorkspace.get(),
            androidE2E = androidE2E.get(),
            androidDevices = devices.get(),
            androidClearData = androidClearData.get(),
            androidRunner = androidRunner.orNull,
            replaceBaseline = replaceBaseline.get(),
            failOnGaps = failOnGaps.get(),
            failOnEmpty = failOnEmpty.get(),
            requireReached = requireReached.get(),
            failOnTimeout = failOnTimeout.get(),
            ignoreLikelyEquivalent = ignoreLikelyEquivalent.get(),
            afterAbnormalExit = afterAbnormalExit.orNull?.takeIf { it.isNotBlank() },
            afterFailedTrial = afterFailedTrial.orNull?.takeIf { it.isNotBlank() },
            verbose = verbose.get(),
            outputFileForExclude = outputFile.orNull?.asFile,
            progressCallback = { msg -> logger.lifecycle("[tmt] $msg") },
        )
        // Only a value from the build script counts as the user's choice and overrides the memory limit.
        return if (jobs.isPresent) options.copy(jobs = jobs.get(), jobsExplicit = true) else options
    }

    @TaskAction
    fun execute() {
        val profile = MutationProfile.parse(profileName.get())
            ?: throw GradleException("Unknown targetedMutation profile: ${profileName.get()}")
        val parsedFormat = OutputFormat.parse(formatName.get())
            ?: throw GradleException("Unknown targetedMutation format: ${formatName.get()}")
        val format = if (markdownSummary.get() && parsedFormat == OutputFormat.TEXT) OutputFormat.MARKDOWN else parsedFormat
        val opts = campaignOptions(profile)

        val outFile = outputFile.orNull?.asFile
        try {
            checkOutputPaths(
                reports = outFile?.let { mapOf("outputFile" to it) }.orEmpty(),
                checkpoint = opts.checkpointFile,
                baseline = baselinePath.orNull?.let(::File),
                writeBaseline = opts.writeBaselineFile,
            )
        } catch (e: IllegalArgumentException) {
            throw GradleException(e.message ?: "Invalid targetedMutation output paths", e)
        }
        val report = try {
            CampaignEngine().run(opts)
        } catch (e: BaselineFailureException) {
            logger.error("Error: ${e.info.message}")
            for (w in e.warnings) {
                logger.warn("Warning: $w")
            }
            if (verbose.get() && e.verboseOutput.isNotBlank()) {
                logger.error("--- verbose baseline output ---\n${e.verboseOutput}")
            }
            if (format == OutputFormat.JSON ||
                format == OutputFormat.JSONL ||
                format == OutputFormat.MARKDOWN ||
                format == OutputFormat.SARIF
            ) {
                val emptyCounts = VerdictClassifier.buildCounts(
                    sites = 0, findings = emptyList(), mutationReplays = 0, sourceRuns = 0, avoided = 0, auditRuns = 0, resumed = 0,
                )
                val failureReport = CampaignReport(
                    profile = profile,
                    capabilities = CampaignEngine.buildCapabilities(e.projectKind, opts),
                    exitCode = 1,
                    evaluation = "baseline-failed",
                    counts = emptyCounts,
                    findings = emptyList(),
                    baselineApplied = opts.baselineFile?.path,
                    baselineFailure = e.info,
                    warnings = e.warnings.takeIf { it.isNotEmpty() },
                )
                val rendered = Reporters.format(failureReport, format)
                if (outFile != null) {
                    writeReportAtomic(outFile, rendered)
                    logger.lifecycle("Wrote baseline-failed report to ${outFile.absolutePath}")
                } else {
                    logger.lifecycle(rendered)
                }
            }
            throw GradleException(e.info.message, e)
        }
        val rendered = Reporters.format(
            report,
            format,
            showUnreached = showUnreached.get(),
            compactMarkdown = markdownSummary.get(),
        )
        if (outFile != null) {
            writeReportAtomic(outFile, rendered)
            logger.lifecycle("Wrote targeted-mutation report to ${outFile.absolutePath}")
        } else {
            logger.lifecycle(rendered)
        }

        if (report.counts.incomplete > 0) {
            throw GradleException("targeted-mutation-kotlin finished with ${report.counts.incomplete} incomplete verdict(s).")
        }
        if (failOnGaps.get() && report.exitCode == 2) {
            throw GradleException(
                "targeted-mutation-kotlin found ${report.counts.survivorBreakdown.reported} unsuppressed gap(s). " +
                    "Add tests, suppress intentionally with // tmt:ignore, or run `./gradlew tmtBaseline`.",
            )
        }
    }
}
