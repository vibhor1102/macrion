"""Screen tooling checks use simulated ADB and never touch an Android device."""

import importlib.machinery
import importlib.util
import json
import os
from pathlib import Path
import pty
import select
import signal
import struct
import subprocess
import sys
import tempfile
import termios
import time
import unittest
from unittest.mock import patch
import fcntl


SCRIPT = Path(__file__).resolve().parents[1] / "macrion-screen"
loader = importlib.machinery.SourceFileLoader("macrion_screen", str(SCRIPT))
spec = importlib.util.spec_from_loader(loader.name, loader)
screen = importlib.util.module_from_spec(spec)
sys.modules[spec.name] = screen
loader.exec_module(screen)


class FakeADB:
    def __init__(self, size=None, density=None):
        self.size, self.density = size, density
        self.physical_size = "1080x2400"
        self.fail_density = False
        self.ignore_size = False
        self.interrupt_density = False
        self.identity = "physical-device-123"
        self.model = screen.DEVICE_MODEL
        self.preferences = {"system/font_scale": "1.15", "global/force_fsg_nav_bar": "1",
                            "global/hide_gesture_line": "0", "secure/navigation_mode": "2"}
        self.overlay_states = {p: False for p in (*screen.CUTOUTS.values(), *screen.NAV_OVERLAYS)}
        self.overlay_states["com.android.systemui.gesture.line.overlay"] = True
        self.overlay_states["unrelated.theme.overlay"] = True
        self.fail_overlay = None
        self.ignore_font = False
        self.ignore_navigation = False
        self.stale_display_spec = None
        self.status_bar_height = 80
        self.calls = []

    def __call__(self, *args):
        self.calls.append(args)
        command = args[3:] if args[:1] == ("-s",) and args[2] == "shell" else args
        if args == ("devices",):
            return "List of devices attached\n192.168.1.170:5555\tdevice\n"
        if args[-2:] == ("getprop", "ro.product.device"):
            return self.model
        if args[-2:] == ("getprop", "ro.serialno"):
            return self.identity
        if command[:2] == ("settings", "get"):
            return self.preferences.get(f"{command[2]}/{command[3]}", "null")
        if command[:2] in (("settings", "put"), ("settings", "delete")):
            key = f"{command[2]}/{command[3]}"
            value = "null" if command[1] == "delete" else command[4]
            if key == "system/font_scale" and self.ignore_font:
                return ""
            self.preferences[key] = value
            if key == "global/force_fsg_nav_bar" and not self.ignore_navigation:
                self.preferences["secure/navigation_mode"] = "0" if value == "0" else "2"
                for package in screen.NAV_OVERLAYS:
                    self.overlay_states[package] = package == "com.android.systemui.gesture.line.overlay" and value == "1"
            return ""
        if command[:3] == ("cmd", "overlay", "list"):
            return "android\n" + "\n".join(f"[{'x' if enabled else ' '}] {name}"
                                           for name, enabled in self.overlay_states.items())
        if command[:3] in (("cmd", "overlay", "enable"), ("cmd", "overlay", "disable")):
            package = command[-1]
            if package == self.fail_overlay:
                raise screen.Failure("overlay operation failed")
            self.overlay_states[package] = command[2] == "enable"
            return ""
        if command[:3] == ("cmd", "overlay", "lookup"):
            if "status_bar_height" in command[-1]:
                return "80.0px"
            if command[-1] == "android:string/config_mainBuiltInDisplayCutout":
                return next((name for name, package in screen.CUTOUTS.items() if self.overlay_states[package]), "native")
            return self.preferences["secure/navigation_mode"]
        if command == ("dumpsys", "window", "displays"):
            return ("mDisplayRotation=ROTATION_0\n"
                    f"InsetsSource id=1 type=statusBars frame=[0,0][1080,{self.status_bar_height}] visible=true")
        if command == ("dumpsys", "display"):
            width, height = (self.size or self.physical_size).split("x")
            spec = self.stale_display_spec or next((name for name, package in screen.CUTOUTS.items()
                                                   if self.overlay_states[package]), "native")
            return (f'DisplayDeviceInfo{{"Built-in Screen": uniqueId="local:1", {width} x {height}, '
                    f'density {self.density or 440}, cutoutSpec={{{spec}}} rotation={{0}}}}')
        if args[-2:] == ("wm", "size"):
            return f"Physical size: {self.physical_size}\n" + (f"Override size: {self.size}" if self.size else "")
        if args[-2:] == ("wm", "density"):
            return "Physical density: 440\n" + (f"Override density: {self.density}" if self.density else "")
        if args[-3:-1] == ("wm", "size"):
            if not self.ignore_size:
                self.size = None if args[-1] == "reset" else args[-1]
        elif args[-3:-1] == ("wm", "density"):
            if self.fail_density:
                raise screen.Failure("device disconnected")
            if self.interrupt_density:
                self.interrupt_density = False
                raise KeyboardInterrupt
            self.density = None if args[-1] == "reset" else int(args[-1])
        else:
            raise AssertionError(f"Unexpected ADB call: {args}")
        return ""


