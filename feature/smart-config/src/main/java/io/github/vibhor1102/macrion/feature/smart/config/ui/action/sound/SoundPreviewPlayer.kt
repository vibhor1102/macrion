/*
 * Copyright (C) 2026 Vibhor Goel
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
package io.github.vibhor1102.macrion.feature.smart.config.ui.action.sound

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.util.Log
import androidx.annotation.MainThread
import androidx.core.net.toUri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Owns only the editor preview. Scenario playback has a separate player. */
@MainThread
internal class SoundPreviewPlayer(
    private val context: Context,
    private val newPlayer: () -> MediaPlayer = ::MediaPlayer,
) {
    private var activePlayer: MediaPlayer? = null
    private val _activeUri = MutableStateFlow<String?>(null)
    val activeUri = _activeUri.asStateFlow()

    fun play(uri: String) {
        stop()
        try {
            val player = newPlayer()
            activePlayer = player
            _activeUri.value = uri
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            player.setDataSource(context, uri.toUri())
            player.setOnPreparedListener(::startIfActive)
            player.setOnCompletionListener(::stopIfActive)
            player.setOnErrorListener { failed, what, extra ->
                Log.w(TAG, "Preview MediaPlayer error: what=$what, extra=$extra")
                stopIfActive(failed)
                true
            }
            player.prepareAsync()
        } catch (error: Exception) {
            Log.w(TAG, "Could not prepare the sound preview", error)
            stop()
        }
    }

    fun stop() {
        val player = activePlayer
        activePlayer = null
        _activeUri.value = null
        try {
            player?.release()
        } catch (error: RuntimeException) {
            Log.w(TAG, "Could not release the sound preview", error)
        }
    }

    private fun startIfActive(player: MediaPlayer) {
        if (activePlayer !== player) return
        try {
            player.start()
        } catch (error: RuntimeException) {
            Log.w(TAG, "Could not start the sound preview", error)
            stopIfActive(player)
        }
    }

    private fun stopIfActive(player: MediaPlayer) {
        if (activePlayer === player) stop()
    }
}

private const val TAG = "SoundPreviewPlayer"
