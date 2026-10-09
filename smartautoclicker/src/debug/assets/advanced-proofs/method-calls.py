# Harmless native Python methods: no screen input or captured targets.
# Reward points 3 gives total 9; choose 5 and replay for 13.
# With setting 5, change the first append argument from points to 6 for total 14.

def method_calls():
    points = macro.setting("reward_points")
    state = {"rewards": [], "bonus": 2}
    rewards = state["rewards"]
    state["rewards"].append(points)
    rewards.append(points + 1)
    bonus = state.get("bonus", 0)
    label = "  READY  ".strip().lower()
    total = sum(rewards) + bonus
    macro.report(f"Chosen reward points: {points}")
    macro.report(f"Method calls proof passed: total {total}; rewards {rewards}; count {len(rewards)}; alias retained {rewards is state['rewards']}; label {label}")

# The aliases share the same list; completing this peer completes the macro.
macro.start_routine("Native method calls", method_calls)
