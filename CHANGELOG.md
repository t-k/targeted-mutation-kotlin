# Changelog

## 0.6.0 - 2026-12-30

### Added

- Add safe report output path validation (`OutputPaths`) rejecting destination collisions (e.g., identical report/checkpoint/source paths) and non-regular special files (`/dev/null`, FIFOs, directories, sockets) before writing and before atomic replacement.
- Add caller stack-capture sampling cap (32 captures per site/replay) in `ProbeInstrumenter` with automatic fallback to disabling test-class narrowing when sampling truncates, preventing baseline timeouts on hot loops (~20x lower CPU overhead on 10k hits).
- Add TLA+ models (`CampaignGuards.tla`, `JournalCleanup.tla`, `CallerSampling.tla`) and PICT matrices (`cross-lang-guards`, `logical-replay`) to CI verification gates.

### Changed

- Preserve existing POSIX file permissions on overwritten report outputs and respect the process umask when creating new report files instead of leaving `0600` temp-file permissions.
- Harden process termination, active resource cleanup, checkpoint journal compaction/locking, and baseline store atomic updates across CLI and Gradle plugin paths.

### Fixed

- Preserve short-circuit evaluation for logical-expression mutations (`&&`/`||`) and classify verdicts from observed truth-value changes instead of reporting false `ASSERTION GAP` when mutated and original outcomes match.
- Prevent `--out /dev/null` or special-file destinations from being replaced by an atomic temp-file rename.

## 0.5.0 - 2026-12-27

### Added

- Support multi-module / per-Test-task persistent worker pools (`TaskWorkerMeta` / `ReadyMulti`) so multi-module roots run probe replays in parallel workers instead of falling back to serial Gradle invocations.
- Add function-entry reachability gates (`markReached`) for block-body and explicit-return non-`inline`/non-`tailrec` expression-body functions so unreached source-only mutants skip source replay as `unreached`.
- Add static equivalence deduplication for built-in integer comparisons (e.g., `x <= k` ≡ `x < k + 1`) and dynamic shadow co-evaluation (T2) for sibling integer-comparison mutants at the same site.
- Add reached-first test class prioritization (with unmutated control verification and baseline-order fallback for non-kills) and background JUnit Platform `launcher.discover(...)` pre-discovery with automatic retirement on discovery-time probe hits.
- Add role-separated fixed-path warm workspaces (`probe`, `source`, `audit`) with `Files.mismatch` content verification and file-grouped parallel source buckets.
- Add `phaseTimingsMs`, `workerPoolStats`, `counts.audit_matched`, and `counts.audit_inconclusive` to JSON reports, plus `incomplete` status for unactivated successful replays.
- Promote safe `--full` rules (`remove-bitwise-not`, `ensureActive()` removal, Android visibility/bundle constants) to shared runtime probes and split wrapper probes (`SKIP_STATEMENT`, etc.) into two-point insertions so nested probes share a single wave.
- Add TLA+ models (`TaskReplay.tla`, `Shadow.tla`, strengthened `WorkerIsolation.tla`) and PICT matrices (`perf-phase2a-order`, `perf-phase3-shadow`) to CI gates.

### Changed

- **Adaptive timeouts by default:** When `--timeout` is not explicitly set, probe replays use `5x` baseline test time (clamped to `5–120s`) and source replays / audits use `5x` baseline test time (clamped to `15–120s`), plus a per-site hit limit (`max(10M, 100x baseline hits)`) for deterministic infinite-loop termination. Explicit `--timeout` (CLI, config, or Gradle plugin) continues to override.
- Remove the 20-mutant step cap on worker count, raise default max parallelism from 4 to 8 (still capped by available host/cgroup memory and `gradle.properties` `org.gradle.jvmargs` `-Xmx`), retire workers asynchronously when hooks are unset, and bound total live JVMs.
- Bump checkpoint compatibility version to `v041-perf`; checkpoints from 0.4.0 are discarded to ensure updated soundness rules apply.
- Unify `counts.mutation_replays` to candidate-level counts across worker-pool and Gradle paths (worker invocation counts are reported in `workerPoolStats.probeReplaysViaWorker`).
- Mark `analyze --list` with an explicit hint pointing to the `list` subcommand.

### Fixed

