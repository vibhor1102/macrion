# Harmless real Python defaults: no screen input or captured targets.
# Reward points 3 gives defaults 7/7; choose 5 and replay for 9/9.
# With setting 5, edit reward's points default from 3 to 5 for defaults 11/11.

def function_parameters():
    chosen = macro.setting("reward_points")
    calls = [0]

    def choose_bonus():
        calls[0] += 1
        return chosen + 1

    # Defaults are evaluated once when this definition is executed.
    def reward(points=3, bonus=choose_bonus()):
        return points + bonus

    first = reward()
    second = reward()
    explicit = reward(points=2, bonus=1)
    macro.report(f"Chosen reward points: {chosen}")
    macro.report(f"Function parameters proof passed: defaults {first} / {second}; explicit override {explicit}; default evaluations {calls[0]}")

# Each Play executes the definition anew inside this managed routine.
macro.start_routine("Function defaults", function_parameters)
