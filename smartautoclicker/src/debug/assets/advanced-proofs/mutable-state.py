# Harmless mutable state: ordinary Python, no screen input or captured targets.
# Reward points 3 gives total 10; choose 5 and replay for 12.
# In Structure, change update_rewards' first item assignment from 4 to 6 for +2.

def update_rewards(state, points):
    state["rounds"][0]["points"] = 4
    state["rounds"][1]["points"] += points
    state["bonus"] += 1
    return state["rounds"][0]["points"] + state["rounds"][1]["points"] + state["bonus"]

def mutable_state():
    state = {"rounds": [{"points": 1}, {"points": 2}], "bonus": 0}
    chosen = macro.setting("reward_points")
    shared = [2]
    alias = shared
    shared += [chosen]
    total = update_rewards(state, chosen)
    completed = 0
    for reward in state["rounds"]:
        completed += 1
    macro.report(f"Nested reward state: {state}")
    macro.report(f"In-place list alias retained: {alias is shared}; values: {alias}")
    macro.report(f"Mutable state proof passed: {completed} rounds; total points: {total}; shared list last: {alias[-1]}")

# No watcher is needed: completing this peer completes the whole macro.
macro.start_routine("Mutable rewards", mutable_state)
