/*
 * Copyright (C) 2026 Kevin Buzeau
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
package io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.color.capture

import android.graphics.Bitmap
import android.graphics.PointF
import android.util.Log
import androidx.annotation.ColorInt
import androidx.core.graphics.get
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope

import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingRepository
import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.Main
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.IO
import io.github.vibhor1102.macrion.core.display.config.DisplayConfigManager
import io.github.vibhor1102.macrion.core.display.recorder.DisplayRecorder
import io.github.vibhor1102.macrion.core.display.recorder.ScreenCaptureException
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.monitoring.MonitoredViewType
import io.github.vibhor1102.macrion.core.common.tutorial.domain.MonitoredViewsManager
import io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.color.extensions.toRgbaHexString
import io.github.vibhor1102.macrion.feature.smart.debugging.R

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

import javax.inject.Inject
import kotlin.time.Duration.Companion.milliseconds

class ColorCaptureViewModel @Inject constructor(
    @param:Dispatcher(Main) private val mainDispatcher: CoroutineDispatcher,
    @param:Dispatcher(IO) private val ioDispatcher: CoroutineDispatcher,
    private val displayConfigManager: DisplayConfigManager,
    private val displayRecorder: DisplayRecorder,
    private val smartProcessingRepository: SmartProcessingRepository,
    private val monitoredViewsManager: MonitoredViewsManager,
) : ViewModel() {

    private var screenshotJob: Job? = null

    private val _uiState: MutableStateFlow<ColorCaptureUiState> = MutableStateFlow(screenshotSelectionState())
    val uiState: StateFlow<ColorCaptureUiState> = _uiState


    fun needsScreenCapture(): Boolean = smartProcessingRepository.isFullyStopped()

    fun getPixelSelection(): Pair<PointF, Int>? {
        val pixelSelectionState = uiState.value.pixelSelectionUiState ?: return null
        val selectedPosition = pixelSelectionState.selectedPosition ?: return null
        val selectedColor = pixelSelectionState.selectedColor ?: return null

        return selectedPosition to selectedColor
    }

    fun captureScreen(initialPosition: PointF? = null, onCaptureFailed: (() -> Unit)? = null) {
        screenshotJob?.cancel()
        _uiState.value = capturingState()

        screenshotJob = viewModelScope.launch(mainDispatcher) {
            // Wait for the toolbar to hide before acquiring a frame.
            delay(200L.milliseconds)
            val screenshot = try {
                withContext(ioDispatcher) { displayRecorder.takeScreenshot() }
            } catch (error: ScreenCaptureException) {
                Log.w(TAG, "Could not capture a screenshot", error)
                null
            }
            currentCoroutineContext().ensureActive()
            if (screenshot == null) {
                _uiState.value = screenshotSelectionState()
                onCaptureFailed?.invoke()
            } else {
                _uiState.value = pixelSelectionState(screenshot, initialPosition)
                monitoredViewsManager.notifyClick(MonitoredViewType.SCREEN_CONDITION_CAPTURE_MENU_BUTTON_CAPTURE)
            }
        }
    }

    fun cancelCapture() {
        screenshotJob?.cancel()
        screenshotJob = null
        _uiState.value = screenshotSelectionState()
    }

    fun updateSelectedPosition(position: PointF?) {
        _uiState.update { currentState ->
            val currentPixelSelectionState = currentState.pixelSelectionUiState
            if (currentState.captureStep != ColorCaptureMenuStep.PIXEL_SELECTION || currentPixelSelectionState == null)
                currentState
            else {
                val selectorColor = currentState.pixelSelectionUiState.screenshot.getPixelColor(position)
                currentState.copy(
                    topButtonEnabled = position != null,
                    pixelSelectionUiState = currentState.pixelSelectionUiState.copy(
                        selectedPosition = position,
                        selectedColor = selectorColor,
                        selectedColorDisplayText = selectorColor.toRgbaHexString(),
                    )
                )
            }
        }
    }

    private fun screenshotSelectionState(): ColorCaptureUiState =
        ColorCaptureUiState(
            captureStep = ColorCaptureMenuStep.SCREENSHOT_SELECTION,
            menuVisibility = true,
            topButtonIcon = R.drawable.ic_capture,
            topButtonEnabled = true,
            showHideButtonEnabled = false,
        )

    private fun capturingState(): ColorCaptureUiState =
        ColorCaptureUiState(
            captureStep = ColorCaptureMenuStep.CAPTURING,
            menuVisibility = false,
            topButtonIcon = R.drawable.ic_color_validate,
            topButtonEnabled = false,
            showHideButtonEnabled = false,
        )

    private fun pixelSelectionState(screenshot: Bitmap, initialPosition: PointF?): ColorCaptureUiState {
        val displaySize = displayConfigManager.displayConfig.sizePx
        val position = initialPosition ?: PointF(displaySize.x / 2f, displaySize.y / 2f)
        val selectorColor = screenshot.getPixelColor(position)

        return ColorCaptureUiState(
            captureStep = ColorCaptureMenuStep.PIXEL_SELECTION,
            menuVisibility = true,
            topButtonIcon = R.drawable.ic_color_validate,
            topButtonEnabled = true,
            showHideButtonEnabled = true,
            pixelSelectionUiState = PixelSelectionUiState(
                screenshot = screenshot,
                selectedPosition = position,
                selectedColor = selectorColor,
                selectedColorDisplayText = selectorColor.toRgbaHexString(),
            ),
        )
    }

    /** @return the color of the pixel in the screenshot as a [ColorInt]. */
    @ColorInt
    private fun Bitmap.getPixelColor(position: PointF?): Int =
        if (position == null) 0
        else get(
            position.x.toInt().coerceIn(0, width - 1),
            position.y.toInt().coerceIn(0, height - 1),
        )
}

private const val TAG = "ColorCaptureViewModel"
