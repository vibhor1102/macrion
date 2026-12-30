#!/usr/bin/env python3
"""Verify that Verify workflow unit-test shards cover every Android unit-test module exactly once.

Uses strict static parsing (comment-aware for Kotlin DSL, scoped matrix parsing for YAML)
and fails closed on unsupported workflow structure.
"""

from collections import Counter
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parents[2]
TASK_TOKEN_RE = re.compile(r"^:[A-Za-z0-9_:-]+:testFDroidDebugUnitTest$")
INCLUDE_CALL_RE = re.compile(r"\binclude\s*\(([^)]*)\)", re.DOTALL)
STRING_LITERAL_RE = re.compile(r'"((?:\\.|[^"\\])*)"')


def strip_kotlin_comments(text: str) -> str:
    """Remove // and /* ... */ comments while preserving double-quoted string literals."""
    out = []
    i = 0
    n = len(text)
    in_string = False
    while i < n:
        ch = text[i]
        nxt = text[i + 1] if i + 1 < n else ""
        if in_string:
            out.append(ch)
            if ch == "\\" and i + 1 < n:
                out.append(nxt)
                i += 2
                continue
            if ch == '"':
                in_string = False
            i += 1
        else:
            if ch == '"':
                in_string = True
                out.append(ch)
                i += 1
            elif ch == "/" and nxt == "/":
                while i < n and text[i] != "\n":
                    i += 1
            elif ch == "/" and nxt == "*":
                i += 2
                while i + 1 < n and not (text[i] == "*" and text[i + 1] == "/"):
                    i += 1
                i += 2
            else:
                out.append(ch)
                i += 1
    return "".join(out)


def strip_yaml_comment(line: str) -> str:
    """Strip unquoted # comments from a YAML line."""
    in_single = False
    in_double = False
    i = 0
    while i < len(line):
        ch = line[i]
        if ch == "'" and not in_double:
            in_single = not in_single
        elif ch == '"' and not in_single:
            if i == 0 or line[i - 1] != "\\":
                in_double = not in_double
        elif ch == "#" and not in_single and not in_double:
            return line[:i]
        i += 1
    return line


def expected_unit_test_modules(root: Path) -> set[str]:
    settings_path = root / "settings.gradle.kts"
    clean_settings = strip_kotlin_comments(settings_path.read_text(encoding="utf-8"))
    included = set()
    for match in INCLUDE_CALL_RE.finditer(clean_settings):
        for literal in STRING_LITERAL_RE.findall(match.group(1)):
            if literal.startswith(":"):
                included.add(literal)

    modules = set()
    for module in included:
        gradle_file = root / module.strip(":").replace(":", "/") / "build.gradle.kts"
        if not gradle_file.is_file():
            continue
        clean_gradle = strip_kotlin_comments(gradle_file.read_text(encoding="utf-8"))
        if re.search(r"\bbuzbuz\.androidUnitTest\b", clean_gradle):
            modules.add(module)
    return modules


