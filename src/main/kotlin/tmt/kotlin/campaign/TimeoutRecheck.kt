package tmt.kotlin.campaign

import tmt.kotlin.model.Finding
import tmt.kotlin.model.FindingStatus
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/** What a mutant trial was doing when its time limit expired. */
internal enum class TimeoutPhase {
    /** The tests had not started: a build, or resetting the app data of an Android device. */
    PREPARATION,
    TEST,
}

/**
 * Result of one mutant trial. The phase is recorded by the code that ran the trial, because a [Finding] cannot tell
 * them apart: with `--fail-on-timeout`, a timed-out `pm clear` and a timed-out test are both `timeout`.
 */
internal data class TrialResult(
    val finding: Finding,
    val timeoutPhase: TimeoutPhase? = null,
    val deterministicTimeout: Boolean = false,
) {
    val isTestTimeout: Boolean get() = timeoutPhase == TimeoutPhase.TEST
}

/**
 * Runs mutant trials so that a timeout caused by parallel load never counts as a detection. Trials share the gate;
 * a trial whose tests timed out runs once more while holding it exclusively, so no other mutant competes for the machine.
 *
 * The caller sees only the final verdict and therefore never journals an unconfirmed one. A trial must not wait for
 * something held by a thread outside the gate, because the exclusive rerun waits for all running trials. Modeled in
 * `verification/tla/TimeoutRecheck.tla`.
 */
internal class TimeoutRecheckGate(private val onRecheck: (Finding) -> Unit = {}) {
    // Fair, so that a steady stream of parallel trials cannot starve a rerun.
    private val lock = ReentrantReadWriteLock(true)

    fun evaluate(trial: () -> TrialResult): Finding {
        val first = lock.read(trial)
        if (first.deterministicTimeout || !first.isTestTimeout) return first.finding
        onRecheck(first.finding)
        val recheck = lock.write(trial)
        if (recheck.deterministicTimeout) return recheck.finding
        return resolve(first, recheck)
    }

    /**
     * [first] timed out and [recheck] is the serial rerun. A test failure or another test timeout confirms the mutant's
     * effect; any other outcome contradicts [first], so neither is trusted and the mutant stays incomplete.
     */
    private fun resolve(first: TrialResult, recheck: TrialResult): Finding {
        val finding = recheck.finding
        return when {
            recheck.isTestTimeout -> finding.copy(detail = "${finding.detail}; timed out again in the serial recheck")
            finding.status == FindingStatus.KILLED -> finding.copy(detail = "Timed out at first; tests failed in the serial recheck")
            else -> first.finding.copy(
                status = FindingStatus.TIMEOUT,
                detail = "${first.finding.detail}; not confirmed by the serial recheck (${finding.status.jsonName}" +
                    "${finding.detail?.let { ": $it" }.orEmpty()}). Increase --timeout or lower --jobs",
            )
        }
    }
}
