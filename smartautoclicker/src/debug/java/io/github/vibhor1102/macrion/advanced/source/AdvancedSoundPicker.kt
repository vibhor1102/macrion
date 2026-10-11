/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.feature.smart.config.domain.sound.NotificationSoundRepository
import io.github.vibhor1102.macrion.feature.smart.config.domain.sound.NotificationSoundItem
import io.github.vibhor1102.macrion.feature.smart.config.ui.action.sound.NotificationSoundChoiceRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun AdvancedSoundPicker(
    initialUri: String?, fields: AdvancedFormDraftState,
    onApply: (String) -> Unit, onDismiss: () -> Unit, registerBackHandler: ((() -> Unit)?) -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val sounds by produceState<List<NotificationSoundItem>?>(null, context) {
        value = withContext(Dispatchers.IO) { NotificationSoundRepository(context).getNotificationSounds() }
    }
    var selected by fields.state("selected") { initialUri }
    var preview by remember { mutableStateOf<Ringtone?>(null) }
    var playingUri by remember { mutableStateOf<String?>(null) }
    DisposableEffect(Unit) { onDispose { preview?.stop() } }
    AdvancedStepScaffold(stringResource(R.string.advanced_step_play_sound), busy = false, error = null,
        onBack = onDismiss, registerBackHandler = registerBackHandler,
        applyEnabled = !selected.isNullOrBlank(), onApply = { preview?.stop(); onApply(requireNotNull(selected)) }) {
        if (sounds == null) CircularProgressIndicator()
        else LazyColumn {
            items(requireNotNull(sounds), key = { it.uri }) { sound ->
                NotificationSoundChoiceRow(sound, sound.uri == selected, sound.uri == playingUri,
                    onSelect = { selected = sound.uri }, onTogglePreview = {
                        val wasPlaying = playingUri == sound.uri && preview?.isPlaying == true
                        preview?.stop(); preview = null; playingUri = null
                        if (!wasPlaying) {
                            preview = runCatching { RingtoneManager.getRingtone(context, Uri.parse(sound.uri))?.apply { play() } }.getOrNull()
                            if (preview != null) playingUri = sound.uri
                        }
                    })
            }
        }
    }
}
