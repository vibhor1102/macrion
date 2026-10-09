# Only the harmless gesture playground's owned patterns trigger screen input.
# Change Tap offset from 8 to 16, reset the playground and replay to compare.

def search_timeout():
    return macro.setting("search_seconds")

def settle_delay():
    return macro.setting("settle_seconds") + 0.0

def operation_values():
    offset = macro.setting("tap_offset")
    timeout = search_timeout()
    macro.report(f"Operation values: tap offset {offset} pixels")
    ready = macro.wait_for(lambda: macro.detect_image("ready"), timeout=timeout)
    if ready is None:
        raise RuntimeError("Ready was not detected within the selected search timeout")
    macro.sleep(settle_delay())

    with macro.execution_group("Offset long press", entry_check=lambda: macro.detect_image("ready")) as group:
        if group.allowed:
            macro.tap(group.entry_result["x"] + offset, group.entry_result["y"], duration=macro.setting("hold_seconds") + 0.0)
            macro.report("Fresh Ready long press completed")
        else:
            raise RuntimeError("Ready disappeared before the offset long press")

    held = macro.wait_for(lambda: macro.detect_image("held"), timeout=macro.setting("search_seconds"))
    if held is None:
        raise RuntimeError("Held was not detected within the selected search timeout")

    with macro.execution_group("Computed swipe", entry_check=lambda: macro.detect_image("held")) as group:
        if group.allowed:
            macro.swipe(group.entry_result["x"], group.entry_result["y"], group.entry_result["x"] + group.entry_result["frameWidth"] // 4, group.entry_result["y"], duration=macro.setting("swipe_seconds") * 1.0)
            macro.report("Fresh Held swipe completed")
        else:
            raise RuntimeError("Held disappeared before the computed swipe")

    done = macro.wait_for(lambda: macro.detect_image("done"), timeout=search_timeout())
    if done is None:
        raise RuntimeError("Done was not detected within the selected search timeout")
    macro.report(f"Operation values proof passed: offset {offset}; bounded waits; derived delay; fresh long press and swipe")

# No watcher is needed: completing this peer completes the whole macro.
macro.start_routine("Operation values roundtrip", operation_values)
