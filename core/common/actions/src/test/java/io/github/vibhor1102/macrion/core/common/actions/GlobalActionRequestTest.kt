/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.actions

import android.accessibilityservice.AccessibilityService
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GlobalActionRequestTest {
    @Test fun `named system requests preserve Android acceptance and rejection`() {
        val executor = mock<AndroidActionExecutor>()
        for (request in GlobalActionRequest.entries) {
            assertSame(request, GlobalActionRequest.fromKey(request.key))
            whenever(executor.performGlobalAction(request.androidAction)).thenReturn(true, false)
            assertTrue(request.perform(executor))
            assertFalse(request.perform(executor))
        }
        assertEquals(AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT, GlobalActionRequest.SCREENSHOT.androidAction)
    }

    @Test
    @Config(sdk = [27])
    fun `unsupported system capture and screen lock are rejected before asking Android`() {
        val executor = mock<AndroidActionExecutor>()
        assertFalse(GlobalActionRequest.SCREENSHOT.perform(executor))
        assertFalse(GlobalActionRequest.LOCK_SCREEN.perform(executor))
        verifyNoInteractions(executor)
        whenever(executor.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)).thenReturn(true)
        assertTrue(GlobalActionRequest.BACK.perform(executor))
        verify(executor).performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
    }

    @Test fun `an unknown name is an authoring error`() {
        assertTrue(runCatching { GlobalActionRequest.fromKey("restart") }.exceptionOrNull() is IllegalArgumentException)
    }
}
