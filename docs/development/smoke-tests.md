# Macrion smoke test queue

Run the checks in a separate Gemini 4 Hydrogen thread, at most once in any rolling five-hour window. Use the run start as the timestamp. Continue codebase work while the pass runs. Record the installed commit, emulator serial, start time, and links to the report and evidence.

The main thread deploys the chosen build with `scripts/deploy-debug.py`. The testing thread follows the Macrion UI testing skill, uses disposable scenarios, and sends its report back to the main thread with `t3_thread_send` in `steer` mode when finished. Keep screenshots and logs under `.gradle/emulator-qa/`. Close the emulator after each pass and reopen it for its next use.

## Next pass

Run these checks on a build that includes the capture recovery, scenario startup, and backup image restore changes.

- Start and stop a disposable Simple scenario through the floating toolbar. Reopen it and verify the saved actions are present.
- Start Smart detection and stop playback. Rotate the emulator and confirm detection still runs when it returns to the original orientation. If Android exposes an end-sharing control, use it, then grant capture again from the toolbar and confirm the same Smart scenario detects the saved image.
- Capture the same static area in a disposable draft and discard it. Reopen and run the saved Smart scenario to confirm its original image still matches. Capture the result on the same screen used for the saved condition.
- Copy a disposable Smart scenario with an image condition, then export and restore the copy. Confirm its condition thumbnail appears when expanded in the scenario list and reopened in the editor. If timing permits, cancel a separate import during analysis and confirm its disposable scenario was never added.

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
| 2026-11-29 22:10:19 | `f905bf2e5` | Hydrogen is testing on `emulator-5554`, starting with the native ZIP round-trip. Evidence will be under `.gradle/emulator-qa/tech-debt-f905bf2e5/`. |
