# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Normal Python imports from a single host-owned, fixed run directory."""
from contextlib import contextmanager
import importlib
import os
from pathlib import Path
import re
import sys
import types

MAX_FILE_BYTES = 512 * 1024
MAX_PROJECT_BYTES = 2 * 1024 * 1024
MAX_FILES = 128
_PATH = re.compile(r"(?:[A-Za-z_][A-Za-z0-9_]*/){0,7}[A-Za-z_][A-Za-z0-9_]*\.py\Z")


def read_project(directory):
    """Validate all paths/budgets without executing or compiling helper modules."""
    root = Path(directory)
    if not root.is_absolute() or root.resolve() != root or not root.is_dir():
        raise ValueError("Invalid Python run directory")
    paths = []
    total = 0
    for parent, directories, files in os.walk(root, followlinks=False):
        for name in directories:
            if Path(parent, name).is_symlink():
                raise ValueError("Python run packages cannot be symbolic links")
        for name in files:
            file = Path(parent, name)
            path = file.relative_to(root).as_posix()
            if file.is_symlink() or len(path) > 240 or _PATH.fullmatch(path) is None:
                raise ValueError(f"Invalid Python project path: {path}")
            module = path.split('/')[0].removesuffix('.py')
            if module == "macrion" or module.startswith("macrion_") or module == "__pycache__":
                raise ValueError(f"The module {module} belongs to Macrion's runtime")
            paths.append(path)
            size = file.stat().st_size
            total += size
            if size > MAX_FILE_BYTES or total > MAX_PROJECT_BYTES or len(paths) > MAX_FILES:
                raise ValueError("The Python project exceeds its source budget")
    if "program.py" not in paths or len(set(path.lower() for path in paths)) != len(paths):
        raise ValueError("A Python project needs program.py and distinct portable paths")
    if any(other.startswith(path.removesuffix('.py') + '/') for path in paths for other in paths):
        raise ValueError("A Python file and package share a module name")
    # Decode only the entry point. A broken, unused helper is a preserved draft;
    # an imported helper reports its own ordinary Python error and filename.
    return root, (root / "program.py").read_text(encoding="utf-8")


@contextmanager
def import_project(root):
    """Keep standard imports and package semantics alive until all peers finish.

    This is source isolation, not a sandbox. Each real Play has a fresh worker;
    restoration also makes repeated in-process runtime checks independent.
    """
    previous_path, previous_argv = sys.path[:], sys.argv[:]
    previous_bytecode = sys.dont_write_bytecode
    previous_modules = dict(sys.modules)
    sys.path.insert(0, str(root))
    sys.argv = [str(root / "program.py")]
    sys.dont_write_bytecode = True
    importlib.invalidate_caches()
    try:
        yield
    finally:
        try:
            for name, module in list(sys.modules.items()):
                # Reading the namespace avoids invoking authored module __getattr__
                # hooks while deciding which imported objects belong to this run.
                namespace = vars(module) if isinstance(module, types.ModuleType) else {}
                filename = namespace.get("__file__")
                locations = namespace.get("__path__") or ()
                if isinstance(locations, str):
                    locations = (locations,)
                owned = isinstance(filename, str) and Path(filename).is_relative_to(root)
                if not owned:
                    owned = any(isinstance(location, str) and Path(location).is_relative_to(root) for location in locations)
                if owned:
                    if name in previous_modules:
                        sys.modules[name] = previous_modules[name]
                    else:
                        sys.modules.pop(name, None)
        finally:
            sys.path[:] = previous_path
            sys.argv = previous_argv
            sys.dont_write_bytecode = previous_bytecode
            for path in list(sys.path_importer_cache):
                if Path(path).is_relative_to(root):
                    sys.path_importer_cache.pop(path, None)
            importlib.invalidate_caches()
