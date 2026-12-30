# Macrion Agent Workflow Measurement Plan

Tracks whether the tool-call and compute optimizations reduce wasted time in real Macrion sessions.

## Baseline (measured before changes)

| Metric | Baseline | Source |
| --- | --- | --- |
| Waiting / polling time | ~63 min across 12 Codex sessions | TOOL CALL WINS audit |
| Overlapping file reads | 495 / 992 Antigravity file reads (~50%) | TOOL CALL WINS audit |
| Focused unit-test config cache hit rate | 32 hits / 130 runs (~25% hit, 75% miss) | Last 200 `.gradle/deploy-debug` runs |
| Focused unit-test wall time (CC miss vs hit) | p50 40s vs 17s (avg 54.4s vs 27.4s) | Last 200 `.gradle/deploy-debug` runs |
| Small-module filter switch (`:core:common:settings`) | 10s Gradle (12s helper), CC miss | Live check on `main` (`ee6e54679`) |

## Changes Applied

- **Focused test CC reuse:** `scripts/deploy-debug.py` + `scripts/debug-tests.init.gradle` pass filters via `.gradle/deploy-debug-filters/` at execution time instead of `--tests <pattern>` (including included-build tests such as `:build-logic:*:test`). Each distinct task-set, mode, or ABI still incurs one configuration-cache miss to store its entry. Stale `.filters` files are cleaned up in a `finally:` block after each run.
- **One-shot snapshot helper:** `scripts/agent-context.py` collects Git status/head, latest `deploy-debug` log summary, running Gradle daemon PIDs (without spawning a JVM), and attached ADB devices (without starting the ADB server) in a single call.
- **Concise agent guidance:** `AGENTS.md` records completion-notification, read-once, batching, and local-data rules without bloating routine prompts.

## How to Re-measure (after ~10–15 real Macrion sessions)

1. **Waiting / polling (Codex sessions):** Re-run the same audit query counting sleep/poll/status-check loops per session and total elapsed wait minutes; compare against **~5.25 min/session** baseline (63 min / 12 sessions). Target: **< 1 min/session** (excluding legitimate user/manual QA waits).
2. **Overlapping file reads (Antigravity sessions):** Re-count read calls whose path and line range overlap an earlier read of the unchanged file in the same session; compare against **50%** (495 / 992). Target: **< 15%**.
3. **Focused unit-test config cache hit rate:** Summarize recent `.gradle/deploy-debug/*/test.log` files for `Reusing configuration cache.` vs `Calculating task graph as`. Target: **> 75% hit rate** (up from ~25%).
4. **Repeated JVM/Git/ADB calls:** Check whether agents use `python3 scripts/agent-context.py` for startup/status snapshots instead of chaining separate `git status`, `git log`, `adb devices`, and `./gradlew --status` calls.
