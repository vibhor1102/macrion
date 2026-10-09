/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.notifications

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import io.github.vibhor1102.macrion.advanced.overlay.OverlayMacroProofPhase
import io.github.vibhor1102.macrion.advanced.overlay.OverlayMacroProofState
import io.github.vibhor1102.macrion.advanced.proof.PythonWorkerProofState
import io.github.vibhor1102.macrion.advanced.proof.PythonWorkerProofStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AdvancedMacroNotificationControllerTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private val ready = OverlayMacroProofState(
        phase = OverlayMacroProofPhase.LOADED, macroId = "macro-a", macroName = "Battle",
        generalOverlay = true, targetAreaValid = true,
    )

    @Before
    fun notificationsGranted() { shadowOf(manager).setNotificationsEnabled(true) }

    @Test
    fun `loaded notification names the macro and preserves overlay ownership`() {
        val notification = AdvancedMacroNotificationController(context).create(ready, "load-a")
        assertEquals("Battle", notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("Overlay loaded", notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(listOf("Play", "Close overlay"), notification.labels())
        assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertNotNull(notification.contentIntent)
    }

    @Test
    fun `running notification offers Stop run separately from Close overlay`() {
        val notification = AdvancedMacroNotificationController(context).create(
            ready.copy(run = PythonWorkerProofState(status = PythonWorkerProofStatus.RUNNING)), "load-a",
        )
        assertEquals("Running", notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(listOf("Stop run", "Close overlay"), notification.labels())
    }

    @Test
    fun `name edits busy editor and completed run update the same notification`() {
        val controller = start()
        controller.update(ready.copy(macroName = "Farm", editorOpen = true), "load-a")
        assertEquals("Farm", current().extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(listOf("Close overlay"), current().labels())
        controller.update(ready.copy(run = PythonWorkerProofState(status = PythonWorkerProofStatus.RUNNING)), "load-a")
        assertEquals(listOf("Stop run", "Close overlay"), current().labels())
        controller.update(ready.copy(run = PythonWorkerProofState(status = PythonWorkerProofStatus.COMPLETED)), "load-a")
        assertEquals(listOf("Play", "Close overlay"), current().labels())
        assertEquals(1, shadowOf(manager).size())
    }

    @Test
    fun `foreground metadata stays current while drawer notifications are disabled`() {
        val controller = start()
        shadowOf(manager).setNotificationsEnabled(false)
        val renamed = ready.copy(macroName = "Farm")
        controller.update(renamed, "load-a")
        assertEquals("Farm", current().extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        shadowOf(manager).setNotificationsEnabled(true)
        controller.update(renamed, "load-a")
        assertEquals("Farm", current().extras.getCharSequence(Notification.EXTRA_TITLE).toString())
    }

    @Test
    fun `destroy removes notification and later state emissions cannot resurrect it`() {
        val controller = start()
        controller.destroy()
        assertNull(shadowOf(manager).getNotification(AdvancedMacroNotificationController.NOTIFICATION_ID))
        controller.update(ready.copy(macroName = "Farm"), "load-a")
        assertNull(shadowOf(manager).getNotification(AdvancedMacroNotificationController.NOTIFICATION_ID))
    }

    private fun start(): AdvancedMacroNotificationController = AdvancedMacroNotificationController(context).also {
        manager.notify(AdvancedMacroNotificationController.NOTIFICATION_ID, it.create(ready, "load-a"))
    }

    private fun current(): Notification = checkNotNull(shadowOf(manager).getNotification(AdvancedMacroNotificationController.NOTIFICATION_ID))
    private fun Notification.labels(): List<String> = actions.map { it.title.toString() }
}
