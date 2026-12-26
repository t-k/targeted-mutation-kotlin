---- MODULE Shadow ----
CONSTANT Atomic
VARIABLES diverged, mask, pending
Bits == {1, 2}
Init == /\ diverged = {}
        /\ mask = {}
        /\ pending = [b \in Bits |-> {}]
Observe(b) == /\ b \notin diverged
              /\ diverged' = diverged \cup {b}
              /\ pending' = [pending EXCEPT ![b] = mask \cup {b}]
              /\ UNCHANGED mask
Publish(b) == /\ pending[b] # {}
              /\ mask' = IF Atomic THEN mask \cup {b} ELSE pending[b]
              /\ pending' = [pending EXCEPT ![b] = {}]
              /\ UNCHANGED diverged
Next == \E b \in Bits : Observe(b) \/ Publish(b)
Safe == \A b \in diverged : pending[b] = {} => b \in mask
====
