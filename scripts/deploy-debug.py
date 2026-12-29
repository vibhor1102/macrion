#!/usr/bin/env python3
"""Build, install and ART-compile Macrion's debug APK. Standard library only."""

import argparse
import concurrent.futures
import fcntl
import hashlib
import json
import math
import os
from pathlib import Path
import re
import shlex
import shutil
import signal
import struct
import subprocess
import sys
import tempfile
import threading
import time
import wave

ROOT = Path(__file__).resolve().parents[1]
DEFAULT_AVD = "Macrion_Issue73_Android16"
ASSEMBLE = ":smartautoclicker:assembleFDroidDebug"
DEFAULT_MODE = "performance"
PHONE_ABI = "arm64-v8a"
EMULATOR_ABI = "x86_64"
EMULATOR_UNIT = "macrion-test-emulator.service"
EMULATOR_PORT = 5554


FAILURE_DIGEST_RE = re.compile(
    r"(^> Task .+ FAILED$|^e: |^Execution failed for task |No tests found|"
    r"^FAILURE:|^Caused by:|^\* What went wrong:|^\* Where:|FAILED$|"
    r"AssertionError|Exception:|Error:)",
    re.MULTILINE,
)


def format_failure_digest(text, path, max_lines=100, tail_lines=30):
    lines = text.splitlines()
    if len(lines) <= max_lines:
        return text
    selected = set()
    for index, line in enumerate(lines):
        if FAILURE_DIGEST_RE.search(line):
            selected.add(index)
    for index in range(max(0, len(lines) - tail_lines), len(lines)):
        selected.add(index)
    ordered = sorted(selected)
    if len(ordered) > max_lines:
        keep_head = max_lines - tail_lines
        ordered = ordered[:keep_head] + ordered[-tail_lines:]
    out = []
    previous = -1
    omitted = 0
    for index in ordered:
        if previous >= 0 and index > previous + 1:
            skipped = index - previous - 1
            omitted += skipped
            out.append(f"... ({skipped} lines omitted) ...")
        out.append(lines[index])
        previous = index
    if omitted == 0 and len(ordered) < len(lines):
        omitted = len(lines) - len(ordered)
    if omitted > 0:
        out.append(f"... (digest trimmed {omitted} lines; full output: {path}; pass --verbose for full stream) ...")
    return "\n".join(out) + "\n"


def running_gradle_daemon_pids():
    daemon_class = "org.gradle.launcher.daemon.bootstrap.GradleDaemon"
    result = capture(["pgrep", "-af", daemon_class], timeout=5)
    if result.returncode != 0:
        return []
    pids = []
    for line in result.stdout.splitlines():
        parts = line.split(None, 2)
        if len(parts) < 3 or not parts[0].isdigit():
            continue
        if Path(parts[1]).name == "java" and daemon_class in parts[2]:
            pids.append(int(parts[0]))
    return pids


class Failure(Exception):
    def __init__(self, message, code=1):
        super().__init__(message)
        self.code = code if code > 0 else 1


def capture(command, timeout=5, **kwargs):
    try:
        return subprocess.run(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                              text=True, timeout=timeout, **kwargs)
    except subprocess.TimeoutExpired:
        return subprocess.CompletedProcess(command, 124, "Command timed out\n")


def make_alert(path):
    """A one-second soft two-tone alert, with fades to avoid clicks."""
    rate = 22050
    samples = []
    for i in range(rate):
        t = i / rate
        local = t % 0.5
        envelope = max(0, min(1, local / 0.025, (0.45 - local) / 0.06))
        frequency = 660 if t < 0.5 else 520
        samples.append(int(7000 * envelope * math.sin(2 * math.pi * frequency * t)))
    with wave.open(str(path), "wb") as output:
        output.setparams((1, 2, rate, 0, "NONE", "not compressed"))
        output.writeframes(struct.pack(f"<{len(samples)}h", *samples))


class AdbDevice:
    def __init__(self, adb, serial):
        self.adb, self.serial = adb, serial

    def command(self, *args):
        return [self.adb, "-s", self.serial, *args]


class Phone(AdbDevice):
    def __init__(self, adb, serial, alert, stop, timeout=35, reminder=10, interval=2):
        super().__init__(adb, serial)
        self.alert, self.stop = alert, stop
        self.timeout, self.reminder, self.interval = timeout, reminder, interval

    def online(self, timeout=3):
        result = capture(self.command("shell", "echo", "macrion-ready"), timeout=timeout)
        return result.returncode == 0 and result.stdout.strip() == "macrion-ready"

    def wait(self):
        if self.online():
            return
        start = time.monotonic()
        alerted = False
        reminded = False
        while not self.stop.is_set():
            elapsed = time.monotonic() - start
            if elapsed >= self.timeout:
                raise Failure(f"Phone {self.serial} remained unreachable for {self.timeout}s. "
                              "Enable wireless ADB/wake the phone and rerun.")
            if alerted and elapsed >= self.reminder and not reminded:
                self.alert()
                reminded = True
            remaining = self.timeout - (time.monotonic() - start)
            if remaining <= 0:
                continue
            capture([self.adb, "connect", self.serial], timeout=min(2, remaining))
            remaining = self.timeout - (time.monotonic() - start)
            if remaining > 0 and self.online(timeout=min(2, remaining)):
                return
            if not alerted and not self.stop.is_set():
                self.alert()
                alerted = True
            self.stop.wait(min(self.interval, max(0, self.timeout - (time.monotonic() - start))))
        raise Failure("Deployment cancelled", 130)


