---- MODULE JournalCleanup ----
EXTENDS Naturals

CONSTANT Fault
VARIABLES generation, header, verdict, stage, live, tracked
journal == <<generation, header, verdict>>
processes == <<stage, live, tracked>>
vars == <<journal, processes>>

Init == /\ generation = 1 /\ header = 0 /\ verdict = 0
        /\ stage = "running" /\ live = {"parent"} /\ tracked = live

ReadHeader == /\ header = 0
              /\ header' = generation
              /\ UNCHANGED <<generation, verdict, processes>>

Reset == /\ generation = 1 /\ generation' = 2
         /\ UNCHANGED <<header, verdict, processes>>

\* An open descriptor stays on the original inode unless reset truncates it in place.
ReadVerdict == /\ header # 0 /\ verdict = 0
               /\ verdict' = IF Fault = "truncate" THEN generation ELSE header
               /\ UNCHANGED <<generation, header, processes>>

Term == /\ stage = "running" /\ stage' = "term"
        /\ UNCHANGED <<journal, live, tracked>>

Spawn == /\ stage = "term" /\ stage' = "spawned"
         /\ live' = live \cup {"child"}
         /\ UNCHANGED <<journal, tracked>>

ParentExits == /\ stage = "spawned" /\ stage' = "orphan"
               /\ live' = live \ {"parent"} /\ tracked' = tracked \ {"parent"}
               /\ UNCHANGED journal

\* A tree walk needs a live parent. The dedicated process group survives its leader.
Visible == IF stage = "orphan" THEN {} ELSE live
Group == IF Fault = "group" THEN {} ELSE live

Escalate == /\ stage \in {"term", "spawned", "orphan"} /\ stage' = "kill"
            /\ tracked' = IF Fault = "snapshot" THEN tracked ELSE tracked \cup Visible \cup Group
            /\ UNCHANGED <<journal, live>>

Exit(p) == /\ stage \in {"kill", "expired"} /\ p \in live
           /\ live' = live \ {p} /\ tracked' = tracked \ {p}
           /\ UNCHANGED <<journal, stage>>

Expire == /\ stage = "kill" /\ stage' = "expired"
          /\ tracked' = IF Fault = "forget" THEN {} ELSE tracked
          /\ UNCHANGED <<journal, live>>

Next == ReadHeader \/ Reset \/ ReadVerdict \/ Term \/ Spawn \/ ParentExits \/ Escalate \/ Expire
        \/ (\E p \in live : Exit(p)) \/ (stage = "expired" /\ UNCHANGED vars)

SingleGeneration == verdict = 0 \/ header = verdict
TrackedAfterKill == stage \in {"kill", "expired"} => live \subseteq tracked
====
