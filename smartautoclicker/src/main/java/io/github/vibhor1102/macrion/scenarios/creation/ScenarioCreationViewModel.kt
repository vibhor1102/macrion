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
package io.github.vibhor1102.macrion.scenarios.creation

import android.content.Context
import android.util.Log

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope

import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.core.base.identifier.DATABASE_ID_INSERTION
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.display.config.DisplayConfigManager
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.dumb.domain.IDumbRepository
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbScenario
import io.github.vibhor1102.macrion.core.processing.domain.DETECTION_QUALITY_MIN

import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject
import kotlin.math.floor
import kotlin.math.max

@HiltViewModel
class ScenarioCreationViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val smartRepository: IRepository,
    private val dumbRepository: IDumbRepository,
    private val displayConfigManager: DisplayConfigManager,
) : ViewModel() {

    private val _state = MutableStateFlow<ScenarioCreationDraft?>(null)
    internal val state = _state.asStateFlow()

    internal fun open(): Boolean = _state.compareAndSet(null, defaultDraft())

    fun canDismiss(): Boolean = _state.value?.status != CreationStatus.Saving

    internal fun dismiss(): Boolean {
        val draft = _state.value ?: return true
        if (draft.status == CreationStatus.Saving) return false
        return _state.compareAndSet(draft, null)
    }

    fun setName(name: String) {
        val draft = _state.value ?: return
        if (draft.status == CreationStatus.Saving || draft.status == CreationStatus.Saved) return
        _state.value = draft.copy(name = name, status = CreationStatus.Editing)
    }

    fun setSelectedType(type: ScenarioTypeSelection) {
        val draft = _state.value ?: return
        if (draft.status == CreationStatus.Saving || draft.status == CreationStatus.Saved) return
        _state.value = draft.copy(type = type, status = CreationStatus.Editing)
    }

    fun createScenario() {
        val draft = _state.value ?: return
        if (!draft.canSubmit) return
        _state.value = draft.copy(status = CreationStatus.Saving)

        viewModelScope.launch {
            val name = draft.name.trim()
            val saved = try {
                when (draft.type) {
                    ScenarioTypeSelection.DUMB -> {
                        createDumbScenario(name)
                        true
                    }
                    ScenarioTypeSelection.SMART -> createSmartScenario(name)
                }
            } catch (cancelled: CancellationException) {
                _state.value = draft
                throw cancelled
            } catch (error: Exception) {
                Log.e(TAG, "Could not create scenario", error)
                false
            }

            _state.value = draft.copy(status = if (saved) CreationStatus.Saved else CreationStatus.Failed)
        }
    }

    private fun defaultDraft() = ScenarioCreationDraft(context.getString(R.string.default_scenario_name))

    private suspend fun createDumbScenario(name: String) {
        dumbRepository.addDumbScenario(
            DumbScenario(
                id = Identifier(databaseId = DATABASE_ID_INSERTION, tempId = 0L),
                name = name,
                dumbActions = emptyList(),
                repeatCount = 1,
                isRepeatInfinite = false,
                maxDurationMin = 1,
                isDurationInfinite = true,
                randomize = false,
            )
        )
    }

    private suspend fun createSmartScenario(name: String): Boolean =
        smartRepository.addScenario(
            Scenario(
                id = Identifier(databaseId = DATABASE_ID_INSERTION, tempId = 0L),
                name = name,
                detectionQuality = getDefaultDetectionQuality(),
                randomize = false,
            )
        ) > 0

    private fun getDefaultDetectionQuality(): Int {
        val displaySize = displayConfigManager.readCurrentDisplaySize()
        val biggestScreenSideSize: Int = max(displaySize.x, displaySize.y)

        return max(
            DETECTION_QUALITY_MIN.toInt(),
            floor(biggestScreenSideSize / DEFAULT_DETECTION_QUALITY_RATIO).toInt(),
        )
    }

}

internal data class ScenarioCreationDraft(
    val name: String,
    val type: ScenarioTypeSelection = ScenarioTypeSelection.SMART,
    val status: CreationStatus = CreationStatus.Editing,
) {
    val canSubmit: Boolean
        get() = name.isNotBlank() && (status == CreationStatus.Editing || status == CreationStatus.Failed)
}

sealed class ScenarioTypeItem(val titleRes: Int, val iconRes: Int, val descriptionText: Int) {

    data object Dumb: ScenarioTypeItem(
        titleRes = R.string.item_title_dumb_scenario,
        iconRes = R.drawable.ic_dumb,
        descriptionText = R.string.item_desc_dumb_scenario,
    )

    data object Smart: ScenarioTypeItem(
        titleRes = R.string.item_title_smart_scenario,
        iconRes = R.drawable.ic_smart,
        descriptionText = R.string.item_desc_smart_scenario,
    )
}
enum class ScenarioTypeSelection {
    DUMB,
    SMART,
}

internal enum class CreationStatus { Editing, Saving, Failed, Saved }

private const val TAG = "ScenarioCreation"
private const val DEFAULT_DETECTION_QUALITY_RATIO = 2.05
