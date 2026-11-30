# Macrion smoke test queue

Run the checks in a separate Gemini 4 Hydrogen thread, at most once in any rolling five-hour window. Use the run start as the timestamp. Continue codebase work while the pass runs. Record the installed commit, emulator serial, start time, and links to the report and evidence.

The main thread deploys the chosen build with `scripts/deploy-debug.py`. The testing thread follows the Macrion UI testing skill, uses disposable scenarios, and sends its report back to the main thread with `t3_thread_send` in `steer` mode when finished. Keep screenshots and logs under `.gradle/emulator-qa/`. Close the emulator after each pass and reopen it for its next use.

## Next pass

The pass on `24219dc6e` is in progress. The next separate pass is eligible after 2026-11-30 20:01:19.949 UTC. Run the first three paths in order, then check Simple playback if time permits. The previous pass verified Smart image event copy and native export and restore after rotating the Android picker.

- In a new disposable Smart event with an unsaved name and condition, copy a Toggle Event action targeting another scenario. Choose a replacement target, confirm the copy, and verify the containing draft still has its unsaved name and condition. Reopen the saved action and verify the repaired target. If time permits, rotate before confirming the target and check that the choice persists.
- Start Smart detection and stop playback. If the device presents a permission or accessibility troubleshooting dialog during launch and supports rotation there, rotate it before continuing and confirm the original scenario launches once. Rotate on a screen that supports landscape, confirm the display changes orientation, and verify detection still runs after returning to portrait. Stop Smart playback and open the completed debug report to confirm it shows the detected event. If Android exposes an end-sharing control, use it, then grant capture again from the toolbar and confirm the same Smart scenario detects the saved image.
- Copy a disposable Smart scenario with an image condition, then export and restore the copy. If the Android picker supports rotation, rotate while selecting an export destination and verify Macrion uses the original scenario selection. In the save picker, dismiss the keyboard and re-read the current Save button bounds before tapping. Confirm export completion and a readable archive in Downloads before deleting the disposable copy. This verifies that Macrion successfully copied the completed archive from cache to the selected document. After restoring it, check the thumbnail in the scenario list and editor. If timing permits, cancel a separate import during analysis and confirm its disposable scenario was never added.
- Start and stop `Final QA Simple` or another disposable Simple scenario through the floating toolbar. On a disposable copy, edit and save the Wait action in the full editor, then reopen it and confirm the change. Expand the scenario card and locate Play on that expanded card before tapping it. Confirm the Wait finishes.

### Follow-up checks

Use these only when they help diagnose a failure in the main paths or fit a later pass.

- If the source has two disposable events linked by a Toggle Event action, copy both at once and verify the action targets the corresponding event in the destination.
- Copy an image-based event or condition from one disposable Smart scenario into another. Confirm Copy is enabled after selecting an item. Reopen the destination and verify its thumbnail has pixels. Delete the copied event, save, and confirm the source scenario still displays and matches its image.
- With a disposable overlay and a non-default toolbar scale, tuck the toolbar and drag it to the visible dismissal target. Verify it follows the finger and stops the scenario when released over the target. Restore the original scale afterward.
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
| 2026-11-30 15:01:19.949 | `24219dc6e` | Hydrogen started on `emulator-5554` after the default performance-mode deployment and ART verification. Evidence will be recorded under `.gradle/emulator-qa/tech-debt-24219dc6e/`. |
