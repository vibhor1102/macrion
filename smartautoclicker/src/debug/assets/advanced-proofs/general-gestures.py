# The launcher may disappear: the loaded overlay and peer routines belong to
# Macrion's service. Only this harmless playground's owned patterns trigger input.

def watcher():
    macro.report('General overlay watcher started; switch apps after the gesture proof')
    while True:
        macro.sleep(2)
        macro.report('General overlay watcher is still running')

def require_match(target):
    observed = macro.wait_for(lambda: macro.detect_image(target), timeout=5)
    if observed is None:
        raise RuntimeError(f'{target} was not detected after the gesture')
    return observed

def gesture_roundtrip():
    macro.report('Waiting for the gesture playground Ready pattern')
    while True:
        # A bounded attempt allows the user to open the playground later.
        observed = macro.wait_for(lambda: macro.detect_image('ready'), timeout=2)
        if observed is None:
            continue
        with macro.execution_group('Hold Ready', entry_check=lambda: macro.detect_image('ready')) as group:
            if not group.allowed:
                continue
            fresh = group.entry_result
            macro.tap(fresh['x'], fresh['y'], duration=1.0)
        break

    require_match('held')
    with macro.execution_group('Swipe Held', entry_check=lambda: macro.detect_image('held')) as group:
        if not group.allowed:
            raise RuntimeError('Held disappeared before the swipe')
        fresh = group.entry_result
        end_x = min(fresh['x'] + fresh['frameWidth'] // 4, fresh['frameWidth'] - 1)
        macro.swipe(fresh['x'], fresh['y'], end_x, fresh['y'], duration=0.6)
    require_match('done')
    macro.report('General overlay gesture proof passed: long press; swipe; fresh results; independent watcher')

macro.start_routine('Overlay watcher', watcher)
macro.start_routine('Gesture roundtrip', gesture_roundtrip)
