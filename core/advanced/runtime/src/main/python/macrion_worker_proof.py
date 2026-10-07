# Copyright (C) 2026 Vibhor Goel
# SPDX-License-Identifier: GPL-3.0-or-later

"""Trusted samples for the private Android worker lifecycle proof.

This module does not accept source text or provide the future macro API.
"""


class BattleProgress:
    def __init__(self):
        self.results = []

    def record(self, battle, reward):
        self.results.append({"battle": battle, "reward": reward})


def reward_for(battle):
    return battle * 2


def run_sample(program, output):
    if program == "completed":
        progress = BattleProgress()
        reward = lambda battle: reward_for(battle)
        for battle in range(1, 4):
            progress.record(battle, reward(battle))
            output.write(f"Battle {battle}: reward {progress.results[-1]['reward']}")
        total = sum(result["reward"] for result in progress.results)
        output.write(f"Completed {len(progress.results)} battles; total reward {total}")
    elif program == "stuck":
        output.write("Entering an intentional CPU loop. Stop should terminate only the worker.")
        # Deliberately does not poll cancellation or invoke the Android callback.
        while True:
            pass
    elif program == "error":
        output.write("Raising an intentional Python error for diagnostic containment.")
        raise ValueError("Intentional worker proof error")
    else:
        raise ValueError(f"Unknown proof sample: {program}")
