# Image and color leaves are observed on one screen frame. Ordinary absence is
# bounded by wait_for; a queued execution group obtains a fresh observation.

def ready_condition():
    return macro.check_screen({
        'image': {'kind': 'image', 'target': 'ready'},
        'red': {'kind': 'color', 'target': 'red'},
        'green': {'kind': 'color', 'target': 'green'},
    }, lambda found: found['image'] is not None and
        found['red'] is not None and found['green'] is None)

def done_condition():
    return macro.check_screen({
        'image': {'kind': 'image', 'target': 'done'},
        'green': {'kind': 'color', 'target': 'green'},
        'red': {'kind': 'color', 'target': 'red'},
    }, lambda found: found['image'] is not None and
        found['green'] is not None and found['red'] is None)

def color_roundtrip():
    macro.report('Waiting for the color playground Ready image and red band')
    while True:
        if macro.wait_for(ready_condition, timeout=2) is None:
            continue
        with macro.execution_group('Mixed Ready entry', entry_check=ready_condition) as group:
            if not group.allowed:
                continue
            red = macro.detect_color('red')
            if red is None or macro.detect_color('green') is not None:
                raise RuntimeError('Stored color defaults did not match the Ready screen')
            x, y = red['x'], red['y']
            pixel = {'left': x, 'top': y, 'right': x + 1, 'bottom': y + 1}
            if macro.detect_color('red', threshold=5, region=pixel) is None:
                raise RuntimeError('A one-pixel color region did not match the red band')
            background = {'left': 0, 'top': 0, 'right': 1, 'bottom': 1}
            if macro.detect_color('red', region=background) is not None:
                raise RuntimeError('A background pixel unexpectedly matched red')
            fresh = group.entry_result['image']
            macro.tap(fresh['x'], fresh['y'])
        break
    if macro.wait_for(done_condition, timeout=5) is None:
        raise RuntimeError('The Done image and green band were not detected together')
    macro.report('Mixed screen proof passed: image AND color; NOT color; stored defaults; one-pixel override; fresh group result')

macro.start_routine('Image and color roundtrip', color_roundtrip)
