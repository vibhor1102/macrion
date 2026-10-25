/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.detection

import android.graphics.Rect
import androidx.annotation.Keep

/** Raw OCR recognition, with actual bitmap bounds and confidence from zero through one. */
data class OcrTextBlock(val text: String, val bounds: Rect, val confidence: Double,
    val words: List<OcrTextBlock> = emptyList())

/** JNI transports UTF-8 bytes so supplementary Unicode is not mistaken for modified UTF-8. */
@Keep
internal class NativeTextBlock(val text: ByteArray, val left: Int, val top: Int,
    val right: Int, val bottom: Int, val confidence: Double, val words: Array<NativeTextBlock> = emptyArray()) {
    fun decoded(): OcrTextBlock = OcrTextBlock(text.toString(Charsets.UTF_8), Rect(left, top, right, bottom), confidence,
        words.map { it.decoded() })
}
