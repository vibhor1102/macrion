"""Pinned Python language engine and device checks, invoked by deploy-debug.py."""

import hashlib
import json
import re
import shutil
import tarfile
import time
import urllib.request
import uuid


VERSION = "0.0.91"
ARCHIVE = "ty-aarch64-unknown-linux-musl.tar.gz"
# Published release checksum, also exposed by GitHub's immutable asset metadata.
SHA256 = "238dd696f23fb81fc2509f66ebec4b9977441c21f52bc1991dea98b27861ccf4"
URL = f"https://github.com/astral-sh/ty/releases/download/{VERSION}/{ARCHIVE}"


def prepare_ty_language(root):
    """Verify the pinned upstream artifact; never run an upstream install script."""
    cache = root / ".gradle/ty-feasibility" / VERSION
    cache.mkdir(parents=True, exist_ok=True)
    archive = cache / ARCHIVE
    if not archive.exists():
        temporary = archive.with_suffix(".download")
        request = urllib.request.Request(URL, headers={"User-Agent": "Macrion-language-feasibility"})
        try:
            with urllib.request.urlopen(request, timeout=30) as source, temporary.open("wb") as output:
                started = time.monotonic()
                while chunk := source.read(256 * 1024):
                    output.write(chunk)
                    if output.tell() > 32 * 1024 * 1024 or time.monotonic() - started > 600:
                        raise ValueError("ty artifact exceeds the download size/time limit")
            temporary.replace(archive)
        finally:
            temporary.unlink(missing_ok=True)
    with archive.open("rb") as source:
        digest = hashlib.file_digest(source, "sha256").hexdigest()
    if digest != SHA256:
        raise ValueError(f"ty artifact checksum mismatch: {archive}")
    target = root / "smartautoclicker/build/generated/tyLanguage/jniLibs/arm64-v8a/libmacrion_ty.so"
    target.parent.mkdir(parents=True, exist_ok=True)
    with tarfile.open(archive) as bundle:
        member = bundle.getmember("ty-aarch64-unknown-linux-musl/ty")
        if not member.isfile() or member.size > 64 * 1024 * 1024:
            raise ValueError("Unexpected ty executable in the verified archive")
        with bundle.extractfile(member) as source, target.open("wb") as output:
            shutil.copyfileobj(source, output)
    # It is a self-contained static ELF executable, named .so for Android's
    # immutable executable native-library location, not loaded with System.load.
    return target


def run_ty_probe(phone, runner, package, device_step, failure):
    """Run generated documents inside the app UID, then collect its bounded report."""
    token = uuid.uuid4().hex
    logcat = ["logcat", "-d", "-v", "brief", "-s", "MacrionTyProbe:I", "*:S"]
    device_step(phone, runner, "ty-probe-launch", [
        "shell", "am", "broadcast", "-n",
        f"{package}/io.github.vibhor1102.macrion.advanced.source.TyLanguageProbeReceiver",
        "--es", "run", token,
    ], 20, lambda output: "Broadcast completed" in output)
    deadline = time.monotonic() + 55
    marker = f"SUMMARY {token} "
    while time.monotonic() < deadline:
        output = device_step(phone, runner, "ty-probe-poll", logcat, 10, lambda output: True)
        lines = [line for line in output.splitlines() if token in line]
        (runner.logs / "ty-probe.log").write_text("\n".join(lines) + "\n")
        summary = next((line.split(marker, 1)[1] for line in lines if marker in line), None)
        if summary is not None:
            chunks = {}
            count = None
            for line in lines:
                match = re.search(rf"REPORT {token} ([0-9]+)/([0-9]+) (.*)$", line)
                if match:
                    chunks[int(match[1])] = match[3]
                    count = int(match[2])
            if count is None or set(chunks) != set(range(count)):
                raise failure(f"Incomplete Python language diagnostic report. See {runner.logs / 'ty-probe.log'}")
            report = json.loads("".join(chunks[index] for index in range(count)))
            print(json.dumps(report, indent=2), flush=True)
            (runner.logs / "ty-probe.json").write_text(json.dumps(report, indent=2) + "\n")
            if not report.get("passed"):
                raise failure(f"ty app-process feasibility check failed. See {runner.logs / 'ty-probe.log'}")
            return
        time.sleep(1)
    raise failure(f"No ty app-process probe result arrived. See {runner.logs / 'ty-probe.log'}")
