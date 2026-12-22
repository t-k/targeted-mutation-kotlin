---- MODULE WorkerSelection ----
CONSTANTS
    AllowUnsafeWorkerFallback \* BOOLEAN: negative test switch (FALSE in valid model)

VARIABLES
    filtered,          \* BOOLEAN: test selection filters active
    envCompatible,     \* BOOLEAN: Gradle Test env (workingDir, jvmArgs, sysProps, env) reproducible in worker
    exported,          \* BOOLEAN: classpath/test-classes/env metadata exported
    workerTraceFailed, \* BOOLEAN: in-process worker trace reported failure
    gradleBaselineFailed, \* BOOLEAN: Gradle baseline confirmation reported failure
    phase,             \* "start" | "worker_trace" | "gradle_confirm" | "replay" | "stop"
    worker             \* BOOLEAN: whether persistent worker pool is active for replay

vars == <<filtered, envCompatible, exported, workerTraceFailed, gradleBaselineFailed, phase, worker>>

Init ==
    /\ filtered \in BOOLEAN
    /\ envCompatible \in BOOLEAN
    /\ exported \in BOOLEAN
    /\ workerTraceFailed \in BOOLEAN
    /\ gradleBaselineFailed \in BOOLEAN
    /\ phase = "start"
    /\ worker = FALSE

StartWorkerTrace ==
    /\ phase = "start"
    /\ exported /\ ~filtered /\ envCompatible
    /\ phase' = "worker_trace"
    /\ worker' = TRUE
    /\ UNCHANGED <<filtered, envCompatible, exported, workerTraceFailed, gradleBaselineFailed>>

StartGradleBaseline ==
    /\ phase = "start"
    /\ ~(exported /\ ~filtered /\ envCompatible)
    /\ phase' = "gradle_confirm"
    /\ worker' = FALSE
    /\ UNCHANGED <<filtered, envCompatible, exported, workerTraceFailed, gradleBaselineFailed>>

WorkerTraceStep ==
    /\ phase = "worker_trace"
    /\ IF workerTraceFailed THEN
           /\ phase' = "gradle_confirm"
           \* Must disable worker when falling back to Gradle confirmation
           /\ worker' = AllowUnsafeWorkerFallback
       ELSE
           /\ phase' = "replay"
           /\ UNCHANGED worker
    /\ UNCHANGED <<filtered, envCompatible, exported, workerTraceFailed, gradleBaselineFailed>>

GradleConfirmStep ==
    /\ phase = "gradle_confirm"
    /\ IF gradleBaselineFailed THEN
           /\ phase' = "stop"
           /\ UNCHANGED worker
       ELSE
           /\ phase' = "replay"
           /\ UNCHANGED worker
    /\ UNCHANGED <<filtered, envCompatible, exported, workerTraceFailed, gradleBaselineFailed>>

DoneStutter ==
    /\ phase \in {"replay", "stop"}
    /\ UNCHANGED vars

Next ==
    \/ StartWorkerTrace
    \/ StartGradleBaseline
    \/ WorkerTraceStep
    \/ GradleConfirmStep
    \/ DoneStutter

Spec == Init /\ [][Next]_vars

Safe ==
    /\ (filtered => ~worker)
    /\ (~envCompatible => ~worker)
    /\ (worker => exported)
    /\ (phase = "replay" /\ workerTraceFailed => ~worker)
    /\ (phase = "replay" /\ ~worker => ~gradleBaselineFailed)

====
