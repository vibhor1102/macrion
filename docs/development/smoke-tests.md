# Macrion smoke test queue

Run the checks in a separate Gemini 4 Hydrogen thread, at most once in any rolling five-hour window. Use the run start as the timestamp. Continue codebase work while the pass runs. Record the installed commit, emulator serial, start time, and links to the report and evidence.

The main thread deploys the chosen build with `scripts/deploy-debug.py`. The testing thread follows the Macrion UI testing skill, uses disposable scenarios, and sends its report back to the main thread when finished. Keep screenshots and logs under `.gradle/emulator-qa/`. Leave the emulator open.

## Next pass

- Copy a disposable Simple scenario and a disposable Smart scenario. Confirm each copy has the requested name and retains its action. Confirm the Smart copy retains its image condition and can start and stop through the overlay.
- Capture the same static area in a new Smart draft and discard the draft. Run the saved scenario again and confirm its original image still matches.
- Export the disposable fixtures to a Macrion ZIP. Cancel an import during analysis if the prompt stays open long enough, then import the ZIP again and confirm both fixtures are restored. Verify an action and the Smart image thumbnail.
- Fold in any major paths affected by later commits. Use native export and restore when backup or persistence changes affect the archive workflow. Confirm a restored scenario still has the edited action or condition.

## Run history

| Started (UTC) | Build | Result |
| --- | --- | --- |
| 2026-11-29 07:09:12 | `fd3719c3b` | Passed Simple editing and playback, Smart image detection, and native ZIP round-trip. Evidence and report are under `.gradle/emulator-qa/tech-debt-final/`. |
