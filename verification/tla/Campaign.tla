---- MODULE Campaign ----
EXTENDS Integers, FiniteSets

CONSTANTS
    Candidates,      \* Set of candidate IDs (e.g., 1..3)
    WriteBaseline    \* BOOLEAN: whether --write-baseline was requested

VARIABLES
    phase,           \* "INIT" | "RUNNING" | "DONE"
    evaluated,       \* Set of candidate IDs already evaluated (prevents double counting on resume)
    killed,          \* Count of killed mutants (includes confirmed timeouts)
    timedOut,        \* Count of confirmed timeout mutants (subset of killed)
    reported,        \* Count of unsuppressed surviving gaps
    suppressed,      \* Count of suppressed surviving gaps
    nonViable,       \* Count of non-viable mutants
    unreached,       \* Count of unreached sites
    incomplete,      \* Count of incomplete verdicts (unstable, build-error, error, audit-disagreement, unconfirmed timeout)
    baselineWritten, \* BOOLEAN: whether baseline file was written
    exitCode         \* 0 | 2 | 3 | -1 (not yet done)

vars == <<phase, evaluated, killed, timedOut, reported, suppressed, nonViable, unreached, incomplete, baselineWritten, exitCode>>

TypeOK ==
    /\ phase \in {"INIT", "RUNNING", "DONE"}
    /\ evaluated \subseteq Candidates
    /\ killed \in 0..Cardinality(Candidates)
    /\ timedOut \in 0..Cardinality(Candidates)
    /\ reported \in 0..Cardinality(Candidates)
    /\ suppressed \in 0..Cardinality(Candidates)
    /\ nonViable \in 0..Cardinality(Candidates)
    /\ unreached \in 0..Cardinality(Candidates)
    /\ incomplete \in 0..Cardinality(Candidates)
    /\ baselineWritten \in BOOLEAN
    /\ exitCode \in {-1, 0, 2, 3}

Init ==
    /\ phase = "INIT"
    /\ evaluated = {}
    /\ killed = 0
    /\ timedOut = 0
    /\ reported = 0
    /\ suppressed = 0
    /\ nonViable = 0
    /\ unreached = 0
    /\ incomplete = 0
    /\ baselineWritten = FALSE
    /\ exitCode = -1

Start ==
    /\ phase = "INIT"
    /\ phase' = "RUNNING"
    /\ UNCHANGED <<evaluated, killed, timedOut, reported, suppressed, nonViable, unreached, incomplete, baselineWritten, exitCode>>

EvalKilled(c) ==
    /\ phase = "RUNNING"
    /\ c \in Candidates \ evaluated
    /\ evaluated' = evaluated \cup {c}
    /\ killed' = killed + 1
    /\ UNCHANGED <<phase, timedOut, reported, suppressed, nonViable, unreached, incomplete, baselineWritten, exitCode>>

EvalConfirmedTimeout(c) ==
    /\ phase = "RUNNING"
    /\ c \in Candidates \ evaluated
    /\ evaluated' = evaluated \cup {c}
    /\ killed' = killed + 1
    /\ timedOut' = timedOut + 1
    /\ UNCHANGED <<phase, reported, suppressed, nonViable, unreached, incomplete, baselineWritten, exitCode>>

EvalSurvivedReported(c) ==
    /\ phase = "RUNNING"
    /\ c \in Candidates \ evaluated
    /\ evaluated' = evaluated \cup {c}
    /\ reported' = reported + 1
    /\ UNCHANGED <<phase, killed, timedOut, suppressed, nonViable, unreached, incomplete, baselineWritten, exitCode>>

EvalSurvivedSuppressed(c) ==
    /\ phase = "RUNNING"
    /\ c \in Candidates \ evaluated
    /\ evaluated' = evaluated \cup {c}
    /\ suppressed' = suppressed + 1
    /\ UNCHANGED <<phase, killed, timedOut, reported, nonViable, unreached, incomplete, baselineWritten, exitCode>>

EvalNonViable(c) ==
    /\ phase = "RUNNING"
    /\ c \in Candidates \ evaluated
    /\ evaluated' = evaluated \cup {c}
    /\ nonViable' = nonViable + 1
    /\ UNCHANGED <<phase, killed, timedOut, reported, suppressed, unreached, incomplete, baselineWritten, exitCode>>

EvalUnreached(c) ==
    /\ phase = "RUNNING"
    /\ c \in Candidates \ evaluated
    /\ evaluated' = evaluated \cup {c}
    /\ unreached' = unreached + 1
    /\ UNCHANGED <<phase, killed, timedOut, reported, suppressed, nonViable, incomplete, baselineWritten, exitCode>>

EvalIncomplete(c) ==
    /\ phase = "RUNNING"
    /\ c \in Candidates \ evaluated
    /\ evaluated' = evaluated \cup {c}
    /\ incomplete' = incomplete + 1
    /\ UNCHANGED <<phase, killed, timedOut, reported, suppressed, nonViable, unreached, baselineWritten, exitCode>>

Finish ==
    /\ phase = "RUNNING"
    /\ evaluated = Candidates
    /\ phase' = "DONE"
    /\ baselineWritten' = (WriteBaseline /\ incomplete = 0)
    /\ exitCode' = IF incomplete > 0 THEN 3 ELSE IF reported > 0 THEN 2 ELSE 0
    /\ UNCHANGED <<evaluated, killed, timedOut, reported, suppressed, nonViable, unreached, incomplete>>

Next ==
    \/ Start
    \/ \E c \in Candidates :
        \/ EvalKilled(c)
        \/ EvalConfirmedTimeout(c)
        \/ EvalSurvivedReported(c)
        \/ EvalSurvivedSuppressed(c)
        \/ EvalNonViable(c)
        \/ EvalUnreached(c)
        \/ EvalIncomplete(c)
    \/ Finish

Spec == Init /\ [][Next]_vars

\* Accounting invariants
AccountingInvariant ==
    LET survived == reported + suppressed
        mutantsRun == killed + survived
    IN /\ timedOut <= killed
       /\ mutantsRun + nonViable + unreached + incomplete = Cardinality(evaluated)

\* Exit code and baseline safety invariants
ExitCodeInvariant ==
    (phase = "DONE") =>
        /\ (incomplete > 0 => exitCode = 3)
        /\ (incomplete = 0 /\ reported > 0 => exitCode = 2)
        /\ (incomplete = 0 /\ reported = 0 => exitCode = 0)
        /\ (incomplete > 0 => ~baselineWritten)

====
