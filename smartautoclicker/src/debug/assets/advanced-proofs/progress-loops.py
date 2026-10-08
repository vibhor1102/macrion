# Harmless progress proof: no screen input, gestures or captured targets.
# Managed routines cooperate; ordinary Python locals retain the round count.
import threading

interruption_ready = threading.Event()
child_started = threading.Event()
child_finished = threading.Event()
cancellation_handled = threading.Event()
recovery_finished = threading.Event()
battle_finished = threading.Event()

def unexpected_evaluation():
    raise RuntimeError("Boolean short-circuit evaluated the unused branch")

def round_points():
    points = 0
    for step in range(1, 7):
        if step == 2:
            continue
        if step == 5:
            break
        points = points + step
    return points

def interrupted_child():
    try:
        child_started.set()
        if macro.wait_for(lambda: False, timeout=10) is None:
            raise RuntimeError("The owned child was not cancelled")
    finally:
        child_finished.set()

def battle():
    completed = 0
    interrupted = False
    if not (True or unexpected_evaluation()) or (False and unexpected_evaluation()):
        raise RuntimeError("Boolean short-circuit produced an incorrect result")
    macro.report("Progress proof started: default 3 rounds; change Round limit to 5 during the run if desired")

    while completed < macro.setting("round_limit"):
        try:
            with macro.execution_group("One round", policy="wait"):
                if completed == 1 and not interrupted:
                    interrupted = True
                    macro.parallel("Interrupted round child", interrupted_child)
                    interruption_ready.set()
                    if macro.wait_for(lambda: False, timeout=10) is None:
                        raise RuntimeError("Recovery did not cancel the interrupted round")

                points = round_points()
                if points != 8:
                    raise RuntimeError("Range, Break, Continue or helper Return produced incorrect points")
                delay = macro.setting("round_delay")
                if delay < 0 or delay > 5:
                    raise RuntimeError("For this proof, Round delay must be between 0 and 5 seconds")
                macro.report(f"Round {completed + 1}: captured delay {delay} seconds")
                macro.sleep(delay)
                completed = completed + 1
                macro.report(f"Completed rounds: {completed}; helper points: {points}")
        except macro.GroupCancelled:
            if completed != 1 or not interrupted:
                raise RuntimeError("Cancellation lost the earlier completed round")
            macro.report("Cancellation handled; completed rounds retained: 1")
            cancellation_handled.set()
            if not macro.wait_for(recovery_finished.is_set, timeout=10):
                raise RuntimeError("Recovery did not release the battle routine")
            continue

    macro.report(f"Battle complete: {completed} rounds")
    battle_finished.set()

def recovery():
    if not macro.wait_for(lambda: interruption_ready.is_set() or battle_finished.is_set(), timeout=180):
        raise RuntimeError("The battle did not become ready for recovery or finish")

    if interruption_ready.is_set():
        if not macro.wait_for(child_started.is_set, timeout=10):
            raise RuntimeError("The interrupted round child never started")
        with macro.execution_group("One planned recovery", policy="cancel"):
            if not child_finished.is_set():
                raise RuntimeError("Recovery overlapped the cancelled child")
            macro.report("Recovery ran after the cancelled group and owned child finished")
        recovery_finished.set()
        if not macro.wait_for(cancellation_handled.is_set, timeout=10):
            raise RuntimeError("The battle did not handle cancellation")
    else:
        macro.report("Recovery skipped: the chosen limit ended the battle before round 2")

    if not macro.wait_for(battle_finished.is_set, timeout=180):
        raise RuntimeError("The resumed battle did not finish")
    if not battle_handle.join(timeout=10):
        raise RuntimeError("The battle routine did not finish after its final report")
    macro.report("Progress and loops proof passed; stopping the macro")
    macro.stop_macro()

battle_handle = macro.start_routine("Counted battle", battle)
macro.start_routine("Planned recovery", recovery)