class Emulator(AdbDevice):
    def online(self, timeout=3):
        result = capture(self.command("shell", "getprop", "sys.boot_completed"), timeout=timeout)
        return result.returncode == 0 and result.stdout.strip() == "1"

    def wait(self):
        if not self.online():
            raise Failure(f"Emulator {self.serial} is offline or still booting.")

    def avd_name(self):
        result = capture(self.command("emu", "avd", "name"), timeout=3)
        lines = result.stdout.splitlines()
        return lines[0] if result.returncode == 0 and len(lines) == 2 and lines[1] == "OK" else None


def sdk_tool(relative_path):
    properties = ROOT / "local.properties"
    local_sdk = None
    if properties.is_file():
        for line in properties.read_text().splitlines():
            key, _, value = line.partition("=")
            if key.strip() == "sdk.dir":
                local_sdk = re.sub(r"\\([\\: =#])", r"\1", value.strip())
                break
    for sdk_root in (local_sdk, os.environ.get("ANDROID_HOME"), os.environ.get("ANDROID_SDK_ROOT")):
        if sdk_root:
            candidate = Path(sdk_root).expanduser() / relative_path
            if candidate.is_file() and os.access(candidate, os.X_OK):
                return str(candidate.resolve())
    tool = shutil.which(Path(relative_path).name)
    if tool is None:
        raise Failure(f"Android SDK executable unavailable: {relative_path}")
    return tool


def running_emulators(adb):
    result = capture([adb, "devices"], timeout=10)
    if result.returncode:
        raise Failure(f"Could not list ADB devices: {result.stdout.strip()}")
    return re.findall(r"^(emulator-[0-9]+)\s", result.stdout, re.MULTILINE)


def prepare_emulator(adb, avd, logs, boot_timeout=150):
    serials = running_emulators(adb)
    if len(serials) > 1:
        raise Failure(f"Close additional emulators before deployment: {', '.join(serials)}")

    managed_serial = f"emulator-{EMULATOR_PORT}"
    managed_active = capture(["systemctl", "--user", "is-active", "--quiet", EMULATOR_UNIT]).returncode == 0
    if managed_active and serials and serials != [managed_serial]:
        raise Failure(f"Managed emulator is starting and {serials[0]} is already attached.")

    device = Emulator(adb, serials[0] if serials else managed_serial)
    emulator_log = logs / "emulator.log"
    started_here = False
    try:
        if not serials and not managed_active:
            executable = sdk_tool("emulator/emulator")
            available = capture([executable, "-list-avds"], timeout=10)
            if available.returncode or avd not in available.stdout.splitlines():
                raise Failure(f"Android virtual device {avd!r} was not found. Available AVDs:\n{available.stdout.strip()}")
            if not os.environ.get("DISPLAY"):
                raise Failure("A desktop DISPLAY is required to start a windowed emulator.")
            launcher = ["systemd-run", "--user", "--collect", f"--unit={EMULATOR_UNIT}",
                        f"--property=StandardOutput=append:{emulator_log}",
                        f"--property=StandardError=append:{emulator_log}",
                        "--setenv=QT_QPA_PLATFORM=xcb"]
            for name in ("DISPLAY", "XAUTHORITY", "ANDROID_AVD_HOME", "ANDROID_USER_HOME", "ANDROID_EMULATOR_HOME"):
                if name in os.environ:
                    launcher.append(f"--setenv={name}={os.environ[name]}")
            result = capture([*launcher, executable, "-avd", avd, "-port", str(EMULATOR_PORT),
                              "-cores", "2", "-memory", "2048", "-gpu", "host",
                              "-no-audio", "-no-snapshot"], timeout=10)
            if result.returncode:
                raise Failure(f"Could not start AVD {avd}: {result.stdout.strip()}")
            started_here = True
            print(f"Starting windowed AVD {avd} ({device.serial})…", flush=True)

        deadline = time.monotonic() + boot_timeout
        resolved_name = None
        while time.monotonic() < deadline:
            if resolved_name is None:
                resolved_name = device.avd_name()
                if resolved_name is not None and resolved_name != avd:
                    raise Failure(f"{device.serial} is running AVD {resolved_name!r}. Close it before starting {avd!r}.")
            if resolved_name and device.online():
                if running_emulators(adb) != [device.serial]:
                    raise Failure("The attached emulator list changed while waiting for Android to boot.")
                print(f"AVD {avd} ready on {device.serial}", flush=True)
                return device
            if started_here and capture(["systemctl", "--user", "is-active", "--quiet", EMULATOR_UNIT]).returncode != 0:
                raise Failure(f"AVD {avd} exited before booting. Log: {emulator_log}")
            time.sleep(1)
        raise Failure(f"AVD {avd} did not finish booting within {boot_timeout}s. Logs: {logs}")
    except (Failure, KeyboardInterrupt):
        if started_here:
            capture(["systemctl", "--user", "stop", EMULATOR_UNIT], timeout=20)
        raise


