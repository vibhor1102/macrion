/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.detection

/** Public method names are independent of OpenCV's numeric constants. */
enum class ImageMatchMethod(val key: String, internal val nativeId: Int) {
    CCOEFF("ccoeff", 0),
    CCORR("ccorr", 1),
    SQDIFF("sqdiff", 2);

    companion object {
        fun fromKey(key: String): ImageMatchMethod = entries.firstOrNull { it.key == key }
            ?: throw IllegalArgumentException("Choose ccoeff, ccorr or sqdiff for image matching")
    }
}
