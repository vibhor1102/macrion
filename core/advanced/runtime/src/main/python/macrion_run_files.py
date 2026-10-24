# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Macro data paths and bounded, immediately flushed worker console diagnostics."""
from dataclasses import dataclass
import io
import logging
from pathlib import Path
import sys
import threading

MAX_CONSOLE_BYTES = 1024 * 1024
CONSOLE_BACKUPS = 2
_MAX_UI_FRAGMENT = 8000


@dataclass(frozen=True, slots=True)
class RuntimePaths:
    data_dir: Path
    log_dir: Path

    @property
    def log_file(self):
        return self.log_dir / "console.log"

    @classmethod
    def from_metadata(cls, metadata):
        if not isinstance(metadata, dict) or set(metadata) != {"dataDir", "logDir"}:
            raise ValueError("Invalid runtime file metadata")
        paths = []
        for value in (metadata["dataDir"], metadata["logDir"]):
            if not isinstance(value, str) or not value or "\0" in value:
                raise ValueError("Runtime directories must be absolute paths")
            path = Path(value)
            if not path.is_absolute() or path.resolve() != path or not path.is_dir():
                raise ValueError("Runtime directories must already exist without symbolic links")
            paths.append(path)
        if paths[0] == paths[1] or paths[0].is_relative_to(paths[1]) or paths[1].is_relative_to(paths[0]):
            raise ValueError("Macro data and run logs need separate directories")
        return cls(*paths)


class _ConsoleLog:
    def __init__(self, paths, output):
        self.path = paths.log_file
        self.output = output
        self.lock = threading.RLock()
        self.file = None
        self.failed = False
        try:
            self.file = self.path.open("ab")
        except OSError as error:
            self.disable(error)

    def disable(self, error):
        if self.file is not None:
            try:
                self.file.close()
            except OSError:
                pass
            self.file = None
        if not self.failed:
            self.failed = True
            self.output.write(f"Console file logging unavailable: {error}")

    def write(self, message):
        with self.lock:
            if self.file is None:
                return
            try:
                # Bound individual writes without splitting a UTF-8 code point.
                for start in range(0, len(message), MAX_CONSOLE_BYTES // 4):
                    chunk = message[start:start + MAX_CONSOLE_BYTES // 4].encode("utf-8", errors="replace")
                    if self.file.tell() + len(chunk) > MAX_CONSOLE_BYTES:
                        self.file.close()
                        self.file = None
                        for index in range(CONSOLE_BACKUPS, 0, -1):
                            source = self.path if index == 1 else Path(f"{self.path}.{index - 1}")
                            target = Path(f"{self.path}.{index}")
                            if source.exists():
                                source.replace(target)
                        self.file = self.path.open("ab")
                    self.file.write(chunk)
                    # Stop can kill this worker without executing Python finally blocks.
                    self.file.flush()
            except OSError as error:
                self.disable(error)

    def close(self):
        with self.lock:
            if self.file is not None:
                try:
                    self.file.close()
                except OSError:
                    pass
                self.file = None


class _ConsoleStream(io.TextIOBase):
    def __init__(self, log):
        super().__init__()
        self.log = log
        self.pending = {}

    @property
    def encoding(self):
        return "utf-8"

    @property
    def errors(self):
        return "replace"

    def writable(self):
        return not self.closed

    def write(self, text):
        if self.closed:
            raise ValueError("I/O operation on a closed console")
        if not isinstance(text, str):
            raise TypeError("Console output must be text")
        with self.log.lock:
            self.log.write(text)
            key = threading.get_ident()
            pending = self.pending.pop(key, "") + text
            # Split incrementally so a single large print never floods Binder.
            fragments = 0
            while pending:
                if fragments >= 4:
                    self.log.output.write("[Console preview shortened; full recent output is in console.log]")
                    break
                newline = pending.find("\n", 0, _MAX_UI_FRAGMENT + 1)
                if newline >= 0:
                    self.log.output.write(pending[:newline].removesuffix("\r"))
                    pending = pending[newline + 1:]
                elif len(pending) >= _MAX_UI_FRAGMENT:
                    self.log.output.write(pending[:_MAX_UI_FRAGMENT])
                    pending = pending[_MAX_UI_FRAGMENT:]
                else:
                    self.pending[key] = pending
                    break
                fragments += 1
        return len(text)

    def flush(self):
        if self.closed:
            return
        with self.log.lock:
            pending, self.pending = self.pending, {}
            for text in pending.values():
                if text:
                    self.log.output.write(text)


class RunConsole:
    """Forward report/print/stderr to the host and retain recent full console text."""
    def __init__(self, paths, output):
        self.output = output
        self.log = _ConsoleLog(paths, output)
        self.stdout, self.stderr = _ConsoleStream(self.log), _ConsoleStream(self.log)

    def __enter__(self):
        self.previous_streams = sys.stdout, sys.stderr
        self.root = logging.getLogger()
        self.previous_logging = self.root.handlers[:], self.root.level, self.root.filters[:], self.root.disabled
        # basicConfig remains the author's choice; its default StreamHandler now
        # writes into this run's stderr. Do not install a competing root handler.
        self.root.handlers = []
        self.root.filters = []
        self.root.disabled = False
        self.root.setLevel(logging.WARNING)
        sys.stdout, sys.stderr = self.stdout, self.stderr
        return self

    def write(self, message):
        with self.log.lock:
            self.log.write(message + "\n")
            self.output.write(message)

    def error(self, detail):
        with self.log.lock:
            self.log.write(detail + ("" if detail.endswith("\n") else "\n"))
            self.output.error(detail)

    def __exit__(self, *_):
        try:
            self.stdout.close()
            self.stderr.close()
            for handler in self.root.handlers:
                if handler not in self.previous_logging[0]:
                    handler.close()
        finally:
            sys.stdout, sys.stderr = self.previous_streams
            self.root.handlers, level, self.root.filters, self.root.disabled = self.previous_logging
            self.root.setLevel(level)
            self.log.close()
