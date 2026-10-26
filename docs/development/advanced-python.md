# Advanced Python authoring

This guide describes the unreleased Advanced code foundation on the development
branch. Recent runtime and API changes still await the next combined verification
batch. It is not a statement of support in a published APK.

Use the phone's Python editor, directly or through scrcpy. The editor supplies
Python completion, argument help, diagnostics and resource suggestions. Dedicated
computer connections and IDE integration are deferred. External IDE text can be
pasted into the phone editor.

## Start directly in program.py

`program.py` is the entry point. `macro` is already available in every authored
module; no import is required for it. The entry point is already the first
routine, so simple macros need no function or launch wrapper:

```python
for _ in range(10):
    button = macro.screen.find("collect", timeout=5)
    if button is None:
        macro.report("No collect button appeared")
        break
    button.click()
    if not macro.screen.wait("collect", timeout=5):
        macro.report("The button stayed visible; ending this program")
        break
```

Before running, capture an image target in this macro and replace `"collect"`
with its resource key. Resource completion displays friendly names and inserts
the key. A display name is not automatically a resource key.

Later code snippets can run directly in `program.py`, or in helpers it calls.
Use ordinary functions to organize larger workflows and `start_routine` when
independent work should run alongside the program.

The program finishes after ten passes or an early break. Explicitly launched
watchers keep running after it finishes. Stop ends the whole run; a new Play
starts the program again. Saving code does not run it, and edits
apply on the next Play. Exposed setting values can change during an existing run.

All Python timing arguments use **seconds**. `find(..., timeout=5)` waits for an
image to appear. `screen.wait(..., timeout=5)` waits for it to **disappear**.
`macro.sleep(0.5)` is a cancellable delay. Search timeout defaults to zero: one
immediate check. `timeout=-1` explicitly waits indefinitely until success, Stop,
cancellation or an error.

## Familiar concepts from Macrorify

The concepts remain useful; Python replaces EMScript's general programming tools.
These are equivalents for authoring, not a source converter.

| Familiar operation | Macrion Python |
| --- | --- |
| `region.find(...)` | `macro.screen.find(image, region=bounds)` |
| `findMulti` | `find_multi`: several occurrences of one image |
| `findAll` / `findAny` | `find_all` / `find_any`: several different images in one picture |
| `Region.wait` | `macro.screen.wait`: disappearance |
| `Template.image(...)` and a builder | `macro.screen.template(key, ...)` |
| Reuse one cached screen picture | `with macro.screen.capture() as frame:` |
| `match.getScore()` / `getPoint()` / `getRegion()` | `match.score` / `center` / `bounds` |
| `click` and its parameters | `macro.tap(...)` or `match.click(...)` with keyword options |
| `Sys.elapsedTime()` for duration measurement | `time.monotonic()`; returned values are seconds |
| `Sys.currentTime()` | `time.time()` for wall-clock timestamps |
| `File` operations | `pathlib.Path`, `json` and ordinary Python file operations |
| `Sys.log`, `Sys.toast`, `Clipboard.copy` | `macro.report`, `macro.toast`, `macro.clipboard.copy` |
| `Sys.globalAction("back")`, `Sys.stop()` | `macro.system_action("back")`, `macro.stop_macro()` |

