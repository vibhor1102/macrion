#!/usr/bin/env python3
"""Build, install and ART-compile Macrion's ARM64 debug APK. Standard library only."""

import argparse
import concurrent.futures
import fcntl
import json
import math
import os
from pathlib import Path
import re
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
DEVICE = "192.168.1.170:5555"
ASSEMBLE = ":smartautoclicker:assembleFDroidDebug"
DEFAULT_MODE = "performance"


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


def discovered_wireless_serial(host, timeout=5):
    """Find an already-connected TLS transport advertised by the configured phone."""
    deadline = time.monotonic() + timeout
    devices = capture(["adb", "devices"], timeout=min(2, timeout))
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        return None
    services = capture(["adb", "mdns", "services"], timeout=min(2, remaining))
    if devices.returncode or services.returncode:
        return None
    online = {fields[0] for line in devices.stdout.splitlines()
              if len(fields := line.split()) >= 2 and fields[1] == "device"}
    matches = set()
    for line in services.stdout.splitlines():
        fields = line.split()
        if len(fields) != 3:
            continue
        name, kind, endpoint = fields
        if kind.rstrip(".") != "_adb-tls-connect._tcp":
            continue
        endpoint_host, separator, port = endpoint.rpartition(":")
        if not separator or endpoint_host != host or not port.isdecimal():
            continue
        if not 1 <= int(port) <= 65535:
            continue
        serial = f"{name.rstrip('.')}.{kind.rstrip('.')}"
        # ADB versions report discovered transport names with or without the
        # DNS root dot. Use the exact spelling from the online device list.
        matches.update(online.intersection((serial, serial + ".")))
    if len(matches) > 1:
        raise Failure(f"Multiple online wireless ADB transports advertise {host}; "
                      "use --device host:port to select the intended connection.")
    if not matches:
        return None
    serial = next(iter(matches))
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        return None
    result = capture(["adb", "-s", serial, "shell", "echo", "macrion-ready"], timeout=min(3, remaining))
    return serial if result.returncode == 0 and result.stdout.strip() == "macrion-ready" else None


class Phone:
    def __init__(self, serial, alert, stop, timeout=35, reminder=10, interval=2,
                 discovery_host=None):
        self.serial, self.alert, self.stop = serial, alert, stop
        self.configured_serial = serial
        self.timeout, self.reminder, self.interval = timeout, reminder, interval
        self.discovery_host = discovery_host

    def command(self, *args):
        return ["adb", "-s", self.serial, *args]

    def online(self, timeout=3, serial=None):
        result = capture(["adb", "-s", self.serial if serial is None else serial,
                          "shell", "echo", "macrion-ready"], timeout=timeout)
        return result.returncode == 0 and result.stdout.strip() == "macrion-ready"

    def resolve_transport(self, timeout=6):
        deadline = time.monotonic() + timeout
        preferred = self.configured_serial if self.discovery_host is not None else self.serial
        # A stalled fixed endpoint must leave time to discover its online TLS replacement.
        primary_timeout = min(3, timeout) if self.discovery_host is None else min(2, timeout / 3)
        if self.online(timeout=primary_timeout, serial=preferred):
            self.serial = preferred
            return True
        remaining = deadline - time.monotonic()
        if self.serial != preferred and remaining > 0:
            if self.online(timeout=min(2, remaining / 2)):
                return True
            remaining = deadline - time.monotonic()
        if self.discovery_host is not None and remaining > 0:
            serial = discovered_wireless_serial(self.discovery_host, timeout=remaining)
            if serial is not None:
                if serial != self.serial:
                    print(f"Using online wireless ADB discovery for {self.discovery_host}.", flush=True)
                self.serial = serial
                return True
        return False

    def wait(self):
        if self.resolve_transport():
            return
        start = time.monotonic()
        self.alert()
        reminded = False
        while not self.stop.is_set():
            elapsed = time.monotonic() - start
            if elapsed >= self.timeout:
                raise Failure(f"Phone {self.serial} remained unreachable for {self.timeout}s. "
                              "Enable wireless ADB/wake the phone and rerun.")
            if elapsed >= self.reminder and not reminded:
                self.alert()
                reminded = True
            remaining = self.timeout - (time.monotonic() - start)
            if remaining <= 0:
                continue
            # Reconnect only the configured endpoint, never a TLS discovery name/new endpoint.
            capture(["adb", "connect", self.configured_serial], timeout=min(2, remaining))
            remaining = self.timeout - (time.monotonic() - start)
            probe_timeout = 2 if self.discovery_host is None else 6
            if remaining > 0 and self.resolve_transport(timeout=min(probe_timeout, remaining)):
                return
            self.stop.wait(min(self.interval, max(0, self.timeout - (time.monotonic() - start))))
        raise Failure("Deployment cancelled", 130)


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

    def run(self, label, command, monitor=None, timeout=None, report=True):
        path = self.logs / f"{label}.log"
        started = time.monotonic()
        timed_out = False
        with path.open("w") as log:
            process = subprocess.Popen(command, cwd=self.root, stdout=log,
                                       stderr=subprocess.STDOUT, start_new_session=True)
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
                sys.stderr.write(path.read_text(errors="replace"))
            raise Failure(f"{label} failed; full output: {path}", code)
        return code, path


