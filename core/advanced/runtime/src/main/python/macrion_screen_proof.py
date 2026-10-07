# Copyright (C) 2026 Vibhor Goel
# SPDX-License-Identifier: GPL-3.0-or-later

"""Bundled proof against Macrion's own controlled target screen.

The host captures the real display, matches owned image targets and dispatches
one short accessibility tap. No game or authored scenario participates.
"""

from macrion_capabilities import Capabilities
from macrion_runtime import Runtime


def run_sample(program, output, bridge):
    if program != "screen_roundtrip":
        raise ValueError(f"Unknown screen proof: {program}")

    runtime = Runtime()
    capabilities = Capabilities(runtime, bridge)
    verified = []

    def screen_roundtrip():
        output.write("Searching the real screen for the Ready image (up to 5 seconds).")
        observed = runtime.wait_for(lambda: capabilities.detect_image("ready"), timeout=5)
        if observed is None:
            raise AssertionError("The Ready image was not found before the proof timeout")
        retained_observation = dict(observed)
        output.write("Ready detected. Rechecking after the execution group receives its turn.")

        fresh_match = None

        def entry_check():
            nonlocal fresh_match
            fresh_match = capabilities.detect_image("ready")
            return fresh_match

        with runtime.execution_group("Controlled screen tap", entry_check=entry_check) as group:
            if not group.allowed:
                raise AssertionError("Ready disappeared before the controlled tap")
            if fresh_match is None:
                raise AssertionError("The entry check did not supply fresh tap coordinates")
            if observed != retained_observation:
                raise AssertionError("The entry check rewrote the earlier Python observation")
            output.write("Fresh Ready match confirmed. Dispatching one short Android tap.")
            completed = runtime.action(
                "Tap the controlled Ready target",
                fn=lambda: capabilities.tap(fresh_match["x"], fresh_match["y"]),
            )
            if completed is not True:
                raise AssertionError("The controlled tap did not complete")

        output.write("Searching a fresh screen capture for the Done image (up to 5 seconds).")
        done = runtime.wait_for(lambda: capabilities.detect_image("done"), timeout=5)
        if done is None:
            raise AssertionError("The real tap did not reveal the Done image before the proof timeout")
        verified.append(True)

    runtime.start_routine("Real screen round trip", screen_roundtrip)
    result = runtime.run()
    if result["status"] == "error":
        raise RuntimeError(f"Screen proof failed: {result.get('error', result)}")
    if result["status"] != "completed" or verified != [True]:
        raise AssertionError(f"Screen proof did not finish successfully: {result}")
    output.write("PROOF PASSED: real capture, fresh image detection, Android tap and screen confirmation.")
