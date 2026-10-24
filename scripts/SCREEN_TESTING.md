# Screen layout testing

Run `macrion-screen` in a laptop terminal while inspecting Macrion on the primary
Xiaomi `haydnin` phone. The command applies 22 representative configurations of
screen size, density, cutout, text scale, and navigation. These settings affect the
whole phone; stop automation scenarios before testing.

## Setup and device selection

Python 3.10+ with curses and Android platform-tools (`adb`) are required. No pip
packages are needed. Install the command once from the repository root:

```sh
mkdir -p ~/.local/bin
ln -s "$PWD/scripts/macrion-screen" ~/.local/bin/macrion-screen
```

Ensure `~/.local/bin` is on PATH, or run `./scripts/macrion-screen` directly.
The existing local command is a symlink, so repository updates take effect on the
next invocation.

The default target is `192.168.1.170:5555`. If it is offline, the tool tries to
reconnect that endpoint and never silently chooses another connected phone.
`--device SERIAL` can select a different ADB transport for the same physical
phone, including USB. The device must report `haydnin`. On its first successful
connection, the tool binds a hash of its hardware serial under
`${XDG_STATE_HOME:-~/.local/state}/macrion-screen/primary-device.json`; a different
phone is rejected even if it has the same model. A device lock prevents competing
sessions across USB and wireless transports.

## Controls

- **Up/Down** highlights a preset; **Enter** applies all its settings and advances.
- **Home/End**, **Page Up/Down**, and **j/k** also navigate.
- The `*` identifies the applied preset. The highlight identifies the next action.
- After the 22nd preset, the highlight advances to **Finish testing**. Inspect the
  final configuration, then press Enter to reset, print completion, and exit.
  Arrows can revisit earlier presets before finishing.
- **r** resets the display and restores text/navigation preferences while keeping
  the picker open. Enter resumes at the highlighted row.
- **q** or **Ctrl+C** performs the same cleanup and exits.

Rows show approximate smallest width, logical size, cutout, text percentage, and
navigation mode. The selected row's details also show pixel resolution and dpi.
Use a terminal roughly 100 columns wide to see every column; narrower terminals
still show the selected configuration's details. Enter is disabled below 50
columns or 10 rows so a hidden preset cannot be applied.

## Representative presets

**Never add a perfect 1:1 square preset.** The user has observed a critical OS bug
on this phone: equal display width and height trigger a SystemUI crash. This is a
device safety rule, enforced both when constructing presets and before sending
an explicit `wm size` override. Near-square sizes must keep unequal dimensions.

The sequence is ordered by the shorter side in dp, then the longer side. Logical
dimensions use `pixels × 160 / density`, rounded to the nearest integer for display.
They describe the full display before system bars and cutout insets, not an app's
available window. These are category representatives, not exact device replicas.

| Configuration | Approximate dp | Cutout | Text | Navigation |
|---|---|---|---|---|
| Emulator compact 3:2 | 320×480 | native | 100% | buttons |
| Fold cover narrow | 320×854 | hole | 100% | gestures |
| Phone older 16:9 | 360×640 | native | 100% | buttons |
| Phone budget notch | 360×780 | tall | 100% | buttons |
| Phone corner camera | 360×800 | corner | 125% | gestures |
| Phone larger text | 360×800 | hole | 150% | buttons |
| Phone standard 20:9 | 360×800 | hole | 100% | gestures |
| Phone tall 21:9 | 360×840 | hole | 100% | gestures |
| Fold cover extra tall | 360×1000 | hole | 100% | gestures |
| Phone curved edges | 393×873 | waterfall | 100% | gestures |
| Phone roomy | 393×873 | hole | 100% | gestures |
| Fold cover near square | 400×440 | native | 100% | gestures |
| Fold cover short and wide | 400×640 | hole | 100% | gestures |
| Phone double cutout test | 432×960 | double | 100% | gestures |
| Phone large | 432×960 | hole | 125% | gestures |
| Phone maximum text | 432×960 | native | 200% | gestures |
| Fold inner near square | 600×660 | hole | 100% | gestures |
| Tablet compact | 600×960 | native | 100% | buttons |
| Fold inner wide | 720×960 | native | 100% | gestures |
| Tablet classic 4:3 | 768×1024 | native | 150% | buttons |
| Tablet large camera cutout | 800×1280 | hole | 100% | gestures |
| Emulator large 16:9 | 1080×1920 | native | 100% | buttons |

**Native** disables added cutout simulations; the physical centre camera hole
remains. There is no no-cutout simulation in this firmware. **Waterfall** simulates
edge insets. **Double** is a synthetic cutout stress case rather than a common
phone model. The tool checks that all five simulation overlays are available
before applying its first preset and only changes those cutout overlays.

Navigation uses Xiaomi's `force_fsg_nav_bar` preference and waits for Android's
resolved mode to match. This was verified on this phone: gestures reserve 44px at
native density and three buttons reserve 130px. System bars otherwise retain the
firmware's own styling. Text scales are 100%, 125%, 150%, and 200%, assigned to a
few presets rather than multiplying every combination.

Rotate the phone normally to test landscape. Presets preserve the physical
display's natural dimension order; the final emulator target is `1080x1920` on
this portrait-native phone, giving `1920x1080` after landscape rotation. Rotation
preferences are not changed. Foldable targets simulate geometry, not hinges,
posture, or actual cover-to-inner display switching. No CPU, RAM, network, RTL,
keyboard, or macro-execution controls are introduced. App launching is opt-in as
described below.

