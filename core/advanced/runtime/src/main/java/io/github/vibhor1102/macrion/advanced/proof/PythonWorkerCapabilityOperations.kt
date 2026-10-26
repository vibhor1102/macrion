/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

/** Shared by worker admission and Android device-action routing. */
object PythonWorkerCapabilityOperations {
    val deviceActions: Set<String> = setOf(
        "write_text", "system_action", "external_action", "notify", "toast", "play_sound",
        "capture_screenshot", "send_intent",
        "clipboard_copy", "clipboard_clear", "clipboard_paste",
    )

    val supported: Set<String> = deviceActions + setOf(
        "detect_image", "detect_images", "detect_color", "detect_text", "detect_number", "detect_screen",
        "tap", "swipe", "gesture", "timed_swipe", "read_setting",
        "capture_frame", "release_frame", "frame_pixels", "screen_pixels", "screen_info", "screen_details",
        "find_images", "find_image_set", "template_size", "capture_template", "clear_template", "template_catalog", "read_text",
    )
}