def device_step(phone, runner, label, arguments, timeout, success):
    # One retry for a lost ADB response; never disguise a package-manager failure.
    for attempt in range(2):
        phone.wait()
        code, log = runner.run(f"{label}-{attempt + 1}", phone.command(*arguments),
                               timeout=timeout, report=False)
        output = log.read_text(errors="replace")
        if code == 0 and success(output):
            return output
        lowered = output.lower()
        package_failure = re.search(r"failure\s*\[|install_failed_", lowered) is not None
        transport_error = any(fragment in lowered for fragment in (
            "device offline", "device not found", "no devices/emulators found",
            "connection reset", "connection closed", "closed", "broken pipe",
            "transport error", "failed to read", "failed to write",
        )) or re.search(r"device .+ not found", lowered)
        empty_reply = code == 255 and not output.strip()
        bare_install_failure = False
        if arguments and arguments[0] == "install":
            failure_line = f"adb: failed to install {arguments[-1]}:"
            bare_install_failure = code != 0 and output.strip() in (
                failure_line, f"Performing Streamed Install\n{failure_line}",
            )
        if attempt == 0 and not package_failure and (
            transport_error or empty_reply or bare_install_failure
            or (code == 124 and not phone.online())
        ):
            print(f"{label}: ADB response lost; retrying once…", flush=True)
            continue
        sys.stderr.write(output)
        raise Failure(f"{label} failed; full output: {log}", code or 1)


def verify_speed(output):
    section = output.partition("Dexopt state:")[2].partition("Compiler stats:")[0]
    filters = re.findall(r"arm64:\s*\[status=([^\]]+)\]", section)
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


