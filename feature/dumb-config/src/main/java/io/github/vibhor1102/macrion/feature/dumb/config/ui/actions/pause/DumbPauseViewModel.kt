/*
 * Copyright (C) 2023 Kevin Buzeau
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
package io.github.vibhor1102.macrion.feature.dumb.config.ui.actions.pause

import android.content.Context

import androidx.core.content.edit
import androidx.lifecycle.ViewModel

import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbAction
import io.github.vibhor1102.macrion.core.ui.bindings.dropdown.TimeUnitDropDownItem
import io.github.vibhor1102.macrion.core.ui.bindings.dropdown.findAppropriateTimeUnit
import io.github.vibhor1102.macrion.core.ui.bindings.dropdown.formatDuration
import io.github.vibhor1102.macrion.core.ui.bindings.dropdown.toDurationMs
import io.github.vibhor1102.macrion.feature.dumb.config.data.getDumbConfigPreferences
import io.github.vibhor1102.macrion.feature.dumb.config.data.putPauseDurationConfig

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject

internal data class DumbPauseDraft(
    val action: DumbAction.DumbPause,
    val unit: TimeUnitDropDownItem,
    val durationText: String,
)

class DumbPauseViewModel @Inject constructor() : ViewModel() {

    private val _draft = MutableStateFlow<DumbPauseDraft?>(null)
    internal val draft = _draft.asStateFlow()

    /** Overlay recreation keeps this view model and the user's pending input. */
    fun initializeDraft(pause: DumbAction.DumbPause) {
        if (_draft.value != null) return
        val unit = pause.pauseDurationMs.findAppropriateTimeUnit()
        _draft.value = DumbPauseDraft(pause, unit, unit.formatDuration(pause.pauseDurationMs))
    }

    fun getEditedDumbPause(): DumbAction.DumbPause? = _draft.value?.action

    fun setName(name: String) {
        _draft.update { draft -> draft?.copy(action = draft.action.copy(name = name)) }
    }

    fun setDuration(text: String) {
        _draft.update { draft ->
            draft ?: return@update null
            val durationMs = text.toLongOrNull().toDurationMs(draft.unit)
            draft.copy(action = draft.action.copy(pauseDurationMs = durationMs), durationText = text)
        }
    }

    fun setTimeUnit(unit: TimeUnitDropDownItem) {
        _draft.update { draft ->
            draft ?: return@update null
            if (draft.unit == unit) return@update draft
            val durationText = if (draft.action.pauseDurationMs > 0) {
                unit.formatDuration(draft.action.pauseDurationMs)
            } else draft.durationText
            draft.copy(unit = unit, durationText = durationText)
        }
    }

    fun saveLastConfig(context: Context) {
        getEditedDumbPause()?.let { pause ->
            context.getDumbConfigPreferences().edit {
                putPauseDurationConfig(pause.pauseDurationMs)
            }
        }
    }
}
