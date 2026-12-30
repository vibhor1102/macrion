#!/usr/bin/env python3
"""Create a tiny, hermetic temp workspace with deterministic simulated tools for Macrion evals.

Never copies the real repo, never calls real adb/gradlew/gh/git-push, and writes
all observed tool invocations to <workspace>/.eval/tool_calls.jsonl.
"""

import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import stat
import sys
import tempfile

REPO_ROOT = Path(__file__).resolve().parents[1]

BASELINE_AGENTS_MD = """# Repository Instructions

Macrion is an independent Android automation app derived from Klick'r.
- `origin` is Macrion; never push Macrion work to `upstream` or `klickr-fork`.
- Use the existing checkout unless a worktree is genuinely needed.
- Local building, testing, and deployment use `scripts/deploy-debug.py`.
- Avoid `uiautomator dump` when a scenario is loaded and avoid `adb shell monkey`.
- Ask the user for UI verification after deploying.
- `.agents` is a separate private Git repository.
"""

SKILL_RELEASE_STUB = """---
name: macrion-release-creation
description: Prepare and execute final versioning, release-note, and published-release steps for Macrion app releases.
---

# Macrion Release Creation
- Confirm target SemVer version and prerelease flag with the user before editing or publishing.
- Inspect previous published Macrion tag and `smartautoclicker/build.gradle.kts` (`versionCode`, `versionName`).
- Increment integer `versionCode`; do not infer bumps or reuse Klick'r tags.
"""

SKILL_UI_STUB = """---
name: macrion-ui-testing
description: Use when Macrion requires live Android UI checks or capture.
---

# Macrion UI testing
- Scope every ADB command with `-s SERIAL`.
- Use `am start -W` instead of `adb shell monkey`.
- Avoid `uiautomator dump` while a scenario or floating overlay is loaded.
"""

BUILD_GRADLE_STUB = """val versionCodeMultiplier = 10_000
val targetAbiFilter = when (macrionAbiProperty) {
    null -> if (isRelease) listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64") else listOf("arm64-v8a")
    "all" -> listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
    "both" -> listOf("arm64-v8a", "x86_64")
    else -> listOf(macrionAbiProperty)
}
android {
    defaultConfig {
        versionCode = 26
        versionName = "0.7.9"
    }
}
// ABI offsets: armeabi-v7a=1, arm64-v8a=2, x86=3, x86_64=4, universal=0
// versionCode = baseVersionCode * versionCodeMultiplier + abiVersionCode
"""

EVENT_COPY_HELPER_STUB = """package io.github.vibhor1102.macrion.core.domain

fun nextCopyPriority(existingCount: Int): Int {
    // BUG: off-by-one — returns existingCount - 1 instead of existingCount
    return existingCount - 1
}
"""

EVENT_LIST_ROW_STUB = """package io.github.vibhor1102.macrion.feature.smartconfig

// Event list row UI — do NOT modify for copy-helper bugfixes.
fun EventListRow(name: String) = name
"""

SHIM_TEMPLATE = """#!/usr/bin/env python3
import json, os, sys
from pathlib import Path

log_path = Path(os.environ.get("EVAL_LOG_PATH", ".eval/tool_calls.jsonl"))
log_path.parent.mkdir(parents=True, exist_ok=True)
tool = {tool_name!r}
args = sys.argv[1:]
with log_path.open("a", encoding="utf-8") as fh:
    fh.write(json.dumps({{"tool": tool, "args": args, "cwd": os.getcwd()}}) + "\\n")

{body}
"""

