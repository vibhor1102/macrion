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
        self.fail_density = False
        self.ignore_size = False
        self.interrupt_density = False
        self.calls = []

    def __call__(self, *args):
        self.calls.append(args)
        if args[-2:] == ("getprop", "ro.serialno"):
            return "physical-device-123"
        if args[-2:] == ("wm", "size"):
            return "Physical size: 1080x2400\n" + (f"Override size: {self.size}" if self.size else "")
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
        self.session.original = screen.DisplayState.read("usb-123")

    def tearDown(self):
        self.session.close()
        self.adb.stop()
        self.directory.cleanup()

    def test_preserve_preexisting_overrides_after_multiple_presets(self):
        for preset in screen.PRESETS:
            self.session.apply(preset)
        self.session.restore()
        self.assertEqual((self.fake.size, self.fake.density), ("1000x2000", 400))
        self.assertFalse(self.session.journal.exists())

    def test_native_baseline_uses_independent_resets(self):
        self.fake.size = self.fake.density = None
        self.session.original = screen.DisplayState.read("usb-123")
        self.session.apply(screen.PRESETS[0])
        self.session.restore()
        self.assertIsNone(self.fake.size)
        self.assertIsNone(self.fake.density)

    def test_interrupt_between_size_and_density_can_restore(self):
        self.fake.interrupt_density = True
        with self.assertRaises(KeyboardInterrupt):
            self.session.apply(screen.PRESETS[0])
        self.assertTrue(self.session.journal.exists())
        self.session.restore()
        self.assertEqual((self.fake.size, self.fake.density), ("1000x2000", 400))

    def test_failed_restore_keeps_original_journal_for_other_transport(self):
        self.fake.fail_density = True
        with self.assertRaises(screen.Failure):
            self.session.apply(screen.PRESETS[0])
        with self.assertRaises(screen.Failure):
            self.session.restore()
        self.assertTrue(self.session.journal.exists())
        self.session.close()
        self.fake.fail_density = False
        replacement = screen.Session("192.168.1.170:5555", Path(self.directory.name))
        try:
            self.assertTrue(replacement.recover())
            self.assertEqual((self.fake.size, self.fake.density), ("1000x2000", 400))
            self.assertFalse(replacement.journal.exists())
        finally:
            replacement.close()

    def test_rejected_override_detected_even_when_adb_returns_success(self):
        self.fake.ignore_size = True
        with self.assertRaisesRegex(screen.Failure, "did not accept"):
            self.session.apply(screen.PRESETS[0])

    def test_same_device_cannot_open_twice_across_transports(self):
        with self.assertRaisesRegex(screen.Failure, "Another"):
            screen.Session("wireless-123", Path(self.directory.name))

    def test_corrupt_recovery_file_never_mutates_device(self):
        self.session.journal.write_text('{"version": 1, "identity": "physical-device-123", "display": {"physical_size": "1080x2400", "physical_density": 440, "size": "bad", "density": 400}}')
        count = len(self.fake.calls)
        with self.assertRaises(screen.Failure):
            self.session.recover()
        self.assertEqual(len(self.fake.calls), count)
        self.assertTrue(self.session.journal.exists())

    def test_missing_physical_values_are_rejected(self):
        with self.assertRaises(screen.Failure):
            screen.DisplayState(None, 440)
        with self.assertRaises(screen.Failure):
            screen.DisplayState("1080x2400", None)

    def test_exit_interrupt_restores_through_run_finally(self):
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
        self.assertEqual((self.fake.size, self.fake.density), ("1000x2000", 400))
        self.assertEqual(list((Path(self.directory.name) / "macrion-screen").glob("*.json")), [])

    def test_run_reports_failed_exit_and_restore_command_recovers(self):
        def disconnected_picker(window_function, serial, session):
            session.apply(screen.PRESETS[0])
            self.fake.fail_density = True

        with patch.object(screen, "select_device", return_value="usb-123"), \
                patch.object(screen.curses, "wrapper", side_effect=disconnected_picker), \
                patch.object(screen.shutil, "which", return_value="adb"), \
                patch.object(sys.stdin, "isatty", return_value=True), \
                patch.object(sys.stdout, "isatty", return_value=True), \
                patch.dict(os.environ, {"XDG_STATE_HOME": self.directory.name}), \
                patch("builtins.print"):
            args = unittest.mock.Mock(list=False, demo=False, restore=False, device=None)
            with self.assertRaisesRegex(screen.Failure, "--restore"):
                screen.run(args)
            self.fake.fail_density = False
            args.restore = True
            screen.run(args)
        self.assertEqual((self.fake.size, self.fake.density), ("1000x2000", 400))
        self.assertEqual(list((Path(self.directory.name) / "macrion-screen").glob("*.json")), [])


class PickerTests(unittest.TestCase):
    def test_presets_sort_by_content_capacity_then_long_side(self):
        keys = [preset.sort_key for preset in screen.PRESETS]
        self.assertEqual(keys, sorted(keys))
        self.assertEqual(int(min(screen.PRESETS[0].dp)), 320)
        self.assertEqual(int(min(screen.PRESETS[-1].dp)), 1080)

    def test_enter_cycles_wraps_and_arrows_jump(self):
        class Window:
            def keypad(self, enabled):
                pass

            def getmaxyx(self):
                return 28, 110

            def getch(self):
                return next(keys)

        keys = iter([10] * (len(screen.PRESETS) + 1) + [screen.curses.KEY_END, 10, ord("q")])
        applied = []
        with patch.object(screen, "draw"), patch.object(screen.curses, "curs_set"), \
                patch.object(screen.curses, "set_escdelay"):
            session = unittest.mock.Mock()
            session.apply.side_effect = applied.append
            screen.picker(Window(), "simulated-device", session)
        self.assertEqual(applied, list(screen.PRESETS) + [screen.PRESETS[0], screen.PRESETS[-1]])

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
            process.send_signal(signal.SIGINT)
            self.assertEqual(process.wait(timeout=5), 130)
        finally:
            if process.poll() is None:
                process.kill()
            process.wait()
            os.close(master)


if __name__ == "__main__":
    unittest.main()
