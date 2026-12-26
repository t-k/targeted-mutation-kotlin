---- MODULE TaskReplay ----
CONSTANT TrustOrder
VARIABLES pending, verdict, confirmed
vars == <<pending, verdict, confirmed>>
Init == /\ pending = {"core", "app"}
        /\ verdict = "running"
        /\ confirmed = FALSE

Finish(t) ==
    /\ verdict = "running"
    /\ pending' = pending \ {t}
    /\ \E failed, controlPassed, baselineFailed \in BOOLEAN :
        /\ confirmed' = (failed /\ (controlPassed \/ baselineFailed))
        /\ verdict' = IF confirmed' \/ (TrustOrder /\ failed) THEN "killed"
                      ELSE IF pending' = {} THEN "survived" ELSE "running"

Next == (\E t \in pending : Finish(t)) \/ (verdict # "running" /\ UNCHANGED vars)
Sound == /\ (verdict = "killed" => confirmed)
         /\ (verdict = "survived" => pending = {})
====
