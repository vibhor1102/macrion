/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.base

/** A handle to a single editor preview run. */
fun interface PlaybackPreview {
    /** Stops this run if it is still active. Returns false after it ends or is replaced. */
    fun stop(): Boolean
}