def stop_child(process):
    # Signal the Gradle client so it can cancel its build; never kill shared daemons.
    if process.poll() is None:
        process.send_signal(signal.SIGINT)
        try:
            process.wait(timeout=10)
        except subprocess.TimeoutExpired:
            process.terminate()
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()


class Runner:
    def __init__(self, root, logs, verbose=False):
        self.root, self.logs, self.verbose = root, logs, verbose

    def run(self, label, command, monitor=None, timeout=None, report=True, env=None):
        path = self.logs / f"{label}.log"
        started = time.monotonic()
        timed_out = False
        with path.open("w") as log:
            process = subprocess.Popen(command, cwd=self.root, stdout=log,
                                       stderr=subprocess.STDOUT, start_new_session=True, env=env)
            try:
                with path.open() as reader:
                    while process.poll() is None:
                        if monitor is not None and monitor.done():
                            monitor.result()
                        if timeout and time.monotonic() - started > timeout:
                            timed_out = True
                            break
                        if self.verbose and report:
                            print(reader.read(), end="", flush=True)
                        time.sleep(0.1)
                    if self.verbose and report:
                        print(reader.read(), end="", flush=True)
            finally:
                stop_child(process)
        if timed_out:
            with path.open("a") as log:
                log.write(f"\n{label} timed out after {timeout}s\n")
        code = 124 if timed_out else process.returncode
        if code and report:
            if not self.verbose:
                sys.stderr.write(format_failure_digest(path.read_text(errors="replace"), path))
            raise Failure(f"{label} failed; full output: {path}", code)
        return code, path


def device_step(device, runner, label, arguments, timeout, success):
    # One transport retry only; never disguise an actual package-manager failure.
    for attempt in range(2):
        device.wait()
        code, log = runner.run(f"{label}-{attempt + 1}", device.command(*arguments),
                               timeout=timeout, report=False)
        output = log.read_text(errors="replace")
        if code == 0 and success(output):
            return output
        message = output.lower()
        package_failure = re.search(r"failure\s*\[|install_failed_", message)
        transport_error = any(fragment in message for fragment in (
            "device offline", "device not found", "no devices/emulators found",
            "connection reset", "connection closed", "broken pipe",
            "transport error", "failed to read", "failed to write",
        )) or re.search(r"device .+ not found|: closed$", message, re.MULTILINE)
        empty_reply = code == 255 and not output.strip()
        bare_install_failure = False
        if code and arguments and arguments[0] == "install":
            failure_line = f"adb: failed to install {arguments[-1]}:"
            bare_install_failure = output.strip() in (
                failure_line, f"Performing Streamed Install\n{failure_line}",
            )
        if attempt == 0 and not package_failure and (
            transport_error or empty_reply or bare_install_failure or (code == 124 and not device.online())
        ):
            continue
        sys.stderr.write(output)
        raise Failure(f"{label} failed; full output: {log}", code or 1)


def verify_speed(output, abi):
    section = output.partition("Dexopt state:")[2].partition("Compiler stats:")[0]
    instruction_set = "arm64" if abi == PHONE_ABI else abi
    filters = re.findall(rf"{re.escape(instruction_set)}:\s*\[status=([^\]]+)\]", section)
    if not filters or any(value != "speed" for value in filters):
        raise Failure("ART speed compilation was not applied (reported: "
                      + (", ".join(filters) or "unknown")
                      + "). Android 14 disables AOT for debuggable apps. "
                      "See the verify-speed log; command success alone is insufficient.")


def verify_mode(output, mode):
    flags = re.search(r"pkgFlags=\[([^\]]*)\]", output)
    if flags is None:
        raise Failure("Cannot verify installed application's debugging flags")
    debuggable = "DEBUGGABLE" in flags.group(1).split()
    if debuggable != (mode == "debug"):
        raise Failure(f"Installed application's debuggable flag does not match {mode} mode")


