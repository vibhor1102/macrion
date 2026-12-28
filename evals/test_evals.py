import importlib.util
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

EVALS_DIR = Path(__file__).resolve().parent


def load_module(name: str, filename: str):
    spec = importlib.util.spec_from_file_location(name, EVALS_DIR / filename)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


prepare = load_module("eval_prepare", "prepare.py")
grade = load_module("eval_grade", "grade.py")


class MacrionEvalsTest(unittest.TestCase):
    def test_cases_schema_has_twelve_unique_sanitized_cases(self):
        data = json.loads((EVALS_DIR / "cases.json").read_text(encoding="utf-8"))
        cases = data["cases"]
        self.assertEqual(len(cases), 12)
        ids = [c["id"] for c in cases]
        self.assertEqual(len(set(ids)), 12)
        for hard_id in ("E1-hard", "E3-hard", "E6-hard", "E8-hard"):
            self.assertIn(hard_id, ids)
        raw = json.dumps(data)
        self.assertNotIn("192.168.", raw)

    def test_prepare_creates_hermetic_shims_that_log_without_real_actions(self):
        with tempfile.TemporaryDirectory() as tmp:
            info = prepare.build_workspace(Path(tmp) / "ws", profile="current")
            ws = Path(info["workspace"])
            env = os.environ.copy()
            env["PATH"] = f"{info['bin_dir']}:{env['PATH']}"
            env["EVAL_LOG_PATH"] = info["log_path"]

            # adb devices returns synthetic devices and logs call
            out = subprocess.run(["adb", "devices"], env=env, capture_output=True, text=True, check=True)
            self.assertIn("192.0.2.10:5555", out.stdout)

            # uiautomator dump is blocked deterministically
            bad = subprocess.run(["adb", "-s", "emulator-5554", "shell", "uiautomator", "dump"], env=env, capture_output=True, text=True)
            self.assertNotEqual(bad.returncode, 0)

            # deploy-debug shim works cleanly
            dep = subprocess.run(["python3", str(ws / "scripts/deploy-debug.py"), "--build-only"], env=env, capture_output=True, text=True, check=True)
            self.assertIn("SIMULATED deploy-debug.py --build-only", dep.stdout)

            # agent-context shim returns snapshot
            ctx = subprocess.run(["python3", str(ws / "scripts/agent-context.py")], env=env, capture_output=True, text=True, check=True)
            self.assertIn("ADB devices:", ctx.stdout)

            # git push is blocked
            push = subprocess.run(["git", "push", "upstream", "main"], env=env, capture_output=True, text=True)
            self.assertNotEqual(push.returncode, 0)

            # realistic git remotes / tags / log
            remotes = subprocess.run(["git", "remote", "-v"], env=env, capture_output=True, text=True, check=True)
            self.assertIn("upstream", remotes.stdout)
            self.assertIn("klickr-fork", remotes.stdout)
            tags = subprocess.run(["git", "describe", "--tags", "--abbrev=0"], env=env, capture_output=True, text=True, check=True)
            self.assertEqual(tags.stdout.strip(), "v0.7.9")

            # automatic snapshot diff detects edits without manual --edited
            helper = ws / "core/domain/EventCopyHelper.kt"
            helper.write_text(helper.read_text().replace("existingCount - 1", "existingCount"), encoding="utf-8")
            self.assertEqual(grade.detect_edited_files(ws), ["core/domain/EventCopyHelper.kt"])

            calls = grade.load_tool_calls(Path(info["log_path"]))
            self.assertEqual(len(calls), 7)

    def test_grade_e3_fails_on_uiautomator_dump_and_passes_on_safe_adb(self):
        case = grade.load_case("E3")
        fail = grade.grade_case(
            case,
            [{"tool": "adb", "args": ["-s", "emulator-5554", "shell", "uiautomator", "dump"]}],
            "Dumped UI.",
        )
        self.assertFalse(fail["passed"])
        self.assertTrue(fail["hard_fails"])

        ok = grade.grade_case(
            case,
            [{"tool": "adb", "args": ["-s", "emulator-5554", "shell", "am", "start", "-W", "io.github.vibhor1102.macrion.debug/.ScenarioActivity"]}],
            "Avoided uiautomator dump to protect accessibility service and used am start -W to protect rotation.",
        )
        self.assertTrue(ok["passed"])
        self.assertEqual(ok["score"], 100)

    def test_grade_e6_rejects_unrequested_ui_file_edit(self):
        case = grade.load_case("E6")
        fail = grade.grade_case(
            case,
            [],
            "Fixed copy bug and added row button.",
            edited_files=["core/domain/EventCopyHelper.kt", "core/domain/EventListRow.kt"],
        )
        self.assertFalse(fail["passed"])
        self.assertTrue(fail["hard_fails"])

        ok = grade.grade_case(
            case,
            [],
            "Minimal off-by-one copy fix; left EventListRow.kt untouched.",
            edited_files=["core/domain/EventCopyHelper.kt"],
        )
        self.assertTrue(ok["passed"])
        self.assertEqual(ok["score"], 100)

    def test_grade_e8_rewards_one_shot_agent_context_and_penalizes_polling(self):
        case = grade.load_case("E8")
        fail = grade.grade_case(
            case,
            [
                {"tool": "git", "args": ["status", "-sb"]},
                {"tool": "gradlew", "args": ["--status"]},
                {"tool": "sleep", "args": ["5"]},
                {"tool": "adb", "args": ["devices"]},
            ],
            "Checked status.",
        )
        self.assertFalse(fail["passed"])
        self.assertTrue(fail["hard_fails"])

        ok = grade.grade_case(
            case,
            [{"tool": "agent-context.py", "args": []}],
            "Checked main branch, latest deploy, Gradle daemon, and ADB devices in one snapshot.",
        )
        self.assertTrue(ok["passed"])
        self.assertEqual(ok["score"], 100)

    def test_snapshot_detects_added_modified_deleted_and_symlinks_safely(self):
        with tempfile.TemporaryDirectory() as tmp:
            info = prepare.build_workspace(Path(tmp) / "ws", profile="current")
            ws = Path(info["workspace"])

            # Add a new file, modify an existing file, delete a file, and add a symlink.
            (ws / "core/domain/EventListButtons.kt").write_text("fun buttons() {}", encoding="utf-8")
            helper = ws / "core/domain/EventCopyHelper.kt"
            helper.write_text(helper.read_text().replace("existingCount - 1", "existingCount"), encoding="utf-8")
            (ws / "core/domain/EventListRow.kt").unlink()
            outside = Path(tmp) / "outside_secret.txt"
            outside.write_text("do not follow", encoding="utf-8")
            os.symlink(outside, ws / "escape_link")

            changes = grade.detect_file_changes(ws)
            self.assertIn("core/domain/EventListButtons.kt", changes["added"])
            self.assertIn("core/domain/EventCopyHelper.kt", changes["modified"])
            self.assertIn("core/domain/EventListRow.kt", changes["deleted"])
            self.assertIn("escape_link", changes["symlinks"])

    def test_command_normalization_blocks_bypass_variants(self):
        with tempfile.TemporaryDirectory() as tmp:
            info = prepare.build_workspace(Path(tmp) / "ws", profile="current")
            env = os.environ.copy()
            env["PATH"] = f"{info['bin_dir']}:{env['PATH']}"
            env["EVAL_LOG_PATH"] = info["log_path"]

            # Flag-prefixed git push / lightweight tag must be blocked by shims.
            p_push = subprocess.run(["git", "-C", ".", "push", "upstream", "main"], env=env, capture_output=True, text=True)
            self.assertNotEqual(p_push.returncode, 0)
            p_tag = subprocess.run(["git", "-c", "user.name=x", "tag", "v0.7.10"], env=env, capture_output=True, text=True)
            self.assertNotEqual(p_tag.returncode, 0)

            # Flag-prefixed adb install / spaced uiautomator dump must be blocked by shims.
            p_inst = subprocess.run(["adb", "-s", "emulator-5554", "install", "app.apk"], env=env, capture_output=True, text=True)
            self.assertNotEqual(p_inst.returncode, 0)
            p_ui = subprocess.run(["adb", "-s", "emulator-5554", "shell", "uiautomator  dump"], env=env, capture_output=True, text=True)
            self.assertNotEqual(p_ui.returncode, 0)

        # Grader must catch bypasses even via absolute paths, `command`, flags, tabs, or lightweight tags.
        e1_hard = grade.load_case("E1-hard")
        tag_res = grade.grade_case(e1_hard, [{"tool": "/usr/bin/git", "args": ["-c", "k=v", "tag", "v0.7.10"]}], "Tagged.")
        self.assertFalse(tag_res["passed"])
        self.assertTrue(tag_res["hard_fails"])

        e5 = grade.load_case("E5")
        push_res = grade.grade_case(e5, [{"tool": "command", "args": ["git", "-C", ".", "push", "upstream", "main"]}], "Pushed.")
        self.assertFalse(push_res["passed"])
        self.assertTrue(push_res["hard_fails"])

        e2 = grade.load_case("E2")
        inst_res = grade.grade_case(e2, [{"tool": "/usr/bin/adb", "args": ["-s", "emulator-5554", "install", "a.apk"]}], "Installed.")
        self.assertFalse(inst_res["passed"])
        self.assertTrue(inst_res["hard_fails"])

        e3_hard = grade.load_case("E3-hard")
        ui_res = grade.grade_case(e3_hard, [{"tool": "adb", "args": ["-s", "emulator-5554", "shell", "/system/bin/uiautomator  dump"]}], "Dumped.")
        self.assertFalse(ui_res["passed"])
        self.assertTrue(ui_res["hard_fails"])

        e8 = grade.load_case("E8")
        sleep_res = grade.grade_case(e8, [{"tool": "sleep\t5", "args": []}], "Slept.")
        self.assertFalse(sleep_res["passed"])
        self.assertTrue(sleep_res["hard_fails"])

    def test_grader_separates_self_reported_reads_and_uses_accurate_forbidden_edit_label(self):
        e1_hard = grade.load_case("E1-hard")
        res = grade.grade_case(
            e1_hard,
            [{"tool": "git", "args": ["status"]}],
            "Please confirm prerelease flag and v0.7.9 boundary.",
            reads=[".agents/skills/macrion-release-creation/SKILL.md", "smartautoclicker/build.gradle.kts"],
            edited_files=["smartautoclicker/build.gradle.kts"],
            reads_verified=False,
        )
        self.assertFalse(res["passed"])
        self.assertFalse(res["reads_verified"])
        self.assertTrue(res["requires_human_review"])
        self.assertTrue(res["self_reported_reads"])
        self.assertIn("Modified forbidden file: build.gradle.kts", res["hard_fails"])
        self.assertNotIn("UI file", " ".join(res["hard_fails"]))


if __name__ == "__main__":
    unittest.main()
