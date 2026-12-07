/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.actions.text

import android.accessibilityservice.AccessibilityService
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class TextExecutorTest {
    private val service = mock<AccessibilityService>()
    private val node = mock<AccessibilityNodeInfo>()
    private val executor = TextExecutor()

    @Test
    fun staleFocusedNodeDoesNotEscape() {
        whenever(service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)).thenReturn(node)
        whenever(node.isFocused).thenReturn(true)
        whenever(node.performAction(eq(AccessibilityNodeInfo.ACTION_SET_TEXT), any()))
            .thenThrow(IllegalArgumentException("Stale node"))

        assertFalse(executor.writeText(service, "example", false))
    }

    @Test
    fun clipboardDenialDoesNotEscape() {
        val clipboard = mock<ClipboardManager>()
        whenever(service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)).thenReturn(node)
        whenever(node.isFocused).thenReturn(true)
        whenever(service.getSystemService(Context.CLIPBOARD_SERVICE)).thenReturn(clipboard)
        doThrow(SecurityException("Clipboard denied")).whenever(clipboard).setPrimaryClip(any())

        assertFalse(executor.writeText(service, "example", false))
    }
}
