/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.base

import android.os.Build
import android.view.KeyEvent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class StopPlaybackKeyHandlerTests {

    @Test
    fun onlyAHandledVolumeDownPressConsumesItsRelease() {
        val handler = StopPlaybackKeyHandler()
        val press = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN)
        val release = KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_DOWN)

        assertFalse(handler.handle(release) { error("A release must not stop playback") })
        assertFalse(handler.handle(press) { false })
        assertFalse(handler.handle(release) { error("A release must not stop playback") })
        assertTrue(handler.handle(press) { true })
        assertTrue(handler.handle(release) { error("A release must not stop playback") })
        assertFalse(handler.handle(release) { error("A release must not stop playback") })
    }

    @Test
    fun otherKeysLeaveTheVolumeDownPressPending() {
        val handler = StopPlaybackKeyHandler()
        assertTrue(handler.handle(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN)) { true })
        assertFalse(handler.handle(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_UP)) {
            error("Volume Up must not stop playback")
        })
        assertTrue(handler.handle(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_DOWN)) {
            error("A release must not stop playback")
        })
    }
}