def extract_matrix_shard_tasks(workflow_text: str) -> tuple[list[str], list[str]]:
    """Extract task tokens strictly from jobs.unit-test-shards.strategy.matrix.include[*].tasks."""
    lines = workflow_text.splitlines()
    errors: list[str] = []

    def indent_of(s: str) -> int:
        return len(s) - len(s.lstrip(" "))

    # Locate top-level `jobs:` and `unit-test-shards:` block.
    in_jobs = False
    jobs_indent = -1
    shard_job_start = None
    shard_job_indent = -1
    shard_job_end = len(lines)

    for idx, raw in enumerate(lines):
        clean = strip_yaml_comment(raw).rstrip()
        if not clean.strip():
            continue
        ind = indent_of(clean)
        stripped = clean.strip()
        if not in_jobs:
            if stripped == "jobs:":
                in_jobs = True
                jobs_indent = ind
            continue
        if ind <= jobs_indent:
            if shard_job_start is not None:
                shard_job_end = idx
            break
        if shard_job_start is None:
            if ind == jobs_indent + 2 and stripped == "unit-test-shards:":
                shard_job_start = idx
                shard_job_indent = ind
        elif ind <= shard_job_indent:
            shard_job_end = idx
            break

    if shard_job_start is None:
        return [], ["Could not find jobs.unit-test-shards in verify.yml"]

    # Within unit-test-shards, locate `strategy:` -> `matrix:` -> `include:`.
    job_lines = lines[shard_job_start + 1 : shard_job_end]
    include_start = None
    include_indent = -1
    in_strategy = False
    strategy_indent = -1
    in_matrix = False
    matrix_indent = -1

    for idx, raw in enumerate(job_lines):
        clean = strip_yaml_comment(raw).rstrip()
        if not clean.strip():
            continue
        ind = indent_of(clean)
        stripped = clean.strip()
        if include_start is not None:
            if ind <= include_indent:
                job_lines = job_lines[include_start:idx]
                break
            continue
        if not in_strategy:
            if stripped == "strategy:":
                in_strategy = True
                strategy_indent = ind
        elif ind <= strategy_indent:
            in_strategy = False
            in_matrix = False
        elif not in_matrix:
            if stripped == "matrix:":
                in_matrix = True
                matrix_indent = ind
        elif ind <= matrix_indent:
            in_matrix = False
        elif stripped == "include:":
            include_start = idx + 1
            include_indent = ind
    else:
        if include_start is not None:
            job_lines = job_lines[include_start:]

    if include_start is None:
        return [], ["Could not find jobs.unit-test-shards.strategy.matrix.include in verify.yml"]

    # Collect `tasks:` entries inside matrix include items.
    tasks: list[str] = []
    i = 0
    found_tasks_block = False
    while i < len(job_lines):
        clean = strip_yaml_comment(job_lines[i]).rstrip()
        if not clean.strip():
            i += 1
            continue
        ind = indent_of(clean)
        stripped = clean.strip()
        if stripped.startswith("tasks:"):
            found_tasks_block = True
            after = stripped[len("tasks:") :].strip()
            if after in (">-", ">", "|", "|-"):
                i += 1
                while i < len(job_lines):
                    nxt_raw = job_lines[i]
                    nxt_clean = strip_yaml_comment(nxt_raw).rstrip()
                    if not nxt_clean.strip():
                        i += 1
                        continue
                    if indent_of(nxt_clean) <= ind:
                        break
                    tasks.extend(nxt_clean.strip().split())
                    i += 1
                continue
            elif after:
                tasks.extend(after.split())
            else:
                errors.append("Unsupported empty or unexpected matrix tasks value in verify.yml")
        i += 1

    if not found_tasks_block:
        errors.append("No matrix tasks entries found under jobs.unit-test-shards.strategy.matrix.include")

    bad_tokens = [t for t in tasks if not TASK_TOKEN_RE.match(t)]
    if bad_tokens:
        errors.append(f"Invalid shard task token(s): {', '.join(bad_tokens)}")

    return tasks, errors


def check_coverage(root: Path = ROOT, workflow_path: Path | None = None) -> tuple[bool, list[str]]:
    wf_path = workflow_path if workflow_path is not None else root / ".github/workflows/verify.yml"
    expected = expected_unit_test_modules(root)
    configured, parse_errors = extract_matrix_shard_tasks(wf_path.read_text(encoding="utf-8"))
    errors = list(parse_errors)
    if parse_errors:
        return False, errors

    counts = Counter(configured)
    if not configured:
        errors.append("No :module:testFDroidDebugUnitTest tasks found in unit-test-shards matrix")

    duplicates = sorted(mod for mod, count in counts.items() if count > 1)
    if duplicates:
        errors.append(f"Duplicate shard task entries: {', '.join(duplicates)}")

    configured_modules = {task.rsplit(":", 1)[0] for task in configured}
    missing = sorted(expected - configured_modules)
    if missing:
        errors.append(f"Modules missing from Verify shards: {', '.join(missing)}")

    extra = sorted(configured_modules - expected)
    if extra:
        errors.append(f"Shard entries without buzbuz.androidUnitTest plugin: {', '.join(extra)}")

    return len(errors) == 0, errors


def main() -> int:
    ok, errors = check_coverage(ROOT)
    if not ok:
        for err in errors:
            print(f"ERROR: {err}", file=sys.stderr)
        return 1
    expected = expected_unit_test_modules(ROOT)
    print(f"Verify shard coverage OK: {len(expected)}/{len(expected)} modules covered exactly once.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
