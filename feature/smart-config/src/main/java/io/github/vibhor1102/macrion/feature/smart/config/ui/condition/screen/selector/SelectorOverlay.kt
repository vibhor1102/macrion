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

import android.graphics.RectF

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.ceil
import kotlin.math.roundToInt

import io.github.vibhor1102.macrion.feature.smart.config.R

@Composable
internal fun SelectorOverlay(controller: SelectorController, modifier: Modifier = Modifier) {
    val outline = Color.White
    // These are the exact legacy resource dimensions, converted to the physical coordinate
    // space used by screen captures. Do not replace them with literal pixels.
    val borderWidth = 4.dpPx
    val borderInset = ceil(borderWidth / 2f)
    val cornerRadius = 2.dpPx
    val selectorAlpha = remember { Animatable(0f) }
    val backgroundAlpha = remember { Animatable(0f) }
    val hintsAlpha = remember { Animatable(0f) }
    val captureZoom = remember { Animatable(1f) }

    LaunchedEffect(controller.revealVersion, controller.visible) {
        selectorAlpha.snapTo(0f)
        backgroundAlpha.snapTo(0f)
        hintsAlpha.snapTo(0f)
        if (!controller.visible) return@LaunchedEffect
        coroutineScope {
            launch { selectorAlpha.animateTo(1f, tween(500, easing = LinearEasing)) }
            launch { backgroundAlpha.animateTo(119f / 255f, tween(500, easing = LinearEasing)) }
            launch { hintsAlpha.animateTo(1f, tween(500, easing = LinearEasing)) }
            // ImageSelectorAnimations used DecelerateInterpolator(2f): 1 - (1 - t)^4.
            if (controller.hasCapture) launch {
                captureZoom.snapTo(1f)
                captureZoom.animateTo(.8f, tween(750, easing = Easing { fraction ->
                    1f - (1f - fraction) * (1f - fraction) * (1f - fraction) * (1f - fraction)
                })) {
                    controller.setRevealZoom(value)
                }
            }
        }
        if (controller.hasCapture) controller.enableCaptureInput()
        // The original animator started this after its complete reveal set finished (750ms for
        // an image selector, 500ms for an area selector), then held it for one second.
        delay(1_000)
        hintsAlpha.animateTo(0f, tween(500, easing = FastOutSlowInEasing))
    }
    // Legacy HintsComponent made the relevant hints fully visible while a gesture was active.
    LaunchedEffect(controller.interactionVersion) {
        if (controller.hintGesture != null && controller.visible) {
            hintsAlpha.snapTo(1f)
            // Each pointer update replaces this effect. Therefore the countdown begins only
            // once movement has stopped, rather than leaving a stale arrow permanently visible.
            delay(1_000)
            hintsAlpha.animateTo(0f, tween(500, easing = FastOutSlowInEasing))
        }
    }
    Box(modifier.fillMaxSize().onSizeChanged {
        controller.onCanvasSizeChanged(Size(it.width.toFloat(), it.height.toFloat()))
    }) {
        // Keep the captured frame and selector in distinct RenderNodes. A selector must remain a
        // foreground layer even while the image is moved or transformed beneath it.
        Canvas(Modifier.fillMaxSize()) {
            if (controller.visible && controller.hasCapture) drawRect(Color.Black)
            controller.screenshot?.let { image ->
                val area = controller.captureDrawBounds()
                drawImage(
                    image = image.asImageBitmap(),
                    srcOffset = IntOffset.Zero,
                    srcSize = IntSize(image.width, image.height),
                    dstOffset = IntOffset(area.left, area.top),
                    dstSize = IntSize(area.width(), area.height()),
                    filterQuality = FilterQuality.None,
                )
            }
        }
        Canvas(
            Modifier.fillMaxSize()
                .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
                .pointerInput(controller, controller.visible) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (!controller.visible) return@awaitEachGesture
                    val startArea = controller.selectedArea
                    val kind = gestureAt(startArea, down.position)
                    if (kind == SelectorGesture.Capture && !controller.captureInputEnabled) return@awaitEachGesture
                    var previous = down.position
                    var pointerId: PointerId = down.id
                    var twoFingerStartDistance = 0f
                    var twoFingerCenter = Offset.Zero
                    var wasPinching = false
                    while (true) {
                        val event = awaitPointerEvent()
                        val active = event.changes.filter { it.pressed }
                        if (active.size >= 2 && kind == SelectorGesture.Capture) {
                            val first = active[0].position
                            val second = active[1].position
                            val center = (first + second) / 2f
                            val distance = (first - second).getDistance()
                            if (twoFingerStartDistance != 0f) controller.transformCapture(
                                center - twoFingerCenter, distance / twoFingerStartDistance, center,
                            )
                            twoFingerStartDistance = distance
                            twoFingerCenter = center
                            wasPinching = true
                            active.forEach { it.consume() }
                        } else if (active.size == 1 && wasPinching && kind == SelectorGesture.Capture) {
                            // A pointer-up event still carries the removed finger's old position.
                            // Treating that position as a pan delta teleported the capture as soon
                            // as a pinch ended. Rebase on the surviving finger instead.
                            pointerId = active.single().id
                            previous = active.single().position
                            twoFingerStartDistance = 0f
                            twoFingerCenter = Offset.Zero
                            wasPinching = false
                        } else if (active.size == 1) {
                            val changed = active.firstOrNull { it.id == pointerId } ?: active.single().also {
                                pointerId = it.id
                                previous = it.position
                            }
                            if (changed.position == previous) continue
                            val delta = changed.position - previous
                            if (kind == SelectorGesture.Capture) controller.transformCapture(delta, 1f, changed.position)
                            else controller.moveOrResize(kind, delta)
                            previous = changed.position
                            changed.consume()
                        }
                        if (event.changes.all { it.changedToUpIgnoreConsumed() }) break
                    }
                }
            },
        ) {
            if (controller.visible && controller.initialised) {
                val area = controller.selectedArea
                val selectorArea = RectF(area).also { it.inset(-borderInset, -borderInset) }
                val background = Color.Black.copy(alpha = backgroundAlpha.value)
                // Four bands rather than BlendMode.Clear: the overlay is hosted by WindowManager and
                // must remain transparent inside the selection on every Android GPU path.
                drawRect(background, Offset.Zero, Size(size.width, area.top))
                drawRect(background, Offset(0f, area.top), Size(area.left, area.height()))
                drawRect(background, Offset(area.right, area.top), Size(size.width - area.right, area.height()))
                drawRect(background, Offset(0f, area.bottom), Size(size.width, size.height - area.bottom))
                drawRoundRect(
                    color = outline.copy(alpha = selectorAlpha.value),
                    topLeft = Offset(selectorArea.left, selectorArea.top),
                    size = Size(selectorArea.width(), selectorArea.height()),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(cornerRadius),
                    style = Stroke(borderWidth),
                )
            }
        }
        if (controller.visible && controller.initialised) SelectorHints(
            area = controller.selectedArea,
            alpha = hintsAlpha.value,
            gesture = controller.hintGesture,
            hasCapture = controller.hasCapture,
        )
    }
}

