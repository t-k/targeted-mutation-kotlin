# targeted-mutation-kotlin

[![Kotlin: 2.0+](https://img.shields.io/badge/kotlin-2.0%2B-7F52FF.svg)](#quick-start)
[![JVM & Android](https://img.shields.io/badge/platform-JVM%20%7C%20Android%20%7C%20KMP-3DDC84.svg)](#android--multi-module-gradle-projects)
[![License: Apache-2.0](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](LICENSE)

**Targeted mutation testing for Kotlin (JVM, Android, and Kotlin Multiplatform)**: observes the runtime values your tests pass through comparisons, synthesizes adjacent reachable boundary thresholds and variable-RHS margins that your suite misses, separates missing inputs (`INPUT GAP`) from weak assertions (`ASSERTION GAP`), and verifies findings via 1-build shared probe replay without modifying your checkout.

> Other languages: [Rust](https://github.com/t-k/targeted-mutation) · [JavaScript and TypeScript](https://github.com/t-k/targeted-mutation-ts) · [Go](https://github.com/t-k/targeted-mutation-go) · [F\* and Pulse](https://github.com/t-k/targeted-mutation-fstar) · [Python](https://github.com/t-k/targeted-mutation-python) · [Swift](https://github.com/t-k/targeted-mutation-swift) · [C](https://github.com/t-k/targeted-mutation-c)

---

## Why targeted mutation testing for Kotlin?

Conventional JVM bytecode mutation tools (`PIT` / `Pitest`) operate on compiled `.class` bytecode, where Kotlin's null-safety intrinsics, inline functions, default arguments, and range helpers generate noisy equivalent mutants—and flat `SURVIVED` lists do not distinguish missing boundary inputs from missing assertions.

`targeted-mutation-kotlin` parses Kotlin source directly with `kotlin-compiler-embeddable` PSI and closes three gaps:

1. **Value-level boundary & margin discovery.** Suppose `freeShipping(price: Int)` checks `price >= 5000`, and tests pass `4800` and `5000`. Those inputs kill `price > 5000` and `price < 5000`, yet `price >= 4999` still passes every test. By recording observed extrema and order-class masks at runtime, `targeted-mutation-kotlin` computes the closed interval of undistinguished thresholds (`4801..5000`), IEEE-754 adjacent `Float`/`Double` boundaries, and variable-RHS margins (`balance >= (price - 1)`) in $O(1)$ without an SMT solver or LLM—jumping across impossible holes (`list.size >= 0`, `flags and 0xF0`, `x shl 3`, `x % 10`).
2. **RIPR survivor diagnosis.** Separates **`INPUT GAP`** (no test passed a distinguishing input) from **`ASSERTION GAP`** (a comparison outcome flipped during replay yet every test still passed), reports the tests that observed the flip, and synthesizes JUnit `assertTrue`/`assertFalse` checks.
3. **1-build shared probe replay for Gradle (JVM, Android, KMP).** Instruments eligible comparison sites into a private (`0700`) isolated workspace snapshot, builds once, forwards `TMT_KOTLIN_*` environment variables via a generated Gradle init script without touching your `build.gradle.kts`, and replays mutants with `--rerun` (skipping recompilation and pruning provably equivalent survivors).

![Classic Mutation Testing vs. Targeted Mutation Testing](docs/images/classic-vs-targeted.svg)

| Dimension | Conventional JVM mutation tools (PIT, etc.) | `targeted-mutation-kotlin` |
| --- | --- | --- |
| **Parsing & Kotlin idioms** | Bytecode-level (noisy on Kotlin intrinsics) | Kotlin compiler PSI (`kotlin-compiler-embeddable`) with **full PIT mutator parity** plus Null-safety (`?:`, `?.`, `!!`), Ranges (`..`, `until`, `..<`), Coroutines, Android, and Compose rules |
| **Targeted pruning beyond comparisons** | Fixed operator swaps, replays every mutant | Synthesizes nearest reachable thresholds/margins AND promotes **arithmetic, bitwise, short-circuiting `&&`/`\|\|`, `if` conditions, and Elvis (`?:`)** to targeted probes with **Lean 4-proved** value-agreement observation pruning (with AST/runtime purity and exception guards) |
| **Execution speed** | Re-runs tests per mutant | **Pre-warmed single-use JUnit Platform worker pool (`-j N`)** with fresh JVM isolation per replay and incremental source-fallback snapshots with file-level work stealing |
| **Survivor diagnosis (RIPR)** | Flat `SURVIVED` | Separates **`INPUT GAP`**, **`ASSERTION GAP`**, **`SOURCE SURVIVOR`**, **`UNTESTED CHANGE`**, and **`UNREACHED`** |
| **Android & KMP support** | Extra plugin setup required | Auto-detects JVM (`test`), Android (`testDebugUnitTest` / `--variant`), KMP (`jvmTest`), and multi-module (`--module :app`) Gradle layouts |
| **Workspace safety** | Modifies build outputs in place | Runs in private `0700` isolated snapshots (symlink-safe cleanup); never mutates your working tree |

---

## Quick start

### Option 1: Gradle Plugin (recommended for JVM, Android, and KMP)

Add the Gradle plugin (`io.github.t-k.targeted-mutation`) to your `build.gradle.kts` (published via Gradle Plugin Portal, or locally via `./gradlew publishToMavenLocal`):

```kotlin
plugins {
    id("io.github.t-k.targeted-mutation") version "0.6.0"
}

targetedMutation {
    profile.set("targeted")          // targeted | conventional | full | source-only
    format.set("markdown")           // text | json | jsonl | sarif | markdown
    outputFile.set(layout.buildDirectory.file("reports/tmt/report.md"))
    suggestAssertions.set(true)
    baselineFile.set(file(".tmt-baseline.json"))
    androidVariant.set("debug")
    jvmArgs.set(listOf("-Djqwik.database="))
}
```

Then run directly with Gradle:

```sh
./gradlew tmtList                                    # preview candidates without building
./gradlew tmtAnalyze                                 # analyze and fail build on unsuppressed gaps
./gradlew tmtAnalyze -Ptmt.full=true -Ptmt.since="$(git merge-base origin/main HEAD)"
./gradlew tmtBaseline                                # record existing gaps to .tmt-baseline.json
./gradlew tmtAndroidE2e                              # 1-build Android E2E via adb shell am instrument
```

### Option 2: Standalone CLI / Fat JAR / Maven Central

- **JDK 21+** (or Gradle 8.x with Kotlin 2.0+ toolchain)
- Target projects using **Gradle** (JVM Kotlin, Android Gradle Plugin unit tests / E2E instrumented tests, or Kotlin Multiplatform `jvmTest`)
- **Security note:** Like `./gradlew test`, `targeted-mutation-kotlin` compiles and executes target project tests with your user permissions inside an isolated workspace. Run it only on code you trust. **External-endpoint caution:** Mutations inside environment/config guards (e.g., `if (isTestEnv)` or URL/endpoint selectors) can redirect test traffic toward real external endpoints if live credentials exist in your environment; run mutation campaigns with credentials unset or pointed at local mocks/stubs.

```sh
# Build the standalone CLI distribution
./gradlew installDist
./build/install/targeted-mutation-kotlin/bin/targeted-mutation-kotlin --version

# Or build a fat JAR / publish to Maven Local (~/.m2)
./gradlew fatJar publishToMavenLocal
java -jar build/libs/targeted-mutation-kotlin-0.6.0-all.jar --version
```

### Example: catching `INPUT GAP` and `ASSERTION GAP`

Given `src/main/kotlin/demo/Checkout.kt`:

```kotlin
package demo

fun freeShipping(price: Int): Boolean = price >= 5000
fun hasDiscount(total: Int): Boolean = total >= 1000
```

And `src/test/kotlin/demo/CheckoutTest.kt`:

```kotlin
package demo

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CheckoutTest {
    @Test
    fun testFreeShipping() {
        assertFalse(freeShipping(4800))
        assertTrue(freeShipping(5000))
    }

    @Test
    fun testHasDiscountWeakly() {
        hasDiscount(1000) // return value not asserted
    }
}
```

Run `targeted-mutation-kotlin analyze --suggest-assertions`:

```text
INPUT GAP src/main/kotlin/demo/Checkout.kt:3:41 [integer-threshold]
  expression: price >= 5000
  mutation: price >= 4999 [observed]
  observed-equivalent thresholds: 4801..5000
  distinguishing input: 4999
  add a check for freeShipping(4999) == false
    assertFalse(freeShipping(4999))

ASSERTION GAP src/main/kotlin/demo/Checkout.kt:4:40 [comparison-boundary]
  expression: total >= 1000
  mutation: total > 1000 [replayed]
  tests that observed the change: demo.CheckoutTest.testHasDiscountWeakly
```

---

## Android & multi-module Gradle projects

`targeted-mutation-kotlin` automatically inspects `build.gradle.kts` / `build.gradle` and `settings.gradle.kts`:

- **Android modules** (`com.android.application`, `com.android.library`, `android { ... }`): automatically selects `testDebugUnitTest` (or `test<Variant>UnitTest` via `--variant release`) and preserves `local.properties` (`sdk.dir`) in the isolated snapshot.
- **Multi-module projects**: pass `--module :app` or `--module :core:domain` to scope discovery and Gradle test execution. `--module :` selects the root project alone (`:test`).
- **Kotlin Multiplatform (KMP)**: automatically selects `jvmTest` (including version catalog aliases, `buildSrc` convention plugins, `explicitApi()`, and `org.gradle.configuration-cache=true` builds; override any task with `--gradle-task`). For mixed builds containing both plain JVM and KMP modules, pass `--module <path>` or `--gradle-task <task>` so neither suite is silently skipped.

```sh
# Android app module unit tests (runs :app:testDebugUnitTest via persistent JUnit 4/5 workers)
targeted-mutation-kotlin analyze --root /path/to/android-repo --module :app --full

# Android E2E / Instrumented tests (Espresso, Compose UI Test, UI Automator) — 1 APK build, 0 rebuilds!
# Always pass --checkpoint and --progress for long E2E runs so partial progress survives timeouts/interruptions.
targeted-mutation-kotlin analyze --root /path/to/android-repo --module :app --android-e2e --checkpoint .tmt-e2e.jsonl --progress

# Two-stage workflow: run fast unit tests first, then evaluate ONLY unit-surviving/unreached mutants in E2E
targeted-mutation-kotlin analyze --module :app --full --format json --out unit.json
targeted-mutation-kotlin analyze --module :app --android-e2e --replay-survivors unit.json --checkpoint .tmt-e2e.jsonl --progress

# Parallel Android E2E across multiple connected emulators/devices (each device resets its own app data)
targeted-mutation-kotlin analyze --module :app --android-e2e --device emulator-5554,emulator-5556 --android-clear-data --checkpoint .tmt-e2e.jsonl --progress

# Single-device Android E2E with external backend DB reset after any failed trial
targeted-mutation-kotlin analyze --module :app --android-e2e --device emulator-5554 --android-clear-data --after-failed-trial "scripts/reset-e2e-db.sh" --checkpoint .tmt-e2e.jsonl --progress

# Android release unit tests with a specific test class filter
targeted-mutation-kotlin analyze --module :feature:checkout --variant release --test "*PricingTest*"

# Custom Gradle task
targeted-mutation-kotlin analyze --gradle-task :shared:jvmTest --full
```

> **E2E idempotency & external state:** Because mutation testing replays tests repeatedly (including mutants that abort mid-test before teardown runs), E2E suites that mutate persistent external state (Room/SQLite, backend DB, SharedPreferences) should use unique per-run identifiers or reset state via `--android-clear-data` / `--after-failed-trial`.

---

## Mutation profiles & operator catalogue

| Profile | Flag | What runs |
| --- | --- | --- |
| **`targeted`** *(default)* | *(none)* | Mistakes that tests often miss: comparison boundaries, negations, thresholds and margins, logical operators and operands, arithmetic, `min`/`max`, sort order, `any`/`all`, `first`/`last`, null fallbacks, `catch` blocks, and early-exit guards (see below). |
| **`conventional`** | `--conventional` | Only the comparison boundary and negation swaps of `targeted`, without threshold/margin synthesis or observation pruning. |
| **`full`** | `--full` | Everything in `targeted` plus the full Kotlin, Coroutines, Android, and Jetpack Compose catalogue below. |
| **`source-only`** | `--source-only` | Full catalogue evaluated strictly via isolated physical source edits without probe instrumentation. It has no synthesized thresholds (`integer-threshold`, `float-threshold`, `comparison-margin`). |

### Rules of the default profile

| Rule | Mutations |
| --- | --- |
| `comparison-boundary`, `comparison-negation` | `<` ↔ `<=`, `>` ↔ `>=`; `<` ↔ `>=`, `==` ↔ `!=`, also for `Comparable` operands and `null` checks |
| `integer-threshold`, `float-threshold`, `comparison-margin` | Attainability-aware `±1` thresholds, IEEE-754 neighbours, `a >= (b ± 1)` |
| `logical-operator`, `logical-operand`, `remove-not` | `&&` ↔ `\|\|`; `a && b` → `a` or `b`; `!x` → `x` |
| `arithmetic-operator` | `+` ↔ `-`, `*` ↔ `/`, `%` → `*` (one replacement per operator; `--full` adds the others) |
| `extreme-swap`, `sort-order` | `min` ↔ `max`, `minOf` ↔ `maxOf`, `minBy` ↔ `maxBy`, `coerceAtLeast` ↔ `coerceAtMost`; `sortedBy` ↔ `sortedByDescending`, `compareBy` ↔ `compareByDescending`, `sortedWith(c)` → reversed |
| `quantifier-swap`, `sequence-end` | `any` ↔ `all`; `first` ↔ `last`, `find` ↔ `findLast`, `indexOf` ↔ `lastIndexOf` |
| `null-fallback`, `optional-empty` | `a ?: b` → `b`; a returned `T?` or `Optional<T>` → `null` / `Optional.empty()` |
| `catch-path` | `catch (e: E) { ... }` rethrows `e`; `runCatching { ... }.getOrNull()` → `getOrThrow()` |
| `guard-outcome` | `if (invalid) return` / `throw ...` before more code no longer exits |

All of them are compiled into one shared build and switched on at run time. Operand types are not resolved beforehand: a mutant that the compiler rejects, such as `-` on two strings, is reported as `non-viable` after one rebuild of the probes, provided the original code next to it did compile there and no earlier probe in the same function could have hidden a smart cast from it. These mutants need a source rebuild of their own:

- mutants that would break a smart cast further down
- mutants that could change an inferred type and with it the choice between overloads: `a ?: b` with possibly different types as in `val v = a ?: b`, arithmetic on operands that are not known to be numbers as in `pick(a + b)`, `pick(result.getOrNull())`, `val v = try { ... } catch ...`, and swapped calls such as `val v = order.items.first()` unless the file shows that the receiver has a type of the standard library
- mutants of a `tailrec` call, which a probe would turn into real recursion
- `!x` where `x` is known not to be a `Boolean`
- `catch` blocks whose exception is named `_`

The Android E2E mode has a single APK, so it reports those as `not-evaluated` (exit code `3`).

Narrow a run with `--rule`, `--exclude-rule`, or `--conventional`, or record the current gaps with `--write-baseline`. A `--rule` that the selected profile does not have is an error. `elvis-operator` is still accepted for `null-fallback`, and `tmt:ignore` comments with a former rule name keep working.

### Full catalogue (`--full` / `--source-only`)

| Family | Rules | Mutations |
| --- | --- | --- |
| **Comparisons & logic (Targeted probes)** | `comparison-boundary`, `comparison-negation`, `comparison-operator`, `integer-threshold`, `float-threshold`, `comparison-margin`, `logical-operator`, `logical-operand`, `condition-constant`, `condition-negation`, `remove-not` | Relational/equality swaps, threshold/margin shifts, short-circuiting `&&` ↔ `\|\|` & operand drops, `if`/`while` constant conditions & negation, `!x` → `(x)` |
| **Kotlin null-safety, ranges & types** | `null-fallback` *(Targeted probe)*, `optional-empty`, `catch-path`, `guard-outcome`, `safe-call-force`, `remove-non-null-assert`, `range-boundary`, `membership-negation`, `type-check-negation` | `a ?: b` → `b`, `return x` → `return null`, `catch` → rethrow, skipped early exits, `a?.b` → `a!!.b`, `a!!` → `a`, `..` ↔ `until` / `..<`, `in` ↔ `!in`, `is` ↔ `!is` |
| **Arithmetic, bitwise & control flow** | `arithmetic-operator` *(Targeted probe)*, `bitwise-operator` *(Targeted probe)*, `remove-bitwise-not`, `compound-assignment`, `increment-decrement`, `unary-sign`, `integer-rounding-order`, `statement-remove`, `remove-else`, `remove-when-branch`, `loop-control` | `+`/`-`/`*`/`/`/`%`, `and`/`or`/`xor`/`shl`/`shr`/`ushr`/`.inv()`, compound assignments, `++`↔`--`, `-x`→`(x)`, `(a * b) / c`→`((a / c) * b)`, void call/increment removal, `else`/`when` branch removal, `break`↔`continue` |
| **Literals, collections, returns & stdlib** | `boolean-literal`, `integer-literal`, `string-literal`, `empty-collection`, `remove-collection-element`, `return-value`, `extreme-swap`, `sort-order`, `quantifier-swap`, `sequence-end`, `method-alternative` | `true`↔`false`, integer `±1`, string `""`↔`"mutated"`, `listOf`/`setOf`/`mapOf` emptying & element pruning, block + single-expression return replacements, `min`↔`max`, `minOf`↔`maxOf`, `coerceAtLeast`↔`coerceAtMost`, `first`↔`last`, `take`↔`drop`, `takeWhile`↔`dropWhile`, `all`↔`any`, `filter`↔`filterNot`, `sorted`↔`sortedDescending`, `startsWith`/`endsWith`/`contains`, `removePrefix`↔`removeSuffix`, `indexOf`↔`lastIndexOf`, `replaceFirst`→`replace`, `trim`/`trimStart`/`trimEnd`, `map`↔`mapNotNull`, `floor`↔`ceil` |
| **Coroutines, Android & Compose** | `coroutines-cancellation-check`, `coroutines-dispatcher`, `android-view-visibility`, `android-bundle-default`, `compose-remember-key` | `ensureActive()` removal, `isActive` → `true`, `Dispatchers.IO` ↔ `Default` / `Main` → `Default`, `View.VISIBLE` ↔ `GONE`/`INVISIBLE`, `Bundle.getBoolean`/`getInt` default flips, `remember(key) { ... }` → `remember { ... }` |

---

## Workflows, exit codes & configuration

### Exit codes & accounting identities

| Exit code | Meaning |
| ---: | --- |
| **`0`** | Complete run with zero unsuppressed gaps, or with any number of gaps under `--no-fail-on-gaps` / `fail_on_gaps = false` (also `list`, `version`, `--help`) |
| **`1`** | CLI usage error, invalid config/baseline, or failing baseline test suite |
| **`2`** | Complete run (`incomplete == 0`) with at least one unsuppressed gap, unless `--no-fail-on-gaps` / `fail_on_gaps = false` is set |
| **`3`** | Run completed with `incomplete > 0` (`unstable`, `timeout`, `build-error`, `error`, `audit-disagreement`) — `--write-baseline` does not overwrite the baseline |

Every JSON (`schema: 1`) report satisfies:
- `mutants_run == killed + survived`
- `kill_grace_exited + forced_kills <= timed_out` and `timed_out <= killed + incomplete` (`timed_out`, `kill_grace_exited`, and `forced_kills` are always emitted even when `0`; deterministic hit-limit timeouts need no process termination)
- `survived == survivor_breakdown.reported + survivor_breakdown.suppressed`
- `evaluation` is `"complete"`, `"incomplete"`, or `"baseline-failed"` (when baseline tests fail or time out under `--format json`/`jsonl`/`sarif`/`markdown`, a structured `baseline-failed` report with `baseline_failure` metadata—or SARIF `executionSuccessful: false` with an error notification—is emitted instead of a 0-byte file; pass `--verbose` to include full raw baseline logs on stderr)

### Common CI & PR recipes

Gradle builds with test class or method filters, JUnit categories, tags or engine filters use Gradle for both tracing and replay. This preserves the selected tests and may increase run time. TMT enables JUnit XML in the snapshot and checks individual failures even when `ignoreFailures` lets Gradle exit successfully. Missing or invalid reports fail the baseline or mark the replay as a build error. A successful run with every selected test task marked `NO-SOURCE` counts as zero tests. Exit 137 from Gradle or a test executor invalidates the replay even if another test JVM recorded failures or reached the hit limit.

Use `--json-out`, `--jsonl-out`, `--sarif-out` and `--markdown-out` together to save several formats from one campaign. Use a distinct path for each report, checkpoint and baseline. Only `--baseline` and `--write-baseline` may share a path for updates. The CLI and Gradle plugin also reserve the baseline lock path (for example, `.baseline.json.lock`). Concurrent writers to the same checkpoint are rejected. If a report fails to write, the CLI attempts the remaining formats and lists all failures.

`--since` supports Gradle roots nested inside Git repositories. With `--undo-changes`, the `git-revert` rule respects `--rule`, `--exclude-rule` and `--lines`. A matching hunk is reverted as a unit. Use `--require-reached` with `--report-only` to apply the same reachability check as a resumed run.

#### Minimal CI setup (PR Markdown summary + baseline)

```sh
# 1. Seed baseline once on main (commit .tmt-baseline.json)
targeted-mutation-kotlin baseline --out .tmt-baseline.json

# 2. PR gate: Markdown summary + fail on new unsuppressed gaps
# --since compares the revision with the working tree, so use the merge base: with bare `origin/main`,
# changes merged to main after your branch diverged appear as reverted in the diff.
targeted-mutation-kotlin analyze \
  --since "$(git merge-base origin/main HEAD)" \
  --baseline .tmt-baseline.json \
  --require-reached \
  --format markdown --markdown-summary --out tmt-summary.md
```

```sh
# Preview candidates without building
targeted-mutation-kotlin list --full --lines src/main/kotlin/Pricing.kt:10-40

# PR gate: changed lines since merge-base + hunk reversion (UNTESTED CHANGE) + SARIF 2.1.0
targeted-mutation-kotlin analyze --full --since "$(git merge-base origin/main HEAD)" --undo-changes --format sarif --out tmt.sarif

# Incremental adoption with baseline
targeted-mutation-kotlin baseline --out .tmt-baseline.json --full
targeted-mutation-kotlin analyze --full --baseline .tmt-baseline.json

# Deterministic 4-way CI sharding with crash-safe checkpoints and probe self-audit
targeted-mutation-kotlin analyze --full --shard 0/4 --checkpoint .tmt-shard-0.jsonl --audit 5 --format jsonl

# Resume an interrupted run (automatically re-evaluates incomplete/unevaluated entries)
# or render a report directly from a partial checkpoint without running Gradle
targeted-mutation-kotlin analyze --full --checkpoint .tmt-shard-0.jsonl
targeted-mutation-kotlin analyze --full --checkpoint .tmt-shard-0.jsonl --report-only --format json --out report.json

# Replay only surviving gaps from a previous report after strengthening tests
targeted-mutation-kotlin analyze --replay-survivors before.jsonl --progress

# Inspect a single finding (from file or piped JSON/JSONL) and emit JUnit 5 @Disabled stubs for gaps
targeted-mutation-kotlin analyze --format json --out report.json --emit-todos src/test/kotlin/TmtTodoTests.kt
targeted-mutation-kotlin explain <finding-id-or-site> --from report.json
```

> **Checkpoints, interruptions, `--kill-grace`, cleanup hooks & worker diagnostics:** Re-running with the same `--checkpoint` reuses completed verdicts (written immediately after each completed trial, including `unreached`) and automatically re-evaluates any `error`/`unstable`/`timeout`/`not-evaluated` entries. On `SIGINT`/`SIGTERM`, `analyze` flushes a partial report with `"interrupted": true` (marking remaining candidates `not-evaluated` with report `exitCode: 3`, while the process exits with standard signal status such as `130`/`143`) and terminates active child processes / ephemeral snapshots instead of leaving a 0-byte output file or orphaned processes. When running under `timeout` or CI through a launcher shim/wrapper (such as `asdf`, `mise`, or `./gradlew`), the wrapper may exit before the underlying JVM finishes flushing `--out`; invoke `java -jar` / the installed CLI directly or wait for the output file (or `--checkpoint`) to settle. `--timeout` bounds each mutant trial externally without overriding your test framework's own per-test `@Timeout` settings. A trial that times out runs once more with no other mutant running, so a timeout caused by parallel load is not counted as a detection: the mutant is `killed` when its tests fail or time out again (`timeout` with `--fail-on-timeout`), and otherwise `timeout`, which leaves the run incomplete (exit `3`). `--timeout` limits the test phase of each of the two runs. Rebuilds, `--kill-grace`, `pm clear`, and cleanup hooks come on top, and the hooks may run for both. Because reruns happen one at a time while all other mutants wait, their durations add up regardless of `--jobs`: 10 mutants that hang with `--timeout 120` add at least 20 minutes. On Android, the rerun uses the same device, and a timeout of `pm clear` is an incomplete `timeout`, never a detection. A `killed` timeout from a checkpoint without a matching campaign header is not reused: it is evaluated again, or reported as `not-evaluated` with `--report-only`. Timed-out test processes receive `SIGTERM` first for `--kill-grace` seconds before `SIGKILL`; `counts.kill_grace_exited` and `counts.forced_kills` are always emitted so you can distinguish clean grace exits from forced kills. Configure `after_abnormal_exit` / `--after-abnormal-exit` to reap leaked containers/resources on timeouts or crashes (`TMT_ABNORMAL_REASON`, `TMT_CANDIDATE_ID`, `TMT_LAST_TEST`), or `after_failed_trial` / `--after-failed-trial` to reset external DB/state after *any* failed mutant trial (`TMT_TRIAL_OUTCOME`, `TMT_CANDIDATE_ID`, `TMT_LAST_TEST`). Note for Testcontainers users: `org.testcontainers.sessionId` is derived from the parent process (which stays alive throughout the campaign), so mid-run reaping scripts should identify orphaned containers by test process PID or start-time labels rather than `sessionId`. Because all tests execute inside an isolated workspace snapshot, test-generated failure artifacts (such as property-test failure databases) never pollute your Git working tree; pass `jvm_args` in `.tmt.toml` or `--jvm-arg` (e.g. `-Djqwik.database=`, `-Dkotest.proptest.default.iteration.count=100`, `-Xmx1g`) to control property-testing frameworks or JVM options consistently across both persistent workers and Gradle runs. If replay reports `Test inventory drifted from baseline`, check whether dynamic (`@TestFactory` / `DynamicTest`) or `@ParameterizedTest` display names embed run-specific values such as UUIDs, random hex tokens, or timestamps—the diagnostic hint prints a redacted example (`(e.g. .../<UUID>)`) so you can locate and stabilize the display name immediately. When persistent workers encounter unactivated test failures (state leakage from a preceding mutant) or crashes, the contaminated worker is retired and top failing tests plus preceding mutant IDs are surfaced in `worker_diagnostics` (note: `worker_diagnostics[].count` counts worker failure/retirement events, not the total number of mutants routed to source fallback in `counts.source_fallback_reasons`). To force-replay observation-pruned (`[observed]`) survivors, pass `--verify-survivors`.

### Inline suppressions & `.tmt.toml` / `tmt.toml`

Suppress intentional boundaries with:
- `// tmt:ignore <reason>` or `/* tmt:ignore <reason> */` on the same line or on a standalone comment line immediately above.
- Rule-scoped: `// tmt:ignore[condition-constant,comparison-boundary] <reason>`.
- Mutation/column-scoped: `// tmt:ignore[condition-constant:true] <reason>`, `// tmt:ignore[logical-operand@12] <reason>`, or `// tmt:ignore[logical-operator@12:||] <reason>` (supports both `rule@col:mutation` and `rule:mutation@col`, plus natural diff aliases such as `||`, `&&`, `?:`, `?.`, `!!`, `..`, `until`, `..<`, `== null`, `!= null`).
- Subexpression-scoped inline block comment: `a || /* tmt:ignore[logical-operand] */ b` *(most resilient to auto-formatters like ktlint/ktfmt, which can move trailing `// tmt:ignore` comments onto an adjacent line)*.

Unknown rule names, unmatched directives, and over-broad `tmt:ignore` comments that also match `KILLED` mutants are reported in `warnings`.

Optional `.tmt.toml` or `tmt.toml` in your project root (having both is an error; pass `--no-config` to ignore them). Settings apply in the order top level, `[kotlin]`, then `[jvm]` or `[android_e2e]` for the active runner:

```toml
profile = "targeted"
module = ":app"
android_variant = "debug"
timeout = 120
kill_grace = 5
infra_retries = 1
exclude = ["**/generated/**", "**/build/**"]
copy_exclude = ["tmp/**", "data/**"]
checkpoint_files = ["testdata/**"]
checkpoint_env = ["FEATURE_FLAG"]
exclude_rules = ["string-literal:messages"]
after_abnormal_exit = "python3 scripts/reap-testcontainers.py"
fail_on_gaps = true
fail_on_empty = false
require_reached = false
fail_on_timeout = false

[jvm]
jobs = 4
jvm_args = ["-Djqwik.database=", "-Xmx1g"]

[android_e2e]
timeout = 300
build_timeout = 600
android_clear_data = true
after_failed_trial = "scripts/reset-e2e-db.sh"
```

A repository with several languages can share one `tmt.toml`: put Kotlin settings under `[kotlin]`; the sections of the other TMT tools (`[rust]`, `[c]`, `[go]`, `[swift]`, `[python]`, `[ts]`, `[fstar]`) are ignored. Lines without `=`, malformed arrays or strings, invalid escapes in double-quoted strings, out-of-range or quoted numbers, a key or section that appears twice (`mutators` and `profile` are the same key), and unknown keys, sections, rules, or profiles stop the run with exit code `1`, as do control and bidirectional formatting characters anywhere in the file. `timeout` and `build_timeout` accept 1 to 31536000 seconds (one year).

Unsuppressed gaps make `analyze` exit with `2`. Pass `--no-fail-on-gaps` (or set `fail_on_gaps = false`) to exit `0` instead, for example in a report-only CI job; errors still exit `1` and incomplete runs `3`. `--fail-on-gaps` overrides the config file.

Baseline files (`.tmt-baseline.json`) record project/module metadata and human-readable `entries` with an optional `reason` field. Scoped runs merge updates without deleting out-of-scope entries or `reason` notes (pass `--replace-baseline` to replace all entries), empty-scope runs never wipe non-empty baselines, and cross-module/cross-project baseline mix-ups fail fast with exit code `1`.

---

## Formal verification & performance

- **Lean 4 machine-checked proofs** (`verification/lean/TargetedPruning.lean`): proves value-agreement soundness (assuming pure, non-throwing expressions; side effects and exceptions are guarded separately at AST/runtime level) for 3-bit comparison order-class pruning, short-circuiting `&&`/`||` drop-RHS pruning, 2-bit condition-constant pruning, and Elvis `a ?: b -> b` nullability diff-bit pruning.
- **PICT combinatorial test tables** (`verification/pict/`): `comparison-analysis.pict` (62 cases, 10 seeds), `campaign-verdict.pict` (40 cases, 12 seeds), `targeted-operators.pict` (37 cases, 11 seeds), `dogfood-gates.pict` (26 cases, 10 seeds), `v038-audit-remediation.pict` (35 cases, 14 seeds), `v039-oss-dogfood-fixes.pict` (127 cases, 38 seeds), `v039-run-guards.pict` (51 cases, 31 seeds), `config-strictness.pict` (123 cases, 29 seeds), `timeout-recheck.pict` (41 cases, 22 seeds), `fail-on-gaps.pict` (21 cases, 10 seeds), `rule-selection.pict` (64 cases, 26 seeds), `elvis-inference.pict` (44 cases, 20 seeds), `perf-phase2a-order.pict` (15 cases, 5 seeds), `perf-phase3-shadow.pict` (22 cases, 8 seeds), and `operator-probes.pict` (43 cases, 21 seeds), executed directly as JUnit 5 parameterized tests.
- **TLA+ models** (`verification/tla/verify-tla.sh`): model-checked with TLC in CI across `Campaign.tla`, `WorkerSelection.tla`, `WorkerIsolation.tla`, `ReplayTimeout.tla`, `TimeoutRecheck.tla`, `TaskReplay.tla`, `Shadow.tla`, and `CheckpointSegments.tla` (invariants and, for `TimeoutRecheck.tla`, completion under fairness; negative configs verify the expected violations).
- **Replay performance.** The v0.3.9 timings predate fresh JVM isolation and a wider targeted profile. They cannot predict current throughput. Each worker replay now uses a pre-warmed, single-use JVM. Phases 0–3 retain isolation while reducing repeated work through observation pruning, static integer equivalence, test prioritization and dynamic comparison sharing. Up to 63 sibling mutations can share a replay when they agree with the representative at every visit. Divergent siblings run separately. Auditing and `--verify-survivors` disable dynamic sharing.
- Run `benchmarks/pit_vs_tmt.sh` on the target machine and compare wall time alongside mutant counts, replays, avoided runs and source fallbacks. JVM startup costs and test selection vary by project.

## License

Apache License 2.0 — see [LICENSE](LICENSE).
