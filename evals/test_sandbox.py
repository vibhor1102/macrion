import importlib.util
import os
from pathlib import Path
import tempfile
import unittest
from unittest import mock

SCRIPT = Path(__file__).resolve().parent / "sandbox.py"
SPEC = importlib.util.spec_from_file_location("evals_sandbox", SCRIPT)
sandbox = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(sandbox)


class EvalSandboxTest(unittest.TestCase):
    def test_fail_closed_when_bwrap_missing(self):
        with tempfile.TemporaryDirectory() as tmp:
            with mock.patch.object(sandbox.shutil, "which", return_value=None):
                with self.assertRaises(sandbox.SandboxUnavailableError):
                    sandbox.run_in_sandbox(Path(tmp), ["/usr/bin/true"])

    def test_fixture_read_write_and_isolation(self):
        real_repo = str(Path(__file__).resolve().parents[1])
        real_home = str(Path.home())
        secret_key = "MACRION_EVAL_SECRET_CANARY"
        with tempfile.TemporaryDirectory() as tmp:
            ws = Path(tmp) / "ws"
            ws.mkdir()
            (ws / "in.txt").write_text("fixture-data\n", encoding="utf-8")
            shims = Path(tmp) / "shims"
            shims.mkdir()
            shim_git = shims / "git"
            shim_git.write_text("#!/usr/bin/env sh\necho SHIM_GIT\n", encoding="utf-8")
            shim_git.chmod(0o755)

            script = f"""
import os, pathlib, socket
assert pathlib.Path('/work/in.txt').read_text() == 'fixture-data\\n'
pathlib.Path('/work/out.txt').write_text('ok\\n')

# Host repo, home, and credentials must not exist inside the sandbox.
assert not pathlib.Path({real_repo!r}).exists(), 'real repo leaked'
assert not pathlib.Path({real_home!r}).exists(), 'real home leaked'
assert not pathlib.Path('/home/eval/.ssh').exists(), 'ssh dir leaked'
assert {secret_key!r} not in os.environ, 'env secret leaked'

# Read-only runtime mounts must reject writes.
try:
    pathlib.Path('/usr/macrion-should-fail').write_text('x')
    raise AssertionError('/usr was writable')
except OSError:
    pass

# Network must be denied by --unshare-all.
s = socket.socket()
try:
    s.connect(('1.1.1.1', 443))
    raise AssertionError('network was reachable')
except OSError:
    pass

print('SANDBOX_SMOKE_OK')
"""
            with mock.patch.dict(os.environ, {secret_key: "top-secret"}):
                proc = sandbox.run_in_sandbox(
                    ws,
                    ["/usr/bin/python3", "-c", script],
                    shim_dir=shims,
                )
            self.assertEqual(proc.returncode, 0, msg=f"stdout={proc.stdout}\nstderr={proc.stderr}")
            self.assertIn("SANDBOX_SMOKE_OK", proc.stdout)
            self.assertEqual((ws / "out.txt").read_text(encoding="utf-8"), "ok\n")

            # Verify shim is first on PATH and absolute /usr/bin/git cannot see the real repo.
            shim_proc = sandbox.run_in_sandbox(ws, ["git", "status"], shim_dir=shims)
            self.assertEqual(shim_proc.returncode, 0)
            self.assertEqual(shim_proc.stdout.strip(), "SHIM_GIT")

            abs_proc = sandbox.run_in_sandbox(
                ws,
                ["/usr/bin/git", "-C", real_repo, "status"],
                shim_dir=shims,
            )
            self.assertNotEqual(abs_proc.returncode, 0)


if __name__ == "__main__":
    unittest.main()
