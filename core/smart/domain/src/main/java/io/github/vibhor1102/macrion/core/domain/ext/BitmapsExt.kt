/*
 * Copyright (C) 2025 Kevin Buzeau
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package io.github.vibhor1102.macrion.core.domain.ext

import android.graphics.Bitmap
import io.github.vibhor1102.macrion.core.bitmaps.BitmapRepository
import io.github.vibhor1102.macrion.core.bitmaps.vault.ConditionPreviewBitmapProvider
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import kotlin.math.roundToInt


suspend fun BitmapRepository.getConditionBitmap(
    condition: ScreenCondition.Image,
    targetWidth: Int = condition.area.width(),
    targetHeight: Int = condition.area.height(),
): Bitmap? = getImageConditionBitmap(
    path = condition.path,
    width = targetWidth,
    height = targetHeight,
)

/**
 * Loads a preview-sized condition bitmap capped to [maxDimensionPx] while preserving aspect ratio.
 *
 * UI preview callers (thumbnails, list rows, brief cards, selector icons) should use this helper
 * instead of decoding full-resolution condition PNGs. When backed by a [ConditionPreviewBitmapProvider]
 * (such as the opt-in asset vault), it reads from the `mmap` thumbnail atlas; otherwise it falls
 * back to aspect-preserving subsampled decoding via [getImageConditionBitmap].
 *
 * Detection callers must keep calling [getConditionBitmap] with explicit detection dimensions
 * (or `0, 0` for original pixels).
 */
suspend fun BitmapRepository.getConditionPreviewBitmap(
    condition: ScreenCondition.Image,
    maxDimensionPx: Int = DEFAULT_CONDITION_PREVIEW_MAX_PX,
): Bitmap? {
    if (this is ConditionPreviewBitmapProvider && maxDimensionPx > 0) {
        return getConditionPreviewFromAtlas(condition.path, maxDimensionPx)
    }

    val srcW = condition.area.width()
    val srcH = condition.area.height()
    if (srcW <= 0 || srcH <= 0 || maxDimensionPx <= 0) {
        return getImageConditionBitmap(condition.path, srcW, srcH)
    }
    val maxSrc = maxOf(srcW, srcH)
    val scale = if (maxSrc > maxDimensionPx) maxDimensionPx.toFloat() / maxSrc.toFloat() else 1f
    val targetW = (srcW * scale).roundToInt().coerceAtLeast(1)
    val targetH = (srcH * scale).roundToInt().coerceAtLeast(1)
    return getImageConditionBitmap(
        path = condition.path,
        width = targetW,
        height = targetH,
    )
}

/** Default max pixel dimension for compact icon/row previews (matches MAT2 96px atlas tier). */
const val DEFAULT_CONDITION_PREVIEW_MAX_PX = 96
/** Max pixel dimension for list/copy/selector previews. */
const val LIST_CONDITION_PREVIEW_MAX_PX = 128
/** Max pixel dimension for focused brief cards and click-offset previews. */
const val BRIEF_CONDITION_PREVIEW_MAX_PX = 256
