/*
 * Copyright (C) 2024 Kevin Buzeau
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
package io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.selector

import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal data class CaptureSelection(val area: Rect, val screenshot: Bitmap)

/**
 * The state and coordinate conversion shared by the image and existing-area selectors.
 * Coordinates deliberately remain physical screen pixels: that is the contract used by the
 * accessibility capture API and by the pre-Compose selector implementation.
 */
internal class SelectorController(
    val hasCapture: Boolean,
    private val onValidityChanged: ((Boolean) -> Unit)? = null,
) {
    var selectedArea by mutableStateOf(RectF())
        private set
    private var captureArea by mutableStateOf(RectF())
    private var zoomLevel = 1f
    var screenshot by mutableStateOf<Bitmap?>(null)
        private set
    var visible by mutableStateOf(!hasCapture)
        private set
    var initialised by mutableStateOf(false)
        private set
    var interactionVersion by mutableIntStateOf(0)
        private set
    var revealVersion by mutableIntStateOf(0)
        private set
    var hintGesture by mutableStateOf<SelectorGesture?>(null)
        private set
    var captureInputEnabled by mutableStateOf(!hasCapture)
        private set

    private var minimumWidth = 0f
    private var minimumHeight = 0f
    private var screenSize = Size.Zero
    var isValid = false
        private set

    fun setShown(value: Boolean) {
        visible = value
        hintGesture = null
        if (!value && hasCapture) {
            screenshot = null
            captureArea = RectF()
            initialised = false
            if (isValid) {
                isValid = false
                onValidityChanged?.invoke(false)
            }
        }
    }

    fun setAreaSelection(initialArea: Rect, minimalArea: Rect) {
        selectedArea = constrain(RectF(initialArea))
        minimumWidth = minimalArea.width().toFloat()
        minimumHeight = minimalArea.height().toFloat()
        initialised = true
        interactionVersion++
        hintGesture = null
        validate()
        revealVersion++
    }

    fun showCapture(bitmap: Bitmap) {
        screenshot = bitmap
        visible = true
        initialised = false
        zoomLevel = 1f
        captureInputEnabled = false
        captureArea = RectF(0f, 0f, screenSize.width, screenSize.height)
        hintGesture = null
        initializeDefaultSelection()
        selectedArea = constrain(selectedArea)
        validate()
        interactionVersion++
        revealVersion++
    }

    fun enableCaptureInput() { captureInputEnabled = true }

    /** Mirrors CaptureComponent.setZoomLevel() during the selector reveal animation. */
    fun setRevealZoom(level: Float) {
        if (!hasCapture || screenSize == Size.Zero || level == zoomLevel) return
        val nextZoom = level.coerceIn(.8f, 3f)
        val pivot = Offset(screenSize.width / 2f, screenSize.height / 2f)
        val ratio = nextZoom / zoomLevel
        captureArea = RectF(captureArea).also { area ->
            area.left = pivot.x + (area.left - pivot.x) * ratio
            area.top = pivot.y + (area.top - pivot.y) * ratio
            area.right = pivot.x + (area.right - pivot.x) * ratio
            area.bottom = pivot.y + (area.bottom - pivot.y) * ratio
        }
        zoomLevel = nextZoom
        validate()
    }

    fun onCanvasSizeChanged(size: Size) {
        if (size == screenSize || size == Size.Zero) return
        val previousSize = screenSize
        screenSize = size

        if (screenshot != null) {
            if (previousSize == Size.Zero) {
                captureArea = RectF(0f, 0f, size.width, size.height)
                initializeDefaultSelection()
            } else {
                val scaleX = size.width / previousSize.width
                val scaleY = size.height / previousSize.height
                captureArea = captureArea.scaledBy(scaleX, scaleY)
                selectedArea = selectedArea.scaledBy(scaleX, scaleY)
                minimumWidth *= scaleX
                minimumHeight *= scaleY
            }
        }
        selectedArea = constrain(selectedArea)
        validate()
    }

    /** Initialize independently of layout changes: a new screenshot normally keeps the same canvas size. */
    private fun initializeDefaultSelection() {
        if (initialised || screenSize == Size.Zero) return
        // SelectorComponent received 230dp × 130dp for its *outer* border. Its exported
        // selection was inset by half the 4dp stroke, which is important for both the visible
        // crop and its persisted coordinates.
        val inset = selectorBorderInsetPx
        val width = 230.dpPx - inset * 2f
        val height = 130.dpPx - inset * 2f
        selectedArea = RectF(
            screenSize.width / 2f - width / 2f,
            screenSize.height / 2f - height / 2f,
            screenSize.width / 2f + width / 2f,
            screenSize.height / 2f + height / 2f,
        )
        minimumWidth = screenSize.width * .10f
        minimumHeight = screenSize.height * .05f
        initialised = true
    }

    internal fun moveOrResize(kind: SelectorGesture, delta: Offset) {
        val value = RectF(selectedArea)
        when (kind) {
            SelectorGesture.Left -> value.left = min(value.left + delta.x, value.right - minimumWidth)
            SelectorGesture.Top -> value.top = min(value.top + delta.y, value.bottom - minimumHeight)
            SelectorGesture.Right -> value.right = max(value.right + delta.x, value.left + minimumWidth)
            SelectorGesture.Bottom -> value.bottom = max(value.bottom + delta.y, value.top + minimumHeight)
            SelectorGesture.Move -> value.offset(delta.x, delta.y)
            SelectorGesture.Capture -> return
        }
        selectedArea = constrain(value)
        interactionVersion++
        hintGesture = kind
        validate()
    }

    fun transformCapture(pan: Offset, zoomChange: Float, pivot: Offset) {
        if (!hasCapture || screenSize == Size.Zero) return
        val nextZoom = (zoomLevel * zoomChange).coerceIn(.8f, 3f)
        val ratio = nextZoom / zoomLevel
        val area = RectF(captureArea)
        area.left = pivot.x + (area.left - pivot.x) * ratio + pan.x
        area.top = pivot.y + (area.top - pivot.y) * ratio + pan.y
        area.right = pivot.x + (area.right - pivot.x) * ratio + pan.x
        area.bottom = pivot.y + (area.bottom - pivot.y) * ratio + pan.y
        val horizontalMargin = screenSize.width * .2f
        val verticalMargin = screenSize.height * .2f
        val dx = when {
            area.left > screenSize.width - horizontalMargin -> screenSize.width - horizontalMargin - area.left
            area.right < horizontalMargin -> horizontalMargin - area.right
            else -> 0f
        }
        val dy = when {
            area.top > screenSize.height - verticalMargin -> screenSize.height - verticalMargin - area.top
            area.bottom < verticalMargin -> verticalMargin - area.bottom
            else -> 0f
        }
        area.offset(dx, dy)
        captureArea = area
        zoomLevel = nextZoom
        interactionVersion++
        hintGesture = SelectorGesture.Capture
        validate()
    }

    /** The rounded destination rectangle passed to Compose's drawImage. */
    fun captureDrawBounds(): Rect {
        val left = captureArea.left.roundToInt()
        val top = captureArea.top.roundToInt()
        return Rect(
            left, top,
            left + captureArea.width().roundToInt(),
            top + captureArea.height().roundToInt(),
        )
    }

    fun getCaptureSelection(): CaptureSelection {
        val bitmap = checkNotNull(screenshot) { "There is no screen capture." }
        val bounds = checkNotNull(captureCrop(bitmap)) { "Can't get a selection, selector is invalid." }
        return CaptureSelection(bounds, bitmap)
    }

    private fun captureCrop(bitmap: Bitmap): Rect? {
        val drawBounds = captureDrawBounds()
        val crop = RectF(selectedArea)
        if (!crop.intersect(RectF(drawBounds)) || crop.width() < 50f || crop.height() < 50f) return null

        // The screenshot and the overlay canvas can have different dimensions.
        crop.offset(-drawBounds.left.toFloat(), -drawBounds.top.toFloat())
        val bitmapCrop = Rect(
            (crop.left * bitmap.width / drawBounds.width()).toInt(),
            (crop.top * bitmap.height / drawBounds.height()).toInt(),
            (crop.right * bitmap.width / drawBounds.width()).toInt(),
            (crop.bottom * bitmap.height / drawBounds.height()).toInt(),
        )
        return bitmapCrop.takeIf { !it.isEmpty && it.intersect(0, 0, bitmap.width, bitmap.height) }
    }

    fun getAreaSelection(): Rect = selectedArea.toRect()

    private fun constrain(value: RectF): RectF {
        if (screenSize == Size.Zero) return value
        if (value.width() > screenSize.width) { value.left = 0f; value.right = screenSize.width }
        if (value.height() > screenSize.height) { value.top = 0f; value.bottom = screenSize.height }
        if (value.left < 0f) value.offset(-value.left, 0f)
        if (value.top < 0f) value.offset(0f, -value.top)
        if (value.right > screenSize.width) value.offset(screenSize.width - value.right, 0f)
        if (value.bottom > screenSize.height) value.offset(0f, screenSize.height - value.bottom)
        return value
    }

    private fun validate() {
        if (!hasCapture) return
        val newValidity = screenshot?.let(::captureCrop) != null
        if (newValidity != isValid) {
            isValid = newValidity
            onValidityChanged?.invoke(newValidity)
        }
    }

    private fun RectF.scaledBy(x: Float, y: Float) = RectF(left * x, top * y, right * x, bottom * y)

    private fun RectF.toRect() = Rect(left.toInt(), top.toInt(), right.toInt(), bottom.toInt())
    private val Int.dpPx: Float get() = this * android.content.res.Resources.getSystem().displayMetrics.density
    private val selectorBorderInsetPx: Float get() = ceil(4.dpPx / 2f)
}

internal enum class SelectorGesture { Left, Top, Right, Bottom, Move, Capture }
