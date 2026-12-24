---- MODULE ReplayTimeout ----
\* Verdict of one mutant whose run can time out while building, while preparing a device (Android `pm clear`), or in the
\* tests. Only a timeout of the tests is evidence, and only after a serial recheck.
CONSTANTS
    FailOnTimeout,            \* BOOLEAN: --fail-on-timeout flag
    AllowBuildTimeoutAsKilled, \* BOOLEAN: negative switch (FALSE in valid model)
    PreparationCountsAsTest,  \* BOOLEAN: negative switch (FALSE in valid model)
    AllowUnconfirmedKill      \* BOOLEAN: negative switch (FALSE in valid model)

VARIABLES
    phase,         \* "BUILD" | "PREPARE" | "TEST" | "RECHECK" | "DONE"
    timeoutPhase,  \* "NONE" | "BUILD" | "PREPARE" | "TEST": where the first run timed out
    recheck,       \* "NONE" | "TIMEOUT" | "FAILED" | "OTHER": outcome of the serial recheck
    verdict        \* "PENDING" | "KILLED" | "TIMEOUT_INCOMPLETE" | "BUILD_ERROR" | "SURVIVED"

vars == <<phase, timeoutPhase, recheck, verdict>>

Init ==
    /\ phase = "BUILD"
    /\ timeoutPhase = "NONE"
    /\ recheck = "NONE"
    /\ verdict = "PENDING"

BuildSucceeds ==
    /\ phase = "BUILD"
    /\ phase' \in {"PREPARE", "TEST"}
    /\ UNCHANGED <<timeoutPhase, recheck, verdict>>

PreparationSucceeds ==
    /\ phase = "PREPARE"
    /\ phase' = "TEST"
    /\ UNCHANGED <<timeoutPhase, recheck, verdict>>

PreparationTimesOut ==
    /\ phase = "PREPARE"
    /\ timeoutPhase' = "PREPARE"
    /\ IF PreparationCountsAsTest
       THEN phase' = "RECHECK" /\ UNCHANGED verdict
       ELSE phase' = "DONE" /\ verdict' = "TIMEOUT_INCOMPLETE"
    /\ UNCHANGED recheck

BuildTimesOut ==
    /\ phase = "BUILD"
    /\ phase' = "DONE"
    /\ timeoutPhase' = "BUILD"
    /\ verdict' = IF AllowBuildTimeoutAsKilled THEN "KILLED" ELSE "BUILD_ERROR"
    /\ UNCHANGED recheck

TestTimesOut ==
    /\ phase = "TEST"
    /\ phase' = "RECHECK"
    /\ timeoutPhase' = "TEST"
    /\ UNCHANGED <<recheck, verdict>>

\* "OTHER": the tests passed, the rebuild or the preparation failed or timed out, or the run was unstable.
RecheckCompletes ==
    /\ phase = "RECHECK"
    /\ phase' = "DONE"
    /\ recheck' \in {"TIMEOUT", "FAILED", "OTHER"}
    /\ verdict' = CASE recheck' = "FAILED" -> "KILLED"
                    [] recheck' = "TIMEOUT" -> IF FailOnTimeout THEN "TIMEOUT_INCOMPLETE" ELSE "KILLED"
                    [] OTHER -> IF AllowUnconfirmedKill THEN "KILLED" ELSE "TIMEOUT_INCOMPLETE"
    /\ UNCHANGED timeoutPhase

TestCompletes ==
    /\ phase = "TEST"
    /\ phase' = "DONE"
    /\ timeoutPhase' = "NONE"
    /\ verdict' \in {"KILLED", "SURVIVED"}
    /\ UNCHANGED recheck

DoneStutter ==
    /\ phase = "DONE"
    /\ UNCHANGED vars

Next ==
    \/ BuildSucceeds
    \/ BuildTimesOut
    \/ PreparationSucceeds
    \/ PreparationTimesOut
    \/ TestTimesOut
    \/ RecheckCompletes
    \/ TestCompletes
    \/ DoneStutter

Spec == Init /\ [][Next]_vars

BuildTimeoutNeverKilled ==
    (timeoutPhase = "BUILD") => (verdict = "BUILD_ERROR")

PreparationTimeoutIsIncomplete ==
    (phase = "DONE" /\ timeoutPhase = "PREPARE") => (recheck = "NONE" /\ verdict = "TIMEOUT_INCOMPLETE")

FailedRecheckIsKilled ==
    (phase = "DONE" /\ recheck = "FAILED") => (verdict = "KILLED")

TestTimeoutHonorsFlag ==
    (phase = "DONE" /\ recheck = "TIMEOUT") =>
        (IF FailOnTimeout THEN verdict = "TIMEOUT_INCOMPLETE" ELSE verdict = "KILLED")

UnconfirmedTimeoutIsIncomplete ==
    (phase = "DONE" /\ timeoutPhase = "TEST" /\ recheck = "OTHER") => (verdict = "TIMEOUT_INCOMPLETE")

====
