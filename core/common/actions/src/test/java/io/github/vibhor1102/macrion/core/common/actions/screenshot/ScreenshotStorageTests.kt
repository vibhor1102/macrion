/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.actions.screenshot

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class ScreenshotStorageTests {
    private val resolver = mockk<ContentResolver>()
    private val context = mockk<Context> { every { contentResolver } returns resolver }
    private val bitmap = mockk<Bitmap>()
    private val uri = Uri.parse("content://media/external/images/media/42")
    private val storage = ScreenshotStorage(context)

    @Test
    fun missingStreamRemovesThePendingImage() {
        every { resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, any()) } returns uri
        every { resolver.openOutputStream(uri) } returns null
        every { resolver.delete(uri, null, null) } returns 1

        assertThrows(IOException::class.java) { storage.save(bitmap, null) }

        verify(exactly = 0) { resolver.update(uri, any(), null, null) }
        verify(exactly = 1) { resolver.delete(uri, null, null) }
    }

    @Test
    fun encoderFailureRemovesThePendingImage() {
        val output = ByteArrayOutputStream()
        every { resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, any()) } returns uri
        every { resolver.openOutputStream(uri) } returns output
        every { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output) } returns false
        every { resolver.delete(uri, null, null) } returns 1

        assertThrows(IOException::class.java) { storage.save(bitmap, null) }

        verify(exactly = 0) { resolver.update(uri, any(), null, null) }
        verify(exactly = 1) { resolver.delete(uri, null, null) }
    }

    @Test
    fun publishesOnlyAfterWritingTheJpeg() {
        val pending = slot<ContentValues>()
        val published = slot<ContentValues>()
        val output = ByteArrayOutputStream()
        val bytes = byteArrayOf(1, 2, 3)
        every { resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, capture(pending)) } returns uri
        every { resolver.openOutputStream(uri) } returns output
        every { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output) } answers {
            output.write(bytes)
            true
        }
        every { resolver.update(uri, capture(published), null, null) } answers {
            assertArrayEquals(bytes, output.toByteArray())
            1
        }

        storage.save(bitmap, null)

        assertEquals(1, pending.captured.getAsInteger(MediaStore.Images.Media.IS_PENDING))
        assertEquals(0, published.captured.getAsInteger(MediaStore.Images.Media.IS_PENDING))
        verify(exactly = 0) { resolver.delete(uri, null, null) }
    }
}
