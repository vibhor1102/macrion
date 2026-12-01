# Macrion smoke test queue

Run the checks in a separate Gemini 4 Hydrogen thread, at most once in any rolling five-hour window. Use the run start as the timestamp. Continue codebase work while the pass runs. Record the installed commit, emulator serial, start time, and links to the report and evidence.

The main thread deploys the chosen build with `scripts/deploy-debug.py`. The testing thread follows the Macrion UI testing skill, uses disposable scenarios, and sends its report back to the main thread with `t3_thread_send` in `steer` mode when finished. Keep screenshots and logs under `.gradle/emulator-qa/`. Close the emulator after each pass and reopen it for its next use. Launch with the resolved activity and `am start -W`. Use screenshots and logcat while a scenario is loaded, because a hierarchy dump can disconnect the accessibility service.

## Next pass

The `e62698ec7` pass started at 2026-12-01 10:34:09.216 UTC. Another pass is eligible after 15:34:09.216 UTC. Prioritize a fresh Smart match across rotation and the repaired Toggle Event target. The `bccdb1e72` pass verified Simple Wait persistence and playback. The `24219dc6e` pass verified native ZIP export and restore. Recheck Simple and ZIP if their paths change.

- Create a disposable Smart scenario with an inert Wait and capture a small static patch on Android Settings home using Whole screen detection. Keep the seed image clear of the toolbar, time, and status icons. Keep detection quality fixed for the capture and playback. Enable Show debug view and Generate a report from the More tab. Confirm a positive event in portrait before rotating. Return to the same portrait screen and wait for a fresh positive event. Pause playback and open Show report. Verify positive event counts and check that the Timeline opens and shows a matched event with its Wait action. The existing `TD52Smart` fixture recorded frames and zero matches at quality 936, so it is a fallback only if it can first establish a positive match. If Android exposes an end-sharing control and time permits, regrant capture and confirm that the same scenario detects the image.
- In `Smoke Toggle Destination`, check both Screen and Triggers for the saved draft from the previous pass. If it is absent, create a new trigger event with a distinct name and a timer condition. In that event, tap the chevron on the blue Actions card, then the Copy from button on the Actions list. Copy `Enable source target` from `Smoke Toggle Source`. In the repair dialog, select `Destination target`. Verify that the draft still has its name and timer. Save the action and the event if prompted, then use the save icon in the top-right of the root Scenario editor. Stop the overlay and reopen the scenario from its card. Open the named trigger, the copied action, and then the Events toggles detail. Capture the saved target name.
- Recheck the shared duration editor with a disposable copy of `Smoke Simple Wait`. Change the Wait duration, save the action and the surrounding scenario, stop the toolbar, and reopen from the scenario list. Verify the changed duration and playback returning to idle. In the Smart checks, use the same duration field when adding the inert Wait or setting the timer for the Toggle Event draft.
- If archive code changed, copy a disposable Smart scenario with an image condition, then export and restore the copy. If the Android picker supports rotation, rotate while selecting an export destination and verify Macrion uses the original scenario selection. In the save picker, dismiss the keyboard and re-read the current Save button bounds before tapping. Confirm export completion and a readable archive in Downloads before deleting the disposable copy. This verifies that Macrion successfully copied the completed archive from cache to the selected document. After restoring it, check the thumbnail in the scenario list and editor. If timing permits, cancel a separate import during analysis and confirm its disposable scenario was never added.

### Prepare the Toggle Event and Simple Wait fixtures

The backup module keeps the JSON entries under [smoke-toggle-repair](../../feature/backup/src/test/resources/smoke-toggle-repair). Package them from the repository root after the assigned QA emulator is running.

```sh
qa_dir="$PWD/.gradle/emulator-qa/smoke-fixtures"
mkdir -p "$qa_dir"
(
    cd feature/backup/src/test/resources/smoke-toggle-repair &&
    python3 -m zipfile -c "$qa_dir/smoke-toggle-repair.macrion.zip" macrion-manifest.macrion.json 42 43 dumb-44
)
adb -s emulator-5554 push "$qa_dir/smoke-toggle-repair.macrion.zip" /sdcard/Download/
```

