---- MODULE TimeoutRecheck ----
\* Parallel mutant trials with one serial recheck per test timeout (TimeoutRecheckGate in TimeoutRecheck.kt).
\* The gate is a fair reader/writer lock, modeled as a FIFO queue: trials are readers, a recheck is the writer, and a
\* waiting writer also holds back the readers behind it. An optional audit then judges the mutant again: its worker first
\* takes one of the limited audit slots, outside the gate, and keeps it for the audit trial and that trial's recheck.
EXTENDS Integers, Sequences, FiniteSets, TLC

CONSTANTS
    Mutants,              \* Set of mutant IDs, each evaluated by its own worker
    Stream,               \* Subset of Mutants that starts over forever: a steady stream of short parallel trials
    AuditSlots,           \* Number of concurrent audits
    FailOnTimeout,        \* BOOLEAN: --fail-on-timeout flag
    \* Negative switches, all FALSE in a valid model
    SkipRecheck,          \* The first timeout is final
    SharedRecheck,        \* A recheck runs next to other trials
    HoldGateForAuditSlot, \* A worker waits for an audit slot while it is still inside the gate
    UnfairGate,           \* Readers may overtake a waiting writer
    RecordBeforeAudit     \* The verdict is recorded before the audit can change it

VARIABLES
    behavior,  \* mutant -> "loops" (always times out) | "slow" (passes, but may time out under load)
               \*         | "fails" | "slowFails" (fails, but may time out under load)
    stage,     \* mutant -> "idle" | "queued" | a run | "needSlot" | "done"
    queue,     \* Sequence of <<mutant, run>> waiting for the gate
    loaded,    \* mutant -> BOOLEAN: another trial overlapped the current run
    slots,     \* Set of mutants holding an audit slot
    probe,     \* mutant -> verdict before the audit
    audit,     \* mutant -> "NONE" or the verdict of the audit
    recorded   \* mutant -> sequence of verdicts written to the checkpoint and the report

vars == <<behavior, stage, queue, loaded, slots, probe, audit, recorded>>

Reads == {"trial", "audit"}
Writes == {"recheck", "auditRecheck"}
Running == {m \in Mutants : stage[m] \in Reads \cup Writes}
Writers == {m \in Mutants : stage[m] \in Writes}
GateHolders == Running \cup {m \in Mutants : HoldGateForAuditSlot /\ stage[m] = "needSlot"}

Init ==
    /\ behavior \in {b \in [Mutants -> {"loops", "slow", "fails", "slowFails"}] : \A m \in Stream : b[m] = "fails"}
    /\ stage = [m \in Mutants |-> "idle"]
    /\ queue = <<>>
    /\ loaded = [m \in Mutants |-> FALSE]
    /\ slots = {}
    /\ probe = [m \in Mutants |-> "PENDING"]
    /\ audit = [m \in Mutants |-> "NONE"]
    /\ recorded = [m \in Mutants |-> <<>>]

\* --- Gate ---

Request(m, run) ==
    /\ stage' = [stage EXCEPT ![m] = "queued"]
    /\ queue' = Append(queue, <<m, run>>)

CanEnter(run) ==
    IF SharedRecheck THEN TRUE
    ELSE IF run \in Reads THEN Writers = {}
    ELSE GateHolders = {}

RemoveAt(s, i) == SubSeq(s, 1, i - 1) \o SubSeq(s, i + 1, Len(s))

\* Entering marks every overlapping run, including the new one, as loaded.
Enter(i) ==
    LET m == queue[i][1]
        run == queue[i][2]
    IN  /\ CanEnter(run)
        /\ stage' = [stage EXCEPT ![m] = run]
        /\ loaded' = [x \in Mutants |-> IF x = m THEN Running # {} ELSE loaded[x] \/ x \in Running]
        /\ queue' = RemoveAt(queue, i)
        /\ UNCHANGED <<behavior, slots, probe, audit, recorded>>

EnterGate == \E i \in 1..Len(queue) : (i = 1 \/ UnfairGate) /\ Enter(i)

\* --- Outcome of one run ---

MayTimeOut(m) == behavior[m] = "loops" \/ (behavior[m] \in {"slow", "slowFails"} /\ loaded[m])
MayComplete(m) == behavior[m] # "loops"

TimeoutVerdict == IF FailOnTimeout THEN "INCOMPLETE" ELSE "KILLED"
CompletedVerdict(m) == IF behavior[m] = "slow" THEN "SURVIVED" ELSE "KILLED"
\* A recheck that completes without a test failure contradicts the timeout.
RecheckVerdict(v) == IF v = "SURVIVED" THEN "INCOMPLETE" ELSE v
\* The mutated source may behave differently from the probe.
SourceVerdicts(m) == {"KILLED", "SURVIVED"}

\* --- Probe verdict, optional audit, record ---

Record(m, v) == recorded' = [recorded EXCEPT ![m] = Append(@, v)]

Finish(m, v) ==
    IF m \in Stream
    THEN stage' = [stage EXCEPT ![m] = "idle"] /\ UNCHANGED recorded
    ELSE stage' = [stage EXCEPT ![m] = "done"] /\ Record(m, v)

