/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.detection

import android.graphics.Bitmap

/** Mask raster and its own preprocessing; effective dimensions are checked by the caller. */
data class ImageMatchMask(
    val bitmap: Bitmap, val grayscale: Boolean = false, val threshold: Double = 0.0,
    val scaledWidth: Int? = null, val scaledHeight: Int? = null, val rotation: Double = 0.0,
)