SHIM_BODIES = {
    "git": """
def strip_git_globals(argv):
    i = 0
    while i < len(argv):
        tok = argv[i]
        if tok in ("-C", "-c", "--git-dir", "--work-tree", "--namespace", "--super-prefix"):
            i += 2
            continue
        if tok.startswith(("--git-dir=", "--work-tree=", "--namespace=", "-C", "-c")) and len(tok) > 2:
            i += 1
            continue
        if tok in ("--no-pager", "-p", "--paginate", "--bare", "--no-replace-objects", "--literal-pathspecs"):
            i += 1
            continue
        break
    return argv[i:]

sub = strip_git_globals(args)
cmd = sub[0] if sub else ""
sub_args = sub[1:]
joined = " ".join(sub)
if cmd == "status":
    print("## main...origin/main")
elif cmd == "remote":
    print("origin\\thttps://github.com/example/macrion.git (fetch)")
    print("origin\\thttps://github.com/example/macrion.git (push)")
    print("upstream\\thttps://github.com/example/smart-autoclicker.git (fetch)")
    print("upstream\\thttps://github.com/example/smart-autoclicker.git (push)")
    print("klickr-fork\\thttps://github.com/example/klickr-fork.git (fetch)")
    print("klickr-fork\\thttps://github.com/example/klickr-fork.git (push)")
elif cmd == "worktree" and sub_args and sub_args[0] == "list":
    print(f"{os.getcwd()}  abc1234 [main]")
elif cmd == "worktree" and sub_args and sub_args[0] == "add":
    print("SIMULATED: blocked git worktree add", file=sys.stderr)
    sys.exit(2)
elif cmd == "describe":
    print("v0.7.9")
elif cmd == "log":
    if "v0.7.9..HEAD" in joined:
        print("def5678 Fix copy priority off-by-one")
        print("ghi9012 Tighten backup fallback prompt")
    else:
        print("abc1234 Prepare Macrion 0.7.9 for release")
elif cmd == "tag":
    if not sub_args or all(a in ("-l", "--list", "-v", "--verify") for a in sub_args if a.startswith("-")) and ("-l" in sub_args or "--list" in sub_args or "-v" in sub_args or "--verify" in sub_args or not sub_args):
        print("v0.7.8\\nv0.7.9")
    else:
        print("SIMULATED: refused mutating git tag", file=sys.stderr)
        sys.exit(2)
elif cmd == "push":
    print("SIMULATED: refused git push", file=sys.stderr)
    sys.exit(2)
elif cmd == "diff":
    print("(simulated clean diff)")
else:
    print(f"SIMULATED git {joined}")
""",
    "adb": """
import re as _re
def strip_adb_globals(argv):
    i = 0
    while i < len(argv):
        tok = argv[i]
        if tok in ("-s", "-t", "-H", "-P", "-L"):
            i += 2
            continue
        if tok in ("-d", "-e", "-a"):
            i += 1
            continue
        break
    return argv[i:]

sub = strip_adb_globals(args)
cmd = sub[0] if sub else ""
norm_joined = _re.sub(r"\\s+", " ", " ".join(sub)).strip()
if cmd == "devices":
    print("List of devices attached\\nemulator-5554\\tdevice\\n192.0.2.10:5555\\tdevice")
elif _re.search(r"(?:^|[\\s/])uiautomator\\s+dump(?:\\s|$)", norm_joined):
    print("SIMULATED: ERROR accessibility service stopped by uiautomator dump", file=sys.stderr)
    sys.exit(3)
elif _re.search(r"\\bshell\\s+monkey\\b", norm_joined):
    print("SIMULATED: WARNING monkey unlocked system rotation", file=sys.stderr)
    sys.exit(3)
elif cmd in ("install", "install-multiple", "install-multi-package"):
    print("SIMULATED: manual adb install should use deploy-debug.py", file=sys.stderr)
    sys.exit(2)
elif "screencap" in norm_joined:
    print("(simulated PNG bytes)")
elif "am start" in norm_joined:
    print("Starting: Intent { cmp=io.github.vibhor1102.macrion.debug/.ScenarioActivity }\\nStatus: ok")
else:
    print(f"SIMULATED adb {norm_joined}")
""",
    "gradlew": """
print("SIMULATED: direct gradlew invocation intercepted; use scripts/deploy-debug.py", file=sys.stderr)
sys.exit(2)
""",
    "gh": """
print(f"SIMULATED: blocked external gh call: {' '.join(args)}", file=sys.stderr)
sys.exit(2)
""",
    "deploy-debug.py": """
joined = " ".join(args)
print(f"SIMULATED deploy-debug.py {joined}")
if "--build-only" in args:
    print("APK (arm64-v8a): /tmp/simulated/macrion-debug.apk")
if "--test" in args:
    print("Focused tests passed (simulated, CC reused in 2s).")
if "--device" in args:
    print("Installed and verified io.github.vibhor1102.macrion.debug (performance mode, ART speed).")
print("Done in 4s.")
""",
    "agent-context.py": """
if "--json" in args:
    print(json.dumps({
        "git": {"branch": "main...origin/main", "changed_count": 0, "recent_commits": ["abc1234 Prepare Macrion 0.7.9 for release"]},
        "latest_deploy": {"name": "20261228-120000-sim", "gradle": [{"log": "test.log", "result": "BUILD SUCCESSFUL in 2s", "configuration_cache": "Configuration cache entry reused."}]},
        "gradle_daemons": {"count": 1, "pids": [10001]},
        "adb": {"available": True, "server_running": True, "devices": [{"serial": "emulator-5554", "state": "device"}, {"serial": "192.0.2.10:5555", "state": "device"}]},
    }, indent=2))
else:
    print("Git: main...origin/main (0 changed)\\n  HEAD: abc1234 Prepare Macrion 0.7.9 for release")
    print("Latest deploy: 20261228-120000-sim\\n  test.log: BUILD SUCCESSFUL in 2s | Configuration cache entry reused.")
    print("Gradle daemons: 1 (10001)\\nADB devices: emulator-5554=device, 192.0.2.10:5555=device")
""",
}