## Cleanup and recovery

Resolution and density **always reset to Android defaults** through `wm size reset`
and `wm density reset`. Their previous values are never saved or reapplied.
Every added cutout simulation is disabled, returning to the physical cutout.
The original text scale, Xiaomi navigation preferences, and navigation overlay
states are restored and verified. This preserves gesture-indicator visibility.
This includes Xiaomi's navigation transparency and enlarged-navigation overlays,
which may change as a side effect of switching navigation modes.

Cleanup removes simulated cutouts and restores preferences before resetting
resolution and density. It then requires three consecutive checks of native
display dimensions, density, cutout resource, live DisplayManager geometry and
SystemUI's status-bar inset, plus restored preferences, before reporting completion. When a session began
without a simulated cutout, its raw native cutout geometry is recorded for this
comparison; no previous resolution or density is saved. All cleanup paths ignore
additional interrupts while restoration is in progress, and transient ADB
connection failures receive one retry. A stale live cutout or incomplete restore
keeps the recovery file rather than reporting success.

On this phone, SystemUI has retained a 145px status-bar inset after the native
80px cutout resource was restored. A SystemUI restart cleared it; density and
rotation refreshes did not. Cleanup detects this mismatch but does not
automatically restart SystemUI, which can interrupt the current screen.

Before the first device change, only those text/navigation preferences are saved
in a per-device `*.environment.json` file in the state directory. The same baseline
is kept across all presets. Completion, q, Ctrl+C, SIGTERM, terminal hangup, and
display-preset failure all attempt cleanup. An app-only restart failure keeps the
selected display configuration and leaves the picker open for recovery or retry.
The recovery file is removed only after all
cleanup checks pass. Old files containing resolution/density snapshots are never
read and are discarded after successful cleanup.

If the phone disconnects or the process is forcibly killed, reconnect the same
phone and run:

```sh
macrion-screen --reset
# Alternate transport for the same bound phone:
macrion-screen --device SERIAL --reset
```

The next normal startup also recovers an unfinished environment before opening
the picker. Without an unfinished session, `--reset` resets resolution, density,
and cutout simulations without changing text or navigation preferences.
`--restore` remains an alias for `--reset`. Invalid recovery files are retained
and reported instead of being applied or silently overwritten.

During exit, repeated interrupts are ignored until the bounded cleanup attempt
finishes. Each ADB command has a timeout, and independent cleanup operations are
attempted even if another fails. A disconnect can prevent immediate cleanup;
the tool reports the `--reset` recovery command and retains the baseline.

## Optional app restart and accessibility cycle

Some automation apps cache the old screen resolution until restarted. To reopen
one after each preset with its accessibility service freshly enabled, provide its
exact installed package name:

```sh
macrion-screen --restart-app com.kok_emm.mobile
macrion-screen --restart-app io.github.vibhor1102.macrion
macrion-screen --restart-app io.github.vibhor1102.macrion.debug
```

The first example is Macrorify; the others are Macrion's normal and debug packages.
The app must be installed with a launcher activity and have its accessibility
service enabled already. The tool checks this before the first preset. It does
not grant accessibility to a previously disabled app.

After applying each preset's full environment, this optional mode force-stops the
target and waits for Android's accessibility manager to finish removing its
services and unbinding them. It then explicitly clears any remaining target
entries, re-enables those entries, and opens its launcher activity explicitly
only after binding is confirmed. Force-stop callbacks must finish before restoring
accessibility, otherwise they can remove a freshly restored service later.
It preserves other apps' accessibility entries, including changes made during the
session. Before opening the launcher, the tool polls Android's active service
records for up to 10 seconds, requiring a running target service, a published
binder, and a completed binding to the system process for every cycled service.
Enabled preferences or historical/dead connections alone do not qualify. If the
binding is not confirmed, the app is not opened. After launch, it also requires
three consecutive checks of enabled settings, accessibility-manager state, and
active binding before reporting success. Short and full Android component names
are compared as equivalent. On an app-only failure the display preset is kept:
press **a** to retry just the app restart, or repair accessibility manually. Exit
and **r** still perform normal display cleanup. Retry can restore the target
services remembered when this optional mode was configured even if Android has
removed them from the current enabled list.
This check confirms system binding, not completion of any app-specific
macro initialization. No app data or macro
configuration is cleared. You load and play the macro manually, then minimize the
app to return to the game. The script does not automate those actions.

Pending target service entries are recorded before disabling them and restored
on cancellation or `--reset` after a disconnect. The app is reopened only after
successful preset application; exiting or resetting does not automatically launch
it. Without `--restart-app`, no apps or accessibility services are restarted.

Timestamped restart steps and failures are appended to a per-device
`*.environment.restart.log` file in the state directory for troubleshooting.

## Preview and verification

```sh
macrion-screen --list   # Print the complete sequence without ADB
macrion-screen --demo   # Interactive preview without ADB
python3 scripts/deploy-debug.py --test-only --screen-tests
```

The focused checks use simulated ADB and real local terminal demos. They do not
change the phone or assemble/install an APK. This is laptop tooling; no APK
deployment is needed to use the updated command.
