# Named observations are ordinary Python variables, retained independently of
# later checks. A bounded wait also returns an ordinary unfulfilled result.

def screen_roundtrip():
    ready_observation = macro.wait_for(lambda: macro.detect_image("ready"), timeout=5)
    if ready_observation:
        earlier_value = dict(ready_observation)
        macro.report("Ready observation saved in a variable")
        with macro.execution_group("Tap Ready", policy="wait", entry_check=lambda: macro.detect_image("ready")) as _macrion_group_1:
            if _macrion_group_1.allowed:
                macro.tap(_macrion_group_1.entry_result["x"], _macrion_group_1.entry_result["y"])
            else:
                raise RuntimeError("Ready disappeared before the fresh tap")
    else:
        raise RuntimeError("The standalone Ready wait timed out")

    done_observation = macro.wait_for(lambda: macro.detect_image("done"), timeout=5)
    if done_observation:
        macro.report("Standalone Done wait returned a match")
    else:
        raise RuntimeError("The standalone Done wait timed out")

    missing_ready = macro.wait_for(lambda: macro.detect_image("ready"), timeout=0.2)
    if missing_ready:
        raise RuntimeError("Ready was still present after Done")
    else:
        macro.report("Absent Ready followed the timeout branch")
        macro.report(missing_ready)

    if ready_observation != earlier_value:
        raise RuntimeError("A later check rewrote the earlier observation")
    macro.report("Earlier Ready observation is unchanged")
    macro.report(ready_observation)
    macro.report("Wait result proof passed: retained observation; Ready -> Done; normal timeout")

macro.start_routine("Named wait results", screen_roundtrip)
