from pathlib import Path
import re
import unittest

RELEASE_YML = Path(__file__).resolve().parents[2] / ".github/workflows/release.yml"


def eval_gh_if_expr(expr: str, cancelled: bool, verify_rebuild: bool, build_result: str, rebuild_result: str) -> bool:
    """Evaluate the actual publish `if:` GitHub Actions expression extracted from release.yml."""
    inner = expr.strip()
    assert inner.startswith("${{") and inner.endswith("}}"), f"Unexpected if expression: {expr}"
    py_expr = inner[3:-2].strip()
    py_expr = py_expr.replace("!cancelled()", "not cancelled")
    py_expr = py_expr.replace("&&", " and ").replace("||", " or ")
    py_expr = py_expr.replace("true", "True").replace("false", "False")
    py_expr = py_expr.replace("inputs.verify_fdroid_rebuild", "verify_rebuild")
    py_expr = py_expr.replace("needs.build.result", "build_result")
    py_expr = py_expr.replace("needs.fdroid-rebuild.result", "rebuild_result")
    return bool(eval(py_expr, {"__builtins__": {}}, {
        "cancelled": cancelled,
        "verify_rebuild": verify_rebuild,
        "build_result": build_result,
        "rebuild_result": rebuild_result,
    }))


class ReleaseWorkflowGateTest(unittest.TestCase):
    def setUp(self):
        self.text = RELEASE_YML.read_text(encoding="utf-8")

    def _job_block(self, job: str, next_job: str | None) -> str:
        if next_job:
            match = re.search(rf"\n  {job}:\n(.*?)\n  {next_job}:\n", self.text, re.S)
        else:
            match = re.search(rf"\n  {job}:\n(.*)", self.text, re.S)
        self.assertIsNotNone(match, f"Job block {job} not found")
        return match.group(1)

    def test_fdroid_rebuild_is_isolated_from_secrets_and_write_permissions(self):
        block = self._job_block("fdroid-rebuild", "build")
        self.assertNotIn("secrets.", block)
        self.assertNotIn("environment:", block)
        self.assertNotIn("contents: write", block)
        self.assertNotIn("discussions: write", block)
        self.assertIn("ref: ${{ github.sha }}", block)

    def test_build_job_has_no_write_permissions_outputs_version_and_runs_in_parallel(self):
        block = self._job_block("build", "publish")
        self.assertNotIn("needs:", block)
        self.assertNotIn("contents: write", block)
        self.assertNotIn("discussions: write", block)
        self.assertIn("version: ${{ steps.release.outputs.version }}", block)
        self.assertIn("ref: ${{ github.sha }}", block)

    def test_all_four_artifacts_use_same_run_names_with_overwrite_and_matching_downloads(self):
        expected_names = (
            "fdroid-armv7-unsigned-apk-${{ github.sha }}-${{ github.run_id }}",
            "fdroid-buildconfig-sha256-${{ github.sha }}-${{ github.run_id }}",
            "release-buildconfig-sha256-${{ github.sha }}-${{ github.run_id }}",
            "compiler-diagnostics-${{ github.sha }}-${{ github.run_id }}",
            "release-apks-${{ github.sha }}-${{ github.run_id }}",
            "release-notes-${{ github.sha }}-${{ github.run_id }}",
        )
        self.assertNotIn("github.run_attempt", self.text)
        publish_block = self._job_block("publish", None)
        for name in expected_names:
            self.assertIn(f"name: {name}", self.text)
            self.assertIn(f"name: {name}", publish_block)
        # All 6 uploads in fdroid-rebuild/build use overwrite: true for safe reruns
        self.assertEqual(self.text.count("overwrite: true"), 6)

    def test_buildconfig_hash_parity_runs_before_apk_comparison_and_publish(self):
        publish_block = self._job_block("publish", None)
        bc_verify_idx = publish_block.index("Verify BuildConfig SHA-256 parity between ARMv7 and release builds")
        apk_verify_idx = publish_block.index("Verify the ARMv7 rebuild against the release APK")
        release_idx = publish_block.index("Publish release with APKs")
        self.assertLess(bc_verify_idx, apk_verify_idx)
        self.assertLess(apk_verify_idx, release_idx)
        build_block = self._job_block("build", "publish")
        self.assertIn('if [ "$VERIFY_FDROID_REBUILD" != "true" ]; then', build_block)
        self.assertIn(":smartautoclicker:generateFDroidReleaseBuildConfig", build_block)

    def test_publish_job_orders_download_verify_diagnostics_release_discussion(self):
        block = self._job_block("publish", None)
        self.assertIn("needs: [build, fdroid-rebuild]", block)
        self.assertNotIn("RELEASE_KEYSTORE", block)
        self.assertNotIn("SIGNING_KEY_PASSWORD", block)
        dl_idx = block.index("Download unsigned ARMv7 rebuild APK")
        verify_idx = block.index("Verify the ARMv7 rebuild against the release APK")
        diag_idx = block.index("Archive and verify compiler diagnostics before publishing")
        release_idx = block.index("Publish release with APKs")
        discuss_idx = block.index("Link to the new discussion and close the previous one")
        self.assertLess(dl_idx, verify_idx)
        self.assertLess(verify_idx, diag_idx)
        self.assertLess(diag_idx, release_idx)
        self.assertLess(release_idx, discuss_idx)

    def test_actual_publish_if_expression_fails_closed(self):
        block = self._job_block("publish", None)
        match = re.search(r"^\s*if:\s*(\$\{\{.*?\}\})\s*$", block, re.M)
        self.assertIsNotNone(match, "publish if: expression not found")
        expr = match.group(1)
        self.assertTrue(eval_gh_if_expr(expr, False, False, "success", "skipped"))
        self.assertTrue(eval_gh_if_expr(expr, False, True, "success", "success"))
        self.assertFalse(eval_gh_if_expr(expr, False, True, "success", "failure"))
        self.assertFalse(eval_gh_if_expr(expr, False, True, "success", "cancelled"))
        self.assertFalse(eval_gh_if_expr(expr, False, True, "success", "skipped"))
        self.assertFalse(eval_gh_if_expr(expr, False, False, "failure", "skipped"))
        self.assertFalse(eval_gh_if_expr(expr, False, False, "cancelled", "skipped"))
        self.assertFalse(eval_gh_if_expr(expr, False, False, "skipped", "skipped"))
        self.assertFalse(eval_gh_if_expr(expr, True, True, "success", "success"))

    def test_actions_are_sha_pinned_and_no_tabs(self):
        self.assertNotIn("\t", self.text)
        for line in self.text.splitlines():
            stripped = line.lstrip()
            if stripped.startswith("uses:") and not stripped.startswith("#"):
                self.assertRegex(stripped, r"^uses:\s+[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+@[0-9a-f]{40}")


if __name__ == "__main__":
    unittest.main()