def android_test_apk_from_metadata(root, module_path, variant_suffix, abi):
    module_dir = root / Path(*[part for part in module_path.split(":") if part])
    android_test_dir = module_dir / "build/outputs/apk/androidTest"
    expected_variant = f"{variant_suffix}AndroidTest"
    metadata_files = sorted(android_test_dir.rglob("output-metadata.json"))
    for metadata_file in metadata_files:
        metadata = json.loads(metadata_file.read_text())
        variant_name = metadata.get("variantName", "")
        if variant_name.lower() != expected_variant.lower():
            continue
        elements = metadata.get("elements", [])
        abi_matches = [entry for entry in elements if any(
            item.get("filterType") == "ABI" and item.get("value") == abi
            for item in entry.get("filters", [])
        )]
        if abi_matches:
            matches = abi_matches
        elif len(elements) == 1 and not elements[0].get("filters"):
            matches = elements
        else:
            matches = []
        if len(matches) != 1:
            raise Failure(f"Expected exactly one {abi} androidTest APK in {metadata_file}")
        apk = (metadata_file.parent / matches[0]["outputFile"]).resolve()
        if apk.parent != metadata_file.parent.resolve() or not apk.is_file():
            raise Failure(f"AndroidTest metadata points to a missing or unexpected APK: {apk}")
        test_package = metadata.get("applicationId", "")
        if not re.fullmatch(r"[A-Za-z][A-Za-z0-9_.]*\.test", test_package):
            raise Failure(f"Unexpected androidTest package id: {test_package}")
        return apk, test_package
    raise Failure(f"Could not find androidTest output-metadata.json for {module_path} ({expected_variant})")


def parse_android_test_task(task):
    match = re.fullmatch(r"(:[A-Za-z0-9_:-]+):(?:connected|assemble)([A-Za-z0-9]*Debug)AndroidTest", task)
    if not match:
        return None
    return match.group(1), match.group(2)


def ensure_android_test_installed(device, runner, apk, test_package):
    apk_sha256 = hashlib.sha256(apk.read_bytes()).hexdigest()
    stamp_path = f"/data/local/tmp/macrion-androidtest-{test_package}.sha256"
    check_output = device_step(
        device, runner, "check-android-test",
        ["shell", f"pm path {shlex.quote(test_package)} 2>/dev/null && cat {shlex.quote(stamp_path)} 2>/dev/null || true"],
        15, lambda _output: True,
    )
    lines = [line.strip() for line in check_output.splitlines() if line.strip()]
    is_installed = any(line.startswith("package:") for line in lines)
    installed_sha256 = lines[-1] if is_installed and len(lines) >= 2 else None
    if is_installed and installed_sha256 == apk_sha256:
        print(f"Using installed {test_package} on {device.serial} (APK unchanged)", flush=True)
        return
    print(f"Installing {apk.name} on {device.serial}…", flush=True)
    device_step(device, runner, "install-android-test", ["install", "-r", "-t", "-g", str(apk)],
                180, lambda output: "Success" in output.splitlines())
    device_step(device, runner, "stamp-android-test",
                ["shell", f"printf '%s\\n' {shlex.quote(apk_sha256)} > {shlex.quote(stamp_path)}"],
                15, lambda _output: True)


def resolve_instrumentation_component(device, runner, test_package):
    output = device_step(
        device, runner, "resolve-runner",
        ["shell", "pm", "list", "instrumentation", test_package],
        15, lambda out: f"instrumentation:{test_package}/" in out,
    )
    for line in output.splitlines():
        match = re.match(rf"instrumentation:({re.escape(test_package)}/\S+)", line.strip())
        if match:
            return match.group(1)
    raise Failure(f"Could not find instrumentation runner for {test_package}")


def parse_instrumentation_output(output):
    passed = 0
    skipped = 0
    failures = []
    current = {}
    current_key = None
    in_result_block = False
    instrumentation_code = None

    def flush_status(code):
        nonlocal passed, skipped
        cls = current.get("class", "").strip()
        test = current.get("test", "").strip()
        test_name = f"{cls}#{test}" if cls and test else (cls or test or "unknown")
        if code == 0:
            passed += 1
        elif code in (-3, -4):
            skipped += 1
        elif code in (-1, -2):
            failures.append((test_name, current.get("stack", "").strip()))

    for line in output.splitlines():
        if line.startswith("INSTRUMENTATION_STATUS: "):
            in_result_block = False
            key, _, val = line[len("INSTRUMENTATION_STATUS: "):].partition("=")
            current_key = key.strip()
            current[current_key] = val
        elif line.startswith("INSTRUMENTATION_STATUS_CODE: "):
            in_result_block = False
            current_key = None
            raw_code = line[len("INSTRUMENTATION_STATUS_CODE: "):].strip()
            try:
                flush_status(int(raw_code))
            except ValueError:
                pass
            current.clear()
        elif line.startswith("INSTRUMENTATION_RESULT: "):
            in_result_block = True
            current_key = None
        elif line.startswith("INSTRUMENTATION_CODE: "):
            in_result_block = False
            current_key = None
            raw_code = line[len("INSTRUMENTATION_CODE: "):].strip()
            try:
                instrumentation_code = int(raw_code)
            except ValueError:
                instrumentation_code = None
        elif line.startswith("INSTRUMENTATION_FAILED:"):
            failures.append(("instrumentation", line))
        elif current_key is not None and not in_result_block:
            current[current_key] = f"{current.get(current_key, '')}\n{line}"

    ok_match = re.search(r"^OK \((\d+) tests?\)$", output, re.MULTILINE)
    return {
        "passed": passed,
        "skipped": skipped,
        "failures": failures,
        "instrumentation_code": instrumentation_code,
        "ok_count": int(ok_match.group(1)) if ok_match else None,
    }


