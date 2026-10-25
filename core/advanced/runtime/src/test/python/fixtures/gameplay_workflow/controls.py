# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Screen sequences always re-observe after obtaining their execution turn."""
from observe import observe


def home_now():
    view = observe()
    return view.home if view.popup is None else None


def start_battle():
    with macro.execution_group("Start", entry_check=home_now) as group:
        if group.entry_result is None:
            macro.report("Start skipped: the earlier observation is stale")
            return False
        return group.entry_result.click(delay_after=0)


def close_popup():
    with macro.execution_group("Recovery", policy="cancel", entry_check=lambda: observe().popup) as group:
        return group.entry_result.click(delay_after=0) if group.entry_result is not None else False


def battle_now():
    view = observe()
    return view if view.units and view.ready and view.popup is None and view.home is None and view.results is None else None


def deploy_units():
    with macro.execution_group("Deploy", entry_check=battle_now) as group:
        view = group.entry_result
        if view is None:
            return False
        # Ordinary imported helpers and owned parallel work share the macro.
        macro.parallel("Telemetry", lambda: macro.report(f"Deploying {len(view.units)} units"))
        for unit in view.units:
            unit.click(delay_after=0)
            macro.tap(view.layout.point(640, 300), delay_after=0)
        return True


def return_home():
    def results_now():
        view = observe()
        return view.results if view.popup is None and view.result_label is not None else None

    with macro.execution_group("Return", entry_check=results_now) as group:
        if group.entry_result is None:
            return False
        return macro.screen.click("return_home", delay_after=0) is not None
