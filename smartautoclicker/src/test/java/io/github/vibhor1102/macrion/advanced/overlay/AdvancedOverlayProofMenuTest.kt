/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import android.app.Application
import android.view.KeyEvent
import io.github.vibhor1102.macrion.advanced.proof.PythonWorkerProofState
import io.github.vibhor1102.macrion.advanced.proof.PythonWorkerProofStatus
import io.github.vibhor1102.macrion.advanced.storage.AdvancedSettingValue
import io.github.vibhor1102.macrion.core.common.overlays.R as OverlaysR
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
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
    )

    @Test
    fun `Play Stop and Close bypass shared debounce`() {
        assertFalse(shouldDebounce(runButtonId()))
        assertFalse(shouldDebounce(closeButtonId()))
    }

    @Test
    fun `Settings Capture and Move keep normal shared debounce`() {
        assertTrue(shouldDebounce(settingsButtonId()))
        assertTrue(shouldDebounce(captureButtonId()))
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
        assertEquals(1, captureCalls)
        assertEquals(0, playCalls)
        assertEquals(0, stopCalls)

        for (status in listOf(PythonWorkerProofStatus.STARTING, PythonWorkerProofStatus.RUNNING, PythonWorkerProofStatus.STOPPING)) {
            state.value = state.value.copy(run = PythonWorkerProofState(status = status))
            assertFalse("Capture must be unavailable while $status", state.value.canCaptureTarget)
            click(captureButtonId())
        }
        assertEquals(1, captureCalls)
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
        }
        assertEquals(0, captureCalls)

        state.value = ready
        click(captureButtonId())
        assertEquals(1, captureCalls)
    }

    @Test
    fun `Capture remains unavailable in every unloaded phase`() {
        for (phase in OverlayMacroProofPhase.entries.filter { it != OverlayMacroProofPhase.LOADED }) {
            state.value = state.value.copy(phase = phase)
            assertFalse("Capture must be unavailable in $phase", state.value.canCaptureTarget)
            click(captureButtonId())
        }
        assertEquals(0, captureCalls)
    }

    @Test
    fun `Capture is available after completion stop or a contained run error`() {
        for (status in listOf(PythonWorkerProofStatus.COMPLETED, PythonWorkerProofStatus.STOPPED, PythonWorkerProofStatus.ERROR)) {
            state.value = state.value.copy(run = PythonWorkerProofState(status = status))
            assertTrue("Capture must be available again after $status", state.value.canCaptureTarget)
            click(captureButtonId())
        }
        assertEquals(3, captureCalls)
    }

    @Test
    fun `an image capture blocks Play but keeps Close available`() {
        state.value = state.value.copy(imageCaptureBusy = true)
        assertFalse(state.value.canPlay)
        assertFalse(state.value.canCaptureTarget)
        click(runButtonId())
        click(captureButtonId())
        click(closeButtonId())
        assertEquals(0, playCalls)
        assertEquals(0, captureCalls)
        assertEquals(1, closeCalls)

        state.value = state.value.copy(imageCaptureBusy = false)
        assertTrue(state.value.canPlay)
        click(runButtonId())
        assertEquals(1, playCalls)
    }

    @Test
    fun `Stop key reaches host callback from toolbar and settings dialog`() {
        state.value = state.value.copy(run = PythonWorkerProofState(status = PythonWorkerProofStatus.RUNNING))
        val settings = AdvancedOverlayProofSettingsDialog(state, {}, { stopCalls++ })
        for (overlay in listOf(menu, settings)) {
            val onKeyEvent = overlay.javaClass.getDeclaredMethod("onKeyEvent", KeyEvent::class.java)
                .apply { isAccessible = true }
            assertTrue(onKeyEvent.invoke(overlay, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN)) as Boolean)
            assertTrue(onKeyEvent.invoke(overlay, KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_DOWN)) as Boolean)
        }
        assertEquals(2, stopCalls)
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
    private fun settingsButtonId(): Int = field("settingsButtonId")
    private fun captureButtonId(): Int = field("captureButtonId")
    private fun closeButtonId(): Int = field("closeButtonId")

    private fun field(name: String): Int = menu.javaClass.getDeclaredField(name).run {
        isAccessible = true
        getInt(menu)
    }
}
