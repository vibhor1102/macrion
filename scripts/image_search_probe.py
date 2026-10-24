"""Native image-search checks using generated bitmaps; invoked by deploy-debug.py."""
import json
import re
import time
import uuid


def run_image_search_probe(phone, runner, package, device_step, failure):
    token = uuid.uuid4().hex
    device_step(phone, runner, "image-probe-launch", [
        "shell", "am", "broadcast", "-n", f"{package}/io.github.vibhor1102.macrion.advanced.proof.ImageSearchProbeReceiver",
        "--es", "run", token,
    ], 20, lambda output: "Broadcast completed" in output)
    deadline = time.monotonic() + 35
    while time.monotonic() < deadline:
        output = device_step(phone, runner, "image-probe-poll", ["logcat", "-d", "-v", "brief", "-s", "MacrionImageProbe:I", "*:S"],
                             10, lambda output: True)
        lines = [line for line in output.splitlines() if token in line]
        (runner.logs / "image-probe.log").write_text("\n".join(lines) + "\n")
        if any(f"SUMMARY {token} " in line for line in lines):
            chunks = {}
            count = None
            for line in lines:
                match = re.search(rf"REPORT {token} ([0-9]+)/([0-9]+) (.*)$", line)
                if match:
                    chunks[int(match[1])] = match[3]
                    count = int(match[2])
            if count is None or set(chunks) != set(range(count)):
                raise failure("Incomplete image search diagnostic report")
            report = json.loads("".join(chunks[index] for index in range(count)))
            (runner.logs / "image-probe.json").write_text(json.dumps(report, indent=2) + "\n")
            print(json.dumps(report, indent=2), flush=True)
            if not report.get("passed"):
                raise failure(f"Native image search checks failed. See {runner.logs / 'image-probe.log'}")
            return
        time.sleep(0.5)
    raise failure(f"No image-search diagnostic result arrived. See {runner.logs / 'image-probe.log'}")
