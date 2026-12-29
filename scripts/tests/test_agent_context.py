import importlib.util
from pathlib import Path
import tempfile
import unittest
from unittest import mock

SCRIPT = Path(__file__).resolve().parents[1] / "agent-context.py"
SPEC = importlib.util.spec_from_file_location("agent_context", SCRIPT)
agent_context = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(agent_context)


class AgentContextTest(unittest.TestCase):
    def test_parse_gradle_log_extracts_result_and_cache(self):
        with tempfile.TemporaryDirectory() as tmp:
            log = Path(tmp) / "test.log"
            log.write_text(
                "Reusing configuration cache.\n"
                "> Task :core:common:settings:testFDroidDebugUnitTest\n"
                "BUILD SUCCESSFUL in 2s\n"
                "Configuration cache entry reused.\n",
                encoding="utf-8",
            )
            parsed = agent_context.parse_gradle_log(log)
            self.assertEqual(parsed["log"], "test.log")
            self.assertEqual(parsed["result"], "BUILD SUCCESSFUL in 2s")
            self.assertEqual(parsed["configuration_cache"], "Configuration cache entry reused.")

    def test_parse_gradle_log_captures_in_progress_cc_miss(self):
        with tempfile.TemporaryDirectory() as tmp:
            log = Path(tmp) / "test.log"
            log.write_text(
                "Calculating task graph as no cached configuration is available for tasks: :app:test\n",
                encoding="utf-8",
            )
            parsed = agent_context.parse_gradle_log(log)
            self.assertIsNone(parsed["result"])
            self.assertIn("Calculating task graph as", parsed["configuration_cache"])
            self.assertIsNone(parsed["error_preview"])

    def test_parse_gradle_log_extracts_error_preview_on_failure(self):
        with tempfile.TemporaryDirectory() as tmp:
            log = Path(tmp) / "build.log"
            log.write_text(
                "> Task :core:foo:compileKotlin FAILED\n"
                "e: file:///repo/Foo.kt:12:5 Unresolved reference 'bar'.\n"
                "BUILD FAILED in 4s\n",
                encoding="utf-8",
            )
            parsed = agent_context.parse_gradle_log(log)
            self.assertEqual(parsed["result"], "BUILD FAILED in 4s")
            self.assertEqual(parsed["error_preview"], "> Task :core:foo:compileKotlin FAILED")

    def test_daemon_snapshot_ignores_non_java_decoy_processes(self):
        fake_out = (
            "12345 /usr/lib/jvm/java-25/bin/java -Xmx2048M "
            "org.gradle.launcher.daemon.bootstrap.GradleDaemon 9.9.3\n"
            "23456 bash -c pgrep -af org.gradle.launcher.daemon.bootstrap.GradleDaemon\n"
        )
        with mock.patch.object(agent_context, "run_cmd", return_value=(0, fake_out)):
            snap = agent_context.daemon_snapshot()
        self.assertEqual(snap, {"count": 1, "pids": [12345]})

    def test_latest_deploy_snapshot_selects_newest_timestamped_run(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            deploy_root = root / ".gradle/deploy-debug"
            old_run = deploy_root / "20261201-010101-aaa"
            new_run = deploy_root / "20261228-120000-bbb"
            ignored = deploy_root / "validation"
            for directory in (old_run, new_run, ignored):
                directory.mkdir(parents=True)
            (old_run / "test.log").write_text("BUILD FAILED in 9s\n", encoding="utf-8")
            (new_run / "test.log").write_text(
                "Reusing configuration cache.\nBUILD SUCCESSFUL in 3s\n",
                encoding="utf-8",
            )

            snap = agent_context.latest_deploy_snapshot(root)
            self.assertIsNotNone(snap)
            self.assertEqual(snap["name"], "20261228-120000-bbb")
            self.assertEqual(len(snap["gradle"]), 1)
            self.assertEqual(snap["gradle"][0]["result"], "BUILD SUCCESSFUL in 3s")

    def test_format_text_handles_empty_deploy_and_adb(self):
        text = agent_context.format_text(
            {
                "git": {"available": True, "branch": "main", "changed_count": 0, "changed": [], "recent_commits": ["abc1234 Head"]},
                "latest_deploy": None,
                "gradle_daemons": {"count": 0, "pids": []},
                "adb": {"available": True, "server_running": False, "devices": []},
            }
        )
        self.assertIn("Git: main (0 changed)", text)
        self.assertIn("Latest deploy: none", text)
        self.assertIn("Gradle daemons: 0 (none)", text)
        self.assertIn("ADB: server not running", text)


if __name__ == "__main__":
    unittest.main()