def run_ocr_probe(phone, runner, package, stop):
    """Exercise generated OCR fixtures after deployment, without projection or gestures."""
    log = runner.logs / "ocr-probe.log"
    logcat = ["logcat", "-d", "-v", "threadtime", "-s", "AdvancedOcrProbe"]
    summary_pattern = re.compile(r"\bSUMMARY\s+(PASS|FAIL)\b")
    seen_lines = set()

    def record(output):
        with log.open("a") as destination:
            for line in output.splitlines():
                if line not in seen_lines:
                    destination.write(line + "\n")
                    seen_lines.add(line)

    try:
        baseline = device_step(phone, runner, "ocr-probe-baseline", logcat, 10, lambda output: True)
        record(baseline)
        previous_summaries = {line for line in baseline.splitlines() if summary_pattern.search(line)}
        print("Running generated native OCR probe…", flush=True)
        launched = device_step(phone, runner, "ocr-probe-launch", [
            "shell", "am", "start", "-W", "-f", "0x10008000",  # NEW_TASK | CLEAR_TASK
            "-n", f"{package}/io.github.vibhor1102.macrion.advanced.overlay.TextScreenPlaygroundActivity",
            "--ez", "io.github.vibhor1102.macrion.advanced.extra.OCR_PROBE", "true",
        ], 20, lambda output: re.search(r"(?m)^Status: ok\s*$", output) is not None)
        record(launched)
        deadline = time.monotonic() + 60
        summary = None
        attempt = 0
        while time.monotonic() < deadline and not stop.is_set():
            attempt += 1
            output = device_step(phone, runner, f"ocr-probe-poll-{attempt}", logcat,
                                 min(10, max(1, deadline - time.monotonic())), lambda output: True)
            record(output)
            fresh = [line for line in output.splitlines()
                     if summary_pattern.search(line) and line not in previous_summaries]
            if fresh:
                summary = fresh[-1]
                break
            stop.wait(min(1, max(0, deadline - time.monotonic())))
        if summary is None:
            raise Failure("no new OCR probe summary arrived within 60 seconds")

        # Only the application's own timestamped fixture directory can be pulled.
        # Missing images are diagnostic-only and must not disguise a native failure.
        match = re.search(r"\boutput=(\S+)", summary)
        if match is not None:
            directory = match.group(1)
            owned_directory = re.fullmatch(
                rf"/(?:storage/emulated/[0-9]+|sdcard)/Android/data/{re.escape(package)}"
                r"/files/ocr-probe/[0-9]+", directory)
            if owned_directory is None:
                print(f"OCR probe images not pulled: unexpected output directory. Log: {log}", flush=True)
            else:
                images = runner.logs / "ocr-probe-images"
                images.mkdir(exist_ok=True)
                try:
                    device_step(phone, runner, "ocr-probe-images", ["pull", directory, str(images)],
                                30, lambda output: "pulled" in output.lower())
                    print(f"OCR probe images: {images}", flush=True)
                except Failure as error:
                    print(f"OCR probe images could not be pulled: {error}", file=sys.stderr)

        status = summary_pattern.search(summary).group(1)
        print(f"Native OCR probe: {status}. Log: {log}", flush=True)
        if status != "PASS":
            raise Failure(summary)
    except Failure as error:
        raise Failure(f"APK installed, but native OCR probe failed: {error}\nProbe log: {log}", error.code) from None


def apk_from_metadata(root):
    directory = root / "smartautoclicker/build/outputs/apk/fDroid/debug"
    metadata = json.loads((directory / "output-metadata.json").read_text())
    matches = [entry for entry in metadata["elements"] if any(
        item["filterType"] == "ABI" and item["value"] == "arm64-v8a"
        for item in entry.get("filters", []))]
    if len(matches) != 1:
        raise Failure("Expected exactly one ARM64 debug APK in build metadata")
    apk = (directory / matches[0]["outputFile"]).resolve()
    if apk.parent != directory.resolve() or not apk.is_file():
        raise Failure("Build metadata points to a missing or unexpected APK")
    package = metadata["applicationId"]
    if not re.fullmatch(r"[A-Za-z][A-Za-z0-9_.]*\.debug", package):
        raise Failure(f"Refusing to deploy unexpected non-debug package: {package}")
    return apk, package


