/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.storage

import android.app.Application
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AdvancedImageTargetEditorTest {
    @Test
    fun `editing a target preserves keys image bytes order and the original list`() {
        val targets = listOf(target("first"), target("ready"), target("last"))
        val updated = updateAdvancedImageTarget(targets, "ready", "Start button", " 12 ")

        assertEquals(listOf("first", "ready", "last"), updated.map { it.id })
        assertSame(targets.first(), updated.first())
        assertSame(targets.last(), updated.last())
        assertSame(targets[1].encodedImage, updated[1].encodedImage)
        assertArrayEquals(byteArrayOf(1, 2, 3), updated[1].encodedImage)
        assertEquals("Start button", updated[1].name)
        assertEquals(12, updated[1].threshold)
        assertEquals("ready", targets[1].name)
        assertEquals(AdvancedImageTarget.DEFAULT_THRESHOLD, targets[1].threshold)
    }

    @Test
    fun `both supported threshold boundaries can be authored`() {
        val targets = listOf(target("ready"))
        assertEquals(1, updateAdvancedImageTarget(targets, "ready", "Ready", "1").single().threshold)
        assertEquals(20, updateAdvancedImageTarget(targets, "ready", "Ready", "+20").single().threshold)
        assertEquals(5, targets.single().threshold)
    }

    @Test
    fun `invalid threshold forms do not silently truncate or change the target`() {
        val targets = listOf(target("ready"))
        for (text in listOf("", "0", "-1", "21", "5.0", "5.5", "1e1", "NaN", "true", "2147483648")) {
            assertThrows(text, IllegalArgumentException::class.java) {
                updateAdvancedImageTarget(targets, "ready", "Changed", text)
            }
        }
        assertEquals("ready", targets.single().name)
        assertEquals(5, targets.single().threshold)
    }

    @Test
    fun `unknown duplicate invalid keys and invalid names cannot change the list`() {
        val targets = listOf(target("ready"))
        assertThrows(IllegalArgumentException::class.java) {
            updateAdvancedImageTarget(targets, "missing", "Missing", "5")
        }
        assertThrows(IllegalArgumentException::class.java) {
            updateAdvancedImageTarget(targets + target("ready"), "ready", "Ready", "5")
        }
        for (id in listOf("", "../path", "has spaces", "x".repeat(65))) {
            assertThrows(IllegalArgumentException::class.java) {
                updateAdvancedImageTarget(listOf(target(id)), id, "Ready", "5")
            }
        }
        for (name in listOf("", " \n ", "x".repeat(161))) {
            assertThrows(IllegalArgumentException::class.java) {
                updateAdvancedImageTarget(targets, "ready", name, "5")
            }
        }
        assertEquals("ready", targets.single().name)
    }

    @Test
    fun `target edits validate unrelated assets and reject an invalid resulting list`() {
        val edited = target("ready")
        val emptyAsset = target("empty").copy(encodedImage = byteArrayOf())
        assertThrows(IllegalArgumentException::class.java) {
            updateAdvancedImageTarget(listOf(edited, emptyAsset), "ready", "Ready", "5")
        }
        assertThrows(IllegalArgumentException::class.java) {
            updateAdvancedImageTarget(List(65) { target("image_$it") }, "image_0", "Ready", "5")
        }
    }

    @Test
    fun `metadata threshold uses legacy default only for an absent field and rejects coercion`() {
        assertEquals(5, AdvancedMacroFormat.decodeImageThreshold(JSONObject()))
        assertEquals(1, AdvancedMacroFormat.decodeImageThreshold(JSONObject().put("threshold", 1)))
        assertEquals(20, AdvancedMacroFormat.decodeImageThreshold(JSONObject().put("threshold", 20L)))
        for (value in listOf("5", 5.0, 5.5, true, JSONObject.NULL, 0, 21, Long.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) {
                AdvancedMacroFormat.decodeImageThreshold(JSONObject().put("threshold", value))
            }
        }
    }

    private fun target(id: String) = AdvancedImageTarget(id, id, byteArrayOf(1, 2, 3))
}