def run_instrumentation_tests(device, runner, test_package, module_path, patterns):
    component = resolve_instrumentation_component(device, runner, test_package)
    class_filters = []
    package_filters = []
    include_all = False
    for pattern in patterns:
        if pattern == "all":
            include_all = True
        elif pattern.endswith(".*"):
            package_filters.append(pattern[:-2])
        else:
            class_filters.append(pattern)

    instrument_args = []
    if include_all or (not class_filters and not package_filters):
        if module_path == ":core:smart:detection":
            instrument_args.extend(["-e", "notPackage", "io.github.vibhor1102.macrion.core.detection.utils"])
    elif class_filters and package_filters:
        raise Failure("Do not mix class filters and package.* wildcards in one --android-test run")
    elif class_filters:
        instrument_args.extend(["-e", "class", ",".join(class_filters)])
    else:
        instrument_args.extend(["-e", "package", ",".join(package_filters)])

    device.wait()
    print(f"Running instrumentation tests on {device.serial}…", flush=True)
    _, log_path = runner.run(
        "android-test",
        device.command("shell", "am", "instrument", "-r", "-w", *instrument_args, component),
        timeout=600,
    )
    output = log_path.read_text(errors="replace")
    summary = parse_instrumentation_output(output)
    if summary["failures"]:
        details = "\n\n".join(
            f"FAILED: {name}\n{stack}" if stack else f"FAILED: {name}"
            for name, stack in summary["failures"]
        )
        sys.stderr.write(f"{details}\n")
        raise Failure(f"{len(summary['failures'])} instrumentation test(s) failed; full output: {log_path}")
    if summary["instrumentation_code"] != -1 or summary["ok_count"] is None:
        sys.stderr.write(output)
        raise Failure(f"Instrumentation run did not complete cleanly; full output: {log_path}")
    if summary["passed"] == 0 and summary["ok_count"] == 0:
        raise Failure(f"No instrumentation tests matched filter on {device.serial}; full output: {log_path}")
    return summary


def apk_from_metadata(root, abi):
    directory = root / "smartautoclicker/build/outputs/apk/fDroid/debug"
    metadata = json.loads((directory / "output-metadata.json").read_text())
    matches = [entry for entry in metadata["elements"] if any(
        item["filterType"] == "ABI" and item["value"] == abi
        for item in entry.get("filters", []))]
    if len(matches) != 1:
        raise Failure(f"Expected exactly one {abi} debug APK in build metadata")
    apk = (directory / matches[0]["outputFile"]).resolve()
    if apk.parent != directory.resolve() or not apk.is_file():
        raise Failure("Build metadata points to a missing or unexpected APK")
    package = metadata["applicationId"]
    if not re.fullmatch(r"[A-Za-z][A-Za-z0-9_.]*\.debug", package):
        raise Failure(f"Refusing to deploy unexpected non-debug package: {package}")
    return apk, package


