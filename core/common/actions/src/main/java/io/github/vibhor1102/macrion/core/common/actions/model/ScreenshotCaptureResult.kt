/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.actions.model

/** A completed projection capture/save, separate from Android's system screenshot request. */
enum class ScreenshotCaptureResult {
    SAVED,
    RATE_LIMITED,
    FAILED,
}
