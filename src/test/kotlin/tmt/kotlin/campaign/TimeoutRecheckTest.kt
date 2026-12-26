package tmt.kotlin.campaign

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import tmt.kotlin.PictRow
import tmt.kotlin.PictTable
import tmt.kotlin.ast.MutationCatalog
import tmt.kotlin.model.DomainConstraint
import tmt.kotlin.model.EvidenceTag
import tmt.kotlin.model.Finding
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.model.SiteObservation
import tmt.kotlin.runner.AndroidE2EInstrumentResult
import tmt.kotlin.runner.DevicePool
import tmt.kotlin.runner.ReplayTelemetry
import tmt.kotlin.runner.TestRunOutcome
import tmt.kotlin.runner.WorkerReplayResult
import java.io.File
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

class TimeoutRecheckTest {
    private val candidate = MutationCatalog.discover("Lib.kt", "fun f(x: Int): Boolean = x > 0\n", MutationProfile.TARGETED).first.first()
    private val engine = CampaignEngine()

    @Test
    fun reachedButInactiveSuccessIsIncomplete() {
        val obs = SiteObservation(1, 1)
        val options = CampaignOptions(File("."))
        val android = androidResult("tests_passed").copy(activated = false, infected = false)
        assertEquals(FindingStatus.INCOMPLETE, engine.classifyAndroidReplay(candidate, obs,
            DomainConstraint.Unconstrained, android, { false }, options).finding.status)
        val outcome = TestRunOutcome(0, false, false, setOf("test"), emptySet(), "", "", 1)
        assertEquals(FindingStatus.INCOMPLETE, engine.classifyProbeReplay(candidate, obs,
            DomainConstraint.Unconstrained, outcome, ReplayTelemetry(true, false, false, emptyList()),
            outcome.executedTests, false, "", options).status)
        fun statusWithInventory(actual: Set<String>) = engine.classifyProbeReplay(candidate, obs,
            DomainConstraint.Unconstrained, outcome.copy(executedTests = actual), ReplayTelemetry(true, true, true, emptyList()),
            setOf("Case.value=1"), false, "", options, legacyInventory = setOf("Case.check(int)[1]")).status
        assertEquals(FindingStatus.ASSERTION_GAP, statusWithInventory(setOf("Case.value=1")))
        assertEquals(FindingStatus.ASSERTION_GAP, statusWithInventory(setOf("Case.check(int)[1]")))
        assertEquals(FindingStatus.UNSTABLE, statusWithInventory(setOf("Case.different")))
    }

    @Test
    fun `table contains all required rows`() = PictTable.assertContainsRequiredRows("timeout-recheck")

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `verdict follows the serial recheck`(row: PictRow) {
        val failOnTimeout = row["FailOnTimeout"] == "yes"
        val runs = listOf(row["FirstRun"], row["Recheck"]).filter { it != "none" }
            .map { classify(row["Path"], it, CampaignOptions(rootDir = File("."), failOnTimeout = failOnTimeout)) }
        val trials = AtomicInteger(0)
        val rechecked = mutableListOf<Finding>()

        val finding = TimeoutRecheckGate { rechecked.add(it) }.evaluate { runs[trials.getAndIncrement()] }

        assertEquals(runs.size, trials.get())
        assertEquals(runs.dropLast(1).map { it.finding }, rechecked)
        if (runs.size == 1) {
            assertEquals(runs.single().finding, finding)
            if (row["FirstRun"] == "clear_data_timeout") assertEquals(FindingStatus.TIMEOUT, finding.status)
            return
        }
        val expected = when (row["Recheck"]) {
            "tests_failed" -> FindingStatus.KILLED
            "test_timeout", "test_timeout_forced" -> if (failOnTimeout) FindingStatus.TIMEOUT else FindingStatus.KILLED
            else -> FindingStatus.TIMEOUT
        }
        assertEquals(expected, finding.status)
        assertEquals(row["Recheck"] != "tests_failed", finding.timedOut)
        assertTrue("serial recheck" in finding.detail.orEmpty(), finding.detail)
        // A recheck that never reached the tests must not be reported as a second test timeout.
        assertEquals(row["Recheck"].startsWith("test_timeout"), "timed out again" in finding.detail.orEmpty(), finding.detail)
        val counts = VerdictClassifier.buildCounts(1, listOf(finding), 2, 0, 0, 0, 0)
        assertEquals(if (expected == FindingStatus.KILLED) 0 else 3, tmt.kotlin.model.CampaignReport.computeExitCode(counts))
    }