- Unify JUnit Platform execution plans between `TRACE` and `RUN`, pass the Gradle test framework (`junit-platform` / `junit4`) to workers, and collect JUnit 4 test inventories (excluding `Assume.*` skips) so worker and Gradle inventories stay aligned.
- Normalize KMP target test suffixes (`[jvm]`, `[desktop]`, etc.) and nested class `$` → `.` mappings during inventory comparison without collapsing parameterized `[1]` indices.
- Remove the 64-class truncation limit on `observedTestClasses`, track `hasUnattributedHit` for background-thread hits, reject incomplete/corrupted observation TSVs from pruning/checkpointing, distinguish complete empty traces via `#TMT-OBS-COMPLETE`, and surface `NON_VIABLE` probe/source disagreements in `--audit`.
- Stop pruning reference-type `return-value` mutants solely on structural equality.
- Classify mutant-induced test `OutOfMemoryError` failures (`failedTests` non-empty and `There were failing tests.`) as `killed` rather than Gradle infrastructure `build-error`, and detect build-time source overwrites (e.g., codegen tasks) as `unstable` with an `--exclude` warning instead of false `source-survivor`.
- Unify 0-test baseline handling across probe and source candidates as `unreached` with actionable `--gradle-task` warnings in JSON reports, avoid redundant probe rebuilds on `tmtExportTestMeta` compile errors, and skip gate-removal retries when compile errors are unrelated to reachability gates.
- Exclude string-LHS `+` expressions from `arithmetic-operator` and non-predicate `Regex.find("")` / `Matcher.find()` calls from `sequence-end`.
- Harden `metaDir` permissions (`0700`), interrupt-safe descendant process cleanup in `WorkerHandle.terminate()` / `close()`, and active-phase timing accounting in partial reports on `SIGTERM`.

### Removed

- Remove the unused native C/SIMD JNI accelerator (`native/tmt_simd.c`, `SimdAccelerator.kt`, `compileNativeSimd` Gradle task); observation mask merging is now pure Kotlin.

## 0.4.0 - 2026-12-24

### Added

- Read `tmt.toml` in addition to `.tmt.toml`, with a `[kotlin]` section for repositories that share one file between TMT tools. Sections of the other tools are ignored; having both files is an error.
- Add `--fail-on-gaps` (default) and `--no-fail-on-gaps` (`fail_on_gaps` in the config file). With `--no-fail-on-gaps`, remaining gaps exit `0`; errors still exit `1` and incomplete runs `3`.
- Add the rules `extreme-swap`, `sort-order`, `quantifier-swap`, `sequence-end` (split off `method-alternative`), `optional-empty` (split off `return-value`), `catch-path`, and `guard-outcome`.

### Changed

- **Breaking:** The default profile `targeted` now also covers logical operators and operands, `!` removal, arithmetic, `min`/`max`, sort order, `any`/`all`, `first`/`last`, null fallbacks, `catch` blocks, and early-exit guards. **Expect more gaps**, and exit code `2` where a run passed before. Narrow a run with `--conventional`, `--rule`, or `--exclude-rule`, or accept the current gaps with `--write-baseline`. These mutants share one build and are switched on at run time; only those that could change a smart cast, an inferred type, or a `tailrec` call are built one by one.
- **Breaking:** Rename `elvis-operator` to `null-fallback`. **Create baselines and `--replay-survivors` reports again:** the IDs of mutants under renamed and split rules change, so a report or checkpoint from 0.3.9 no longer selects them. Run the unit-test step once with this version and pass its new report to `--replay-survivors`. `--rule elvis-operator`, `--exclude-rule elvis-operator`, and `tmt:ignore` comments with a former name keep working. `--rule method-alternative` now selects only the remaining swaps, which need `--full`.
- **Breaking:** `--rule` with a rule that the selected profile does not have exits `1` instead of finding nothing. This includes `integer-threshold`, `float-threshold`, and `comparison-margin` with `--source-only`, which has no synthesized thresholds. `--conventional` holds exactly the comparison boundary and negation swaps of `targeted`.
- Report mutants that the compiler rejects in the shared probe build as `non-viable` without a source rebuild of their own, unless a probe also broke the original code around them or may have hidden a smart cast from them, and leave a probe that does not compile out of the Android E2E APK instead of stopping the run. If no probe compiles, the unchanged app is still built and tested.
- **Breaking:** Mistakes in the config file now stop the run with exit code `1` instead of being ignored or only warned about: lines without `=`, invalid numbers (`timeout = "60"`, `jobs = 0`), malformed arrays or strings, unknown keys, sections, rules, or `profile` / `mutators` values, a key or section that appears twice, invalid escapes such as `\q`, and control or bidirectional formatting characters. Double-quoted strings now resolve escapes (`\"`, `\\`, `\uXXXX`) everywhere; use single quotes for literal backslashes. Previously `profile = "ful"` silently ran the `targeted` profile.
- Rerun a timed-out mutant once with no other mutant running before counting it as `killed`. If the rerun neither fails nor times out, the mutant is reported as `timeout` and the run is incomplete (exit `3`). Checkpoints from earlier versions are discarded because they may contain unconfirmed timeouts, and a `killed` timeout from a checkpoint without a matching campaign header is evaluated again. Android reruns stay on the device of the first run.
- Reject `--timeout` and `--build-timeout` outside 1 to 31536000 seconds with exit code `1`, on the command line, in the config file, and in the Gradle plugin. `--timeout 0` used to turn every mutant into a timeout.

### Fixed

