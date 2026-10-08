/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import kotlin.math.abs
import kotlin.math.roundToInt

/** Harmless underlying screen; it neither owns nor controls the loaded macro host. */
class GeneralGesturePlaygroundActivity : ComponentActivity() {
    private var stage by mutableStateOf(READY)
    private lateinit var patterns: List<Bitmap>
    private lateinit var gestures: PlaygroundGestures

    @OptIn(ExperimentalMaterial3Api::class, ExperimentalComposeUiApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val density = resources.displayMetrics.density
        val pixels = (96 * density).roundToInt().coerceAtLeast(48)
        patterns = (READY..DONE).map { generalGestureProofPattern(pixels, it) }
        gestures = PlaygroundGestures(
            patternSize = pixels,
            touchSlop = ViewConfiguration.get(this).scaledTouchSlop.toFloat(),
            minimumSwipe = 48 * density,
            stage = { stage },
            updateStage = { stage = it },
        )
        // The listener is independent of stage, so rendering Held does not cancel
        // the Android stroke which is still completing its long press.
        val onTouchEvent: (MotionEvent) -> Boolean = gestures::onTouchEvent
        setContent {
            MacrionTheme {
                Scaffold(topBar = {
                    TopAppBar(
                        title = { Text(stringResource(R.string.general_gesture_playground_title)) },
                        navigationIcon = {
                            IconButton(onClick = ::finish) {
                                Icon(painterResource(R.drawable.ic_back), stringResource(R.string.content_desc_back))
                            }
                        },
                    )
                }) { padding ->
                    Column(
                        Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        val canvasBackground = MaterialTheme.colorScheme.surfaceContainer
                        Canvas(
                            Modifier.fillMaxWidth().height(160.dp)
                                .onSizeChanged { gestures.canvasSize = it }
                                .pointerInteropFilter(onTouchEvent = onTouchEvent),
                        ) {
                            drawRect(canvasBackground)
                            val bitmap = patterns[stage]
                            drawImage(
                                image = bitmap.asImageBitmap(),
                                topLeft = Offset(
                                    ((size.width - bitmap.width) / 2f).roundToInt().toFloat(),
                                    ((size.height - bitmap.height) / 2f).roundToInt().toFloat(),
                                ),
                            )
                        }
                        Text(
                            stringResource(when (stage) {
                                READY -> R.string.general_gesture_playground_ready
                                HELD -> R.string.general_gesture_playground_held
                                else -> R.string.general_gesture_playground_done
                            }),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(stringResource(R.string.general_gesture_playground_notice))
                        Text(stringResource(R.string.general_gesture_playground_reset_notice))
                        Button(
                            onClick = {
                                gestures.cancel()
                                stage = READY
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(stringResource(R.string.general_gesture_playground_reset)) }
                        TextButton(onClick = ::finish, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.general_gesture_playground_return))
                        }
                    }
                }
            }
        }
    }

    override fun onPause() {
        if (::gestures.isInitialized) gestures.cancel()
        super.onPause()
    }

    override fun onDestroy() {
        if (::gestures.isInitialized) gestures.cancel()
        super.onDestroy()
        if (::patterns.isInitialized) patterns.forEach(Bitmap::recycle)
    }

    private companion object {
        const val READY = 0
        const val HELD = 1
        const val DONE = 2
    }

    private class PlaygroundGestures(
        private val patternSize: Int,
        private val touchSlop: Float,
        private val minimumSwipe: Float,
        private val stage: () -> Int,
        private val updateStage: (Int) -> Unit,
    ) {
        var canvasSize = IntSize.Zero
        private val handler = Handler(Looper.getMainLooper())
        private val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()
        private var active = false
        private var interrupted = false
        private var moved = false
        private var initialStage = READY
        private var downX = 0f
        private var downY = 0f
        private var downTime = 0L
        private val longPress = Runnable {
            if (active && !interrupted && !moved && initialStage == READY && stage() == READY) {
                updateStage(HELD)
            }
        }

        fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancel()
                    if (event.pointerCount != 1 || stage() == DONE || !insidePattern(event.x, event.y)) return false
                    active = true
                    initialStage = stage()
                    downX = event.x
                    downY = event.y
                    downTime = event.eventTime
                    if (initialStage == READY) handler.postDelayed(longPress, longPressTimeout)
                    return true
                }
                MotionEvent.ACTION_MOVE -> if (active) {
                    if (event.pointerCount != 1) interrupt() else {
                        val dx = event.x - downX
                        val dy = event.y - downY
                        if (dx * dx + dy * dy > touchSlop * touchSlop) {
                            moved = true
                            handler.removeCallbacks(longPress)
                        }
                    }
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> if (active) interrupt()
                MotionEvent.ACTION_UP -> if (active) {
                    handler.removeCallbacks(longPress)
                    if (!interrupted) {
                        if (initialStage == READY && !moved && event.eventTime - downTime >= longPressTimeout && stage() == READY) {
                            // Also recognize on release if the main-thread timer was delayed.
                            updateStage(HELD)
                        } else if (initialStage == HELD && stage() == HELD &&
                            event.x - downX >= minimumSwipe && abs(event.y - downY) <= patternSize / 2f) {
                            updateStage(DONE)
                        }
                    }
                    cancel()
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
            handler.removeCallbacks(longPress)
            active = false
            interrupted = false
            moved = false
        }

        private fun interrupt() {
            interrupted = true
            handler.removeCallbacks(longPress)
        }

        private fun insidePattern(x: Float, y: Float): Boolean {
            if (canvasSize.width <= 0 || canvasSize.height <= 0) return false
            val left = ((canvasSize.width - patternSize) / 2f).roundToInt()
            val top = ((canvasSize.height - patternSize) / 2f).roundToInt()
            return x >= left && x < left + patternSize && y >= top && y < top + patternSize
        }
    }
}
