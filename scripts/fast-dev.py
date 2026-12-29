#!/usr/bin/env python3
"""Macrion fast-dev CLI: affected-module test runner, blast-radius planner, and cache doctor.

Standard library only. Opt-in experimental workflow helper that complements
scripts/deploy-debug.py without modifying release/full-build correctness.
"""

import argparse
from collections import deque
import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parents[1]
DETECTION_CXX_DEBUG = ROOT / "core/smart/detection/.cxx/Debug"
DETECTION_CXX_INTERMEDIATES = ROOT / "core/smart/detection/build/intermediates/cxx/Debug"
HOST_NATIVE_BUILD = ROOT / ".gradle/host-native-tests"
DEFAULT_OPENCV = Path.home() / ".local/opt/opencv-4.13.0"
DEFAULT_NCNN = Path.home() / ".local/opt/ncnn-20260113"
FILTER_DIR = ROOT / ".gradle/deploy-debug-filters"

PROJECT_DEP_RE = re.compile(r'project\("(:[^"]+)"\)')
INCLUDE_RE = re.compile(r'include\("(:[^"]+)"\)')


def format_size(num_bytes: int) -> str:
    value = float(num_bytes)
    for unit in ("B", "KB", "MB", "GB"):
        if value < 1024 or unit == "GB":
            return f"{value:.1f}{unit}"
        value /= 1024
    return f"{num_bytes}B"


def dir_size_bytes(path: Path) -> int:
    if not path.exists():
        return 0
    total = 0
    try:
        for entry in path.rglob("*"):
            try:
                if entry.is_file() and not entry.is_symlink():
                    total += entry.stat().st_size
            except OSError:
                pass
    except OSError:
        pass
    return total


def load_module_graph():
    """Return (modules, deps, rdeps, has_unit_tests, has_hilt)."""
    settings = (ROOT / "settings.gradle.kts").read_text(encoding="utf-8")
    modules = INCLUDE_RE.findall(settings)
    deps = {m: set() for m in modules}
    rdeps = {m: set() for m in modules}
    has_unit_tests = {}
    has_hilt = {}

    for mod in modules:
        mod_dir = ROOT / Path(*mod.lstrip(":").split(":"))
        build_file = mod_dir / "build.gradle.kts"
        if build_file.is_file():
            text = build_file.read_text(encoding="utf-8")
            for dep in PROJECT_DEP_RE.findall(text):
                if dep in deps and dep != mod:
                    deps[mod].add(dep)
                    rdeps[dep].add(mod)
            has_hilt[mod] = "buzbuz.hilt" in text or "hilt" in text.lower()
        else:
            has_hilt[mod] = False
        test_dir = mod_dir / "src/test"
        has_unit_tests[mod] = test_dir.is_dir() and any(test_dir.rglob("*.kt"))
    return modules, deps, rdeps, has_unit_tests, has_hilt


def changed_files(base: str | None) -> list[str]:
    files = set()
    cmds = [
        ["git", "diff", "--name-only", base] if base else ["git", "diff", "--name-only"],
        ["git", "diff", "--cached", "--name-only"],
        ["git", "ls-files", "--others", "--exclude-standard"],
    ]
    for cmd in cmds:
        out = subprocess.check_output(cmd, cwd=ROOT, text=True)
        for line in out.splitlines():
            line = line.strip()
            if line:
                files.add(line)
    return sorted(files)


def map_file_to_module(rel_path: str, modules: list[str]) -> str | None:
    best = None
    for mod in modules:
        prefix = "/".join(mod.lstrip(":").split(":")) + "/"
        if rel_path.startswith(prefix):
            if best is None or len(prefix) > len("/".join(best.lstrip(":").split(":")) + "/"):
                best = mod
    return best


