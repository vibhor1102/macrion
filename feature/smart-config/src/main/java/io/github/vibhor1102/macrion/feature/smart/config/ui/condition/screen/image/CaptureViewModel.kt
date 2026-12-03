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
import android.util.Log

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope

import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingRepository
import io.github.vibhor1102.macrion.core.display.recorder.DisplayRecorder
import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.IO
import io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.captureForEditor
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.common.tutorial.domain.MonitoredViewsManager
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.monitoring.MonitoredViewType
import io.github.vibhor1102.macrion.feature.smart.config.data.ScenarioEditor
import io.github.vibhor1102.macrion.feature.smart.config.domain.EditionRepository
import io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.selector.CaptureSelection

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

class CaptureViewModel @Inject constructor(
    @param:Dispatcher(IO) private val ioDispatcher: CoroutineDispatcher,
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
        screenshotJob = viewModelScope.launch {
            resultCallback(displayRecorder.captureForEditor(ioDispatcher))
            monitoredViewsManager.notifyClick(MonitoredViewType.SCREEN_CONDITION_CAPTURE_MENU_BUTTON_CAPTURE)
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
     * @param selection the screenshot and bounds selected when the user confirmed.
     */
    internal fun createImageCondition(
        draft: ScenarioEditor.EventDraft,
        context: Context,
        selection: CaptureSelection,
        completed: (ScreenCondition.Image?) -> Unit,
    ) {
        conditionSaveJob?.cancel()
        conditionSaveJob = viewModelScope.launch {
            val (area, screenshot) = selection
            var ownedCrop: Bitmap? = null
            val condition = try {
                val crop = withContext(ioDispatcher) {
                    Bitmap.createBitmap(screenshot, area.left, area.top, area.width(), area.height()).also {
                        // A full-image crop can return the source bitmap, which the preview still uses.
                        if (it !== screenshot) ownedCrop = it
                    }
                }
                editionRepository.createImageCondition(draft, context, area, crop)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e(TAG, "Could not save the captured image condition", error)
                null
            } finally {
                // This also runs if cancellation prevents the crop from returning to the UI dispatcher.
                ownedCrop?.recycle()
            }
            completed(condition)
        }
    }
}

private const val TAG = "CaptureViewModel"
