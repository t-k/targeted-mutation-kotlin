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
    if ! grep -q "Error: Invariant ${expected_inv} is violated." <<<"$out"; then
        echo "$out" >&2
        echo "FAIL: negative model $model ($cfg) did not fail with expected invariant '$expected_inv'" >&2
        exit 1
    fi
}

check_positive Campaign.tla Campaign.cfg
check_negative Campaign.tla Campaign_neg.cfg ExitCodeInvariant

check_positive WorkerSelection.tla WorkerSelection.cfg
check_negative WorkerSelection.tla WorkerSelection_neg.cfg Safe

check_positive WorkerIsolation.tla WorkerIsolation.cfg
check_negative WorkerIsolation.tla WorkerIsolation_neg.cfg NoDirtyJvmExecution

check_positive ReplayTimeout.tla ReplayTimeout.cfg
check_negative ReplayTimeout.tla ReplayTimeout_neg.cfg BuildTimeoutNeverKilled

echo "All TLA+ positive and negative checks passed."
