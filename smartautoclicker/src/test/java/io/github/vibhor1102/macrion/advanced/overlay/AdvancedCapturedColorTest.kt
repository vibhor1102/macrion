/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AdvancedCapturedColorTest {
    @Test
    fun `every selected pixel contributes to each channel with a floor mean`() {
        val bitmap = crop(2, 2, intArrayOf(
            Color.rgb(255, 20, 0), Color.rgb(0, 41, 255),
            Color.rgb(11, 2, 1), Color.rgb(14, 4, 2),
        ))
        try {
            assertEquals(0x461040, capturedColorRgb(bitmap))
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun `channels are averaged independently rather than as packed RGB integers`() {
        val bitmap = crop(2, 1, intArrayOf(Color.RED, Color.GREEN))
        try {
            assertEquals(0x7F7F00, capturedColorRgb(bitmap))
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun `alpha neither contributes to nor weights the RGB mean`() {
        val bitmap = crop(2, 1, intArrayOf(
            Color.argb(0, 20, 40, 60),
            Color.argb(127, 100, 120, 140),
        ))
        try {
            assertEquals(0x3C5064, capturedColorRgb(bitmap))
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun `a single pixel retains its RGB without the alpha channel`() {
        val bitmap = crop(1, 1, intArrayOf(Color.argb(27, 3, 51, 249)))
        try {
            assertEquals(0x0333F9, capturedColorRgb(bitmap))
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun `sampling leaves crop pixels and ownership unchanged`() {
        val pixels = intArrayOf(Color.RED, Color.BLUE, Color.WHITE, Color.BLACK)
        val bitmap = crop(2, 2, pixels)
        try {
            capturedColorRgb(bitmap)
            assertFalse(bitmap.isRecycled)
            assertEquals(2, bitmap.width)
            assertEquals(2, bitmap.height)
            val after = IntArray(pixels.size)
            bitmap.getPixels(after, 0, 2, 0, 0, 2, 2)
            assertArrayEquals(pixels, after)
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun `a recycled crop is rejected before accessing pixels`() {
        val bitmap = crop(1, 1, intArrayOf(Color.RED)).apply { recycle() }
        assertThrows(IllegalArgumentException::class.java) { capturedColorRgb(bitmap) }
    }

    private fun crop(width: Int, height: Int, pixels: IntArray): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            // Preserve exact RGB values independently of alpha in the alpha-specific cases.
            setPremultiplied(false)
            setPixels(pixels, 0, width, 0, 0, width, height)
        }
}
