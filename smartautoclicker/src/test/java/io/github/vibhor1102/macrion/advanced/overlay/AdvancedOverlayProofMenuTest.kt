/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import android.app.Application
import android.app.Activity
import android.app.Dialog
import android.view.KeyEvent
import android.view.WindowManager
import dagger.hilt.EntryPoints
import io.github.vibhor1102.macrion.advanced.proof.PythonWorkerProofState
import io.github.vibhor1102.macrion.advanced.proof.PythonWorkerProofStatus
import io.github.vibhor1102.macrion.advanced.storage.AdvancedSettingValue
import io.github.vibhor1102.macrion.core.common.overlays.di.OverlaysEntryPoint
import io.github.vibhor1102.macrion.core.common.overlays.manager.OverlayManager
import io.github.vibhor1102.macrion.core.common.overlays.R as OverlaysR
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Exercise the diagnostic's control callbacks without Android window creation or capture. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AdvancedOverlayProofMenuTest {
    private val state = MutableStateFlow(OverlayMacroProofState(
        phase = OverlayMacroProofPhase.LOADED,
        targetAreaValid = true,
    ))
    private var playCalls = 0
    private var stopCalls = 0
    private var closeCalls = 0
    private var captureCalls = 0
    private var colorCaptureCalls = 0
    private var editorCalls = 0
    private val menu = AdvancedOverlayProofMenu(
        state = state,
        onPlay = {
            playCalls++
            state.value = state.value.copy(run = PythonWorkerProofState(status = PythonWorkerProofStatus.STARTING))
        },
        onStopRun = { stopCalls++ },
        onSettingsUpdated = { _: Map<String, AdvancedSettingValue> -> },
        onClose = { closeCalls++ },
        onCaptureTarget = { captureCalls++ },
        onCaptureColor = { colorCaptureCalls++ },
        onEditMacro = { editorCalls++ },
    )

    @Test
    fun `Play Stop and Close bypass shared debounce`() {
        assertFalse(shouldDebounce(runButtonId()))
        assertFalse(shouldDebounce(closeButtonId()))
    }

    @Test
    fun `Editor Inputs Capture Feedback and Move keep normal shared debounce`() {
        assertTrue(shouldDebounce(editorButtonId()))
        assertTrue(shouldDebounce(inputsButtonId()))
        assertTrue(shouldDebounce(captureButtonId()))
        assertTrue(shouldDebounce(colorCaptureButtonId()))
        assertTrue(shouldDebounce(feedbackButtonId()))
        assertTrue(shouldDebounce(OverlaysR.id.btn_move))
    }

    @Test
    fun `run button dispatches Play then Stop to the host callback`() {
        click(runButtonId())
        assertEquals(1, playCalls)
        assertEquals(PythonWorkerProofStatus.STARTING, state.value.run.status)

        click(runButtonId())
        assertEquals(1, stopCalls)
        assertEquals(1, playCalls)
    }

    @Test
    fun `editor gear opens the stopped macro without starting or stopping a run`() {
        for (status in listOf(
            PythonWorkerProofStatus.IDLE,
            PythonWorkerProofStatus.COMPLETED,
            PythonWorkerProofStatus.STOPPED,
            PythonWorkerProofStatus.ERROR,
        )) {
            state.value = state.value.copy(run = PythonWorkerProofState(status = status))
            click(editorButtonId())
        }
        assertEquals(4, editorCalls)
        assertEquals(0, playCalls)
        assertEquals(0, stopCalls)
    }

    @Test
    fun `editor gear rejects stale clicks during active busy or unloaded states`() {
        val ready = state.value
        val blockedStates = listOf(
            ready.copy(settingsSaving = true),
            ready.copy(imageCaptureBusy = true),
            ready.copy(editorOpen = true),
        ) + listOf(
            PythonWorkerProofStatus.STARTING,
            PythonWorkerProofStatus.RUNNING,
            PythonWorkerProofStatus.STOPPING,
        ).map { ready.copy(run = PythonWorkerProofState(status = it)) } +
            OverlayMacroProofPhase.entries.filter { it != OverlayMacroProofPhase.LOADED }
                .map { ready.copy(phase = it) }
        for (blocked in blockedStates) {
            state.value = blocked
            click(editorButtonId())
        }
        assertEquals(0, editorCalls)
        assertEquals(0, playCalls)
        assertEquals(0, stopCalls)
    }

    @Test
    fun `Inputs stays available during a run without opening the macro editor`() {
        val app = RuntimeEnvironment.getApplication()
        val overlays = mockk<OverlayManager>(relaxed = true)
        val entryPoint = mockk<OverlaysEntryPoint>()
        every { entryPoint.overlayManager() } returns overlays
        mockkStatic(EntryPoints::class)
        try {
            every { EntryPoints.get(app, OverlaysEntryPoint::class.java) } returns entryPoint
            menu.context = app
            state.value = state.value.copy(run = PythonWorkerProofState(status = PythonWorkerProofStatus.RUNNING))
            click(inputsButtonId())
            verify(exactly = 1) {
                overlays.navigateTo(app, ofType<AdvancedOverlayProofSettingsDialog>(), false)
            }
            assertEquals(0, editorCalls)
            assertEquals(0, playCalls)
            assertEquals(0, stopCalls)

            val running = state.value
            val blockedStates = listOf(
                running.copy(imageCaptureBusy = true),
                running.copy(editorOpen = true),
            ) + OverlayMacroProofPhase.entries.filter { it != OverlayMacroProofPhase.LOADED }
                .map { running.copy(phase = it) }
            for (blocked in blockedStates) {
                state.value = blocked
                click(inputsButtonId())
            }
            verify(exactly = 1) {
                overlays.navigateTo(app, ofType<AdvancedOverlayProofSettingsDialog>(), false)
            }
        } finally {
            unmockkStatic(EntryPoints::class)
        }
    }

    @Test
    fun `a pending settings save blocks Play but leaves Stop and Close available`() {
        state.value = state.value.copy(settingsSaving = true)
        click(runButtonId())
        assertEquals(0, playCalls)
        state.value = state.value.copy(run = PythonWorkerProofState(status = PythonWorkerProofStatus.RUNNING))
        click(runButtonId())
        click(closeButtonId())
        assertEquals(1, stopCalls)
        assertEquals(1, closeCalls)
        assertEquals(0, playCalls)
        state.value = state.value.copy(settingsSaving = false, run = PythonWorkerProofState())
        click(runButtonId())
        assertEquals(1, playCalls)
    }

    @Test
    fun `Stop reaches the host for every active run state`() {
        for (status in listOf(PythonWorkerProofStatus.STARTING, PythonWorkerProofStatus.RUNNING, PythonWorkerProofStatus.STOPPING)) {
            state.value = state.value.copy(run = PythonWorkerProofState(status = status))
            click(runButtonId())
        }
        assertEquals(3, stopCalls)
        assertEquals(0, playCalls)
    }

    @Test
    fun `Close dispatches its host callback during a run`() {
        state.value = state.value.copy(run = PythonWorkerProofState(status = PythonWorkerProofStatus.RUNNING))
        click(closeButtonId())
        assertEquals(1, closeCalls)
        assertEquals(0, stopCalls)
    }

    @Test
    fun `Capture dispatches only when the loaded macro has completely stopped`() {
        assertTrue(state.value.canCaptureTarget)
        click(captureButtonId())
        click(colorCaptureButtonId())
        assertEquals(1, captureCalls)
        assertEquals(1, colorCaptureCalls)
        assertEquals(0, playCalls)
        assertEquals(0, stopCalls)

        for (status in listOf(PythonWorkerProofStatus.STARTING, PythonWorkerProofStatus.RUNNING, PythonWorkerProofStatus.STOPPING)) {
            state.value = state.value.copy(run = PythonWorkerProofState(status = status))
            assertFalse("Capture must be unavailable while $status", state.value.canCaptureTarget)
            click(captureButtonId())
            click(colorCaptureButtonId())
        }
        assertEquals(1, captureCalls)
        assertEquals(1, colorCaptureCalls)
    }

    @Test
    fun `Capture rejects stale clicks while saving busy hidden or invalid`() {
        val ready = state.value
        val blockedStates = listOf(
            ready.copy(settingsSaving = true),
            ready.copy(imageCaptureBusy = true),
            ready.copy(targetVisible = false),
            ready.copy(targetAreaValid = false),
        )
        for (blocked in blockedStates) {
            state.value = blocked
            assertFalse(blocked.canCaptureTarget)
            click(captureButtonId())
            click(colorCaptureButtonId())
        }
        assertEquals(0, captureCalls)
        assertEquals(0, colorCaptureCalls)

        state.value = ready
        click(captureButtonId())
        click(colorCaptureButtonId())
        assertEquals(1, captureCalls)
        assertEquals(1, colorCaptureCalls)
    }

    @Test
    fun `Capture remains unavailable in every unloaded phase`() {
        for (phase in OverlayMacroProofPhase.entries.filter { it != OverlayMacroProofPhase.LOADED }) {
            state.value = state.value.copy(phase = phase)
            assertFalse("Capture must be unavailable in $phase", state.value.canCaptureTarget)
            click(captureButtonId())
            click(colorCaptureButtonId())
        }
        assertEquals(0, captureCalls)
        assertEquals(0, colorCaptureCalls)
    }

    @Test
    fun `Capture is available after completion stop or a contained run error`() {
        for (status in listOf(PythonWorkerProofStatus.COMPLETED, PythonWorkerProofStatus.STOPPED, PythonWorkerProofStatus.ERROR)) {
            state.value = state.value.copy(run = PythonWorkerProofState(status = status))
            assertTrue("Capture must be available again after $status", state.value.canCaptureTarget)
            click(captureButtonId())
            click(colorCaptureButtonId())
        }
        assertEquals(3, captureCalls)
        assertEquals(3, colorCaptureCalls)
    }

    @Test
    fun `an image capture blocks Play but keeps Close available`() {
        state.value = state.value.copy(imageCaptureBusy = true)
        assertFalse(state.value.canPlay)
        assertFalse(state.value.canCaptureTarget)
        click(runButtonId())
        click(captureButtonId())
        click(colorCaptureButtonId())
        click(closeButtonId())
        assertEquals(0, playCalls)
        assertEquals(0, captureCalls)
        assertEquals(0, colorCaptureCalls)
        assertEquals(1, closeCalls)

        state.value = state.value.copy(imageCaptureBusy = false)
        assertTrue(state.value.canPlay)
        click(runButtonId())
        assertEquals(1, playCalls)
    }

    @Test
    fun `Stop key reaches host callback from toolbar settings and feedback dialog`() {
        state.value = state.value.copy(run = PythonWorkerProofState(status = PythonWorkerProofStatus.RUNNING))
        val settings = AdvancedOverlayProofSettingsDialog(state, {}, { stopCalls++ })
        val feedback = AdvancedOverlayFeedbackDialog(state, { stopCalls++ }, { closeCalls++ })
        for (overlay in listOf(menu, settings, feedback)) {
            val onKeyEvent = overlay.javaClass.getDeclaredMethod("onKeyEvent", KeyEvent::class.java)
                .apply { isAccessible = true }
            assertTrue(onKeyEvent.invoke(overlay, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN)) as Boolean)
            assertTrue(onKeyEvent.invoke(overlay, KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_DOWN)) as Boolean)
        }
        assertEquals(3, stopCalls)
        assertEquals(0, closeCalls)
    }

    @Test
    fun `feedback leaves underlying screen colors and outside gestures unchanged`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        try {
            val dialog = Dialog(activity)
            dialog.window!!.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            dialog.window!!.setDimAmount(0.6f)
            AdvancedOverlayFeedbackDialog(state, { stopCalls++ }, { closeCalls++ }).onDialogCreated(dialog)
            val attributes = dialog.window!!.attributes
            assertEquals(0, attributes.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            assertTrue(attributes.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL != 0)
            assertEquals(0f, attributes.dimAmount, 0f)
            assertEquals(0, stopCalls)
            assertEquals(0, closeCalls)
        } finally {
            activity.finish()
        }
    }

    @Test
    fun `feedback reopens cleanup failure details without stopping or closing retained session`() {
        val app = RuntimeEnvironment.getApplication()
        val overlays = mockk<OverlayManager>(relaxed = true)
        val entryPoint = mockk<OverlaysEntryPoint>()
        every { entryPoint.overlayManager() } returns overlays
        mockkStatic(EntryPoints::class)
        try {
            every { EntryPoints.get(app, OverlaysEntryPoint::class.java) } returns entryPoint
            menu.context = app
            state.value = state.value.copy(
                phase = OverlayMacroProofPhase.CLOSING,
                events = listOf("Capture cleanup failed; retry Close"),
            )
            click(feedbackButtonId())
            verify(exactly = 1) {
                overlays.navigateTo(app, ofType<AdvancedOverlayFeedbackDialog>(), false)
            }
            assertEquals(0, playCalls)
            assertEquals(0, stopCalls)
            assertEquals(0, closeCalls)

            val retained = state.value
            for (blocked in listOf(
                retained.copy(imageCaptureBusy = true),
                retained.copy(phase = OverlayMacroProofPhase.EMPTY),
                retained.copy(phase = OverlayMacroProofPhase.LOADING),
                retained.copy(phase = OverlayMacroProofPhase.ERROR),
            )) {
                state.value = blocked
                click(feedbackButtonId())
            }
            verify(exactly = 1) {
                overlays.navigateTo(app, ofType<AdvancedOverlayFeedbackDialog>(), false)
            }
        } finally {
            unmockkStatic(EntryPoints::class)
        }
    }

    @Test
    fun `feedback Stop key stays available through cleanup and consumes its release after stop`() {
        val feedback = AdvancedOverlayFeedbackDialog(state, {
            stopCalls++
            state.value = state.value.copy(run = PythonWorkerProofState(status = PythonWorkerProofStatus.STOPPED))
        }, { closeCalls++ })
        val onKeyEvent = feedback.javaClass.getDeclaredMethod("onKeyEvent", KeyEvent::class.java)
            .apply { isAccessible = true }
        for (status in listOf(PythonWorkerProofStatus.STARTING, PythonWorkerProofStatus.RUNNING, PythonWorkerProofStatus.STOPPING)) {
            state.value = state.value.copy(run = PythonWorkerProofState(status = status))
            assertTrue(onKeyEvent.invoke(feedback, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN)) as Boolean)
            assertTrue(onKeyEvent.invoke(feedback, KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_DOWN)) as Boolean)
        }
        assertEquals(3, stopCalls)
        assertEquals(0, closeCalls)
        assertFalse(onKeyEvent.invoke(feedback, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN)) as Boolean)
        assertFalse(onKeyEvent.invoke(feedback, KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_DOWN)) as Boolean)
    }

    private fun click(viewId: Int) {
        menu.javaClass.getDeclaredMethod("onMenuItemClicked", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(menu, viewId)
    }

    private fun shouldDebounce(viewId: Int): Boolean {
        val method = menu.javaClass.getDeclaredMethod("shouldDebounceMenuItemClick", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }
        return method.invoke(menu, viewId) as Boolean
    }

    private fun runButtonId(): Int = field("runButtonId")
    private fun inputsButtonId(): Int = field("inputsButtonId")
    private fun editorButtonId(): Int = field("editorButtonId")
    private fun captureButtonId(): Int = field("captureButtonId")
    private fun colorCaptureButtonId(): Int = field("colorCaptureButtonId")
    private fun feedbackButtonId(): Int = field("feedbackButtonId")
    private fun closeButtonId(): Int = field("closeButtonId")

    private fun field(name: String): Int = menu.javaClass.getDeclaredField(name).run {
        isAccessible = true
        getInt(menu)
    }
}
