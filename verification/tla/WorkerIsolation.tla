---- MODULE WorkerIsolation ----
EXTENDS Integers, FiniteSets

CONSTANTS
    Workers,              \* e.g., {1, 2}
    Candidates,           \* e.g., {1, 2}
    AllowReuseDirtyJvm,   \* Negative switch: reuse a trace/replay JVM without retiring
    MaxLiveJvms, AllowBudgetOverflow,
    AllowUnactivatedKill  \* Negative switch: classify failedCount>0 && !activated as KILLED

VARIABLES
    wState,               \* [Workers -> {"FRESH", "IN_TRACE", "IN_REPLAY", "DIRTY", "RETIRED"}]
    cState,               \* [Candidates -> {"PENDING", "RUNNING", "KILLED", "SURVIVED", "UNSTABLE"}]
    owner,                \* [Workers -> Candidates \cup {0}] (0 = no candidate)
    cActivated, retiringJvms,
    usedDirtyForCandidate \* [Candidates -> BOOLEAN]

vars == <<wState, cState, owner, usedDirtyForCandidate, cActivated, retiringJvms>>

\* DIRTY still occupies a JVM until retirement starts.
activeJvms == Cardinality({w \in Workers : wState[w] \in {"IN_TRACE", "IN_REPLAY", "DIRTY"}})
readyJvms == Cardinality({w \in Workers : wState[w] = "FRESH"})
liveJvms == retiringJvms + activeJvms + readyJvms
LiveJvmBudget == liveJvms <= MaxLiveJvms

TypeOK ==
    /\ retiringJvms \in Nat
    /\ cActivated \in [Candidates -> BOOLEAN]
    /\ wState \in [Workers -> {"FRESH", "IN_TRACE", "IN_REPLAY", "DIRTY", "RETIRED"}]
    /\ cState \in [Candidates -> {"PENDING", "RUNNING", "KILLED", "SURVIVED", "UNSTABLE"}]
    /\ owner \in [Workers -> Candidates \cup {0}]
    /\ usedDirtyForCandidate \in [Candidates -> BOOLEAN]

Init ==
    /\ retiringJvms = 0
    /\ cActivated = [c \in Candidates |-> FALSE]
    /\ wState = [w \in Workers |-> "FRESH"]
    /\ cState = [c \in Candidates |-> "PENDING"]
    /\ owner = [w \in Workers |-> 0]
    /\ usedDirtyForCandidate = [c \in Candidates |-> FALSE]

Pending == \E c \in Candidates : cState[c] = "PENDING"

StartTrace(w) ==
    /\ Pending
    /\ wState[w] = "FRESH"
    /\ owner[w] = 0
    /\ wState' = [wState EXCEPT ![w] = "IN_TRACE"]
    /\ UNCHANGED <<cState, owner, usedDirtyForCandidate, cActivated, retiringJvms>>

FinishTrace(w) ==
    /\ wState[w] = "IN_TRACE"
    /\ wState' = [wState EXCEPT ![w] = "DIRTY"]
    /\ UNCHANGED <<cState, owner, usedDirtyForCandidate, cActivated, retiringJvms>>

\* Release the slot immediately, but charge the old JVM until exit.
RetireStart(w) ==
    /\ wState[w] = "DIRTY"
    /\ wState' = [wState EXCEPT ![w] = "RETIRED"]
    /\ retiringJvms' = retiringJvms + 1
    /\ UNCHANGED <<cState, owner, usedDirtyForCandidate, cActivated>>

RetireFinish ==
    /\ retiringJvms > 0
    /\ retiringJvms' = retiringJvms - 1
    /\ UNCHANGED <<wState, cState, owner, usedDirtyForCandidate, cActivated>>

RespawnWorker(w) ==
    /\ Pending
    /\ wState[w] = "RETIRED"
    /\ (AllowBudgetOverflow \/ liveJvms < MaxLiveJvms)
    /\ owner[w] = 0
    /\ wState' = [wState EXCEPT ![w] = "FRESH"]
    /\ UNCHANGED <<cState, owner, usedDirtyForCandidate, cActivated, retiringJvms>>

StartReplay(w, c) ==
    /\ cState[c] = "PENDING"
    /\ owner[w] = 0
    /\ (wState[w] = "FRESH" \/ (AllowReuseDirtyJvm /\ wState[w] = "DIRTY"))
    /\ wState' = [wState EXCEPT ![w] = "IN_REPLAY"]
    /\ cState' = [cState EXCEPT ![c] = "RUNNING"]
    /\ owner' = [owner EXCEPT ![w] = c]
    /\ usedDirtyForCandidate' = [usedDirtyForCandidate EXCEPT ![c] = (wState[w] = "DIRTY")]
    /\ UNCHANGED <<cActivated, retiringJvms>>

FinishReplay(w, c, activated, failed) ==
    /\ wState[w] = "IN_REPLAY"
    /\ owner[w] = c
    /\ cState[c] = "RUNNING"
    /\ wState' = [wState EXCEPT ![w] = "DIRTY"]
    /\ cActivated' = [cActivated EXCEPT ![c] = activated]
    /\ cState' = [cState EXCEPT ![c] =
        IF ~failed THEN "SURVIVED"
        ELSE IF activated \/ AllowUnactivatedKill THEN "KILLED" ELSE "UNSTABLE"]
    /\ owner' = [owner EXCEPT ![w] = 0]
    /\ UNCHANGED <<usedDirtyForCandidate, retiringJvms>>

Done ==
    /\ \A c \in Candidates : cState[c] \in {"KILLED", "SURVIVED", "UNSTABLE"}
    /\ activeJvms = 0
    /\ retiringJvms = 0

Dispatch == \E w \in Workers, c \in Candidates : StartReplay(w, c)

Progress ==
    \/ RetireFinish
    \/ \E w \in Workers : FinishTrace(w) \/ RetireStart(w) \/ RespawnWorker(w)
    \/ \E w \in Workers, c \in Candidates, activated \in BOOLEAN, failed \in BOOLEAN :
        FinishReplay(w, c, activated, failed)

Next ==
    \/ \E w \in Workers : StartTrace(w)
    \/ Dispatch
    \/ Progress
    \/ Done /\ UNCHANGED vars

\* Repeated traces can enable dispatch intermittently. Once pending work
\* is exhausted, only finitely many completion and retirement steps remain.
Spec == Init /\ [][Next]_vars /\ SF_vars(Dispatch) /\ WF_vars(Progress)
Liveness == <>Done

\* No candidate is ever evaluated on a dirty/reused JVM
NoDirtyJvmExecution ==
    \A c \in Candidates : ~usedDirtyForCandidate[c]

\* No worker is shared by two candidates simultaneously
NoDoubleLease ==
    \A w1, w2 \in Workers :
        (w1 # w2 /\ owner[w1] # 0) => owner[w1] # owner[w2]

\* Unactivated failure never produces KILLED (checked via AllowUnactivatedKill negative)
NoUnactivatedKill ==
    \A c \in Candidates : cState[c] = "KILLED" => cActivated[c]

====
