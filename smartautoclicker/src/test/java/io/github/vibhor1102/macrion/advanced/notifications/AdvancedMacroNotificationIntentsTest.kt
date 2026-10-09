/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.notifications

import android.app.Application
import android.content.Intent
import io.github.vibhor1102.macrion.advanced.navigation.AdvancedAlphaNavigation
import io.github.vibhor1102.macrion.advanced.overlay.GeneralMacroOverlayActivity
import io.github.vibhor1102.macrion.advanced.overlay.OverlayMacroProofHostService
import io.github.vibhor1102.macrion.advanced.overlay.OverlayMacroProofPhase
import io.github.vibhor1102.macrion.advanced.overlay.OverlayMacroProofState
import io.github.vibhor1102.macrion.advanced.proof.PythonWorkerProofState
import io.github.vibhor1102.macrion.advanced.proof.PythonWorkerProofStatus
import io.github.vibhor1102.macrion.advanced.source.AdvancedMacroEditorEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AdvancedMacroNotificationIntentsTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val ready = OverlayMacroProofState(
        phase = OverlayMacroProofPhase.LOADED, macroId = "macro-a", macroName = "Battle",
        generalOverlay = true, targetAreaValid = true,
    )

    @Test
    fun `notification opens the macro launcher with exact session identity`() {
        val intent = AdvancedMacroNotificationIntents.contentIntent(context, "macro-a", "load-a")
        assertEquals(GeneralMacroOverlayActivity::class.java.name, intent.component?.className)
        assertEquals("macro-a", intent.getStringExtra(AdvancedAlphaNavigation.EXTRA_MACRO_ID))
        assertEquals("load-a", intent.getStringExtra(AdvancedMacroNotificationIntents.EXTRA_SESSION_TOKEN))
        assertTrue(intent.getBooleanExtra(AdvancedMacroEditorEntry.EXTRA_AUTHORING, false))
        assertFalse(intent.getBooleanExtra(AdvancedAlphaNavigation.EXTRA_RETURN_AFTER_LOAD, false))
    }

    @Test
    fun `notification actions target the internal host service directly`() {
        val intent = action(AdvancedMacroNotificationAction.PLAY)
        assertEquals(OverlayMacroProofHostService::class.java.name, intent.component?.className)
        assertEquals(AdvancedMacroNotificationAction.PLAY, read(intent))
    }

    @Test
    fun `different loaded sessions cannot update each other's pending intents`() {
        assertNotEquals(
            AdvancedMacroNotificationIntents.contentPendingIntent(context, "macro-a", "load-a"),
            AdvancedMacroNotificationIntents.contentPendingIntent(context, "macro-a", "load-b"),
        )
        assertNotEquals(
            AdvancedMacroNotificationIntents.actionPendingIntent(context, "macro-a", "load-a", AdvancedMacroNotificationAction.CLOSE_OVERLAY),
            AdvancedMacroNotificationIntents.actionPendingIntent(context, "macro-a", "load-b", AdvancedMacroNotificationAction.CLOSE_OVERLAY),
        )
        assertFalse(action(AdvancedMacroNotificationAction.PLAY).filterEquals(action(AdvancedMacroNotificationAction.CLOSE_OVERLAY)))
    }

    @Test
    fun `delivered action rejects an earlier load of this same macro`() {
        val stale = AdvancedMacroNotificationIntents.actionIntent(context, "macro-a", "previous-load", AdvancedMacroNotificationAction.CLOSE_OVERLAY)
        assertNull(read(stale))
    }

    @Test
    fun `delivered action rechecks run and busy state`() {
        val play = action(AdvancedMacroNotificationAction.PLAY)
        assertNull(read(play, ready.copy(editorOpen = true)))
        assertNull(read(play, ready.copy(imageCaptureBusy = true)))
        assertNull(read(play, ready.copy(settingsSaving = true)))
        val running = ready.copy(run = PythonWorkerProofState(status = PythonWorkerProofStatus.RUNNING))
        assertNull(read(play, running))
        assertEquals(AdvancedMacroNotificationAction.STOP_RUN, read(action(AdvancedMacroNotificationAction.STOP_RUN), running))
    }

    @Test
    fun `missing inconsistent and unrelated intents never control the overlay`() {
        assertNull(read(null))
        assertNull(read(Intent(context, OverlayMacroProofHostService::class.java)))
        assertNull(read(action(AdvancedMacroNotificationAction.PLAY).setAction("unrelated")))
        assertNull(read(action(AdvancedMacroNotificationAction.PLAY).setData(null)))
        assertNull(read(action(AdvancedMacroNotificationAction.PLAY).putExtra(AdvancedMacroNotificationIntents.EXTRA_SESSION_TOKEN, "different-load")))
    }

    @Test
    fun `Stop retains capture ownership and Closing permits cleanup retry`() {
        val running = ready.copy(run = PythonWorkerProofState(status = PythonWorkerProofStatus.RUNNING))
        assertEquals(listOf(AdvancedMacroNotificationAction.STOP_RUN, AdvancedMacroNotificationAction.CLOSE_OVERLAY),
            running.toNotificationState().actions)
        assertEquals(listOf(AdvancedMacroNotificationAction.PLAY, AdvancedMacroNotificationAction.CLOSE_OVERLAY),
            ready.copy(run = PythonWorkerProofState(status = PythonWorkerProofStatus.STOPPED)).toNotificationState().actions)
        assertEquals(AdvancedMacroNotificationAction.CLOSE_OVERLAY,
            read(action(AdvancedMacroNotificationAction.CLOSE_OVERLAY), ready.copy(phase = OverlayMacroProofPhase.CLOSING)))
    }

    private fun action(action: AdvancedMacroNotificationAction) =
        AdvancedMacroNotificationIntents.actionIntent(context, "macro-a", "load-a", action)

    private fun read(intent: Intent?, state: OverlayMacroProofState = ready) =
        AdvancedMacroNotificationIntents.readAuthorizedAction(intent, state, "load-a")
}
