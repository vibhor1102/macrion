# Controlled Ready/Done screen proof, using the visual editor's supported forms.
# The admission check supplies the tap coordinates, independently of the earlier wait.

def screen_roundtrip():
    if macro.wait_for(lambda: macro.detect_image("ready"), timeout=5):
        with macro.execution_group("Tap Ready", policy="wait", entry_check=lambda: macro.detect_image("ready")) as _macrion_group_1:
            if _macrion_group_1.allowed:
                macro.tap(_macrion_group_1.entry_result["x"], _macrion_group_1.entry_result["y"])
                if macro.wait_for(lambda: macro.detect_image("done"), timeout=5):
                    macro.report("Fresh match proof passed: Ready -> Done")
                else:
                    raise RuntimeError("Done was not detected after the fresh-match tap")
            else:
                macro.report("Ready disappeared before execution; activation skipped")
    else:
        raise RuntimeError("Ready was not detected within five seconds")

macro.start_routine("Fresh match screen round trip", screen_roundtrip)
