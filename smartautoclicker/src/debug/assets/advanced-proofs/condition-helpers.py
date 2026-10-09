# One composed gameplay specimen for the internal architecture alpha.
# Events establish cancellation ordering; waits keep every failure bounded.
import threading

child_started = threading.Event()
child_finished = threading.Event()
recovery_finished = threading.Event()
battle_finished = threading.Event()
watcher_started = threading.Event()
watcher_finished = threading.Event()

def ready_condition():
    return macro.check_screen({'image': {'kind': 'image', 'target': 'ready'}, 'red': {'kind': 'color', 'target': 'red'}, 'start': {'kind': 'text', 'target': 'start'}, 'finish': {'kind': 'text', 'target': 'finish'}}, lambda found: found['image'] and found['red'] and found['start'] and not found['finish'])

def done_condition():
    return macro.check_screen({'image': {'kind': 'image', 'target': 'done'}, 'green': {'kind': 'color', 'target': 'green'}, 'finish': {'kind': 'text', 'target': 'finish'}, 'start': {'kind': 'text', 'target': 'start'}}, lambda found: found['image'] and found['green'] and found['finish'] and not found['start'])

def child_has_started():
    return child_started.is_set()

def watcher_has_started():
    return watcher_started.is_set()

def recovery_is_finished():
    return recovery_finished.is_set()

def battle_is_finished():
    return battle_finished.is_set()

def attack_loop():
    try:
        child_started.set()
        macro.sleep(30)
        raise RuntimeError('The owned attack loop was not cancelled')
    finally:
        child_finished.set()

def battle():
    completed = 1
    macro.report('Completed rounds: 1; waiting for Ready')
    if macro.wait_for(ready_condition, timeout=5) is None:
        raise RuntimeError('Ready image, red band and START ROUND were not detected together')
    try:
        with macro.execution_group('Interrupted round', policy='wait', entry_check=ready_condition) as group:
            if group.allowed:
                macro.parallel('Owned attack loop', attack_loop)
                macro.sleep(30)
                raise RuntimeError('The interrupted round continued its success path')
            else:
                raise RuntimeError('Ready was absent at battle admission')
    except macro.GroupCancelled:
        if completed != 1:
            raise RuntimeError('Cancellation reset completed round progress')
        macro.report('Cancellation handled; completed rounds retained: 1')

    if not macro.wait_for(recovery_is_finished, timeout=10):
        raise RuntimeError('Recovery did not release the battle routine')
    completed += 1
    macro.report(f'Completed rounds: {completed}; recovered Ready -> Done')
    battle_finished.set()

def idle_watcher():
    try:
        watcher_started.set()
        macro.sleep(30)
        raise RuntimeError('Stop Macro did not end the independent watcher')
    finally:
        watcher_finished.set()

def recovery():
    if not macro.wait_for(child_has_started, timeout=10):
        raise RuntimeError('The owned attack loop never started')
    if not macro.wait_for(watcher_has_started, timeout=10):
        raise RuntimeError('The independent watcher never started')

    with macro.execution_group('Screen recovery', policy='cancel', entry_check=ready_condition) as group:
        if group.allowed:
            if not child_finished.is_set():
                raise RuntimeError('Recovery overlapped the cancelled attack child')
            macro.report('Owned attack loop drained before recovery')
            macro.tap(group.entry_result['start']['x'], group.entry_result['start']['y'])
            if macro.wait_for(done_condition, timeout=5) is None:
                raise RuntimeError('Done image, green band and ROUND OVER were not detected together')
        else:
            raise RuntimeError('Ready was absent at recovery admission')

    recovery_finished.set()
    if not macro.wait_for(battle_is_finished, timeout=10):
        raise RuntimeError('The battle routine did not resume with retained progress')
    if not battle_handle.join(timeout=10):
        raise RuntimeError('The resumed battle routine did not finish')
    if watcher_finished.is_set():
        raise RuntimeError('Completing the battle ended the independent watcher')
    macro.report('Condition helpers proof passed: progress 1 -> 2; owned child drained; image + color + text; fresh recovery tap; stopping watcher')
    macro.stop_macro()

macro.start_routine('Independent watcher', idle_watcher)
battle_handle = macro.start_routine('Battle', battle)
macro.start_routine('Recovery', recovery)
