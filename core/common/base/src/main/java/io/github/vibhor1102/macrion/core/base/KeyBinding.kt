/*
 * Copyright (C) 2024 Kevin Buzeau
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package io.github.vibhor1102.macrion.core.base

import android.view.KeyEvent

/** Physical shortcut for pausing playback or ending a preview. */
fun KeyEvent.isStopScenarioKey(): Boolean =
    keyCode == KeyEvent.KEYCODE_VOLUME_DOWN

/** Consumes the release only when this overlay handled the corresponding stop press. */
class StopPlaybackKeyHandler {
    private var handledPress = false

    fun handle(event: KeyEvent, stopPlayback: () -> Boolean): Boolean {
        if (!event.isStopScenarioKey()) return false

        return when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                val stopped = stopPlayback()
                if (stopped) handledPress = true
                stopped
            }
            KeyEvent.ACTION_UP -> {
                val consume = handledPress
                handledPress = false
                consume
            }
            else -> false
        }
    }
}
