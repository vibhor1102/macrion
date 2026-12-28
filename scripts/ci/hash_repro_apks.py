#!/usr/bin/env python3
"""Hash the exact expected set of fDroidRelease unsigned APKs for reproducibility checks."""

import argparse
import hashlib
from pathlib import Path
import sys
import zipfile

DEFAULT_APK_DIR = Path("smartautoclicker/build/outputs/apk/fDroid/release")
EXPECTED_RELEASE_APKS = (
    "smartautoclicker-fDroid-arm64-v8a-release-unsigned.apk",
    "smartautoclicker-fDroid-armeabi-v7a-release-unsigned.apk",
    "smartautoclicker-fDroid-universal-release-unsigned.apk",
    "smartautoclicker-fDroid-x86-release-unsigned.apk",
    "smartautoclicker-fDroid-x86_64-release-unsigned.apk",
)


def hash_apks(apk_dir: Path) -> str:
    if not apk_dir.is_dir():
        raise SystemExit(f"APK output directory not found: {apk_dir}")

    found_paths = sorted(apk_dir.rglob("*.apk"), key=lambda p: p.relative_to(apk_dir).as_posix())
    symlinks = [p.relative_to(apk_dir).as_posix() for p in found_paths if p.is_symlink()]
    if symlinks:
        raise SystemExit(f"Symlink APK path(s) rejected: {', '.join(symlinks)}")

    found_names = [p.relative_to(apk_dir).as_posix() for p in found_paths if p.is_file()]
    expected_set = set(EXPECTED_RELEASE_APKS)
    found_set = set(found_names)

    missing = sorted(expected_set - found_set)
    unexpected = sorted(found_set - expected_set)
    errors = []
    if missing:
        errors.append(f"Missing expected APK(s): {', '.join(missing)}")
    if unexpected:
        errors.append(f"Unexpected APK(s): {', '.join(unexpected)}")
    if errors:
        raise SystemExit("; ".join(errors))

    lines = []
    for name in EXPECTED_RELEASE_APKS:
        apk_path = apk_dir / name
        rel_display = str(apk_path).replace("\\", "/")
        with apk_path.open("rb") as fh:
            lines.append(f"APK {rel_display} {hashlib.sha256(fh.read()).hexdigest()}")
        with zipfile.ZipFile(apk_path) as zf:
            infos = sorted(zf.infolist(), key=lambda i: i.filename)
            entry_names = [i.filename for i in infos]
            if len(entry_names) != len(set(entry_names)):
                raise SystemExit(f"Duplicate ZIP entries found in {name}")
            for info in infos:
                lines.append(f"ENTRY {rel_display} {info.filename} {hashlib.sha256(zf.read(info)).hexdigest()}")
    return "\n".join(lines) + "\n"


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk-dir", type=Path, default=DEFAULT_APK_DIR)
    args = parser.parse_args(argv)
    sys.stdout.write(hash_apks(args.apk_dir))
    return 0


if __name__ == "__main__":
    sys.exit(main())
