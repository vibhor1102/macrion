#!/usr/bin/env python3
"""Build and run Macrion's fast host-native C++ detection & OCR test suite.

Uses host OpenCV + ncnn libraries (default: ~/.local/opt/opencv-4.13.0 and
~/.local/opt/ncnn-20260113) with Ninja + ccache into .gradle/host-native-tests/.

NOTE: This suite accelerates C++ logic, template/color matching, and OCR
iteration on Linux. It does NOT replace Android ABI, JNI, Bitmap, or device tests.
"""

import argparse
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parents[1]
SOURCE_DIR = ROOT / "core/smart/detection/host-tests"
BUILD_DIR = ROOT / ".gradle/host-native-tests"
DEFAULT_OPENCV = Path.home() / ".local/opt/opencv-4.13.0"
DEFAULT_NCNN = Path.home() / ".local/opt/ncnn-20260113"


def dir_size_bytes(path: Path) -> int:
    if not path.exists():
        return 0
    total = 0
    for entry in path.rglob("*"):
        if entry.is_file() and not entry.is_symlink():
            total += entry.stat().st_size
    return total


def format_size(num_bytes: int) -> str:
    value = float(num_bytes)
    for unit in ("B", "KB", "MB", "GB"):
        if value < 1024 or unit == "GB":
            return f"{value:.1f}{unit}"
        value /= 1024
    return f"{num_bytes}B"


def configure(opencv_dir: Path, ncnn_dir: Path, unit_only: bool) -> None:
    BUILD_DIR.mkdir(parents=True, exist_ok=True)
    cmd = [
        "cmake",
        "-S", str(SOURCE_DIR),
        "-B", str(BUILD_DIR),
        "-G", "Ninja",
        "-DCMAKE_BUILD_TYPE=RelWithDebInfo",
        f"-DMACRION_HOST_OPENCV_DIR={opencv_dir}",
        f"-DMACRION_HOST_NCNN_DIR={ncnn_dir}",
        f"-DMACRION_BUILD_HOST_INFERENCE_TESTS={'OFF' if unit_only else 'ON'}",
    ]
    if shutil.which("ccache"):
        cmd.extend([
            "-DCMAKE_C_COMPILER_LAUNCHER=ccache",
            "-DCMAKE_CXX_COMPILER_LAUNCHER=ccache",
        ])
    subprocess.check_call(cmd)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--filter", help="CTest regex filter (e.g. 'native_ocr|hsv')")
    parser.add_argument("--unit-only", action="store_true",
                        help="Build/run only the 7 header-only C++ unit tests (no OpenCV/ncnn needed)")
    parser.add_argument("--ocr-only", action="store_true",
                        help="Shortcut for --filter native_ocr_tests")
    parser.add_argument("--rebuild", action="store_true",
                        help="Re-run CMake configure before building")
    parser.add_argument("--opencv-dir", type=Path,
                        default=Path(os.environ.get("MACRION_HOST_OPENCV_DIR", DEFAULT_OPENCV)))
    parser.add_argument("--ncnn-dir", type=Path,
                        default=Path(os.environ.get("MACRION_HOST_NCNN_DIR", DEFAULT_NCNN)))
    parser.add_argument("--jobs", type=int, default=min(4, os.cpu_count() or 2))
    parser.add_argument("--stats", action="store_true", help="Print build dir disk size")
    parser.add_argument("--verbose", action="store_true", help="Verbose CTest output")
    args = parser.parse_args()

    if not shutil.which("cmake") or not shutil.which("ninja"):
        print("Error: cmake and ninja are required for host-native tests.", file=sys.stderr)
        return 1

    start = time.monotonic()
    need_configure = args.rebuild or not (BUILD_DIR / "build.ninja").is_file()
    if need_configure:
        t0 = time.monotonic()
        configure(args.opencv_dir, args.ncnn_dir, args.unit_only)
        print(f"Configured in {time.monotonic() - t0:.2f}s", flush=True)

    t_build = time.monotonic()
    subprocess.check_call(["cmake", "--build", str(BUILD_DIR), "-j", str(args.jobs)])
    build_elapsed = time.monotonic() - t_build

    ctest_cmd = ["ctest", "--test-dir", str(BUILD_DIR), "--output-on-failure", "-j", str(args.jobs)]
    if args.verbose:
        ctest_cmd.append("-V")
    if args.ocr_only:
        ctest_cmd.extend(["-R", "^native_ocr_tests$"])
    elif args.filter:
        ctest_cmd.extend(["-R", args.filter])
    elif args.unit_only:
        ctest_cmd.extend(["-E", "^native_"])

    t_test = time.monotonic()
    subprocess.check_call(ctest_cmd)
    test_elapsed = time.monotonic() - t_test

    total = time.monotonic() - start
    extra = f" | build dir: {format_size(dir_size_bytes(BUILD_DIR))}" if args.stats else ""
    print(f"Done in {total:.2f}s (build {build_elapsed:.2f}s, test {test_elapsed:.2f}s){extra}")
    if not args.unit_only:
        print("Note: Host tests (x86_64 OpenCV/ncnn) do not replace Android ABI/JNI/device verification.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