Import that ZIP through Macrion’s Android file picker and confirm all three scenarios appear. The two Smart scenarios use timer conditions and start with their events disabled. The Simple scenario contains one two-second Wait. Reuse an existing copy only if it still has the named action and events.

### Follow-up checks

Use these only when they help diagnose a failure in the main paths or fit a later pass.

- In a disposable Smart scenario, edit an image event with a saved condition and add a second image condition. Use the event editor’s Try button before saving. On the screen where the pictures were captured, confirm both condition results appear and the event can run its inert Wait action. Exit Try and discard the changes.
- If the Smart event already has two inert actions, reorder them, save from the event and root scenario editors, then reopen and verify the order.
- If the pass already opens a disposable multi-touch gesture, add a third stroke and verify it is selected. Delete it and confirm the adjacent stroke is selected. Edit a stroke's position, return from the picker, and confirm the other stroke kept its position. Discard the test edit before playback.
- If checking multi-touch playback, put two strokes with different end times on inert areas of a disposable screen. Give the earlier stroke a wait that ends after the second stroke lifts. Verify one combined dispatch and that the next action starts only after the remaining wait.
- If checking gesture recording on a disposable scenario, rotate or resize the display during an unfinished recording. Verify the editor returns to its controls without adding an action, then record a new gesture.

- If the source has two disposable events linked by a Toggle Event action, copy both at once and verify the action targets the corresponding event in the destination.
- Copy an image-based event or condition from one disposable Smart scenario into another. Confirm Copy is enabled after selecting an item. Reopen the destination and verify its thumbnail has pixels. Delete the copied event, save, and confirm the source scenario still displays and matches its image.
- If the copy review already shows several missing references on one item, fix two and check that the second repair leaves the first in place.
- With a disposable overlay and a non-default toolbar scale, tuck the toolbar and drag it to the visible dismissal target. Verify it follows the finger and stops the scenario when released over the target. Restore the original scale afterward.
- With two disposable Smart scenarios and capture active, use the toolbar switcher while paused. Confirm the selected scenario replaces the first and runs when Play is pressed, with no new capture prompt.
- Capture the same static area in a disposable draft and discard it. Reopen and run the saved Smart scenario to confirm its original image still matches. Capture the result on the same screen used for the saved condition.
- If time permits during Smart editor testing, start dragging a location handle in a disposable action preview and cancel with a second finger or a display change. Confirm the preview returns to the saved position, then verify a single-finger release still applies a move.

## Checks on 52d496ba4

- Create a disposable Simple scenario with a Wait action and a disposable Smart scenario with an image condition and a Wait action. Reopen both, then copy them and verify their names and contents. Confirm the Smart copy can start and stop through the overlay.
- Capture the same static area in a new Smart draft and discard the draft. Run the saved scenario again and confirm its original image still matches.
- Export the disposable fixtures to a Macrion ZIP. Cancel an import during analysis if the prompt stays open long enough, then import the ZIP again and confirm both fixtures are restored. Verify an action and the Smart image thumbnail.

## Run history

