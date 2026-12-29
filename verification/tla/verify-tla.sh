#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

run_tlc() {
    if [ -n "${TLA2TOOLS_JAR:-}" ]; then
        java -XX:+UseParallelGC -cp "$TLA2TOOLS_JAR" tlc2.TLC "$@"
    elif command -v tla2tools >/dev/null 2>&1; then
        tla2tools "$@"
    elif [ -x "$HOME/.local/bin/tla2tools" ]; then
        "$HOME/.local/bin/tla2tools" "$@"
    else
        echo "ERROR: tla2tools not found (set TLA2TOOLS_JAR or install tla2tools)" >&2
        exit 1
    fi
}

check_positive() {
    local model="$1"
    local cfg="$2"
    local workdir
    workdir="$(mktemp -d)"
    trap 'rm -rf "$workdir"' RETURN
    echo "==> [TLA+ PASS] $model ($cfg)"
    local out
    if ! out="$(run_tlc -workers 1 -metadir "$workdir/states" -config "$SCRIPT_DIR/$cfg" "$SCRIPT_DIR/$model" 2>&1)"; then
        echo "$out" >&2
        echo "FAIL: positive model $model ($cfg) failed" >&2
        exit 1
    fi
    if ! grep -q "Model checking completed. No error has been found." <<<"$out"; then
        echo "$out" >&2
        echo "FAIL: positive model $model ($cfg) did not report clean completion" >&2
        exit 1
    fi
}

check_negative() {
    local model="$1"
    local cfg="$2"
    local expected_inv="$3"
    local workdir
    workdir="$(mktemp -d)"
    trap 'rm -rf "$workdir"' RETURN
    echo "==> [TLA+ NEG]  $model ($cfg) expects violation of $expected_inv"
    local out
    local rc=0
    out="$(run_tlc -workers 1 -metadir "$workdir/states" -config "$SCRIPT_DIR/$cfg" "$SCRIPT_DIR/$model" 2>&1)" || rc=$?
    if [ "$rc" -eq 0 ]; then
        echo "$out" >&2
        echo "FAIL: negative model $model ($cfg) unexpectedly passed!" >&2
        exit 1
    fi
    local expected_error="Error: Invariant ${expected_inv} is violated."
    if [ "$expected_inv" = "Deadlock" ]; then expected_error="Error: Deadlock reached."; fi
    if [ "$expected_inv" = "Liveness" ]; then expected_error="Error: Temporal properties were violated."; fi
    if ! grep -qF "$expected_error" <<<"$out"; then
        echo "$out" >&2
        echo "FAIL: negative model $model ($cfg) did not fail with expected invariant '$expected_inv'" >&2
        exit 1
    fi
}

check_positive CallerSampling.tla CallerSampling.cfg
check_negative CallerSampling.tla CallerSampling_neg_bound.cfg Bounded
check_negative CallerSampling.tla CallerSampling_neg_selection.cfg SafeSelection

check_positive JournalCleanup.tla JournalCleanup.cfg
check_negative JournalCleanup.tla JournalCleanup_neg_truncate.cfg SingleGeneration
check_negative JournalCleanup.tla JournalCleanup_neg_snapshot.cfg TrackedAfterKill
check_negative JournalCleanup.tla JournalCleanup_neg_forget.cfg TrackedAfterKill
check_negative JournalCleanup.tla JournalCleanup_neg_group.cfg TrackedAfterKill

check_positive CampaignGuards.tla CampaignGuards.cfg
check_negative CampaignGuards.tla CampaignGuards_neg_copy.cfg Protected
check_negative CampaignGuards.tla CampaignGuards_neg_block.cfg NoCycle
check_negative CampaignGuards.tla CampaignGuards_neg_lock.cfg Exclusive
check_negative CampaignGuards.tla CampaignGuards_neg_retry.cfg Fresh
check_negative CampaignGuards.tla CampaignGuards_neg_steal.cfg ExactlyOnce
check_negative CampaignGuards.tla CampaignGuards_neg_interrupt.cfg Tracked
check_negative CampaignGuards.tla CampaignGuards_neg_close.cfg Drained
check_negative CampaignGuards.tla CampaignGuards_neg_append.cfg NoLateAppend

check_positive Campaign.tla Campaign.cfg
check_negative Campaign.tla Campaign_neg.cfg ExitCodeInvariant

check_positive WorkerSelection.tla WorkerSelection.cfg
check_negative WorkerSelection.tla WorkerSelection_neg.cfg Safe

check_positive WorkerIsolation.tla WorkerIsolation.cfg
check_negative WorkerIsolation.tla WorkerIsolation_neg.cfg NoDirtyJvmExecution
check_negative WorkerIsolation.tla WorkerIsolation_neg_unactivated.cfg NoUnactivatedKill
check_negative WorkerIsolation.tla WorkerIsolation_neg_budget.cfg LiveJvmBudget

check_positive ReplayTimeout.tla ReplayTimeout.cfg
check_positive ReplayTimeout.tla ReplayTimeout_strict.cfg
check_negative ReplayTimeout.tla ReplayTimeout_neg.cfg BuildTimeoutNeverKilled
check_negative ReplayTimeout.tla ReplayTimeout_neg_unconfirmed.cfg UnconfirmedTimeoutIsIncomplete
check_negative ReplayTimeout.tla ReplayTimeout_neg_preparation.cfg PreparationTimeoutIsIncomplete

check_positive TimeoutRecheck.tla TimeoutRecheck.cfg
check_positive TimeoutRecheck.tla TimeoutRecheck_strict.cfg
check_positive TimeoutRecheck.tla TimeoutRecheck_live.cfg
check_positive TimeoutRecheck.tla TimeoutRecheck_stream.cfg
check_negative TimeoutRecheck.tla TimeoutRecheck_neg_skip.cfg NoLoadInducedKill
check_negative TimeoutRecheck.tla TimeoutRecheck_neg_shared.cfg RecheckRunsAlone
check_negative TimeoutRecheck.tla TimeoutRecheck_neg_shared_kill.cfg NoLoadInducedKill
check_negative TimeoutRecheck.tla TimeoutRecheck_neg_deadlock.cfg Deadlock
check_negative TimeoutRecheck.tla TimeoutRecheck_neg_starvation.cfg Liveness
check_negative TimeoutRecheck.tla TimeoutRecheck_neg_record.cfg RecordedOnce
# Not a broken variant: shows that the model reaches this path at all.
check_negative TimeoutRecheck.tla TimeoutRecheck_neg_reachability.cfg SlowFailureNeverRechecked

check_positive CheckpointSegments.tla CheckpointSegments.cfg
check_negative CheckpointSegments.tla CheckpointSegments_neg_first_header.cfg NoForeignVerdictReused
check_negative CheckpointSegments.tla CheckpointSegments_neg_no_rehead.cfg OwnProgressIsReusable
check_negative CheckpointSegments.tla CheckpointSegments_neg_glued_header.cfg NoForeignVerdictReused

check_positive TaskReplay.tla TaskReplay.cfg
check_negative TaskReplay.tla TaskReplay_neg.cfg Sound

check_positive Shadow.tla Shadow.cfg
check_negative Shadow.tla Shadow-negative.cfg Safe

echo "All TLA+ positive and negative checks passed."
