/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import io.github.vibhor1102.macrion.advanced.storage.AdvancedColorTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDraft
import io.github.vibhor1102.macrion.advanced.storage.AdvancedScreenRect
import io.github.vibhor1102.macrion.advanced.storage.AdvancedSettingDeclaration
import io.github.vibhor1102.macrion.advanced.storage.AdvancedSettingValue
import io.github.vibhor1102.macrion.advanced.storage.AdvancedTextTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AdvancedCapturedColorDraftTest {
    @Test
    fun `sampling retains latest source settings image assets and text targets`() {
        val source = "# later editor change\nmacro.report('latest source')\n"
        val images = listOf(AdvancedImageTarget("image", "Image", byteArrayOf(1, 2, 3)))
        val settings = listOf(AdvancedSettingDeclaration("enabled", "Enabled", AdvancedSettingValue.BooleanValue(true)))
        val texts = listOf(AdvancedTextTarget("text", "Text", "Ready", 1080, 2400))
        val draft = AdvancedMacroDraft("Current name", source, images, settings, textTargets = texts)
        val crop = Bitmap.createBitmap(3, 2, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.CYAN) }
        try {
            val result = draft.withCapturedColorTarget("color", "Color", crop, 1080, 2400, AdvancedScreenRect(12, 30, 15, 32))
            assertEquals(source, result.source)
            assertEquals("Current name", result.name)
            assertSame(images, result.imageTargets)
            assertSame(settings, result.settings)
            assertSame(texts, result.textTargets)
            assertEquals(AdvancedColorTarget("color", "Color", 0x00FFFF, 1080, 2400,
                AdvancedScreenRect(12, 30, 15, 32)), result.colorTargets.single())
            assertEquals(emptyList<AdvancedColorTarget>(), draft.colorTargets)
            assertFalse(crop.isRecycled)
        } finally { crop.recycle() }
    }

    @Test
    fun `a text key collision leaves source text targets and sampled crop unchanged`() {
        val source = "# text workflow\nmacro.report('retained source')\n"
        val texts = listOf(AdvancedTextTarget("text", "Text", "Continue", 1080, 2400))
        val draft = AdvancedMacroDraft("Macro", source, textTargets = texts)
        val crop = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.MAGENTA) }
        try {
            assertThrows(IllegalArgumentException::class.java) {
                draft.withCapturedColorTarget("text", "Color", crop, 1080, 2400, AdvancedScreenRect(2, 3, 4, 5))
            }
            assertEquals(source, draft.source)
            assertSame(texts, draft.textTargets)
            assertEquals(emptyList<AdvancedColorTarget>(), draft.colorTargets)
            assertFalse(crop.isRecycled)
            for (y in 0 until crop.height) {
                for (x in 0 until crop.width) assertEquals(Color.MAGENTA, crop.getPixel(x, y))
            }
        } finally { crop.recycle() }
    }

    @Test
    fun `both capture guards enforce the latest target namespace without changing the draft`() {
        val source = "# changed during capture\nmacro.report('latest')\n"
        val images = listOf(AdvancedImageTarget("image", "Image", byteArrayOf(1, 2, 3)))
        val colors = listOf(AdvancedColorTarget("color", "Color", 0x010203, 1080, 2400,
            AdvancedScreenRect(0, 0, 2, 2)))
        val texts = listOf(AdvancedTextTarget("text", "Text", "Continue", 1080, 2400))
        val settings = listOf(AdvancedSettingDeclaration("enabled", "Enabled", AdvancedSettingValue.BooleanValue(false)))
        val draft = AdvancedMacroDraft("Latest", source, images, settings, colors, texts)

        for (colorCapture in listOf(false, true)) {
            assertThrows(IllegalArgumentException::class.java) {
                draft.requireCapturedTargetKeyAvailable("text", colorCapture)
            }
            draft.requireCapturedTargetKeyAvailable("new", colorCapture)
        }
        draft.requireCapturedTargetKeyAvailable("image", colorCapture = false)
        draft.requireCapturedTargetKeyAvailable("color", colorCapture = true)
        assertThrows(IllegalArgumentException::class.java) {
            draft.requireCapturedTargetKeyAvailable("image", colorCapture = true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            draft.requireCapturedTargetKeyAvailable("color", colorCapture = false)
        }

        assertEquals(source, draft.source)
        assertSame(images, draft.imageTargets)
        assertSame(colors, draft.colorTargets)
        assertSame(texts, draft.textTargets)
        assertSame(settings, draft.settings)
    }

    @Test
    fun `recapturing retains color key position and configured threshold`() {
        val area = AdvancedScreenRect(0, 0, 2, 2)
        fun target(id: String, threshold: Int = 5) = AdvancedColorTarget(id, id, 0, 10, 20, area, threshold)
        val draft = AdvancedMacroDraft("Macro", "source", colorTargets = listOf(target("first"), target("captured", 17), target("last")))
        val crop = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        try {
            val result = draft.withCapturedColorTarget("captured", "Updated", crop, 1080, 2400, AdvancedScreenRect(10, 20, 12, 22))
            assertEquals(listOf("first", "captured", "last"), result.colorTargets.map { it.id })
            assertEquals(17, result.colorTargets[1].threshold)
            assertEquals("Updated", result.colorTargets[1].name)
            assertEquals(0x0000FF, result.colorTargets[1].rgb)
            assertSame(draft.colorTargets[0], result.colorTargets[0])
            assertEquals(0, draft.colorTargets[1].rgb)
        } finally { crop.recycle() }
    }

    @Test
    fun `image key collisions and mismatched crop geometry cannot publish a color`() {
        val draft = AdvancedMacroDraft("Macro", "source", imageTargets = listOf(AdvancedImageTarget("image", "Image", byteArrayOf(1))))
        val crop = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        try {
            assertThrows(IllegalArgumentException::class.java) {
                draft.withCapturedColorTarget("image", "Color", crop, 10, 20, AdvancedScreenRect(0, 0, 2, 2))
            }
            assertThrows(IllegalArgumentException::class.java) {
                draft.withCapturedColorTarget("color", "Color", crop, 10, 20, AdvancedScreenRect(0, 0, 1, 2))
            }
            assertThrows(IllegalArgumentException::class.java) {
                draft.withCapturedColorTarget("color", "Color", crop, 10, 20, AdvancedScreenRect(9, 19, 11, 21))
            }
            assertEquals(emptyList<AdvancedColorTarget>(), draft.colorTargets)
            assertFalse(crop.isRecycled)
        } finally { crop.recycle() }
    }
}
