# Settings are declared in this macro's owned document. Selected values are
# configuration data; ordinary locals keep the earlier values they copied.

def screen_roundtrip():
    copied_count = macro.setting("battle_count")
    copied_delay = macro.setting("settle_seconds")
    copied_message = macro.setting("proof_message")
    copied_gate = macro.setting("continue_run")
    macro.report(f"Copied settings: count={copied_count}; delay={copied_delay}; message={copied_message}; continue={copied_gate}")
    macro.report("Edit toolbar Settings, enable Continue proof, save changes and close Settings.")

    if not macro.wait_for(lambda: macro.setting("continue_run"), timeout=180, poll_interval=0.1):
        raise RuntimeError("Continue proof was not enabled within three minutes")

    later_count = macro.setting("battle_count")
    later_delay = macro.setting("settle_seconds")
    later_message = macro.setting("proof_message")
    macro.report(f"Later reads: count={later_count}; delay={later_delay}; message={later_message}")
    macro.report(f"Copied locals retained: count={copied_count}; delay={copied_delay}; message={copied_message}; continue={copied_gate}")

    # Closing Settings clears any panel/keyboard from the controlled target.
    if not macro.wait_for(lambda: macro.detect_image("ready"), timeout=30):
        raise RuntimeError("Close Settings so the Ready target can be detected")
    with macro.execution_group("Tap using the saved delay", policy="wait", entry_check=lambda: macro.detect_image("ready")) as _macrion_group_1:
        if _macrion_group_1.allowed:
            macro.sleep(later_delay)
            macro.tap(_macrion_group_1.entry_result["x"], _macrion_group_1.entry_result["y"])
        else:
            raise RuntimeError("Ready disappeared before execution")

    if not macro.wait_for(lambda: macro.detect_image("done"), timeout=5):
        raise RuntimeError("The settings-driven tap did not reveal Done")
    macro.report(later_message)
    macro.report("Live settings proof passed: later reads updated; copied locals retained; Ready -> Done")

macro.start_routine("Typed live settings", screen_roundtrip)
