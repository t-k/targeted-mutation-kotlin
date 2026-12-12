---- MODULE WorkerSelection ----
VARIABLES filtered, exported, failed, phase, worker
vars == <<filtered, exported, failed, phase, worker>>
Init == /\ filtered \in BOOLEAN /\ exported \in BOOLEAN /\ failed \in BOOLEAN
        /\ phase = "start" /\ worker = FALSE
Next ==
    /\ UNCHANGED <<filtered, exported, failed>>
    /\ CASE phase = "start" -> /\ phase' = "baseline"
                                /\ worker' = (exported /\ ~filtered)
         [] phase = "baseline" -> /\ phase' = (IF failed THEN "stop" ELSE "replay")
                                   /\ UNCHANGED worker
         [] OTHER -> UNCHANGED <<phase, worker>>
Spec == Init /\ [][Next]_vars
Safe == /\ (filtered => ~worker)
        /\ (phase = "replay" => ~failed)
        /\ (worker => exported)
====