    /** Shapes the outcome of one run and classifies it with the production code where the path exposes a classifier. */
    private fun classify(path: String, run: String, options: CampaignOptions): TrialResult {
        val timedOut = run.contains("timeout")
        val inBuild = run == "build_timeout"
        val forced = run == "test_timeout_forced"
        val obs = SiteObservation(1, 1, orderMask = 7)
        if (path == "android_e2e") {
            return engine.classifyAndroidReplay(candidate, obs, DomainConstraint.Unconstrained, androidResult(run), { false }, options)
        }
        val phase = if (timedOut) (if (inBuild) TimeoutPhase.PREPARATION else TimeoutPhase.TEST) else null
        val finding = when (path) {
            "worker" -> {
                val failed = if (run == "tests_failed") 1 else 0
                val error = if (run == "infra_error") "worker crashed" else null
                val result = WorkerReplayResult(
                    1, failed, activated = true, infected = true, flippedTests = emptyList(),
                    timedOut = timedOut, forcedKill = forced, workerBroken = error != null, error = error,
                )
                engine.classifyWorkerReplay(candidate, obs, DomainConstraint.Unconstrained, result, false, "", options)
            }
            "gradle_probe" -> {
                val outcome = TestRunOutcome(
                    exitCode = if (run == "tests_passed") 0 else 1,
                    timedOut = timedOut,
                    compilationFailed = false,
                    executedTests = setOf("t"),
                    failedTests = if (run == "tests_failed") setOf("t") else emptySet(),
                    stdout = "",
                    stderr = "",
                    durationMs = 1L,
                    forcedKill = forced,
                    infraFailure = run == "infra_error",
                    timedOutInBuild = inBuild,
                )
                val telemetry = ReplayTelemetry(hasTelemetry = true, activated = true, infected = true, flippedTests = emptyList())
                engine.classifyProbeReplay(candidate, obs, DomainConstraint.Unconstrained, outcome, telemetry, setOf("t"), false, "", options)
            }
            else -> sourceFinding(
                status = when (run) {
                    "test_timeout", "test_timeout_forced" -> if (options.failOnTimeout) FindingStatus.TIMEOUT else FindingStatus.KILLED
                    "tests_failed" -> FindingStatus.KILLED
                    "tests_passed" -> FindingStatus.SOURCE_SURVIVOR
                    else -> FindingStatus.BUILD_ERROR
                },
                timedOut = timedOut,
            )
        }
        return TrialResult(finding, phase)
    }

    private fun androidResult(run: String): AndroidE2EInstrumentResult {
        val clearTimedOut = run == "clear_data_timeout"
        return AndroidE2EInstrumentResult(
            exitCode = if (run == "tests_passed") 0 else 1,
            timedOut = run.contains("timeout"),
            doneMarkerSeen = run == "tests_passed" || run == "tests_failed",
            passed = run == "tests_passed",
            failed = run != "tests_passed",
            activated = !clearTimedOut,
            infected = !clearTimedOut,
            flippedTests = emptyList(),
            obsRelPath = null,
            inlineObsTsv = null,
            rawOutput = "",
            forcedKill = run == "test_timeout_forced",
            clearDataFailed = clearTimedOut,
            clearDataTimedOut = clearTimedOut,
        )
    }

    private fun testTimeout() = TrialResult(sourceFinding(FindingStatus.KILLED, timedOut = true), TimeoutPhase.TEST)

    private fun sourceFinding(status: FindingStatus, timedOut: Boolean = false) = Finding(
        id = candidate.id, status = status, evidence = EvidenceTag.SOURCE_REPLAY, file = "Lib.kt", line = 1, column = 1,
        rule = candidate.rule, expression = candidate.expression, mutation = candidate.mutation, timedOut = timedOut,
        detail = if (timedOut) "exceeded timeout" else null,
    )

