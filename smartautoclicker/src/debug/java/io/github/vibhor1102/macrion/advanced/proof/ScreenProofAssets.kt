/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDocument

/** Check encoded dimensions before allocating the two controlled diagnostic targets. */
internal fun decodeScreenProofImages(document: AdvancedMacroDocument): Pair<Bitmap, Bitmap> {
    fun decode(id: String): Bitmap {
        val bytes = document.draft.imageTargets.first { it.id == id }.encodedImage
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        check(bounds.outWidth > 0 && bounds.outHeight > 0 &&
            bounds.outWidth.toLong() * bounds.outHeight <= 4L * 1024 * 1024
        ) { "The saved target is invalid or too large for the screen proof." }
        return checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 })) {
            "The saved target cannot be decoded."
        }
    }
    val ready = decode("ready")
    return try { ready to decode("done") } catch (error: Exception) {
        ready.recycle()
        throw error
    }
}