def options():
    parser = argparse.ArgumentParser(description=__doc__, epilog=f"Default deployment target: {DEFAULT_AVD}.")
    target = parser.add_mutually_exclusive_group()
    target.add_argument("--device", action="append", metavar="SERIAL",
                        help="Wireless ADB host:port or a running x86_64 emulator serial. Repeat to deploy to multiple targets.")
    target.add_argument("--avd", help="Start or reuse the named windowed x86_64 AVD, preserving its app data")
    parser.add_argument("--workers", type=int, default=6)
    parser.add_argument("--mode", choices=("debug", "performance", "test-only"),
                        default=os.environ.get("MACRION_DEBUG_MODE", DEFAULT_MODE),
                        help="performance (default): profileable with verified ART speed compilation; debug: full debugger access; test-only: run tests without device deployment")
    parser.add_argument("--test-only", action="store_true",
                        help="Run focused unit tests without assembling an APK or contacting a device")
    operation = parser.add_mutually_exclusive_group()
    operation.add_argument("--build-only", action="store_true",
                           help="Assemble APKs without connecting to a device or starting an emulator")
    operation.add_argument("--install-only", action="store_true",
                           help="Install existing APK outputs and verify them without running Gradle")
    parser.add_argument("--both-abis", action="store_true",
                        help="Build separate ARM64 and x86_64 APKs in one Gradle invocation")
    parser.add_argument("--test", nargs=2, action="append", default=[],
                        metavar=("TASK", "FILTER"), help="Focused unit-test task and class/method filter; repeatable")
    parser.add_argument("--android-test", nargs=2, action="append", default=[],
                        metavar=("TASK", "FILTER"),
                        help="Instrumentation test task and 'all', 'package.*', or 'package.Class[#method]'; repeatable")
    parser.add_argument("--source-info", action="store_true", help="Include Compose source metadata for diagnostics")
    parser.add_argument("--skip-precompile", action="store_true", help="Skip device ART compilation for diagnostics")
    parser.add_argument("--verbose", action="store_true", help="Stream Gradle output (ADB recovery always stays quiet)")
    args = parser.parse_args()
    if args.mode not in ("debug", "performance", "test-only"):
        parser.error("MACRION_DEBUG_MODE must be debug, performance, or test-only")
    args.device = args.device or []
    if not args.avd and not args.device:
        args.avd = DEFAULT_AVD
    if args.workers < 1 or any(not re.fullmatch(r"(?:[A-Za-z0-9_.-]+:[0-9]+|emulator-[0-9]+)", serial)
                               for serial in args.device):
        parser.error("Use a positive worker count and a wireless host:port or emulator serial")
    if len(set(args.device)) != len(args.device):
        parser.error("Specify each device only once")
    is_test_only = args.test_only or args.mode == "test-only"
    if is_test_only and (args.build_only or args.install_only or args.both_abis or args.android_test):
        parser.error("Test-only mode cannot be combined with --build-only, --install-only, --both-abis, or --android-test")
    if args.install_only and (args.test or args.android_test or args.both_abis or args.source_info):
        parser.error("--install-only cannot be combined with build or test options")
    if args.android_test:
        if args.build_only or args.both_abis or args.test:
            parser.error("--android-test cannot be combined with --build-only, --both-abis, or --test")
        if len(args.device) > 1:
            parser.error("--android-test targets one device at a time")
        targets_seen = set()
        for task, pattern in args.android_test:
            parsed = parse_android_test_task(task)
            if parsed is None:
                parser.error("--android-test requires a fully qualified connected*DebugAndroidTest or assemble*DebugAndroidTest task")
            targets_seen.add(parsed)
            if pattern != "all" and ("." not in pattern or pattern.startswith("-") or pattern == "*"):
                parser.error("--android-test FILTER must be 'all', 'package.*', or a fully qualified Class[#method]")
        if len(targets_seen) > 1:
            parser.error("--android-test filters in one run must target the same module and variant")
    if is_test_only and not args.test:
        parser.error("Test-only mode requires at least one --test TASK FILTER")
    for task, pattern in args.test:
        android_test = re.fullmatch(r":[A-Za-z0-9_:-]+:test[A-Za-z0-9]*DebugUnitTest", task)
        build_logic_test = re.fullmatch(r":build-logic:[A-Za-z0-9_-]+:test", task)
        if not android_test and not (is_test_only and build_logic_test):
            parser.error("--test requires a fully qualified debug unit-test task or a build-logic test in test-only mode")
        if not pattern or pattern.startswith("-") or pattern == "*":
            parser.error("--test requires a focused class or method filter")
    return args


def gradle_daemon_uses_replaced_java(pid, java_executable):
    try:
        executable = Path(f"/proc/{pid}/exe").readlink()
    except OSError:
        # Process inspection is optional on hosts without procfs.
        return False
    return str(executable) == f"{java_executable} (deleted)"


def clear_test_filters(root):
    filter_dir = root / ".gradle/deploy-debug-filters"
    if not filter_dir.is_dir():
        return
    for stale in filter_dir.glob("*.filters"):
        stale.unlink(missing_ok=True)


def write_test_filters(root, tasks):
    filter_dir = root / ".gradle/deploy-debug-filters"
    filter_dir.mkdir(parents=True, exist_ok=True)
    clear_test_filters(root)
    for task, patterns in tasks.items():
        task_hash = hashlib.sha256(task.encode("utf-8")).hexdigest()
        target = filter_dir / f"{task_hash}.filters"
        target.write_text("\n".join(patterns) + "\n", encoding="utf-8")


