# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Representative gameplay architecture, using synthetic resources rather than a user's game."""
import json
from pathlib import Path
import threading
import controls
from observe import observe


watch_popups = macro.setting("watch_popups")
finished = threading.Event()


def popup_watcher():
    while not finished.is_set():
        if macro.screen.find("popup") is not None:
            controls.close_popup()
        macro.sleep(.01)


def play_cycle():
    layout = macro.screen.layout()
    expected = int(20 * layout.scale + .5)
    if macro.screen.template_size("unit") != (expected, expected):
        raise ValueError("Wrong unit crop: refusing to issue input")

    state_file = macro.data_dir / "state.json"
    assert isinstance(state_file, Path)
    previous = json.loads(state_file.read_text()) if state_file.exists() else {"cycles": 0}
    for _ in range(12):
        view = observe()
        if view.popup is not None:
            if watch_popups:
                # The independent watcher owns recovery. Keep observing while
                # it drains the cancelled gesture and obtains its action turn.
                macro.screen.wait("popup", timeout=1, scan_rate=100)
            else:
                controls.close_popup()
        elif view.home is not None:
            controls.start_battle()
        elif view.results is not None:
            if view.result_label is None:
                raise ValueError("Results text was not confirmed; preserving previous progress")
            if view.reward is None or view.reward.value is None:
                raise ValueError("Reward is unreadable or ambiguous; preserving previous progress")
            if not controls.return_home() or macro.screen.find("home") is None:
                raise ValueError("Battle exit was not confirmed")
            state = dict(cycles=previous["cycles"] + 1, reward=view.reward.value)
            state_file.write_text(json.dumps(state))
            report = f"Cycle {state['cycles']}: home confirmed; reward={state['reward']}"
            (macro.log_dir / "summary.txt").write_text(report)
            print(report)
            if macro.setting("copy_report"):
                if not macro.clipboard.copy(report):
                    macro.report("Report is saved; clipboard request was rejected")
            return
        elif view.units and view.ready:
            try:
                controls.deploy_units()
            except macro.GroupCancelled:
                macro.report("Deploy cancelled; returning to detection")
        else:
            macro.sleep(.01)
    raise ValueError("Workflow made no progress within its observation budget")


def play():
    try:
        play_cycle()
    finally:
        finished.set()


if watch_popups:
    macro.start_routine("Popup watcher", popup_watcher)
macro.start_routine("Battle", play)
