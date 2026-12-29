package tmt.kotlin.campaign

import org.jetbrains.kotlin.psi.KtAnnotationEntry
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.lexer.KtTokens
import tmt.kotlin.ast.AutoSuppressedCandidate
import tmt.kotlin.ast.InstrumentedSource
import tmt.kotlin.ast.KotlinPsiParser
import tmt.kotlin.ast.LineRange
import tmt.kotlin.ast.MutationCatalog
import tmt.kotlin.ast.ProbeInstrumenter
import tmt.kotlin.model.BaselineFailureInfo
import tmt.kotlin.model.CURRENT_TMT_VERSION
import tmt.kotlin.model.CampaignReport
import tmt.kotlin.model.PhaseTimingsMs
import tmt.kotlin.model.WorkerPoolStats
import tmt.kotlin.model.ComparisonAnalysis
import tmt.kotlin.model.ComparisonInfo
import tmt.kotlin.model.ComparisonOp
import tmt.kotlin.model.DomainConstraint
import tmt.kotlin.model.EvidenceTag
import tmt.kotlin.model.Finding
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.MutationCandidate
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.model.ProbeKind
import tmt.kotlin.model.ReportCapabilities
import tmt.kotlin.model.ReportCounts
import tmt.kotlin.model.SiteObservation
import tmt.kotlin.model.SurvivorBreakdown
import tmt.kotlin.model.ThresholdInterval
import tmt.kotlin.model.WorkerDiagnostic
import tmt.kotlin.runner.DiscoveredProject
import tmt.kotlin.runner.GradleTestRunner
import tmt.kotlin.runner.PersistentWorkerPool
import tmt.kotlin.runner.ProcessRunner
import tmt.kotlin.runner.ProjectDiscovery
import tmt.kotlin.runner.ProjectKind
import tmt.kotlin.runner.ReplayTelemetry
import tmt.kotlin.runner.SIGKILL_EXIT_CODE
import tmt.kotlin.runner.TaskWorkerMeta
import tmt.kotlin.runner.TestMetaExport
import tmt.kotlin.runner.TestRunOutcome
import tmt.kotlin.runner.WorkerReplayResult
import tmt.kotlin.runner.WorkspaceSnapshot
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class BaselineFailureException(
    val info: BaselineFailureInfo,
    val verboseOutput: String = "",
    val warnings: List<String> = emptyList(),
    val projectKind: ProjectKind? = null,
) : IllegalStateException(info.message) {
    fun withProjectKind(kind: ProjectKind): BaselineFailureException =
        if (projectKind != null) this else BaselineFailureException(info, verboseOutput, warnings, kind)
}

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

/** Upper limit of `--timeout` and `--build-timeout` (one year): sums of both in nanoseconds stay far below `Long.MAX_VALUE`. */
internal const val MAX_TIMEOUT_SECONDS: Long = 31_536_000L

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
    val requireEachIncludeMatch: Boolean = false,
    val excludeGlobs: List<String> = emptyList(),
    val copyExcludes: List<String> = emptyList(),
    val checkpointFiles: List<String> = emptyList(),
    val checkpointEnv: List<String> = emptyList(),
    val includeRules: Set<String> = emptySet(),
    val excludeRules: Set<String> = emptySet(),
    val jvmArgs: List<String> = emptyList(),
    val candidateIdFilter: String? = null,
    val replaySurvivorsFile: File? = null,
    val sinceRev: String? = null,
    val undoChanges: Boolean = false,
    @Deprecated("Currently a no-op")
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
    val timeoutExplicit: Boolean = false,
    val buildTimeoutSeconds: Long = 300L,
    val killGraceSeconds: Long = 5L,
    val infraRetries: Int = 0,
    val noDaemon: Boolean = false,
    val jobs: Int = JobsPolicy.cpuDefaultJobs(),
    /**
     * True when the user chose [jobs] (`-j`, `jobs` in `.tmt.toml`, or the Gradle extension). An explicit value is honored in every phase and
     * only warned about when it exceeds the memory-based recommendation; a default is lowered to fit memory.
     */
    val jobsExplicit: Boolean = false,
    val usePersistentWorkers: Boolean = true,
    val useWarmWorkspace: Boolean = true,
    val androidE2E: Boolean = false,
    val androidDevices: List<String> = emptyList(),
    val androidClearData: Boolean = false,
    val androidRunner: String? = null,
    val replaceBaseline: Boolean = false,
    val allowStaleSurvivors: Boolean = false,
    val failOnGaps: Boolean = true,
    val failOnEmpty: Boolean = false,
    val requireReached: Boolean = false,
    val failOnTimeout: Boolean = false,
    val ignoreLikelyEquivalent: Boolean = false,
    val reportOnly: Boolean = false,
    val afterAbnormalExit: String? = null,
    val afterFailedTrial: String? = null,
    val verbose: Boolean = false,
    val quiet: Boolean = false,
    val outputFileForExclude: File? = null,
    val partialCollector: PartialReportCollector? = null,
    val progressCallback: ((String) -> Unit)? = null,
    val statusCallback: ((String) -> Unit)? = null,
    val additionalOutputFiles: List<File> = emptyList(),
) {
    fun isScopedRun(): Boolean =
        !testFilter.isNullOrBlank() ||
            explicitPaths.isNotEmpty() ||
            lineFilters.isNotEmpty() ||
            includeGlobs.isNotEmpty() ||
            excludeGlobs.isNotEmpty() ||
            includeRules.isNotEmpty() ||
            excludeRules.isNotEmpty() ||
            candidateIdFilter != null ||
            replaySurvivorsFile != null ||
            sinceRev != null ||
            shard != null
}

internal data class HostMemory(val totalBytes: Long, val availableBytes: Long?)

/** Effective parallelism per phase plus the reasons shown to the user when memory affected it. */
internal data class JobsPlan(
    val workerJobs: Int,
    val sourceReplayJobs: Int,
    val workerNotice: String? = null,
    val sourceReplayNotice: String? = null,
)

/**
 * Chooses parallelism from CPU count and memory. Each parallel source replay keeps its own Gradle daemon (~1.2 GB)
 * next to the shared Kotlin daemon (~1.4 GB), whereas a probe replay only adds short-lived test JVMs.
 */
internal object JobsPolicy {
    private const val MAX_DEFAULT_JOBS = 8
    private const val GIB = 1024.0 * 1024.0 * 1024.0
    private const val OVERRIDE_HINT = "pass -j/--jobs or set targetedMutation { jobs.set(...) } to override"

    /** cgroup v1 reports "no limit" as a page-aligned value close to `Long.MAX_VALUE`. */
    private const val CGROUP_UNLIMITED_BYTES = 1L shl 60

    fun cpuDefaultJobs(cpuCount: Int = Runtime.getRuntime().availableProcessors()): Int =
        cpuCount.coerceIn(1, MAX_DEFAULT_JOBS)

    /** A non-positive [totalMemoryBytes] or null [availableMemoryBytes] means unknown and does not limit the result. */
    fun computeMemoryAwareJobs(
        cpuCount: Int,
        totalMemoryBytes: Long,
        availableMemoryBytes: Long?,
        isSourceReplay: Boolean,
    ): Int {
        val usableBytes = listOfNotNull(totalMemoryBytes.takeIf { it > 0L }, availableMemoryBytes?.takeIf { it >= 0L })
            .minOrNull() ?: return cpuDefaultJobs(cpuCount)
        val usableGib = usableBytes / GIB
        val memoryLimit = if (isSourceReplay) {
            when {
                usableGib <= 4.5 -> 1
                usableGib <= 8.5 -> 2
                usableGib < 12.0 -> 3
                usableGib < 16.0 -> 4
                else -> MAX_DEFAULT_JOBS
            }
        } else {
            when {
                usableGib <= 2.5 -> 1
                usableGib <= 4.5 -> 2
                usableGib <= 6.0 -> 3
                usableGib < 16.0 -> 4
                else -> MAX_DEFAULT_JOBS
            }
        }
        return minOf(cpuDefaultJobs(cpuCount), memoryLimit)
    }

    private fun daemonHeapLimit(rootDir: File?, memory: HostMemory): Int {
        val file = rootDir?.resolve("gradle.properties")?.takeIf { it.isFile } ?: return MAX_DEFAULT_JOBS
        val args = runCatching {
            val props = java.util.Properties()
            file.inputStream().use { props.load(it) }
            props.getProperty("org.gradle.jvmargs")
        }.getOrNull() ?: return MAX_DEFAULT_JOBS
        val match = Regex("""(?:^|\s)-Xmx(\d+)([kKmMgGtT]?)(?=\s|$)""").findAll(args).lastOrNull() ?: return MAX_DEFAULT_JOBS
        val size = match.groupValues[1].toDoubleOrNull() ?: return MAX_DEFAULT_JOBS
        val multiplier = when (match.groupValues[2].lowercase()) {
            "k" -> 1024.0
            "m" -> 1024.0 * 1024.0
            "g" -> GIB
            "t" -> GIB * 1024.0
            else -> 1.0
        }
        val bytes = size * multiplier
        if (!bytes.isFinite() || bytes <= 0.0) return MAX_DEFAULT_JOBS
        val usable = listOfNotNull(memory.totalBytes.takeIf { it > 0 }, memory.availableBytes?.takeIf { it >= 0 })
            .minOrNull() ?: return MAX_DEFAULT_JOBS
        val limit = usable / bytes
        if (!limit.isFinite() || limit >= MAX_DEFAULT_JOBS) return MAX_DEFAULT_JOBS
        return limit.toInt().coerceAtLeast(1)
    }

    fun plan(requestedJobs: Int, isExplicit: Boolean, memory: HostMemory, rootDir: File? = null): JobsPlan {
        val requested = maxOf(1, requestedJobs)
        fun memoryLimit(isSourceReplay: Boolean) = computeMemoryAwareJobs(
            // `requested` already reflects the CPU count; only the memory limit matters here.
            cpuCount = MAX_DEFAULT_JOBS,
            totalMemoryBytes = memory.totalBytes,
            availableMemoryBytes = memory.availableBytes,
            isSourceReplay = isSourceReplay,
        )
        val sourceLimit = minOf(memoryLimit(isSourceReplay = true), daemonHeapLimit(rootDir, memory))
        val memoryText = describe(memory)
        if (isExplicit) {
            // The policy never recommends more than MAX_DEFAULT_JOBS, so reaching it means memory is not a constraint.
            val exceeds = sourceLimit < MAX_DEFAULT_JOBS && requested > sourceLimit
            return JobsPlan(
                workerJobs = requested,
                sourceReplayJobs = requested,
                sourceReplayNotice = if (exceeds) {
                    "Source replay uses the requested $requested parallel job(s), but $memoryText suggests at most $sourceLimit; " +
                        "lower -j/--jobs or targetedMutation { jobs.set(...) } if replays stall or time out."
                } else null,
            )
        }
        val workerJobs = minOf(requested, memoryLimit(isSourceReplay = false))
        val sourceJobs = minOf(requested, sourceLimit)
        return JobsPlan(
            workerJobs = workerJobs,
            sourceReplayJobs = sourceJobs,
            workerNotice = if (workerJobs < requested) {
                "Limited default parallelism from $requested to $workerJobs job(s) to fit $memoryText; $OVERRIDE_HINT."
            } else null,
            sourceReplayNotice = if (sourceJobs < requested) {
                "Limited source replay from $requested to $sourceJobs parallel job(s) to fit $memoryText " +
                    "(each job keeps a Gradle daemon of about 1.2 GB); $OVERRIDE_HINT."
            } else null,
        )
    }

    private fun describe(memory: HostMemory): String {
        fun gib(bytes: Long) = "%.1f GiB".format(java.util.Locale.US, bytes / GIB)
        val total = "${gib(memory.totalBytes)} total memory"
        return memory.availableBytes?.let { "${gib(it)} available of $total" } ?: total
    }

    /**
     * Reads host memory. The JVM value respects container limits while `/proc/meminfo` does not, so the smaller total
     * wins. Free memory outside Linux excludes reclaimable caches and would be misleadingly low, so it stays unknown.
     * `MemAvailable` describes the whole host, so the free part of the enclosing cgroups limits it further.
     */
    fun probeHostMemory(
        memInfoFile: File = File("/proc/meminfo"),
        cgroupRoot: File = File("/sys/fs/cgroup"),
        selfCgroupFile: File = File("/proc/self/cgroup"),
    ): HostMemory {
        val jvmTotal = runCatching {
            (java.lang.management.ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean)
                ?.totalMemorySize
        }.getOrNull() ?: 0L
        val memInfo = runCatching { parseMemInfo(memInfoFile.readText()) }.getOrNull()
        val cgroup = memInfo?.let { probeCgroupMemory(cgroupRoot, selfCgroupFile) }
        val total = listOfNotNull(jvmTotal, memInfo?.totalBytes, cgroup?.totalBytes).filter { it > 0L }.minOrNull() ?: 0L
        val available = listOfNotNull(memInfo?.availableBytes, cgroup?.availableBytes).minOrNull()
            ?.let { if (total > 0L) minOf(it, total) else it }
        return HostMemory(totalBytes = total, availableBytes = available)
    }

    /**
     * The smallest limit and the smallest free amount among the cgroups that contain this process, or null when none
     * is limited. A container sees its own cgroup as the root; a systemd scope is a directory further down.
     */
    internal fun probeCgroupMemory(cgroupRoot: File, selfCgroupFile: File): HostMemory? {
        // `0::/path` is the v2 hierarchy, `9:memory:/path` the v1 memory controller.
        val selfPaths = runCatching { selfCgroupFile.readLines() }.getOrDefault(emptyList())
            .map { it.split(':', limit = 3) }
            .filter { it.size == 3 }
        val v2 = selfPaths.firstOrNull { it[0] == "0" && it[1].isEmpty() }?.get(2)
        val v1 = selfPaths.firstOrNull { "memory" in it[1].split(',') }?.get(2)
        val limited = cgroupDirs(cgroupRoot, v2).mapNotNull { dir ->
            readCgroup(dir, usageFile = "memory.current", limitFile = "memory.max", reclaimableKey = "inactive_file")
        } + cgroupDirs(File(cgroupRoot, "memory"), v1).mapNotNull { dir ->
            readCgroup(dir, usageFile = "memory.usage_in_bytes", limitFile = "memory.limit_in_bytes", reclaimableKey = "total_inactive_file")
        }
        if (limited.isEmpty()) return null
        return HostMemory(
            totalBytes = limited.minOf { it.totalBytes },
            availableBytes = limited.mapNotNull { it.availableBytes }.minOrNull(),
        )
    }

    /** [root] and every directory below it on the way to [selfPath]. */
    private fun cgroupDirs(root: File, selfPath: String?): List<File> {
        val rootPath = root.toPath().toAbsolutePath().normalize()
        val leaf = rootPath.resolve(selfPath.orEmpty().trimStart('/')).normalize()
        // Without a cgroup namespace a container may see a path from the host, for example `/../other`.
        if (!leaf.startsWith(rootPath)) return listOf(root)
        return generateSequence(leaf) { it.parent }.takeWhile { it.startsWith(rootPath) }.map { it.toFile() }.toList()
    }

    private fun readCgroup(dir: File, usageFile: String, limitFile: String, reclaimableKey: String): HostMemory? {
        fun read(name: String): String? = runCatching { File(dir, name).readText().trim() }.getOrNull()
        val limit = read(limitFile)?.toLongOrNull()?.takeIf { it in 1L until CGROUP_UNLIMITED_BYTES } ?: return null
        val usage = read(usageFile)?.toLongOrNull()
        // The page cache counts as usage but is reclaimed on demand, as in `MemAvailable`.
        val reclaimable = read("memory.stat")?.lineSequence()
            ?.firstOrNull { it.startsWith("$reclaimableKey ") }
            ?.substringAfter(' ')?.trim()?.toLongOrNull() ?: 0L
        val free = usage?.let { (limit - (it - reclaimable).coerceAtLeast(0L)).coerceIn(0L, limit) }
        return HostMemory(totalBytes = limit, availableBytes = free)
    }

    internal fun parseMemInfo(text: String): HostMemory {
        fun bytesOf(key: String): Long? =
            Regex("""(?m)^$key:\s+(\d+)\s+kB""").find(text)?.groupValues?.get(1)?.toLongOrNull()?.times(1024L)
        return HostMemory(totalBytes = bytesOf("MemTotal") ?: 0L, availableBytes = bytesOf("MemAvailable"))
    }
}

/**
 * Thread-safe collector of in-flight campaign progress so a JVM shutdown hook (SIGINT/SIGTERM)
 * can emit a valid partial report (marking remaining candidates `NOT_EVALUATED`) instead of
 * leaving a 0-byte JSON/output file.
 */
class PartialReportCollector(
    private val profile: MutationProfile,
    private val baselineApplied: String? = null,
    private var capabilities: ReportCapabilities? = null,
) {
    private val lock = Any()
    private var candidates: List<MutationCandidate> = emptyList()
    private val completedById = LinkedHashMap<String, Finding>()
    private val collectedWarnings = LinkedHashSet<String>()
    private var mutationReplaysCount = 0
    private var sourceRunsCount = 0
    private var avoidedCount = 0
    internal val metrics = CampaignEngine.CampaignMetrics()
    private var auditRunsCount = 0
    private var auditMatchedCount = 0
    private var resumedCount = 0
    private var skippedPriorReportCount = 0
    @Volatile
    var finishedNormally: Boolean = false

    fun setCapabilities(caps: ReportCapabilities) {
        synchronized(lock) {
            capabilities = caps
        }
    }

    fun recordWarning(warning: String) {
        synchronized(lock) {
            collectedWarnings.add(warning)
        }
    }

    fun setCandidates(list: List<MutationCandidate>, skippedPriorReport: Int = 0) {
        synchronized(lock) {
            candidates = list
            skippedPriorReportCount = skippedPriorReport
        }
    }

    fun record(finding: Finding) {
        synchronized(lock) {
            completedById[finding.id] = finding
        }
    }

    fun recordReplay() = synchronized(lock) { mutationReplaysCount++ }
    fun recordSourceRun() = synchronized(lock) { sourceRunsCount++ }
    fun recordAvoided() = synchronized(lock) { avoidedCount++ }
    fun recordAudit() = synchronized(lock) { auditRunsCount++ }
    fun recordAuditMatch() = synchronized(lock) { auditMatchedCount++ }
    fun recordResumed() = synchronized(lock) { resumedCount++ }

    fun hasCandidates(): Boolean = synchronized(lock) { candidates.isNotEmpty() }

    fun buildPartialReport(reason: String = "Interrupted before evaluation completed"): CampaignReport {
        synchronized(lock) {
            val all = mutableListOf<Finding>()
            for (cand in candidates) {
                val done = completedById[cand.id]
                if (done != null) {
                    all.add(done)
                } else {
                    all.add(
                        Finding(
                            id = cand.id,
                            status = FindingStatus.NOT_EVALUATED,
                            evidence = EvidenceTag.STATIC,
                            file = cand.file,
                            line = cand.span.startLine,
                            column = cand.span.startColumn,
                            endLine = cand.span.endLine,
                            endColumn = cand.span.endColumn,
                            rule = cand.rule,
                            expression = cand.expression,
                            mutation = cand.mutation,
                            detail = reason,
                        ),
                    )
                }
            }
            val sorted = all.sortedWith(
                compareBy({ it.file }, { it.line }, { it.column }, { it.rule }, { it.mutation }, { it.id }),
            )
            val distinctSites = candidates.map { "${it.file}:${it.span.startOffset}:${it.span.endOffset}" }.toSet().size
            val counts = VerdictClassifier.buildCounts(
                sites = distinctSites,
                findings = sorted,
                mutationReplays = mutationReplaysCount,
                sourceRuns = sourceRunsCount,
                avoided = avoidedCount,
                auditRuns = auditRunsCount,
                auditMatched = auditMatchedCount,
                resumed = resumedCount,
                skippedPriorReport = skippedPriorReportCount,
            )
            val warningMsg = if (candidates.isEmpty()) {
                "Partial report generated on interruption before candidate discovery completed."
            } else {
                "Partial report generated on interruption (${sorted.count { it.status == FindingStatus.NOT_EVALUATED }} unevaluated)."
            }
            val allWarnings = buildList {
                addAll(collectedWarnings)
                add(warningMsg)
            }
            return metrics.finish(CampaignReport(
                profile = profile,
                capabilities = capabilities,
                exitCode = 3,
                counts = counts,
                findings = sorted,
                baselineApplied = baselineApplied,
                interrupted = true,
                warnings = allWarnings,
            ))
        }
    }
}

/**
 * Pure verdict classification logic modeled in `verification/pict/campaign-verdict.pict`
 * and `verification/tla/Campaign.tla`.
 */
