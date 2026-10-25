/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.actions.text

import android.accessibilityservice.AccessibilityService
import android.content.ClipboardManager
import android.content.Context
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.never
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TextExecutorTest {
    private fun focused(service: AccessibilityService): AccessibilityNodeInfo {
        val node = mock<AccessibilityNodeInfo>()
        whenever(service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)).thenReturn(node)
        whenever(node.isFocused).thenReturn(true)
        return node
    }

    @Test fun `no accessible focus or rejected input returns false`() {
        val service = mock<AccessibilityService>()
        val executor = TextExecutor()
        assertFalse(executor.writeText(service, "Hello", false))
        focused(service)
        assertFalse(executor.writeText(service, "Hello", false))
    }

    @Test fun `set text success is preserved and an inaccessible field can fall back to clipboard paste`() {
        val service = mock<AccessibilityService>()
        val node = focused(service)
        val executor = TextExecutor()
        whenever(node.performAction(eq(AccessibilityNodeInfo.ACTION_SET_TEXT), any())).thenReturn(true)
        assertTrue(executor.writeText(service, "", false))
        whenever(node.performAction(eq(AccessibilityNodeInfo.ACTION_SET_TEXT), any())).thenReturn(false)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        whenever(service.getSystemService(Context.CLIPBOARD_SERVICE)).thenReturn(clipboard)
        whenever(node.performAction(AccessibilityNodeInfo.ACTION_PASTE)).thenReturn(true)
        assertTrue(executor.writeText(service, "Paste me", false))
        assertEquals("Paste me", clipboard.primaryClip!!.getItemAt(0).text.toString())
        verify(node).performAction(AccessibilityNodeInfo.ACTION_PASTE)
    }

    @Test fun `validate submits IME Enter and reports unsupported or rejected submission`() {
        val service = mock<AccessibilityService>()
        val node = focused(service)
        whenever(node.performAction(eq(AccessibilityNodeInfo.ACTION_SET_TEXT), any())).thenReturn(true)
        val executor = TextExecutor()
        whenever(node.actionList).thenReturn(emptyList())
        assertFalse(executor.writeText(service, "Hello", true))
        whenever(node.actionList).thenReturn(listOf(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER))
        whenever(node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)).thenReturn(true, false)
        assertTrue(executor.writeText(service, "Hello", true))
        assertFalse(executor.writeText(service, "Hello", true))
    }

    @Test fun `stale accessibility nodes do not escape as app crashes`() {
        val service = mock<AccessibilityService>()
        val node = focused(service)
        whenever(node.performAction(eq(AccessibilityNodeInfo.ACTION_SET_TEXT), any())).thenThrow(IllegalStateException("Stale node"))
        assertFalse(TextExecutor().writeText(service, "Hello", false))
    }

    @Test
    @Config(sdk = [29])
    fun `writing can succeed before a requested IME submission is reported unsupported`() {
        val service = mock<AccessibilityService>()
        val node = focused(service)
        whenever(node.performAction(eq(AccessibilityNodeInfo.ACTION_SET_TEXT), any())).thenReturn(true)
        assertFalse(TextExecutor().writeText(service, "Hello", true))
        verify(node).performAction(eq(AccessibilityNodeInfo.ACTION_SET_TEXT), any())
    }

    private fun clipboard(service: AccessibilityService): ClipboardManager {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return context.getSystemService(ClipboardManager::class.java).also {
            whenever(service.getSystemService(Context.CLIPBOARD_SERVICE)).thenReturn(it)
        }
    }

    @Test fun `clipboard copy and clear require no focused input field`() {
        val service = mock<AccessibilityService>()
        val clipboard = clipboard(service)
        val executor = TextExecutor()
        assertTrue(executor.copyToClipboard(service, "Report\nمرحبا 😀"))
        assertEquals("Report\nمرحبا 😀", clipboard.primaryClip!!.getItemAt(0).text.toString())
        assertTrue(executor.clearClipboard(service))
        assertFalse(clipboard.hasPrimaryClip())
        verify(service, never()).findFocus(any())
    }

    @Test fun `paste without an explicit value does not read or replace the clipboard`() {
        val service = mock<AccessibilityService>()
        val node = focused(service)
        val clipboard = mock<ClipboardManager>()
        whenever(service.getSystemService(Context.CLIPBOARD_SERVICE)).thenReturn(clipboard)
        whenever(node.performAction(AccessibilityNodeInfo.ACTION_PASTE)).thenReturn(true, false)
        val executor = TextExecutor()
        assertTrue(executor.pasteClipboard(service, null))
        assertFalse(executor.pasteClipboard(service, null))
        org.mockito.kotlin.verifyNoInteractions(clipboard)
    }

    @Test fun `explicit paste copies first even if the destination is inaccessible`() {
        val service = mock<AccessibilityService>()
        val clipboard = clipboard(service)
        val executor = TextExecutor()
        assertFalse(executor.pasteClipboard(service, "Copied for later"))
        assertEquals("Copied for later", clipboard.primaryClip!!.getItemAt(0).text.toString())
        val node = focused(service)
        whenever(node.performAction(AccessibilityNodeInfo.ACTION_PASTE)).thenReturn(true)
        assertTrue(executor.pasteClipboard(service, ""))
        assertEquals("", clipboard.primaryClip!!.getItemAt(0).text.toString())
    }

    @Test
    @Config(sdk = [27])
    fun `legacy clear replaces prior content with empty text`() {
        val service = mock<AccessibilityService>()
        val clipboard = clipboard(service)
        val executor = TextExecutor()
        assertTrue(executor.copyToClipboard(service, "Old report"))
        assertTrue(executor.clearClipboard(service))
        assertEquals("", clipboard.primaryClip!!.getItemAt(0).text.toString())
    }

    @Test fun `missing or rejected clipboard access returns false without attempting paste`() {
        val service = mock<AccessibilityService>()
        val executor = TextExecutor()
        assertFalse(executor.copyToClipboard(service, "Report"))
        assertFalse(executor.clearClipboard(service))
        val node = focused(service)
        val clipboard = mock<ClipboardManager>()
        whenever(service.getSystemService(Context.CLIPBOARD_SERVICE)).thenReturn(clipboard)
        org.mockito.kotlin.doThrow(SecurityException("Denied")).whenever(clipboard).setPrimaryClip(any())
        assertFalse(executor.pasteClipboard(service, "Report"))
        verify(node, never()).performAction(AccessibilityNodeInfo.ACTION_PASTE)
    }
}
