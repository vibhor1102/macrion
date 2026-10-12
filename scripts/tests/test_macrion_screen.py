"""Screen tooling checks use simulated ADB and never touch an Android device."""

import importlib.machinery
import importlib.util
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
        self.calls = []

    def __call__(self, *args):
        self.calls.append(args)
        if args[-2:] == ("getprop", "ro.serialno"):
            return "physical-device-123"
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
        self.session = screen.Session("usb-123", Path(self.directory.name))

    def tearDown(self):
        self.session.close()
        self.adb.stop()
        self.directory.cleanup()

    def test_reset_discards_preexisting_overrides_after_multiple_presets(self):
        for preset in screen.PRESETS:
            self.session.apply(preset)
        self.session.reset()
        self.assertEqual((self.fake.size, self.fake.density), (None, None))
        self.assertIn(("-s", "usb-123", "shell", "wm", "size", "reset"), self.fake.calls)
        self.assertIn(("-s", "usb-123", "shell", "wm", "density", "reset"), self.fake.calls)

    def test_no_initial_display_snapshot_is_read_or_saved(self):
        self.assertEqual(self.fake.calls, [("-s", "usb-123", "shell", "getprop", "ro.serialno")])
        self.session.apply(screen.PRESETS[0])
        self.assertEqual(list(Path(self.directory.name).glob("*.json")), [])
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
        self.assertEqual(list((Path(self.directory.name) / "macrion-screen").glob("*.json")), [])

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
        self.assertEqual(list((Path(self.directory.name) / "macrion-screen").glob("*.json")), [])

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


class PickerTests(unittest.TestCase):
    def test_presets_sort_by_content_capacity_then_long_side(self):
        keys = [preset.sort_key for preset in screen.PRESETS]
        self.assertEqual(keys, sorted(keys))
        self.assertEqual(int(min(screen.PRESETS[0].dp)), 320)
        self.assertEqual(int(min(screen.PRESETS[-1].dp)), 1080)

    def test_enter_after_fifteenth_finishes_without_reapplying_first(self):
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
            until(b"Phone 16:9. Enter")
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
