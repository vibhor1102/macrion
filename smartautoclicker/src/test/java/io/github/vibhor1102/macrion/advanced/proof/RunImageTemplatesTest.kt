/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RunImageTemplatesTest {
    private fun bitmap(width: Int = 2, height: Int = 2) = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)

    @Test fun `replacement credits the prior image and transfers ownership only on success`() {
        val images = RunImageTemplates(maxImages = 1, maxPixels = 4, maxImagePixels = 4)
        val first = bitmap().apply { eraseColor(Color.RED) }
        val next = bitmap().apply { eraseColor(Color.BLUE) }
        val rejected = bitmap(3, 2)
        try {
            images.adopt("portrait", first, 6, 4, Rect(1, 1, 3, 3))
            assertSame(first, images.get("portrait")!!.bitmap)
            assertEquals(6, images.get("portrait")!!.geometry.frameWidth)
            assertThrows(IllegalStateException::class.java) { images.checkCapacity("other", 1, 1) }
            assertThrows(IllegalArgumentException::class.java) { images.adopt("portrait", rejected, 6, 4, Rect(0, 0, 3, 2)) }
            assertFalse(first.isRecycled)
            assertFalse(rejected.isRecycled)
            images.checkCapacity("portrait", 2, 2)
            images.adopt("portrait", next, 6, 4, Rect(0, 0, 2, 2))
            assertTrue(first.isRecycled)
            assertFalse(next.isRecycled)
            assertEquals(Color.BLUE, images.get("portrait")!!.bitmap.getPixel(0, 0))
            images.close()
            assertTrue(next.isRecycled)
            assertThrows(IllegalStateException::class.java) { images.get("portrait") }
        } finally {
            images.close()
            listOf(first, next, rejected).forEach { if (!it.isRecycled) it.recycle() }
        }
    }

    @Test fun `invalid geometry and aliased replacements preserve the published image`() {
        val images = RunImageTemplates()
        val original = bitmap()
        val invalid = bitmap()
        try {
            images.adopt("portrait", original, 6, 4, Rect(0, 0, 2, 2))
            assertThrows(IllegalArgumentException::class.java) { images.adopt("portrait", original, 6, 4, Rect(0, 0, 2, 2)) }
            assertThrows(IllegalArgumentException::class.java) { images.adopt("portrait", invalid, 6, 4, Rect(5, 3, 7, 5)) }
            assertThrows(IllegalArgumentException::class.java) { images.adopt("portrait", invalid, 6, 4, Rect(0, 0, 1, 1)) }
            assertSame(original, images.get("portrait")!!.bitmap)
            assertFalse(original.isRecycled)
            assertFalse(invalid.isRecycled)
        } finally { images.close(); invalid.recycle() }
    }

    @Test fun `clear releases pixels and both budgets while repeated clears are harmless`() {
        val images = RunImageTemplates(maxImages = 1, maxPixels = 4, maxImagePixels = 4)
        val first = bitmap()
        val next = bitmap()
        try {
            assertEquals(RunImageTemplates.Catalog(0, emptyList()), images.catalog())
            assertFalse(images.clear("absent"))
            images.adopt("first", first, 6, 4, Rect(0, 0, 2, 2))
            assertEquals(RunImageTemplates.Catalog(1, listOf("first")), images.catalog())
            assertThrows(IllegalStateException::class.java) { images.checkCapacity("next", 2, 2) }
            assertTrue(images.clear("first"))
            assertTrue(first.isRecycled)
            assertNull(images.get("first"))
            assertFalse(images.clear("first"))
            assertEquals(RunImageTemplates.Catalog(2, emptyList()), images.catalog())
            images.adopt("next", next, 6, 4, Rect(0, 0, 2, 2))
            assertSame(next, images.get("next")!!.bitmap)
            images.close()
            assertTrue(next.isRecycled)
            assertThrows(IllegalStateException::class.java) { images.clear("next") }
        } finally {
            images.close()
            listOf(first, next).forEach { if (!it.isRecycled) it.recycle() }
        }
    }

    @Test fun `names and per-image aggregate and count limits are checked independently`() {
        for (name in listOf("", "   ", "x".repeat(161), "bad\u0000name")) {
            assertThrows(IllegalArgumentException::class.java) { RunImageTemplates.validateName(name) }
        }
        RunImageTemplates.validateName("Opponent portrait 🍃")
        RunImageTemplates.validateName("🍃".repeat(160))
        val images = RunImageTemplates(maxImages = 2, maxPixels = 5, maxImagePixels = 4)
        val first = bitmap()
        val second = bitmap(1, 1)
        try {
            assertThrows(IllegalArgumentException::class.java) { images.checkCapacity("large", 3, 2) }
            images.adopt("first", first, 6, 4, Rect(0, 0, 2, 2))
            assertThrows(IllegalStateException::class.java) { images.checkCapacity("second", 2, 1) }
            images.adopt("second", second, 6, 4, Rect(0, 0, 1, 1))
            assertThrows(IllegalStateException::class.java) { images.checkCapacity("third", 1, 1) }
            images.checkCapacity("first", 2, 2)
        } finally { images.close() }
    }
}