def compute_plan(files: list[str], modules: list[str], rdeps: dict, has_unit_tests: dict, include_dependents: bool):
    direct_modules = set()
    unmapped = []
    native_cpp_changed = False
    android_only_warnings = []

    for f in files:
        if f.startswith("core/smart/detection/src/main/cpp/") or f.startswith("core/smart/detection/src/test/cpp/") or f.startswith("core/smart/detection/host-tests/"):
            native_cpp_changed = True
            if "/jni/" in f or f.endswith("smartautoclicker.cpp") or f.endswith("detector.cpp"):
                android_only_warnings.append(f"JNI/Android native file changed ({f}): run Android instrumentation/build verification before merging.")
        if f.endswith("AndroidManifest.xml") or "/res/" in f:
            android_only_warnings.append(f"Resource/Manifest changed ({f}): verify affected Android UI/lint before merging.")
        if f.endswith("build.gradle.kts") or f.endswith("libs.versions.toml") or f.startswith("build-logic/"):
            android_only_warnings.append(f"Build config changed ({f}): consider broader regression sweep.")

        mod = map_file_to_module(f, modules)
        if mod:
            direct_modules.add(mod)
        else:
            unmapped.append(f)

    affected = set(direct_modules)
    if include_dependents:
        queue = deque(direct_modules)
        while queue:
            cur = queue.popleft()
            for nxt in rdeps.get(cur, ()):
                if nxt not in affected:
                    affected.add(nxt)
                    queue.append(nxt)

    # Deduplicate warnings while preserving order.
    seen = set()
    warnings = []
    for w in android_only_warnings:
        if w not in seen:
            seen.add(w)
            warnings.append(w)

    test_tasks = sorted(f"{m}:testFDroidDebugUnitTest" for m in affected if has_unit_tests.get(m))
    return {
        "files": files,
        "direct_modules": sorted(direct_modules),
        "affected_modules": sorted(affected),
        "test_tasks": test_tasks,
        "native_cpp_changed": native_cpp_changed,
        "unmapped": unmapped,
        "warnings": warnings,
    }


def list_cxx_hashes():
    if not DETECTION_CXX_DEBUG.is_dir():
        return []
    entries = []
    for p in DETECTION_CXX_DEBUG.iterdir():
        if not p.is_dir():
            continue
        inter = DETECTION_CXX_INTERMEDIATES / p.name
        hash_key = p / "hash_key.txt"
        has_ccache = False
        agp = "unknown"
        if hash_key.is_file():
            text = hash_key.read_text(encoding="utf-8", errors="replace")
            has_ccache = "ccache" in text
            m = re.search(r"AGP:\s*([0-9.]+)", text)
            if m:
                agp = m.group(1)
        entries.append({
            "name": p.name,
            "path": p,
            "inter_path": inter if inter.exists() else None,
            "mtime": p.stat().st_mtime,
            "size": dir_size_bytes(p) + (dir_size_bytes(inter) if inter.exists() else 0),
            "ccache": has_ccache,
            "agp": agp,
        })
    entries.sort(key=lambda e: e["mtime"], reverse=True)
    return entries


def cmd_doctor(_args) -> int:
    print("=== Macrion Fast-Dev Doctor ===")
    # Disk & RAM
    usage = shutil.disk_usage(ROOT)
    print(f"Disk ({ROOT.anchor}): {format_size(usage.free)} free / {format_size(usage.total)} total")
    try:
        meminfo = Path("/proc/meminfo").read_text()
        avail = re.search(r"MemAvailable:\s+(\d+)\s+kB", meminfo)
        if avail:
            print(f"RAM available: {format_size(int(avail.group(1)) * 1024)}")
    except OSError:
        pass

    # Host native libs
    ocv_ok = (DEFAULT_OPENCV / "include/opencv4/opencv2/core.hpp").is_file()
    ncnn_ok = (DEFAULT_NCNN / "lib/libncnn.so").is_file()
    print(f"Host OpenCV ({DEFAULT_OPENCV.name}): {'OK' if ocv_ok else 'MISSING'}")
    print(f"Host ncnn ({DEFAULT_NCNN.name}): {'OK' if ncnn_ok else 'MISSING'}")
    print(f"Host native build dir: {format_size(dir_size_bytes(HOST_NATIVE_BUILD))} ({HOST_NATIVE_BUILD})")

    # ccache
    if shutil.which("ccache"):
        out = subprocess.check_output(["ccache", "-s"], text=True, errors="replace")
        for line in out.splitlines():
            if any(k in line for k in ("Hits:", "Cache size", "Cacheable calls:")):
                print(f"ccache: {line.strip()}")
    else:
        print("ccache: NOT INSTALLED")

    # .cxx/Debug hash dirs
    hashes = list_cxx_hashes()
    total_cxx = sum(h["size"] for h in hashes)
    print(f"\n.cxx/Debug hash dirs: {len(hashes)} ({format_size(total_cxx)} including intermediates)")
    for i, h in enumerate(hashes):
        tag = "ACTIVE (newest)" if i == 0 else "stale"
        date = time.strftime("%Y-%m-%d %H:%M", time.localtime(h["mtime"]))
        print(f"  {h['name']}  {format_size(h['size']):>7}  AGP {h['agp']:<6}  ccache={'yes' if h['ccache'] else 'no ':<3}  {date}  [{tag}]")
    if len(hashes) > 1:
        reclaim = sum(h["size"] for h in hashes[1:])
        print(f"  Reclaimable with `python3 scripts/fast-dev.py prune-cxx --apply`: {format_size(reclaim)}")

    # Top .gradle / build dirs
    print("\nBuild cache footprint:")
    for rel in (".gradle/configuration-cache", ".gradle/deploy-debug", "build/reports"):
        p = ROOT / rel
        if p.exists():
            print(f"  {rel:<32} {format_size(dir_size_bytes(p))}")
    return 0


