#!/usr/bin/env python3
"""Fail-closed bubblewrap runner for isolated synthetic eval fixture subprocesses.

NOTE: This confines *fixture subprocesses only*. It does NOT confine an outer
T3 Code / Antigravity agent harness whose tool calls execute on the host.
"""

from pathlib import Path
import shutil
import subprocess
import tempfile


class SandboxUnavailableError(RuntimeError):
    """Raised when bubblewrap is missing or cannot start an isolated sandbox."""


def build_bwrap_command(
    workspace: Path,
    eval_home: Path,
    command: list[str],
    shim_dir: Path | None = None,
) -> list[str]:
    bwrap = shutil.which("bwrap")
    if not bwrap:
        raise SandboxUnavailableError("bubblewrap (bwrap) is not installed on PATH")
    if not command:
        raise ValueError("command must be non-empty")

    ws = workspace.resolve()
    home = eval_home.resolve()
    if not ws.is_dir():
        raise ValueError(f"workspace does not exist: {ws}")
    if not home.is_dir():
        raise ValueError(f"eval_home does not exist: {home}")

    cmd = [
        bwrap,
        "--unshare-all",
        "--die-with-parent",
        "--new-session",
        "--ro-bind", "/usr", "/usr",
        "--symlink", "usr/bin", "/bin",
        "--symlink", "usr/lib", "/lib",
        "--symlink", "usr/lib64", "/lib64",
        "--proc", "/proc",
        "--dev", "/dev",
        "--tmpfs", "/tmp",
        "--bind", str(ws), "/work",
        "--bind", str(home), "/home/eval",
        "--chdir", "/work",
        "--clearenv",
        "--setenv", "HOME", "/home/eval",
        "--setenv", "TMPDIR", "/tmp",
        "--setenv", "PYTHONDONTWRITEBYTECODE", "1",
    ]
    path_env = "/usr/bin:/bin"
    if shim_dir is not None:
        shims = shim_dir.resolve()
        if not shims.is_dir():
            raise ValueError(f"shim_dir does not exist: {shims}")
        cmd.extend(["--ro-bind", str(shims), "/shims"])
        path_env = f"/shims:{path_env}"
    cmd.extend(["--setenv", "PATH", path_env])
    cmd.extend(["--", *command])
    return cmd


def run_in_sandbox(
    workspace: Path,
    command: list[str],
    *,
    shim_dir: Path | None = None,
    timeout: int = 30,
    eval_home: Path | None = None,
) -> subprocess.CompletedProcess[str]:
    """Run [command] inside a minimal, fail-closed bubblewrap sandbox."""
    if eval_home is not None:
        bwrap_cmd = build_bwrap_command(workspace, eval_home, command, shim_dir=shim_dir)
        return subprocess.run(
            bwrap_cmd,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            timeout=timeout,
            check=False,
        )

    with tempfile.TemporaryDirectory(prefix="macrion-eval-home-") as tmp_home:
        bwrap_cmd = build_bwrap_command(workspace, Path(tmp_home), command, shim_dir=shim_dir)
        return subprocess.run(
            bwrap_cmd,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            timeout=timeout,
            check=False,
        )