private fun gestureAt(area: RectF, position: Offset): SelectorGesture {
    val handle = 50f * android.content.res.Resources.getSystem().displayMetrics.density
    val inner = handle / 3f
    fun inRect(left: Float, top: Float, right: Float, bottom: Float) =
        position.x in left..right && position.y in top..bottom
    val enough = area.width() > handle && area.height() > handle
    return when {
        inRect(area.left - handle, area.top, if (enough) area.left + inner else area.left, area.bottom) -> SelectorGesture.Left
        inRect(area.left, area.top - handle, area.right, if (enough) area.top + inner else area.top) -> SelectorGesture.Top
        inRect(if (enough) area.right - inner else area.right, area.top, area.right + handle, area.bottom) -> SelectorGesture.Right
        inRect(area.left, if (enough) area.bottom - inner else area.bottom, area.right, area.bottom + handle) -> SelectorGesture.Bottom
        inRect(area.left, area.top, area.right, area.bottom) -> SelectorGesture.Move
        else -> SelectorGesture.Capture
    }
}

@Composable
private fun SelectorHints(area: RectF, alpha: Float, gesture: SelectorGesture?, hasCapture: Boolean) {
    val size = 30.dp
    val halfSize = 15.dpPx
    val margin = 5.dpPx
    @Composable fun icon(@DrawableRes res: Int, x: Float, y: Float, insideSelection: Boolean = false) {
        // HintsComponent hid any icon whose complete bounds were outside the screen, and hid
        // inner arrows that no longer fitted inside a small selector.
        val left = x - halfSize
        val top = y - halfSize
        val right = x + halfSize
        val bottom = y + halfSize
        val screenWidth = android.content.res.Resources.getSystem().displayMetrics.widthPixels.toFloat()
        val screenHeight = android.content.res.Resources.getSystem().displayMetrics.heightPixels.toFloat()
        if (left < 0f || top < 0f || right > screenWidth || bottom > screenHeight) return
        if (insideSelection && (left < area.left || top < area.top || right > area.right || bottom > area.bottom)) return
        Image(
            painterResource(res), null,
            Modifier.offset { IntOffset(left.roundToInt(), top.roundToInt()) }.size(size).alpha(alpha),
            colorFilter = ColorFilter.tint(Color.White),
        )
    }
    val edgeOffset = margin + halfSize
    val showingAll = gesture == null
    if (showingAll || gesture == SelectorGesture.Move) icon(R.drawable.ic_hint_move, area.centerX(), area.centerY(), insideSelection = true)
    if (showingAll || gesture == SelectorGesture.Top) {
        icon(R.drawable.ic_hint_resize_up, area.centerX(), area.top - edgeOffset)
        if (!showingAll) icon(R.drawable.ic_hint_resize_down, area.centerX(), area.top + edgeOffset, insideSelection = true)
    }
    if (showingAll || gesture == SelectorGesture.Bottom) {
        icon(R.drawable.ic_hint_resize_down, area.centerX(), area.bottom + edgeOffset)
        if (!showingAll) icon(R.drawable.ic_hint_resize_up, area.centerX(), area.bottom - edgeOffset, insideSelection = true)
    }
    if (showingAll || gesture == SelectorGesture.Left) {
        icon(R.drawable.ic_hint_resize_left, area.left - edgeOffset, area.centerY())
        if (!showingAll) icon(R.drawable.ic_hint_resize_right, area.left + edgeOffset, area.centerY(), insideSelection = true)
    }
    if (showingAll || gesture == SelectorGesture.Right) {
        icon(R.drawable.ic_hint_resize_right, area.right + edgeOffset, area.centerY())
        if (!showingAll) icon(R.drawable.ic_hint_resize_left, area.right - edgeOffset, area.centerY(), insideSelection = true)
    }
    if (hasCapture && (showingAll || gesture == SelectorGesture.Capture)) icon(R.drawable.ic_hint_pinch, area.centerX(), area.top - 100.dpPx)
}

private val Int.dpPx: Float get() = this * android.content.res.Resources.getSystem().displayMetrics.density