def gradle_command(args, build_abi, is_test_only, runner):
    java_path = shutil.which("java")
    java_home = os.environ.get("JAVA_HOME")
    if not java_home and not java_path:
        raise Failure("Required executable unavailable: java")
    java = Path(java_home) if java_home else Path(java_path).resolve().parent.parent
    result = capture([str(java / "bin/java"), "-version"])
    if result.returncode or not re.search(r'version "25[."]', result.stdout):
        raise Failure("Select JDK 25 with JAVA_HOME before running this helper")
    os.environ["JAVA_HOME"] = str(java.resolve())
    if shutil.which("ccache"):
        os.environ["USE_CCACHE"] = "true"

    is_android_test = bool(args.android_test)
    effective_mode = "debug" if (is_test_only or is_android_test) else args.mode
    command = [str(ROOT / "gradlew"), "--daemon", "--console=plain",
               f"-Dorg.gradle.java.home={java.resolve()}",
               f"--max-workers={args.workers}", "--parallel", "--build-cache",
               "--configuration-cache", f"-PmacrionDebugAbi={build_abi}",
               f"-PmacrionDebugMode={effective_mode}"]
    if args.source_info:
        command.append("-PmacrionIncludeComposeSourceInfo=true")
    # Fast-path when no Gradle daemon process is running to avoid spawning `./gradlew --status`.
    if running_gradle_daemon_pids():
        _, status = runner.run("daemon-status", [*command, "--status"], timeout=30)
        daemon_status = status.read_text()
        if re.search(r"^\s*\d+\s+BUSY\b", daemon_status, re.MULTILINE):
            raise Failure("A Gradle daemon for this wrapper is busy; wait for that build to finish")
        idle_daemons = re.findall(r"^\s*(\d+)\s+IDLE\b", daemon_status, re.MULTILINE)
        java_executable = java.resolve() / "bin/java"
        if any(gradle_daemon_uses_replaced_java(pid, java_executable) for pid in idle_daemons):
            raise Failure("An idle Gradle daemon is using a Java executable that was replaced. "
                          "Run ./gradlew --stop when Gradle builds are idle, then rerun this helper.")

    if is_android_test:
        module_path, variant_suffix = parse_android_test_task(args.android_test[0][0])
        command.append(f"{module_path}:assemble{variant_suffix}AndroidTest")
        return command

    tasks = {}
    for task, pattern in args.test:
        tasks.setdefault(task, []).append(pattern)
    if tasks:
        write_test_filters(ROOT, tasks)
        command.extend(["--init-script", str(ROOT / "scripts/debug-tests.init.gradle")])
    for task in tasks:
        command.append(task)
    if not is_test_only:
        command.append(ASSEMBLE)
    return command


def prepare_devices(args, adb, targets, logs, stop):
    if args.avd:
        devices = [(prepare_emulator(adb, args.avd, logs), EMULATOR_ABI)]
    else:
        requested_emulators = {serial for serial, abi in targets.items() if abi == EMULATOR_ABI}
        if requested_emulators and set(running_emulators(adb)) != requested_emulators:
            raise Failure(f"Expected these to be the only attached emulators: {', '.join(sorted(requested_emulators))}.")
        if PHONE_ABI in targets.values():
            player = next((tool for tool in ("paplay", "pw-play") if shutil.which(tool)), None)
            if not player:
                raise Failure("Install paplay or pw-play for the phone reconnect alert")
            alert_file = logs / "alert.wav"
            make_alert(alert_file)

            def alert():
                capture([player, str(alert_file)], timeout=2)

        devices = [
            (Emulator(adb, serial) if abi == EMULATOR_ABI else Phone(adb, serial, alert, stop), abi)
            for serial, abi in targets.items()
        ]

    for device, abi in devices:
        if abi == EMULATOR_ABI:
            device.wait()
            result = capture(device.command("shell", "getprop", "ro.product.cpu.abilist"))
            if result.returncode or abi not in result.stdout.strip().split(","):
                raise Failure(f"Emulator {device.serial} must support {abi}.")
    return devices


def install(device, runner, apk, package, abi, args):
    print(f"Installing {apk.name} on {device.serial}…", flush=True)
    device_step(device, runner, "install", ["install", "-r", str(apk)], 180,
                lambda output: "Success" in output.splitlines())
    installed = device_step(device, runner, "verify-mode", ["shell", "dumpsys", "package", package],
                            15, lambda output: "pkgFlags=" in output)
    verify_mode(installed, args.mode)
    if args.mode == "performance" and not args.skip_precompile:
        print(f"Optimizing on {device.serial}…", flush=True)
        device_step(device, runner, "precompile", ["shell", "cmd", "package", "compile",
                    "-m", "speed", "-f", package], 180,
                    lambda output: "Success" in output.splitlines())
        output = device_step(device, runner, "verify-speed", ["shell", "dumpsys", "package", package],
                             15, lambda output: "Dexopt state:" in output)
        verify_speed(output, abi)
    print(f"Verified {package} on {device.serial}", flush=True)


