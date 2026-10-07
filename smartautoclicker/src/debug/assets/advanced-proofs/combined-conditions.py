# Every check_images call observes one captured screen. Waiting retries the
# entire predicate under one timeout; earlier observations remain ordinary data.

def screen_roundtrip():
    observed = macro.wait_for(lambda: macro.check_images(
        {'ready': {'target': 'ready'}, 'done': {'target': 'done'}},
        lambda found: (found['ready'] and not found['done'])), timeout=5)
    if observed is None:
        raise RuntimeError("Ready AND NOT Done did not match")
    earlier_ready = dict(observed['ready'])
    macro.report("All + Not passed: Ready present, Done absent")

    either = macro.check_images(
        {'ready': {'target': 'ready'}, 'done': {'target': 'done'}},
        lambda found: (found['ready'] or found['done']))
    if either is None or either['ready'] is None or either['done'] is not None:
        raise RuntimeError("Any did not retain the individual observations")
    macro.report("Any passed: individual matches retained")

    nested = macro.check_images(
        {'ready': {'target': 'ready'}, 'override': {'target': 'ready', 'threshold': 3},
         'done': {'target': 'done'}},
        lambda found: ((found['ready'] or found['done']) and found['override'] and not found['done']))
    if nested is None or nested['override']['threshold'] != 3:
        raise RuntimeError("Nested logic lost the explicit image override")
    macro.report("Nested All / Any / Not passed; explicit override retained")

    both = macro.wait_for(lambda: macro.check_images(
        {'ready': {'target': 'ready'}, 'done': {'target': 'done'}},
        lambda found: (found['ready'] and found['done'])), timeout=0.3)
    if both is not None:
        raise RuntimeError("Ready and Done unexpectedly matched together")
    macro.report("All timeout followed its ordinary unfulfilled path")

    with macro.execution_group('Tap combined fresh match', policy='wait', entry_check=lambda: macro.check_images({'ready': {'target': 'ready'}, 'done': {'target': 'done'}}, lambda found: (found['ready'] and not found['done']))) as _macrion_group_1:
        if _macrion_group_1.allowed:
            macro.tap(_macrion_group_1.entry_result['ready']['x'], _macrion_group_1.entry_result['ready']['y'])
        else:
            raise RuntimeError("Ready disappeared before execution")

    done = macro.wait_for(lambda: macro.check_images(
        {'ready': {'target': 'ready'}, 'done': {'target': 'done'}},
        lambda found: (found['done'] and not found['ready'])), timeout=5)
    if done is None:
        raise RuntimeError("Done AND NOT Ready did not match after the tap")
    negative = macro.check_images({'ready': {'target': 'ready'}}, lambda found: not found['ready'])
    if negative is None or negative['ready'] is not None:
        raise RuntimeError("A satisfied negative condition lost its absent observation")
    if observed['ready'] != earlier_ready or observed['done'] is not None:
        raise RuntimeError("A later check rewrote the earlier observation")
    macro.report("Combined conditions proof passed: one-frame checks; one timeout; fresh Ready -> Done")

macro.start_routine('Combined screen conditions', screen_roundtrip)
