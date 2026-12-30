import importlib.util
from pathlib import Path
import subprocess
import unittest
from unittest import mock

SCRIPT = Path(__file__).resolve().parents[1] / "deploy-debug.py"
SPEC = importlib.util.spec_from_file_location("deploy_debug", SCRIPT)
deploy_debug = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(deploy_debug)


class DeployDebugHelpersTest(unittest.TestCase):
    def test_format_failure_digest_preserves_short_output(self):
        text = "> Task :app:compileKotlin FAILED\ne: foo.kt:1:1 error\n"
        self.assertEqual(deploy_debug.format_failure_digest(text, Path("/tmp/build.log")), text)

    def test_format_failure_digest_compacts_long_log_and_keeps_root_error(self):
        lines = [f"> Task :m{i}:compileKotlin UP-TO-DATE" for i in range(400)]
        lines[150] = "e: file:///repo/Foo.kt:42:1 Unresolved reference 'bar'."
        lines[151] = "> Task :core:foo:compileKotlin FAILED"
        lines.extend([
            "FAILURE: Build failed with an exception.",
            "* What went wrong:",
            "Execution failed for task ':core:foo:compileKotlin'.",
            "BUILD FAILED in 12s",
        ])
        text = "\n".join(lines) + "\n"
        digest = deploy_debug.format_failure_digest(text, Path("/tmp/build.log"))
        self.assertLess(len(digest.splitlines()), 110)
        self.assertIn("Unresolved reference 'bar'.", digest)
        self.assertIn("> Task :core:foo:compileKotlin FAILED", digest)
        self.assertIn("Execution failed for task ':core:foo:compileKotlin'.", digest)
        self.assertIn("/tmp/build.log", digest)

    def test_running_gradle_daemon_pids_ignores_non_java_decoys(self):
        fake = subprocess.CompletedProcess(
            ["pgrep"],
            0,
            "1234 /usr/lib/jvm/java-25/bin/java -Xmx2G org.gradle.launcher.daemon.bootstrap.GradleDaemon 9.9.3\n"
            "5678 bash -c pgrep -af org.gradle.launcher.daemon.bootstrap.GradleDaemon\n",
        )
        with mock.patch.object(deploy_debug, "capture", return_value=fake):
            self.assertEqual(deploy_debug.running_gradle_daemon_pids(), [1234])

    def test_running_gradle_daemon_pids_returns_empty_when_pgrep_misses(self):
        fake = subprocess.CompletedProcess(["pgrep"], 1, "")
        with mock.patch.object(deploy_debug, "capture", return_value=fake):
            self.assertEqual(deploy_debug.running_gradle_daemon_pids(), [])


if __name__ == "__main__":
    unittest.main()
