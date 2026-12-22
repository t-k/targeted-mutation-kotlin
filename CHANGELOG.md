# Changelog

## 0.3.8 - 2026-12-22

### Fixed

- Isolate worker protocol framing onto original `FileDescriptor.in`/`FileDescriptor.out` with per-process random nonce, sequence IDs, and Base64-encoded test names while redirecting test `System.out`/`System.in`, preventing tests that print without trailing newlines or emit `RESULT\t` lines from corrupting verdicts. Mark malformed worker frames as `workerBroken` to prevent shifted verdicts.
- Retire every worker JVM after a single trace or replay and pre-warm fresh replacement JVMs in the background, eliminating false `KILLED` and false gap verdicts caused by leaked `object`/static state or one-time initialization across runs. Fix spawn/`close()` races and exit worker JVMs promptly on `QUIT`.
- Separate Gradle build/compilation timeouts (`--build-timeout`) from test execution timeouts (`--timeout`) using per-task `START`/`END` phase markers in `ProcessRunner`, ensuring build-phase timeouts are reported as incomplete (`BUILD_ERROR`) rather than false `KILLED` (exit 0).
- Inherit Gradle `Test` execution environment (`workingDir`, `javaExecutable`, `allJvmArgs` including `-ea`/`-da` and `systemProperty`, and environment diffs via ephemeral `0600` temp files) in workers. Confirm worker baseline failures via Gradle instead of failing immediately, and disable workers for the wave when Gradle fallback is needed.
- Guard observation pruning for `cond:true`/`cond:false`, `elvis:rhs`, `ret:*`, `range:swap`, and `ro:divfirst` with conservative purity checks (including custom operator overloads) and runtime exception recording. Lazily evaluate `retVal` probes (falling back to source replay for `suspend` functions and nested control-flow jumps) and preserve `INPUT_GAP` classification when unpruned lazy probes observe no value difference.
- Avoid whole-wave source replay fallbacks on nullable numeric comparisons (`Int?`, `Long?`, `Double?`, `Float?`), and narrow compilation-failure fallback to files named in Kotlin compiler `e:` error lines.
- Resolve Android E2E `applicationId`, `testApplicationId`, and APKs from variant-matched `output-metadata.json` (handling `applicationIdSuffix` and flavors), and verify exact installed instrumentation targets via `pm list instrumentation` before running `pm clear`.
- Add lock-safe, symlink-safe TTL garbage collection for `~/.cache/tmt-kotlin/ws/` warm shadow caches with same-JVM POSIX `FileLock` tracking and idempotent `close()`.
- Strengthen Lean 4 `elvis_diff_bit_sound` to prove value agreement over observed `Option` evaluations and clarify value-agreement assumptions in `README.md`.
- Add positive and negative TLA+ model checks (`verification/tla/verify-tla.sh`) and SHA-pinned GitHub Actions to CI and Release workflows.

### Security

- Reject leading `-`, blank, and control-character `--since` values and resolve revisions once to canonical commit OIDs via `git rev-parse --verify --end-of-options`, preventing Git option injection (e.g. `--output=...`).

### Changed

- Stabilize `git-revert` candidate IDs and mutation labels using normalized hunk content hashes and per-content occurrence indices instead of the base commit SHA. Legacy baseline entries generated with the same base revision continue to migrate automatically; re-record baselines or `--replay-survivors` reports created under a different base SHA.

### Deprecated

- `--no-weakened-tests` (`CampaignOptions.checkWeakenedTests`) is deprecated and emits a warning because it is currently a no-op; it is scheduled for removal in `0.4.0`.

## 0.3.7 - 2026-12-12

### Fixed

- Use Gradle for trace and replay when class, method, category, tag or engine filters restrict test selection.
- Replay logical operand mutations when dropping an evaluated expression could remove side effects. Preserve exceptional evaluations in trace data.
- Replay integer threshold mutations when floating-point comparisons provide no integer distance observations.
- Resolve tracked changes and original file contents relative to the Gradle project in nested Git checkouts.
- Detect test failures even with Gradle's `ignoreFailures` enabled and JUnit XML disabled or redirected.
- Apply `--require-reached` when rendering a complete checkpoint with `--report-only`.
- Respect line and rule filters when reverting Git hunks with `--undo-changes`.

### Changed

Filtered builds may take longer because they use Gradle for replay. CI jobs that previously accepted an all-unreached checkpoint with `--require-reached` now exit with code 1. Remove that option only if the job should accept zero reached candidates.
