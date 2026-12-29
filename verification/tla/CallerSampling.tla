---- MODULE CallerSampling ----
EXTENDS Naturals
CONSTANTS Bound, MarkUnknown
VARIABLES hits, walks, seen, callers, unknown
Init == /\ hits = 0 /\ walks = 0 /\ seen = {} /\ callers = {} /\ unknown = FALSE
Next == /\ hits < 4
        /\ \E test \in {"First", "Later"}, explicit \in BOOLEAN :
            LET walk == ~explicit /\ (~Bound \/ walks < 2)
                known == explicit \/ walk
            IN /\ hits' = hits + 1
               /\ walks' = IF walk THEN walks + 1 ELSE walks
               /\ seen' = seen \cup {test}
               /\ callers' = IF known THEN callers \cup {test} ELSE callers
               /\ unknown' = (unknown \/ (~known /\ MarkUnknown))
Bounded == walks <= 2
SafeSelection == unknown \/ seen = callers
====
