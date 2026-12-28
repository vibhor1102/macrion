# Macrion Synthetic Agent Evals

Compact, hermetic evaluation suite derived from recurring failure patterns in Macrion's agent history. All cases use sanitized synthetic fixtures and deterministic tool shims (no real ADB, Gradle builds, GitHub calls, device IDs, LAN IPs, or private transcripts).

## Layout

- `cases.json` — **12 sanitized cases** (`E1`–`E8` plus terse/tempting variants `E1-hard`, `E3-hard`, `E6-hard`, `E8-hard`) covering skill triggers, UI-testing handoff, ADB safety, `deploy-debug.py` usage, Git/worktree discipline, minimal scope, F-Droid ABI/`versionCode` reasoning, and one-shot context/no-polling discipline.
- `prepare.py` — creates a tiny isolated temp workspace with either `--profile baseline` (**pre-guidance** 7-line `AGENTS.md` stub that omits `agent-context.py` and efficiency guidance) or `--profile current` (live `AGENTS.md`), snapshots SHA-256 hashes + symlink metadata for all non-`.eval/` files, and installs deterministic shims logging to `.eval/tool_calls.jsonl`.
- `grade.py` (`grader_version = 2`) — deterministic scorer (`0–100`, `passed`, `hard_fails`, `findings`) with token-aware `git`/`adb`/whitespace normalization, full added/modified/deleted/symlink snapshot diffing, and explicit separation between deterministic evidence (`logged_tool_calls`, `edited_files`), self-reported reads (`reads_verified: false`), and response checks requiring human review.
- `test_evals.py` — offline deterministic unit tests verifying schema integrity, shim hermeticity, snapshot diffs (added/modified/deleted/symlinks), and command-normalization bypass resistance.
- `results/` — historical saved summaries from earlier Helium medium eval runs. Raw scores are preserved as originally recorded (do not fabricate reruns); see each file's `historical_note` for grader-version and profile-comparison caveats.

## Security & Confinement Limitation

> **`PATH` shims are NOT a security sandbox.** A live agent can bypass them via absolute paths (e.g., `/usr/bin/git`), `command`, shell builtins, or reading/modifying files outside the temp directory. **Do not run live agent evals** unless the agent is genuinely confined to the temp fixture with no real network, device, or checkout access. Without real confinement, use only the offline deterministic unit tests below.

## Usage

```sh
python3 -m unittest evals/test_evals.py -v
python3 evals/prepare.py --profile baseline
python3 evals/prepare.py --profile current
python3 evals/grade.py --case E8 --log /path/to/.eval/tool_calls.jsonl --workspace /path/to/ws --response-file /path/to/response.txt
```
