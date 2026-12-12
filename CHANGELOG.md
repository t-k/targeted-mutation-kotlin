# Changelog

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
