---- MODULE CampaignGuards ----
EXTENDS Naturals, FiniteSets

CONSTANT Fault
Workers == {1, 2}
Files == {"A", "B", "C"}
VARIABLES owners, phase, observations, pending, busy, done, live, registered, locks
campaign == <<owners, phase, observations, pending, busy, done, live, registered>>

vars == <<campaign, locks>>

\* Two campaigns have acquired different checkpoints. Each baseline lock is the other's checkpoint.
Init == /\ locks = [p \in Workers |-> "held"]
        /\ owners = {}
        /\ phase = "baseline"
        /\ observations = {}
        /\ pending = [w \in Workers |-> IF w = 1 THEN {"A", "C"} ELSE {"B"}]
        /\ busy = [w \in Workers |-> "idle"]
        /\ done = {}
        /\ live = {}
        /\ registered = {}

Acquire(p) ==
    \* A delayed append must not reacquire a standalone lock for a closed session.
    /\ (phase # "closed" \/ Fault = "append") /\ p \notin owners
    /\ owners = {} \/ Fault = "lock"
    /\ owners' = owners \cup {p}
    /\ UNCHANGED <<phase, observations, pending, busy, done, live, registered>>

Retry ==
    /\ owners # {} /\ phase = "baseline"
    /\ phase' = "retry"
    /\ observations' = IF Fault = "retry" THEN {"stale"} ELSE {}
    /\ UNCHANGED <<owners, pending, busy, done, live, registered>>

Ready ==
    /\ owners # {} /\ phase \in {"baseline", "retry"}
    /\ phase' = "running"
    /\ observations' = observations \cup {"fresh"}
    /\ UNCHANGED <<owners, pending, busy, done, live, registered>>

Claim(w, v, f) ==
    /\ phase = "running" /\ busy[w] = "idle"
    /\ w = v \/ pending[w] = {}
    /\ f \in pending[v]
    /\ busy' = [busy EXCEPT ![w] = f]
    /\ pending' = IF Fault = "steal" /\ w # v THEN pending
                  ELSE [pending EXCEPT ![v] = @ \ {f}]
    /\ live' = live \cup {w}
    /\ registered' = registered \cup {w}
    /\ UNCHANGED <<owners, phase, observations, done>>

Stop(w) ==
    /\ w \in live
    /\ live' = live \ {w}
    /\ UNCHANGED <<owners, phase, observations, pending, busy, done, registered>>

Release(w) ==
    /\ w \in registered /\ (w \notin live \/ Fault = "interrupt")
    /\ registered' = registered \ {w}
    /\ done' = done \cup {busy[w]}
    /\ busy' = [busy EXCEPT ![w] = "idle"]
    /\ UNCHANGED <<owners, phase, observations, pending, live>>

Cancel ==
    /\ phase = "running"
    /\ phase' = "cancelling"
    /\ UNCHANGED <<owners, observations, pending, busy, done, live, registered>>

Close ==
    /\ ((done = Files /\ phase = "running") \/ phase = "cancelling")
    /\ (registered = {} \/ Fault = "close")
    /\ phase' = "closed" /\ owners' = {}
    /\ UNCHANGED <<observations, pending, busy, done, live, registered>>

LateAppend ==
    /\ phase = "closed" /\ owners # {}
    /\ done' = done \cup {"late"}
    /\ UNCHANGED <<owners, phase, observations, pending, busy, live, registered>>

CampaignStep == (\E w \in Workers : Acquire(w) \/ Stop(w) \/ Release(w)
            \/ (\E v \in Workers, f \in Files : Claim(w, v, f)))
        \/ Retry \/ Ready \/ Cancel \/ Close \/ LateAppend \/ (phase = "closed" /\ UNCHANGED campaign)

\* Closing a descriptor opened by snapshot copying would lose the OS lock without ending the session.
Copy(p) ==
    /\ locks[p] = "held"
    /\ locks' = [locks EXCEPT ![p] = IF Fault = "copy" THEN "lost" ELSE "copied"]
    /\ UNCHANGED campaign

WriteBaseline(p, q) ==
    /\ p # q /\ locks[p] = "copied"
    /\ locks' = [locks EXCEPT ![p] =
         IF locks[q] \in {"held", "copied", "waiting"}
         THEN IF Fault = "block" THEN "waiting" ELSE "conflict"
         ELSE "written"]
    /\ UNCHANGED campaign

Next == (CampaignStep /\ UNCHANGED locks)
        \/ (\E p, q \in Workers : Copy(p) \/ WriteBaseline(p, q))

Protected == \A p \in Workers : locks[p] # "lost"
NoCycle == \E p \in Workers : locks[p] # "waiting"
Exclusive == Cardinality(owners) <= 1
Drained == phase = "closed" => registered = {}
NoLateAppend == "late" \notin done
Fresh == phase = "running" => observations = {"fresh"}
Tracked == live \subseteq registered
ExactlyOnce == \A f \in Files :
    Cardinality({w \in Workers : f \in pending[w]}) +
    Cardinality({w \in Workers : busy[w] = f}) +
    (IF f \in done THEN 1 ELSE 0) = 1
====