| Started (UTC) | Build | Result |
| --- | --- | --- |
| 2026-11-29 07:09:12 | `fd3719c3b` | Passed Simple editing and playback, Smart image detection, and native ZIP round-trip. Evidence and report are under `.gradle/emulator-qa/tech-debt-final/`. |
| 2026-11-29 12:09:39 | `52d496ba4` | Passed creation, copying, Smart overlay playback, and native ZIP restore on `emulator-5554`. Draft discard was confirmed, but the follow-up image match was interrupted by the system UI. Import analysis finished before cancellation could be exercised. Restore evidence shows the event and its action and condition counts. The actual thumbnail is still queued for inspection. Report and evidence are under `.gradle/emulator-qa/tech-debt-52d496ba4/`. |
| 2026-11-29 17:09:57 | `5ebe5ea1d` | Verified two strokes in a copied Simple multi-touch action and two Smart detection start/stop cycles with a saved condition bitmap loaded. Android did not expose an end-sharing control in the notification shade. Draft discard and the ZIP round-trip were not exercised. Report and evidence are under `.gradle/emulator-qa/tech-debt-5ebe5ea1d/`. |
| 2026-11-29 22:10:19 | `f905bf2e5` | Verified a Smart copy with visible thumbnail pixels and a loaded Smart toolbar. The Android save picker remained open, the launcher stayed in portrait, and the Simple test taps landed outside the Play button. The run did not establish ZIP restore, detection across rotation, or Simple playback. Hydrogen closed `emulator-5554`. Report and evidence are under `.gradle/emulator-qa/tech-debt-f905bf2e5/`. |
| 2026-11-30 04:50:24 | `cff2286fa` | Passed Simple playback and native ZIP export and restore with visible image pixels. Confirmed a Smart match before rotation and actual display rotation with the toolbar active. Editor copying, draft discard, and detection after rotation remain queued. Hydrogen shut down `emulator-5554` and the main thread verified the disconnect. Report and evidence are under `.gradle/emulator-qa/tech-debt-cff2286fa/`. |
| 2026-11-30 09:56:32 | `3a3834f26` | Passed native ZIP export after picker rotation and restored an image thumbnail with visible pixels. Copied and reopened a Smart image event, verified its thumbnail, and deleted the copy. Simple reached Play, with completion unverified. Toggle repair, detection across rotation, and scaled toolbar dismissal remain queued. Hydrogen closed `emulator-5554`. Report and evidence are under `.gradle/emulator-qa/tech-debt-3a3834f26/`. |
| 2026-11-30 15:01:19.949 | `24219dc6e` | Exported and restored a native ZIP. The Smart toolbar stayed active through actual portrait, landscape, and portrait rotation on Android Settings. The pass did not confirm a match after rotation, inspect the debug report, or reach Simple playback. The Toggle Event copy picker had no source action. An early hierarchy dump disconnected accessibility, and Hydrogen recovered before continuing. Hydrogen closed `emulator-5554` and the main thread verified the disconnect. Report and evidence are under `.gradle/emulator-qa/tech-debt-24219dc6e/`. |
| 2026-11-30 20:01:35.360 | `d1919e8ed` | Imported the fixture ZIP. The Toggle Event repair accepted the new target, preserved the draft name and timer, and saved the action. The reopened action card was visible, and the target name inside it remains unverified. Smart playback stayed active through rotation. The live overlay displayed a positive event in both portrait screenshots and was blank in landscape. The portrait screenshots show the same count and timing, so they do not establish an independent new match. The post-rotation log reported a search area shorter than the template. The completed report was unverified. Simple playback returned to idle. The screenshot labeled as the reopened Wait shows a Click dialog, so the edited Wait duration remains unverified. Hydrogen shut down `emulator-5554` and the main thread verified the disconnect. Report and evidence are under `.gradle/emulator-qa/tech-debt-d1919e8ed/`. |
| 2026-12-01 04:40:05.402 | `bccdb1e72` | Verified a Simple Wait edit from two to three seconds, reopening, and playback to idle. Smart playback survived rotation and produced a report with 4,905 frames, with zero events fulfilled at quality 936. The previously edited Toggle Event fixture was absent and the saved replacement target remains unverified. Hydrogen shut down `emulator-5554` and the main thread confirmed it disconnected. See the [report](../../.gradle/emulator-qa/tech-debt-bccdb1e72/REPORT.md). |
| 2026-12-01 10:34:09.216 | `e62698ec7` | Running in a separate Hydrogen thread on `emulator-5554`. Focus is a fresh Smart match across rotation and the saved Toggle Event target. |