def options():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--device", help=f"Wireless ADB host:port (default: {DEVICE}, with online TLS discovery)")
    parser.add_argument("--workers", type=int, default=6)
    parser.add_argument("--mode", choices=("debug", "performance", "test-only"),
                        default=os.environ.get("MACRION_DEBUG_MODE", DEFAULT_MODE),
                        help="performance (default): profileable with verified ART speed compilation; debug: full debugger access; test-only: run tests without device deployment")
    parser.add_argument("--test-only", action="store_true",
                        help="Run focused unit tests only; skip compilation, phone checks, and installation")
    parser.add_argument("--test", nargs=2, action="append", default=[],
                        metavar=("TASK", "FILTER"), help="Focused unit-test task and class/method filter; repeatable")
    parser.add_argument("--desktop-extension", action="store_true", help="Install locked VS Code dependencies, run its tests and package a local VSIX")
    parser.add_argument("--python-runtime-tests", action="store_true", help="Run the trusted Python runtime/source/capability tests")
    parser.add_argument("--screen-tests", action="store_true", help="Check the screen picker with simulated ADB (no device changes)")
    parser.add_argument("--source-info", action="store_true", help="Include Compose source metadata for diagnostics")
    parser.add_argument("--skip-precompile", action="store_true", help="Skip device ART compilation for diagnostics")
    parser.add_argument("--ocr-probe", action="store_true",
                        help="After installation, run generated native OCR fixtures and collect their diagnostic images")
    parser.add_argument("--ty-probe", action="store_true",
                        help="Verify Python language intelligence and its editor integration on-device (synthetic documents only)")
    parser.add_argument("--image-probe", action="store_true", help="Verify native image searches using generated bitmaps (no screen capture or input)")
    parser.add_argument("--verbose", action="store_true", help="Stream Gradle output (ADB recovery always stays quiet)")
    args = parser.parse_args()
    args.device_explicit = args.device is not None
    if not args.device_explicit:
        args.device = DEVICE
    if args.mode not in ("debug", "performance", "test-only"):
        parser.error("MACRION_DEBUG_MODE must be debug, performance, or test-only")
    if args.workers < 1 or not re.fullmatch(r"[A-Za-z0-9_.-]+:[0-9]+", args.device):
        parser.error("Use a positive worker count and a wireless host:port")
    is_test_only = args.test_only or args.mode == "test-only"
    if is_test_only and (args.ocr_probe or args.image_probe):
        parser.error("Image/OCR probes require APK deployment and cannot be combined with test-only mode")
    if is_test_only and args.ty_probe:
        parser.error("--ty-probe requires APK deployment and cannot be combined with test-only mode")
    if is_test_only and not (args.test or args.desktop_extension or args.python_runtime_tests or args.screen_tests):
        parser.error("Test-only mode requires --test, --desktop-extension, --python-runtime-tests, or --screen-tests")
    for task, pattern in args.test:
        if not re.fullmatch(r":[A-Za-z0-9_:-]+:test[A-Za-z0-9]*DebugUnitTest", task):
            parser.error("--test requires a fully qualified debug unit-test task")
        if not pattern or pattern.startswith("-") or pattern == "*":
            parser.error("--test requires a focused class or method filter")
    return args