DecideProbe(m, v) ==
    /\ UNCHANGED <<behavior, queue, loaded, slots, audit>>
    /\ probe' = [probe EXCEPT ![m] = v]
    /\ \/ Finish(m, v)
       \/ /\ v # "INCOMPLETE" /\ m \notin Stream
          /\ stage' = [stage EXCEPT ![m] = "needSlot"]
          /\ IF RecordBeforeAudit THEN Record(m, v) ELSE UNCHANGED recorded

DecideAudit(m, v) ==
    /\ UNCHANGED <<behavior, queue, loaded, probe>>
    /\ audit' = [audit EXCEPT ![m] = v]
    /\ slots' = slots \ {m}
    /\ Finish(m, IF v = probe[m] THEN v ELSE "INCOMPLETE")

Start(m) ==
    /\ stage[m] = "idle"
    /\ Request(m, "trial")
    /\ UNCHANGED <<behavior, loaded, slots, probe, audit, recorded>>

EndTrial(m) ==
    /\ stage[m] = "trial"
    /\ \/ MayComplete(m) /\ DecideProbe(m, CompletedVerdict(m))
       \/ /\ MayTimeOut(m)
          /\ IF SkipRecheck
             THEN DecideProbe(m, TimeoutVerdict)
             ELSE Request(m, "recheck") /\ UNCHANGED <<behavior, loaded, slots, probe, audit, recorded>>

EndRecheck(m) ==
    /\ stage[m] = "recheck"
    /\ \/ MayComplete(m) /\ DecideProbe(m, RecheckVerdict(CompletedVerdict(m)))
       \/ MayTimeOut(m) /\ DecideProbe(m, TimeoutVerdict)

TakeAuditSlot(m) ==
    /\ stage[m] = "needSlot"
    /\ Cardinality(slots) < AuditSlots
    /\ slots' = slots \cup {m}
    /\ Request(m, "audit")
    /\ UNCHANGED <<behavior, loaded, probe, audit, recorded>>

EndAudit(m) ==
    /\ stage[m] = "audit"
    /\ \/ MayComplete(m) /\ \E v \in SourceVerdicts(m) : DecideAudit(m, v)
       \/ /\ MayTimeOut(m)
          /\ IF SkipRecheck
             THEN DecideAudit(m, TimeoutVerdict)
             ELSE Request(m, "auditRecheck") /\ UNCHANGED <<behavior, loaded, slots, probe, audit, recorded>>

EndAuditRecheck(m) ==
    /\ stage[m] = "auditRecheck"
    /\ \/ MayComplete(m) /\ \E v \in SourceVerdicts(m) : DecideAudit(m, RecheckVerdict(v))
       \/ MayTimeOut(m) /\ DecideAudit(m, TimeoutVerdict)

AllDone ==
    /\ \A m \in Mutants : stage[m] = "done"
    /\ UNCHANGED vars

Step(m) == Start(m) \/ EndTrial(m) \/ EndRecheck(m) \/ TakeAuditSlot(m) \/ EndAudit(m) \/ EndAuditRecheck(m)

Next == EnterGate \/ (\E m \in Mutants : Step(m)) \/ AllDone

\* Every run ends (the time limit enforces it) and the lock serves its queue.
Fairness == WF_vars(EnterGate) /\ \A m \in Mutants : WF_vars(Step(m))

Spec == Init /\ [][Next]_vars /\ Fairness

\* --- Safety ---

\* Parallel load alone never turns a passing mutant into a detection, in the report or in the checkpoint.
NoLoadInducedKill == \A m \in Mutants : behavior[m] = "slow" => \A i \in DOMAIN recorded[m] : recorded[m][i] # "KILLED"

RecheckRunsAlone == \A m \in Writers : Running = {m} /\ ~loaded[m]

RecordedOnce == \A m \in Mutants : Len(recorded[m]) = (IF stage[m] = "done" THEN 1 ELSE 0)

\* A mutant that the tests detect ends as killed, also when load made its first run time out, unless the audit disagrees.
DetectedIsKilled ==
    \A m \in Mutants :
        (stage[m] = "done" /\ audit[m] \in {"NONE", "KILLED"}) =>
            CASE behavior[m] \in {"fails", "slowFails"} -> recorded[m] = <<"KILLED">>
              [] behavior[m] = "loops" -> recorded[m] = <<TimeoutVerdict>>
              [] OTHER -> TRUE

AuditDisagreementIsIncomplete ==
    \A m \in Mutants : (stage[m] = "done" /\ audit[m] \notin {"NONE", probe[m]}) => recorded[m] = <<"INCOMPLETE">>

\* Not an invariant: its violation shows that the model reaches the recheck of a slow, failing mutant after an audit.
SlowFailureNeverRechecked == \A m \in Mutants : ~(behavior[m] = "slowFails" /\ stage[m] = "auditRecheck")

\* Mutants are interchangeable without a Stream. Only for configurations that check no liveness.
MutantSymmetry == Permutations(Mutants)

\* --- Liveness ---

EveryMutantIsRecorded == \A m \in Mutants \ Stream : <>(stage[m] = "done")

====
