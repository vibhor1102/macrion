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
package io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.image

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build

import io.github.vibhor1102.macrion.core.common.tutorial.domain.MonitoredViewsManager
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.monitoring.MonitoredViewType
import io.github.vibhor1102.macrion.core.display.recorder.DisplayRecorder
import io.github.vibhor1102.macrion.core.display.recorder.ScreenCaptureException
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.feature.smart.config.data.ScenarioEditor
import io.github.vibhor1102.macrion.feature.smart.config.domain.EditionRepository

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.verify

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain

import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class CaptureViewModelTest {

    private val scheduler = TestCoroutineScheduler()
    private val main = StandardTestDispatcher(scheduler, "Main")
    private val io = StandardTestDispatcher(scheduler, "IO")
    private val displayRecorder: DisplayRecorder = mockk()
    private val editionRepository: EditionRepository = mockk()
    private val monitoredViews: MonitoredViewsManager = mockk(relaxed = true)
    private val draft = ScenarioEditor.EventDraft()
    private lateinit var viewModel: CaptureViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(main)
        viewModel = CaptureViewModel(io, displayRecorder, mockk(), editionRepository, monitoredViews)
    }

    @After
    fun tearDown() {
        viewModel.cancelCapture()
        scheduler.runCurrent()
        Dispatchers.resetMain()
    }

    @Test
    fun screenshotDeliversTheBitmapAndTutorialEvent() = runTest(main) {
        val bitmap = mockk<Bitmap>()
        coEvery { displayRecorder.takeScreenshot() } returns bitmap
        val callback = mockk<(Bitmap?) -> Unit>(relaxed = true)

        viewModel.takeScreenshot(callback)
        advanceUntilIdle()

        verify(exactly = 1) { callback(bitmap) }
        verify(exactly = 1) { monitoredViews.notifyClick(MonitoredViewType.SCREEN_CONDITION_CAPTURE_MENU_BUTTON_CAPTURE) }
    }

    @Test
    fun screenshotReportsAnEmptyFrameQueue() = runTest(main) {
        coEvery { displayRecorder.takeScreenshot() } returns null
        val callback = mockk<(Bitmap?) -> Unit>(relaxed = true)

        viewModel.takeScreenshot(callback)
        advanceUntilIdle()

        verify(exactly = 1) { callback(null) }
    }

    @Test
    fun screenshotReportsUnavailableCaptureAsNoFrame() = runTest(main) {
        coEvery { displayRecorder.takeScreenshot() } throws ScreenCaptureException(IOException())
        val callback = mockk<(Bitmap?) -> Unit>(relaxed = true)

        viewModel.takeScreenshot(callback)
        advanceUntilIdle()

        verify(exactly = 1) { callback(null) }
    }

    @Test
    fun cancellingAnInFlightScreenshotSkipsTheUiAndTutorialCallbacks() = runTest(main) {
        var started = false
        var stopped = false
        coEvery { displayRecorder.takeScreenshot() } coAnswers {
            started = true
            try {
                awaitCancellation()
            } finally {
                stopped = true
            }
        }
        val callback = mockk<(Bitmap?) -> Unit>(relaxed = true)
        viewModel.takeScreenshot(callback)
        advanceUntilIdle()
        assertTrue(started)

        viewModel.cancelScreenshot()
        runCurrent()

        assertTrue(stopped)
        verify(exactly = 0) { callback(any()) }
        verify(exactly = 0) { monitoredViews.notifyClick(any()) }
    }

    @Test
    fun cancellingDuringTheHandoffRecyclesTheUndeliveredBitmap() = runTest(main) {
        val bitmap = mockk<Bitmap>(relaxed = true)
        coEvery { displayRecorder.takeScreenshot() } coAnswers {
            viewModel.cancelScreenshot()
            bitmap
        }
        val callback = mockk<(Bitmap?) -> Unit>(relaxed = true)

        viewModel.takeScreenshot(callback)
        advanceUntilIdle()

        verify(exactly = 1) { bitmap.recycle() }
        verify(exactly = 0) { callback(any()) }
        verify(exactly = 0) { monitoredViews.notifyClick(any()) }
    }

    @Test
    fun creatingAnImageConditionSavesTheDraftAndDeliversTheResult() = runTest(main) {
        val context = mockk<Context>()
        val area = mockk<Rect>()
        val bitmap = mockk<Bitmap>()
        val condition = mockk<ScreenCondition.Image>()
        coEvery { editionRepository.createImageCondition(draft, context, area, bitmap) } returns condition
        val callback = mockk<(ScreenCondition.Image?) -> Unit>(relaxed = true)

        viewModel.createImageCondition(draft, context, area, bitmap, callback)
        runCurrent()

        coVerify(exactly = 1) { editionRepository.createImageCondition(draft, context, area, bitmap) }
        verify(exactly = 1) { callback(condition) }
    }

    @Test
    fun creatingAnImageConditionReportsAWriteFailure() = runTest(main) {
        coEvery { editionRepository.createImageCondition(draft, any(), any(), any()) } throws IOException("write failed")
        val callback = mockk<(ScreenCondition.Image?) -> Unit>(relaxed = true)

        viewModel.createImageCondition(draft, mockk(), mockk(), mockk(), callback)
        runCurrent()

        verify(exactly = 1) { callback(null) }
    }

    @Test
    fun stoppingTheCaptureCancelsThePendingSaveCallback() = runTest(main) {
        var started = false
        var stopped = false
        coEvery { editionRepository.createImageCondition(draft, any(), any(), any()) } coAnswers {
            started = true
            try {
                awaitCancellation()
            } finally {
                stopped = true
            }
        }
        val callback = mockk<(ScreenCondition.Image?) -> Unit>(relaxed = true)

        viewModel.createImageCondition(draft, mockk(), mockk(), mockk(), callback)
        runCurrent()
        assertTrue(started)
        viewModel.cancelCapture()
        runCurrent()

        assertTrue(stopped)
        verify(exactly = 0) { callback(any()) }
    }
}
