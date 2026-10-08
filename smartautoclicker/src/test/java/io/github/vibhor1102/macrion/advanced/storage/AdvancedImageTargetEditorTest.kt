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
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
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

    @Test
    fun `geometry edits retain assets and ordinary target edits preserve recorded geometry`() {
        val geometry = geometry()
        val targets = listOf(target("ready").copy(geometry = geometry))
        val renamed = updateAdvancedImageTarget(targets, "ready", "Start", "7").single()
        assertEquals(geometry, renamed.geometry)
        val fullFrame = geometry.copy(searchArea = null)
        val changed = updateAdvancedImageTarget(targets, "ready", "Start", "7", fullFrame).single()
        assertEquals(fullFrame, changed.geometry)
        assertSame(targets.single().encodedImage, changed.encodedImage)
        assertEquals(geometry, targets.single().geometry)
    }

    @Test
    fun `captured targets add and replace owned bytes without changing stable keys or order`() {
        val bytes = byteArrayOf(4, 5, 6)
        val targets = listOf(target("first"), target("ready").copy(threshold = 12), target("last"))
        val replaced = putAdvancedCapturedImageTarget(targets, "ready", "Start", bytes, geometry())
        bytes.fill(0)
        assertEquals(listOf("first", "ready", "last"), replaced.map { it.id })
        assertEquals(12, replaced[1].threshold)
        assertEquals(geometry(), replaced[1].geometry)
        assertArrayEquals(byteArrayOf(4, 5, 6), replaced[1].encodedImage)
        assertNotSame(bytes, replaced[1].encodedImage)
        assertSame(targets.first(), replaced.first())
        assertArrayEquals(byteArrayOf(1, 2, 3), targets[1].encodedImage)

        val added = putAdvancedCapturedImageTarget(replaced, "new_image", "New", byteArrayOf(7), geometry(), 3)
        assertEquals(listOf("first", "ready", "last", "new_image"), added.map { it.id })
        assertEquals(3, added.last().threshold)
        assertEquals(3, replaced.size)
        for (id in listOf("", "../image", "has spaces")) {
            assertThrows(IllegalArgumentException::class.java) {
                putAdvancedCapturedImageTarget(targets, id, "Image", byteArrayOf(1), geometry())
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            putAdvancedCapturedImageTarget(targets + target("ready"), "ready", "Image", byteArrayOf(1), geometry())
        }
    }

    @Test
    fun `reference rectangles require positive frame bounds and search space for the crop`() {
        val valid = geometry()
        validateAdvancedImageGeometry(valid)
        validateAdvancedImageGeometry(valid.copy(searchArea = null))
        validateAdvancedImageGeometry(AdvancedImageGeometry(Int.MAX_VALUE, Int.MAX_VALUE,
            AdvancedScreenRect(0, 0, Int.MAX_VALUE, Int.MAX_VALUE)))
        val invalid = listOf(
            valid.copy(frameWidth = 0), valid.copy(frameHeight = -1),
            valid.copy(captureArea = AdvancedScreenRect(-1, 0, 20, 20)),
            valid.copy(captureArea = AdvancedScreenRect(10, 20, 10, 40)),
            valid.copy(captureArea = AdvancedScreenRect(10, 20, 30, 81)),
            valid.copy(searchArea = AdvancedScreenRect(0, 0, 101, 80)),
            valid.copy(searchArea = AdvancedScreenRect(0, 0, 19, 20)),
            valid.copy(searchArea = AdvancedScreenRect(0, 0, 20, 19)),
        )
        invalid.forEach { candidate ->
            assertThrows(candidate.toString(), IllegalArgumentException::class.java) {
                validateAdvancedImageGeometry(candidate)
            }
            assertThrows(IllegalArgumentException::class.java) {
                putAdvancedCapturedImageTarget(emptyList(), "image", "Image", byteArrayOf(1), candidate)
            }
        }
    }

    @Test
    fun `geometry metadata retains full frame separately from legacy and rejects numeric coercion`() {
        assertNull(AdvancedMacroFormat.decodeImageGeometry(JSONObject()))
        val fullFrame = geometry().copy(searchArea = null)
        val encoded = AdvancedMacroFormat.encodeDraftMetadata(AdvancedMacroDraft("Macro", "",
            listOf(target("ready").copy(geometry = fullFrame)))).getJSONArray("imageTargets").getJSONObject(0)
        assertEquals(fullFrame, AdvancedMacroFormat.decodeImageGeometry(encoded))
        val cropMetadata = encoded.getJSONObject("geometry")
        assertEquals(false, cropMetadata.has("searchArea"))
        for (value in listOf("100", 100.0, 100.5, true, JSONObject.NULL, Long.MAX_VALUE, 0, -1)) {
            val malformed = JSONObject(encoded.toString())
            malformed.getJSONObject("geometry").put("frameWidth", value)
            assertThrows("frameWidth $value", IllegalArgumentException::class.java) {
                AdvancedMacroFormat.decodeImageGeometry(malformed)
            }
        }
        for (value in listOf("10", 10.0, 10.5, true, JSONObject.NULL, Long.MAX_VALUE, -1)) {
            val malformed = JSONObject(encoded.toString())
            malformed.getJSONObject("geometry").getJSONObject("captureArea").put("left", value)
            assertThrows("capture left $value", IllegalArgumentException::class.java) {
                AdvancedMacroFormat.decodeImageGeometry(malformed)
            }
        }
        for (field in listOf("geometry", "captureArea", "searchArea")) {
            val malformed = JSONObject(encoded.toString())
            if (field == "geometry") malformed.put(field, JSONObject.NULL)
            else malformed.getJSONObject("geometry").put(field, JSONObject.NULL)
            assertThrows(field, IllegalArgumentException::class.java) {
                AdvancedMacroFormat.decodeImageGeometry(malformed)
            }
        }
        val missing = JSONObject(encoded.toString())
        missing.getJSONObject("geometry").getJSONObject("captureArea").remove("bottom")
        assertThrows(IllegalArgumentException::class.java) { AdvancedMacroFormat.decodeImageGeometry(missing) }
    }

    private fun geometry() = AdvancedImageGeometry(100, 80,
        AdvancedScreenRect(10, 20, 30, 40), AdvancedScreenRect(0, 0, 90, 70))

    private fun target(id: String) = AdvancedImageTarget(id, id, byteArrayOf(1, 2, 3))
}
