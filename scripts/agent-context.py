#!/usr/bin/env python3
"""Read-only Macrion snapshot for agents: Git, latest deploy log, ADB, daemons.

Replaces several repeated shell/JVM/ADB calls with one fast standard-library check.
Never starts a Gradle JVM, adb server, or emulator.
"""

import argparse
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
GRADLE_RESULT_RE = re.compile(r"BUILD (?:SUCCESSFUL|FAILED) in [^\n]+")
CC_RE = re.compile(
    r"(Reusing configuration cache\."
    r"|Configuration cache entry (?:stored|reused|discarded)[^.\n]*\."
    r"|Calculating task graph as [^\n]+)"
)
RUN_DIR_RE = re.compile(r"^\d{8}-\d{6}-")
ERROR_PREVIEW_RE = re.compile(
    r"^(e: .+|Execution failed for task .+|No tests found.+|> Task .+ FAILED)$",
    re.MULTILINE,
)


def run_cmd(command, cwd=None, timeout=5):
    try:
        proc = subprocess.run(
            command,
            cwd=cwd,
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            text=True,
            timeout=timeout,
            check=False,
        )
        return proc.returncode, proc.stdout
    except (OSError, subprocess.TimeoutExpired):
        return 1, ""


def git_snapshot(root):
    code, status_out = run_cmd(["git", "status", "-sb"], cwd=root)
    if code != 0:
        return {"available": False}
    lines = [line for line in status_out.splitlines() if line.strip()]
    branch = lines[0][3:].strip() if lines and lines[0].startswith("## ") else "unknown"
    changed = lines[1:] if lines and lines[0].startswith("## ") else lines
    _, log_out = run_cmd(["git", "log", "-n", "5", "--oneline"], cwd=root)
    return {
        "available": True,
        "branch": branch,
        "changed_count": len(changed),
        "changed": changed[:20],
        "recent_commits": [line for line in log_out.splitlines() if line.strip()],
    }


def parse_gradle_log(path):
    text = path.read_text(encoding="utf-8", errors="replace")
    result_match = GRADLE_RESULT_RE.findall(text)
    cc_matches = CC_RE.findall(text)
    result = result_match[-1] if result_match else None
    error_preview = None
    if result and result.startswith("BUILD FAILED"):
        err_match = ERROR_PREVIEW_RE.search(text)
        if err_match:
            error_preview = err_match.group(1).strip()
    return {
        "log": path.name,
        "result": result,
        "configuration_cache": cc_matches[-1] if cc_matches else None,
        "error_preview": error_preview,
    }


def latest_deploy_snapshot(root):
    log_root = root / ".gradle/deploy-debug"
    if not log_root.is_dir():
        return None
    runs = sorted(
        (entry for entry in log_root.iterdir() if entry.is_dir() and RUN_DIR_RE.match(entry.name)),
        key=lambda entry: entry.name,
    )
    if not runs:
        return None
    latest = runs[-1]
    summaries = []
    for name in ("build.log", "test.log", "build-android-test.log"):
        candidate = latest / name
        if candidate.is_file():
            summaries.append(parse_gradle_log(candidate))
    return {
        "run_dir": str(latest),
        "name": latest.name,
        "logs": sorted(p.name for p in latest.iterdir() if p.is_file()),
        "gradle": summaries,
    }


def daemon_snapshot():
    # Avoid spawning `./gradlew --status` (slow JVM startup) for routine checks.
    daemon_class = "org.gradle.launcher.daemon.bootstrap.GradleDaemon"
    code, out = run_cmd(["pgrep", "-af", daemon_class])
    if code != 0:
        return {"count": 0, "pids": []}
    pids = []
    for line in out.splitlines():
        parts = line.split(None, 2)
        if len(parts) < 3 or not parts[0].isdigit():
            continue
        exe_name = Path(parts[1]).name
        if exe_name == "java" and daemon_class in parts[2]:
            pids.append(int(parts[0]))
    return {"count": len(pids), "pids": pids}


def adb_snapshot():
    adb = shutil.which("adb")
    if not adb:
        return {"available": False, "devices": []}
    # Do not start adb server implicitly; only query if one is already running.
    code, _ = run_cmd(["pgrep", "-x", "adb"])
    if code != 0:
        return {"available": True, "server_running": False, "devices": []}
    code, out = run_cmd([adb, "devices"])
    if code != 0:
        return {"available": True, "server_running": True, "devices": []}
    devices = []
    for line in out.splitlines()[1:]:
        parts = line.split()
        if len(parts) >= 2:
            devices.append({"serial": parts[0], "state": parts[1]})
    return {"available": True, "server_running": True, "devices": devices}


def collect(root=ROOT):
    return {
        "root": str(root),
        "git": git_snapshot(root),
        "latest_deploy": latest_deploy_snapshot(root),
        "gradle_daemons": daemon_snapshot(),
        "adb": adb_snapshot(),
    }


def format_text(data):
    lines = []
    git = data["git"]
    if git.get("available"):
        lines.append(f"Git: {git['branch']} ({git['changed_count']} changed)")
        for entry in git["changed"][:8]:
            lines.append(f"  {entry}")
        if git["recent_commits"]:
            lines.append(f"  HEAD: {git['recent_commits'][0]}")
    else:
        lines.append("Git: unavailable")

    deploy = data["latest_deploy"]
    if deploy:
        lines.append(f"Latest deploy: {deploy['name']} ({deploy['run_dir']})")
        for item in deploy["gradle"]:
            cc = f" | {item['configuration_cache']}" if item["configuration_cache"] else ""
            res = item["result"] or "no BUILD summary"
            lines.append(f"  {item['log']}: {res}{cc}")
            if item.get("error_preview"):
                lines.append(f"    error: {item['error_preview']}")
    else:
        lines.append("Latest deploy: none")

    daemons = data["gradle_daemons"]
    pids = ", ".join(str(p) for p in daemons["pids"]) if daemons["pids"] else "none"
    lines.append(f"Gradle daemons: {daemons['count']} ({pids})")

    adb = data["adb"]
    if not adb["available"]:
        lines.append("ADB: not on PATH")
    elif not adb.get("server_running"):
        lines.append("ADB: server not running")
    elif adb["devices"]:
        devs = ", ".join(f"{d['serial']}={d['state']}" for d in adb["devices"])
        lines.append(f"ADB devices: {devs}")
    else:
        lines.append("ADB devices: none")
    return "\n".join(lines)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--json", action="store_true", help="Emit JSON output")
    args = parser.parse_args(argv)
    data = collect(ROOT)
    if args.json:
        print(json.dumps(data, indent=2))
    else:
        print(format_text(data))
    return 0


if __name__ == "__main__":
    sys.exit(main())