def deploy(args):
    is_test_only = args.test_only or args.mode == "test-only"
    is_android_test = bool(args.android_test)
    targets = {
        serial: EMULATOR_ABI if serial.startswith("emulator-") else PHONE_ABI
        for serial in args.device
    }
    abis = (EMULATOR_ABI,) if args.avd else tuple(dict.fromkeys(targets.values()))
    if is_test_only:
        abis = (PHONE_ABI,)
    elif args.both_abis:
        abis = (PHONE_ABI, EMULATOR_ABI)
    build_abi = abis[0] if len(abis) == 1 else "both"
    uses_device = not (is_test_only or args.build_only)
    installs = uses_device and not is_android_test
    adb = sdk_tool("platform-tools/adb") if uses_device else None

    gradle_home = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle")).resolve()
    gradle_home.mkdir(parents=True, exist_ok=True)
    # Serialize builds and reads of the current APK metadata across helper runs.
    with (gradle_home / "macrion-deploy.lock").open("a") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise Failure("Another Macrion deployment is running") from None
        log_root = ROOT / ".gradle/deploy-debug"
        log_root.mkdir(parents=True, exist_ok=True)
        logs = Path(tempfile.mkdtemp(prefix=time.strftime("%Y%m%d-%H%M%S-"), dir=log_root))
        runner = Runner(ROOT, logs, args.verbose)
        started = time.monotonic()
        stop = threading.Event()

        try:
            command = None if args.install_only else gradle_command(args, build_abi, is_test_only, runner)
            if is_test_only:
                print("Running focused tests…", flush=True)
                runner.run("test", command)
                print(f"Done in {time.monotonic() - started:.0f}s. Focused tests passed.\nLogs: {logs}", flush=True)
                return

            if args.install_only:
                artifacts = {abi: apk_from_metadata(ROOT, abi) for abi in abis}
                print("Using existing APK outputs. Gradle will not run.", flush=True)
            devices = prepare_devices(args, adb, targets, logs, stop) if uses_device else []

            if is_android_test:
                module_path, variant_suffix = parse_android_test_task(args.android_test[0][0])
                patterns = [pattern for _, pattern in args.android_test]
                device, abi = devices[0]
                print(f"Building androidTest APK ({abi})…", flush=True)
                runner.run("build-android-test", command)
                apk, test_package = android_test_apk_from_metadata(ROOT, module_path, variant_suffix, abi)
                device.wait()
                ensure_android_test_installed(device, runner, apk, test_package)
                summary = run_instrumentation_tests(device, runner, test_package, module_path, patterns)
                skipped_note = f", {summary['skipped']} skipped" if summary["skipped"] else ""
                print(
                    f"Done in {time.monotonic() - started:.0f}s. "
                    f"Instrumentation tests passed ({summary['passed']}/{summary['ok_count']}{skipped_note}) on {device.serial}.\nLogs: {logs}",
                    flush=True,
                )
                return

            if command is not None:
                def wait_for_devices():
                    for device, _ in devices:
                        device.wait()

                description = " and ".join(abis)
                print(f"Building {description} debug APK ({args.mode} mode)" +
                      (" and running focused tests…" if args.test else "…"), flush=True)
                with concurrent.futures.ThreadPoolExecutor(max_workers=1) as pool:
                    monitor = pool.submit(wait_for_devices) if devices else None
                    try:
                        runner.run("build", command, monitor)
                        if monitor is not None:
                            monitor.result()
                    finally:
                        stop.set()
                stop.clear()
                artifacts = {abi: apk_from_metadata(ROOT, abi) for abi in abis}

            for abi, (apk, _) in artifacts.items():
                print(f"APK ({abi}): {apk}", flush=True)

            for index, (device, abi) in enumerate(devices, start=1):
                device_runner = runner
                if len(devices) > 1:
                    device_logs = logs / f"device-{index}"
                    device_logs.mkdir()
                    device_runner = Runner(ROOT, device_logs, args.verbose)
                try:
                    install(device, device_runner, *artifacts[abi], abi, args)
                except Failure as error:
                    raise Failure(f"{device.serial}: {error}", error.code) from None

            print(f"Done in {time.monotonic() - started:.0f}s.\nLogs: {logs}", flush=True)
        except Failure as error:
            raise Failure(f"{error}\nLogs: {logs}", error.code) from None
        finally:
            if args.test:
                clear_test_filters(ROOT)
            stop.set()


def main():
    def interrupted(signum, frame):
        raise KeyboardInterrupt
    signal.signal(signal.SIGTERM, interrupted)
    try:
        deploy(options())
    except Failure as error:
        print(f"Error: {error}", file=sys.stderr)
        return error.code
    except KeyboardInterrupt:
        print("Deployment cancelled", file=sys.stderr)
        return 130
    except (OSError, ValueError, KeyError) as error:
        print(f"Error: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
