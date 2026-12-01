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
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.vibhor1102.macrion.core.domain.model.action.PlaySound
import io.github.vibhor1102.macrion.feature.smart.config.domain.EditionRepository
import io.github.vibhor1102.macrion.feature.smart.config.domain.sound.NotificationSoundItem
import io.github.vibhor1102.macrion.feature.smart.config.domain.sound.NotificationSoundRepository
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.*
import javax.inject.Inject

@OptIn(FlowPreview::class)
class PlaySoundViewModel @Inject constructor(
    @ApplicationContext context: Context,
    private val editionRepository: EditionRepository,
    soundRepository: NotificationSoundRepository,
) : ViewModel() {

    private val configuredPlaySound = editionRepository.editionState.editedActionState
        .mapNotNull { action -> action.value }
        .filterIsInstance<PlaySound>()

    private val editedActionHasChanged: StateFlow<Boolean> =
        editionRepository.editionState.editedActionState
            .map { it.hasChanged }
            .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val isEditingAction: Flow<Boolean> = editionRepository.isEditingAction
        .distinctUntilChanged()
        .debounce(1000)

    private val availableSounds: List<NotificationSoundItem> =
        soundRepository.getNotificationSounds()

    private val previewPlayer = SoundPreviewPlayer(context)

    val uiState: StateFlow<PlaySoundDialogUiState?> =
        combine(configuredPlaySound, editedActionHasChanged, previewPlayer.activeUri) { sound, hasChanged, previewUri ->
            sound.toUiState(hasChanged, availableSounds, previewUri)
        }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    fun hasUnsavedModifications(): Boolean =
        uiState.value?.hasUnsavedModifications == true

    fun setName(name: String) {
        updateEditedPlaySound { old -> old.copy(name = "" + name) }
    }

    fun setSound(sound: NotificationSoundItem) {
        updateEditedPlaySound { old ->
            old.copy(
                soundUri = sound.uri,
                soundTitle = sound.title,
            )
        }
    }

    fun togglePreview(uri: String?) {
        if (uri.isNullOrBlank()) return
        if (previewPlayer.activeUri.value == uri) stopPreview()
        else previewPlayer.play(uri)
    }

    fun playPreview(uri: String?) {
        if (!uri.isNullOrBlank()) previewPlayer.play(uri)
    }

    fun stopPreview() = previewPlayer.stop()

    override fun onCleared() {
        stopPreview()
    }

    private fun updateEditedPlaySound(updater: (old: PlaySound) -> PlaySound) {
        editionRepository.editionState.getEditedAction<PlaySound>()?.let { oldPlaySound ->
            editionRepository.updateEditedAction(updater(oldPlaySound))
        }
    }
}