def cmd_prune_cxx(args) -> int:
    hashes = list_cxx_hashes()
    if len(hashes) <= args.keep:
        print(f"Nothing to prune ({len(hashes)} dir(s), keeping {args.keep}).")
        return 0
    to_remove = hashes[args.keep:]
    total = sum(h["size"] for h in to_remove)
    mode = "REMOVING" if args.apply else "DRY-RUN (pass --apply to delete)"
    print(f"{mode}: {len(to_remove)} stale .cxx/Debug hash dir(s), {format_size(total)}")
    for h in to_remove:
        print(f"  {h['name']}  {format_size(h['size']):>7}  AGP {h['agp']}  ccache={'yes' if h['ccache'] else 'no'}")
        if args.apply:
            shutil.rmtree(h["path"], ignore_errors=True)
            if h["inter_path"] is not None:
                shutil.rmtree(h["inter_path"], ignore_errors=True)
    return 0


def cmd_plan(args) -> int:
    modules, _deps, rdeps, has_unit_tests, _has_hilt = load_module_graph()
    files = changed_files(args.base) if not args.module else []
    if args.module:
        plan = {
            "files": [],
            "direct_modules": args.module,
            "affected_modules": sorted(set(args.module)),
            "test_tasks": [],
            "native_cpp_changed": ":core:smart:detection" in args.module,
            "unmapped": [],
            "warnings": [],
        }
        affected = set(args.module)
        if args.include_dependents:
            queue = deque(args.module)
            while queue:
                cur = queue.popleft()
                for nxt in rdeps.get(cur, ()):
                    if nxt not in affected:
                        affected.add(nxt)
                        queue.append(nxt)
        plan["affected_modules"] = sorted(affected)
        plan["test_tasks"] = sorted(f"{m}:testFDroidDebugUnitTest" for m in affected if has_unit_tests.get(m))
    else:
        plan = compute_plan(files, modules, rdeps, has_unit_tests, args.include_dependents)

    print(f"Direct modules ({len(plan['direct_modules'])}): {', '.join(plan['direct_modules']) or 'none'}")
    print(f"Affected modules ({len(plan['affected_modules'])}): {', '.join(plan['affected_modules']) or 'none'}")
    print(f"Host native C++ tests: {'YES' if plan['native_cpp_changed'] else 'no'}")
    print(f"Gradle unit-test tasks ({len(plan['test_tasks'])}):")
    for t in plan["test_tasks"]:
        print(f"  {t}")
    for w in plan["warnings"]:
        print(f"WARNING: {w}")
    return 0