def deploy(args):
    is_test_only = args.test_only or args.mode == "test-only"
    required_tools = ("java",) if is_test_only else ("java", "adb")
    for tool in required_tools:
        if not shutil.which(tool):
            raise Failure(f"Required executable unavailable: {tool}")
    java = Path(os.environ.get("JAVA_HOME", Path(shutil.which("java")).resolve().parent.parent))
    result = capture([str(java / "bin/java"), "-version"])
    if result.returncode or not re.search(r'version "25[.\"]', result.stdout):
        raise Failure("Select JDK 25 with JAVA_HOME before running this helper")
    os.environ["JAVA_HOME"] = str(java.resolve())
    if shutil.which("ccache"):
        os.environ["USE_CCACHE"] = "true"
    player = None
    if not is_test_only:
        player = next((tool for tool in ("paplay", "pw-play") if shutil.which(tool)), None)
        if not player:
            raise Failure("Install paplay or pw-play for the phone reconnect alert")
    gradle_home = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle")).resolve()
    gradle_home.mkdir(parents=True, exist_ok=True)
    # A shared lock also serializes deployments from other Macrion worktrees.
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

        if args.desktop_extension:
            if not shutil.which("npm"):
                raise Failure("Install Node.js and npm to build the VS Code extension")
            desktop = ROOT / "tools/vscode-macrion"
            desktop_runner = Runner(desktop, logs, args.verbose)
            print("Verifying and packaging the VS Code extension…", flush=True)
            desktop_runner.run("extension-dependencies", ["npm", "ci", "--ignore-scripts"], timeout=180)
            desktop_runner.run("extension-tests", ["npm", "test"], timeout=60)
            (desktop / "dist").mkdir(exist_ok=True)
            desktop_runner.run("extension-package", ["npm", "run", "package"], timeout=120)
            print(f"VSIX: {desktop / 'dist/macrion-0.1.0.vsix'}", flush=True)
        if args.python_runtime_tests:
            print("Verifying Python authoring/runtime contracts…", flush=True)
            runner.run("python-runtime-tests", [sys.executable, "-m", "unittest", "discover", "-s",
                "core/advanced/runtime/src/test/python", "-p", "test_macrion_*.py"], timeout=120)
        if args.screen_tests:
            print("Verifying screen picker and display recovery with simulated ADB…", flush=True)
            runner.run("screen-tests", [sys.executable, "-m", "unittest", "discover", "-s",
                "scripts/tests", "-p", "test_macrion_screen.py"], timeout=30)
        if is_test_only and not args.test:
            print(f"Done in {time.monotonic() - started:.0f}s. Requested checks passed.\nLogs: {logs}", flush=True)
            return

        if not is_test_only:
            from ty_language import prepare_ty_language
            print("Preparing checksum-verified Python analysis engine…", flush=True)
            prepare_ty_language(ROOT)

        effective_mode = "debug" if is_test_only else args.mode
        base = [str(ROOT / "gradlew"), "--daemon", "--console=plain",
                f"-Dorg.gradle.java.home={java.resolve()}",
                f"--max-workers={args.workers}", "--parallel", "--build-cache",
                # Chaquopy 17's Python build tasks do not support configuration caching.
                "--no-configuration-cache", "-PmacrionDebugAbi=arm64-v8a",
                f"-PmacrionDebugMode={effective_mode}"]
        if args.source_info:
            base += ["-PmacrionIncludeComposeSourceInfo=true"]
        if not is_test_only:
            base += ["-PmacrionTyLanguage=true"]
        # Do not silently create an extra daemon if an unmanaged build is busy.
        _, status = runner.run("daemon-status", [*base, "--status"], timeout=30)
        if re.search(r"^\s*\d+\s+BUSY\b", status.read_text(), re.MULTILINE):
            raise Failure("A Gradle daemon for this wrapper is busy; wait for that build to finish")

        tasks = {}
        for task, pattern in args.test:
            tasks.setdefault(task, []).append(pattern)
        command = list(base)
        if tasks:
            command.extend(["--init-script", str(ROOT / "scripts/debug-tests.init.gradle")])
        for task, patterns in tasks.items():
            command.append(task)
            for pattern in patterns:
                command.extend(["--tests", pattern])

        if is_test_only:
            print("Running focused tests…", flush=True)
            runner.run("test", command)
            print(f"Done in {time.monotonic() - started:.0f}s. Focused tests passed.\nLogs: {logs}", flush=True)
            return

        alert_file = logs / "alert.wav"
        make_alert(alert_file)

        def alert():
            # Never leak audio/ADB recovery output into the agent's terminal.
            capture([player, str(alert_file)], timeout=2)

        stop = threading.Event()
        phone = Phone(args.device, alert, stop,
                      discovery_host=None if args.device_explicit else DEVICE.rpartition(":")[0])
        if not args.device_explicit:
            phone.resolve_transport()
        with concurrent.futures.ThreadPoolExecutor(max_workers=1) as pool:
            monitor = pool.submit(phone.wait)
            try:
                command.append(ASSEMBLE)
                print(f"Building ARM64 debug APK ({args.mode} mode)" +
                      (" and running focused tests…" if tasks else "…"), flush=True)
                runner.run("build", command, monitor)
                monitor.result()
                apk, package = apk_from_metadata(ROOT)
                print("Installing…", flush=True)
                device_step(phone, runner, "install", ["install", "-r", str(apk)], 180,
                            lambda output: "Success" in output.splitlines())
                installed = device_step(phone, runner, "verify-mode", ["shell", "dumpsys", "package", package],
                                        15, lambda output: "pkgFlags=" in output)
                verify_mode(installed, args.mode)
                if args.mode == "performance" and not args.skip_precompile:
                    print("Optimizing on device…", flush=True)
                    device_step(phone, runner, "precompile", ["shell", "cmd", "package", "compile",
                                "-m", "speed", "-f", package], 180,
                                lambda output: "Success" in output.splitlines())
                    output = device_step(phone, runner, "verify-speed", ["shell", "dumpsys", "package", package],
                                         15, lambda output: "Dexopt state:" in output)
                    verify_speed(output)
                if args.ocr_probe:
                    run_ocr_probe(phone, runner, package, stop)
                if args.ty_probe:
                    from ty_language import run_ty_probe
                    run_ty_probe(phone, runner, package, device_step, Failure)
                if args.image_probe:
                    from image_search_probe import run_image_search_probe
                    run_image_search_probe(phone, runner, package, device_step, Failure)
                print(f"Done in {time.monotonic() - started:.0f}s. APK: {apk}\nLogs: {logs}", flush=True)
            except Failure as error:
                raise Failure(f"{error}\nLogs: {logs}", error.code) from None
            finally:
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