object VerdictClassifier {
    fun applySuppression(
        status: FindingStatus,
        inlineSuppression: String?,
        inBaseline: Boolean,
    ): String? {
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
        sourceFallbackReasons: Map<String, Int> = emptyMap(),
        skippedPriorReport: Int = 0,
        auditMatched: Int = 0,
    ): ReportCounts {
        var killed = 0
        var timedOut = 0
        var killGraceExited = 0
        var forcedKills = 0
        var reported = 0
        var suppressed = 0
        var likelyEquivalent = 0
        var unreached = 0
        var nonViable = 0
        var incomplete = 0

        for (f in findings) {
            if (f.timedOut) {
                timedOut++
                if (f.forcedKill) {
                    forcedKills++
                } else if (!f.deterministicTimeout) {
                    killGraceExited++
                }
            } else if (f.forcedKill) {
                forcedKills++
            }
            when {
                f.status == FindingStatus.KILLED -> killed++
                f.status.isGap -> {
                    if (f.suppression != null) {
                        suppressed++
                    } else {
                        reported++
                        if (f.likelyEquivalentReason != null && f.status != FindingStatus.WEAKENED_TEST) {
                            likelyEquivalent++
                        }
                    }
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
            survivorBreakdown = SurvivorBreakdown(
                reported = reported,
                suppressed = suppressed,
                likelyEquivalent = likelyEquivalent,
            ),
            unreached = unreached,
            nonViable = nonViable,
            incomplete = incomplete,
            timedOut = timedOut,
            killGraceExited = killGraceExited,
            forcedKills = forcedKills,
            mutationReplays = mutationReplays,
            sourceRuns = sourceRuns,
            avoided = avoided,
            auditRuns = auditRuns,
            auditMatched = auditMatched,
            resumed = resumed,
            skippedPriorReport = skippedPriorReport,
            sourceFallbackReasons = sourceFallbackReasons.takeIf { it.isNotEmpty() },
        ).also { it.verifyIdentities() }
    }
}

internal fun sourceBuckets(candidates: List<MutationCandidate>, slots: Int): List<List<MutationCandidate>> {
    val groups = candidates.groupBy { it.file }.values.sortedByDescending { it.size }
    val chunks = if (groups.size >= slots) groups else {
        val parts = groups.toMutableList()
        while (parts.size < slots) {
            val largest = parts.maxByOrNull { it.size } ?: break
            if (largest.size < 2) break
            parts.remove(largest)
            val split = (largest.size + 1) / 2
            parts.add(largest.take(split))
            parts.add(largest.drop(split))
        }
        parts.sortedByDescending { it.size }
    }
    val buckets = List(minOf(slots, chunks.size)) { mutableListOf<MutationCandidate>() }
    for (group in chunks) buckets.minBy { it.size }.addAll(group)
    return buckets
}

/** Claim a file (or a pre-split chunk) atomically, then replay it on one snapshot without holding the lock. */
internal class SourceWorkQueue(buckets: List<List<MutationCandidate>>) {
    private val queues = buckets.map { bucket -> ArrayDeque(bucket.groupBy { it.file }.values) }

    @Synchronized
    fun take(worker: Int): List<MutationCandidate>? {
        queues[worker].removeFirstOrNull()?.let { return it }
        for (offset in 1 until queues.size) {
            queues[(worker + offset) % queues.size].removeLastOrNull()?.let { return it }
        }
        return null
    }
}

internal fun WorkerReplayResult.canShareShadow(status: FindingStatus, bit: Int): Boolean =
    !timedOut && !workerBroken && error == null && activated && bit in 0..62 &&
        (status == FindingStatus.KILLED || status == FindingStatus.ASSERTION_GAP || status == FindingStatus.INPUT_GAP) &&
        shadowDivergedMask and (1L shl bit) == 0L

// Comparison specs do not carry purity information. Restrict reads to parameters and
// non-delegated locals, avoiding getters, calls, increments and throwing arithmetic.
private fun plainIntegerRead(file: KtFile, offset: Int, name: String): Boolean {
    var node = file.findElementAt(offset)
    while (node != null) {
        when (node) {
            is KtBlockExpression -> {
                val local = node.statements.filterIsInstance<KtProperty>().lastOrNull {
                    it.name == name && it.textRange.endOffset <= offset
                }
                if (local != null) return !local.hasDelegate() && local.getter == null &&
                    local.typeReference?.text.let { it == null || it == "Int" || it == "Long" }
            }
            is KtNamedFunction -> return node.valueParameters.any {
                it.name == name && it.typeReference?.text in setOf("Int", "Long", "kotlin.Int", "kotlin.Long")
            }
            is KtClassOrObject -> return false
        }
        node = node.parent
    }
    return false
}

private fun shadowGroups(
    representatives: List<MutationCandidate>,
    pending: List<Int>,
    observations: Map<Int, SiteObservation>,
    parsedFile: (String) -> KtFile?,
): MutableMap<Int, List<Int>> {
    val siblings = mutableMapOf<Int, List<Int>>()
    for ((site, indices) in pending.groupBy { representatives[it].probeSpec!!.siteId }) {
        val obs = observations.getValue(site)
        if (indices.size < 2 || obs.observedNaN ||
            (obs.minNonNegativeDiff == null && obs.maxNegativeDiff == null)) continue
        val candidate = representatives[indices.first()]
        val spec = candidate.probeSpec!!
        if (spec.kind != ProbeKind.INT_CONST_COMPARISON && spec.kind != ProbeKind.INT_VAR_COMPARISON) continue
        val file = parsedFile(candidate.file) ?: continue
        val offset = candidate.span.startOffset
        if (!plainIntegerRead(file, offset, spec.lhsExpr) ||
            (spec.rhsLongLiteral == null && !plainIntegerRead(file, offset, spec.rhsExpr))) continue
        val eligible = indices.filter {
            val other = representatives[it].probeSpec!!
            other.kind == spec.kind && (other.mutantCode.startsWith("op:") ||
                other.mutantCode.startsWith("thresh:") || other.mutantCode.startsWith("margin:"))
        }
        for (batch in eligible.chunked(64)) {
            if (batch.size > 1) siblings[batch.first()] = batch.drop(1)
        }
    }
    return siblings
}

private fun functionEntry(file: KtFile, candidate: MutationCandidate): ProbeInstrumenter.Gate? {
    val span = candidate.span
    var node = file.findElementAt(span.startOffset)
    while (node != null) {
        when (node) {
            is KtAnnotationEntry, is KtParameter, is KtProperty, is KtClassOrObject -> return null
            is KtNamedFunction -> {
                if (node.name == null || node.hasModifier(KtTokens.INLINE_KEYWORD) || node.hasModifier(KtTokens.CONST_KEYWORD)) return null
                if (!node.hasBlockBody()) {
                    if (node.equalsToken == null || node.typeReference == null || node.hasModifier(KtTokens.TAILREC_KEYWORD)) return null
                    val range = node.bodyExpression?.textRange ?: return null
                    if (span.startOffset < range.startOffset || span.endOffset > range.endOffset) return null
                    return ProbeInstrumenter.Gate(range.startOffset, range.endOffset)
                }
                val body = node.bodyBlockExpression ?: return null
                val first = body.statements.firstOrNull()
                val call = (first as? org.jetbrains.kotlin.psi.KtDotQualifiedExpression)?.selectorExpression ?: first
                if ((call as? org.jetbrains.kotlin.psi.KtCallExpression)?.calleeExpression?.text == "contract") return null
                val entry = body.lBrace?.textRange?.endOffset ?: return null
                val end = body.rBrace?.textRange?.startOffset ?: return null
                return ProbeInstrumenter.Gate(entry).takeIf { span.startOffset >= entry && span.endOffset <= end }
            }
        }
        node = node.parent
    }
    return null
}

/**
 * Orchestrates discovery, isolated snapshot instrumentation, baseline observation,
 * observation-based pruning, 1-build shared probe replay, isolated source replay,
 * checkpointing, auditing, and baseline storage.
 */
data class CandidateDiscoverySummary(
    val project: DiscoveredProject,
    val candidates: List<MutationCandidate>,
    val autoSuppressed: List<AutoSuppressedCandidate> = emptyList(),
    val skippedPriorReport: Int = 0,
)

class CampaignEngine internal constructor(
    private val loadCheckpoint: (CheckpointJournal) -> CheckpointLoadResult = { it.loadCompletedWithDiagnostics() },
    private val adbExecutable: () -> String = { tmt.kotlin.runner.AndroidE2ERunner.detectAdbExecutable() },
    private val hostMemoryProvider: () -> HostMemory,
) {
    constructor() : this(hostMemoryProvider = { JobsPolicy.probeHostMemory() })

    private class BaselineMatcher(
        private val index: BaselineIndex,
        private val warnings: CopyOnWriteArrayList<String>,
        private val partialCollector: PartialReportCollector? = null,
    ) {
        private val warnedIds = ConcurrentHashMap.newKeySet<String>()
        private val migrated = ConcurrentHashMap<String, String>()

        fun matches(cand: MutationCandidate, comparison: ComparisonInfo? = null): Boolean {
            if (index.isEmpty()) return false
            val res = index.checkMatch(
                id = cand.id,
                file = cand.file,
                rule = cand.rule,
                expression = cand.expression,
                mutation = cand.mutation,
                replacement = cand.replacementText,
                comparison = comparison ?: cand.comparison,
                legacyId = cand.legacyId,
            )
            if (res.matched && res.migratedFromId != null) {
                migrated[cand.id] = res.migratedFromId
            }
            if (!res.matched && res.mismatchReason != null && warnedIds.add(cand.id)) {
                warnings.add(res.mismatchReason)
                partialCollector?.recordWarning(res.mismatchReason)
            }
            return res.matched
        }

        fun migratedLegacyIds(): Map<String, String> = migrated.toMap()
    }

    fun discoverCandidates(options: CampaignOptions): Pair<DiscoveredProject, List<MutationCandidate>> {
        val summary = discoverCandidatesDetailed(options)
        return summary.project to summary.candidates
    }

    /** With an expired limit every trial would time out twice at once and count as a confirmed `killed`. */
    private fun requireTimeoutInRange(name: String, seconds: Long) = require(seconds in 1..MAX_TIMEOUT_SECONDS) {
        "$name must be between 1 and $MAX_TIMEOUT_SECONDS seconds, got $seconds"
    }

    fun discoverCandidatesDetailed(options: CampaignOptions): CandidateDiscoverySummary {
        requireTimeoutInRange("--timeout", options.timeoutSeconds)
        requireTimeoutInRange("--build-timeout", options.buildTimeoutSeconds)
        tmt.kotlin.cli.ConfigLoader.validateJvmArgs(options.jvmArgs, "jvmArgs")
        MutationCatalog.validateRules(options.includeRules, "--rule", allowExcludeModifiers = false)
        MutationCatalog.validateRules(options.excludeRules, "--exclude-rule", allowExcludeModifiers = true)
        val includeRules = MutationCatalog.canonicalRules(options.includeRules)
        val excludeRules = MutationCatalog.canonicalRules(options.excludeRules)
        // A report of survivors names its mutants itself, whatever profile found them.
        if (options.replaySurvivorsFile == null) {
            MutationCatalog.requireRulesInProfile(includeRules, options.profile)
        }

        val project = ProjectDiscovery.discover(
            rootDir = options.rootDir,
            modulePath = options.modulePath,
            androidVariant = options.androidVariant,
            explicitGradleTask = options.gradleTask,
            explicitPaths = options.explicitPaths,
            includeGlobs = options.includeGlobs,
            excludeGlobs = options.excludeGlobs,
            requireEachIncludeMatch = options.requireEachIncludeMatch,
        )

        val effectiveProfile = if (options.replaySurvivorsFile != null) MutationProfile.FULL else options.profile
        val gitScope = options.sinceRev?.let { GitIntegration.computeDiffScope(project.rootDir, it) }

        // Resolve --lines keys: also accept module-relative paths when --module is specified.
        // Reject unmatched paths and out-of-range line numbers immediately so CI typos never pass silently.
        val normalizedLineFilters = mutableMapOf<String, MutableList<LineRange>>()
        val modulePrefix = options.modulePath?.trim()?.removePrefix(":")?.replace(':', '/')?.takeIf { it.isNotEmpty() }
        val discoveredByRel = project.kotlinSourceFiles.associateBy {
            project.rootDir.toPath().relativize(it.toPath()).toString().replace('\\', '/')
        }
        val lineCountCache = mutableMapOf<String, Int>()
        for ((rawKey, ranges) in options.lineFilters) {
            val cleanKey = rawKey.replace('\\', '/').removePrefix("./")
            val resolvedKey = when {
                cleanKey in discoveredByRel -> cleanKey
                modulePrefix != null && "$modulePrefix/$cleanKey" in discoveredByRel -> "$modulePrefix/$cleanKey"
                else -> {
                    val javaCand = listOfNotNull(
                        File(project.rootDir, cleanKey),
                        modulePrefix?.let { File(project.rootDir, "$it/$cleanKey") },
                    ).firstOrNull { f ->
                        f.isFile &&
                            f.extension == "java" &&
                            f.canonicalFile.toPath().startsWith(project.rootDir.toPath())
                    }
                    val javaHint = if (javaCand != null) " (Java sources are not mutated)" else ""
                    throw IllegalArgumentException(
                        "--lines path '$rawKey' did not match any discovered Kotlin source file.$javaHint",
                    )
                }
            }
            val totalLines = lineCountCache.getOrPut(resolvedKey) {
                val text = discoveredByRel[resolvedKey]!!.readText()
                if (text.isEmpty()) 0 else text.count { it == '\n' } + 1
            }
            for (r in ranges) {
                if (r.start <= 0 || r.start > totalLines || (r.end != Int.MAX_VALUE && r.end > totalLines)) {
                    val rangeStr = if (r.end == Int.MAX_VALUE) "${r.start}" else if (r.end == r.start) "${r.start}" else "${r.start}-${r.end}"
                    throw IllegalArgumentException(
                        "--lines range '$rawKey:$rangeStr' is out of bounds ($resolvedKey has $totalLines lines).",
                    )
                }
            }
            normalizedLineFilters.getOrPut(resolvedKey) { mutableListOf() }.addAll(ranges)
        }

        val allCandidates = mutableListOf<MutationCandidate>()
        val allAutoSuppressed = mutableListOf<AutoSuppressedCandidate>()
        var nextSiteId = 1

        for (file in project.kotlinSourceFiles) {
            val rel = project.rootDir.toPath().relativize(file.toPath()).toString().replace('\\', '/')
            val explicitRanges = normalizedLineFilters[rel]
            val gitRanges = if (gitScope != null) {
                if (rel in gitScope.untrackedKotlinFiles) null
                else gitScope.changedLineRangesByFile[rel] ?: continue
            } else {
                null
            }
            val mergedRanges = intersectLineRanges(explicitRanges, gitRanges)
            if (normalizedLineFilters.isNotEmpty() && rel !in normalizedLineFilters) continue

            val sourceText = file.readText()
            val disc = MutationCatalog.discoverDetailed(
                relativeFile = rel,
                sourceText = sourceText,
                profile = effectiveProfile,
                lineRanges = mergedRanges,
                includeRules = includeRules,
                excludeRules = excludeRules,
                startingSiteId = nextSiteId,
            )
            allCandidates.addAll(disc.candidates)
            allAutoSuppressed.addAll(disc.autoSuppressed)
            nextSiteId = disc.nextSiteId
        }

        if (options.undoChanges && options.sinceRev != null &&
            (includeRules.isEmpty() || "git-revert" in includeRules) &&
            "git-revert" !in excludeRules
        ) {
            val targetRels = project.kotlinSourceFiles.map {
                project.rootDir.toPath().relativize(it.toPath()).toString().replace('\\', '/')
            }
            val undo = GitIntegration.buildUndoChangeCandidates(project.rootDir, options.sinceRev, targetRels)
            undo.filterTo(allCandidates) { candidate ->
                normalizedLineFilters.isEmpty() || normalizedLineFilters[candidate.file]?.any { range ->
                    range.start <= candidate.span.endLine && candidate.span.startLine <= range.end
                } == true
            }
        }

        var filtered: List<MutationCandidate> = allCandidates
        var priorReportCount = 0
        if (options.replaySurvivorsFile != null) {
            val prior = BaselineStore.loadReplayReport(options.replaySurvivorsFile)
            priorReportCount = prior.priorReportCount
            val survivorEntries = prior.survivors
            val survivorIds = survivorEntries.map { it.id }.toSet()
            val currentIds = filtered.map { it.id }.toSet()
            // Only flag entries as stale when they fall inside the active scope filters
            val scopedSurvivorEntries = survivorEntries.filter { e ->
                val fileInDiscovered = e.file in discoveredByRel
                val matchesLines = normalizedLineFilters.isEmpty() ||
                    normalizedLineFilters[e.file]?.any { it.contains(e.line) } == true
                val matchesIncludeRule = includeRules.isEmpty() || (MutationCatalog.RULE_ALIASES[e.rule] ?: e.rule) in includeRules
                val matchesExcludeRule = (MutationCatalog.RULE_ALIASES[e.rule] ?: e.rule) !in excludeRules
                val matchesCandidate = options.candidateIdFilter == null || e.id == options.candidateIdFilter
                val matchesShard = options.shard == null || options.shard.includes(e.id)
                val matchesGit = gitScope == null ||
                    e.file in gitScope.untrackedKotlinFiles ||
                    gitScope.changedLineRangesByFile[e.file]?.any { it.contains(e.line) } == true
                val hasFileScope = options.modulePath != null ||
                    normalizedLineFilters.isNotEmpty() ||
                    options.includeGlobs.isNotEmpty() ||
                    options.excludeGlobs.isNotEmpty() ||
                    options.explicitPaths.isNotEmpty()
                (fileInDiscovered || !hasFileScope) &&
                    matchesLines && matchesIncludeRule && matchesExcludeRule && matchesCandidate && matchesShard && matchesGit
            }
            val staleEntries = scopedSurvivorEntries.filter { it.id !in currentIds }
            if (staleEntries.isNotEmpty()) {
                val preview = staleEntries.take(5).joinToString("; ") { e ->
                    "${tmt.kotlin.model.Sanitize.terminal(e.id)} (" +
                        "${tmt.kotlin.model.Sanitize.terminal(e.file)}:${e.line} " +
                        "[${tmt.kotlin.model.Sanitize.terminal(e.rule)}] " +
                        "${tmt.kotlin.model.Sanitize.terminal(e.expression)} -> ${tmt.kotlin.model.Sanitize.terminal(e.mutation)})"
                }
                val more = if (staleEntries.size > 5) " (+${staleEntries.size - 5} more)" else ""
                val msg = "${staleEntries.size} survivor ID(s) from '${tmt.kotlin.model.Sanitize.terminal(options.replaySurvivorsFile.path)}' no longer match current source: $preview$more"
                if (!options.allowStaleSurvivors) {
                    throw IllegalArgumentException(
                        "$msg. Pass --allow-stale-survivors to replay only the remaining matching candidates.",
                    )
                }
                System.err.println("Warning: $msg")
            }
            filtered = filtered.filter { it.id in survivorIds }
        }
        if (options.candidateIdFilter != null) {
            filtered = filtered.filter { it.id == options.candidateIdFilter }
            if (filtered.isEmpty()) {
                throw IllegalArgumentException(
                    "Candidate ID '${options.candidateIdFilter}' was not found in the selected scope.",
                )
            }
        }
        if (options.shard != null) {
            filtered = filtered.filter { options.shard.includes(it.id) }
        }

        if (filtered.isEmpty() && gitScope != null && gitScope.changedTestFiles.isNotEmpty()) {
            val testList = gitScope.changedTestFiles.sorted().take(3).joinToString(", ")
            val modArg = options.modulePath?.let { " --module $it" }.orEmpty()
            System.err.println(
                "Note: --since ${options.sinceRev} found 0 production candidates, but test file(s) changed ($testList). " +
                    "Diff-scoped analysis does not evaluate test weakening on unchanged production code; " +
                    "run full analysis without --since (e.g. `targeted-mutation-kotlin analyze$modArg`) to verify test strength.",
            )
        }

        return CandidateDiscoverySummary(
            project = project,
            candidates = filtered,
            autoSuppressed = allAutoSuppressed,
            skippedPriorReport = (priorReportCount - filtered.size).coerceAtLeast(0),
        )
    }

    internal class CampaignMetrics(private val nanoTime: () -> Long = System::nanoTime) {
        val fallbacks = ConcurrentHashMap<String, Int>()
        val diagnostics = WorkerDiagnosticCollector()
        private val inconclusive = AtomicInteger()

        fun auditResult(status: FindingStatus) {
            if (status.isIncomplete && status != FindingStatus.TIMEOUT) inconclusive.incrementAndGet()
        }

        private val start = nanoTime()
        private var phaseStart = start
        @Volatile private var discovery = 0L
        @Volatile private var build = 0L
        @Volatile private var probe = 0L
        @Volatile private var source = 0L
        val worker = AtomicInteger()
        val gradle = AtomicInteger()
        @Volatile var used = false
        @Volatile var skipReason: String? = "no probe work"

        fun startTraceTimer(): () -> Long {
            val traceStart = nanoTime()
            return { (nanoTime() - traceStart) / 1_000_000L }
        }

        private var currentPhase: String? = null

        @Synchronized fun discovered() { discovery = nanoTime() - start }

        @Synchronized fun beginPhase(phase: String = "build") {
            currentPhase = phase
            phaseStart = nanoTime()
        }

        @Synchronized fun endPhase() {
            val elapsed = nanoTime() - phaseStart
            when (currentPhase) {
                "build" -> build += elapsed
                "probe" -> probe += elapsed
                "source" -> source += elapsed
            }
            currentPhase = null
        }

        @Synchronized fun finish(report: CampaignReport): CampaignReport {
            val now = nanoTime()
            fun timing(phase: String, completed: Long) =
                (completed + if (currentPhase == phase) now - phaseStart else 0L) / 1_000_000
            val count = inconclusive.get()
            val warning = "Audit inconclusive for $count mutant(s) because source replay returned incomplete status"
            return report.copy(
                counts = report.counts.copy(
                    auditInconclusive = count,
                    sourceFallbackReasons = fallbacks.toMap().takeIf { it.isNotEmpty() },
                ),
                warnings = if (count > 0) report.warnings.orEmpty() + warning else report.warnings,
                workerDiagnostics = diagnostics.topDiagnostics().takeIf { it.isNotEmpty() },
                phaseTimingsMs = PhaseTimingsMs(
                    discovery / 1_000_000, timing("build", build), timing("probe", probe), timing("source", source),
                    (now - start) / 1_000_000,
                ),
                workerPoolStats = WorkerPoolStats(used, if (used) null else skipReason, worker.get(), gradle.get()),
            )
        }
    }

    fun run(options: CampaignOptions): CampaignReport {
        val metrics = options.partialCollector?.metrics ?: CampaignMetrics()
        val discovery = discoverCandidatesDetailed(options)
        metrics.discovered()
        val project = discovery.project
        if (options.reportOnly) {
            val cpFile = options.checkpointFile
                ?: throw IllegalArgumentException("--report-only requires --checkpoint <FILE>.")
            if (!cpFile.isFile) {
                throw IllegalArgumentException("Checkpoint file does not exist: ${cpFile.path}")
            }
        }
        val sourceTextByRel = project.kotlinSourceFiles.associate { f ->
            val rel = project.rootDir.toPath().relativize(f.toPath()).toString().replace('\\', '/')
            rel to f.readText()
        }
        val journal = options.checkpointFile?.let { cpFile ->
            val (contextFp, contextComponents) = computeContextFingerprintAndComponents(project, options, sourceTextByRel)
            CheckpointJournal(cpFile, contextFp, contextComponents)
        }
        fun evaluate() = runDiscovered(options, metrics, discovery, sourceTextByRel, journal)
        return journal?.withLock(options.reportOnly) { evaluate() } ?: evaluate()
    }

    private fun runDiscovered(
        options: CampaignOptions,
        metrics: CampaignMetrics,
        discovery: CandidateDiscoverySummary,
        sourceTextByRel: Map<String, String>,
        journal: CheckpointJournal?,
    ): CampaignReport {
        val project = discovery.project
        val candidates = discovery.candidates
        val autoSuppressed = discovery.autoSuppressed
        val skippedPriorReport = discovery.skippedPriorReport
        val baselineIndex = options.baselineFile?.let {
            BaselineStore.loadDetailed(
                file = it,
                expectedProjectName = project.projectName,
                expectedModulePath = options.modulePath,
            )
        } ?: BaselineIndex.EMPTY
        val baselineLabel = options.baselineFile?.path
        val capabilities = buildCapabilities(project.kind, options)
        options.partialCollector?.setCapabilities(capabilities)

        // Read once: the verdicts that are reported and written to a baseline must be the ones that were verified.
        val loadedCheckpoint = journal?.let(loadCheckpoint)
        // Checked before the empty-scope return, which can also clear a baseline (`--replace-baseline`).
        if (loadedCheckpoint != null) requireBaselineWritableFrom(loadedCheckpoint, candidates, options)

        if (candidates.isEmpty()) {
            val javaOnlyNotice = if (project.kotlinSourceFiles.isEmpty() && project.javaSourceFileCount > 0) {
                "No Kotlin (.kt) source files found in the selected scope under '${project.rootDir.path}' " +
                    "(found ${project.javaSourceFileCount} .java file(s); Java sources are not mutated)."
            } else null
            if (options.failOnEmpty) {
                val detail = javaOnlyNotice?.let { " $it" }.orEmpty()
                throw IllegalArgumentException("No mutation candidates matched the selected scope (--fail-on-empty).$detail")
            }
            val counts = VerdictClassifier.buildCounts(
                sites = 0,
                findings = emptyList(),
                mutationReplays = 0,
                sourceRuns = 0,
                avoided = 0,
                auditRuns = 0,
                resumed = 0,
                skippedPriorReport = skippedPriorReport,
            )
            val report = CampaignReport(
                profile = options.profile,
                capabilities = capabilities,
                exitCode = CampaignReport.computeExitCode(counts, options.ignoreLikelyEquivalent, options.failOnGaps),
                ignoresLikelyEquivalent = options.ignoreLikelyEquivalent,
                counts = counts,
                findings = emptyList(),
                baselineApplied = baselineLabel,
                baselineSkippedReason = "empty-scope",
                warnings = javaOnlyNotice?.let { listOf(it) },
            )
            options.writeBaselineFile?.let {
                writeBaselineWithNotice(it, report, emptySet(), project, options)
            }
            return metrics.finish(report)
        }

        options.partialCollector?.setCandidates(candidates, skippedPriorReport = skippedPriorReport)
        val warnings = CopyOnWriteArrayList<String>()
        if (options.requireReached && options.profile == MutationProfile.SOURCE_ONLY) {
            val w = "--require-reached under --source-only requires at least one KILLED mutant because source-only mode does not record per-site runtime reachability; use targeted or --full for per-site reachability gating."
            warnings.add(w)
            options.partialCollector?.recordWarning(w)
        }
        val baselineMatcher = BaselineMatcher(baselineIndex, warnings, options.partialCollector)
        val workerDiagCollector = metrics.diagnostics
        val scopedFilterActive = options.lineFilters.isNotEmpty() ||
            options.includeRules.isNotEmpty() ||
            options.excludeRules.isNotEmpty() ||
            options.candidateIdFilter != null ||
            options.replaySurvivorsFile != null ||
            options.sinceRev != null ||
            options.shard != null
        val parsedKtFiles = ConcurrentHashMap<String, KtFile?>()
        for ((rel, text) in sourceTextByRel) {
            warnings.addAll(
                MutationCatalog.validateInlineDirectives(
                    relativeFile = rel,
                    sourceText = text,
                    candidates = candidates,
                    scopedFilterActive = scopedFilterActive,
                    autoSuppressed = autoSuppressed,
                ),
            )
        }

        if (options.reportOnly) {
            val loadRes = loadedCheckpoint!!
            val mismatch = loadRes.mismatchReasons.isNotEmpty()
            val rawMap = if (mismatch) {
                val reasonText = loadRes.mismatchReasons.joinToString(", ")
                warnings.add("Checkpoint '${options.checkpointFile?.path}' context mismatch ($reasonText); marking candidates not-evaluated instead of reusing stale verdicts (--report-only).")
                emptyMap()
            } else {
                loadRes.reusable
            }
            val unverifiedTimeouts = loadRes.unverifiedTimeoutKills
            val reportFindings = candidates.map { cand ->
                val cached = rawMap[cand.id]
                if (cached != null) {
                    refreshResumedFinding(cached, cand, baselineMatcher, options, sourceTextByRel, parsedKtFiles)
                } else {
                    Finding(
                        id = cand.id,
                        status = FindingStatus.NOT_EVALUATED,
                        evidence = EvidenceTag.STATIC,
                        file = cand.file,
                        line = cand.span.startLine,
                        column = cand.span.startColumn,
                        endLine = cand.span.endLine,
                        endColumn = cand.span.endColumn,
                        rule = cand.rule,
                        expression = cand.expression,
                        mutation = cand.mutation,
                        detail = when {
                            mismatch -> "Checkpoint context mismatch (${loadRes.mismatchReasons.joinToString(", ")})"
                            cand.id in unverifiedTimeouts -> "Timed out in a run without a verifiable checkpoint context; needs a new evaluation"
                            else -> "Not yet evaluated (checkpoint report-only)"
                        },
                    )
                }
            }.sortedWith(
                compareBy({ it.file }, { it.line }, { it.column }, { it.rule }, { it.mutation }, { it.id }),
            )
            warnings.addAll(collectOverbroadSuppressionWarnings(candidates, reportFindings))
            val distinctSites = candidates.map { "${it.file}:${it.span.startOffset}:${it.span.endOffset}" }.toSet().size
            val resumedCount = candidates.count { it.id in rawMap }
            val counts = VerdictClassifier.buildCounts(
                sites = distinctSites,
                findings = reportFindings,
                mutationReplays = 0,
                sourceRuns = 0,
                avoided = 0,
                auditRuns = 0,
                resumed = resumedCount,
                skippedPriorReport = skippedPriorReport,
            )
            enforceRequireReached(options, counts)
            val report = CampaignReport(
                profile = options.profile,
                capabilities = capabilities,
                exitCode = CampaignReport.computeExitCode(counts, options.ignoreLikelyEquivalent, options.failOnGaps),
                ignoresLikelyEquivalent = options.ignoreLikelyEquivalent,
                counts = counts,
                findings = reportFindings,
                baselineApplied = baselineLabel,
                baselineSkippedReason = "report-only",
                warnings = warnings.takeIf { it.isNotEmpty() },
            )
            // Candidates missing from the checkpoint are incomplete, so a partial checkpoint never changes the baseline.
            options.writeBaselineFile?.let {
                writeBaselineWithNotice(it, report, candidates.map { c -> c.id }.toSet(), project, options, baselineMatcher.migratedLegacyIds())
            }
            return metrics.finish(report)
        }

        // Before the checkpoint is reused or reset: verdicts from one half of a mixed build must not be extended.
        requireSingleTestTask(project, options)

        val rawResumedMap = loadedCheckpoint?.reusable ?: emptyMap()
        val unverifiedTimeouts = loadedCheckpoint?.unverifiedTimeoutKills.orEmpty()
        if (unverifiedTimeouts.isNotEmpty()) {
            val msg = "Re-evaluating ${unverifiedTimeouts.size} timed-out verdict(s) from checkpoint '${options.checkpointFile?.path}': " +
                "it has no campaign context header, or was merged from different campaigns, so the timeouts may be unconfirmed."
            options.progressCallback?.invoke(msg)
            System.err.println("Note: $msg")
        }
        val incompleteInCheckpoint = rawResumedMap.values.count { it.status.isIncomplete }
        // Re-evaluate incomplete/unevaluated checkpoint entries on resume while reusing completed verdicts
        val resumedMap = rawResumedMap.filterValues { !it.status.isIncomplete }
        if (incompleteInCheckpoint > 0) {
            val inScopeResumed = candidates.count { it.id in resumedMap }
            val msg = "Re-evaluating $incompleteInCheckpoint incomplete verdict(s) from checkpoint '${options.checkpointFile?.path}' (reusing $inScopeResumed completed in scope)."
            options.progressCallback?.invoke(msg)
            System.err.println("Note: $msg")
        }
        if (loadedCheckpoint != null && loadedCheckpoint.mismatchReasons.isNotEmpty()) {
            val reasonText = loadedCheckpoint.mismatchReasons.joinToString(", ")
            val msg = "Checkpoint '${options.checkpointFile?.path}' invalidated ($reasonText); starting fresh."
            options.progressCallback?.invoke(msg)
            System.err.println("Note: $msg")
        }
        journal?.resetIfMismatched()
        val candidateById = candidates.associateBy { it.id }
        for (f in resumedMap.values) {
            val cand = candidateById[f.id] ?: continue
            val refreshed = refreshResumedFinding(f, cand, baselineMatcher, options, sourceTextByRel, parsedKtFiles)
            options.partialCollector?.record(refreshed)
            options.partialCollector?.recordResumed()
        }

        val (probeableCandidates, sourceOnlyCandidates) = candidates.partition { it.probeSpec != null && options.profile != MutationProfile.SOURCE_ONLY }
        // A probe of a known verdict would only slow the build down, or break it again if it did not compile before.
        val (resumedProbeCandidates, probeCandidates) = probeableCandidates.partition { it.id in resumedMap }
        val sourceCandidates = sourceOnlyCandidates.toMutableList()
        val sourceFallbackReasons = metrics.fallbacks
        if (options.profile != MutationProfile.SOURCE_ONLY && sourceCandidates.isNotEmpty()) {
            sourceFallbackReasons["non-probeable-syntax"] = sourceCandidates.size
        }

        val findings = mutableListOf<Finding>()
        var mutationReplays = 0
        var sourceRuns = 0
        var avoided = 0
        var auditRuns = 0
        val auditMatched = AtomicInteger()
        var resumed = 0

        val useProbes = probeCandidates.isNotEmpty() && options.profile != MutationProfile.SOURCE_ONLY
        var baselineInventory: Set<String> = emptySet()
        var legacyInventory: Set<String>? = null
        var hasBaselineTests = false
        var lastBaselineTestDurationMs = 0L
        fun sourceOptions() = options.copy(timeoutSeconds = sourceReplayTimeout(options, lastBaselineTestDurationMs))

        // Skip baseline build completely if every candidate is already cached in a matching checkpoint
        val allResumed = candidates.all { it.id in resumedMap }
        if (allResumed) {
            for (cand in candidates) {
                val cached = resumedMap[cand.id]!!
                val refreshed = refreshResumedFinding(cached, cand, baselineMatcher, options, sourceTextByRel, parsedKtFiles)
                findings.add(refreshed)
                resumed++
            }
            warnings.addAll(collectOverbroadSuppressionWarnings(candidates, findings))
            val distinctSites = candidates.map { "${it.file}:${it.span.startOffset}:${it.span.endOffset}" }.toSet().size
            val counts = VerdictClassifier.buildCounts(
                sites = distinctSites,
                findings = findings,
                mutationReplays = 0,
                sourceRuns = 0,
                avoided = 0,
                auditRuns = 0,
                resumed = resumed,
                skippedPriorReport = skippedPriorReport,
            )
            enforceRequireReached(options, counts)
            emptyAuditNotice(options.auditCount, auditRuns = 0)?.let(warnings::add)
            val report = CampaignReport(
                profile = options.profile,
                capabilities = capabilities,
                exitCode = CampaignReport.computeExitCode(counts, options.ignoreLikelyEquivalent, options.failOnGaps),
                ignoresLikelyEquivalent = options.ignoreLikelyEquivalent,
                counts = counts,
                findings = findings,
                baselineApplied = baselineLabel,
                baselineSkippedReason = "checkpoint",
                warnings = warnings.takeIf { it.isNotEmpty() },
            )
            options.writeBaselineFile?.let {
                writeBaselineWithNotice(it, report, candidates.map { c -> c.id }.toSet(), project, options, baselineMatcher.migratedLegacyIds())
            }
            return metrics.finish(report)
        }

        if (options.androidE2E) {
            return try {
                runAndroidE2ECampaign(
                    metrics = metrics,
                    project = project,
                    candidates = candidates,
                    probeCandidates = probeCandidates,
                    sourceTextByRel = sourceTextByRel,
                    baselineMatcher = baselineMatcher,
                    capabilities = capabilities,
                    journal = journal,
                    resumedMap = resumedMap,
                    warnings = warnings,
                    options = options,
                    skippedPriorReport = skippedPriorReport,
                )
            } catch (e: BaselineFailureException) {
                throw e.withProjectKind(project.kind)
            }
        }

        // Sampled before the first Gradle build so this campaign's own daemons do not count against it.
        val jobsPlan = JobsPolicy.plan(
            requestedJobs = options.jobs,
            isExplicit = options.jobsExplicit,
            memory = hostMemoryProvider(),
            rootDir = project.rootDir,
        )
        fun announceNotice(notice: String?) {
            if (notice == null || !warnings.addIfAbsent(notice)) return
            options.partialCollector?.recordWarning(notice)
            options.progressCallback?.invoke(notice)
        }
        val auditSlots = Semaphore(jobsPlan.sourceReplayJobs)
        val recheckGate = createRecheckGate(options)

        val snapshot = campaignSnapshot(project, options)

        try {
        snapshot.use { snap ->
            val runner = GradleTestRunner(
                snapshotDir = snap.snapshotDir,
                gradleExecutable = project.gradleExecutable,
                testTask = project.defaultTestTask,
                testFilter = options.testFilter,
                noDaemon = options.noDaemon,
                killGraceSeconds = options.killGraceSeconds,
                jvmArgs = options.jvmArgs,
            )

            // Multi-Wave Schemata: when nested probe sites overlap in `--full`, evaluate non-overlapping waves
            // in reusable incremental builds instead of falling back to slow per-mutant source recompilations.
            var remainingProbes = probeCandidates
            val auditBudget = AtomicInteger(options.auditCount)
            val replayCounter = AtomicInteger(0)
            val sourceRunCounter = AtomicInteger(0)
            val avoidedCounter = AtomicInteger(0)
            val auditRunCounter = AtomicInteger(0)
            var waveNum = 0
            var probeCompileRetries = 0
            var previousError: Pair<String, String>? = null

            val gateByCandidate = mutableMapOf<String, Int>()
            var gatesPending = true
            val gatesByFile = mutableMapOf<String, Map<Int, ProbeInstrumenter.Gate>>()
            if (useProbes) {
                var nextGate = candidates.maxOf { it.probeSpec?.siteId ?: 0 } + 1
                for ((rel, group) in sourceCandidates.filterNot { it.id in resumedMap }.groupBy { it.file }) {
                    val src = sourceTextByRel[rel] ?: continue
                    val file = parsedKtFiles.computeIfAbsent(rel) {
                        runCatching { KotlinPsiParser.parse(rel.substringAfterLast('/'), src) }.getOrNull()
                    } ?: continue
                    val byOffset = mutableMapOf<ProbeInstrumenter.Gate, Int>()
                    for (cand in group) {
                        val offset = functionEntry(file, cand) ?: continue
                        gateByCandidate[cand.id] = byOffset.getOrPut(offset) { nextGate++ }
                    }
                    if (byOffset.isNotEmpty()) gatesByFile[rel] = byOffset.entries.associate { it.value to it.key }
                }
            }
            val injectedRuntimeRoots = LinkedHashSet<String>()
            val runtimeRootBySourceRoot = assignRuntimeSourceRoots(
                (probeCandidates.map { it.file } + gatesByFile.keys).map { inferSourceRootForRelPath(it, project) }.distinct(),
            )
            val multiModuleMode = runtimeRootBySourceRoot.values.distinct().size > 1

            fun runtimeName(root: String) = if (multiModuleMode) runtimeClassNameFor(root) else "__TmtKotlinRuntime__"

            val written = mutableMapOf<String, String>()
            fun writeChanged(rel: String, text: String) {
                val file = snap.fileFor(rel)
                if ((written[rel] ?: file.readText()) != text) file.writeText(text)
                written[rel] = text
            }

            while (remainingProbes.isNotEmpty() || (!useProbes && waveNum == 0)) {
                metrics.beginPhase()
                waveNum++
                val gates = if (gatesPending) gatesByFile else emptyMap()
                val instrumentedSiteIds = mutableSetOf<Int>()
                val instrumentedByFile = mutableMapOf<String, InstrumentedSource>()
                if (useProbes) {
                    // Restore original files before applying this wave's non-overlapping instrumentation
                    val byFile = remainingProbes.groupBy { it.file }
                    val waveFiles = byFile.keys + gates.keys
                    for (rel in written.keys - waveFiles) writeChanged(rel, sourceTextByRel.getValue(rel))
                    for (rel in waveFiles) {
                        val fileCands = byFile[rel].orEmpty()
                        val originalText = sourceTextByRel[rel] ?: continue
                        val srcRootRel = runtimeRootBySourceRoot.getValue(inferSourceRootForRelPath(rel, project))
                        val rtClassName = runtimeName(srcRootRel)
                        val rtFqn = "tmt_runtime.$rtClassName"
                        val instrumented = ProbeInstrumenter.instrument(originalText, fileCands, runtimeFqn = rtFqn, gates = gates[rel].orEmpty())
                        writeChanged(rel, instrumented.text)
                        instrumentedByFile[rel] = instrumented
                        instrumentedSiteIds.addAll(instrumented.siteIds)
                        if (injectedRuntimeRoots.add(srcRootRel)) {
                            val runtimeFile = snap.fileFor("$srcRootRel/tmt_runtime/$rtClassName.kt")
                            runtimeFile.parentFile?.mkdirs()
                            runtimeFile.writeText(ProbeInstrumenter.generateRuntimeSource(rtClassName))
                        }
                    }
                }

                val waveCandidates = if (useProbes) {
                    remainingProbes.filter { it.probeSpec!!.siteId in instrumentedSiteIds }
                } else {
                    emptyList()
                }
                val nextRemaining = if (useProbes) {
                    remainingProbes.filter { it.probeSpec!!.siteId !in instrumentedSiteIds }
                } else {
                    emptyList()
                }

                // Safety guard: if no progress can be made, fall back to source evaluation
                if (useProbes && waveCandidates.isEmpty()) {
                    metrics.endPhase()
                    metrics.beginPhase("source")
                    for (cand in remainingProbes) {
                        val f = recheckGate.evaluate {
                            sourceRunCounter.incrementAndGet()
                            options.partialCollector?.recordSourceRun()
                            evaluateSourceCandidate(
                                cand = cand,
                                sourceTextByRel = sourceTextByRel,
                                project = project,
                                options = sourceOptions(),
                                baselineInventory = baselineInventory,
                                legacyInventory = legacyInventory,
                                baselineMatcher = baselineMatcher,
                                warnings = warnings,
                            )
                        }
                        findings.add(f)
                        options.partialCollector?.record(f)
                        journal?.append(f)
                    }
                    metrics.endPhase()
                    break
                }

                options.progressCallback?.invoke("Running baseline/trace wave $waveNum (${project.defaultTestTask})...")
                fun newObservationDir() = Files.createTempDirectory(snap.snapshotDir.toPath(), ".tmt-obs-w$waveNum-").toFile()
                var obsDir = newObservationDir()
                val classpathFile = File(snap.snapshotDir, ".tmt-classpath.txt")
                val testClassesFile = File(snap.snapshotDir, ".tmt-test-classes.txt")

                var baselineTestClasses: List<String> = emptyList()
                var observations: Map<Int, SiteObservation> = emptyMap()
                var observationsComplete = false
                var waveBaselineDurationMs = 0L
                var waveWorkerCount = 1

                val canUseDirectWorkerTrace = useProbes &&
                    options.usePersistentWorkers &&
                    options.testFilter.isNullOrBlank()

                var tracedInWorker = false
                var workerFailedTrace = false
                // Null when the pool is in use or was disabled on request (--no-worker-pool).
                var poolSkipReason = when {
                    !useProbes || !options.usePersistentWorkers -> null
                    !options.testFilter.isNullOrBlank() -> "test filter specified: --test '${options.testFilter}'"
                    else -> null
                }
                val testMetaExport = if (canUseDirectWorkerTrace) {
                    runner.compileTestClassesAndExportMetaDetailed(classpathFile, testClassesFile, options.buildTimeoutSeconds)
                } else null
                val tasks = when (testMetaExport) {
                    is TestMetaExport.ReadyMulti -> testMetaExport.tasks
                    is TestMetaExport.Ready -> listOf(TaskWorkerMeta(
                        project.defaultTestTask, classpathFile.readText().trim(),
                        testClassesFile.readLines().filter { it.isNotBlank() }, testMetaExport.workerEnv,
                    ))
                    else -> emptyList()
                }
                val runtimeClasses = injectedRuntimeRoots.map { "tmt_runtime." + runtimeName(it) }
                val siteToTasks = mutableMapOf<Int, MutableSet<String>>()
                val tracedTasks = mutableListOf<TaskWorkerMeta>()
                fun newPool(task: TaskWorkerMeta, count: Int, pending: Int, preload: List<String> = emptyList()) =
                    with(task.workerEnv) {
                        PersistentWorkerPool(
                            workingDir = workingDir, classpath = task.classpath, workerCount = count,
                            remainingTasks = AtomicInteger(pending), javaExecutable = javaExecutable,
                            killGraceSeconds = options.killGraceSeconds, jvmArgs = jvmArgs + options.jvmArgs,
                            envOverrides = envOverrides, removedEnvKeys = removedEnvKeys, testFramework = testFramework,
                            runtimeClasses = runtimeClasses, preloadClasses = preload, allowWarmSpare = false,
                        )
                    }
                if (testMetaExport is TestMetaExport.Unavailable) poolSkipReason = testMetaExport.reason
                if (tasks.isNotEmpty() && tasks.all { it.classpath.isNotBlank() && it.testClasses.isNotEmpty() }) {
                    val traceDurationMs = metrics.startTraceTimer()
                    val inventory = mutableSetOf<String>()
                    val legacy = mutableSetOf<String>()
                    val trace = runCatching {
                        tasks.forEachIndexed { index, task ->
                            val prefix = "worker-$index-"
                            val result = newPool(task, 1, 0).use {
                                it.runTraceDetailed(File(obsDir, prefix + "trace.tsv"), task.testClasses, options.buildTimeoutSeconds)
                            }
                            if (result.failedCount > 0 || result.executedCount == 0 || result.testClasses.isEmpty()) {
                                workerFailedTrace = true
                                poolSkipReason = if (result.failedCount > 0)
                                    "worker baseline trace failed: ${result.failedCount} of ${result.executedCount} test(s) failed in the worker"
                                else "worker baseline trace failed: the worker executed 0 tests"
                                return@runCatching
                            }
                            inventory.addAll(result.executedTests)
                            legacy.addAll(result.legacyTests)
                            tracedTasks.add(task.copy(testClasses = result.testClasses))
                            obsDir.listFiles().orEmpty().filter { it.name.startsWith(prefix) && it.extension == "tsv" }.forEach { file ->
                                file.forEachLine { line ->
                                    line.substringBefore('\t').toIntOrNull()?.let { site ->
                                        siteToTasks.getOrPut(site) { mutableSetOf() }.add(task.taskPath)
                                    }
                                }
                            }
                        }
                    }
                    if (trace.isFailure || workerFailedTrace) {
                        obsDir = newObservationDir()
                        trace.exceptionOrNull()?.let { error ->
                            poolSkipReason = "worker baseline trace failed: " + singleLine(error.message ?: error.toString())
                            runAfterAbnormalExitHook(options.afterAbnormalExit, project.rootDir, "worker-trace-failed", null, null, warnings)
                        }
                        options.progressCallback?.invoke("$poolSkipReason; confirming via Gradle...")
                    } else {
                        waveBaselineDurationMs = traceDurationMs()
                        lastBaselineTestDurationMs = maxOf(lastBaselineTestDurationMs, waveBaselineDurationMs)
                        baselineInventory = inventory
                        legacyInventory = legacy
                        baselineTestClasses = tracedTasks.flatMap { it.testClasses }.distinct()
                        val (directObs, directComplete) = GradleTestRunner.parseObservationsDirWithIntegrity(obsDir)
                        observations = directObs
                        observationsComplete = directComplete
                        tracedInWorker = true
                        hasBaselineTests = true
                    }
                }

                if (!tracedInWorker) {
                    fun baselineEnv() = buildMap {
                        put("TMT_KOTLIN_CLASSPATH_FILE", classpathFile.absolutePath)
                        if (useProbes) {
                            put("TMT_KOTLIN_MODE", "trace")
                            put("TMT_KOTLIN_OBS_DIR", obsDir.absolutePath)
                        }
                    }
                    var baselineOutcome = baselineOrCompileFailure(testMetaExport) {
                        runner.runTests(env = baselineEnv(), timeoutSeconds = options.buildTimeoutSeconds, rerunTestOnly = false)
                    }
                    var infraAttempt = 0
                    while (infraAttempt < options.infraRetries &&
                        (baselineOutcome.timedOut || baselineOutcome.failed) &&
                        !baselineOutcome.compilationFailed &&
                        (baselineOutcome.infraFailure || baselineOutcome.failedTests.isEmpty())
                    ) {
                        runAfterAbnormalExitHook(
                            command = options.afterAbnormalExit,
                            workingDir = project.rootDir,
                            reason = if (baselineOutcome.timedOut) "baseline-timeout" else "baseline-abnormal-exit",
                            candidateId = null,
                            lastTest = null,
                            warnings = warnings,
                        )
                        infraAttempt++
                        options.progressCallback?.invoke("Baseline infrastructure error (exit=${baselineOutcome.exitCode}, timedOut=${baselineOutcome.timedOut}); retrying $infraAttempt/${options.infraRetries}...")
                        if (useProbes) obsDir = newObservationDir()
                        baselineOutcome = runner.runTests(
                            env = baselineEnv(),
                            timeoutSeconds = options.buildTimeoutSeconds,
                            rerunTestOnly = false,
                        )
                    }
                    if (baselineOutcome.timedOut || baselineOutcome.failed) {
                        var reportedOutcome = baselineOutcome
                        if (useProbes && baselineOutcome.compilationFailed) {
                            val compilerOutput = baselineOutcome.stdout + "\n" + baselineOutcome.stderr
                            if (gates.isNotEmpty() && ProbeCompileErrors.hasGateError(compilerOutput, instrumentedByFile)) {
                                gatesPending = false
                                options.progressCallback?.invoke("Retrying probe compilation without source reachability gates")
                                for (root in injectedRuntimeRoots) {
                                    snap.fileFor("$root/tmt_runtime/${runtimeName(root)}.kt").delete()
                                }
                                injectedRuntimeRoots.clear()
                                metrics.endPhase()
                                continue
                            }
                            val firstError = firstCompileErrorLine(baselineOutcome.stdout, baselineOutcome.stderr, snap.snapshotDir)
                            val firstErrorSuffix = firstError?.let { " First compiler error: $it" }.orEmpty()
                            val location = ProbeCompileErrors.firstLocation(compilerOutput)
                            val repeated = location != null && location == previousError
                            previousError = location
                            val (failedCands, healthyCands) = partitionFailedProbes(
                                compilerOutput, instrumentedByFile, waveCandidates, isolateSites = probeCompileRetries < MAX_PROBE_COMPILE_RETRIES,
                                preferNearest = repeated && probeCompileRetries <= MAX_PROBE_COMPILE_RETRIES,
                            )
                            if (healthyCands.isNotEmpty()) {
                                probeCompileRetries++
                                val nonViableSites = ProbeCompileErrors.nonViableSites(compilerOutput, instrumentedByFile)
                                val (nonViableCands, replayedCands) = failedCands.partition { it.probeSpec!!.siteId in nonViableSites }
                                if (replayedCands.isNotEmpty()) {
                                    announceNotice(
                                        "Probe instrumentation failed to compile in ${replayedCands.map { it.file }.distinct().size} file(s); falling back ${replayedCands.size} candidate(s) to source replay and retrying ${healthyCands.size} healthy candidate(s)...$firstErrorSuffix",
                                    )
                                }
                                if (nonViableCands.isNotEmpty()) {
                                    options.progressCallback?.invoke("${nonViableCands.size} mutant(s) do not compile (non-viable); rebuilding the probes without them...")
                                }
                                for (cand in nonViableCands) {
                                    val nonViable = nonViableFinding(cand)
                                    findings.add(nonViable)
                                    options.partialCollector?.record(nonViable)
                                    journal?.append(nonViable)
                                }
                                if (replayedCands.isNotEmpty()) {
                                    sourceFallbackReasons["probe-compile-fallback"] =
                                        sourceFallbackReasons.getOrDefault("probe-compile-fallback", 0) + replayedCands.size
                                }
                                sourceCandidates.addAll(replayedCands)
                                remainingProbes = healthyCands + nextRemaining
                                metrics.endPhase()
                                continue
                            }
                            val fallbackNotice = "Probe instrumentation failed to compile in wave $waveNum; falling back ${waveCandidates.size} candidates to source replay...$firstErrorSuffix"
                            options.progressCallback?.invoke(fallbackNotice)
                            for ((rel, text) in sourceTextByRel) {
                                writeChanged(rel, text)
                            }
                            for (srcRootRel in injectedRuntimeRoots) {
                                val rtClassName = runtimeName(srcRootRel)
                                snap.fileFor("$srcRootRel/tmt_runtime/$rtClassName.kt").delete()
                            }
                            injectedRuntimeRoots.clear()
                            val cleanOutcome = runner.runTests(timeoutSeconds = options.buildTimeoutSeconds, rerunTestOnly = false)
                            if (!cleanOutcome.failed && !cleanOutcome.timedOut) {
                                baselineInventory = cleanOutcome.executedTests
                                legacyInventory = null
                                if (baselineInventory.isEmpty() && cleanOutcome.skippedTests.isNotEmpty()) {
                                    val msg = "Baseline test task '${project.defaultTestTask}' executed 0 runnable tests (${cleanOutcome.skippedTests.size} skipped). " +
                                        "Enable at least one test or adjust --test filter."
                                    throw BaselineFailureException(
                                        info = BaselineFailureInfo(
                                            task = project.defaultTestTask,
                                            timedOut = false,
                                            durationMs = cleanOutcome.durationMs,
                                            executedTests = 0,
                                            message = msg,
                                        ),
                                        warnings = warnings.toList(),
                                    )
                                }
                                if (baselineInventory.isNotEmpty()) hasBaselineTests = true
                                // Only now is the instrumentation known to be the cause, not the project itself.
                                warnings.add(fallbackNotice)
                                options.partialCollector?.recordWarning(fallbackNotice)
                                lastBaselineTestDurationMs = cleanOutcome.durationMs
                                sourceFallbackReasons["probe-compile-fallback"] =
                                    sourceFallbackReasons.getOrDefault("probe-compile-fallback", 0) + waveCandidates.size
                                sourceCandidates.addAll(waveCandidates)
                                remainingProbes = nextRemaining
                                metrics.endPhase()
                                continue
                            }
                            reportedOutcome = cleanOutcome
                        }
                        if (reportedOutcome.timedOut || reportedOutcome.infraFailure ||
                            (reportedOutcome.exitCode != 0 && reportedOutcome.failedTests.isEmpty() && !reportedOutcome.compilationFailed)
                        ) {
                            runAfterAbnormalExitHook(
                                command = options.afterAbnormalExit,
                                workingDir = project.rootDir,
                                reason = if (reportedOutcome.timedOut) "baseline-timeout" else "baseline-abnormal-exit",
                                candidateId = null,
                                lastTest = null,
                                warnings = warnings,
                            )
                        }
                        val rawCombined = buildString {
                            if (reportedOutcome.stdout.isNotBlank()) append(reportedOutcome.stdout.trim()).append('\n')
                            if (reportedOutcome.stderr.isNotBlank()) append(reportedOutcome.stderr.trim())
                        }.trim()
                        val excerpt = formatConciseFailureExcerpt(reportedOutcome.stdout, reportedOutcome.stderr)
                        val excerptSuffix = if (excerpt.isNotEmpty()) "\n$excerpt" else ""
                        if (reportedOutcome.timedOut) {
                            val finishedNote = if (reportedOutcome.executedTests.isNotEmpty()) {
                                "${reportedOutcome.executedTests.size} tests finished before timeout; "
                            } else ""
                            val msg = "Baseline test suite timed out: ${project.defaultTestTask} " +
                                "(>${options.buildTimeoutSeconds}s, timed out; ${finishedNote}increase with --build-timeout <SEC> or build_timeout in .tmt.toml).$excerptSuffix"
                            throw BaselineFailureException(
                                info = BaselineFailureInfo(
                                    task = project.defaultTestTask,
                                    timedOut = true,
                                    durationMs = reportedOutcome.durationMs,
                                    executedTests = reportedOutcome.executedTests.size,
                                    failedTests = reportedOutcome.failedTests.sorted().take(20),
                                    message = msg,
                                ),
                                verboseOutput = rawCombined,
                                warnings = warnings.toList(),
                            )
                        }
                        val errKind = if (reportedOutcome.compilationFailed) "Baseline compilation failed" else "Baseline test suite failed"
                        val failedList = reportedOutcome.failedTests.sorted()
                        val failedNote = reportedOutcome.reportError?.let { "; $it" } ?: if (failedList.isNotEmpty()) {
                            val preview = failedList.take(5).joinToString(", ")
                            val more = if (failedList.size > 5) " (+${failedList.size - 5} more)" else ""
                            "; ${failedList.size}/${reportedOutcome.executedTests.size} failed: $preview$more"
                        } else ""
                        val msg = "$errKind: ${project.defaultTestTask} " +
                            "(${formatDurationSec(reportedOutcome.durationMs)}, exit=${reportedOutcome.exitCode}$failedNote).$excerptSuffix"
                        throw BaselineFailureException(
                            info = BaselineFailureInfo(
                                task = project.defaultTestTask,
                                timedOut = false,
                                durationMs = reportedOutcome.durationMs,
                                executedTests = reportedOutcome.executedTests.size,
                                failedTests = failedList.take(20),
                                message = msg,
                            ),
                            verboseOutput = rawCombined,
                            warnings = warnings.toList(),
                        )
                    }
                    baselineInventory = baselineOutcome.executedTests
                    legacyInventory = null
                    if (baselineInventory.isEmpty() && baselineOutcome.skippedTests.isNotEmpty()) {
                        val msg = "Baseline test task '${project.defaultTestTask}' executed 0 runnable tests (${baselineOutcome.skippedTests.size} skipped). " +
                            "Enable at least one test or adjust --test filter."
                        throw BaselineFailureException(
                            info = BaselineFailureInfo(
                                task = project.defaultTestTask,
                                timedOut = false,
                                durationMs = baselineOutcome.durationMs,
                                executedTests = 0,
                                message = msg,
                            ),
                            warnings = warnings.toList(),
                        )
                    }
                    if (baselineInventory.isNotEmpty()) hasBaselineTests = true
                    // Test names may contain dots, so class names come from the XML `classname` instead of splitting IDs.
                    baselineTestClasses = baselineOutcome.executedTestClasses.toList()
                    val (parsedObs, obsComplete) = if (useProbes) {
                        GradleTestRunner.parseObservationsDirWithIntegrity(obsDir)
                    } else {
                        emptyMap<Int, SiteObservation>() to false
                    }
                    observations = parsedObs
                    observationsComplete = obsComplete

                    waveBaselineDurationMs = baselineOutcome.durationMs
                    lastBaselineTestDurationMs = maxOf(lastBaselineTestDurationMs, waveBaselineDurationMs)
                }

                if (!hasBaselineTests) {
                    metrics.endPhase()
                    sourceCandidates.addAll(remainingProbes)
                    break
                }
                val overwrittenProbeFiles = instrumentedByFile.entries
                    .filter { (rel, inst) -> runCatching { snap.fileFor(rel).readText(Charsets.UTF_8) }.getOrNull() != inst.text }
                    .map { it.key }
                    .toSet()
                for (rel in overwrittenProbeFiles) {
                    announceNotice("Instrumented source file '$rel' was overwritten during build (e.g., codegen task); exclude generated sources with --exclude")
                }
                gatesPending = false
                if (observationsComplete && gates.isNotEmpty()) {
                    sourceCandidates.removeAll { cand ->
                        if (cand.file in overwrittenProbeFiles) return@removeAll false
                        val id = gateByCandidate[cand.id] ?: return@removeAll false
                        if ((observations[id]?.hitCount ?: 0L) != 0L) return@removeAll false
                        val finding = Finding(
                            id = cand.id, status = FindingStatus.UNREACHED, evidence = EvidenceTag.OBSERVED,
                            file = cand.file, line = cand.span.startLine, column = cand.span.startColumn,
                            endLine = cand.span.endLine, endColumn = cand.span.endColumn, rule = cand.rule,
                            expression = cand.expression, mutation = cand.mutation,
                            detail = "Baseline did not enter the enclosing function",
                        )
                        findings.add(finding)
                        options.partialCollector?.record(finding)
                        journal?.append(finding)
                        true
                    }
                }
                val replayOptions = options.copy(timeoutSeconds = options.replayTimeout(waveBaselineDurationMs))
                val groups = waveCandidates.groupBy { candidate ->
                    val spec = candidate.probeSpec!!
                    // An integer RHS also selects Float/Double overloads. Only recordLong writes minLhs.
                    if (observations[spec.siteId]?.minLhs != null) ComparisonAnalysis.integerKey(spec) ?: candidate.id
                    else candidate.id
                }.values.toList()
                val representatives = groups.map { it.first() }
                val pending = representatives.indices.filter { index ->
                    val cand = representatives[index]
                    val spec = cand.probeSpec!!
                    val obs = observations[spec.siteId]
                    if (obs == null || obs.hitCount == 0L) return@filter false
                    val canPrune = observationsComplete && (options.profile == MutationProfile.TARGETED || options.profile == MutationProfile.FULL) &&
                        !options.verifySurvivors &&
                        isObservationEquivalent(spec, obs)
                    !canPrune
                }
                val siblings = if (tracedInWorker && observationsComplete && !options.verifySurvivors && options.auditCount == 0) {
                    shadowGroups(representatives, pending, observations) { path ->
                        parsedKtFiles.computeIfAbsent(path) {
                            KotlinPsiParser.parse(it.substringAfterLast('/'), sourceTextByRel.getValue(it))
                        }
                    }
                } else mutableMapOf()
                val pendingProbeReplays = pending.size
                // Reserve warm JVMs only for definite runs. Divergent siblings can still acquire fresh workers.
                val initialReplays = pendingProbeReplays - siblings.values.sumOf { it.size }
                val workers = replayWorkers(jobsPlan.workerJobs, pendingProbeReplays)
                if (pendingProbeReplays > jobsPlan.workerJobs) announceNotice(jobsPlan.workerNotice)
                val workerPool = if (workers > 0 && tracedInWorker) {
                    val pools = mutableListOf<TaskPool>()
                    try {
                        for (task in tracedTasks) {
                            val preload = task.testClasses.takeIf { classes ->
                                observations.values.none { obs ->
                                    obs.hasUnattributedHit || obs.observedTestClasses.isNotEmpty() &&
                                        obs.observedTestClasses.size < classes.size
                                }
                            }.orEmpty()
                            val persistent = tracedTasks.size <= workers
                            val pool = if (persistent) newPool(task, workers / tracedTasks.size, initialReplays, preload) else null
                            pools.add(TaskPool(task, pool) { newPool(task, 1, 0) })
                        }
                        TaskPools(pools, workers)
                    } catch (e: Exception) {
                        pools.forEach { it.pool?.close() }
                        null
                    }
                } else null
                if ((workers > 0 || poolSkipReason != null) && workerPool == null && useProbes && options.usePersistentWorkers) {
                    val reason = poolSkipReason ?: "the worker process could not be started for the exported test classpath"
                    val action = if (workers > 0) "; replaying probes through Gradle, which is slower." else "."
                    announceNotice("Persistent worker pool not used ($reason)$action")
                }
                if (workerPool != null) waveWorkerCount = workers
                metrics.endPhase()
                metrics.beginPhase("probe")
                if (tracedInWorker || workerPool != null) metrics.used = true
                else if (useProbes) metrics.skipReason = when {
                    !options.usePersistentWorkers -> "disabled by --no-worker-pool"
                    else -> poolSkipReason ?: "the worker process could not be started for the exported test classpath"
                }
                try {
                    val wavePrefix = if (waveNum > 1 || nextRemaining.isNotEmpty()) "Wave $waveNum" else null
                    emitInitialEta(
                        options = options,
                        pendingCount = pendingProbeReplays,
                        phaseLabel = "probe",
                        parallelism = waveWorkerCount,
                        baselineDurationMs = waveBaselineDurationMs,
                        wavePrefix = wavePrefix,
                        waveTotal = waveCandidates.size,
                    )
                    val probeExecutor = if (workerPool != null && workers > 1) {
                        Executors.newFixedThreadPool(workers)
                    } else null
                    val probeDoneCounter = AtomicInteger(0)
                    options.progressCallback?.invoke("Wave $waveNum [0/${waveCandidates.size}]: starting probe replay")

                    if (workerPool == null) siblings.clear()
                    val proofs = arrayOfNulls<WorkerReplayResult>(representatives.size)
                    val probeTasks = representatives.mapIndexed { index, cand ->
                        val shadows = siblings[index].orEmpty().map { representatives[it].probeSpec!!.mutantCode }
                        Callable<Finding> {
                            val spec = cand.probeSpec!!
                            val obs = observations[spec.siteId]
                            val constraint = DomainConstraint.fromTag(spec.constraintTag)

                            val overwritten = cand.file in overwrittenProbeFiles
                            if (obs == null || obs.hitCount == 0L) {
                                val unreached = Finding(
                                    id = cand.id,
                                    status = when {
                                        overwritten -> FindingStatus.UNSTABLE
                                        observationsComplete -> FindingStatus.UNREACHED
                                        else -> FindingStatus.INCOMPLETE
                                    },
                                    detail = if (overwritten) "Instrumented source was overwritten during build. Exclude generated sources with --exclude." else null,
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
                                val done = probeDoneCounter.incrementAndGet()
                                options.partialCollector?.record(unreached)
                                // Only persist UNREACHED to checkpoint when trace observations were complete without parse errors,
                                // so missing/corrupted observation TSVs are re-evaluated on resume instead of cached.
                                if (unreached.status == FindingStatus.UNREACHED) journal?.append(unreached)
                                options.progressCallback?.invoke("Wave $waveNum [$done/${waveCandidates.size}]: ${cand.file}:${cand.span.startLine} (${cand.rule}) -> ${unreached.status.jsonName}")
                                return@Callable unreached
                            }
                            val inBaseline = baselineMatcher.matches(cand, cand.comparison ?: buildComparisonInfo(spec))

                            val canPrune = observationsComplete && (options.profile == MutationProfile.TARGETED || options.profile == MutationProfile.FULL) &&
                                !options.verifySurvivors &&
                                isObservationEquivalent(spec, obs)

                            val recordReplay = oncePerCandidate {
                                replayCounter.incrementAndGet()
                                options.partialCollector?.recordReplay()
                            }
                            var finding: Finding
                            if (canPrune) {
                                avoidedCounter.incrementAndGet()
                                options.partialCollector?.recordAvoided()
                                val (interval, distinguishing) = computeGapDetails(spec, obs, constraint)
                                val suggestion = if (options.verifyWitnesses || options.suggestAssertions) {
                                    val src = sourceTextByRel[cand.file].orEmpty()
                                    val cachedKt = parsedKtFiles.computeIfAbsent(cand.file) {
                                        runCatching { KotlinPsiParser.parse(cand.file.substringAfterLast('/'), src) }.getOrNull()
                                    }
                                    WitnessSynthesizer.suggestForComparison(src, cand, distinguishing, cachedKt)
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
                                    replacement = cand.replacementText,
                                    mutantTag = cand.mutantTag ?: spec.mutantCode,
                                    comparison = buildComparisonInfo(spec),
                                    suppression = suppression,
                                    thresholdInterval = interval,
                                    distinguishingInput = distinguishing?.toString(),
                                    observedTests = obs.observedTests,
                                    suggestion = suggestion,
                                    likelyEquivalentReason = cand.likelyEquivalentReason,
                                    ignoreSnippet = buildIgnoreSnippet(cand),
                                )
                            } else if (workerPool != null) {
                                var stoppedClass: String? = null
                                finding = recheckGate.evaluate {
                                    fun run(task: TaskPool, classes: List<String>, control: Boolean): WorkerReplayResult {
                                        return task.withPool {
                                            if (!control) {
                                                metrics.worker.incrementAndGet()
                                                recordReplay()
                                            }
                                            it.replay(
                                                siteId = if (control) -1 else spec.siteId,
                                                mutantSpec = if (control) "none" else spec.mutantCode,
                                                targetClasses = classes,
                                                hitLimit = replayLimit(obs.hitCount, observationsComplete),
                                                shadowSiblings = if (control) emptyList() else shadows,
                                                timeoutSeconds = replayOptions.timeoutSeconds,
                                                mutantId = cand.id,
                                                onAbnormalExit = if (options.afterAbnormalExit == null) null else { reason, lastTest ->
                                                    runAfterAbnormalExitHook(
                                                        command = options.afterAbnormalExit,
                                                        workingDir = project.rootDir,
                                                        reason = reason,
                                                        candidateId = cand.id,
                                                        lastTest = lastTest,
                                                        warnings = warnings,
                                                    )
                                                },
                                                onFailedTrial = if (options.afterFailedTrial == null) null else { outcome, lastTest ->
                                                    runAfterFailedTrialHook(
                                                        command = options.afterFailedTrial,
                                                        workingDir = project.rootDir,
                                                        outcome = outcome,
                                                        candidateId = cand.id,
                                                        lastTest = lastTest,
                                                        warnings = warnings,
                                                    )
                                                },
                                            )
                                        }
                                    }
                                    val reached = if (obs.hasUnattributedHit || !observationsComplete) emptySet() else obs.observedTestClasses.toSet()
                                    val selected = if (!observationsComplete) null else siteToTasks[spec.siteId]
                                    val wRes = workerPool.replay(selected) { task ->
                                        val baseline = task.meta.testClasses
                                        val stopped = stoppedClass?.takeIf { it in baseline }
                                        if (stopped != null) replayWithControl(baseline, stopped) { classes, control -> run(task, classes, control) }
                                        else replayPrioritized(baseline, reached, task.controls) { classes, control -> run(task, classes, control) }
                                    }
                                    // A serial timeout recheck cannot certify the original trial.
                                    if (shadows.isNotEmpty() && proofs[index] == null) proofs[index] = wRes
                                    if (wRes.timedOut) {
                                        stoppedClass = baselineTestClasses.filter { name ->
                                            wRes.lastTest == name || wRes.lastTest?.startsWith("$name.") == true ||
                                                wRes.lastTest?.startsWith("$name > ") == true
                                        }.maxByOrNull { it.length }
                                        workerDiagCollector.record("worker-timeout", wRes.lastTest, cand.id, wRes.previousMutantId, cand.file, cand.span.startLine)
                                    } else if (wRes.workerBroken) {
                                        workerDiagCollector.record("worker-crash", wRes.lastTest, cand.id, wRes.previousMutantId, cand.file, cand.span.startLine)
                                    } else if (wRes.failedCount > 0 && !wRes.activated) {
                                        val failedTest = wRes.failedTests.firstOrNull() ?: wRes.lastTest
                                        workerDiagCollector.record("unactivated-failure", failedTest, cand.id, wRes.previousMutantId, cand.file, cand.span.startLine)
                                    }
                                    val cachedKt = if (options.verifyWitnesses || options.suggestAssertions) {
                                        val src = sourceTextByRel[cand.file].orEmpty()
                                        parsedKtFiles.computeIfAbsent(cand.file) {
                                            runCatching { KotlinPsiParser.parse(cand.file.substringAfterLast('/'), src) }.getOrNull()
                                        }
                                    } else null
                                    val replayed = classifyWorkerReplay(
                                        cand = cand,
                                        obs = obs,
                                        constraint = constraint,
                                        wRes = wRes,
                                        inBaseline = inBaseline,
                                        sourceText = sourceTextByRel[cand.file].orEmpty(),
                                        options = replayOptions,
                                        parsedFile = cachedKt,
                                    )
                                    // The worker runs an already compiled probe, so its time limit only covers tests.
                                    TrialResult(replayed, if (wRes.timedOut) TimeoutPhase.TEST else null, wRes.deterministicTimeout)
                                }
                            } else {
                                finding = recheckGate.evaluate {
                                    val replayDir = Files.createTempDirectory(snap.snapshotDir.toPath(), ".tmt-replay-").toFile()
                                    metrics.gradle.incrementAndGet()
                                    val replayOutcome = runner.runTests(
                                        env = mapOf(
                                            "TMT_KOTLIN_MODE" to "replay",
                                            "TMT_KOTLIN_ACTIVE_SITE" to spec.siteId.toString(),
                                            "TMT_KOTLIN_MUTANT" to spec.mutantCode,
                                            "TMT_KOTLIN_HIT_LIMIT" to replayLimit(obs.hitCount, observationsComplete).toString(),
                                            "TMT_KOTLIN_REPLAY_DIR" to replayDir.absolutePath,
                                        ),
                                        timeoutSeconds = replayOptions.timeoutSeconds,
                                        rerunTestOnly = true,
                                        buildTimeoutSeconds = options.buildTimeoutSeconds,
                                    )
                                    recordReplay()
                                    val telemetry = GradleTestRunner.parseReplayTelemetryDir(replayDir)
                                    if (replayOutcome.timedOut ||
                                        replayOutcome.infraFailure ||
                                        (replayOutcome.exitCode != 0 && replayOutcome.failedTests.isEmpty() && !replayOutcome.compilationFailed)
                                    ) {
                                        runAfterAbnormalExitHook(
                                            command = options.afterAbnormalExit,
                                            workingDir = project.rootDir,
                                            reason = if (replayOutcome.timedOut) "replay-timeout" else "replay-abnormal-exit",
                                            candidateId = cand.id,
                                            lastTest = null,
                                            warnings = warnings,
                                        )
                                    } else if (replayOutcome.failedTests.isNotEmpty() && telemetry.hasTelemetry && !telemetry.activated) {
                                        workerDiagCollector.record("unactivated-failure", replayOutcome.failedTests.firstOrNull(), cand.id, null, cand.file, cand.span.startLine)
                                    }
                                    if (replayOutcome.timedOut || replayOutcome.infraFailure || (replayOutcome.failed && !replayOutcome.compilationFailed)) {
                                        val trialOutcome = when {
                                            replayOutcome.timedOut -> if (replayOutcome.forcedKill) "forced-kill" else "timeout"
                                            replayOutcome.infraFailure || replayOutcome.failedTests.isEmpty() || !telemetry.hasTelemetry -> "abnormal-exit"
                                            telemetry.hasTelemetry && !telemetry.activated -> "unactivated-failure"
                                            else -> "killed"
                                        }
                                        runAfterFailedTrialHook(
                                            command = options.afterFailedTrial,
                                            workingDir = project.rootDir,
                                            outcome = trialOutcome,
                                            candidateId = cand.id,
                                            lastTest = replayOutcome.failedTests.firstOrNull(),
                                            warnings = warnings,
                                        )
                                    }
                                    val cachedKt = if (options.verifyWitnesses || options.suggestAssertions) {
                                        val src = sourceTextByRel[cand.file].orEmpty()
                                        parsedKtFiles.computeIfAbsent(cand.file) {
                                            runCatching { KotlinPsiParser.parse(cand.file.substringAfterLast('/'), src) }.getOrNull()
                                        }
                                    } else null
                                    val replayed = classifyProbeReplay(
                                        cand = cand,
                                        obs = obs,
                                        constraint = constraint,
                                        outcome = replayOutcome,
                                        telemetry = telemetry,
                                        baselineInventory = baselineInventory,
                                        legacyInventory = legacyInventory,
                                        inBaseline = inBaseline,
                                        sourceText = sourceTextByRel[cand.file].orEmpty(),
                                        options = replayOptions,
                                        parsedFile = cachedKt,
                                        testTask = project.defaultTestTask,
                                    )
                                    // A different fork may have reported the limit before the build failed.
                                    if (telemetry.limitExceeded && telemetry.activated && !replayOutcome.timedOut &&
                                        !replayed.status.isIncomplete
                                    ) {
                                        TrialResult(replayed.copy(
                                            status = if (options.failOnTimeout) FindingStatus.TIMEOUT else FindingStatus.KILLED, timedOut = true, suppression = null,
                                            detail = "Replay hit limit exceeded", deterministicTimeout = true,
                                        ), deterministicTimeout = true)
                                    } else TrialResult(replayed, gradleTimeoutPhase(replayOutcome))
                                }
                            }

                            if (!finding.status.isIncomplete && auditBudget.getAndDecrement() > 0) {
                                auditRunCounter.incrementAndGet()
                                options.partialCollector?.recordAudit()
                                auditSlots.acquire()
                                options.progressCallback?.invoke("Auditing ${cand.file}:${cand.span.startLine} (${cand.rule})...")
                                val audited = try {
                                    recheckGate.evaluate {
                                        evaluateSourceCandidate(
                                            cand = cand,
                                            sourceTextByRel = sourceTextByRel,
                                            project = project,
                                            options = sourceOptions(),
                                            baselineInventory = baselineInventory,
                                            legacyInventory = legacyInventory,
                                            baselineMatcher = baselineMatcher,
                                            warnings = warnings,
                                        )
                                    }
                                } finally {
                                    auditSlots.release()
                                    options.progressCallback?.invoke("Audit complete")
                                }
                                metrics.auditResult(audited.status)
                                if (audited.status == FindingStatus.TIMEOUT) {
                                    finding = audited
                                } else if (auditDisagrees(finding.status, audited.status)) {
                                    finding = finding.copy(
                                        status = FindingStatus.AUDIT_DISAGREEMENT,
                                        suppression = null,
                                        detail = "Probe verdict (${finding.status.jsonName}) disagreed with source verdict (${audited.status.jsonName})",
                                    )
                                } else if (!audited.status.isIncomplete) {
                                    auditMatched.incrementAndGet()
                                    options.partialCollector?.recordAuditMatch()
                                }
                            }

                            val done = probeDoneCounter.incrementAndGet()
                            options.partialCollector?.record(finding)
                            if (observationsComplete) journal?.append(finding)
                            options.progressCallback?.invoke("Wave $waveNum [$done/${waveCandidates.size}]: ${cand.file}:${cand.span.startLine} (${cand.rule}) -> ${finding.status.jsonName}")
                            finding
                        }
                    }

                    val results = arrayOfNulls<Finding>(representatives.size)
                    fun evaluate(indices: List<Int>) {
                        if (indices.isEmpty()) return
                        val tasks = indices.map { probeTasks[it] }
                        val values = probeExecutor?.invokeAll(tasks)?.map { it.get() } ?: tasks.map { it.call() }
                        indices.forEachIndexed { pos, index -> results[index] = values[pos] }
                    }
                    val shared = mutableMapOf<Int, Int>()
                    try {
                        val deferred = siblings.values.flatten().toSet()
                        evaluate(representatives.indices.filterNot { it in deferred })
                        for ((head, batch) in siblings) {
                            val proof = proofs[head] ?: continue
                            batch.forEachIndexed { bit, index ->
                                if (proof.canShareShadow(results[head]!!.status, bit)) shared[index] = head
                            }
                        }
                        evaluate(deferred.filterNot { it in shared })
                    } finally {
                        probeExecutor?.stopAndAwait()
                    }

                    for (index in representatives.indices) {
                        val f = results[shared[index] ?: index]!!
                        if (index !in shared) {
                            findings.add(f)
                            options.partialCollector?.record(f)
                        }
                        for (cand in if (index in shared) groups[index] else groups[index].drop(1)) {
                            val spec = cand.probeSpec!!
                            val obs = observations[spec.siteId]
                            val comparison = buildComparisonInfo(spec)
                            val (interval, input) = if (obs == null) null to null else
                                computeGapDetails(spec, obs, DomainConstraint.fromTag(spec.constraintTag))
                            val suggestion = if (options.verifyWitnesses || options.suggestAssertions) {
                                WitnessSynthesizer.suggestForComparison(sourceTextByRel[cand.file].orEmpty(), cand, input, parsedKtFiles[cand.file])
                            } else null
                            val equivalent = f.copy(
                                id = cand.id, rule = cand.rule, expression = cand.expression, mutation = cand.mutation,
                                replacement = cand.replacementText, mutantTag = cand.mutantTag ?: spec.mutantCode,
                                comparison = comparison, likelyEquivalentReason = cand.likelyEquivalentReason,
                                suppression = VerdictClassifier.applySuppression(f.status, cand.inlineSuppression,
                                    baselineMatcher.matches(cand, cand.comparison ?: comparison)),
                                thresholdInterval = interval.takeIf { f.status == FindingStatus.INPUT_GAP },
                                distinguishingInput = input?.toString(), suggestion = suggestion, ignoreSnippet = buildIgnoreSnippet(cand),
                            )
                            findings.add(equivalent)
                            avoidedCounter.incrementAndGet()
                            options.partialCollector?.recordAvoided()
                            options.partialCollector?.record(equivalent)
                            if (observationsComplete) journal?.append(equivalent)
                            val done = probeDoneCounter.incrementAndGet()
                            options.progressCallback?.invoke("Wave $waveNum [$done/${waveCandidates.size}]: ${cand.id} equivalent to ${f.id}")
                        }
                    }
                } finally {
                    workerPool?.close()
                    metrics.endPhase()
                }

                if (!useProbes) break
                remainingProbes = nextRemaining
            }

            mutationReplays += replayCounter.get()
            sourceRuns += sourceRunCounter.get()
            avoided += avoidedCounter.get()
            auditRuns += auditRunCounter.get()
        }
        } catch (e: BaselineFailureException) {
            throw e.withProjectKind(project.kind)
        }

        // 4. Evaluate source-only / non-probe candidates with reusable incremental snapshots & parallel workers
        val pendingSource = mutableListOf<MutationCandidate>()
        for (cand in resumedProbeCandidates + sourceCandidates) {
            val cached = resumedMap[cand.id]
            if (cached != null) {
                findings.add(refreshResumedFinding(cached, cand, baselineMatcher, options, sourceTextByRel, parsedKtFiles))
                resumed++
            } else {
                pendingSource.add(cand)
            }
        }
        if (pendingSource.isNotEmpty() && !hasBaselineTests) {
            val notice = "Baseline test task '${project.defaultTestTask}' executed 0 tests; specify --gradle-task :<test-module>:<testTask> if tests live in another module"
            warnings.add(notice)
            options.partialCollector?.recordWarning(notice)
            System.err.println("Warning: $notice")
            for (cand in pendingSource) {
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
                    detail = notice,
                )
                findings.add(f)
                options.partialCollector?.record(f)
            }
        } else if (pendingSource.isNotEmpty()) {
            metrics.beginPhase("source")
            if (pendingSource.size > 1) announceNotice(jobsPlan.sourceReplayNotice)
            val buckets = sourceBuckets(pendingSource, jobsPlan.sourceReplayJobs.coerceAtLeast(1))
            val workerSlots = buckets.size
            emitInitialEta(
                options = options,
                pendingCount = pendingSource.size,
                phaseLabel = "source-replay",
                parallelism = workerSlots,
                baselineDurationMs = lastBaselineTestDurationMs,
            )

            val srcExec = if (workerSlots > 1) Executors.newFixedThreadPool(workerSlots) else null
            val srcDoneCounter = AtomicInteger(0)
            val srcRunCounter = AtomicInteger(0)
            val srcTotal = pendingSource.size
            options.progressCallback?.invoke("Source [0/$srcTotal]: starting source replay")
            val queue = SourceWorkQueue(buckets)
            val bucketTasks = buckets.indices.map { worker ->
                Callable<List<Finding>> {
                    val out = mutableListOf<Finding>()
                    val workspace = campaignSnapshot(project, options, role = "source")
                    workspace.use { snap ->
                        val runner = GradleTestRunner(
                            snapshotDir = snap.snapshotDir,
                            gradleExecutable = project.gradleExecutable,
                            testTask = project.defaultTestTask,
                            testFilter = options.testFilter,
                            noDaemon = options.noDaemon,
                            killGraceSeconds = options.killGraceSeconds,
                            jvmArgs = options.jvmArgs,
                        )
                        val work = generateSequence { queue.take(worker) }.flatten()
                        for (cand in work) {
                            val f = recheckGate.evaluate {
                                srcRunCounter.incrementAndGet()
                                options.partialCollector?.recordSourceRun()
                                evaluateSourceCandidateInSnapshot(
                                    cand = cand,
                                    sourceTextByRel = sourceTextByRel,
                                    snap = snap,
                                    runner = runner,
                                    options = sourceOptions(),
                                    baselineInventory = baselineInventory,
                                    legacyInventory = legacyInventory,
                                    baselineMatcher = baselineMatcher,
                                    warnings = warnings,
                                )
                            }
                            val done = srcDoneCounter.incrementAndGet()
                            options.partialCollector?.record(f)
                            journal?.append(f)
                            options.progressCallback?.invoke("Source [$done/$srcTotal]: ${cand.file}:${cand.span.startLine} (${cand.rule}) -> ${f.status.jsonName}")
                            out.add(f)
                        }
                    }
                    out
                }
            }

            val allSourceFindings = if (srcExec != null) {
                try {
                    srcExec.invokeAll(bucketTasks).flatMap { it.get() }
                } finally {
                    srcExec.stopAndAwait()
                }
            } else {
                bucketTasks.flatMap { it.call() }
            }

            sourceRuns += srcRunCounter.get()
            findings.addAll(allSourceFindings)
            metrics.endPhase()
        }

        val sortedFindings = findings.sortedWith(
            compareBy({ it.file }, { it.line }, { it.column }, { it.rule }, { it.mutation }, { it.id }),
        )
        warnings.addAll(collectOverbroadSuppressionWarnings(candidates, sortedFindings))
        val distinctSites = candidates.map { "${it.file}:${it.span.startOffset}:${it.span.endOffset}" }.toSet().size
        val counts = VerdictClassifier.buildCounts(
            sites = distinctSites,
            findings = sortedFindings,
            mutationReplays = mutationReplays,
            sourceRuns = sourceRuns,
            avoided = avoided,
            auditRuns = auditRuns,
            auditMatched = auditMatched.get(),
            resumed = resumed,
            sourceFallbackReasons = sourceFallbackReasons,
            skippedPriorReport = skippedPriorReport,
        )
        enforceRequireReached(options, counts)
        emptyAuditNotice(options.auditCount, auditRuns)?.let(warnings::add)
        val report = CampaignReport(
            profile = options.profile,
            capabilities = capabilities,
            exitCode = CampaignReport.computeExitCode(counts, options.ignoreLikelyEquivalent, options.failOnGaps),
            ignoresLikelyEquivalent = options.ignoreLikelyEquivalent,
            counts = counts,
            findings = sortedFindings,
            baselineApplied = baselineLabel,
            warnings = warnings.takeIf { it.isNotEmpty() },
        )
        options.writeBaselineFile?.let {
            writeBaselineWithNotice(it, report, candidates.map { c -> c.id }.toSet(), project, options, baselineMatcher.migratedLegacyIds())
        }
        return metrics.finish(report)
    }

    /**
     * 1-build Android E2E (Instrumented / Espresso / Compose UI Test) campaign:
     * builds and installs instrumented app + androidTest APKs ONCE, runs on-device trace via
     * `adb shell am instrument`, prunes observation-equivalent mutants at zero E2E cost,
     * and replays remaining mutants in parallel across connected emulators/devices without rebuilding APKs.
     */
    private fun runAndroidE2ECampaign(
        metrics: CampaignMetrics,
        project: DiscoveredProject,
        candidates: List<MutationCandidate>,
        probeCandidates: List<MutationCandidate>,
        sourceTextByRel: Map<String, String>,
        baselineMatcher: BaselineMatcher,
        capabilities: ReportCapabilities,
        journal: CheckpointJournal?,
        resumedMap: Map<String, Finding>,
        warnings: CopyOnWriteArrayList<String>,
        options: CampaignOptions,
        skippedPriorReport: Int = 0,
    ): CampaignReport {
        metrics.skipReason = "Android E2E"
        metrics.beginPhase()
        val adb = adbExecutable()
        val devices = options.androidDevices.ifEmpty {
            tmt.kotlin.runner.AndroidE2ERunner.detectConnectedDevices(adb)
        }.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        require(devices.isNotEmpty()) {
            "No connected Android devices or emulators found via '$adb devices'. Start an emulator or pass --device <SERIAL>."
        }

        val e2eRunner = tmt.kotlin.runner.AndroidE2ERunner(
            adbExecutable = adb,
            devices = devices,
            killGraceSeconds = options.killGraceSeconds,
        )
        val findings = mutableListOf<Finding>()
        val replayCounter = AtomicInteger(0)
        val avoidedCounter = AtomicInteger(0)
        val resumedCounter = AtomicInteger(0)

        val snapshot = campaignSnapshot(project, options)

        snapshot.use { snap ->
            val gradleRunner = GradleTestRunner(
                snapshotDir = snap.snapshotDir,
                gradleExecutable = project.gradleExecutable,
                testTask = project.defaultTestTask,
                testFilter = options.testFilter,
                noDaemon = options.noDaemon,
                killGraceSeconds = options.killGraceSeconds,
            )

            // 1. Instrument Wave 1 probe sites + inject runtime (without JVM worker) & androidTest RunListener
            val instrumentedSiteIds = mutableSetOf<Int>()
            val instrumentedByFile = mutableMapOf<String, InstrumentedSource>()
            fun instrumentProbes(probes: List<MutationCandidate>) {
                instrumentedSiteIds.clear()
                instrumentedByFile.clear()
                val byFile = probes.groupBy { it.file }
                for (rel in probeCandidates.map { it.file }.distinct()) {
                    val originalText = sourceTextByRel[rel] ?: continue
                    val instrumented = ProbeInstrumenter.instrument(originalText, byFile[rel].orEmpty())
                    snap.fileFor(rel).writeText(instrumented.text)
                    instrumentedSiteIds.addAll(instrumented.siteIds)
                    instrumentedByFile[rel] = instrumented
                }
            }
            instrumentProbes(probeCandidates)
            val runtimeRoots = instrumentedByFile.keys.map { inferSourceRootForRelPath(it, project) }.distinct()
            val firstRoot = assignRuntimeSourceRoots(runtimeRoots).values.firstOrNull()
                ?: project.rootDir.toPath().relativize(project.mainSourceRoot.toPath()).toString().replace('\\', '/')
            val rtFile = snap.fileFor("$firstRoot/tmt_runtime/__TmtKotlinRuntime__.kt")
            rtFile.parentFile?.mkdirs()
            rtFile.writeText(ProbeInstrumenter.generateRuntimeSource(includeWorker = false))

            // Inject Android JUnit4 RunListener into androidTest source root
            val moduleRelPrefix = options.modulePath?.trim()?.removePrefix(":")?.replace(':', '/')?.takeIf { it.isNotEmpty() }
            val androidTestDir = if (moduleRelPrefix != null) "$moduleRelPrefix/src/androidTest/kotlin" else "src/androidTest/kotlin"
            val listenerFile = snap.fileFor("$androidTestDir/tmt_runtime/__TmtAndroidRunListener__.kt")
            listenerFile.parentFile?.mkdirs()
            listenerFile.writeText(ProbeInstrumenter.generateAndroidRunListenerSource())

            // 2. Single APK build & parallel device install
            options.progressCallback?.invoke("Building instrumented Android E2E APKs (1 build)...")
            val apkBuildStart = System.nanoTime()
            val nonViableIds = mutableSetOf<String>()
            fun buildApks(): tmt.kotlin.runner.AndroidE2EConfig {
                var probes = probeCandidates
                var retries = 0
                val notices = mutableListOf<String>()
                while (true) {
                    try {
                        val config = gradleRunner.buildAndroidE2EApks(
                            modulePath = options.modulePath,
                            variant = options.androidVariant,
                            explicitRunner = options.androidRunner,
                            timeoutSeconds = options.buildTimeoutSeconds,
                        )
                        // Only now are the probes known to be the cause, not the project itself.
                        warnings.addAll(notices)
                        notices.forEach { options.partialCollector?.recordWarning(it) }
                        return config
                    } catch (ex: tmt.kotlin.runner.AndroidE2EExecutionException) {
                        val (failed, _) = partitionFailedProbes(
                            ex.buildOutput, instrumentedByFile, probes.filter { it.probeSpec!!.siteId in instrumentedSiteIds },
                            isolateSites = retries < MAX_PROBE_COMPILE_RETRIES,
                        )
                        // Without a Kotlin compiler error the build itself is broken, with or without probes.
                        val firstError = firstCompileErrorLine(ex.buildOutput, "", snap.snapshotDir)
                        // Once all probes are gone, the original source itself does not compile.
                        if (ex.timedOut || firstError == null || failed.isEmpty()) throw ex
                        retries++
                        val nonViableSites = ProbeCompileErrors.nonViableSites(ex.buildOutput, instrumentedByFile)
                        val (nonViable, skipped) = failed.partition { it.probeSpec!!.siteId in nonViableSites }
                        nonViableIds.addAll(nonViable.map { it.id })
                        if (skipped.isNotEmpty()) {
                            notices.add("Probe instrumentation failed to compile; ${skipped.size} candidate(s) are left out of the Android E2E APK. First compiler error: $firstError")
                        }
                        options.progressCallback?.invoke("Rebuilding instrumented Android E2E APKs without ${failed.size} probe(s) that do not compile...")
                        val removed = failed.map { it.id }.toSet()
                        probes = probes.filter { it.id !in removed }
                        instrumentProbes(probes)
                    }
                }
            }
            val e2eConfig = try {
                buildApks()
            } catch (ex: Throwable) {
                val buildMs = (System.nanoTime() - apkBuildStart) / 1_000_000L
                val isTimeout = (ex as? tmt.kotlin.runner.AndroidE2EExecutionException)?.timedOut == true
                val msg = "Android E2E APK build failed (${formatDurationSec(buildMs)}): ${ex.message ?: ex.toString()}"
                throw BaselineFailureException(
                    info = BaselineFailureInfo(
                        task = "androidE2E:assemble",
                        timedOut = isTimeout,
                        durationMs = buildMs,
                        message = msg,
                    ),
                    verboseOutput = ex.message.orEmpty(),
                    warnings = warnings.toList(),
                )
            }
            options.progressCallback?.invoke("Installing APKs on ${devices.size} device(s): ${devices.joinToString(", ")}...")
            val apkInstallStart = System.nanoTime()
            try {
                e2eRunner.installApksOnAllDevices(e2eConfig, timeoutSeconds = options.buildTimeoutSeconds)
            } catch (ex: Throwable) {
                val installMs = (System.nanoTime() - apkInstallStart) / 1_000_000L
                val isTimeout = (ex as? tmt.kotlin.runner.AndroidE2EExecutionException)?.timedOut == true
                val msg = "Android E2E APK installation failed (${formatDurationSec(installMs)}): ${ex.message ?: ex.toString()}"
                throw BaselineFailureException(
                    info = BaselineFailureInfo(
                        task = "androidE2E:install",
                        timedOut = isTimeout,
                        durationMs = installMs,
                        message = msg,
                    ),
                    verboseOutput = ex.message.orEmpty(),
                    warnings = warnings.toList(),
                )
            }

            // 3. Baseline E2E trace
            options.progressCallback?.invoke("Running Android E2E baseline trace on device...")
            val e2eTraceStart = System.nanoTime()
            val (traceRes, observations) = e2eRunner.runTrace(
                config = e2eConfig,
                testClassFilter = options.testFilter,
                clearData = options.androidClearData,
                timeoutSeconds = options.buildTimeoutSeconds,
            )
            val e2eTraceMs = (System.nanoTime() - e2eTraceStart) / 1_000_000L
            if (traceRes.clearDataFailed || traceRes.clearDataTimedOut) {
                runAfterAbnormalExitHook(
                    command = options.afterAbnormalExit,
                    workingDir = project.rootDir,
                    reason = if (traceRes.clearDataTimedOut) "android-e2e-baseline-clear-data-timeout" else "android-e2e-baseline-clear-data-failed",
                    candidateId = null,
                    lastTest = null,
                    warnings = warnings,
                )
                val msg = formatAndroidE2EClearDataDetail(
                    clearDataTimedOut = traceRes.clearDataTimedOut,
                    clearDataMs = traceRes.clearDataMs,
                    exitCode = traceRes.exitCode,
                    killGraceSeconds = options.killGraceSeconds,
                    forcedKill = traceRes.forcedKill,
                    stage = "baseline trace",
                )
                throw BaselineFailureException(
                    info = BaselineFailureInfo(
                        task = "androidE2E:clear_data",
                        timedOut = traceRes.clearDataTimedOut,
                        durationMs = e2eTraceMs,
                        message = msg,
                    ),
                    verboseOutput = traceRes.rawOutput,
                    warnings = warnings.toList(),
                )
            }
            if (traceRes.timedOut) {
                runAfterAbnormalExitHook(
                    command = options.afterAbnormalExit,
                    workingDir = project.rootDir,
                    reason = "android-e2e-baseline-timeout",
                    candidateId = null,
                    lastTest = null,
                    warnings = warnings,
                )
                val excerpt = formatConciseFailureExcerpt(traceRes.rawOutput, "")
                val suffix = if (excerpt.isNotEmpty()) "\n$excerpt" else ""
                val msg = "Android E2E baseline trace timed out: androidE2E " +
                    "(>${options.buildTimeoutSeconds}s, timed out; increase with --build-timeout <SEC> or build_timeout in .tmt.toml).$suffix"
                throw BaselineFailureException(
                    info = BaselineFailureInfo(
                        task = "androidE2E",
                        timedOut = true,
                        durationMs = e2eTraceMs,
                        message = msg,
                    ),
                    verboseOutput = traceRes.rawOutput,
                    warnings = warnings.toList(),
                )
            }
            if (!traceRes.passed || !traceRes.doneMarkerSeen || traceRes.traceFetchError != null) {
                val excerpt = formatConciseFailureExcerpt(traceRes.rawOutput, "")
                val suffix = if (excerpt.isNotEmpty()) "\n$excerpt" else ""
                val fetchDetail = traceRes.traceFetchError?.let { ", traceFetchError=$it" }.orEmpty()
                val msg = "Android E2E baseline trace failed or incomplete " +
                    "(${formatDurationSec(e2eTraceMs)}, passed=${traceRes.passed}, doneMarker=${traceRes.doneMarkerSeen}$fetchDetail).$suffix"
                throw BaselineFailureException(
                    info = BaselineFailureInfo(
                        task = "androidE2E",
                        timedOut = false,
                        durationMs = e2eTraceMs,
                        message = msg,
                    ),
                    verboseOutput = traceRes.rawOutput,
                    warnings = warnings.toList(),
                )
            }

            metrics.endPhase()
            metrics.beginPhase("probe")
            // 4. Evaluate candidates: prune observation-equivalent at 0 E2E cost; replay remaining in parallel across devices
            // A cached verdict may share its site with a different mutant still awaiting replay.
            val (e2eCandidates, notOnApk) = candidates.partition {
                it.id !in resumedMap && it.probeSpec != null && it.probeSpec.siteId in instrumentedSiteIds
            }
            for (c in notOnApk) {
                val cached = resumedMap[c.id]
                if (cached != null) {
                    resumedCounter.incrementAndGet()
                    findings.add(refreshResumedFinding(cached, c, baselineMatcher, options, sourceTextByRel, null))
                    continue
                }
                val skippedFinding = if (c.id in nonViableIds) nonViableFinding(c) else Finding(
                    id = c.id,
                    status = FindingStatus.NOT_EVALUATED,
                    evidence = EvidenceTag.STATIC,
                    file = c.file,
                    line = c.span.startLine,
                    column = c.span.startColumn,
                    endLine = c.span.endLine,
                    endColumn = c.span.endColumn,
                    rule = c.rule,
                    expression = c.expression,
                    mutation = c.mutation,
                    detail = "Skipped in 1-build Android E2E mode (not probeable in shared APK)",
                )
                findings.add(skippedFinding)
                options.partialCollector?.record(skippedFinding)
                if (skippedFinding.status == FindingStatus.NON_VIABLE) journal?.append(skippedFinding)
            }

            val pendingE2eReplays = e2eCandidates.count { cand ->
                val spec = cand.probeSpec ?: return@count false
                val obs = observations[spec.siteId]
                if (obs == null || obs.hitCount == 0L) return@count false
                val canPrune = (options.profile == MutationProfile.TARGETED || options.profile == MutationProfile.FULL) &&
                    !options.verifySurvivors &&
                    isObservationEquivalent(spec, obs)
                !canPrune
            }
            emitInitialEta(
                options = options,
                pendingCount = pendingE2eReplays,
                phaseLabel = "android-e2e",
                parallelism = devices.size,
                parallelismLabel = "devices",
                baselineDurationMs = e2eTraceMs,
            )
            val deviceExec = if (devices.size > 1 && e2eCandidates.size > 1) Executors.newFixedThreadPool(devices.size) else null
            val doneCounter = AtomicInteger(0)
            options.progressCallback?.invoke("Android E2E [0/${e2eCandidates.size}]: starting device replay")
            val recheckGate = createRecheckGate(options)
            val tasks = e2eCandidates.map { cand ->
                Callable<Finding> {
                    val spec = cand.probeSpec!!
                    val obs = observations[spec.siteId]
                    val constraint = DomainConstraint.fromTag(spec.constraintTag)

                    val f: Finding = if (obs == null || obs.hitCount == 0L) {
                        Finding(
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
                    } else if ((options.profile == MutationProfile.TARGETED || options.profile == MutationProfile.FULL) &&
                        !options.verifySurvivors &&
                        isObservationEquivalent(spec, obs)
                    ) {
                        avoidedCounter.incrementAndGet()
                        options.partialCollector?.recordAvoided()
                        val inBaseline = baselineMatcher.matches(cand, cand.comparison ?: buildComparisonInfo(spec))
                        val (interval, distinguishing) = computeGapDetails(spec, obs, constraint)
                        val suppression = VerdictClassifier.applySuppression(FindingStatus.INPUT_GAP, cand.inlineSuppression, inBaseline)
                        Finding(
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
                            replacement = cand.replacementText,
                            mutantTag = cand.mutantTag ?: spec.mutantCode,
                            comparison = buildComparisonInfo(spec),
                            suppression = suppression,
                            thresholdInterval = interval,
                            distinguishingInput = distinguishing?.toString(),
                            observedTests = obs.observedTests,
                            likelyEquivalentReason = cand.likelyEquivalentReason,
                            ignoreSnippet = buildIgnoreSnippet(cand),
                        )
                    } else {
                        val classFilter = options.testFilter ?: obs.observedTestClasses.takeIf { !obs.hasUnattributedHit && it.isNotEmpty() }?.joinToString(",")
                        // Another device may be slower or fail for its own reasons, so a recheck stays on the first one.
                        var firstSerial: String? = null
                        recheckGate.evaluate {
                            val r = e2eRunner.runReplay(
                                config = e2eConfig,
                                siteId = spec.siteId,
                                mutantSpec = spec.mutantCode,
                                testClassFilter = classFilter,
                                clearData = options.androidClearData,
                                timeoutSeconds = options.timeoutSeconds,
                                pinnedSerial = firstSerial,
                                onPostReplay = { serial, res ->
                                    firstSerial = serial
                                    val extraEnv = mapOf("TMT_ANDROID_SERIAL" to serial)
                                    when {
                                        res.clearDataTimedOut || res.clearDataFailed -> {
                                            runAfterAbnormalExitHook(
                                                command = options.afterAbnormalExit,
                                                workingDir = project.rootDir,
                                                reason = if (res.clearDataTimedOut) "android-e2e-clear-data-timeout" else "android-e2e-clear-data-failed",
                                                candidateId = cand.id,
                                                lastTest = null,
                                                warnings = warnings,
                                                extraEnv = extraEnv,
                                            )
                                            runAfterFailedTrialHook(
                                                command = options.afterFailedTrial,
                                                workingDir = project.rootDir,
                                                outcome = if (res.clearDataTimedOut) "timeout" else "abnormal-exit",
                                                candidateId = cand.id,
                                                lastTest = null,
                                                warnings = warnings,
                                                extraEnv = extraEnv,
                                            )
                                        }
                                        res.timedOut -> {
                                            runAfterAbnormalExitHook(
                                                command = options.afterAbnormalExit,
                                                workingDir = project.rootDir,
                                                reason = if (res.forcedKill) "android-e2e-forced-kill" else "android-e2e-timeout",
                                                candidateId = cand.id,
                                                lastTest = null,
                                                warnings = warnings,
                                                extraEnv = extraEnv,
                                            )
                                            runAfterFailedTrialHook(
                                                command = options.afterFailedTrial,
                                                workingDir = project.rootDir,
                                                outcome = if (res.forcedKill) "forced-kill" else "timeout",
                                                candidateId = cand.id,
                                                lastTest = null,
                                                warnings = warnings,
                                                extraEnv = extraEnv,
                                            )
                                        }
                                        !res.doneMarkerSeen -> {
                                            runAfterAbnormalExitHook(
                                                command = options.afterAbnormalExit,
                                                workingDir = project.rootDir,
                                                reason = "android-e2e-abnormal-exit",
                                                candidateId = cand.id,
                                                lastTest = null,
                                                warnings = warnings,
                                                extraEnv = extraEnv,
                                            )
                                            runAfterFailedTrialHook(
                                                command = options.afterFailedTrial,
                                                workingDir = project.rootDir,
                                                outcome = "abnormal-exit",
                                                candidateId = cand.id,
                                                lastTest = null,
                                                warnings = warnings,
                                                extraEnv = extraEnv,
                                            )
                                        }
                                        res.failed -> {
                                            runAfterFailedTrialHook(
                                                command = options.afterFailedTrial,
                                                workingDir = project.rootDir,
                                                outcome = if (res.activated) "killed" else "unactivated-failure",
                                                candidateId = cand.id,
                                                lastTest = null,
                                                warnings = warnings,
                                                extraEnv = extraEnv,
                                            )
                                        }
                                    }
                                },
                            )
                            replayCounter.incrementAndGet()
                            options.partialCollector?.recordReplay()
                            classifyAndroidReplay(
                                cand = cand,
                                obs = obs,
                                constraint = constraint,
                                r = r,
                                inBaseline = { baselineMatcher.matches(cand, cand.comparison ?: buildComparisonInfo(spec)) },
                                options = options,
                            )
                        }
                    }
                    val done = doneCounter.incrementAndGet()
                    options.partialCollector?.record(f)
                    journal?.append(f)
                    options.progressCallback?.invoke("Android E2E [$done/${e2eCandidates.size}]: ${cand.file}:${cand.span.startLine} -> ${f.status.jsonName}")
                    f
                }
            }

            val results = if (deviceExec != null) {
                try {
                    deviceExec.invokeAll(tasks).map { it.get() }
                } finally {
                    deviceExec.stopAndAwait()
                }
            } else {
                tasks.map { it.call() }
            }
            metrics.endPhase()
            for (f in results) {
                findings.add(f)
            }
        }

        val sortedFindings = findings.sortedWith(
            compareBy({ it.file }, { it.line }, { it.column }, { it.rule }, { it.mutation }, { it.id }),
        )
        warnings.addAll(collectOverbroadSuppressionWarnings(candidates, sortedFindings))
        val distinctSites = candidates.map { "${it.file}:${it.span.startOffset}:${it.span.endOffset}" }.toSet().size
        val counts = VerdictClassifier.buildCounts(
            sites = distinctSites,
            findings = sortedFindings,
            mutationReplays = replayCounter.get(),
            sourceRuns = 0,
            avoided = avoidedCounter.get(),
            auditRuns = 0,
            resumed = resumedCounter.get(),
            skippedPriorReport = skippedPriorReport,
        )
        enforceRequireReached(options, counts)
        val report = CampaignReport(
            profile = options.profile,
            capabilities = capabilities,
            exitCode = CampaignReport.computeExitCode(counts, options.ignoreLikelyEquivalent, options.failOnGaps),
            ignoresLikelyEquivalent = options.ignoreLikelyEquivalent,
            counts = counts,
            findings = sortedFindings,
            baselineApplied = options.baselineFile?.path,
            warnings = warnings.takeIf { it.isNotEmpty() },
        )
        options.writeBaselineFile?.let {
            writeBaselineWithNotice(it, report, candidates.map { c -> c.id }.toSet(), project, options, baselineMatcher.migratedLegacyIds())
        }
        return metrics.finish(report)
    }

    internal fun classifyAndroidReplay(
        cand: MutationCandidate,
        obs: SiteObservation,
        constraint: DomainConstraint,
        r: tmt.kotlin.runner.AndroidE2EInstrumentResult,
        inBaseline: () -> Boolean,
        options: CampaignOptions,
    ): TrialResult {
        val spec = cand.probeSpec!!
        val finding = when {
            r.clearDataFailed || r.clearDataTimedOut -> {
                val phaseDetail = formatAndroidE2EClearDataDetail(
                    clearDataTimedOut = r.clearDataTimedOut,
                    clearDataMs = r.clearDataMs,
                    exitCode = r.exitCode,
                    killGraceSeconds = options.killGraceSeconds,
                    forcedKill = r.forcedKill,
                )
                Finding(
                    id = cand.id,
                    status = if (r.clearDataTimedOut) FindingStatus.TIMEOUT else FindingStatus.ERROR,
                    evidence = EvidenceTag.REPLAYED,
                    file = cand.file,
                    line = cand.span.startLine,
                    column = cand.span.startColumn,
                    endLine = cand.span.endLine,
                    endColumn = cand.span.endColumn,
                    rule = cand.rule,
                    expression = cand.expression,
                    mutation = cand.mutation,
                    timedOut = r.clearDataTimedOut,
                    forcedKill = r.forcedKill,
                    detail = phaseDetail,
                )
            }
            r.timedOut -> {
                val phaseBreakdown = formatAndroidE2ETimeoutDetail(
                    timeoutSeconds = options.timeoutSeconds,
                    clearDataMs = r.clearDataMs,
                    instrumentMs = r.instrumentMs,
                    killGraceSeconds = options.killGraceSeconds,
                    forcedKill = r.forcedKill,
                )
                Finding(
                    id = cand.id,
                    status = if (options.failOnTimeout) FindingStatus.TIMEOUT else FindingStatus.KILLED,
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
                    forcedKill = r.forcedKill,
                    detail = phaseBreakdown,
                )
            }
            !r.doneMarkerSeen -> {
                Finding(
                    id = cand.id,
                    status = FindingStatus.ERROR,
                    evidence = EvidenceTag.REPLAYED,
                    file = cand.file,
                    line = cand.span.startLine,
                    column = cand.span.startColumn,
                    endLine = cand.span.endLine,
                    endColumn = cand.span.endColumn,
                    rule = cand.rule,
                    expression = cand.expression,
                    mutation = cand.mutation,
                    detail = "Android E2E telemetry completion marker missing (exit=${r.exitCode}; possible SIGKILL or adb disconnect)",
                )
            }
            !r.activated && (r.failed || obs.hitCount > 0) -> {
                Finding(
                    id = cand.id,
                    status = if (r.failed) FindingStatus.UNSTABLE else FindingStatus.INCOMPLETE,
                    evidence = EvidenceTag.REPLAYED,
                    file = cand.file,
                    line = cand.span.startLine,
                    column = cand.span.startColumn,
                    endLine = cand.span.endLine,
                    endColumn = cand.span.endColumn,
                    rule = cand.rule,
                    expression = cand.expression,
                    mutation = cand.mutation,
                    detail = if (r.failed) "Android E2E tests failed without activating the mutated site" else "Android E2E did not activate the reached site",
                )
            }
            r.failed -> {
                Finding(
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
            else -> {
                val (st, tests) = survivingReplay(cand, obs, r.infected, r.flippedTests)
                val (interval, distinguishing) = computeGapDetails(spec, obs, constraint)
                val suppression = VerdictClassifier.applySuppression(st, cand.inlineSuppression, inBaseline())
                Finding(
                    id = cand.id,
                    status = st,
                    evidence = EvidenceTag.REPLAYED,
                    file = cand.file,
                    line = cand.span.startLine,
                    column = cand.span.startColumn,
                    endLine = cand.span.endLine,
                    endColumn = cand.span.endColumn,
                    rule = cand.rule,
                    expression = cand.expression,
                    mutation = cand.mutation,
                    replacement = cand.replacementText,
                    mutantTag = cand.mutantTag ?: spec.mutantCode,
                    comparison = buildComparisonInfo(spec),
                    suppression = suppression,
                    thresholdInterval = if (st == FindingStatus.INPUT_GAP) interval else null,
                    distinguishingInput = distinguishing?.toString(),
                    observedTests = tests,
                    likelyEquivalentReason = cand.likelyEquivalentReason,
                    ignoreSnippet = buildIgnoreSnippet(cand),
                )
            }
        }
        val timeoutPhase = when {
            r.clearDataTimedOut -> TimeoutPhase.PREPARATION
            r.timedOut -> TimeoutPhase.TEST
            else -> null
        }
        return TrialResult(finding, timeoutPhase)
    }

    private fun inferSourceRootForRelPath(relPath: String, project: DiscoveredProject): String {
        val normalized = relPath.replace('\\', '/')
        for (m in SOURCE_ROOT_MARKERS) {
            val idx = normalized.indexOf(m)
            if (idx >= 0) {
                return normalized.substring(0, idx + m.length - 1)
            }
        }
        return project.rootDir.toPath().relativize(project.mainSourceRoot.toPath()).toString().replace('\\', '/')
    }

    internal fun enforceRequireReached(options: CampaignOptions, counts: ReportCounts) {
        if (counts.incomplete > 0 || !options.requireReached) return
        if (options.profile == MutationProfile.SOURCE_ONLY) {
            val provenNonTimeoutKills = counts.killed - counts.timedOut
            if (counts.sites > 0 && provenNonTimeoutKills <= 0) {
                throw IllegalStateException(
                    "0 of ${counts.sites} mutation candidate(s) were proven reached (non-timeout KILLED) by tests under --source-only (--require-reached); source-only mode cannot prove unkilled survivors, non-viable mutants, or timeouts were reached.",
                )
            }
            return
        }
        if (counts.mutantsRun == 0 && counts.unreached > 0) {
            throw IllegalStateException(
                "0 of ${counts.unreached} mutation candidate(s) were reached by tests (--require-reached).",
            )
        }
    }

    /**
     * A root run over JVM and KMP modules has no default task that runs all tests: `test` skips the KMP modules and
     * `jvmTest` the JVM modules, whose mutants would then be reported as UNREACHED. Instrumented E2E runs use neither.
     */
    internal fun requireSingleTestTask(project: DiscoveredProject, options: CampaignOptions) {
        if (!project.hasMixedJvmAndKmpModules || options.androidE2E) return
        if (options.modulePath != null || options.gradleTask != null) return
        throw IllegalArgumentException(
            "Mixed JVM and Kotlin Multiplatform build detected (${project.mixedModuleSummary}): no single default test task " +
                "runs the tests of both kinds. Pass --module <path> to analyze one module, " +
                "or --gradle-task <task> to choose the test task explicitly.",
        )
    }

    /**
     * Reused verdicts are only as trustworthy as the checkpoint they come from: stale ones would suppress the gaps of
     * the current campaign. `--report-only` takes every verdict from the checkpoint, other runs only the completed ones
     * among [CheckpointLoadResult.reusable].
     */
    internal fun requireBaselineWritableFrom(
        checkpoint: CheckpointLoadResult,
        candidates: List<MutationCandidate>,
        options: CampaignOptions,
    ) {
        if (options.writeBaselineFile == null || checkpoint.isContextVerified) return
        val reusable = checkpoint.reusable
        val reusesVerdicts = candidates.any { reusable[it.id]?.status?.isIncomplete == false }
        if (!options.reportOnly && !reusesVerdicts) return
        val reason = if (checkpoint.mismatchReasons.isEmpty()) {
            "it has no campaign context header, or was merged from checkpoints of different campaigns"
        } else {
            "its campaign context differs: ${checkpoint.mismatchReasons.joinToString(", ")}"
        }
        throw IllegalArgumentException(
            "Baseline '${options.writeBaselineFile.path}' was not modified: checkpoint '${options.checkpointFile?.path}' " +
                "cannot be verified for writing a baseline ($reason). " +
                "Delete it or pass a new --checkpoint file, then re-run the campaign without --report-only.",
        )
    }

    private fun writeBaselineWithNotice(
        file: File,
        report: CampaignReport,
        evaluatedIds: Set<String>,
        project: DiscoveredProject,
        options: CampaignOptions,
        migratedLegacyIds: Map<String, String> = emptyMap(),
    ) {
        // Only treat candidates that were actually reached and evaluated as eligible to remove
        // stale baseline entries; never drop UNREACHED entries unless --replace-baseline is set.
        val reachedEvaluatedIds = report.findings
            .filter { it.status != FindingStatus.UNREACHED && !it.status.isIncomplete }
            .map { it.id }
            .toSet()
        val scopedIds = if (evaluatedIds.isEmpty()) emptySet() else reachedEvaluatedIds
        val res = BaselineStore.writeIfCompleteDetailed(
            file = file,
            report = report,
            evaluatedCandidateIds = scopedIds,
            replace = options.replaceBaseline,
            projectName = project.projectName,
            modulePath = options.modulePath,
            migratedLegacyIds = migratedLegacyIds,
        )
        when {
            !res.written && res.skippedReason == "empty-scope" -> {
                System.err.println(
                    "Note: preserved existing baseline '${file.path}' (${res.keptCount} entries) because the selected scope had 0 candidates. " +
                        "Pass --replace-baseline to clear it explicitly.",
                )
            }
            !res.written && res.skippedReason == "incomplete" -> {
                System.err.println(
                    "Note: baseline '${file.path}' was not modified because ${report.counts.incomplete} verdict(s) were incomplete.",
                )
            }
            res.written -> {
                val keptPart = if (res.keptCount > 0) ", ${res.keptCount} out-of-scope kept" else ""
                val removedPart = if (res.removedCount > 0) ", ${res.removedCount} removed" else ""
                System.err.println("Baseline '${file.path}' updated: ${res.totalCount} total$keptPart$removedPart.")
            }
        }
    }

    // On POSIX, even closing a read-only copy of the journal can release our writer lock.
    private fun campaignSnapshot(project: DiscoveredProject, options: CampaignOptions, role: String = "probe"): WorkspaceSnapshot {
        val excludes = computeEffectiveCopyExcludes(project.rootDir, options)
        return if (options.useWarmWorkspace) WorkspaceSnapshot.acquireWarm(project.rootDir, excludes, role)
        else WorkspaceSnapshot.create(project.rootDir, excludes)
    }

    private fun computeEffectiveCopyExcludes(rootDir: File, options: CampaignOptions): List<String> {
        val rootPath = rootDir.canonicalFile.toPath()
        val extra = mutableListOf<String>()
        for (f in listOfNotNull(options.outputFileForExclude, options.checkpointFile, options.writeBaselineFile) + options.additionalOutputFiles) {
            val fp = runCatching { f.canonicalFile.toPath() }.getOrNull() ?: continue
            if (fp.startsWith(rootPath)) {
                val rel = rootPath.relativize(fp).toString().replace('\\', '/')
                if (rel.isNotEmpty()) extra.add(rel)
            }
        }
        return (options.copyExcludes + extra).distinct()
    }

    internal fun computeContextFingerprintAndComponents(
        project: DiscoveredProject,
        options: CampaignOptions,
        sourceTextByRel: Map<String, String>,
        envProvider: (String) -> String? = System::getenv,
    ): Pair<String, Map<String, String>> {
        val streamBuf = ByteArray(16 * 1024)
        fun updateString(d: MessageDigest, s: String) {
            d.update(s.toByteArray(Charsets.UTF_8))
            d.update(0)
        }
        fun hashFileStream(f: File): String {
            val fileDigest = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { ins ->
                while (true) {
                    val n = ins.read(streamBuf)
                    if (n <= 0) break
                    fileDigest.update(streamBuf, 0, n)
                }
            }
            return fileDigest.digest().joinToString("") { "%02x".format(it) }
        }
        fun hashStringDigest(s: String): String {
            val strDigest = MessageDigest.getInstance("SHA-256")
            strDigest.update(s.toByteArray(Charsets.UTF_8))
            return strDigest.digest().joinToString("") { "%02x".format(it) }
        }
        fun hashBlock(block: (MessageDigest) -> Unit): String {
            val d = MessageDigest.getInstance("SHA-256")
            block(d)
            return d.digest().take(8).joinToString("") { "%02x".format(it) }
        }

        val rootPath = project.rootDir.canonicalFile.toPath()
        val toolOutputRels = buildSet {
            for (f in listOfNotNull(options.outputFileForExclude, options.checkpointFile, options.writeBaselineFile) + options.additionalOutputFiles) {
                val fp = runCatching { f.canonicalFile.toPath() }.getOrNull() ?: continue
                if (fp.startsWith(rootPath)) {
                    val rel = rootPath.relativize(fp).toString().replace('\\', '/')
                    if (rel.isNotEmpty()) add(rel)
                }
            }
            options.writeBaselineFile?.let { bf ->
                val lockF = File(bf.absoluteFile.parentFile ?: File("."), ".${bf.name}.lock")
                val lp = runCatching { lockF.canonicalFile.toPath() }.getOrNull()
                if (lp != null && lp.startsWith(rootPath)) {
                    val rel = rootPath.relativize(lp).toString().replace('\\', '/')
                    if (rel.isNotEmpty()) add(rel)
                }
            }
        }
        val effectiveExcludes = computeEffectiveCopyExcludes(project.rootDir, options)
        fun isCopyExcludedPath(rel: String): Boolean =
            rel in toolOutputRels || WorkspaceSnapshot.matchesCopyExclude(rel, effectiveExcludes, project.rootDir)
        fun isCopyExcludedWithAncestors(rel: String): Boolean {
            if (isCopyExcludedPath(rel)) return true
            val parts = rel.split('/')
            var prefix = ""
            for (i in 0 until parts.size - 1) {
                prefix = if (prefix.isEmpty()) parts[i] else "$prefix/${parts[i]}"
                if (isCopyExcludedPath(prefix)) return true
            }
            return false
        }
        val moduleDirPaths = ProjectDiscovery.discoverModuleDirPaths(project.rootDir)
        val buildConfigNames = setOf(
            "build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts",
            "gradle.properties", "libs.versions.toml", "gradle.lockfile", "gradle-wrapper.properties",
        )
        val testRelSet = project.testSourceFiles.map {
            project.rootDir.toPath().relativize(it.toPath()).toString().replace('\\', '/')
        }.toSet()
        val sourcesHash = hashBlock { d ->
            // Hash all production sources under rootDir (not just --include filtered files) so edits to
            // transitive dependencies invalidate stale checkpoints.
            val allProdFiles = project.rootDir.walkTopDown()
                .onEnter { dir -> !ProjectDiscovery.isOmittedDirectory(dir, project.rootDir, moduleDirPaths) && !java.nio.file.Files.isSymbolicLink(dir.toPath()) }
                .filter { f ->
                    if (!f.isFile || java.nio.file.Files.isSymbolicLink(f.toPath())) return@filter false
                    if (f.extension != "kt" && f.extension != "java") return@filter false
                    val rel = project.rootDir.toPath().relativize(f.toPath()).toString().replace('\\', '/')
                    rel !in testRelSet && !rel.startsWith("buildSrc/") && !rel.startsWith("build-logic/")
                }
                .sortedBy { it.path }
                .toList()
            for (sf in allProdFiles) {
                val rel = project.rootDir.toPath().relativize(sf.toPath()).toString().replace('\\', '/')
                val cached = sourceTextByRel[rel]
                val digestHex = if (cached != null) hashStringDigest(cached) else hashFileStream(sf)
                updateString(d, "src:${rel.length}:$rel:$digestHex")
            }
        }
        val testsHash = hashBlock { d ->
            val allTestFiles = LinkedHashMap<String, File>()
            for (tf in project.testSourceFiles) {
                val rel = project.rootDir.toPath().relativize(tf.toPath()).toString().replace('\\', '/')
                if (!isCopyExcludedWithAncestors(rel)) {
                    allTestFiles[rel] = tf
                }
            }
            if (options.androidE2E) {
                project.rootDir.walkTopDown()
                    .onEnter { dir ->
                        if (dir == project.rootDir) return@onEnter true
                        if (ProjectDiscovery.isOmittedDirectory(dir, project.rootDir, moduleDirPaths) || java.nio.file.Files.isSymbolicLink(dir.toPath())) return@onEnter false
                        val dirRel = project.rootDir.toPath().relativize(dir.toPath()).toString().replace('\\', '/')
                        !isCopyExcludedPath(dirRel)
                    }
                    .filter { f ->
                        if (!f.isFile || java.nio.file.Files.isSymbolicLink(f.toPath())) return@filter false
                        if (f.extension != "kt" && f.extension != "java") return@filter false
                        val rel = project.rootDir.toPath().relativize(f.toPath()).toString().replace('\\', '/')
                        !isCopyExcludedPath(rel) && (rel.contains("/src/androidTest/") || rel.startsWith("src/androidTest/"))
                    }
                    .forEach { tf ->
                        val rel = project.rootDir.toPath().relativize(tf.toPath()).toString().replace('\\', '/')
                        allTestFiles[rel] = tf
                    }
            }
            for (rel in allTestFiles.keys.sorted()) {
                val digestHex = hashFileStream(allTestFiles[rel]!!)
                updateString(d, "test:${rel.length}:$rel:$digestHex")
            }
        }
        val resourcesHash = hashBlock { d ->
            project.rootDir.walkTopDown()
                .onEnter { dir ->
                    if (dir == project.rootDir) return@onEnter true
                    if (ProjectDiscovery.isOmittedDirectory(dir, project.rootDir, moduleDirPaths) || java.nio.file.Files.isSymbolicLink(dir.toPath())) return@onEnter false
                    val dirRel = project.rootDir.toPath().relativize(dir.toPath()).toString().replace('\\', '/')
                    !isCopyExcludedPath(dirRel)
                }
                .filter { f ->
                    if (!f.isFile || java.nio.file.Files.isSymbolicLink(f.toPath())) return@filter false
                    if (f.extension == "kt" || f.extension == "java") return@filter false
                    if (f.name in buildConfigNames) return@filter false
                    val rel = project.rootDir.toPath().relativize(f.toPath()).toString().replace('\\', '/')
                    if (!rel.contains('/') && f.name.startsWith(".tmt-")) return@filter false
                    if (isCopyExcludedPath(rel)) return@filter false
                    if ((rel.startsWith("buildSrc/") || rel.startsWith("build-logic/")) &&
                        (f.extension == "kts" || f.extension == "gradle")
                    ) {
                        return@filter false
                    }
                    true
                }
                .sortedBy { it.path }
                .forEach { rf ->
                    val rel = project.rootDir.toPath().relativize(rf.toPath()).toString().replace('\\', '/')
                    val digestHex = hashFileStream(rf)
                    updateString(d, "res:${rel.length}:$rel:$digestHex")
                }
        }
        val buildHash = hashBlock { d ->
            project.rootDir.walkTopDown()
                .onEnter { dir -> !ProjectDiscovery.isOmittedDirectory(dir, project.rootDir, moduleDirPaths) && !java.nio.file.Files.isSymbolicLink(dir.toPath()) }
                .filter { f ->
                    if (!f.isFile || java.nio.file.Files.isSymbolicLink(f.toPath())) return@filter false
                    if (f.name in buildConfigNames) return@filter true
                    val rel = project.rootDir.toPath().relativize(f.toPath()).toString().replace('\\', '/')
                    (rel.startsWith("buildSrc/") || rel.startsWith("build-logic/")) &&
                        (f.extension == "kt" || f.extension == "java" || f.extension == "kts" || f.extension == "gradle")
                }
                .sortedBy { it.path }
                .forEach { bf ->
                    val rel = project.rootDir.toPath().relativize(bf.toPath()).toString().replace('\\', '/')
                    val digestHex = hashFileStream(bf)
                    updateString(d, "build:${rel.length}:$rel:$digestHex")
                }
        }

        val jvmArgsHash = hashBlock { d ->
            for (arg in options.jvmArgs) {
                updateString(d, "${arg.length}:$arg")
            }
        }

        val components = linkedMapOf(
            "toolVersion" to CURRENT_TMT_VERSION,
            "verdictRules" to CHECKPOINT_COMPAT_VERSION,
            "runner" to (if (options.androidE2E) "android-e2e" else "jvm"),
            "profile" to options.profile.cliName,
            "module" to options.modulePath.orEmpty(),
            "task" to (if (options.androidE2E) "androidE2E:${options.androidVariant}" else project.defaultTestTask),
            "testFilter" to options.testFilter.orEmpty(),
            "jvmArgs" to jvmArgsHash,
            "timeout" to options.timeoutSeconds.toString(),
            "timeoutExplicit" to options.timeoutExplicit.toString(),
            "verifySurvivors" to options.verifySurvivors.toString(),
            "failOnTimeout" to options.failOnTimeout.toString(),
            "auditCount" to options.auditCount.toString(),
            "sources" to sourcesHash,
            "tests" to testsHash,
            "resources" to resourcesHash,
            "build" to buildHash,
        )
        if (options.checkpointFiles.isNotEmpty()) {
            val normalizedPatterns = options.checkpointFiles.map { it.replace('\\', '/').removePrefix("./") }
            val extraFilesHash = hashBlock { d ->
                project.rootDir.walkTopDown()
                    .onEnter { dir ->
                        if (dir == project.rootDir) return@onEnter true
                        if (ProjectDiscovery.isOmittedDirectory(dir, project.rootDir, moduleDirPaths) || java.nio.file.Files.isSymbolicLink(dir.toPath())) return@onEnter false
                        val dirRel = project.rootDir.toPath().relativize(dir.toPath()).toString().replace('\\', '/')
                        !isCopyExcludedPath(dirRel)
                    }
                    .filter { f ->
                        if (!f.isFile || java.nio.file.Files.isSymbolicLink(f.toPath())) return@filter false
                        val rel = project.rootDir.toPath().relativize(f.toPath()).toString().replace('\\', '/')
                        if (isCopyExcludedPath(rel)) return@filter false
                        normalizedPatterns.any { pat -> ProjectDiscovery.matchesPathFilter(rel, pat, project.rootDir) }
                    }
                    .sortedBy { it.path }
                    .forEach { ef ->
                        val rel = project.rootDir.toPath().relativize(ef.toPath()).toString().replace('\\', '/')
                        val digestHex = hashFileStream(ef)
                        updateString(d, "extra:${rel.length}:$rel:$digestHex")
                    }
            }
            components["checkpointFiles"] = extraFilesHash
        }
        if (options.checkpointEnv.isNotEmpty()) {
            val envHash = hashBlock { d ->
                for (name in options.checkpointEnv.distinct().sorted()) {
                    val value = envProvider(name)
                    if (value != null) {
                        updateString(d, "env:$name=1:${value.length}:$value")
                    } else {
                        updateString(d, "env:$name=0")
                    }
                }
            }
            components["checkpointEnv"] = envHash
        }
        if (options.androidE2E) {
            components["androidClearData"] = options.androidClearData.toString()
            components["androidRunner"] = options.androidRunner.orEmpty()
        }

        val digest = MessageDigest.getInstance("SHA-256")
        for ((k, v) in components) {
            digest.update("$k=$v".toByteArray(Charsets.UTF_8))
            digest.update(0)
        }
        val fp = digest.digest().take(16).joinToString("") { "%02x".format(it) }
        return fp to components
    }

    private fun createRecheckGate(options: CampaignOptions) = TimeoutRecheckGate { first ->
        options.progressCallback?.invoke("Rechecking timeout without parallel load: ${first.file}:${first.line} (${first.rule})...")
    }

    private fun evaluateSourceCandidate(
        cand: MutationCandidate,
        sourceTextByRel: Map<String, String>,
        project: DiscoveredProject,
        options: CampaignOptions,
        baselineInventory: Set<String>,
        legacyInventory: Set<String>?,
        baselineMatcher: BaselineMatcher,
        warnings: MutableList<String>? = null,
    ): TrialResult {
        val workspace = campaignSnapshot(project, options, role = "audit")
        workspace.use { snap ->
            val runner = GradleTestRunner(
                snapshotDir = snap.snapshotDir,
                gradleExecutable = project.gradleExecutable,
                testTask = project.defaultTestTask,
                testFilter = options.testFilter,
                noDaemon = options.noDaemon,
                killGraceSeconds = options.killGraceSeconds,
                jvmArgs = options.jvmArgs,
            )
            return evaluateSourceCandidateInSnapshot(
                cand = cand,
                sourceTextByRel = sourceTextByRel,
                snap = snap,
                runner = runner,
                options = options,
                baselineInventory = baselineInventory,
                legacyInventory = legacyInventory,
                baselineMatcher = baselineMatcher,
                warnings = warnings,
            )
        }
    }

    private fun evaluateSourceCandidateInSnapshot(
        cand: MutationCandidate,
        sourceTextByRel: Map<String, String>,
        snap: WorkspaceSnapshot,
        runner: GradleTestRunner,
        options: CampaignOptions,
        baselineInventory: Set<String>,
        legacyInventory: Set<String>?,
        baselineMatcher: BaselineMatcher,
        warnings: MutableList<String>? = null,
    ): TrialResult {
        val originalText = sourceTextByRel[cand.file]
            ?: return TrialResult(Finding(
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
            ))

        val mutatedText = ProbeInstrumenter.applySourceEdit(originalText, cand.span, cand.replacementText)
        val inBaseline = baselineMatcher.matches(cand, cand.comparison ?: buildComparisonInfo(cand.probeSpec))
        val targetFile = snap.fileFor(cand.file)

        try {
            targetFile.writeText(mutatedText)
            val outcome = runner.runTests(
                timeoutSeconds = options.timeoutSeconds,
                rerunTestOnly = false,
                buildTimeoutSeconds = options.buildTimeoutSeconds,
            )
            if (outcome.timedOut || outcome.infraFailure || (outcome.exitCode != 0 && outcome.failedTests.isEmpty() && !outcome.compilationFailed)) {
                runAfterAbnormalExitHook(
                    command = options.afterAbnormalExit,
                    workingDir = options.rootDir,
                    reason = if (outcome.timedOut) "source-replay-timeout" else "source-replay-abnormal-exit",
                    candidateId = cand.id,
                    lastTest = null,
                    warnings = warnings,
                )
            }
            if (outcome.timedOut || outcome.infraFailure || (outcome.failed && !outcome.compilationFailed)) {
                val trialOutcome = when {
                    outcome.timedOut -> if (outcome.forcedKill) "forced-kill" else "timeout"
                    outcome.infraFailure || outcome.failedTests.isEmpty() -> "abnormal-exit"
                    else -> "killed"
                }
                runAfterFailedTrialHook(
                    command = options.afterFailedTrial,
                    workingDir = options.rootDir,
                    outcome = trialOutcome,
                    candidateId = cand.id,
                    lastTest = outcome.failedTests.firstOrNull(),
                    warnings = warnings,
                )
            }
            val finding = when {
                outcome.timedOut && !outcome.infraFailure && outcome.timedOutInBuild -> Finding(
                    id = cand.id,
                    status = FindingStatus.BUILD_ERROR,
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
                    forcedKill = outcome.forcedKill,
                    detail = "Compilation/build phase exceeded build timeout (${options.buildTimeoutSeconds}s; elapsed=${formatDurationSec(outcome.durationMs)}) before tests started; marked incomplete instead of KILLED",
                )
                outcome.timedOut && !outcome.infraFailure -> Finding(
                    id = cand.id,
                    status = if (options.failOnTimeout) FindingStatus.TIMEOUT else FindingStatus.KILLED,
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
                    forcedKill = outcome.forcedKill,
                    detail = if (outcome.forcedKill) {
                        "Mutant exceeded test timeout (${options.timeoutSeconds}s; elapsed=${formatDurationSec(outcome.durationMs)}) and required forced SIGKILL after ${options.killGraceSeconds}s grace"
                    } else {
                        "Mutant exceeded test timeout (${options.timeoutSeconds}s; elapsed=${formatDurationSec(outcome.durationMs)})"
                    },
                )
                outcome.infraFailure -> Finding(
                    id = cand.id,
                    status = FindingStatus.BUILD_ERROR,
                    evidence = EvidenceTag.SOURCE_REPLAY,
                    file = cand.file,
                    line = cand.span.startLine,
                    column = cand.span.startColumn,
                    endLine = cand.span.endLine,
                    endColumn = cand.span.endColumn,
                    rule = cand.rule,
                    expression = cand.expression,
                    mutation = cand.mutation,
                    detail = outcome.reportError ?: "Gradle infrastructure failure (exit ${outcome.exitCode}; e.g. worker daemon crash, OOM, or dependency error)",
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
                outcome.failedTests.isNotEmpty() -> Finding(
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
                outcome.exitCode != 0 -> Finding(
                    id = cand.id,
                    status = FindingStatus.BUILD_ERROR,
                    evidence = EvidenceTag.SOURCE_REPLAY,
                    file = cand.file,
                    line = cand.span.startLine,
                    column = cand.span.startColumn,
                    endLine = cand.span.endLine,
                    endColumn = cand.span.endColumn,
                    rule = cand.rule,
                    expression = cand.expression,
                    mutation = cand.mutation,
                    detail = "Gradle exited ${outcome.exitCode} without recorded test failures",
                )
                baselineInventory.isNotEmpty() && !runner.matchesInventory(outcome.executedTests, baselineInventory) &&
                    (legacyInventory == null || !runner.matchesInventory(outcome.executedTests, legacyInventory)) -> Finding(
                    id = cand.id,
                    status = FindingStatus.UNSTABLE,
                    evidence = EvidenceTag.SOURCE_REPLAY,
                    file = cand.file,
                    line = cand.span.startLine,
                    column = cand.span.startColumn,
                    endLine = cand.span.endLine,
                    endColumn = cand.span.endColumn,
                    rule = cand.rule,
                    expression = cand.expression,
                    mutation = cand.mutation,
                    detail = formatInventoryDriftDetail(baselineInventory, outcome.executedTests),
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
                        replacement = cand.replacementText,
                        mutantTag = cand.mutantTag ?: cand.probeSpec?.mutantCode,
                        comparison = cand.comparison ?: buildComparisonInfo(cand.probeSpec),
                        suppression = suppression,
                        likelyEquivalentReason = cand.likelyEquivalentReason,
                        ignoreSnippet = buildIgnoreSnippet(cand),
                    )
                }
            }
            if (!targetFile.isFile || targetFile.readText(Charsets.UTF_8) != mutatedText) {
                val detail = "Mutated source file '${cand.file}' was overwritten during build (e.g., codegen task); exclude generated sources with --exclude"
                if (warnings != null) synchronized(warnings) {
                    if (detail !in warnings) {
                        warnings.add(detail)
                        options.partialCollector?.recordWarning(detail)
                    }
                }
                return TrialResult(Finding(
                    cand.id, FindingStatus.UNSTABLE, EvidenceTag.SOURCE_REPLAY, cand.file,
                    cand.span.startLine, cand.span.startColumn, cand.span.endLine, cand.span.endColumn,
                    rule = cand.rule, expression = cand.expression, mutation = cand.mutation, detail = detail,
                ))
            }
            return TrialResult(finding, gradleTimeoutPhase(outcome))
        } finally {
            // Always restore original source file for incremental reuse
            targetFile.writeText(originalText)
        }
    }

    private fun gradleTimeoutPhase(outcome: TestRunOutcome): TimeoutPhase? = when {
        !outcome.timedOut || outcome.infraFailure -> null
        outcome.timedOutInBuild -> TimeoutPhase.PREPARATION
        else -> TimeoutPhase.TEST
    }

    /**
     * Logical probes see only the operands the running expression evaluates. In the original, bit 1 means a short
     * circuit, bit 2 means the RHS changed the result, and bit 4 means both operands were neutral. An in-place
     * swap records just the original result (1 or 4). Never force a skipped operand to obtain more evidence.
     */
    private fun survivingReplay(
        cand: MutationCandidate, obs: SiteObservation, infected: Boolean, flipped: List<String>,
    ): Pair<FindingStatus, List<String>> {
        val spec = cand.probeSpec!!
        val code = spec.mutantCode
        val swap = code == "logic:swap"
        val keepsLeft = code == "logic:lhs" || code == "drop:rhs"
        val needsOriginal = code == "logic:rhs" || code == "drop:lhs" ||
            (spec.kind == ProbeKind.SWITCH && cand.rule == "logical-operator")
        if (!swap && !keepsLeft && !needsOriginal) {
            return classifySurvivingReplay(spec, obs, infected) to flipped.ifEmpty { obs.observedTests }
        }

        val changed = mutableSetOf<String>()
        val traceFlip = (swap || keepsLeft) && (obs.orderMask and 2) != 0
        if (traceFlip) changed.addAll(obs.logicalMasks.filterValues { (it and 2) != 0 }.keys)
        // Swap replays evaluate the RHS precisely on the path where the original short-circuited.
        // When only the mutant result is known, require an unambiguous original for the same test.
        fun distinguishes(mask: Int) = (mask and 1) != 0 && (mask and 4) == 0
        val replayFlip = when {
            !infected -> false
            swap -> {
                changed.addAll(flipped)
                true
            }
            needsOriginal -> {
                flipped.filterTo(changed) {
                    // Sampling may have missed another result for this test.
                    distinguishes(if (obs.hasUnattributedHit) obs.orderMask else obs.logicalMasks[it] ?: obs.orderMask)
                }
                changed.isNotEmpty() || distinguishes(obs.orderMask)
            }
            else -> false
        }
        return if (traceFlip || replayFlip) FindingStatus.ASSERTION_GAP to changed.sorted()
        else FindingStatus.INPUT_GAP to obs.observedTests
    }

    /**
     * Classifies a probe replay that no test failed on. Lazy probes (cond:true/false, elvis:rhs, ret:*) report infection
     * without evaluating the original value, so when the trace never observed a different value the inputs are at fault.
     * That needs an original expression without side effects: otherwise the mutant also drops effects no test checks.
     */
    private fun classifySurvivingReplay(spec: tmt.kotlin.model.ProbeSpec, obs: SiteObservation, infected: Boolean): FindingStatus {
        val valueAgreedInTrace = spec.sideEffectFree && !obs.observedNaN && when {
            spec.mutantCode == "cond:true" -> (obs.boolMask and 1) == 0
            spec.mutantCode == "cond:false" -> (obs.boolMask and 2) == 0
            spec.mutantCode == "elvis:rhs" -> (obs.diffMask and 1L) == 0L
            spec.mutantCode.startsWith("drop:") || spec.mutantCode == MutationCatalog.SWITCH_CODE || spec.mutantCode.startsWith("ret:") ->
                spec.diffBitIndex >= 0 && (obs.diffMask and (1L shl spec.diffBitIndex)) == 0L
            else -> false
        }
        return if (infected && !valueAgreedInTrace) FindingStatus.ASSERTION_GAP else FindingStatus.INPUT_GAP
    }

    internal fun classifyProbeReplay(
        cand: MutationCandidate,
        obs: SiteObservation,
        constraint: DomainConstraint,
        outcome: TestRunOutcome,
        telemetry: ReplayTelemetry,
        baselineInventory: Set<String>,
        inBaseline: Boolean,
        sourceText: String,
        options: CampaignOptions,
        parsedFile: KtFile? = null,
        legacyInventory: Set<String>? = null,
        testTask: String = "",
    ): Finding {
        val spec = cand.probeSpec!!
        if (outcome.timedOut && !outcome.infraFailure && outcome.timedOutInBuild) {
            return Finding(
                id = cand.id,
                status = FindingStatus.BUILD_ERROR,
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
                forcedKill = outcome.forcedKill,
                detail = "Gradle build/setup phase exceeded build timeout (${options.buildTimeoutSeconds}s; elapsed=${formatDurationSec(outcome.durationMs)}) before probe replay tests started; marked incomplete instead of KILLED",
            )
        }
        if (outcome.timedOut && !outcome.infraFailure) {
            return Finding(
                id = cand.id,
                status = if (options.failOnTimeout) FindingStatus.TIMEOUT else FindingStatus.KILLED,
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
                forcedKill = outcome.forcedKill,
                detail = if (outcome.forcedKill) {
                    "Probe replay exceeded timeout (${options.timeoutSeconds}s; elapsed=${formatDurationSec(outcome.durationMs)}) and required forced SIGKILL after ${options.killGraceSeconds}s grace"
                } else {
                    "Probe replay exceeded timeout (${options.timeoutSeconds}s; elapsed=${formatDurationSec(outcome.durationMs)})"
                },
            )
        }
        if (outcome.infraFailure || outcome.exitCode == SIGKILL_EXIT_CODE || (outcome.failed && outcome.failedTests.isEmpty())) {
            return Finding(
                id = cand.id,
                status = FindingStatus.BUILD_ERROR,
                evidence = EvidenceTag.REPLAYED,
                file = cand.file,
                line = cand.span.startLine,
                column = cand.span.startColumn,
                endLine = cand.span.endLine,
                endColumn = cand.span.endColumn,
                rule = cand.rule,
                expression = cand.expression,
                mutation = cand.mutation,
                detail = outcome.reportError ?: if (outcome.infraFailure || outcome.exitCode == SIGKILL_EXIT_CODE) {
                    "Gradle infrastructure failure (exit ${outcome.exitCode}; e.g. worker daemon crash, OOM, or dependency error)"
                } else {
                    "Gradle exited ${outcome.exitCode} without recorded test failures"
                },
            )
        }
        if (!telemetry.hasTelemetry) {
            return Finding(
                id = cand.id,
                status = FindingStatus.ERROR,
                evidence = EvidenceTag.REPLAYED,
                file = cand.file,
                line = cand.span.startLine,
                column = cand.span.startColumn,
                endLine = cand.span.endLine,
                endColumn = cand.span.endColumn,
                rule = cand.rule,
                expression = cand.expression,
                mutation = cand.mutation,
                detail = "Probe replay telemetry was not produced by test JVM",
            )
        }

        if (outcome.failed) {
            if (!telemetry.activated) {
                val failedList = outcome.failedTests.sorted().take(3).joinToString(", ")
                val suffix = if (failedList.isNotEmpty()) " (failed: $failedList)" else ""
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
                    detail = "Tests failed without activating the mutated site$suffix",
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

        val missed = obs.hitCount > 0 && !telemetry.activated
        val inventoryMatches = GradleTestRunner.matchesInventory(outcome.executedTests, baselineInventory, testTask) ||
            (legacyInventory != null && GradleTestRunner.matchesInventory(outcome.executedTests, legacyInventory, testTask))
        if (missed || (baselineInventory.isNotEmpty() && !inventoryMatches)) {
            return Finding(
                id = cand.id,
                status = if (missed) FindingStatus.INCOMPLETE else FindingStatus.UNSTABLE,
                evidence = EvidenceTag.REPLAYED,
                file = cand.file,
                line = cand.span.startLine,
                column = cand.span.startColumn,
                endLine = cand.span.endLine,
                endColumn = cand.span.endColumn,
                rule = cand.rule,
                expression = cand.expression,
                mutation = cand.mutation,
                detail = if (missed) "Replay did not activate the reached site" else formatInventoryDriftDetail(baselineInventory, outcome.executedTests),
            )
        }

        val (status, tests) = survivingReplay(cand, obs, telemetry.infected, telemetry.flippedTests)
        val (interval, distinguishing) = computeGapDetails(spec, obs, constraint)
        val suggestion = if (options.verifyWitnesses || options.suggestAssertions) {
            WitnessSynthesizer.suggestForComparison(sourceText, cand, distinguishing, parsedFile)
        } else null
        val suppression = VerdictClassifier.applySuppression(status, cand.inlineSuppression, inBaseline)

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
            replacement = cand.replacementText,
            mutantTag = cand.mutantTag ?: spec.mutantCode,
            comparison = buildComparisonInfo(spec),
            suppression = suppression,
            thresholdInterval = if (status == FindingStatus.INPUT_GAP) interval else null,
            distinguishingInput = distinguishing?.toString(),
            observedTests = tests,
            suggestion = suggestion,
            likelyEquivalentReason = cand.likelyEquivalentReason,
            ignoreSnippet = buildIgnoreSnippet(cand),
        )
    }

    internal fun classifyWorkerReplay(
        cand: MutationCandidate,
        obs: SiteObservation,
        constraint: DomainConstraint,
        wRes: WorkerReplayResult,
        inBaseline: Boolean,
        sourceText: String,
        options: CampaignOptions,
        parsedFile: KtFile? = null,
    ): Finding {
        val spec = cand.probeSpec!!
        if (wRes.timedOut) {
            val lastTestPart = wRes.lastTest?.takeIf { it.isNotBlank() }?.let { ", last_test=$it" }.orEmpty()
            val elapsedPart = "elapsed=${formatDurationSec(wRes.durationMs)}$lastTestPart"
            return Finding(
                id = cand.id,
                status = if (options.failOnTimeout) FindingStatus.TIMEOUT else FindingStatus.KILLED,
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
                forcedKill = wRes.forcedKill,
                deterministicTimeout = wRes.deterministicTimeout,
                detail = if (wRes.deterministicTimeout) "Replay hit limit exceeded ($elapsedPart)" else if (wRes.forcedKill) {
                    "Persistent worker replay exceeded timeout (${options.timeoutSeconds}s; $elapsedPart) and required forced SIGKILL after ${options.killGraceSeconds}s grace"
                } else {
                    "Persistent worker replay exceeded timeout (${options.timeoutSeconds}s; $elapsedPart)"
                },
            )
        }
        if (wRes.error != null) {
            return Finding(
                id = cand.id,
                status = FindingStatus.ERROR,
                evidence = EvidenceTag.REPLAYED,
                file = cand.file,
                line = cand.span.startLine,
                column = cand.span.startColumn,
                endLine = cand.span.endLine,
                endColumn = cand.span.endColumn,
                rule = cand.rule,
                expression = cand.expression,
                mutation = cand.mutation,
                detail = "Worker replay error while evaluating mutant ${cand.id} (${cand.file}:${cand.span.startLine}): ${wRes.error}",
            )
        }
        if (wRes.failedCount > 0) {
            if (!wRes.activated) {
                val failedDesc = wRes.failedTests.take(3).joinToString(", ").ifBlank { wRes.lastTest.orEmpty() }
                val parts = buildList {
                    if (failedDesc.isNotEmpty()) add("failed: $failedDesc")
                    if (!wRes.previousMutantId.isNullOrBlank()) add("after mutant: ${wRes.previousMutantId}")
                }
                val suffix = if (parts.isNotEmpty()) " (${parts.joinToString("; ")})" else ""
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
                    detail = "Tests failed without activating the mutated site$suffix",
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
        val missed = !wRes.workerBroken && !wRes.activated && obs.hitCount > 0
        if (missed || wRes.executedCount == 0) {
            return Finding(
                id = cand.id,
                status = if (missed) FindingStatus.INCOMPLETE else FindingStatus.UNSTABLE,
                evidence = EvidenceTag.REPLAYED,
                file = cand.file,
                line = cand.span.startLine,
                column = cand.span.startColumn,
                endLine = cand.span.endLine,
                endColumn = cand.span.endColumn,
                rule = cand.rule,
                expression = cand.expression,
                mutation = cand.mutation,
                detail = if (missed) "Persistent worker replay did not activate the reached mutation site" else "Persistent worker executed zero tests",
            )
        }

        val (status, tests) = survivingReplay(cand, obs, wRes.infected, wRes.flippedTests)
        val (interval, distinguishing) = computeGapDetails(spec, obs, constraint)
        val suggestion = if (options.verifyWitnesses || options.suggestAssertions) {
            WitnessSynthesizer.suggestForComparison(sourceText, cand, distinguishing, parsedFile)
        } else null
        val suppression = VerdictClassifier.applySuppression(status, cand.inlineSuppression, inBaseline)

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
            replacement = cand.replacementText,
            mutantTag = cand.mutantTag ?: spec.mutantCode,
            comparison = buildComparisonInfo(spec),
            suppression = suppression,
            thresholdInterval = if (status == FindingStatus.INPUT_GAP) interval else null,
            distinguishingInput = distinguishing?.toString(),
            observedTests = tests,
            suggestion = suggestion,
            likelyEquivalentReason = cand.likelyEquivalentReason,
            ignoreSnippet = buildIgnoreSnippet(cand),
        )
    }

    private fun buildComparisonInfo(spec: tmt.kotlin.model.ProbeSpec?): ComparisonInfo? {
        if (spec == null) return null
        return when (spec.kind) {
            ProbeKind.INT_CONST_COMPARISON,
            ProbeKind.INT_VAR_COMPARISON,
            ProbeKind.FLOAT_CONST_COMPARISON,
            ProbeKind.GENERIC_COMPARISON,
            ProbeKind.GENERIC_ORDER,
            -> if (spec.lhsExpr.isNotBlank() && spec.rhsExpr.isNotBlank()) {
                ComparisonInfo(lhs = spec.lhsExpr, op = spec.op.symbol, rhs = spec.rhsExpr)
            } else null
            else -> null
        }
    }

    private fun refreshResumedFinding(
        cached: Finding,
        cand: MutationCandidate,
        baselineMatcher: BaselineMatcher,
        options: CampaignOptions,
        sourceTextByRel: Map<String, String>,
        parsedKtFiles: ConcurrentHashMap<String, KtFile?>?,
    ): Finding {
        val wantSuggestion = options.suggestAssertions || options.verifyWitnesses
        val refreshedSuggestion = when {
            !wantSuggestion -> null
            cached.suggestion != null -> cached.suggestion
            cached.status == FindingStatus.INPUT_GAP || cached.status == FindingStatus.ASSERTION_GAP -> {
                val src = sourceTextByRel[cand.file].orEmpty()
                val cachedKt = if (parsedKtFiles != null) {
                    parsedKtFiles.computeIfAbsent(cand.file) {
                        runCatching { KotlinPsiParser.parse(cand.file.substringAfterLast('/'), src) }.getOrNull()
                    }
                } else {
                    runCatching { KotlinPsiParser.parse(cand.file.substringAfterLast('/'), src) }.getOrNull()
                }
                WitnessSynthesizer.suggestForComparison(src, cand, cached.distinguishingInput?.toLongOrNull(), cachedKt)
            }
            else -> null
        }
        val inBaseline = if (cached.status.isGap) {
            baselineMatcher.matches(cand, cand.comparison ?: buildComparisonInfo(cand.probeSpec) ?: cached.comparison)
        } else {
            false
        }
        return cached.copy(
            suppression = VerdictClassifier.applySuppression(cached.status, cand.inlineSuppression, inBaseline),
            likelyEquivalentReason = cached.likelyEquivalentReason ?: cand.likelyEquivalentReason,
            ignoreSnippet = cached.ignoreSnippet ?: buildIgnoreSnippet(cand),
            suggestion = refreshedSuggestion,
        )
    }

    private fun buildIgnoreSnippet(cand: MutationCandidate): String? {
        val reason = cand.likelyEquivalentReason ?: return null
        return MutationCatalog.formatCopyableIgnore(
            rule = cand.rule,
            column = cand.span.startColumn,
            mutantTag = cand.mutantTag ?: cand.probeSpec?.mutantCode,
            mutation = cand.mutation,
            reason = reason,
        )
    }

    internal fun auditDisagrees(probe: FindingStatus, source: FindingStatus): Boolean =
        !probe.isIncomplete && !source.isIncomplete &&
            (source == FindingStatus.NON_VIABLE || (probe == FindingStatus.KILLED) != (source == FindingStatus.KILLED))

    internal fun isObservationEquivalent(spec: tmt.kotlin.model.ProbeSpec, obs: SiteObservation): Boolean {
        // Never prune when NaN, zero-division, or integer overflow boundaries were observed
        if (obs.observedNaN) return false
        val code = spec.mutantCode
        return when {
            code.startsWith("op:") -> {
                val mutOp = ComparisonOp.fromSymbol(code.removePrefix("op:")) ?: return false
                ComparisonAnalysis.isEquivalentOnObservedMask(spec.op, mutOp, obs.orderMask)
            }
            code.startsWith("thresh:") -> {
                // A floating-point LHS with an integer literal records no integer distances.
                if (obs.minNonNegativeDiff == null && obs.maxNegativeDiff == null) return false
                val rhs = spec.rhsLongLiteral ?: return false
                val mutT = code.removePrefix("thresh:").toLongOrNull() ?: return false
                ComparisonAnalysis.isThresholdEquivalentOnObserved(spec.op, rhs, mutT, obs)
            }
            code.startsWith("margin:") -> {
                if (obs.minNonNegativeDiff == null && obs.maxNegativeDiff == null) return false
                val delta = code.removePrefix("margin:").toLongOrNull() ?: return false
                ComparisonAnalysis.isMarginEquivalentOnObserved(spec.op, delta, obs)
            }
            code.startsWith("fthresh:") -> {
                val rhs = spec.rhsDoubleLiteral ?: return false
                val mutF = code.removePrefix("fthresh:").toDoubleOrNull() ?: return false
                ComparisonAnalysis.isFloatThresholdEquivalentOnObserved(spec.op, rhs, mutF, obs)
            }
            code.startsWith("arith:") || code.startsWith("bit:") -> {
                spec.diffBitIndex >= 0 && (obs.diffMask and (1L shl spec.diffBitIndex)) == 0L
            }
            code == "logic:lhs" -> {
                // The Lean truth-table proof covers values only. Dropping an evaluated RHS can lose effects.
                val rhsPure = spec.constraintTag == "pure-rhs" || spec.constraintTag == "pure-both"
                obs.orderMask == 1 || (rhsPure && obs.orderMask != 0 && (obs.orderMask and 2) == 0)
            }
            code == "logic:rhs" -> {
                // Only prune dropping LHS when LHS is syntactically pure (no side effects lost)
                val lhsPure = spec.constraintTag == "pure-lhs" || spec.constraintTag == "pure-both"
                lhsPure && obs.orderMask != 0 && (obs.orderMask and 1) == 0
            }
            code == "logic:swap" -> {
                // Only prune && <-> || when RHS is syntactically pure (short-circuiting RHS drops no side effects)
                val rhsPure = spec.constraintTag == "pure-rhs" || spec.constraintTag == "pure-both"
                rhsPure && obs.orderMask != 0 && (obs.orderMask and 3) == 0
            }
            code == "cond:true" -> spec.sideEffectFree && (obs.boolMask and 1) == 0
            code == "cond:false" -> spec.sideEffectFree && (obs.boolMask and 2) == 0
            code == "elvis:rhs" -> spec.sideEffectFree && (obs.diffMask and 1L) == 0L
            code in PRIMITIVE_RETURNS -> spec.sideEffectFree && spec.diffBitIndex >= 0 && (obs.diffMask and (1L shl spec.diffBitIndex)) == 0L
            code.startsWith("drop:") || code == MutationCatalog.SWITCH_CODE ->
                spec.sideEffectFree && spec.diffBitIndex >= 0 && (obs.diffMask and (1L shl spec.diffBitIndex)) == 0L
            code == "ro:divfirst" -> spec.sideEffectFree && (obs.diffMask and 1L) == 0L
            code == "range:swap" -> spec.sideEffectFree && (obs.diffMask and 1L) == 0L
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

    internal fun collectOverbroadSuppressionWarnings(
        candidates: List<MutationCandidate>,
        findings: List<Finding>,
    ): List<String> {
        val statusById = findings.associate { it.id to it.status }
        val killedByDirective = LinkedHashMap<Triple<String, Int, String>, Int>()
        for (cand in candidates) {
            val dirLine = cand.inlineSuppressionLine ?: continue
            val dirText = cand.inlineSuppressionDirective ?: continue
            if (statusById[cand.id] == FindingStatus.KILLED) {
                val key = Triple(cand.file, dirLine, dirText)
                killedByDirective[key] = killedByDirective.getOrDefault(key, 0) + 1
            }
        }
        return killedByDirective.entries.map { (key, count) ->
            val (file, line, directive) = key
            "Inline suppression at $file:$line ('$directive') also matched $count killed mutant(s); narrow it with rule:mutation or rule@col."
        }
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

    companion object {
        private val PRIMITIVE_RETURNS = setOf("ret:true", "ret:false", "ret:0", "ret:1", "ret:0L", "ret:1L", "ret:0.0", "ret:0.0f")

        private val SOURCE_ROOT_MARKERS = listOf(
            "src/main/kotlin/",
            "src/main/java/",
            "src/commonMain/kotlin/",
            "src/jvmMain/kotlin/",
            "src/androidMain/kotlin/",
        )
        private const val COMMON_MAIN_ROOT = "src/commonMain/kotlin"

        /**
         * Maps each source root to the root that hosts its injected runtime: exactly one per Gradle module, so only
         * genuinely separate modules need distinct runtimes. When a module spans several KMP source sets the runtime
         * goes to `commonMain`, the only one every other source set can see.
         */
        internal fun assignRuntimeSourceRoots(sourceRoots: List<String>): Map<String, String> {
            fun modulePrefixOf(root: String): String =
                SOURCE_ROOT_MARKERS.firstOrNull { "$root/".endsWith(it) }?.let { "$root/".removeSuffix(it) } ?: "$root/"
            return sourceRoots.distinct().groupBy(::modulePrefixOf).flatMap { (modulePrefix, roots) ->
                val runtimeRoot = when {
                    roots.size == 1 -> roots.single()
                    roots.all { "/$it".contains("/src/main/") } -> roots.minBy { root -> SOURCE_ROOT_MARKERS.indexOfFirst { "$root/".endsWith(it) } }
                    else -> "$modulePrefix$COMMON_MAIN_ROOT"
                }
                roots.map { it to runtimeRoot }
            }.toMap()
        }

        private val hookLock = Any()

        fun buildCapabilities(
            projectKind: ProjectKind?,
            options: CampaignOptions,
        ): ReportCapabilities {
            val runnerName = when {
                options.androidE2E -> "android-e2e"
                projectKind == ProjectKind.ANDROID_GRADLE -> "gradle-android"
                projectKind == ProjectKind.KMP_GRADLE -> "gradle-kmp"
                else -> "gradle-jvm"
            }
            val usesTargetedProbes = options.profile == MutationProfile.TARGETED || options.profile == MutationProfile.FULL
            val usesProbes = options.profile != MutationProfile.SOURCE_ONLY
            return ReportCapabilities(
                runner = runnerName,
                operandRecording = usesProbes,
                thresholdSynthesis = usesTargetedProbes,
                reachability = usesProbes,
            )
        }

        internal fun formatDurationSec(durationMs: Long): String {
            val sec = durationMs / 1000.0
            return String.format(java.util.Locale.US, "%.1fs", sec)
        }

        private val RUN_SPECIFIC_TOKEN_REGEX = Regex(
            "(?<uuid>\\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\b)|" +
                "(?<hex>(?<![0-9a-fA-F])(?:(?=[0-9a-fA-F]*[0-9])(?=[0-9a-fA-F]*[a-fA-F])[0-9a-fA-F]{8,}|[0-9a-fA-F]{16,})(?![0-9a-fA-F]))|" +
                "(?<num>(?<!\\d)\\d{6,}(?!\\d))",
        )

        private data class NormalizedTestName(
            val template: String,
            val tokens: List<Pair<String, String>>,
        )

        private fun normalizeRunSpecificTestName(name: String): NormalizedTestName {
            val tokens = mutableListOf<Pair<String, String>>()
            val template = RUN_SPECIFIC_TOKEN_REGEX.replace(name) { m ->
                when {
                    m.groups["uuid"] != null -> {
                        tokens.add("UUID" to m.value)
                        "<UUID>"
                    }
                    m.groups["hex"] != null -> {
                        tokens.add("hex token" to m.value)
                        "<HEX>"
                    }
                    else -> {
                        tokens.add("numeric ID/timestamp" to m.value)
                        "<NUM>"
                    }
                }
            }
            return NormalizedTestName(template, tokens)
        }

        private fun redactChangedTokens(name: String, changedIndices: Set<Int>): String {
            var idx = 0
            return RUN_SPECIFIC_TOKEN_REGEX.replace(name) { m ->
                val cur = idx++
                if (cur !in changedIndices) {
                    m.value
                } else {
                    when {
                        m.groups["uuid"] != null -> "<UUID>"
                        m.groups["hex"] != null -> "<HEX>"
                        else -> "<NUM>"
                    }
                }
            }
        }

        internal fun detectRunSpecificTestNameHint(
            missing: List<String>,
            extra: List<String>,
        ): String? {
            if (missing.isEmpty() || extra.isEmpty()) return null
            val missingByTemplate = HashMap<String, MutableList<List<Pair<String, String>>>>()
            for (name in missing) {
                val norm = normalizeRunSpecificTestName(name)
                if (norm.tokens.isNotEmpty()) {
                    missingByTemplate.getOrPut(norm.template) { mutableListOf() }.add(norm.tokens)
                }
            }
            if (missingByTemplate.isEmpty()) return null
            val changedKinds = LinkedHashSet<String>()
            var sampleExample: String? = null
            for (name in extra) {
                val norm = normalizeRunSpecificTestName(name)
                if (norm.tokens.isEmpty()) continue
                val candidates = missingByTemplate[norm.template]?.filter { it.size == norm.tokens.size } ?: continue
                if (candidates.isEmpty()) continue
                // Pick the closest matching missing name (fewest differing tokens) so multiple test cases
                // sharing a template don't cross-compare unrelated fixed tokens (e.g. two fixed UUIDs).
                val bestMatch = candidates.minByOrNull { missingTokens ->
                    norm.tokens.indices.count { i -> missingTokens[i].second != norm.tokens[i].second }
                } ?: continue
                val changedIndices = mutableSetOf<Int>()
                for (i in norm.tokens.indices) {
                    val (kindA, valA) = bestMatch[i]
                    val (_, valB) = norm.tokens[i]
                    if (valA != valB) {
                        changedKinds.add(kindA)
                        changedIndices.add(i)
                    }
                }
                if (changedIndices.isNotEmpty() && sampleExample == null) {
                    sampleExample = redactChangedTokens(name, changedIndices)
                }
            }
            if (changedKinds.isEmpty()) return null
            val exampleSuffix = sampleExample?.let { " (e.g. $it)" }.orEmpty()
            return "hint: test names appear to contain run-specific values (${changedKinds.joinToString("/")}); " +
                "use stable display names for dynamic/parameterized tests$exampleSuffix"
        }

        internal fun formatInventoryDriftDetail(
            baselineInventory: Set<String>,
            actualInventory: Set<String>,
            maxPreview: Int = 5,
        ): String {
            val missing = (baselineInventory - actualInventory).sorted()
            val extra = (actualInventory - baselineInventory).sorted()
            val parts = buildList {
                if (missing.isNotEmpty()) {
                    val preview = missing.take(maxPreview).joinToString(", ")
                    val more = if (missing.size > maxPreview) " (+${missing.size - maxPreview} more)" else ""
                    add("missing ${missing.size}: $preview$more")
                }
                if (extra.isNotEmpty()) {
                    val preview = extra.take(maxPreview).joinToString(", ")
                    val more = if (extra.size > maxPreview) " (+${extra.size - maxPreview} more)" else ""
                    add("extra ${extra.size}: $preview$more")
                }
            }
            val diffSuffix = if (parts.isNotEmpty()) " (${parts.joinToString("; ")})" else ""
            val hint = detectRunSpecificTestNameHint(missing, extra)
            val hintSuffix = if (hint != null) "; $hint" else ""
            return "Test inventory drifted from baseline (${actualInventory.size} vs ${baselineInventory.size})$diffSuffix$hintSuffix"
        }

        internal fun formatAndroidE2EClearDataDetail(
            clearDataTimedOut: Boolean,
            clearDataMs: Long,
            exitCode: Int,
            killGraceSeconds: Long,
            forcedKill: Boolean,
            clearDataTimeoutSeconds: Long = tmt.kotlin.runner.AndroidE2ERunner.CLEAR_DATA_TIMEOUT_SECONDS,
            stage: String = "replay",
        ): String {
            return if (clearDataTimedOut) {
                "Android E2E pm clear timed out after ${clearDataTimeoutSeconds}s before $stage " +
                    "(phase=clear_data, elapsed=${formatDurationSec(clearDataMs)}, " +
                    "kill_grace=${killGraceSeconds}s, forced_kill=$forcedKill)"
            } else {
                "Android E2E pm clear failed before $stage " +
                    "(phase=clear_data, clear_data=${formatDurationSec(clearDataMs)}, " +
                    "timed_out=false, exit=$exitCode)"
            }
        }

        internal fun formatAndroidE2ETimeoutDetail(
            timeoutSeconds: Long,
            clearDataMs: Long,
            instrumentMs: Long,
            killGraceSeconds: Long,
            forcedKill: Boolean,
        ): String {
            val gracePart = if (forcedKill) {
                "kill_grace=${killGraceSeconds}s, forced_kill=true"
            } else {
                "kill_grace=${killGraceSeconds}s, forced_kill=false"
            }
            return "Android E2E replay exceeded timeout (${timeoutSeconds}s; phase=instrument, " +
                "clear_data=${formatDurationSec(clearDataMs)}, instrument=${formatDurationSec(instrumentMs)}, $gracePart)"
        }

        internal fun formatConciseFailureExcerpt(stdout: String, stderr: String, maxLines: Int = 10, maxChars: Int = 800): String {
            val scanned = listOf(stdout, stderr).map(::scanGradleOutput)
            val causes = scanned.flatMap { it.causes }.distinct()
            val others = scanned.flatMap { it.others }.distinct()
            if (causes.isEmpty() && others.isEmpty()) return ""
            val interesting = others.filter { line ->
                line.contains("FAILED") ||
                    line.contains("Exception") ||
                    line.contains("Error:") ||
                    line.contains("AssertionError") ||
                    line.contains("OutOfMemoryError") ||
                    line.contains("Compilation error") ||
                    line.contains("Unresolved reference") ||
                    line.contains("Execution failed for task") ||
                    line.trimStart().startsWith("> ") ||
                    line.trimStart().startsWith("e: ")
            }
            // Keep room for test failures and compiler errors when Gradle prints a long cause.
            val reservedLines = minOf(interesting.size, maxLines / 2)
            val selectedCauses = causes.take(maxLines - reservedLines)
            val selectedOthers = when {
                interesting.isNotEmpty() -> takeWithCompilerError(interesting, maxLines - selectedCauses.size)
                causes.isEmpty() -> others.takeLast(maxLines)
                else -> emptyList()
            }
            val reservedChars = minOf(selectedOthers.sumOf { it.length + 1 }, maxChars / 2)
            val shownCauses = fitIntoChars(selectedCauses, maxChars - reservedChars)
            val shownOthers = fitIntoChars(selectedOthers, maxChars - shownCauses.sumOf { it.length + 1 })
            return (shownCauses + shownOthers).joinToString("\n")
        }

        private fun isCompilerError(line: String): Boolean = line.trimStart().startsWith("e: ")

        /** The first [count] lines, with the last one replaced when they would miss the only visible compiler error. */
        private fun takeWithCompilerError(lines: List<String>, count: Int): List<String> {
            val taken = lines.take(count)
            if (taken.isEmpty() || taken.any(::isCompilerError)) return taken
            val error = lines.firstOrNull(::isCompilerError) ?: return taken
            return taken.dropLast(1) + error
        }

        /** Shortens the longest lines first, so that one long line cannot push the others out of [maxChars]. */
        private fun fitIntoChars(lines: List<String>, maxChars: Int): List<String> {
            var remainingChars = maxChars
            var remainingLines = lines.size
            val limits = IntArray(lines.size)
            for ((index, line) in lines.withIndex().sortedBy { it.value.length }) {
                val share = remainingChars / remainingLines - 1
                limits[index] = minOf(line.length, maxOf(share, 0))
                remainingChars -= limits[index] + 1
                remainingLines--
            }
            return lines.mapIndexedNotNull { index, line ->
                when {
                    line.length <= limits[index] -> line
                    limits[index] > ELLIPSIS.length -> line.take(limits[index] - ELLIPSIS.length) + ELLIPSIS
                    else -> null
                }
            }
        }

        private const val ELLIPSIS = "..."

        /** Each retry costs one compilation, so repeated failures end up in the coarser fallbacks. */
        private const val MAX_PROBE_COMPILE_RETRIES = 5

        private class GradleOutputLines(val causes: List<String>, val others: List<String>)

        private val GRADLE_TASK_PROGRESS = Regex("""^\s*> (Task :|Configure project |Transform )""")
        private val GRADLE_ADVICE = Regex("""^\s*> (Run with --(stacktrace|info|debug|scan)\b|Get more help at )""")
        private val GRADLE_SECTION_END = Regex("""^(\* |={5,}|BUILD |FAILURE: |\d+: Task failed )""")

        private fun isTaskProgress(line: String): Boolean =
            GRADLE_TASK_PROGRESS.containsMatchIn(line) && !line.endsWith(" FAILED")

        /** Separates the `* What went wrong:` text from other output, dropping task progress and the `* Try:` advice. */
        private fun scanGradleOutput(output: String): GradleOutputLines {
            val causes = mutableListOf<String>()
            val others = mutableListOf<String>()
            var section = ""
            for (raw in output.lines()) {
                val line = raw.trimEnd()
                if (line.isBlank() || isTaskProgress(line)) continue
                if (GRADLE_SECTION_END.containsMatchIn(line)) section = ""
                when {
                    line == "* What went wrong:" || line == "* Try:" -> section = line
                    section == "* Try:" || GRADLE_ADVICE.containsMatchIn(line) -> Unit
                    section.isNotEmpty() -> causes.add(line)
                    else -> others.add(line)
                }
            }
            return GradleOutputLines(causes, others)
        }

        /**
         * Splits [candidates] into the probes to blame for a failed compilation and the rest. Prefers the single probes at
         * the error positions, then those that can break smart casts further down in the failing files, then whole files.
         * The rest is empty when only giving up on all probes is left.
         */
        internal fun partitionFailedProbes(
            compilerOutput: String,
            instrumentedByFile: Map<String, InstrumentedSource>,
            candidates: List<MutationCandidate>,
            isolateSites: Boolean,
            preferNearest: Boolean = false,
        ): Pair<List<MutationCandidate>, List<MutationCandidate>> {
            val errorLines = compilerOutput.lines().filter { it.trimStart().startsWith("e:") }
            val files = candidates.map { it.file }.distinct()
            val failingFiles = if (files.size > 1 && errorLines.isNotEmpty()) {
                files.filter { rel ->
                    val normalized = rel.replace('\\', '/')
                    val baseName = normalized.substringAfterLast('/')
                    errorLines.any { line -> line.contains(normalized) || line.contains("/$baseName:") }
                }.toSet()
            } else emptySet()
            val failingSites = if (isolateSites) ProbeCompileErrors.retrySites(compilerOutput, instrumentedByFile) else emptySet()
            val nearest = if ((preferNearest || isolateSites) && failingSites.isEmpty()) {
                ProbeCompileErrors.nearestSite(compilerOutput, instrumentedByFile)
            } else null
            if (failingSites.isNotEmpty()) return candidates.partition { it.probeSpec!!.siteId in failingSites }
            return listOf<(MutationCandidate) -> Boolean>(
                { it.probeSpec!!.siteId == nearest },
                { it.file in (failingFiles.ifEmpty { files.toSet() }) && it.probeSpec!!.kind in ProbeInstrumenter.SMART_CAST_SENSITIVE_PROBES },
                { it.file in failingFiles },
            ).map { hasError -> candidates.partition(hasError) }
                .firstOrNull { (failed, healthy) -> failed.isNotEmpty() && healthy.isNotEmpty() }
                ?: (candidates to emptyList())
        }

        private fun nonViableFinding(cand: MutationCandidate): Finding = Finding(
            id = cand.id,
            status = FindingStatus.NON_VIABLE,
            evidence = EvidenceTag.STATIC,
            file = cand.file,
            line = cand.span.startLine,
            column = cand.span.startColumn,
            endLine = cand.span.endLine,
            endColumn = cand.span.endColumn,
            rule = cand.rule,
            expression = cand.expression,
            mutation = cand.mutation,
            detail = "The compiler rejected the mutated expression in the shared probe build",
        )

        /** First Kotlin (`e: ...`) or Java (`File.java:1: error: ...`) compiler error, with snapshot paths made relative. */
        internal fun firstCompileErrorLine(stdout: String, stderr: String, snapshotDir: File): String? {
            val lines = stdout.lineSequence() + stderr.lineSequence()
            val error = lines.map { it.trim() }.firstOrNull { it.startsWith("e: ") || it.contains(": error: ") } ?: return null
            val roots = listOf(snapshotDir.canonicalPath, snapshotDir.absolutePath).distinct()
            val relative = roots.fold(error) { text, root -> text.replace("file://$root/", "").replace("$root/", "") }
            return singleLine(relative)
        }

        private fun singleLine(text: String, maxChars: Int = 300): String {
            val line = text.replace(Regex("\\s+"), " ").trim()
            return if (line.length > maxChars) line.take(maxChars) + "..." else line
        }

        private fun emptyAuditNotice(auditCount: Int, auditRuns: Int): String? {
            if (auditCount <= 0 || auditRuns > 0) return null
            val requested = if (auditCount == Int.MAX_VALUE) "--audit" else "--audit $auditCount"
            return "$requested cross-checked 0 verdicts: no probe or pruned verdict was available in this run " +
                "(candidates used source replay, were unreached, were incomplete, or were resumed from the checkpoint)."
        }

        internal fun runAfterAbnormalExitHook(
            command: String?,
            workingDir: File,
            reason: String,
            candidateId: String?,
            lastTest: String?,
            warnings: MutableList<String>?,
            extraEnv: Map<String, String> = emptyMap(),
        ): Boolean {
            val cmd = command?.trim().orEmpty()
            if (cmd.isEmpty()) return true
            val isWindows = System.getProperty("os.name").lowercase().contains("win")
            val shellCmd = if (isWindows) listOf("cmd", "/c", cmd) else listOf("sh", "-c", cmd)
            val env = buildMap {
                put("TMT_ABNORMAL_REASON", reason)
                if (!candidateId.isNullOrBlank()) put("TMT_CANDIDATE_ID", candidateId)
                if (!lastTest.isNullOrBlank()) put("TMT_LAST_TEST", lastTest)
                putAll(extraEnv)
            }
            val res = synchronized(hookLock) {
                runCatching {
                    ProcessRunner.run(
                        command = shellCmd,
                        workingDir = workingDir,
                        env = env,
                        timeoutSeconds = 60L,
                        killGraceSeconds = 5L,
                    )
                }
            }.getOrElse { ex ->
                warnings?.add("after_abnormal_exit hook failed to launch ($reason): ${ex.message}")
                return false
            }
            if (res.timedOut || res.exitCode != 0) {
                val detail = if (res.timedOut) "timed out after 60s" else "exited ${res.exitCode}"
                warnings?.add("after_abnormal_exit hook $detail ($reason)")
                return false
            }
            return true
        }

        internal fun runAfterFailedTrialHook(
            command: String?,
            workingDir: File,
            outcome: String,
            candidateId: String?,
            lastTest: String?,
            warnings: MutableList<String>?,
            extraEnv: Map<String, String> = emptyMap(),
        ): Boolean {
            val cmd = command?.trim().orEmpty()
            if (cmd.isEmpty()) return true
            val isWindows = System.getProperty("os.name").lowercase().contains("win")
            val shellCmd = if (isWindows) listOf("cmd", "/c", cmd) else listOf("sh", "-c", cmd)
            val env = buildMap {
                put("TMT_TRIAL_OUTCOME", outcome)
                if (!candidateId.isNullOrBlank()) put("TMT_CANDIDATE_ID", candidateId)
                if (!lastTest.isNullOrBlank()) put("TMT_LAST_TEST", lastTest)
                putAll(extraEnv)
            }
            val res = synchronized(hookLock) {
                runCatching {
                    ProcessRunner.run(
                        command = shellCmd,
                        workingDir = workingDir,
                        env = env,
                        timeoutSeconds = 60L,
                        killGraceSeconds = 5L,
                    )
                }
            }.getOrElse { ex ->
                warnings?.add("after_failed_trial hook failed to launch ($outcome): ${ex.message}")
                return false
            }
            if (res.timedOut || res.exitCode != 0) {
                val detail = if (res.timedOut) "timed out after 60s" else "exited ${res.exitCode}"
                warnings?.add("after_failed_trial hook $detail ($outcome)")
                return false
            }
            return true
        }

        internal fun formatEtaDuration(seconds: Double): String {
            val clamped = if (seconds.isNaN() || seconds.isInfinite() || seconds < 0.0) 0.0 else seconds
            return when {
                clamped < 59.95 -> "%.1fs".format(java.util.Locale.US, clamped)
                clamped < 3599.5 -> {
                    var mins = (clamped / 60.0).toInt()
                    var rem = kotlin.math.round(clamped - mins * 60.0).toInt()
                    if (rem >= 60) {
                        mins++
                        rem = 0
                    }
                    if (mins >= 60) {
                        "%dh%02dm".format(java.util.Locale.US, mins / 60, mins % 60)
                    } else {
                        "%dm%02ds".format(java.util.Locale.US, mins, rem)
                    }
                }
                else -> {
                    var hrs = (clamped / 3600.0).toInt()
                    var mins = kotlin.math.round((clamped - hrs * 3600.0) / 60.0).toInt()
                    if (mins >= 60) {
                        hrs++
                        mins = 0
                    }
                    "%dh%02dm".format(java.util.Locale.US, hrs, mins)
                }
            }
        }

        internal fun formatInitialEtaNotice(
            pendingCount: Int,
            phaseLabel: String,
            parallelism: Int,
            parallelismLabel: String = "jobs",
            baselineDurationMs: Long,
            wavePrefix: String? = null,
            waveTotal: Int = pendingCount,
        ): String? {
            if (pendingCount <= 0) return null
            val effectiveParallelism = parallelism.coerceIn(1, pendingCount)
            val rounds = (pendingCount + effectiveParallelism - 1) / effectiveParallelism
            val baselineSec = baselineDurationMs.coerceAtLeast(0L) / 1000.0
            val estSec = rounds.toDouble() * baselineSec
            val etaStr = formatEtaDuration(estSec)
            val baseStr = "%.2fs".format(java.util.Locale.US, baselineSec)
            val cleanPrefix = wavePrefix?.takeIf { it.isNotBlank() }
            val prefix = cleanPrefix?.let { "$it: " }.orEmpty()
            val scopeNote = if (cleanPrefix != null) " for this wave" else ""
            val totalNote = if (waveTotal != pendingCount) " ($waveTotal total in wave)" else ""
            return "[tmt] ${prefix}evaluating $pendingCount $phaseLabel mutant(s)$totalNote ($parallelismLabel=$effectiveParallelism, baseline=$baseStr, est. ~$etaStr$scopeNote)..."
        }

        internal fun emitInitialEta(
            options: CampaignOptions,
            pendingCount: Int,
            phaseLabel: String,
            parallelism: Int,
            parallelismLabel: String = "jobs",
            baselineDurationMs: Long,
            wavePrefix: String? = null,
            waveTotal: Int = pendingCount,
        ) {
            if (options.quiet) return
            val msg = formatInitialEtaNotice(
                pendingCount = pendingCount,
                phaseLabel = phaseLabel,
                parallelism = parallelism,
                parallelismLabel = parallelismLabel,
                baselineDurationMs = baselineDurationMs,
                wavePrefix = wavePrefix,
                waveTotal = waveTotal,
            ) ?: return
            val cb = options.statusCallback
            if (cb != null) {
                cb(msg)
            } else {
                System.err.println(msg)
            }
        }
    }
}

internal class WorkerDiagnosticCollector {
    private data class Key(val reason: String, val testName: String?)
    private data class SamplePair(
        val sampleMutantId: String?,
        val previousMutantId: String?,
        val file: String? = null,
        val line: Int? = null,
    )
    private data class Bucket(
        val count: AtomicInteger = AtomicInteger(0),
        val sample: java.util.concurrent.atomic.AtomicReference<SamplePair?> = java.util.concurrent.atomic.AtomicReference(null),
    )

    private val buckets = ConcurrentHashMap<Key, Bucket>()

    fun record(
        reason: String,
        testName: String?,
        mutantId: String?,
        previousMutantId: String?,
        file: String? = null,
        line: Int? = null,
    ) {
        val key = Key(reason, testName?.takeIf { it.isNotBlank() })
        val bucket = buckets.computeIfAbsent(key) { Bucket() }
        bucket.count.incrementAndGet()
        val mId = mutantId?.takeIf { it.isNotBlank() }
        val pId = previousMutantId?.takeIf { it.isNotBlank() }
        val cleanFile = file?.takeIf { it.isNotBlank() }
        if (mId != null) {
            // Atomically record (sampleMutantId, previousMutantId, file, line) from the same event;
            // prefer a pair that also has previousMutantId if the first recorded event lacked one.
            bucket.sample.updateAndGet { cur ->
                when {
                    cur == null -> SamplePair(mId, pId, cleanFile, line)
                    cur.previousMutantId == null && pId != null -> SamplePair(mId, pId, cleanFile, line)
                    else -> cur
                }
            }
        }
    }

    fun topDiagnostics(limit: Int = 10): List<WorkerDiagnostic> =
        buckets.entries
            .map { (k, b) ->
                val pair = b.sample.get()
                WorkerDiagnostic(
                    reason = k.reason,
                    count = b.count.get(),
                    testName = k.testName,
                    sampleMutantId = pair?.sampleMutantId,
                    previousMutantId = pair?.previousMutantId,
                    file = pair?.file,
                    line = pair?.line,
                )
            }
            .sortedWith(compareByDescending<WorkerDiagnostic> { it.count }.thenBy { it.reason }.thenBy { it.testName.orEmpty() })
            .take(limit)
}

internal fun sourceReplayTimeout(options: CampaignOptions, baselineDurationMs: Long): Long =
    if (options.timeoutExplicit || baselineDurationMs <= 0) options.timeoutSeconds
    else maxOf(15L, kotlin.math.ceil(baselineDurationMs / 1000.0 * 5.0).toLong()).coerceAtMost(options.timeoutSeconds)

internal fun CampaignOptions.replayTimeout(baselineMs: Long): Long =
    if (timeoutExplicit) timeoutSeconds
    else maxOf(5L, kotlin.math.ceil(baselineMs / 1000.0 * 5.0).toLong()).coerceAtMost(timeoutSeconds)

internal fun replayLimit(hits: Long, observationsComplete: Boolean = true): Long = when {
    !observationsComplete -> 0L
    hits > Long.MAX_VALUE / 100L -> Long.MAX_VALUE
    else -> maxOf(10_000_000L, hits * 100L)
}

internal fun replayWorkers(jobs: Int, pending: Int): Int = minOf(jobs, pending)

internal fun baselineOrCompileFailure(export: TestMetaExport?, run: () -> TestRunOutcome): TestRunOutcome =
    if (export is TestMetaExport.CompilationFailed) {
        TestRunOutcome(1, false, true, emptySet(), emptySet(), export.stdout, export.stderr, 0)
    } else run()

internal fun replayWithControl(
    baseline: List<String>,
    stoppedClass: String?,
    run: (List<String>, Boolean) -> WorkerReplayResult,
): WorkerReplayResult {
    if (stoppedClass != null) {
        val subset = listOf(stoppedClass)
        val control = run(subset, true)
        if (control.cancelled) return control
        if (control.executedCount > 0 && control.failedCount == 0 && !control.timedOut &&
            !control.workerBroken && control.error == null
        ) {
            val mutant = run(subset, false)
            if (mutant.cancelled) return mutant
            if (subset == baseline || mutant.timedOut || (mutant.activated && mutant.failedCount > 0 && !mutant.workerBroken && mutant.error == null)) {
                return mutant
            }
        }
    }
    return run(baseline, false)
}

internal fun runtimeClassNameFor(srcRootRel: String): String {
    val slug = srcRootRel.replace(Regex("[^A-Za-z0-9]"), "_").take(16)
    val hash = java.security.MessageDigest.getInstance("SHA-256").digest(srcRootRel.toByteArray())
        .take(4).joinToString("") { "%02x".format(it) }
    return "__TmtKotlinRuntime_${slug}_${hash}__"
}

private fun WorkerReplayResult.isKill() = activated && failedCount > 0 && !timedOut && !workerBroken && error == null

internal fun oncePerCandidate(record: () -> Unit): () -> Unit {
    val recorded = java.util.concurrent.atomic.AtomicBoolean()
    return { if (recorded.compareAndSet(false, true)) record() }
}

internal fun replayPrioritized(
    baseline: List<String>,
    reached: Set<String>,
    controls: ConcurrentHashMap<List<String>, CompletableFuture<Boolean>>,
    run: (List<String>, Boolean) -> WorkerReplayResult,
): WorkerReplayResult {
    if (reached.isEmpty() || reached.size >= baseline.size) return run(baseline, false)
    val (first, rest) = baseline.partition { it in reached }
    val ordered = first + rest
    if (ordered == baseline || controls[first]?.getNow(null) == false) return run(baseline, false)
    val result = run(ordered, false)
    if (result.cancelled) return result
    if (!result.isKill()) return run(baseline, false)
    val promise = CompletableFuture<Boolean>()
    val existing = controls.putIfAbsent(first, promise)
    if (existing == null) {
        try {
            val control = run(ordered, true)
            promise.complete(control.executedCount > 0 && control.failedCount == 0 && !control.timedOut &&
                !control.workerBroken && !control.cancelled && control.error == null)
            if (control.cancelled) return control
        } catch (failure: Throwable) {
            promise.complete(false)
            throw failure
        }
    }
    return if ((existing ?: promise).get()) result else run(baseline, false)
}

internal class TaskPool(
    val meta: TaskWorkerMeta,
    val pool: PersistentWorkerPool?,
    private val create: () -> PersistentWorkerPool,
) {
    val controls = ConcurrentHashMap<List<String>, CompletableFuture<Boolean>>()

    // More tasks than slots: keep no idle JVM between trials.
    fun withPool(run: (PersistentWorkerPool) -> WorkerReplayResult): WorkerReplayResult {
        if (pool != null) return run(pool)
        return try {
            create().use(run)
        } catch (_: InterruptedException) {
            WorkerReplayResult(0, 0, false, false, emptyList(), cancelled = true)
        } catch (failure: Exception) {
            WorkerReplayResult(0, 0, false, false, emptyList(), workerBroken = true, error = failure.toString())
        }
    }
}

// A cancelled Future may be done while its callable still owns a snapshot or can append to the journal.
private fun ExecutorService.stopAndAwait(drainQueued: Boolean = false) {
    if (drainQueued) shutdown() else shutdownNow()
    var interrupted = false
    while (!isTerminated) {
        try {
            if (!awaitTermination(30, TimeUnit.SECONDS)) {
                System.err.println("[tmt] Still waiting for campaign workers to stop. Resources and checkpoint locks remain held.")
            }
        } catch (_: InterruptedException) {
            interrupted = true
        }
    }
    if (interrupted) Thread.currentThread().interrupt()
}

internal class TaskPools(private val pools: List<TaskPool>, workers: Int) : AutoCloseable {
    private val executor = Executors.newFixedThreadPool(maxOf(pools.size, workers))
    private val budget = Semaphore(workers, true)

    fun replay(paths: Set<String>?, run: (TaskPool) -> WorkerReplayResult): WorkerReplayResult {
        val selected = pools.filter { paths == null || it.meta.taskPath in paths }.ifEmpty { pools }
        fun execute(task: TaskPool): WorkerReplayResult {
            budget.acquire()
            return try { run(task) } finally { budget.release() }
        }
        if (selected.size == 1) return execute(selected.single())
        val completion = java.util.concurrent.ExecutorCompletionService<WorkerReplayResult>(executor)
        val pending = selected.map { task -> completion.submit(Callable { execute(task) }) }
        var remaining = selected.size
        val results = mutableListOf<WorkerReplayResult>()
        try {
            repeat(selected.size) {
                val completed = completion.take()
                remaining--
                val result = completed.get()
                if (result.isKill()) return result
                results.add(result)
            }
        } finally {
            pending.forEach { it.cancel(true) }
            // CompletionService enqueues only after the callable has unwound, even on cancellation.
            var interrupted = false
            while (remaining > 0) {
                try {
                    completion.take()
                    remaining--
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            if (interrupted) Thread.currentThread().interrupt()
        }
        results.firstOrNull { it.error != null || it.workerBroken || it.timedOut || it.failedCount > 0 }?.let { return it }
        results.firstOrNull { it.cancelled }?.let { return it }
        results.firstOrNull { it.executedCount <= 0 }?.let { return it.copy(activated = false) }
        return results.first().copy(
            shadowDivergedMask = results.fold(0L) { mask, result -> mask or result.shadowDivergedMask },
            executedCount = results.sumOf { it.executedCount },
            activated = if (paths == null) results.any { it.activated } else results.all { it.activated },
            infected = results.any { it.infected },
            flippedTests = results.flatMap { it.flippedTests }.distinct().sorted(),
        )
    }

    override fun close() {
        // Queued completion wrappers must run so interrupted callers can drain them.
        executor.stopAndAwait(drainQueued = true)
        pools.forEach { it.pool?.close() }
    }
}
