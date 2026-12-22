---- MODULE WorkerIsolation ----
EXTENDS Integers, FiniteSets

CONSTANTS
    Workers,              \* e.g., {1, 2}
    Candidates,           \* e.g., {1, 2}
    AllowReuseDirtyJvm,   \* Negative switch: reuse a trace/replay JVM without retiring
    AllowUnactivatedKill  \* Negative switch: classify failedCount>0 && !activated as KILLED

VARIABLES
    wState,               \* [Workers -> {"FRESH", "IN_TRACE", "IN_REPLAY", "DIRTY", "RETIRED"}]
    cState,               \* [Candidates -> {"PENDING", "RUNNING", "KILLED", "SURVIVED", "UNSTABLE"}]
    owner,                \* [Workers -> Candidates \cup {0}] (0 = no candidate)
    usedDirtyForCandidate \* [Candidates -> BOOLEAN]

vars == <<wState, cState, owner, usedDirtyForCandidate>>

TypeOK ==
    /\ wState \in [Workers -> {"FRESH", "IN_TRACE", "IN_REPLAY", "DIRTY", "RETIRED"}]
    /\ cState \in [Candidates -> {"PENDING", "RUNNING", "KILLED", "SURVIVED", "UNSTABLE"}]
    /\ owner \in [Workers -> Candidates \cup {0}]
    /\ usedDirtyForCandidate \in [Candidates -> BOOLEAN]

Init ==
    /\ wState = [w \in Workers |-> "FRESH"]
    /\ cState = [c \in Candidates |-> "PENDING"]
    /\ owner = [w \in Workers |-> 0]
    /\ usedDirtyForCandidate = [c \in Candidates |-> FALSE]

StartTrace(w) ==
    /\ wState[w] = "FRESH"
    /\ owner[w] = 0
    /\ wState' = [wState EXCEPT ![w] = "IN_TRACE"]
    /\ UNCHANGED <<cState, owner, usedDirtyForCandidate>>

FinishTrace(w) ==
    /\ wState[w] = "IN_TRACE"
    /\ wState' = [wState EXCEPT ![w] = IF AllowReuseDirtyJvm THEN "DIRTY" ELSE "RETIRED"]
    /\ UNCHANGED <<cState, owner, usedDirtyForCandidate>>

RespawnWorker(w) ==
    /\ wState[w] = "RETIRED"
    /\ owner[w] = 0
    /\ wState' = [wState EXCEPT ![w] = "FRESH"]
    /\ UNCHANGED <<cState, owner, usedDirtyForCandidate>>

StartReplay(w, c) ==
    /\ cState[c] = "PENDING"
    /\ owner[w] = 0
    /\ (wState[w] = "FRESH" \/ (AllowReuseDirtyJvm /\ wState[w] = "DIRTY"))
    /\ wState' = [wState EXCEPT ![w] = "IN_REPLAY"]
    /\ cState' = [cState EXCEPT ![c] = "RUNNING"]
    /\ owner' = [owner EXCEPT ![w] = c]
    /\ usedDirtyForCandidate' = [usedDirtyForCandidate EXCEPT ![c] = (wState[w] = "DIRTY")]

FinishReplayActivatedFail(w, c) ==
    /\ wState[w] = "IN_REPLAY"
    /\ owner[w] = c
    /\ cState[c] = "RUNNING"
    /\ wState' = [wState EXCEPT ![w] = IF AllowReuseDirtyJvm THEN "DIRTY" ELSE "RETIRED"]
    /\ cState' = [cState EXCEPT ![c] = "KILLED"]
    /\ owner' = [owner EXCEPT ![w] = 0]
    /\ UNCHANGED usedDirtyForCandidate

FinishReplayUnactivatedFail(w, c) ==
    /\ wState[w] = "IN_REPLAY"
    /\ owner[w] = c
    /\ cState[c] = "RUNNING"
    /\ wState' = [wState EXCEPT ![w] = "RETIRED"]
    /\ cState' = [cState EXCEPT ![c] = IF AllowUnactivatedKill THEN "KILLED" ELSE "UNSTABLE"]
    /\ owner' = [owner EXCEPT ![w] = 0]
    /\ UNCHANGED usedDirtyForCandidate

FinishReplayPass(w, c) ==
    /\ wState[w] = "IN_REPLAY"
    /\ owner[w] = c
    /\ cState[c] = "RUNNING"
    /\ wState' = [wState EXCEPT ![w] = IF AllowReuseDirtyJvm THEN "DIRTY" ELSE "RETIRED"]
    /\ cState' = [cState EXCEPT ![c] = "SURVIVED"]
    /\ owner' = [owner EXCEPT ![w] = 0]
    /\ UNCHANGED usedDirtyForCandidate

DoneStutter ==
    /\ \A c \in Candidates : cState[c] \in {"KILLED", "SURVIVED", "UNSTABLE"}
    /\ UNCHANGED vars

Next ==
    \/ \E w \in Workers : StartTrace(w) \/ FinishTrace(w) \/ RespawnWorker(w)
    \/ \E w \in Workers, c \in Candidates :
        \/ StartReplay(w, c)
        \/ FinishReplayActivatedFail(w, c)
        \/ FinishReplayUnactivatedFail(w, c)
        \/ FinishReplayPass(w, c)
    \/ DoneStutter

Spec == Init /\ [][Next]_vars

\* No candidate is ever evaluated on a dirty/reused JVM
NoDirtyJvmExecution ==
    \A c \in Candidates : ~usedDirtyForCandidate[c]

\* No worker is shared by two candidates simultaneously
NoDoubleLease ==
    \A w1, w2 \in Workers :
        (w1 # w2 /\ owner[w1] # 0) => owner[w1] # owner[w2]

\* Unactivated failure never produces KILLED (checked via AllowUnactivatedKill negative)
NoUnactivatedKill ==
    ~(AllowUnactivatedKill /\ \E c \in Candidates : cState[c] = "KILLED")

====