The comparison follows Macrorify's public
[Region](https://www.kok-emm.com/docs/reference/region),
[Template](https://www.kok-emm.com/docs/reference/template),
[Cache](https://www.kok-emm.com/docs/reference/cache) and
[Sys](https://www.kok-emm.com/docs/reference/sys) references. Macrion uses explicit
Frame ownership instead of a global cache toggle.

Lists, dictionaries, classes, functions, lambdas, exceptions and imports are normal
Python. Use `math`, `random`, `time` and other available standard-library modules
for general calculations. There is no per-macro package installer in this phase.

## Images, text and numbers

Simple image searches accept a resource key. Optional Templates keep reusable
matching settings:

```python
button = macro.screen.template("collect", similarity=0.8)
stricter_button = button.with_options(similarity=0.9)
match = macro.screen.find(stricter_button, timeout=5)
```

Templates are immutable. Their matching settings take precedence over matching
options on the search call; use a variant to change them. The search's region,
timeout and occurrence limit remain per-call choices. Image similarity defaults
to 0.7, and optional color verification is separate.

`find` returns a Match or `None`; `find_multi` returns a list, empty when absent.
`find_all` returns matches only when every requested image appears together.
`find_any` preserves input positions with `None` for missing images, or returns
`None` when all are absent. A successful list search never combines detections
from different pictures.

Text searches use literal text rather than image keys:

```python
continue_button = macro.screen.find_text("Continue", segment="auto", timeout=5)
if continue_button is not None:
    continue_button.click()
```

`read_text()` returns positioned text observations; `read_string()` joins their
text; `read_number()` returns a reading with `.text`, `.value` and `.confidence`.
A saved text/number target key can provide its region and OCR defaults. Raw
reading does not require the saved target's expected text/comparison to pass.

No text gives `None` from `read_number`. Ambiguous or invalid recognized numbers
produce a reading whose `.value` is `None`; zero remains valid. For known number
conventions, select `number_format="dot_decimal"` or `"comma_decimal"` instead of
guessing what `1,234` means. `min_confidence` and text similarity are different
controls. OCR requires the corresponding app-managed recognition model.

## One picture for dependent observations

Live Screen operations observe current pictures independently. Retain a Frame
when image, color or OCR results need to describe the same moment:

```python
with macro.screen.capture() as frame:
    button = frame.find("collect")
    color = frame.pixel(button.center) if button is not None else None
    label = frame.find_text("Ready")

if button is not None and color.is_same("#00CC00"):
    button.click()
```

Frame searches are immediate. Closing the Frame releases its pixels; returned
matches and color values remain usable. A match's position is a fixed observation,
so clicking it later does not silently re-detect or guarantee the screen is still
unchanged. Use a fresh check when another routine could have changed the screen.

`screen.capture_template("learned", region=bounds)` learns an independent image
from the current screen; `frame.capture_template(...)` uses the retained picture.
Both return a normal Template. Recapturing the name replaces its image for all
routines, including existing Templates. `screen.clear_template("learned")` frees
it and reveals any saved image it shadowed. Stop discards all learned images;
persisted assets are unchanged.

## Portable coordinates and touch

Saved image targets carry capture geometry and use the macro's reference mapping.
For authored positions, use a Layout rather than device-specific arithmetic.
For example, this fragment uses a 1280×720 landscape reference:

```python
layout = macro.screen.layout(1280, 720)
macro.tap(layout.point(640, 360))
macro.swipe(layout.point(900, 360), layout.point(300, 360), duration=0.4)
```

`macro.screen.layout()` uses the macro's saved reference. Default scaling uses
the shorter edge uniformly and centers the layout. Panel layouts can select edge
anchors, a viewport or the `fit` policy. Orientation mismatches are errors rather
than guessed rotations.

Layout outputs and detection results already use actual screen pixels. Do not
scale them again. Numeric `macro.tap(x, y)` coordinates are also actual pixels.
`Bounds` uses left/top/right/bottom, with right and bottom exclusive.

Taps and clicks support `duration`, `repeat`, `delay_before`, `delay_after` and
optional actual-pixel `jitter`. Delays apply to each repeat, including the final
after-delay. Zero repeats send no input. Use `macro.gesture(key)` for a named
recording, or `swipe_path` / `multi_swipe` with `SwipePoint` for timed finger paths.

## Add coordination only when needed

A function runs in its caller. `program.py` is the first routine; explicitly
started routines run independently alongside it. An execution group
coordinates a related sequence with other routines; it is not another function
or a separate macro. Standalone actions already receive individual Wait turns.

When another routine might change the screen, recheck after obtaining the group
turn and use that fresh result:

```python
with macro.execution_group(
    "Collect",
    entry_check=lambda: macro.screen.find("collect"),
) as group:
    if group.allowed:
        group.entry_result.click()
        macro.sleep(0.3)
```

Keep the `if group.allowed` guard: a Python context manager does not suppress its
body when a check fails. The fresh entry check runs once, not before every step.

Wait is the default group policy. `policy="cancel"` requests recovery by cancelling
ongoing groups, then waits for submitted Android work to drain. Catch
`macro.GroupCancelled` **outside** the affected `with` block to return to detection.
Cancelled steps do not resume or retry automatically. `policy="concurrent"`
permits overlapping logical work; physical gestures still take turns.

`macro.parallel(name, function, ...)` launches work owned by the current group;
that group waits for it and cancels it when cancelled. Use `start_routine` for
independent macro-owned peers. All peers must finish for normal macro completion;
finishing a routine named Main does not stop a watcher. `macro.stop_macro()` ends
the whole run and unwinds its caller, including startup code.

Conditions and managed bodies are synchronous Python functions. Macrion does not
implicitly await coroutines or run returned generators.

## Files, settings and diagnostics

Keep optional helpers in macro-owned files such as `observe.py`, imported normally
from `program.py`. Every imported helper sees the same built-in `macro`. Each Play
uses a fixed snapshot of source and assets; later saves cannot change its imports.

Declare user-facing settings in the macro and read them with
`macro.setting("battle_count")`. Later reads see newly saved user values; a value
already copied into a Python local keeps its previous value. Ordinary variables
and dictionaries hold routine progress. Explicitly save durable state under
`macro.data_dir` using Python file/JSON tools, rather than treating configuration
as a general mutable variable store.

`macro.data_dir`, `macro.log_dir` and `macro.log_file` are `pathlib.Path` values.
Data survives Stop/Play. Each run has separate logs, including bounded, flushed
console output from `print`, `macro.report` and ordinary console logging.
`macro.toast` requests a brief status message; `macro.notify` requests a system
notification. Neither replaces a saved diagnostic log.

Absence, an unreadable/ambiguous number, a rejected Android action, cancellation
and a failed capability have different outcomes. Use normal Python conditions for
documented `None`/False returns. Catch `macro.CapabilityError` selectively when a
host failure has an intentional recovery path. Unhandled errors fail the run
cleanly; broad exception handling should not turn failures into successful checks.

For complete signatures and specialist controls, open the shared Python API
definitions at `tools/vscode-macrion/typings/macrion/__init__.pyi` in this
repository. The same definitions supply phone editor help.

A composed multi-file example lives in
`core/advanced/runtime/src/test/python/fixtures/gameplay_workflow/`: `program.py`
combines the `observe.py` and `controls.py` helpers. Those fixtures use test
resources and are not an import-ready game macro.
