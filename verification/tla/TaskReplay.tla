---- MODULE TaskReplay ----
CONSTANT TrustOrder
VARIABLES pending, verdict, confirmed, missed, baselineKill
vars == <<pending, verdict, confirmed, missed, baselineKill>>
Init == /\ pending = {"core", "app"}
        /\ verdict = "running"
        /\ confirmed = FALSE
        /\ missed = FALSE
        /\ baselineKill = FALSE

Finish(t) ==
    /\ verdict = "running"
    /\ pending' = pending \ {t}
    /\ \E failed, controlPassed, baselineFailed, inactive \in BOOLEAN :
        /\ baselineKill' = baselineFailed
        /\ missed' = (missed \/ inactive)
        /\ confirmed' = ((failed /\ controlPassed) \/ baselineFailed)
        /\ verdict' = IF (IF TrustOrder THEN failed ELSE confirmed') THEN "draining"
                      ELSE IF pending' # {} THEN "running"
                      ELSE IF missed' THEN "incomplete" ELSE "survived"

Drain == /\ verdict = "draining"
         /\ pending' = {}
         /\ verdict' = "killed"
         /\ UNCHANGED <<confirmed, missed, baselineKill>>

Next == (\E t \in pending : Finish(t)) \/ Drain
        \/ (verdict \notin {"running", "draining"} /\ UNCHANGED vars)
Sound == /\ (verdict = "killed" => confirmed /\ pending = {})
         /\ (baselineKill => verdict \in {"draining", "killed"})
         /\ (verdict = "survived" => pending = {} /\ ~missed)
====
