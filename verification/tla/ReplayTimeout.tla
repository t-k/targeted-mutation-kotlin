---- MODULE ReplayTimeout ----
CONSTANTS
    FailOnTimeout,            \* BOOLEAN: --fail-on-timeout flag
    AllowBuildTimeoutAsKilled \* BOOLEAN: negative switch (FALSE in valid model)

VARIABLES
    phase,         \* "BUILD" | "TEST" | "DONE"
    timeoutPhase,  \* "NONE" | "BUILD" | "TEST"
    verdict        \* "PENDING" | "KILLED" | "TIMEOUT_INCOMPLETE" | "BUILD_ERROR" | "SURVIVED"

vars == <<phase, timeoutPhase, verdict>>

Init ==
    /\ phase = "BUILD"
    /\ timeoutPhase = "NONE"
    /\ verdict = "PENDING"

BuildSucceeds ==
    /\ phase = "BUILD"
    /\ phase' = "TEST"
    /\ UNCHANGED <<timeoutPhase, verdict>>

BuildTimesOut ==
    /\ phase = "BUILD"
    /\ phase' = "DONE"
    /\ timeoutPhase' = "BUILD"
    /\ verdict' = IF AllowBuildTimeoutAsKilled THEN "KILLED" ELSE "BUILD_ERROR"

TestTimesOut ==
    /\ phase = "TEST"
    /\ phase' = "DONE"
    /\ timeoutPhase' = "TEST"
    /\ verdict' = IF FailOnTimeout THEN "TIMEOUT_INCOMPLETE" ELSE "KILLED"

TestCompletes ==
    /\ phase = "TEST"
    /\ phase' = "DONE"
    /\ timeoutPhase' = "NONE"
    /\ verdict' \in {"KILLED", "SURVIVED"}

DoneStutter ==
    /\ phase = "DONE"
    /\ UNCHANGED vars

Next ==
    \/ BuildSucceeds
    \/ BuildTimesOut
    \/ TestTimesOut
    \/ TestCompletes
    \/ DoneStutter

Spec == Init /\ [][Next]_vars

BuildTimeoutNeverKilled ==
    (timeoutPhase = "BUILD") => (verdict = "BUILD_ERROR")

TestTimeoutHonorsFlag ==
    (timeoutPhase = "TEST") =>
        (IF FailOnTimeout THEN verdict = "TIMEOUT_INCOMPLETE" ELSE verdict = "KILLED")

====