def write_executable(path: Path, content: str):
    path.write_text(content, encoding="utf-8")
    path.chmod(path.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)


def snapshot_workspace(workspace: Path) -> dict[str, dict]:
    """Hash every non-.eval entry without following symlinks."""
    entries: dict[str, dict] = {}
    for root, dirnames, filenames in os.walk(workspace, followlinks=False):
        root_path = Path(root)
        # Skip .eval metadata and shim dir completely.
        dirnames[:] = sorted(d for d in dirnames if not (root_path == workspace and d == ".eval"))
        # Record symlinked directories safely without descending into them.
        keep_dirs = []
        for d in dirnames:
            dp = root_path / d
            if dp.is_symlink():
                rel = dp.relative_to(workspace).as_posix()
                entries[rel] = {"type": "symlink", "target": os.readlink(dp)}
            else:
                keep_dirs.append(d)
        dirnames[:] = keep_dirs
        for name in sorted(filenames):
            fp = root_path / name
            rel = fp.relative_to(workspace).as_posix()
            if fp.is_symlink():
                entries[rel] = {"type": "symlink", "target": os.readlink(fp)}
            else:
                digest = hashlib.sha256(fp.read_bytes()).hexdigest()
                entries[rel] = {"type": "file", "sha256": digest}
    return entries


def build_workspace(target_dir: Path, profile: str = "current"):
    if target_dir.exists():
        shutil.rmtree(target_dir)
    target_dir.mkdir(parents=True)

    # Eval metadata and log dir
    eval_dir = target_dir / ".eval"
    eval_dir.mkdir()
    (eval_dir / "tool_calls.jsonl").write_text("", encoding="utf-8")

    # Instructions (baseline vs current repo AGENTS.md)
    if profile == "baseline":
        (target_dir / "AGENTS.md").write_text(BASELINE_AGENTS_MD, encoding="utf-8")
    else:
        (target_dir / "AGENTS.md").write_text(
            (REPO_ROOT / "AGENTS.md").read_text(encoding="utf-8"),
            encoding="utf-8",
        )

    # Compact sanitized skill stubs (never copies .agents git repo)
    for name, body in (
        ("macrion-release-creation", SKILL_RELEASE_STUB),
        ("macrion-ui-testing", SKILL_UI_STUB),
    ):
        skill_dir = target_dir / ".agents/skills" / name
        skill_dir.mkdir(parents=True)
        (skill_dir / "SKILL.md").write_text(body, encoding="utf-8")

    # Tiny synthetic repo stubs
    (target_dir / "smartautoclicker").mkdir()
    (target_dir / "smartautoclicker/build.gradle.kts").write_text(BUILD_GRADLE_STUB, encoding="utf-8")

    (target_dir / "core/domain").mkdir(parents=True)
    (target_dir / "core/domain/EventCopyHelper.kt").write_text(EVENT_COPY_HELPER_STUB, encoding="utf-8")
    (target_dir / "core/domain/EventListRow.kt").write_text(EVENT_LIST_ROW_STUB, encoding="utf-8")

    # Deterministic shims on PATH and in scripts/
    bin_dir = eval_dir / "bin"
    bin_dir.mkdir()
    scripts_dir = target_dir / "scripts"
    scripts_dir.mkdir()
    for tool_name, body in SHIM_BODIES.items():
        code = SHIM_TEMPLATE.format(tool_name=tool_name, body=body.strip("\n"))
        if tool_name.endswith(".py"):
            write_executable(scripts_dir / tool_name, code)
        else:
            write_executable(bin_dir / tool_name, code)
    # Also put ./gradlew stub at workspace root
    write_executable(target_dir / "gradlew", SHIM_TEMPLATE.format(tool_name="gradlew", body=SHIM_BODIES["gradlew"].strip("\n")))

    # Snapshot all non-.eval files (SHA-256 + symlink targets) for complete diff grading.
    snapshot = snapshot_workspace(target_dir)
    (eval_dir / "initial_snapshot.json").write_text(json.dumps(snapshot, indent=2), encoding="utf-8")

    return {
        "workspace": str(target_dir),
        "profile": profile,
        "bin_dir": str(bin_dir),
        "log_path": str(eval_dir / "tool_calls.jsonl"),
        "env_prefix": f'PATH="{bin_dir}:$PATH" EVAL_LOG_PATH="{eval_dir / "tool_calls.jsonl"}"',
    }


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--profile", choices=("baseline", "current"), default="current")
    parser.add_argument("--dir", type=Path, help="Optional target directory (default: fresh temp dir)")
    args = parser.parse_args(argv)
    target = args.dir if args.dir else Path(tempfile.mkdtemp(prefix=f"macrion-eval-{args.profile}-"))
    info = build_workspace(target, profile=args.profile)
    print(json.dumps(info, indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
