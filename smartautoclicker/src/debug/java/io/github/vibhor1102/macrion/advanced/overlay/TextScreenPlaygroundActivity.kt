/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Point
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.advanced.storage.AdvancedScreenRect
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import kotlin.math.roundToInt

/** Independent underlying screen for a mixed image, text, and color observation. */
class TextScreenPlaygroundActivity : ComponentActivity() {
    private var done by mutableStateOf(false)
    private lateinit var patterns: List<Bitmap>
    private lateinit var gestures: TextPanelTap

    @OptIn(ExperimentalComposeUiApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val dimensions = capturedDisplaySize()
        val panel = textScreenProofRegion(dimensions)
        val pixels = (96 * resources.displayMetrics.density).roundToInt().coerceAtLeast(48)
        patterns = listOf(textScreenProofPattern(pixels, false), textScreenProofPattern(pixels, true))
        val patternLeft = ((dimensions.x - pixels) / 2f).roundToInt()
        val patternTop = (dimensions.y / 4f - pixels / 2f).roundToInt()
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.BLACK
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            textAlign = Paint.Align.CENTER
        }
        val initialTextSize = minOf(dimensions.x / 9f, dimensions.y / 20f).coerceAtLeast(1f)
        gestures = TextPanelTap(
            panel = panel,
            touchSlop = ViewConfiguration.get(this).scaledTouchSlop.toFloat(),
            onTap = { done = true },
        )
        val onTouchEvent: (MotionEvent) -> Boolean = gestures::onTouchEvent
        setContent {
            MacrionTheme {
                Box(Modifier.fillMaxSize()) {
                    // Detection and tapping both use full physical-screen coordinates.
                    Canvas(Modifier.fillMaxSize().pointerInteropFilter(onTouchEvent = onTouchEvent)) {
                        drawRect(Color(0xFF112233))
                        drawRect(
                            color = Color(0xFF000000L or (if (done) COLOR_SCREEN_PROOF_GREEN_RGB else COLOR_SCREEN_PROOF_RED_RGB).toLong()),
                            topLeft = Offset(0f, dimensions.y / 2f),
                            size = Size(size.width, dimensions.y / 4f),
                        )
                        drawImage(
                            image = patterns[if (done) 1 else 0].asImageBitmap(),
                            topLeft = Offset(patternLeft.toFloat(), patternTop.toFloat()),
                        )
                        drawRect(
                            color = Color.White,
                            topLeft = Offset(panel.left.toFloat(), panel.top.toFloat()),
                            size = Size(panel.width.toFloat(), panel.height.toFloat()),
                        )
                        drawIntoCanvas { canvas ->
                            val label = if (done) TEXT_SCREEN_PROOF_DONE_TEXT else TEXT_SCREEN_PROOF_READY_TEXT
                            textPaint.textSize = initialTextSize
                            val availableWidth = panel.width * 0.9f
                            val measuredWidth = textPaint.measureText(label)
                            if (measuredWidth > availableWidth) {
                                textPaint.textSize *= availableWidth / measuredWidth
                            }
                            val metrics = textPaint.fontMetrics
                            val baseline = panel.top + panel.height / 2f - (metrics.ascent + metrics.descent) / 2f
                            canvas.nativeCanvas.drawText(label, panel.left + panel.width / 2f, baseline, textPaint)
                        }
                    }
                    Column(
                        Modifier.align(Alignment.TopCenter).fillMaxWidth().systemBarsPadding().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = ::finish) {
                                Icon(painterResource(R.drawable.ic_back), stringResource(R.string.content_desc_back), tint = Color.White)
                            }
                            Text(
                                stringResource(R.string.text_screen_playground_title),
                                color = Color.White,
                                style = MaterialTheme.typography.titleLarge,
                            )
                        }
                        Text(stringResource(R.string.text_screen_playground_notice), color = Color.White)
                    }
                    Column(
                        Modifier.align(Alignment.BottomCenter).fillMaxWidth().systemBarsPadding().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            stringResource(if (done) R.string.text_screen_playground_done else R.string.text_screen_playground_ready),
                            color = Color.White,
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(stringResource(R.string.text_screen_playground_reset_notice), color = Color.White)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { gestures.cancel(); done = false }, modifier = Modifier.weight(1f)) {
                                Text(stringResource(R.string.text_screen_playground_reset))
                            }
                            TextButton(onClick = ::finish, modifier = Modifier.weight(1f)) {
                                Text(stringResource(R.string.text_screen_playground_return), color = Color.White)
                            }
                        }
                    }
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun capturedDisplaySize(): Point = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        windowManager.maximumWindowMetrics.bounds.let { Point(it.width(), it.height()) }
    } else Point().also { windowManager.defaultDisplay.getRealSize(it) }

    override fun onPause() {
        if (::gestures.isInitialized) gestures.cancel()
        super.onPause()
    }

    override fun onDestroy() {
        if (::gestures.isInitialized) gestures.cancel()
        super.onDestroy()
        if (::patterns.isInitialized) patterns.forEach(Bitmap::recycle)
    }

    private class TextPanelTap(
        private val panel: AdvancedScreenRect,
        private val touchSlop: Float,
        private val onTap: () -> Unit,
    ) {
        private var active = false
        private var moved = false
        private var downX = 0f
        private var downY = 0f

        fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancel()
                    if (event.pointerCount != 1 || !insidePanel(event.x, event.y)) return false
                    active = true
                    downX = event.x
                    downY = event.y
                    return true
                }
                MotionEvent.ACTION_MOVE -> if (active) {
                    val dx = event.x - downX
                    val dy = event.y - downY
                    if (event.pointerCount != 1 || dx * dx + dy * dy > touchSlop * touchSlop) moved = true
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> if (active) moved = true
                MotionEvent.ACTION_UP -> if (active) {
                    val shouldAdvance = !moved && insidePanel(event.x, event.y)
                    cancel()
                    if (shouldAdvance) onTap()
                    return true
                }
                MotionEvent.ACTION_CANCEL -> if (active) {
                    cancel()
                    return true
                }
            }
            return active
        }

        fun cancel() {
            active = false
            moved = false
        }

        private fun insidePanel(x: Float, y: Float): Boolean =
            x >= panel.left && x < panel.right && y >= panel.top && y < panel.bottom
    }
}