- Ignore verdicts below the header of another campaign when checkpoints were concatenated, even if the file starts with a matching header or a missing newline glued that header to the previous record. Checkpoints from earlier versions are discarded.
- Keep the grouping of `a && b && c` and `a * b * c` when a source replay changes one operator. `(a || b) && c` used to be built as `a || b && c`, which tested another mutant than the one reported.
- Use the shared probe build for `xs.isNotEmpty() && ...` and similar guards that prove nothing to the compiler.
- Leave mutants with a reusable checkpoint verdict out of the shared probe build when a run is resumed.
- Look up reusable checkpoint verdicts once per run instead of once per candidate, which took quadratic time.
- Keep `tmt:ignore[integer-literal:plus1]` and `[integer-literal:minus1]` working for literals at a type limit, which have no probe.
- Run `:test` instead of the invalid task `::test` for `--module :`.
- Keep the parameter type of integer literals in call arguments and default values, so `f(1)` with a `Long` parameter no longer breaks the shared probe build. When a probe does not compile, only the probes at the reported positions fall back to source replay instead of the whole file or wave.
- Evaluate integer literal mutants that cross a type limit (`127` ↔ `128`, `32767` ↔ `32768`, `2147483647` ↔ `2147483648`) by source replay. The shared probe wrapped around instead, so `f(127)` with a `Byte` parameter ran with `-128` although `f(128)` does not compile, and `f(2147483647)` never switched to an `f(Long)` overload.
- Pass `failOnGaps` of the Gradle plugin to the engine, so the report's `exitCode` matches the build result.
- Report `GAPS FOUND` instead of `PASS (... likely-equivalent ignored)` in Markdown when likely-equivalent gaps remain without `--ignore-likely-equivalent`.

## 0.3.9 - 2026-12-23

### Fixed

- Fix `.replace(".class", "")` in `tmtExportTestMeta` corrupting test class names whose package contains `.class` (e.g. `classpath`, `classes`, `classloader`), and fail fast with Gradle fallback when a worker cannot load any requested class instead of silently dropping tests.
- Fix JUnit 4 worker discovery to execute named nested test classes and `public static suite()` classes while filtering out non-test helper classes and `*Kt` file facades via reflection rather than name heuristics, preventing silent `UNREACHED` false negatives and spurious `initializationError` pool fallbacks. Base64url-encode class names over the worker protocol so backticked Kotlin nested class names containing commas or spaces do not break framing.
- Record `executionSkipped` classes in the JUnit Platform trace listener so conditionally skipped classes (e.g. `@EnabledIf`) are still replayed when a mutation enables them.
- Add explicit `public` visibility modifiers and return types to all generated runtime and listener declarations so shared probes compile cleanly in `explicitApi()` / `explicitApiStrict()` libraries.
- Detect Kotlin Multiplatform (`jvmTest`) modules configured via version catalog aliases (verified against actual plugin IDs) or `buildSrc` convention plugins (`src/commonMain`), and share a single runtime in `commonMain` for single-module KMP projects with both `commonMain` and `jvmMain` sources so the persistent worker pool stays enabled.
- Pass `--no-configuration-cache` to TMT-managed Gradle invocations so `org.gradle.configuration-cache=true` projects do not fail `tmtExportTestMeta` or miss cache on every mutant replay.
- Detect multi-module root invocations where multiple Gradle modules export test metadata and safely fall back to Gradle rather than executing only the last-exported module's tests in workers.
- Harden `--full` probe instrumentation guards: exclude Kotlin `kotlin.contracts.contract` blocks (respecting imports, aliases, and local/member/parameter shadowing), add numeric/integer type guards for bitwise, range, compound-assignment (`+=` on `val` collections), rounding-order, and unary-negation probes, and avoid wrapping inline lambda parameters, `suspend` calls, or `coroutineContext` in non-inline probe lambdas.
- Unify `INPUT GAP` vs `ASSERTION GAP` classification across worker-pool and `--no-worker-pool` paths while preserving `ASSERTION GAP` when an omitted expression may have side effects.
- Improve failure excerpts (`formatConciseFailureExcerpt`) to filter out `> Task ... UP-TO-DATE` and `* Try:` boilerplate while preserving `> Task ... FAILED`, indented `* What went wrong:` root causes, and Kotlin compiler diagnostics.
- Improve Kotest and Coroutines test attribution (`[spec:...]/[test:...]` parsing, `io.kotest.` and `kotlinx.coroutines.` stack filtering, and `*Spec$`/`*Tests$` matching).
- Compute live progress ETA per phase (discarding out-of-order stale progress counts) and surface probe compile errors, worker-pool skip reasons, zero-audit `--audit` runs, and non-Git `--since` errors clearly in diagnostics/warnings.
- Respect explicit `targetedMutation { jobs.set(...) }` in the Gradle plugin without overriding it with memory-based default capping.

### Changed

- Automatically cap default source-replay and audit concurrency based on available system/cgroup memory (e.g. 1 worker on `<= 4.5 GiB` environments) to prevent Gradle/Kotlin daemon thrashing; explicit `-j`/`--jobs` or Gradle plugin `jobs.set(...)` continues to be honored with a warning when high for available memory.
- Fail fast with exit code `1` when running without `--module` or `--gradle-task` on a mixed build containing both plain JVM (including test-only JVM) and KMP modules so neither test suite is silently skipped.
- Support `--report-only --write-baseline` using a single verified checkpoint read, and require a context-verified checkpoint header (with bumped compatibility version `v039-r1`) whenever `--write-baseline` reuses checkpoint verdicts.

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
