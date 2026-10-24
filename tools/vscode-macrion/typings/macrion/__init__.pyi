# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
from typing import Any, Callable, ContextManager, Mapping, TypedDict

__all__ = ["macro"]

class _Region(TypedDict):
    left: int
    top: int
    right: int
    bottom: int

class _GroupCancelled(Exception): ...
class _Macro:
    GroupCancelled: type[_GroupCancelled]
    def start_routine(self, name: str, function: Callable[..., Any], /, *args: Any, **kwargs: Any) -> Any:
        """Start an independent parallel routine. It survives the calling group and ends with this macro run. Extra arguments are passed to function."""
        ...
    def parallel(self, name: str, function: Callable[..., Any], /, *args: Any, **kwargs: Any) -> Any:
        """Start parallel work owned by the current execution group. The group waits for it and cancels it with its other work."""
        ...
    def execution_group(self, name: str, policy: str = "wait", entry_check: Callable[[], Any] | None = None) -> ContextManager[Any]:
        """Coordinate a screen-action sequence: wait (default), cancel, or concurrent. Standalone actions automatically take their own Wait turn; use a group to keep a sequence together. entry_check runs once after admission; inspect the returned group's allowed and entry_result fields before acting."""
        ...
    def check(self, predicate: Callable[[], Any]) -> Any:
        """Evaluate a synchronous predicate once and return its value, with cancellation checks."""
        ...
    def wait_for(self, predicate: Callable[[], Any], timeout: float, poll_interval: float = 0.02) -> Any:
        """Check immediately, then poll until predicate returns a truthy value or timeout expires. Durations are seconds; return the successful value or None."""
        ...
    def sleep(self, seconds: float) -> None:
        """Wait for seconds without blocking other routines. Stop and group cancellation interrupt this wait."""
        ...
    def detect_image(self, target: str, *, threshold: int | None = None, region: _Region | None = None) -> dict[str, Any] | None:
        """Search the current screen for an owned image target key. Return a match dictionary with x/y coordinates, or None. Optional threshold (1-20) and region override the target defaults."""
        ...
    def detect_color(self, target: str, *, threshold: int | None = None, region: _Region | None = None) -> dict[str, Any] | None:
        """Search the current screen for an owned color target key. Return a match dictionary with x/y coordinates, or None. Optional threshold (1-20) and region override the target defaults."""
        ...
    def detect_text(self, target: str, *, min_similarity: int | None = None, region: _Region | None = None) -> dict[str, Any] | None:
        """Recognize an owned text target on the current screen. Return a match dictionary with x/y coordinates, or None. min_similarity (80-95) and region optionally override its defaults."""
        ...
    def detect_number(self, target: str) -> dict[str, Any] | None:
        """Recognize and compare an owned number target. Return a dictionary containing number and confidence, or None. A detected zero is a valid match."""
        ...
    def check_images(self, images: Mapping[str, Any], predicate: Callable[[dict[str, Any]], Any]) -> dict[str, Any] | None:
        """Detect aliased image specifications on one screen frame. Return the match dictionary if predicate(matches) is true, otherwise None."""
        ...
    def check_screen(self, checks: Mapping[str, Any], predicate: Callable[[dict[str, Any]], Any]) -> dict[str, Any] | None:
        """Detect aliased image/color/text/number specifications on one screen frame. Return the match dictionary if predicate(matches) is true, otherwise None."""
        ...
    def tap(self, x: float, y: float, duration: float | None = None) -> bool:
        """Click at screen-pixel coordinates x/y. duration is press time in seconds. Without a group, wait for this action's execution turn. Gestures serialize even in concurrent groups; return whether Android completed the gesture."""
        ...
    def swipe(self, start_x: float, start_y: float, end_x: float, end_y: float, duration: float | None = None) -> bool:
        """Swipe between screen-pixel coordinates. duration is seconds. Return whether Android completed the gesture."""
        ...
    def gesture(self, strokes: str | list[dict[str, Any]]) -> bool:
        """Perform a named gesture resource key or an inline list of stroke definitions. Stroke duration/start are seconds; return whether Android completed the gesture."""
        ...
    def write_text(self, text: str, validate: bool = False) -> Any:
        """Write text into the currently focused Android field. validate optionally checks the field content."""
        ...
    def system_action(self, action: str) -> Any:
        """Perform an Android accessibility action: back, home, or recent_apps."""
        ...
    def external_action(self, name: str) -> Any:
        """Trigger a configured external automation action by name."""
        ...
    def notify(self, title: str, message: str, importance: int = 3) -> Any:
        """Show an Android notification with a title and message. importance defaults to 3 (normal)."""
        ...
    def play_sound(self, uri: str) -> Any:
        """Play the sound at the supplied Android content URI."""
        ...
    def capture_screenshot(self, folder_uri: str | None = None, folder_name: str | None = None) -> Any:
        """Save a screenshot using the configured destination, or the supplied folder URI/name."""
        ...
    def send_intent(self, action: str, broadcast: bool = False, component: str | None = None, data: str | None = None, flags: int = 0, extras: dict[str, Any] | None = None) -> Any:
        """Send an Android intent; broadcast selects broadcasting instead of launching an activity. Optional component, data, flags and extras configure it."""
        ...
    def setting(self, key: str) -> Any:
        """Read the latest chosen value of an exposed setting key. Previously copied Python values stay unchanged."""
        ...
    def report(self, message: str) -> None:
        """Append a message to the macro run log."""
        ...
    def stop_macro(self) -> None:
        """End all routines and launched work in this macro run. Keep the overlay and macro loaded."""
        ...
macro: _Macro
