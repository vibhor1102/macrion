# The controlled canvas moves Ready from left to right after its first tap.
# "captured" initially holds the same generated pattern. Replace it through
# Capture target while stopped to test an actual screenshot crop as well.

def require_match(target, region=None):
    observed = macro.wait_for(lambda: macro.detect_image(target, region=region), timeout=5)
    if observed is None:
        raise RuntimeError(f"{target} was not detected in its expected search area")
    return observed

def moving_roundtrip():
    initial = require_match('ready')
    width = initial['frameWidth']
    height = initial['frameHeight']
    left = {'left': 0, 'top': 0, 'right': width // 2, 'bottom': height}
    right = {'left': width // 2, 'top': 0, 'right': width, 'bottom': height}

    # The stored Ready default covers the left half. A per-use right-half
    # override must report absence instead of silently searching the default.
    if macro.detect_image('ready', region=right) is not None:
        raise RuntimeError('The right-half override searched the left-side target')
    require_match('captured', region=left)
    macro.report('Stored default and per-use region override passed')

    with macro.execution_group('Move the captured target', entry_check=lambda: macro.detect_image('captured', region=left)) as group:
        if not group.allowed:
            raise RuntimeError('The captured target disappeared before its first tap')
        fresh = group.entry_result
        macro.tap(fresh['x'], fresh['y'])

    moved = require_match('captured', region=right)
    if moved['x'] <= initial['x']:
        raise RuntimeError('The cropped target was not found at its new position')

    matches = macro.wait_for(lambda: macro.check_images({
        'old': {'target': 'ready'},
        'new': {'target': 'ready', 'region': right},
        'crop': {'target': 'captured', 'region': right},
    }, lambda found: found['old'] is None and found['new'] is not None and found['crop'] is not None), timeout=5)
    if matches is None:
        raise RuntimeError('The stored default, override and crop did not agree on one frame')
    macro.report('Moving crop and same-frame region checks passed')

    with macro.execution_group('Finish the moving target', entry_check=lambda: macro.detect_image('captured', region=right)) as group:
        if not group.allowed:
            raise RuntimeError('The moved target disappeared before its final tap')
        fresh = group.entry_result
        macro.tap(fresh['x'], fresh['y'])
    require_match('done', region=right)
    macro.report('Moving image proof passed: natural crop; defaults; overrides; shared frame; fresh taps')

macro.start_routine('Moving image roundtrip', moving_roundtrip)
