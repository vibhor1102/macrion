# The named OCR targets share this observation with the image and color leaves.
# Finding known text returns an OCR block position, not arbitrary recognized text.

def ready_condition():
    return macro.check_screen({
        'image': {'kind': 'image', 'target': 'ready'},
        'red': {'kind': 'color', 'target': 'red'},
        'start': {'kind': 'text', 'target': 'start'},
        'finish': {'kind': 'text', 'target': 'finish'},
    }, lambda found: found['image'] is not None and
        found['red'] is not None and found['start'] is not None and
        found['finish'] is None)

def done_condition():
    return macro.check_screen({
        'image': {'kind': 'image', 'target': 'done'},
        'green': {'kind': 'color', 'target': 'green'},
        'finish': {'kind': 'text', 'target': 'finish'},
        'start': {'kind': 'text', 'target': 'start'},
    }, lambda found: found['image'] is not None and
        found['green'] is not None and found['finish'] is not None and
        found['start'] is None)

def text_roundtrip():
    macro.report('Waiting for the OCR playground image, red band and START ROUND')
    while True:
        if macro.wait_for(ready_condition, timeout=2) is None:
            continue
        with macro.execution_group('Mixed text Ready entry', entry_check=ready_condition) as group:
            if not group.allowed:
                continue
            start = macro.detect_text('start')
            if start is None or macro.detect_text('finish') is not None:
                raise RuntimeError('Stored text targets did not match the Ready screen')
            if start['minSimilarity'] != 90 or start['similarity'] < 90:
                raise RuntimeError('The text result did not retain its minimum similarity')
            if macro.detect_text('start', min_similarity=80) is None:
                raise RuntimeError('The per-use minimum similarity did not match START ROUND')
            background = {'left': 0, 'top': 0, 'right': 64, 'bottom': 64}
            if macro.detect_text('start', region=background) is not None:
                raise RuntimeError('A background region unexpectedly matched START ROUND')
            fresh = group.entry_result['start']
            macro.tap(fresh['x'], fresh['y'])
        break
    if macro.wait_for(done_condition, timeout=8) is None:
        raise RuntimeError('Done, green and ROUND OVER were not detected together')
    macro.report('Mixed text proof passed: image AND color AND text; NOT text; text tap; stored defaults; overrides; fresh group result')

macro.start_routine('Image, color and text roundtrip', text_roundtrip)