    @Test
    fun `an unconfirmed timeout keeps no gap evidence and explains the contradiction`() {
        val passed = sourceFinding(FindingStatus.SOURCE_SURVIVOR).copy(suppression = "baseline", replacement = "x >= 0")
        val runs = ArrayDeque(listOf(testTimeout(), TrialResult(passed)))
        val finding = TimeoutRecheckGate().evaluate { runs.removeFirst() }
        assertEquals(FindingStatus.TIMEOUT, finding.status)
        assertNull(finding.suppression)
        assertNull(finding.replacement)
        assertTrue("exceeded timeout" in finding.detail!! && "source-survivor" in finding.detail!!, finding.detail)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `an android data reset timeout is neither rechecked nor confirmed`(failOnTimeout: Boolean) {
        val options = CampaignOptions(rootDir = File("."), failOnTimeout = failOnTimeout)
        val reset = classify("android_e2e", "clear_data_timeout", options)
        assertEquals(TimeoutPhase.PREPARATION, reset.timeoutPhase)
        val trials = AtomicInteger(0)
        val alone = TimeoutRecheckGate { fail<Unit>("must not be rechecked") }.evaluate { reset.also { trials.incrementAndGet() } }
        assertEquals(1 to FindingStatus.TIMEOUT, trials.get() to alone.status)

        // The tests timed out once, but the recheck never reached them.
        val runs = ArrayDeque(listOf(classify("android_e2e", "test_timeout", options), reset))
        val unconfirmed = TimeoutRecheckGate().evaluate { runs.removeFirst() }
        assertEquals(FindingStatus.TIMEOUT, unconfirmed.status)
        assertTrue("not confirmed by the serial recheck (timeout: " in unconfirmed.detail.orEmpty(), unconfirmed.detail)
    }

    @Test
    fun `a pinned acquire waits for its device and leaves the others free`() {
        val devices = DevicePool(listOf("a", "b", "c"))
        assertEquals("b", devices.acquire("b"))
        assertEquals(listOf("a", "c"), listOf(devices.acquire(), devices.acquire()))
        assertThrows(IllegalArgumentException::class.java) { devices.acquire("unknown") }
        val pool = Executors.newSingleThreadExecutor()
        try {
            val waiting = pool.submit(Callable { devices.acquire("b") })
            devices.release("a")
            assertThrows(TimeoutException::class.java) { waiting.get(200, TimeUnit.MILLISECONDS) }
            devices.release("b")
            assertEquals("b", waiting.get(20, TimeUnit.SECONDS))
            assertEquals("a", devices.acquire())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `rechecks run alone while other trials run in parallel`() {
        val gate = TimeoutRecheckGate()
        val active = AtomicInteger(0)
        val maxParallel = AtomicInteger(0)
        val overlapsInRecheck = AtomicInteger(0)
        val rechecks = AtomicInteger(0)
        val firstRunsStarted = CountDownLatch(4)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val tasks = (0 until 24).map { index ->
                Callable {
                    val runs = AtomicInteger(0)
                    gate.evaluate {
                        val isRecheck = runs.getAndIncrement() == 1
                        maxParallel.accumulateAndGet(active.incrementAndGet(), ::maxOf)
                        firstRunsStarted.countDown()
                        firstRunsStarted.await(5, TimeUnit.SECONDS)
                        repeat(5) {
                            if (isRecheck && active.get() != 1) overlapsInRecheck.incrementAndGet()
                            Thread.sleep(1)
                        }
                        if (isRecheck) rechecks.incrementAndGet()
                        active.decrementAndGet()
                        if (index % 3 == 0) testTimeout() else TrialResult(sourceFinding(FindingStatus.KILLED))
                    }
                }
            }
            assertTimeoutPreemptively(Duration.ofSeconds(20)) { pool.invokeAll(tasks).forEach { it.get() } }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(8, rechecks.get())
        assertEquals(0, overlapsInRecheck.get())
        assertEquals(4, maxParallel.get(), "first runs must stay parallel")
    }

    @Test
    fun `a failing trial releases the gate`() {
        val gate = TimeoutRecheckGate()
        val runs = AtomicInteger(0)
        val failure = runCatching {
            gate.evaluate { if (runs.getAndIncrement() == 0) testTimeout() else error("boom") }
        }.exceptionOrNull()
        assertEquals("boom", failure?.message)
        val pool = Executors.newSingleThreadExecutor()
        try {
            val next = pool.submit(Callable { gate.evaluate { TrialResult(sourceFinding(FindingStatus.KILLED)) } })
            assertEquals(FindingStatus.KILLED, next.get(5, TimeUnit.SECONDS).status)
        } finally {
            pool.shutdownNow()
        }
    }

    companion object {
        @JvmStatic
        fun rows() = PictTable.rows("timeout-recheck")
    }
}
