/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.common.actions.GlobalActionRequest
import io.github.vibhor1102.macrion.core.common.actions.model.ScreenshotCaptureResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.mockito.kotlin.verifyNoInteractions
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AdvancedDeviceActionsTest {
    @Test fun `toast requests reuse the shared executor and preserve submission outcomes`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try {
            val executor = mock<AndroidActionExecutor>()
            val actions = AdvancedDeviceActions(executor)
            whenever(executor.showToast("Battle complete")).thenReturn(true, false)
            val query = JSONObject().put("message", "Battle complete")
            assertTrue(JSONObject(actions.execute("toast", query) {}).getBoolean("completed"))
            assertFalse(JSONObject(actions.execute("toast", query) {}).getBoolean("completed"))
        } finally { Dispatchers.resetMain() }
    }

    @Test fun `invalid or ended-session toast requests never reach the shared executor`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try {
            val executor = mock<AndroidActionExecutor>()
            val actions = AdvancedDeviceActions(executor)
            for (query in listOf(JSONObject(), JSONObject().put("message", 5),
                    JSONObject().put("message", "x".repeat(64_001)),
                    JSONObject().put("message", "Status").put("extra", true))) {
                assertTrue(runCatching { actions.execute("toast", query) {} }.exceptionOrNull() is IllegalArgumentException)
            }
            assertTrue(runCatching {
                actions.execute("toast", JSONObject().put("message", "Status")) { error("Session ended") }
            }.exceptionOrNull() is IllegalStateException)
            verifyNoInteractions(executor)
        } finally { Dispatchers.resetMain() }
    }

    @Test fun `saved screenshot outcomes remain truthful across the worker boundary`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try {
            val executor = mock<AndroidActionExecutor>()
            val actions = AdvancedDeviceActions(executor)
            val query = JSONObject().put("folder_uri", "content://custom/tree/reports").put("folder_name", "Reports")
            for (result in ScreenshotCaptureResult.entries) {
                whenever(executor.captureScreenshot("content://custom/tree/reports", "Reports")).thenReturn(result)
                assertEquals(result == ScreenshotCaptureResult.SAVED,
                    JSONObject(actions.execute("capture_screenshot", query) {}).getBoolean("completed"))
            }
        } finally { Dispatchers.resetMain() }
    }

    @Test fun `Python receives Android acceptance instead of unconditional system action success`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try {
            val executor = mock<AndroidActionExecutor>()
            val actions = AdvancedDeviceActions(executor)
            for (action in GlobalActionRequest.entries) {
                whenever(executor.performGlobalAction(action.androidAction)).thenReturn(true, false)
                val query = JSONObject().put("action", action.key)
                assertTrue(JSONObject(actions.execute("system_action", query) {}).getBoolean("completed"))
                assertFalse(JSONObject(actions.execute("system_action", query) {}).getBoolean("completed"))
            }
            whenever(executor.writeTextOnFocusedItem("Hello", true)).thenReturn(false, true)
            val query = JSONObject().put("text", "Hello").put("validate", true)
            assertFalse(JSONObject(actions.execute("write_text", query) {}).getBoolean("completed"))
            assertTrue(JSONObject(actions.execute("write_text", query) {}).getBoolean("completed"))
        } finally { Dispatchers.resetMain() }
    }

    @Test fun `session invalidation prevents even a system screenshot request`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try {
            val executor = mock<AndroidActionExecutor>()
            val failure = runCatching {
                AdvancedDeviceActions(executor).execute("system_action", JSONObject().put("action", "screenshot")) {
                    error("Session ended")
                }
            }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            verifyNoInteractions(executor)
        } finally { Dispatchers.resetMain() }
    }

    @Test fun `clipboard payloads preserve optional paste text and platform outcomes`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try {
            val executor = mock<AndroidActionExecutor>()
            val actions = AdvancedDeviceActions(executor)
            whenever(executor.copyToClipboard("Report")).thenReturn(true, false)
            val copy = JSONObject().put("text", "Report")
            assertTrue(JSONObject(actions.execute("clipboard_copy", copy) {}).getBoolean("completed"))
            assertFalse(JSONObject(actions.execute("clipboard_copy", copy) {}).getBoolean("completed"))
            whenever(executor.clearClipboard()).thenReturn(true)
            assertTrue(JSONObject(actions.execute("clipboard_clear", JSONObject()) {}).getBoolean("completed"))
            whenever(executor.pasteClipboard(null)).thenReturn(false)
            whenever(executor.pasteClipboard("")).thenReturn(true)
            assertFalse(JSONObject(actions.execute("clipboard_paste", JSONObject().put("text", JSONObject.NULL)) {}).getBoolean("completed"))
            assertTrue(JSONObject(actions.execute("clipboard_paste", JSONObject().put("text", "")) {}).getBoolean("completed"))
        } finally { Dispatchers.resetMain() }
    }
}
