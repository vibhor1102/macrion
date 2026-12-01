/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.smart.config.ui.action.sound

import android.content.Context
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class SoundPreviewPlayerTest {

    @Test
    fun lateCallbacksCannotStartOrStopAPreviousPreview() {
        val prepared = slot<MediaPlayer.OnPreparedListener>()
        val completed = slot<MediaPlayer.OnCompletionListener>()
        val first = mockk<MediaPlayer>(relaxed = true) {
            every { setOnPreparedListener(capture(prepared)) } returns Unit
            every { setOnCompletionListener(capture(completed)) } returns Unit
        }
        val secondPrepared = slot<MediaPlayer.OnPreparedListener>()
        val secondCompleted = slot<MediaPlayer.OnCompletionListener>()
        val second = mockk<MediaPlayer>(relaxed = true) {
            every { setOnPreparedListener(capture(secondPrepared)) } returns Unit
            every { setOnCompletionListener(capture(secondCompleted)) } returns Unit
        }
        val players = ArrayDeque(listOf(first, second))
        val preview = SoundPreviewPlayer(mockk()) { players.removeFirst() }

        preview.play("content://sound/first")
        verify(exactly = 1) { first.prepareAsync() }
        verify(exactly = 0) { first.prepare() }

        preview.play("content://sound/second")
        prepared.captured.onPrepared(first)
        completed.captured.onCompletion(first)
        secondPrepared.captured.onPrepared(second)

        verify(exactly = 0) { first.start() }
        verify(exactly = 1) { first.release() }
        verify(exactly = 1) { second.start() }
        verify(exactly = 0) { second.release() }
        assertEquals("content://sound/second", preview.activeUri.value)

        secondCompleted.captured.onCompletion(second)
        verify(exactly = 1) { second.release() }
        assertNull(preview.activeUri.value)
    }

    @Test
    fun failedDataSourceReleasesTheNewPlayer() {
        val player = mockk<MediaPlayer>(relaxed = true) {
            every { setDataSource(any<Context>(), any<Uri>()) } throws IllegalArgumentException("Missing sound")
        }
        val preview = SoundPreviewPlayer(mockk()) { player }

        preview.play("content://sound/missing")

        verify(exactly = 1) { player.release() }
        verify(exactly = 0) { player.prepareAsync() }
        assertNull(preview.activeUri.value)
    }
}
