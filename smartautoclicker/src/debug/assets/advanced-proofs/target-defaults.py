# Omitted options inherit this Play's target definition. Explicit overrides
# stay in the authored source and do not change the target or earlier matches.

def screen_roundtrip():
    inherited = macro.wait_for(lambda: macro.detect_image("ready"), timeout=5)
    if inherited is None:
        raise RuntimeError("Ready did not match its target default")
    earlier_observation = dict(inherited)
    macro.report(f"Ready used target default: {inherited['threshold']}%")

    overridden = macro.wait_for(lambda: macro.detect_image("ready", threshold=3), timeout=5)
    if overridden is None or overridden["threshold"] != 3:
        raise RuntimeError("Ready did not use the explicit override")
    macro.report(f"Ready used fixed override: {overridden['threshold']}%")

    with macro.execution_group("Tap overridden fresh match", policy="wait", entry_check=lambda: macro.detect_image("ready", threshold=3)) as _macrion_group_1:
        if _macrion_group_1.allowed:
            if _macrion_group_1.entry_result["threshold"] != 3:
                raise RuntimeError("The entry check lost its explicit override")
            macro.report(f"Group entry used fixed override: {_macrion_group_1.entry_result['threshold']}%")
            macro.tap(_macrion_group_1.entry_result["x"], _macrion_group_1.entry_result["y"])
        else:
            raise RuntimeError("Ready disappeared before execution")

    done = macro.wait_for(lambda: macro.detect_image("done"), timeout=5)
    if done is None:
        raise RuntimeError("The fresh-match tap did not reveal Done")
    macro.report(f"Done used target default: {done['threshold']}%")
    if inherited != earlier_observation:
        raise RuntimeError("An override rewrote the earlier observation")
    macro.report("Target defaults proof passed: inherited options; fixed overrides; Ready -> Done")

macro.start_routine("Target defaults and overrides", screen_roundtrip)
