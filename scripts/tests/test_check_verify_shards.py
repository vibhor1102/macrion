import importlib.util
from pathlib import Path
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().parents[1] / "ci/check_verify_shards.py"
SPEC = importlib.util.spec_from_file_location("check_verify_shards", SCRIPT)
check_verify_shards = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(check_verify_shards)


def make_repo(
    tmp: Path,
    settings_text: str,
    module_plugins: dict[str, str],
    workflow_text: str,
) -> tuple[Path, Path]:
    (tmp / ".github/workflows").mkdir(parents=True)
    (tmp / "settings.gradle.kts").write_text(settings_text, encoding="utf-8")
    for mod, gradle_text in module_plugins.items():
        mod_dir = tmp / mod.strip(":").replace(":", "/")
        mod_dir.mkdir(parents=True)
        (mod_dir / "build.gradle.kts").write_text(gradle_text, encoding="utf-8")
    wf = tmp / ".github/workflows/verify.yml"
    wf.write_text(workflow_text, encoding="utf-8")
    return tmp, wf


def verify_yaml(tasks_line: str, extra_job: str = "") -> str:
    return (
        "jobs:\n"
        "  unit-test-shards:\n"
        "    strategy:\n"
        "      matrix:\n"
        "        include:\n"
        "          - shard: s1\n"
        f"            tasks: >-\n              {tasks_line}\n"
        + extra_job
    )


class CheckVerifyShardsTest(unittest.TestCase):
    def test_real_repository_passes_exact_coverage(self):
        ok, errors = check_verify_shards.check_coverage()
        self.assertTrue(ok, errors)
        self.assertEqual(errors, [])

    def test_multi_arg_include_and_comments_handled_safely(self):
        with tempfile.TemporaryDirectory() as tmp:
            root, wf = make_repo(
                Path(tmp),
                settings_text=(
                    'include(":core:a", ":core:b")\n'
                    '// include(":core:commented")\n'
                    '/* include(":core:block_commented") */\n'
                ),
                module_plugins={
                    ":core:a": 'plugins { alias(libs.plugins.buzbuz.androidUnitTest) }\n',
                    ":core:b": 'plugins { alias(libs.plugins.buzbuz.androidUnitTest) }\n',
                    ":core:commented": 'plugins { alias(libs.plugins.buzbuz.androidUnitTest) }\n',
                    ":core:block_commented": 'plugins { alias(libs.plugins.buzbuz.androidUnitTest) }\n',
                },
                workflow_text=verify_yaml(":core:a:testFDroidDebugUnitTest :core:b:testFDroidDebugUnitTest"),
            )
            ok, errors = check_verify_shards.check_coverage(root, wf)
            self.assertTrue(ok, errors)

    def test_commented_out_plugin_is_ignored(self):
        with tempfile.TemporaryDirectory() as tmp:
            root, wf = make_repo(
                Path(tmp),
                settings_text='include(":core:a")\ninclude(":core:b")\n',
                module_plugins={
                    ":core:a": 'plugins { alias(libs.plugins.buzbuz.androidUnitTest) }\n',
                    ":core:b": '// alias(libs.plugins.buzbuz.androidUnitTest)\n',
                },
                workflow_text=verify_yaml(":core:a:testFDroidDebugUnitTest"),
            )
            ok, errors = check_verify_shards.check_coverage(root, wf)
            self.assertTrue(ok, errors)

    def test_commented_out_or_outside_matrix_task_does_not_satisfy_coverage(self):
        with tempfile.TemporaryDirectory() as tmp:
            root, wf = make_repo(
                Path(tmp),
                settings_text='include(":core:a")\ninclude(":core:b")\n',
                module_plugins={
                    ":core:a": 'plugins { alias(libs.plugins.buzbuz.androidUnitTest) }\n',
                    ":core:b": 'plugins { alias(libs.plugins.buzbuz.androidUnitTest) }\n',
                },
                workflow_text=verify_yaml(
                    ":core:a:testFDroidDebugUnitTest # :core:b:testFDroidDebugUnitTest",
                    extra_job="  other:\n    steps:\n      - run: echo :core:b:testFDroidDebugUnitTest\n",
                ),
            )
            ok, errors = check_verify_shards.check_coverage(root, wf)
            self.assertFalse(ok)
            self.assertTrue(any(":core:b" in e and "missing" in e.lower() for e in errors), errors)

    def test_duplicate_module_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            root, wf = make_repo(
                Path(tmp),
                settings_text='include(":core:a")\ninclude(":core:b")\n',
                module_plugins={
                    ":core:a": 'plugins { alias(libs.plugins.buzbuz.androidUnitTest) }\n',
                    ":core:b": 'plugins { alias(libs.plugins.buzbuz.androidUnitTest) }\n',
                },
                workflow_text=verify_yaml(":core:a:testFDroidDebugUnitTest :core:b:testFDroidDebugUnitTest :core:a:testFDroidDebugUnitTest"),
            )
            ok, errors = check_verify_shards.check_coverage(root, wf)
            self.assertFalse(ok)
            self.assertTrue(any("duplicate" in e.lower() and ":core:a" in e for e in errors), errors)

    def test_missing_matrix_structure_fails_closed(self):
        with tempfile.TemporaryDirectory() as tmp:
            root, wf = make_repo(
                Path(tmp),
                settings_text='include(":core:a")\n',
                module_plugins={":core:a": 'plugins { alias(libs.plugins.buzbuz.androidUnitTest) }\n'},
                workflow_text="jobs:\n  unit-tests:\n    steps:\n      - run: echo :core:a:testFDroidDebugUnitTest\n",
            )
            ok, errors = check_verify_shards.check_coverage(root, wf)
            self.assertFalse(ok)
            self.assertTrue(any("unit-test-shards" in e for e in errors), errors)

    def test_stale_extra_module_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            root, wf = make_repo(
                Path(tmp),
                settings_text='include(":core:a")\n',
                module_plugins={":core:a": 'plugins { alias(libs.plugins.buzbuz.androidUnitTest) }\n'},
                workflow_text=verify_yaml(":core:a:testFDroidDebugUnitTest :core:removed:testFDroidDebugUnitTest"),
            )
            ok, errors = check_verify_shards.check_coverage(root, wf)
            self.assertFalse(ok)
            self.assertTrue(any(":core:removed" in e for e in errors), errors)


if __name__ == "__main__":
    unittest.main()
