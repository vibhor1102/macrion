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
package io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.image

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Log

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope

import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingRepository
import io.github.vibhor1102.macrion.core.display.recorder.DisplayRecorder
import io.github.vibhor1102.macrion.core.display.recorder.ScreenCaptureException
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.common.tutorial.domain.MonitoredViewsManager
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.monitoring.MonitoredViewType
import io.github.vibhor1102.macrion.feature.smart.config.data.ScenarioEditor
import io.github.vibhor1102.macrion.feature.smart.config.domain.EditionRepository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import kotlin.time.Duration.Companion.milliseconds

class CaptureViewModel @Inject constructor(
    private val displayRecorder: DisplayRecorder,
    private val smartProcessingRepository: SmartProcessingRepository,
    private val editionRepository: EditionRepository,
    private val monitoredViewsManager: MonitoredViewsManager,
) : ViewModel()  {

    private var screenshotJob: Job? = null
    private var conditionSaveJob: Job? = null

    fun needsScreenCapture(): Boolean = smartProcessingRepository.isFullyStopped()

    fun takeScreenshot(resultCallback: (Bitmap?) -> Unit) {
        cancelScreenshot()
        screenshotJob = viewModelScope.launch(Dispatchers.IO) {
            delay(200L.milliseconds)
            val screenshot = try {
                displayRecorder.takeScreenshot()
            } catch (error: ScreenCaptureException) {
                Log.w(TAG, "Could not capture a screenshot", error)
                null
            }

            withContext(Dispatchers.Main) {
                resultCallback(screenshot)
                monitoredViewsManager.notifyClick(MonitoredViewType.SCREEN_CONDITION_CAPTURE_MENU_BUTTON_CAPTURE)
            }
        }
    }

    fun cancelScreenshot() {
        screenshotJob?.cancel()
        screenshotJob = null
    }

    fun cancelCapture() {
        cancelScreenshot()
        conditionSaveJob?.cancel()
        conditionSaveJob = null
    }

    /**
     * Create a new condition with the default values from configuration.
     *
     * @param draft the event draft that opened the capture menu.
     * @param context the Android Context.
     * @param area the area of the condition to create.
     * @param bitmap the image for the condition to create.
     */
    internal fun createImageCondition(
        draft: ScenarioEditor.EventDraft,
        context: Context,
        area: Rect,
        bitmap: Bitmap,
        completed: (ScreenCondition.Image?) -> Unit,
    ) {
        conditionSaveJob?.cancel()
        conditionSaveJob = viewModelScope.launch {
            val condition = try {
                editionRepository.createImageCondition(draft, context, area, bitmap)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e(TAG, "Could not save the captured image condition", error)
                null
            }
            completed(condition)
        }
    }
}

private const val TAG = "CaptureViewModel"
