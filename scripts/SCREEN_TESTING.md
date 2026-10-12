# Screen layout testing

Run `macrion-screen` in a laptop terminal while inspecting Macrion on an ADB-connected
phone, tablet, or emulator. This changes the target device's main display resolution
and density through Android's `wm` commands. It affects the whole device, so stop
running automation scenarios before changing screen sizes.

## Setup

Python 3.10+ with curses and Android platform-tools (`adb`) are required. No pip
packages are needed. From the repository root, install the command once:

```sh
mkdir -p ~/.local/bin
ln -s "$PWD/scripts/macrion-screen" ~/.local/bin/macrion-screen
```

Ensure `~/.local/bin` is on your PATH. You can also run `./scripts/macrion-screen`
directly. USB debugging must be authorized; for emulators, start the emulator first.
For wireless debugging, pair/connect the phone using ADB as usual.

## Controls

- **Up/Down** highlights any preset. The device changes only when you press Enter.
- **Enter** applies the highlighted preset and advances the highlight to the next
  row. Repeated Enter presses traverse the complete list and wrap to the beginning.
- **Home/End**, **Page Up/Down**, and **j/k** also navigate.
- **r** restores the settings captured when the session opened and keeps the picker
  open. The highlighted row stays ready for the next test.
- **q** or **Ctrl+C** exits and restores those starting settings, including existing
  overrides. The `*` marker identifies the currently applied preset.

The list is ordered by approximate smallest width in density-independent pixels
(dp), then by the longest side: `pixels × 160 / density`. It covers compact
emulators, phone ratios from 16:9 to 21:9, roomier phones, 4:3/16:9/16:10 tablets,
and a desktop emulator layout. Equal-width screens run from shorter to taller.
The native display is restored with **r**, outside the preset cycle.

These are representative layout targets, not exact models. The displayed dp values
are rounded down and describe the full display; app content space also depends on
system bars, cutouts, windowing, and orientation. Android uses dp for screen layout
qualifiers ([Android documentation](https://developer.android.com/develop/ui/views/layout/responsive-adaptive-design-with-views)).
You can rotate the device normally to inspect landscape layouts. The utility does
not change rotation settings, launch apps, or execute scenarios.

The overrides approximate layout space; they do not reproduce another device's
hardware, Android version, cutouts, or foldable features. Large tablet presets on a
phone can make controls very small. Keep the laptop terminal available to restore.

## Device selection and recovery

With one online device, selection is automatic. With several, an arrow-key device
picker appears. With none, the utility attempts the configured development phone
at `192.168.1.170:5555`. An explicit target is optional:

```sh
macrion-screen --device emulator-5554
macrion-screen --device 192.168.1.170:5555
macrion-screen --list       # Print presets; no ADB access
macrion-screen --demo       # Try the interactive picker; no ADB access
macrion-screen --restore    # Recover after a failed/disconnected session
```

Before the first change, the original settings are saved under
`${XDG_STATE_HOME:-~/.local/state}/macrion-screen/`. A per-device lock prevents two
pickers from competing. An unfinished journal is recovered on the next startup
before a new session begins. On a disconnect, reconnect the **same physical device**
and run `macrion-screen --restore`; use `--device SERIAL --restore` if necessary.
The journal uses `ro.serialno` to follow devices across USB/wireless connections;
devices without that property need the same ADB serial for recovery.

Ctrl+C during application cancels the ADB child before restoration. During exit,
further interrupts are ignored until the bounded restore attempt finishes. A
forced kill or lost connection can prevent immediate restoration; the journal
remains for recovery. A failed preset restores the session's starting settings.

## Verification

Run the focused Python checks through the standard deployment helper:

```sh
python3 scripts/deploy-debug.py --test-only --screen-tests
```

These checks use simulated ADB and a local terminal demo. They do not assemble an
APK or touch a device. The command is laptop tooling, so no APK installation is
needed for changes to it.
