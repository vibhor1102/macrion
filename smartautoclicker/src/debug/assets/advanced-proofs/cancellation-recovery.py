# Controlled architecture proof. Events establish ordering without timing guesses.
# Macrion operations remain cooperative while ordinary Python retains routine state.
import threading

child_started = threading.Event()
child_finished = threading.Event()
battle_handled = threading.Event()
recovery_finished = threading.Event()
battle_finished = threading.Event()
watcher_started = threading.Event()
watcher_finished = threading.Event()

def attack_loop():
    try:
        child_started.set()
        macro.sleep(30)
        raise RuntimeError("The owned attack loop was not cancelled")
    finally:
        child_finished.set()

def battle():
    completed_battles = 1
    try:
        with macro.execution_group("Interrupted battle", policy="wait"):
            macro.parallel("Owned attack loop", attack_loop)
            macro.sleep(30)
            raise RuntimeError("Cancelled battle continued its success path")
    except macro.GroupCancelled:
        if completed_battles != 1:
            raise RuntimeError("Cancellation reset battle progress")
        macro.report("Battle cancellation handled; progress retained: 1")
        battle_handled.set()

    if not macro.wait_for(recovery_finished.is_set, timeout=10):
        raise RuntimeError("Recovery did not finish")
    macro.report("Battle resumed with retained progress")
    battle_finished.set()

def idle_watcher():
    try:
        watcher_started.set()
        macro.sleep(30)
        raise RuntimeError("Stop Macro did not end the watcher")
    finally:
        watcher_finished.set()

def recovery():
    if not macro.wait_for(child_started.is_set, timeout=10):
        raise RuntimeError("The attack child never started")
    if not macro.wait_for(watcher_started.is_set, timeout=10):
        raise RuntimeError("The independent watcher never started")

    with macro.execution_group("Screen recovery", policy="cancel", entry_check=lambda: macro.detect_image("ready")) as _macrion_group_1:
        if _macrion_group_1.allowed:
            if not child_finished.is_set():
                raise RuntimeError("Recovery overlapped the cancelled attack child")
            macro.report("Owned attack loop drained before recovery")
            macro.tap(_macrion_group_1.entry_result["x"], _macrion_group_1.entry_result["y"])
            if not macro.wait_for(lambda: macro.detect_image("done"), timeout=5):
                raise RuntimeError("Recovery tap did not reveal Done")
        else:
            raise RuntimeError("Ready was absent at recovery admission")

    recovery_finished.set()
    if not macro.wait_for(battle_handled.is_set, timeout=10):
        raise RuntimeError("The authored cancellation branch did not run")
    if not macro.wait_for(battle_finished.is_set, timeout=10):
        raise RuntimeError("The battle routine did not resume")
    if not battle_handle.join(timeout=10):
        raise RuntimeError("The resumed battle routine did not finish")
    if watcher_finished.is_set():
        raise RuntimeError("Completing the battle ended the independent watcher")
    macro.report("Recovery proof passed: progress retained; Ready -> Done; stopping watcher")
    macro.stop_macro()

macro.start_routine("Independent watcher", idle_watcher)
battle_handle = macro.start_routine("Battle", battle)
macro.start_routine("Recovery", recovery)
