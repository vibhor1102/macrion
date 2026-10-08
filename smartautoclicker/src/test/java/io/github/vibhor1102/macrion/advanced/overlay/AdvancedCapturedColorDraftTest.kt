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
    fun `sampling adds only metadata while retaining latest source settings and image assets`() {
        val source = "# later editor change\nmacro.report('latest source')\n"
        val images = listOf(AdvancedImageTarget("image", "Image", byteArrayOf(1, 2, 3)))
        val settings = listOf(AdvancedSettingDeclaration("enabled", "Enabled", AdvancedSettingValue.BooleanValue(true)))
        val draft = AdvancedMacroDraft("Current name", source, images, settings)
        val crop = Bitmap.createBitmap(3, 2, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.CYAN) }
        try {
            val result = draft.withCapturedColorTarget("color", "Color", crop, 1080, 2400, AdvancedScreenRect(12, 30, 15, 32))
            assertEquals(source, result.source)
            assertEquals("Current name", result.name)
            assertSame(images, result.imageTargets)
            assertSame(settings, result.settings)
            assertEquals(AdvancedColorTarget("color", "Color", 0x00FFFF, 1080, 2400,
                AdvancedScreenRect(12, 30, 15, 32)), result.colorTargets.single())
            assertEquals(emptyList<AdvancedColorTarget>(), draft.colorTargets)
            assertFalse(crop.isRecycled)
        } finally { crop.recycle() }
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
