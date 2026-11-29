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
package io.github.vibhor1102.macrion.scenarios.list.copy

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope

import dagger.hilt.android.lifecycle.HiltViewModel
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.dumb.domain.IDumbRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class ScenarioCopyViewModel @Inject constructor(
    private val smartRepository: IRepository,
    private val dumbRepository: IDumbRepository,
) : ViewModel() {

    private val _state = MutableStateFlow(ScenarioCopyState())
    internal val state = _state.asStateFlow()

    fun open(defaultName: String): Boolean {
        if (_state.value.status == CopyStatus.Copying) return false
        _state.value = ScenarioCopyState(name = defaultName)
        return true
    }

    fun setCopyName(name: String) {
        if (_state.value.status == CopyStatus.Copying) return
        _state.value = ScenarioCopyState(name = name)
    }

    fun copyScenario(scenarioId: Long, isSmart: Boolean) {
        val current = _state.value
        if (!current.canSubmit) return
        _state.value = current.copy(status = CopyStatus.Copying)

        viewModelScope.launch {
            val name = current.name.trim()
            val copyId = try {
                if (isSmart) smartRepository.addScenarioCopy(scenarioId, name)
                else dumbRepository.addDumbScenarioCopy(scenarioId, name)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e(TAG, "Could not copy scenario $scenarioId", error)
                null
            }
            val result = if (copyId == null) CopyStatus.Failed else CopyStatus.Copied
            _state.value = current.copy(status = result)
        }
    }
}

internal data class ScenarioCopyState(
    val name: String = "",
    val status: CopyStatus = CopyStatus.Ready,
) {
    val canSubmit: Boolean
        get() = name.isNotBlank() && (status == CopyStatus.Ready || status == CopyStatus.Failed)
}

internal enum class CopyStatus { Ready, Copying, Failed, Copied }

private const val TAG = "ScenarioCopyViewModel"