class SessionTests(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.fake = FakeADB("1000x2000", 400)
        self.adb = patch.object(screen, "adb", self.fake)
        self.adb.start()
        self.preferences = dict(self.fake.preferences)
        self.overlays = dict(self.fake.overlay_states)
        def immediate(check, label, timeout=6):
            for _ in range(4):
                if check():
                    return
            raise screen.Failure(f"Device did not apply {label}")
        self.wait = patch.object(screen, "wait_for", side_effect=immediate)
        self.wait.start()
        self.session = screen.Session("usb-123", Path(self.directory.name))

    def tearDown(self):
        self.session.close()
        self.adb.stop()
        self.wait.stop()
        self.directory.cleanup()

    def test_reset_discards_preexisting_overrides_after_multiple_presets(self):
        for preset in screen.PRESETS:
            self.session.apply(preset)
        self.session.reset()
        self.assertEqual((self.fake.size, self.fake.density), (None, None))
        self.assertIn(("-s", "usb-123", "shell", "wm", "size", "reset"), self.fake.calls)
        self.assertIn(("-s", "usb-123", "shell", "wm", "density", "reset"), self.fake.calls)

    def test_no_initial_display_snapshot_is_read_or_saved(self):
        self.assertFalse(any("wm" in call for call in self.fake.calls))
        self.session.apply(screen.PRESETS[0])
        recovery = json.loads(self.session.journal.read_text())
        self.assertEqual(set(recovery), {"version", "identity_hash", "settings", "overlays", "mode", "native_cutout_spec"})
        self.assertFalse(hasattr(self.session, "original"))

    def test_final_emulator_preserves_portrait_phone_dimension_order(self):
        self.session.apply(screen.PRESETS[-1])
        self.assertEqual((self.fake.size, self.fake.density), ("1080x1920", 160))

    def test_other_presets_keep_existing_dimensions_on_portrait_phone(self):
        for preset in screen.PRESETS[:-1]:
            with self.subTest(preset=preset.name):
                self.session.apply(preset)
                self.assertEqual(self.fake.size, f"{preset.width}x{preset.height}")

    def test_presets_preserve_landscape_device_natural_dimension_order(self):
        self.fake.physical_size = "2400x1080"
        for preset in screen.PRESETS:
            with self.subTest(preset=preset.name):
                self.session.apply(preset)
                self.assertEqual(self.fake.size, f"{preset.height}x{preset.width}")
        self.session.reset()
        self.assertIsNone(self.fake.size)
        self.assertIsNone(self.fake.density)

    def test_interrupt_between_size_and_density_can_reset(self):
        self.fake.interrupt_density = True
        with self.assertRaises(KeyboardInterrupt):
            self.session.apply(screen.PRESETS[0])
        self.session.reset()
        self.assertEqual((self.fake.size, self.fake.density), (None, None))

    def test_failed_reset_attempts_both_commands_and_other_transport_can_retry(self):
        self.fake.fail_density = True
        with self.assertRaises(screen.Failure):
            self.session.apply(screen.PRESETS[0])
        with self.assertRaises(screen.Failure):
            self.session.reset()
        self.assertEqual(self.fake.size, None)
        self.assertIn(("-s", "usb-123", "shell", "wm", "density", "reset"), self.fake.calls)
        self.session.close()
        self.fake.fail_density = False
        replacement = screen.Session("192.168.1.170:5555", Path(self.directory.name))
        try:
            replacement.reset()
            self.assertEqual((self.fake.size, self.fake.density), (None, None))
            self.assertEqual(self.fake.preferences, self.preferences)
        finally:
            replacement.close()

    def test_rejected_override_detected_even_when_adb_returns_success(self):
        self.fake.ignore_size = True
        with self.assertRaisesRegex(screen.Failure, "did not accept"):
            self.session.apply(screen.PRESETS[0])

    def test_same_device_cannot_open_twice_across_transports(self):
        with self.assertRaisesRegex(screen.Failure, "Another"):
            screen.Session("wireless-123", Path(self.directory.name))

    def test_legacy_snapshot_is_discarded_without_reading_it(self):
        self.session.legacy_journal.write_text("invalid old snapshot")
        self.session.reset()
        self.assertEqual((self.fake.size, self.fake.density), (None, None))
        self.assertFalse(self.session.legacy_journal.exists())

    def test_every_preset_applies_its_full_environment_and_reset_restores_preferences(self):
        for preset in screen.PRESETS:
            with self.subTest(preset=preset.name):
                self.session.apply(preset)
                self.assertEqual(self.fake.preferences["system/font_scale"], str(preset.text / 100))
                self.assertEqual(self.fake.preferences["secure/navigation_mode"], "0" if preset.navigation == "buttons" else "2")
                for name, package in screen.CUTOUTS.items():
                    self.assertEqual(self.fake.overlay_states[package], name == preset.cutout)
                self.assertTrue(self.fake.overlay_states["unrelated.theme.overlay"])
        self.session.reset()
        self.assertEqual(self.fake.preferences, self.preferences)
        self.assertEqual(self.fake.overlay_states, self.overlays)
        self.assertFalse(self.session.journal.exists())

    def test_original_preferences_survive_reset_then_new_sequence(self):
        self.session.apply(screen.PRESETS[0])
        self.session.reset()
        self.session.apply(screen.PRESETS[-1])
        self.session.reset()
        self.assertEqual(self.fake.preferences, self.preferences)

    def test_cleanup_disables_cutouts_before_resetting_display(self):
        self.session.apply(next(p for p in screen.PRESETS if p.cutout == "tall"))
        self.fake.calls.clear()
        self.session.reset()
        size_reset = self.fake.calls.index(("-s", "usb-123", "shell", "wm", "size", "reset"))
        for package in screen.CUTOUTS.values():
            self.assertLess(self.fake.calls.index(("-s", "usb-123", "shell", "cmd", "overlay", "disable", "--user", "0", package)), size_reset)

    def test_native_overlay_flags_cannot_hide_stale_live_cutout(self):
        self.session.apply(next(p for p in screen.PRESETS if p.cutout == "tall"))
        self.fake.stale_display_spec = "tall"
        with self.assertRaisesRegex(screen.Failure, "stable native display"):
            self.session.reset()
        self.assertFalse(any(self.fake.overlay_states[p] for p in screen.CUTOUTS.values()))
        self.assertTrue(self.session.journal.exists())
        self.fake.stale_display_spec = None
        self.session.reset()
        self.assertFalse(self.session.journal.exists())

    def test_native_resources_cannot_hide_stale_systemui_status_bar(self):
        self.session.apply(screen.PRESETS[0])
        self.fake.status_bar_height = 145
        with self.assertRaisesRegex(screen.Failure, "145.*native is 80"):
            self.session.reset()
        self.assertTrue(self.session.journal.exists())
        self.fake.status_bar_height = 80
        self.session.reset()
        self.assertFalse(self.session.journal.exists())

    def test_dependent_navigation_overlays_are_restored(self):
        package = "com.android.internal.systemui.navbar.transparent"
        self.fake.overlay_states[package] = True
        self.session.apply(screen.PRESETS[0])
        self.assertFalse(self.fake.overlay_states[package])
        self.session.reset()
        self.assertTrue(self.fake.overlay_states[package])

    def test_cleanup_retries_a_transient_adb_timeout(self):
        self.session.apply(screen.PRESETS[0])
        failed = False
        def transient(*args):
            nonlocal failed
            if args[-3:] == ("wm", "density", "reset") and not failed:
                failed = True
                raise screen.Failure("ADB timed out")
            return self.fake(*args)
        with patch.object(screen, "adb", side_effect=transient):
            self.session.reset()
        self.assertTrue(failed)
        self.assertFalse(self.session.journal.exists())
        self.assertEqual((self.fake.size, self.fake.density), (None, None))

    def test_restore_original_button_navigation_and_hidden_indicator(self):
        self.fake("-s", "usb-123", "shell", "settings", "put", "global", "force_fsg_nav_bar", "0")
        self.fake.preferences["global/hide_gesture_line"] = "1"
        original = dict(self.fake.preferences)
        overlays = dict(self.fake.overlay_states)
        self.session.apply(next(p for p in screen.PRESETS if p.navigation == "gestures"))
        self.session.reset()
        self.assertEqual(self.fake.preferences, original)
        self.assertEqual(self.fake.overlay_states, overlays)

    def test_journal_write_failure_prevents_device_mutations(self):
        with patch.object(screen, "atomic_json", side_effect=OSError("disk full")):
            with self.assertRaises(OSError):
                self.session.apply(screen.PRESETS[0])
        self.assertEqual((self.fake.size, self.fake.density), ("1000x2000", 400))
        self.assertEqual(self.fake.preferences, self.preferences)
        self.assertEqual(self.fake.overlay_states, self.overlays)

    def test_normal_startup_recovers_before_showing_picker(self):
        directory = Path(self.directory.name) / "macrion-screen"
        interrupted = screen.Session("usb-123", directory)
        try:
            interrupted.apply(next(p for p in screen.PRESETS if p.text == 200))
        finally:
            interrupted.close()

        def recovered_picker(*args):
            self.assertEqual(self.fake.preferences, self.preferences)
            self.assertEqual((self.fake.size, self.fake.density), (None, None))
            return None

        with patch.object(screen, "select_device", return_value="usb-123"), \
                patch.object(screen.curses, "wrapper", side_effect=recovered_picker), \
                patch.object(screen.shutil, "which", return_value="adb"), \
                patch.object(sys.stdin, "isatty", return_value=True), \
                patch.object(sys.stdout, "isatty", return_value=True), \
                patch.dict(os.environ, {"XDG_STATE_HOME": self.directory.name}), \
                patch("builtins.print"):
            screen.run(unittest.mock.Mock(list=False, demo=False, restore=False, device=None))
        self.assertEqual(list(directory.glob("*.environment.json")), [])

    def test_partial_overlay_failure_still_resets_display_and_restores_text_navigation(self):
        self.session.apply(next(p for p in screen.PRESETS if p.text == 200))
        self.fake.fail_overlay = screen.CUTOUTS["double"]
        with self.assertRaisesRegex(screen.Failure, "overlay operation failed"):
            self.session.reset()
        self.assertEqual((self.fake.size, self.fake.density), (None, None))
        self.assertEqual(self.fake.preferences, self.preferences)
        self.assertTrue(self.session.journal.exists())
        self.fake.fail_overlay = None
        self.session.reset()
        self.assertFalse(self.session.journal.exists())

    def test_rejected_font_scale_and_navigation_are_detected(self):
        self.fake.ignore_font = True
        with self.assertRaisesRegex(screen.Failure, "text scale"):
            self.session.apply(screen.PRESETS[0])
        self.fake.ignore_font = False
        self.fake.ignore_navigation = True
        with self.assertRaisesRegex(screen.Failure, "navigation mode"):
            self.session.apply(screen.PRESETS[0])
        self.fake.ignore_navigation = False
        self.session.reset()

    def test_missing_cutout_is_rejected_before_any_mutation(self):
        del self.fake.overlay_states[screen.CUTOUTS["tall"]]
        with self.assertRaisesRegex(screen.Failure, "unavailable"):
            self.session.apply(screen.PRESETS[0])
        self.assertEqual((self.fake.size, self.fake.density), ("1000x2000", 400))
        self.assertEqual(self.fake.preferences, self.preferences)
        self.assertFalse(self.session.journal.exists())

    def test_corrupt_environment_cannot_modify_device_or_be_discarded(self):
        self.session.journal.write_text('{"version":1,"settings":{}}')
        count = len(self.fake.calls)
        with self.assertRaises(screen.Failure):
            self.session.reset()
        self.assertEqual(len(self.fake.calls), count)
        self.assertTrue(self.session.journal.exists())

    def test_interrupted_accessibility_cycle_recovers_on_new_session(self):
        self.session.apply(screen.PRESETS[0])
        target = "com.example.automation/.AccessService"
        other = "com.other.reader/.AccessService"
        self.fake.preferences["secure/enabled_accessibility_services"] = other
        self.session.environment["app_services"] = [target]
        screen.atomic_json(self.session.journal, self.session.environment)
        self.session.close()
        replacement = screen.Session("usb-123", Path(self.directory.name))
        try:
            self.assertTrue(replacement.recover())
            self.assertEqual(set(replacement.enabled_services()), {target, other})
            self.assertEqual(self.fake.preferences["secure/accessibility_enabled"], "1")
            self.assertFalse(replacement.journal.exists())
        finally:
            replacement.close()

    def test_different_phone_cannot_use_personalized_presets(self):
        self.fake.model = "other-phone"
        with self.assertRaisesRegex(screen.Failure, "personalized"):
            screen.Session("other-transport", Path(self.directory.name))

    def test_same_model_different_identity_cannot_replace_primary_phone(self):
        self.fake.identity = "different-device"
        with self.assertRaisesRegex(screen.Failure, "bound primary"):
            screen.Session("other-transport", Path(self.directory.name))

    def test_corrupt_primary_binding_is_reported_without_device_changes(self):
        self.session.close()
        self.session.binding.write_text("invalid binding")
        with self.assertRaisesRegex(screen.Failure, "Cannot read primary phone binding"):
            screen.Session("usb-123", Path(self.directory.name))
        self.assertEqual((self.fake.size, self.fake.density), ("1000x2000", 400))

    def test_missing_physical_values_are_rejected(self):
        with self.assertRaises(screen.Failure):
            screen.DisplayState(None, 440)
        with self.assertRaises(screen.Failure):
            screen.DisplayState("1080x2400", None)

    def test_exit_interrupt_resets_through_run_finally(self):
        def interrupted_picker(window_function, serial, session):
            session.apply(screen.PRESETS[0])
            raise KeyboardInterrupt

        with patch.object(screen, "select_device", return_value="usb-123"), \
                patch.object(screen.curses, "wrapper", side_effect=interrupted_picker), \
                patch.object(screen.shutil, "which", return_value="adb"), \
                patch.object(sys.stdin, "isatty", return_value=True), \
                patch.object(sys.stdout, "isatty", return_value=True), \
                patch.dict(os.environ, {"XDG_STATE_HOME": self.directory.name}), \
                patch("builtins.print"):
            args = unittest.mock.Mock(list=False, demo=False, restore=False, device=None)
            with self.assertRaises(KeyboardInterrupt):
                screen.run(args)
        self.assertEqual((self.fake.size, self.fake.density), (None, None))
        self.assertEqual(list((Path(self.directory.name) / "macrion-screen").glob("*.environment.json")), [])

    def test_run_reports_failed_exit_and_reset_command_recovers(self):
        def disconnected_picker(window_function, serial, session):
            session.apply(screen.PRESETS[0])
            self.fake.fail_density = True
            return True

        with patch.object(screen, "select_device", return_value="usb-123"), \
                patch.object(screen.curses, "wrapper", side_effect=disconnected_picker), \
                patch.object(screen.shutil, "which", return_value="adb"), \
                patch.object(sys.stdin, "isatty", return_value=True), \
                patch.object(sys.stdout, "isatty", return_value=True), \
                patch.dict(os.environ, {"XDG_STATE_HOME": self.directory.name}), \
                patch("builtins.print") as printed:
            args = unittest.mock.Mock(list=False, demo=False, restore=False, device=None)
            with self.assertRaisesRegex(screen.Failure, "--reset"):
                screen.run(args)
            self.assertNotIn(unittest.mock.call("Screen testing complete."), printed.call_args_list)
            self.fake.fail_density = False
            args.restore = True
            screen.run(args)
        self.assertEqual((self.fake.size, self.fake.density), (None, None))
        self.assertEqual(list((Path(self.directory.name) / "macrion-screen").glob("*.environment.json")), [])

    def test_normal_completion_resets_before_printing_success(self):
        def completed_picker(window_function, serial, session):
            session.apply(screen.PRESETS[-1])
            return True

        with patch.object(screen, "select_device", return_value="usb-123"), \
                patch.object(screen.curses, "wrapper", side_effect=completed_picker), \
                patch.object(screen.shutil, "which", return_value="adb"), \
                patch.object(sys.stdin, "isatty", return_value=True), \
                patch.object(sys.stdout, "isatty", return_value=True), \
                patch.dict(os.environ, {"XDG_STATE_HOME": self.directory.name}), \
                patch("builtins.print") as printed:
            args = unittest.mock.Mock(list=False, demo=False, restore=False, device=None)
            screen.run(args)
        self.assertEqual((self.fake.size, self.fake.density), (None, None))
        self.assertEqual(printed.call_args_list[-1], unittest.mock.call("Screen testing complete."))

    def test_quitting_without_applying_any_preset_still_resets(self):
        with patch.object(screen, "select_device", return_value="usb-123"), \
                patch.object(screen.curses, "wrapper", return_value=None), \
                patch.object(screen.shutil, "which", return_value="adb"), \
                patch.object(sys.stdin, "isatty", return_value=True), \
                patch.object(sys.stdout, "isatty", return_value=True), \
                patch.dict(os.environ, {"XDG_STATE_HOME": self.directory.name}), \
                patch("builtins.print"):
            screen.run(unittest.mock.Mock(list=False, demo=False, restore=False, device=None))
        self.assertEqual((self.fake.size, self.fake.density), (None, None))

    def test_closed_terminal_output_cannot_prevent_reset(self):
        with patch.object(screen, "select_device", return_value="usb-123"), \
                patch.object(screen.curses, "wrapper", return_value=None), \
                patch.object(screen.shutil, "which", return_value="adb"), \
                patch.object(sys.stdin, "isatty", return_value=True), \
                patch.object(sys.stdout, "isatty", return_value=True), \
                patch.dict(os.environ, {"XDG_STATE_HOME": self.directory.name}), \
                patch("builtins.print", side_effect=OSError("terminal closed")):
            with self.assertRaises(OSError):
                screen.run(unittest.mock.Mock(list=False, demo=False, restore=False, device=None))
        self.assertEqual((self.fake.size, self.fake.density), (None, None))


class AppRestartTests(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.session = object.__new__(screen.Session)
        self.session.serial = "test-phone"
        self.session.environment = {"version": 1}
        self.session.journal = Path(self.directory.name) / "environment.json"
        self.session.restart_package = None
        self.session.launcher = None
        self.target = "com.example.automation/.AccessService"
        self.other = "com.other.reader/.AccessService"
        self.preferences = {"enabled_accessibility_services": self.other + ":" + self.target,
                            "accessibility_enabled": "1"}
        self.calls = []
        self.interrupt_stop = False
        self.fail_restore = False
        self.bound = True
        self.stopped = False
        self.drop_after_launch = False

        def shell(*args):
            self.calls.append(args)
            if args[:2] == ("settings", "get"):
                return self.preferences.get(args[3], "null")
            if args[:2] == ("settings", "put"):
                if self.fail_restore and self.target in args[4]:
                    raise screen.Failure("device offline")
                self.preferences[args[3]] = args[4]
                if args[3] == "enabled_accessibility_services" and self.target in args[4]:
                    self.stopped = False
                return ""
            if args[:3] == ("cmd", "package", "resolve-activity"):
                return "priority=0\ncom.example.automation/.Launcher"
            if args[:3] == ("dumpsys", "activity", "services"):
                return self.binding_dump()
            if args == ("dumpsys", "accessibility"):
                return "Enabled services:{" + self.preferences["enabled_accessibility_services"].replace(":", ", ") + "}\n Binding services:{}\n Crashed services:{}"
            if args[:2] == ("am", "force-stop"):
                self.stopped = True
                self.preferences["enabled_accessibility_services"] = ":".join(
                    s for s in self.session.enabled_services() if s != self.target)
                # Simulate another accessibility app enabled during the operation.
                self.preferences["enabled_accessibility_services"] += ":com.new.reader/.Service"
                if self.interrupt_stop:
                    raise KeyboardInterrupt
                return ""
            if args[:2] == ("am", "start"):
                self.assertIn(self.target, self.session.enabled_services())
                self.assertTrue(self.bound)
                if self.drop_after_launch:
                    self.preferences["enabled_accessibility_services"] = self.other
                return "Status: ok"
            raise AssertionError(args)

        self.session.shell = shell
        def immediate(check, label, timeout=6):
            for _ in range(4):
                if check():
                    return
            raise screen.Failure(label)
        self.wait = patch.object(screen, "wait_for", side_effect=immediate)
        self.wait.start()

    def binding_dump(self):
        if self.stopped:
            return "ACTIVITY MANAGER SERVICES\n Connection bindings to services: DEAD"
        return ("ACTIVITY MANAGER SERVICES\n  User 0 active services:\n"
                "  * ServiceRecord{abc u0 com.example.automation/.AccessService}\n"
                "    permission=android.permission.BIND_ACCESSIBILITY_SERVICE\n"
                "    app=ProcessRecord{abc 123:com.example.automation/u0a123}\n"
                "    Bindings:\n    * IntentBindRecord{123 CREATE}:\n"
                "      binder=android.os.BinderProxy@123\n"
                f"      requested=true received={'true' if self.bound else 'false'} hasBound=true doRebind=false\n"
                "      * Client AppBindRecord{123 ProcessRecord{123 456:system/1000}}\n"
                "  Connection bindings to services:\n")

    def test_enabled_but_unbound_service_prevents_launch(self):
        self.session.configure_restart("com.example.automation")
        self.bound = False
        with self.assertRaisesRegex(screen.Failure, "accessibility binding"):
            self.session.restart_app()
        self.assertIn(self.target, self.session.enabled_services())
        self.assertFalse(any(c[:2] == ("am", "start") for c in self.calls))
        self.assertEqual(screen.wait_for.call_args.kwargs["timeout"], 10)

    def test_lost_accessibility_after_launch_is_not_reported_as_success(self):
        self.session.configure_restart("com.example.automation")
        self.drop_after_launch = True
        with self.assertRaisesRegex(screen.Failure, "stable accessibility binding"):
            self.session.restart_app()
        self.assertEqual(self.session.environment["app_services"], [self.target])
        self.assertTrue(self.session.journal.exists())

    def test_full_and_short_service_names_are_equivalent_during_restore(self):
        full = "com.example.automation/com.example.automation.AccessService"
        self.session.environment["app_services"] = [full]
        with patch.object(self.session, "enabled_services", return_value=[self.other, self.target]):
            self.session.restore_app_services()
        self.assertNotIn("app_services", self.session.environment)
        written = self.preferences["enabled_accessibility_services"].split(":")
        self.assertEqual(len(written), 2)
        self.assertIn(full, written)

    def test_binding_accepts_full_component_names_and_rejects_dead_records(self):
        self.session.restart_package = "com.example.automation"
        self.assertTrue(self.session.app_services_bound(["com.example.automation/com.example.automation.AccessService"]))
        self.assertFalse(self.session.app_services_bound(["com.example.automation/.AnotherService"]))
        dump = self.binding_dump().replace("  User 0 active services:", "  Restarting services:")
        with patch.object(self.session, "shell", return_value=dump):
            self.assertFalse(self.session.app_services_bound([self.target]))

    def test_launch_waits_for_delayed_binding(self):
        self.session.configure_restart("com.example.automation")
        self.bound = False
        def polling(check, label, timeout=6):
            if label.startswith("accessibility binding"):
                self.assertFalse(check())
                self.assertFalse(any(c[:2] == ("am", "start") for c in self.calls))
                self.bound = True
            for _ in range(4):
                if check():
                    return
            self.fail(label)
        screen.wait_for.side_effect = polling
        self.session.restart_app()
        self.assertTrue(any(c[:2] == ("am", "start") for c in self.calls))

    def tearDown(self):
        self.wait.stop()
        self.directory.cleanup()

    def test_restart_cycles_target_and_launches_without_disturbing_others(self):
        self.session.configure_restart("com.example.automation")
        self.session.restart_app()
        self.assertEqual(set(self.session.enabled_services()),
                         {self.target, self.other, "com.new.reader/.Service"})
        self.assertNotIn("app_services", self.session.environment)
        self.assertIn(("am", "force-stop", "--user", "0", "com.example.automation"), self.calls)
        self.assertTrue(any(c[:2] == ("am", "start") for c in self.calls))

    def test_ctrl_c_reenables_target_and_does_not_launch(self):
        self.session.configure_restart("com.example.automation")
        self.interrupt_stop = True
        with self.assertRaises(KeyboardInterrupt):
            self.session.restart_app()
        self.assertIn(self.target, self.session.enabled_services())
        self.assertFalse(any(c[:2] == ("am", "start") for c in self.calls))

    def test_disconnect_keeps_pending_service_recovery(self):
        self.session.configure_restart("com.example.automation")
        self.fail_restore = True
        with self.assertRaisesRegex(screen.Failure, "offline"):
            self.session.restart_app()
        saved = json.loads(self.session.journal.read_text())
        self.assertEqual(saved["app_services"], [self.target])
        self.fail_restore = False
        self.session.restore_app_services()
        self.assertIn(self.target, self.session.enabled_services())

    def test_disabled_accessibility_is_not_granted_silently(self):
        self.preferences["enabled_accessibility_services"] = self.other
        with self.assertRaisesRegex(screen.Failure, "Enable accessibility"):
            self.session.configure_restart("com.example.automation")
        self.assertFalse(any(c[:2] == ("settings", "put") for c in self.calls))

    def test_invalid_package_rejected(self):
        with self.assertRaises(screen.Failure):
            self.session.configure_restart("com.example;reboot")
        self.assertEqual(self.calls, [])

    def test_only_enabled_service_can_be_cycled(self):
        self.preferences["enabled_accessibility_services"] = self.target
        self.session.configure_restart("com.example.automation")
        self.session.restart_app()
        self.assertIn(self.target, self.session.enabled_services())

    def test_remote_shell_preserves_empty_values_and_nested_class_names(self):
        process = unittest.mock.MagicMock()
        process.__enter__.return_value = process
        process.communicate.return_value = ("", "")
        process.returncode = 0
        with patch.object(screen.subprocess, "Popen", return_value=process) as popen:
            screen.adb("-s", "phone", "shell", "settings", "put", "secure", "enabled_accessibility_services", "")
            self.assertTrue(popen.call_args.args[0][-1].endswith(" ''"))
            screen.adb("-s", "phone", "shell", "am", "start", "-n", "com.example/.Outer$Inner")
            self.assertIn("'com.example/.Outer$Inner'", popen.call_args.args[0][-1])


class PickerTests(unittest.TestCase):
    def test_app_restart_failure_keeps_preset_and_allows_retry_without_reapplying(self):
        window = unittest.mock.Mock()
        window.getmaxyx.return_value = (28, 110)
        window.getch.side_effect = [10, ord("a"), ord("q")]
        session = unittest.mock.Mock()
        session.restart_package = "com.example.automation"
        session.apply.side_effect = screen.AppRestartFailure("binding failed")
        with patch.object(screen, "draw"), patch.object(screen.curses, "curs_set"), \
                patch.object(screen.curses, "set_escdelay"):
            screen.picker(window, "phone", session)
        session.apply.assert_called_once_with(screen.PRESETS[0])
        session.restart_app.assert_called_once()
        session.reset.assert_not_called()

    def test_perfect_squares_are_forbidden_before_any_device_command(self):
        with self.assertRaisesRegex(screen.Failure, "SystemUI"):
            screen.Preset("Forbidden", 1000, 1000, 320)
        with patch.object(screen, "adb") as adb:
            with self.assertRaisesRegex(screen.Failure, "SystemUI"):
                screen.write_display("phone", "1000x1000", 320)
        adb.assert_not_called()
        self.assertTrue(all(p.width != p.height for p in screen.PRESETS))

    def test_catalog_is_representative_and_bounded(self):
        self.assertEqual(len(screen.PRESETS), 22)
        self.assertEqual({p.cutout for p in screen.PRESETS}, {"native", *screen.CUTOUTS})
        self.assertEqual({p.navigation for p in screen.PRESETS}, {"gestures", "buttons"})
        self.assertEqual(max(p.text for p in screen.PRESETS), 200)
        counts = {name: sum(p.cutout == name for p in screen.PRESETS) for name in ("native", *screen.CUTOUTS)}
        self.assertGreater(counts["hole"], max(value for name, value in counts.items() if name != "hole"))
        self.assertTrue(all(p.cutout == "native" for p in screen.PRESETS if p.name.startswith("Emulator")))

    def test_presets_sort_by_content_capacity_then_long_side(self):
        keys = [preset.sort_key for preset in screen.PRESETS]
        self.assertEqual(keys, sorted(keys))
        self.assertEqual(int(min(screen.PRESETS[0].dp)), 320)
        self.assertEqual(int(min(screen.PRESETS[-1].dp)), 1080)

    def test_enter_after_final_preset_finishes_without_reapplying_first(self):
        class Window:
            def keypad(self, enabled):
                pass

            def getmaxyx(self):
                return 28, 110

            def getch(self):
                return next(keys)

        keys = iter([10] * (len(screen.PRESETS) + 1))
        applied = []
        with patch.object(screen, "draw"), patch.object(screen.curses, "curs_set"), \
                patch.object(screen.curses, "set_escdelay"):
            session = unittest.mock.Mock()
            session.apply.side_effect = applied.append
            completed = screen.picker(Window(), "simulated-device", session)
        self.assertTrue(completed)
        self.assertEqual(applied, list(screen.PRESETS))

    def test_last_preset_stays_applied_until_next_enter(self):
        window = unittest.mock.Mock()
        window.getmaxyx.return_value = (28, 110)
        window.getch.side_effect = [screen.curses.KEY_END, screen.curses.KEY_UP, 10, ord("q")]
        session = unittest.mock.Mock()
        with patch.object(screen, "draw") as drawn, patch.object(screen.curses, "curs_set"), \
                patch.object(screen.curses, "set_escdelay"):
            self.assertIsNone(screen.picker(window, "simulated-device", session))
        session.apply.assert_called_once_with(screen.PRESETS[-1])
        self.assertEqual(drawn.call_args.args[3:5], (len(screen.PRESETS), len(screen.PRESETS) - 1))

    def test_tiny_terminal_cannot_apply_hidden_preset(self):
        window = unittest.mock.Mock()
        window.getmaxyx.return_value = (5, 30)
        window.getch.side_effect = [10, ord("q")]
        session = unittest.mock.Mock()
        with patch.object(screen, "draw"), patch.object(screen.curses, "curs_set"), \
                patch.object(screen.curses, "set_escdelay"):
            screen.picker(window, "simulated-device", session)
        session.apply.assert_not_called()

    def test_list_never_contacts_adb(self):
        with patch.object(screen, "adb", side_effect=AssertionError("ADB contacted")), \
                patch("builtins.print"):
            screen.run(unittest.mock.Mock(list=True))

    def test_offline_primary_never_falls_back_to_another_phone(self):
        calls = []
        def adb(*args):
            calls.append(args)
            return "List of devices attached\nolder-phone\tdevice\n" if args == ("devices",) else "unable to connect"
        with patch.object(screen, "adb", side_effect=adb):
            with self.assertRaisesRegex(screen.Failure, "Primary phone"):
                screen.select_device(None)
        self.assertEqual(calls, [("devices",), ("connect", screen.DEFAULT_DEVICE), ("devices",)])

    def test_real_terminal_demo_enter_and_ctrl_c(self):
        self.check_terminal_demo(complete=False)

    def test_real_terminal_demo_finishes_after_last_test(self):
        self.check_terminal_demo(complete=True)

    def check_terminal_demo(self, complete):
        master, slave = pty.openpty()
        fcntl.ioctl(slave, termios.TIOCSWINSZ, struct.pack("HHHH", 28, 110, 0, 0))
        process = subprocess.Popen([sys.executable, str(SCRIPT), "--demo"], stdin=slave,
                                   stdout=slave, stderr=slave, start_new_session=True,
                                   env={**os.environ, "TERM": "xterm-256color"})
        os.close(slave)
        output = bytearray()

        def until(expected):
            deadline = time.monotonic() + 5
            while expected not in output:
                if time.monotonic() >= deadline:
                    self.fail(f"Terminal did not show {expected!r}: {output!r}")
                ready, _, _ = select.select([master], [], [], 0.1)
                if ready:
                    output.extend(os.read(master, 65536))

        try:
            until(b"No changes yet")
            os.write(master, b"\n")
            until(b"Demo: Applied Emulator compact 3:2")
            os.write(master, b"\n")
            until(b"Fold cover narrow. Enter")
            if complete:
                os.write(master, b"\n" * (len(screen.PRESETS) - 1))
                until(b"Demo complete.")
                self.assertEqual(process.wait(timeout=5), 0)
            else:
                process.send_signal(signal.SIGINT)
                self.assertEqual(process.wait(timeout=5), 130)
        finally:
            if process.poll() is None:
                process.kill()
            process.wait()
            os.close(master)


if __name__ == "__main__":
    unittest.main()
