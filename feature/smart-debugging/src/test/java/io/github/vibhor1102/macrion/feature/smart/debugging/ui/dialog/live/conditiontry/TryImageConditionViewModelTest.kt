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
package io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.live.conditiontry

import android.content.Context
import android.graphics.Rect
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import io.github.vibhor1102.macrion.core.base.PlaybackPreview
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.model.condition.OCRAlphabet
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingRepository
import io.github.vibhor1102.macrion.core.processing.domain.model.DetectionState
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import io.github.vibhor1102.macrion.core.smart.debugging.domain.DebuggingRepository
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.live.DebugLiveEventConditionResult
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.live.DebugLiveEventOccurrence
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.live.DebugOcrCandidate
import io.github.vibhor1102.macrion.core.smart.debugging.domain.usecase.GetDebugLiveDetectionResultUseCase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

@OptIn(ExperimentalCoroutinesApi::class)
class TryImageConditionViewModelTest {

    @Test
    fun restartingDetectionKeepsTheSelectedThreshold() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val context = mock<Context>()
            val scenario = mock<Scenario>()
            val condition = mock<ScreenCondition.Image>()
            whenever(condition.threshold).thenReturn(4)
            val processing = mock<SmartProcessingRepository>()
            val preview = mock<PlaybackPreview>()
            whenever(processing.tryScreenCondition(context, scenario, condition)).thenReturn(preview)
            whenever(processing.detectionState).thenReturn(MutableStateFlow(DetectionState.INACTIVE))
            val settings = mock<SettingsRepository>()
            whenever(settings.maxToleratedDifferenceFlow).thenReturn(flowOf(20))
            val liveResults = mock<GetDebugLiveDetectionResultUseCase>()
            whenever(liveResults(filterNotFulfilled = false)).thenReturn(flowOf(null))
            val debugging = mock<DebuggingRepository>()
            whenever(debugging.isDebugViewEnabled()).thenReturn(false)
            val factory = viewModelFactory {
                initializer { TryImageConditionViewModel(liveResults, processing, settings, debugging) }
            }
            val model = ViewModelProvider.create(store, factory)[TryImageConditionViewModel::class]

            model.startTry(context, scenario, condition)
            model.stopTry()
            advanceUntilIdle()
            verify(processing, never()).tryScreenCondition(context, scenario, condition)

            model.initializePreview(condition)
            assertEquals(4, model.getSelectedThreshold())
            assertNull(model.takeThresholdChange())
            model.startTry(context, scenario, condition)
            advanceUntilIdle()

            model.setThreshold(12)
            model.stopTry()
            model.startTry(context, scenario, condition)
            advanceUntilIdle()

            assertEquals(12, model.getSelectedThreshold())
            assertEquals(12, model.takeThresholdChange())
            assertNull(model.takeThresholdChange())
            model.setThreshold(4)
            assertEquals(4, model.takeThresholdChange())
            verify(processing, times(2)).tryScreenCondition(context, scenario, condition)
            verify(preview).stop()
            verify(processing, never()).stopDetection()

            val legacyCondition = mock<ScreenCondition.Image>()
            whenever(legacyCondition.threshold).thenReturn(0)
            model.initializePreview(legacyCondition)
            assertEquals(1, model.getSelectedThreshold())
            assertNull(model.takeThresholdChange())
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun textConditionMapsOcrReadoutExactThresholdAndBoxToggle() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val searchArea = mock<Rect>()
            val candidateBounds = mock<Rect>()
            val condition = ScreenCondition.Text(
                id = Identifier(databaseId = 1L),
                eventId = Identifier(databaseId = 2L),
                name = "Start",
                threshold = 0,
                shouldBeDetected = true,
                priority = 0,
                text = "START",
                detectionArea = searchArea,
                alphabet = OCRAlphabet.LATIN,
            )
            val candidate = DebugOcrCandidate(candidateBounds, "START", 0.96, 1.0)
            val occurrence = DebugLiveEventOccurrence.Screen(
                event = mock(),
                fulfilled = true,
                fulfilledCount = 1,
                processingDurationMs = 12L,
                timestamp = 0L,
                conditionsResults = listOf(
                    DebugLiveEventConditionResult.Screen(
                        condition = condition,
                        isFulfilled = true,
                        isDetected = true,
                        confidenceRate = 1.0,
                        detectionArea = candidateBounds,
                        recognizedText = "START",
                        ocrCandidates = listOf(candidate),
                    ),
                ),
            )

            val processing = mock<SmartProcessingRepository>()
            whenever(processing.detectionState).thenReturn(MutableStateFlow(DetectionState.DETECTING))
            val settings = mock<SettingsRepository>()
            whenever(settings.maxToleratedDifferenceFlow).thenReturn(flowOf(20))
            val liveResults = mock<GetDebugLiveDetectionResultUseCase>()
            whenever(liveResults(filterNotFulfilled = false)).thenReturn(flowOf(occurrence))
            val debugging = mock<DebuggingRepository>()
            whenever(debugging.isDebugViewEnabled()).thenReturn(false)

            val factory = viewModelFactory {
                initializer { TryImageConditionViewModel(liveResults, processing, settings, debugging) }
            }
            val model = ViewModelProvider.create(store, factory)[TryImageConditionViewModel::class]
            model.initializePreview(condition)

            assertFalse(model.showOcrBoxes.value)
            model.toggleShowOcrBoxes()
            assertTrue(model.showOcrBoxes.value)

            val tryContext = mock<Context>()
            val tryScenario = mock<Scenario>()
            model.startTry(tryContext, tryScenario, condition)
            advanceUntilIdle()
            verify(processing).tryScreenCondition(tryContext, tryScenario, condition.copy(threshold = 20))

            val displayed = model.displayResults.first()!!
            assertTrue(displayed.positive)
            assertEquals("START", displayed.recognizedText)
            assertEquals(searchArea, displayed.searchArea)
            assertEquals(1, displayed.ocrCandidates.size)
            assertEquals("START", displayed.ocrCandidates.first().text)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }
}
