import importlib.util
from pathlib import Path
import tempfile
import unittest
import zipfile

SCRIPT = Path(__file__).resolve().parents[1] / "ci/hash_repro_apks.py"
SPEC = importlib.util.spec_from_file_location("hash_repro_apks", SCRIPT)
hash_repro_apks = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(hash_repro_apks)


def write_apk(path: Path, payload: bytes = b"dex") -> None:
    with zipfile.ZipFile(path, "w") as zf:
        zi = zipfile.ZipInfo("classes.dex", date_time=(1980, 1, 1, 0, 0, 0))
        zf.writestr(zi, payload)


class HashReproApksTest(unittest.TestCase):
    def test_exact_five_expected_apks_pass_and_match(self):
        with tempfile.TemporaryDirectory() as tmp:
            d = Path(tmp)
            for name in hash_repro_apks.EXPECTED_RELEASE_APKS:
                write_apk(d / name, payload=name.encode("utf-8"))
            out1 = hash_repro_apks.hash_apks(d)
            out2 = hash_repro_apks.hash_apks(d)
            self.assertEqual(out1, out2)
            self.assertTrue(out1.startswith("APK "))
            self.assertEqual(out1.count("ENTRY "), 5)

    def test_missing_one_abi_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            d = Path(tmp)
            for name in hash_repro_apks.EXPECTED_RELEASE_APKS[:-1]:
                write_apk(d / name)
            with self.assertRaises(SystemExit) as ctx:
                hash_repro_apks.hash_apks(d)
            self.assertIn("Missing expected APK", str(ctx.exception))
            self.assertIn("x86_64", str(ctx.exception))

    def test_unexpected_or_similarly_named_apk_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            d = Path(tmp)
            for name in hash_repro_apks.EXPECTED_RELEASE_APKS:
                write_apk(d / name)
            write_apk(d / "smartautoclicker-fDroid-arm64-v8a-release.apk")
            with self.assertRaises(SystemExit) as ctx:
                hash_repro_apks.hash_apks(d)
            self.assertIn("Unexpected APK", str(ctx.exception))

    def test_nested_subdirectory_apk_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            d = Path(tmp)
            for name in hash_repro_apks.EXPECTED_RELEASE_APKS:
                write_apk(d / name)
            nested = d / "nested"
            nested.mkdir()
            write_apk(nested / "extra.apk")
            with self.assertRaises(SystemExit) as ctx:
                hash_repro_apks.hash_apks(d)
            self.assertIn("nested/extra.apk", str(ctx.exception))

    def test_symlink_apk_rejected(self):
        with tempfile.TemporaryDirectory() as tmp:
            d = Path(tmp)
            real = Path(tmp) / "real.apk"
            write_apk(real)
            for name in hash_repro_apks.EXPECTED_RELEASE_APKS[:-1]:
                write_apk(d / name)
            (d / hash_repro_apks.EXPECTED_RELEASE_APKS[-1]).symlink_to(real)
            with self.assertRaises(SystemExit) as ctx:
                hash_repro_apks.hash_apks(d)
            self.assertIn("Symlink APK", str(ctx.exception))

    def test_duplicate_zip_entries_rejected(self):
        with tempfile.TemporaryDirectory() as tmp:
            d = Path(tmp)
            for name in hash_repro_apks.EXPECTED_RELEASE_APKS:
                write_apk(d / name)
            dup_target = d / hash_repro_apks.EXPECTED_RELEASE_APKS[0]
            with zipfile.ZipFile(dup_target, "w") as zf:
                zf.writestr(zipfile.ZipInfo("classes.dex", date_time=(1980, 1, 1, 0, 0, 0)), b"first")
                zf.writestr(zipfile.ZipInfo("classes.dex", date_time=(1980, 1, 1, 0, 0, 0)), b"second")
            with self.assertRaises(SystemExit) as ctx:
                hash_repro_apks.hash_apks(d)
            self.assertIn("Duplicate ZIP entries", str(ctx.exception))

    def test_empty_directory_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaises(SystemExit) as ctx:
                hash_repro_apks.hash_apks(Path(tmp))
            self.assertIn("Missing expected APK", str(ctx.exception))


if __name__ == "__main__":
    unittest.main()
