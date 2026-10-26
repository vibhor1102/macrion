/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.actions

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.widget.Toast
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.common.actions.text.TextExecutor
import io.github.vibhor1102.macrion.core.common.actions.screenshot.ScreenshotExecutor
import io.github.vibhor1102.macrion.core.common.actions.model.ScreenshotCaptureResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidActionResultsTest {
    @Test fun `short status toasts require a live service and retain the supplied text`() {
        val executor = AndroidActionExecutorImpl(mock(), mock(), mock(), mock(), mock())
        val service = mock<AccessibilityService>()
        whenever(service.applicationContext).thenReturn(ApplicationProvider.getApplicationContext<Context>())
        assertFalse(executor.showToast("Not initialized"))
        assertEquals(0, ShadowToast.shownToastCount())
        executor.init(service)
        assertTrue(executor.showToast("Battle complete ✓"))
        assertEquals("Battle complete ✓", ShadowToast.getTextOfLatestToast())
        assertEquals(Toast.LENGTH_SHORT, ShadowToast.getLatestToast().duration)
        whenever(service.applicationContext).thenThrow(SecurityException("Denied"))
        assertFalse(executor.showToast("Rejected"))
        executor.clear()
        assertFalse(executor.showToast("Service ended"))
        assertEquals(1, ShadowToast.shownToastCount())
    }

    @Test fun `screenshot saves and failure kinds pass through the common executor unchanged`() = runTest {
        val screenshots = mock<ScreenshotExecutor>()
        val executor = AndroidActionExecutorImpl(mock(), mock(), mock(), mock(), screenshots)
        for (result in ScreenshotCaptureResult.entries) {
            whenever(screenshots.captureScreenshot(null, null)).thenReturn(result)
            assertEquals(result, executor.captureScreenshot(null, null))
        }
    }

    @Test fun `the shared executor reports rejected accepted and failed system requests`() {
        val executor = AndroidActionExecutorImpl(mock(), mock(), mock(), mock(), mock())
        val service = mock<AccessibilityService>()
        assertFalse(executor.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
        executor.init(service)
        whenever(service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)).thenReturn(true, false)
        assertTrue(executor.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
        assertFalse(executor.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
        whenever(service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)).thenThrow(SecurityException("Denied"))
        assertFalse(executor.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
        executor.clear()
        assertFalse(executor.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
    }

    @Test fun `the shared executor preserves the text operation result and missing service state`() {
        val text = mock<TextExecutor>()
        val executor = AndroidActionExecutorImpl(mock(), mock(), text, mock(), mock())
        val service = mock<AccessibilityService>()
        assertFalse(executor.writeTextOnFocusedItem("Hello", false))
        executor.init(service)
        whenever(text.writeText(service, "Hello", false)).thenReturn(false, true)
        assertFalse(executor.writeTextOnFocusedItem("Hello", false))
        assertTrue(executor.writeTextOnFocusedItem("Hello", false))
    }

    @Test fun `clipboard results pass through the same service bound executor`() {
        val text = mock<TextExecutor>()
        val executor = AndroidActionExecutorImpl(mock(), mock(), text, mock(), mock())
        val service = mock<AccessibilityService>()
        assertFalse(executor.copyToClipboard("Report"))
        assertFalse(executor.clearClipboard())
        assertFalse(executor.pasteClipboard())
        executor.init(service)
        whenever(text.copyToClipboard(service, "Report")).thenReturn(true, false)
        assertTrue(executor.copyToClipboard("Report"))
        assertFalse(executor.copyToClipboard("Report"))
        whenever(text.clearClipboard(service)).thenReturn(true)
        assertTrue(executor.clearClipboard())
        whenever(text.pasteClipboard(service, null)).thenReturn(false)
        assertFalse(executor.pasteClipboard())
        whenever(text.pasteClipboard(service, "New")).thenReturn(true)
        assertTrue(executor.pasteClipboard("New"))
    }
}
