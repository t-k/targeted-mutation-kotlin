---- MODULE CheckpointSegments ----
\* A checkpoint file that two campaigns write and that a user may join with `cat`. Every verdict belongs to the campaign
\* that wrote it; the header above a record names that campaign. (Files without any header are older and not modelled.)
EXTENDS Naturals, Sequences

CONSTANTS
    Campaigns,
    MaxLength,
    CheckLaterHeaders,   \* FALSE: only the first header decides about the whole file (behavior before v039-r4)
    ReheadOnResume,      \* FALSE: a resumed run appends below whatever header comes last
    BrokenEndsSection    \* FALSE: a line that a header was glued to is skipped like any other damaged line (before v039-r5)

VARIABLES
    file,     \* sequence of [kind |-> "header" | "record" | "broken", by |-> campaign]
    writer,   \* running campaign or "none"
    written   \* positions of the records that the running campaign appended

vars == <<file, writer, written>>

Header(c) == [kind |-> "header", by |-> c]
Record(c) == [kind |-> "record", by |-> c]
\* A record or header without a line break, followed by the header of campaign c on the same line.
Broken(c) == [kind |-> "broken", by |-> c]

Boundaries == {i \in 1..Len(file) : file[i].kind = "header" \/ (BrokenEndsSection /\ file[i].kind = "broken")}
\* The nearest boundary above position i. The first line always is one: a file is only read further below an intact header.
Governing(i) == LET above == {h \in Boundaries : h < i} IN CHOOSE h \in above : \A g \in above : g <= h
LastBoundary == CHOOSE h \in Boundaries : \A g \in Boundaries : g <= h

\* Positions of the records that campaign c takes over.
Reusable(c) ==
    IF file = <<>> \/ file[1] # Header(c) THEN {}
    ELSE {i \in 1..Len(file) : file[i].kind = "record" /\ (CheckLaterHeaders => file[Governing(i)] = Header(c))}

Init == file = <<>> /\ writer = "none" /\ written = {}

Start(c) ==
    /\ writer = "none"
    /\ writer' = c
    /\ written' = {}
    /\ file' = IF file = <<>> \/ file[1] # Header(c) THEN <<Header(c)>>
               ELSE IF ReheadOnResume /\ file[LastBoundary] # Header(c) THEN Append(file, Header(c))
               ELSE file

AppendRecord ==
    /\ writer # "none"
    /\ file' = Append(file, Record(writer))
    /\ written' = written \cup {Len(file) + 1}
    /\ UNCHANGED writer

Stop == writer # "none" /\ writer' = "none" /\ written' = {} /\ UNCHANGED file

\* `cat other.jsonl >> cp.jsonl` between two runs.
Join(c) ==
    /\ writer = "none"
    /\ file' = file \o <<Header(c), Record(c)>>
    /\ UNCHANGED <<writer, written>>

\* The same when the last line of the file has no line break. The record in that line is lost.
JoinGlued(c) ==
    /\ writer = "none"
    /\ file # <<>>
    /\ file' = SubSeq(file, 1, Len(file) - 1) \o <<Broken(c), Record(c)>>
    /\ UNCHANGED <<writer, written>>

Next == (\E c \in Campaigns : Start(c) \/ Join(c) \/ JoinGlued(c)) \/ AppendRecord \/ Stop

Spec == Init /\ [][Next]_vars

Bounded == Len(file) <= MaxLength

NoForeignVerdictReused == \A c \in Campaigns : \A i \in Reusable(c) : file[i].by = c
OwnProgressIsReusable == writer # "none" => written \subseteq Reusable(writer)

====