def run_gradle_tasks(tasks: list[str], workers: int, filter_task: str | None = None, filter_pattern: str | None = None) -> float:
    java_home = os.environ.get("JAVA_HOME")
    if not java_home:
        java_path = shutil.which("java")
        if not java_path:
            raise RuntimeError("java not found")
        java_home = str(Path(java_path).resolve().parent.parent)

    cmd = [
        str(ROOT / "gradlew"),
        "--daemon",
        "--console=plain",
        f"-Dorg.gradle.java.home={Path(java_home).resolve()}",
        f"--max-workers={workers}",
        "--parallel",
        "--build-cache",
        "--configuration-cache",
        "-PmacrionDebugAbi=arm64-v8a",
        "-PmacrionDebugMode=debug",
    ]
    filter_file = None
    try:
        if filter_task and filter_pattern:
            FILTER_DIR.mkdir(parents=True, exist_ok=True)
            task_hash = hashlib.sha256(filter_task.encode("utf-8")).hexdigest()
            filter_file = FILTER_DIR / f"{task_hash}.filters"
            filter_file.write_text(filter_pattern + "\n", encoding="utf-8")
            cmd.extend(["--init-script", str(ROOT / "scripts/debug-tests.init.gradle")])
        cmd.extend(tasks)
        t0 = time.monotonic()
        subprocess.check_call(cmd, cwd=ROOT)
        return time.monotonic() - t0
    finally:
        if filter_file is not None:
            filter_file.unlink(missing_ok=True)


def cmd_test(args) -> int:
    start = time.monotonic()
    if args.task and args.filter:
        elapsed = run_gradle_tasks([args.task], args.workers, args.task, args.filter)
        print(f"Done in {elapsed:.2f}s (no redundant --status JVM spawn).")
        return 0

    modules, _deps, rdeps, has_unit_tests, _has_hilt = load_module_graph()
    files = changed_files(args.base)
    plan = compute_plan(files, modules, rdeps, has_unit_tests, args.include_dependents)

    if not plan["native_cpp_changed"] and not plan["test_tasks"]:
        print("No affected unit-test tasks or native C++ changes detected.")
        return 0

    if plan["native_cpp_changed"]:
        print("Running host-native C++ detection & OCR tests…", flush=True)
        subprocess.check_call([sys.executable, str(ROOT / "scripts/native-test.py")], cwd=ROOT)

    if plan["test_tasks"] and not args.native_only:
        print(f"Running {len(plan['test_tasks'])} affected unit-test task(s)…", flush=True)
        run_gradle_tasks(plan["test_tasks"], args.workers)

    for w in plan["warnings"]:
        print(f"WARNING: {w}")
    print(f"fast-dev test completed in {time.monotonic() - start:.2f}s.")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)

    sub.add_parser("doctor", help="Inspect disk, RAM, ccache, host OpenCV/ncnn, and .cxx hash churn")

    p_prune = sub.add_parser("prune-cxx", help="List or remove stale .cxx/Debug hash dirs (dry-run by default)")
    p_prune.add_argument("--keep", type=int, default=1, help="Number of newest hash dirs to keep")
    p_prune.add_argument("--apply", action="store_true", help="Actually delete stale hash dirs")

    p_plan = sub.add_parser("plan", help="Show affected modules & tests for current diff or --module")
    p_plan.add_argument("--base", help="Git ref to diff against (default: working tree)")
    p_plan.add_argument("--module", action="append", help="Explicit Gradle module (repeatable)")
    p_plan.add_argument("--include-dependents", action="store_true", default=True,
                        help="Include transitive reverse-dependent test modules (default: on)")
    p_plan.add_argument("--direct-only", dest="include_dependents", action="store_false",
                        help="Only test directly modified modules (faster, warns on risk)")

    p_test = sub.add_parser("test", help="Run affected native + Gradle unit tests (skips --status JVM spawn)")
    p_test.add_argument("--base", help="Git ref to diff against")
    p_test.add_argument("--task", help="Explicit Gradle unit-test task")
    p_test.add_argument("--filter", help="Explicit class/method filter for --task")
    p_test.add_argument("--workers", type=int, default=6)
    p_test.add_argument("--native-only", action="store_true")
    p_test.add_argument("--include-dependents", action="store_true", default=True)
    p_test.add_argument("--direct-only", dest="include_dependents", action="store_false")

    args = parser.parse_args()
    if args.command == "doctor":
        return cmd_doctor(args)
    if args.command == "prune-cxx":
        return cmd_prune_cxx(args)
    if args.command == "plan":
        return cmd_plan(args)
    if args.command == "test":
        return cmd_test(args)
    return 1


if __name__ == "__main__":
    sys.exit(main())
