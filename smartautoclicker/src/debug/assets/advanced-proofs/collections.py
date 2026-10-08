# Harmless ordinary Python collections: no screen input or captured targets.
# Change First's points from 2 to 4 in Structure, then save and replay for 11.
routes = [{"name": "First", "points": 2}, {"name": "Second", "points": 3}, {"name": "Third", "points": 4}]
positions = {"First": (10, 20), "Second": (30, 40), "Third": (50, 60)}
multipliers = (2, 1)

def route_points(route):
    return route["points"] * multipliers[-1]

def collection_routes():
    # A dictionary iterates over its keys in their authored insertion order.
    for name in positions:
        position = positions[name]
        macro.report(f"Named position {name}: {position[0]}, {position[1]}")

    completed = 0
    total = 0
    for route in routes:
        name = route["name"]
        position = positions[name]
        points = route_points(route)
        macro.sleep(0.15)
        completed = completed + 1
        total = total + points
        macro.report(f"Route {name}: {points} points at {position[0]}, {position[1]}")

    macro.report(f"Collections proof passed: {completed} routes; total points: {total}")

# A finished peer ends itself; the macro completes when all owned work finishes.
macro.start_routine("Collection routes", collection_routes)
