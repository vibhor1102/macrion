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
package io.github.vibhor1102.macrion.scenarios.list

import android.graphics.Bitmap
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope

import io.github.vibhor1102.macrion.core.base.extensions.retryFailedRead
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.bitmaps.BitmapRepository
import io.github.vibhor1102.macrion.scenarios.list.model.ScenarioBackupSelection
import io.github.vibhor1102.macrion.scenarios.list.model.ScenarioDeletion
import io.github.vibhor1102.macrion.scenarios.list.model.ScenarioListUiState
import io.github.vibhor1102.macrion.feature.backup.ui.BackupRequest
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.dumb.domain.IDumbRepository
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import io.github.vibhor1102.macrion.core.settings.domain.model.ScenarioSortType
import io.github.vibhor1102.macrion.core.domain.ext.getConditionBitmap

import dagger.hilt.android.lifecycle.HiltViewModel

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

import javax.inject.Inject

@HiltViewModel
class ScenarioListViewModel @Inject constructor(
    filteredScenarioListUseCase: FilteredScenarioListUseCase,
    private val settingsRepository: SettingsRepository,
    private val bitmapRepository: BitmapRepository,
    private val smartRepository: IRepository,
    private val dumbRepository: IDumbRepository,
) : ViewModel() {

    /** Current state type of the ui. */
    private val uiStateType = MutableStateFlow(ScenarioListUiState.Type.SELECTION)

    /** Set of scenario with their items expanded. */
    private val expandedItems = MutableStateFlow(ScenarioExpandedSelection())
    /** Set of scenario identifier selected for a backup. */
    private val selectedForBackup = MutableStateFlow(ScenarioBackupSelection())

    /** The active scenario search. Null when the search controls are closed. */
    private val _searchQuery = MutableStateFlow<String?>(null)
    val searchQuery = _searchQuery.asStateFlow()

    private val _deletion = MutableStateFlow<ScenarioDeletion?>(null)
    internal val deletion = _deletion.asStateFlow()

    val uiState: StateFlow<ScenarioListUiState?> = combine(
        uiStateType,
        filteredScenarioListUseCase(searchQuery),
        selectedForBackup,
        expandedItems,
    ) { stateType, loadedItems, backupSelection, expanded ->
        val items = loadedItems.orEmpty()
        val eligible = ScenarioBackupSelection.eligibleItems(items)
        val visibleSelection = backupSelection.restrictedTo(eligible)
        ScenarioListUiState(
            type = stateType,
            listUnavailable = loadedItems == null,
            menuUiState = stateType.toMenuUiState(items, eligible, visibleSelection),
            listContent =
                if (stateType != ScenarioListUiState.Type.EXPORT) items.updateExpanded(expanded)
                else items.filterForBackupSelection(visibleSelection),
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000, replayExpirationMillis = 0),
        null,
    )

    val needsConditionMigration: Flow<Boolean> =
        smartRepository.legacyConditionsCount
            .retryFailedRead { error -> Log.w("ScenarioList", "Could not check for legacy conditions", error) }
            .map { count -> count != null && count != 0 }

    /**
     * Change the ui state type.
     * @param state the new state.
     */
    fun setUiState(state: ScenarioListUiState.Type) {
        uiStateType.value = state
        selectedForBackup.value = ScenarioBackupSelection()
    }

    /**
     * Update the action search query.
     * @param query the new query.
     */
    fun updateSearchQuery(query: String?) {
        _searchQuery.value = query
    }

    fun updateSortType(type: ScenarioSortType) {
        settingsRepository.setScenarioSortType(type)
    }

    fun updateSortOrder(isChecked: Boolean) {
        settingsRepository.setScenarioSortOrder(isChecked)
    }

    fun updateDumbVisible(show: Boolean) {
        settingsRepository.setScenarioSortShowDumb(show)
    }

    fun updateSmartVisible(show: Boolean) {
        settingsRepository.setScenarioSortShowSmart(show)
    }

    fun getScenarioValidForBackupCount(): Int =
        uiState.value?.listContent?.fold(initial = 0) { acc, item ->
            if (item is ScenarioListUiState.Item.ScenarioItem.Valid) acc + 1
            else acc
        } ?: 0

    internal fun createExportRequest(): BackupRequest.Export? {
        val eligible = currentExportCandidates() ?: return null
        val selection = selectedForBackup.value.restrictedTo(eligible)
        if (selection.isEmpty()) return null
        return BackupRequest.Export(selection.dumbSelection.toList(), selection.smartSelection.toList())
    }

    fun toggleScenarioSelectionForBackup(scenario: ScenarioListUiState.Item) {
        val eligible = currentExportCandidates() ?: return
        selectedForBackup.value = selectedForBackup.value.toggle(scenario, eligible)
    }

    fun toggleAllScenarioSelectionForBackup() {
        val eligible = currentExportCandidates() ?: return
        if (eligible.isEmpty()) return
        selectedForBackup.value = if (selectedForBackup.value.restrictedTo(eligible).isEmpty()) eligible
            else ScenarioBackupSelection()
    }

    private fun currentExportCandidates(): ScenarioBackupSelection? {
        if (uiStateType.value != ScenarioListUiState.Type.EXPORT) return null
        val current = uiState.value?.takeIf { it.type == ScenarioListUiState.Type.EXPORT && !it.listUnavailable } ?: return null
        return ScenarioBackupSelection.eligibleItems(current.listContent)
    }

    fun expandCollapseItem(item: ScenarioListUiState.Item) {
        if (item !is ScenarioListUiState.Item.ScenarioItem.Valid) return

        expandedItems.value = expandedItems.value.let { oldSelection ->
            when (item) {
                is ScenarioListUiState.Item.ScenarioItem.Valid.Smart -> {
                    oldSelection.copy(
                        smartSelection = oldSelection.smartSelection
                            .toMutableSet()
                            .toggleExpandedSelection(item.scenarioId)
                    )
                }

                is ScenarioListUiState.Item.ScenarioItem.Valid.Dumb -> {
                    oldSelection.copy(
                        dumbSelection = oldSelection.dumbSelection
                            .toMutableSet()
                            .toggleExpandedSelection(item.scenarioId)
                    )
                }
            }
        }
    }

    internal fun requestDeletion(item: ScenarioListUiState.Item.ScenarioItem): Boolean =
        _deletion.compareAndSet(null, ScenarioDeletion(item.scenarioId, item.isSmart, item.displayName))

    internal fun dismissDeletion(): Boolean {
        val current = _deletion.value ?: return true
        if (current.status == ScenarioDeletion.Status.Deleting) return false
        return _deletion.compareAndSet(current, null)
    }

    internal fun confirmDeletion() {
        val current = _deletion.value ?: return
        if (current.status != ScenarioDeletion.Status.Ready && current.status != ScenarioDeletion.Status.Failed) return
        val deleting = current.copy(status = ScenarioDeletion.Status.Deleting)
        if (!_deletion.compareAndSet(current, deleting)) return

        viewModelScope.launch {
            val id = Identifier(databaseId = deleting.id)
            val result = try {
                if (deleting.isSmart) smartRepository.deleteScenario(id)
                else dumbRepository.deleteDumbScenario(id)
                ScenarioDeletion.Status.Deleted
            } catch (cancelled: CancellationException) {
                _deletion.compareAndSet(deleting, current)
                throw cancelled
            } catch (error: Exception) {
                Log.e("ScenarioList", "Could not delete scenario ${deleting.id}", error)
                ScenarioDeletion.Status.Failed
            }
            _deletion.compareAndSet(deleting, deleting.copy(status = result))
        }
    }

    suspend fun loadConditionBitmap(condition: ScreenCondition.Image): Bitmap? =
        bitmapRepository.getConditionBitmap(condition)

    private fun ScenarioListUiState.Type.toMenuUiState(
        scenarioItems: List<ScenarioListUiState.Item>,
        eligible: ScenarioBackupSelection,
        backupSelection: ScenarioBackupSelection,
    ): ScenarioListUiState.Menu = when (this) {
        ScenarioListUiState.Type.SEARCH -> ScenarioListUiState.Menu.Search
        ScenarioListUiState.Type.EXPORT -> ScenarioListUiState.Menu.Export(
            canExport = !backupSelection.isEmpty(),
            canSelectAll = !eligible.isEmpty(),
        )
        ScenarioListUiState.Type.SELECTION -> ScenarioListUiState.Menu.Selection(
            searchEnabled = scenarioItems.isNotEmpty(),
        )
    }

    private fun List<ScenarioListUiState.Item>.filterForBackupSelection(
        backupSelection: ScenarioBackupSelection,
    ) : List<ScenarioListUiState.Item> = mapNotNull { item ->
        when (item) {
            is ScenarioListUiState.Item.SortItem -> item
            is ScenarioListUiState.Item.ScenarioItem.Valid.Dumb -> item.copy(
                showExportCheckbox = true,
                checkedForExport = backupSelection.dumbSelection.contains(item.scenarioId)
            )
            is ScenarioListUiState.Item.ScenarioItem.Valid.Smart -> item.copy(
                showExportCheckbox = true,
                checkedForExport = backupSelection.smartSelection.contains(item.scenarioId)
            )
            else -> null
        }
    }

    private fun List<ScenarioListUiState.Item>.updateExpanded(
        expanded: ScenarioExpandedSelection,
    ) : List<ScenarioListUiState.Item> = map { item ->
        when (item) {
            is ScenarioListUiState.Item.ScenarioItem.Valid.Dumb ->
                item.copy(expanded = expanded.dumbSelection.contains(item.scenarioId))
            is ScenarioListUiState.Item.ScenarioItem.Valid.Smart ->
                item.copy(expanded = expanded.smartSelection.contains(item.scenarioId))
            else -> item
        }
    }

    private fun MutableSet<Long>.toggleExpandedSelection(id: Long): MutableSet<Long> {
        if (!contains(id)) add(id)
        else remove(id)

        return this
    }
}

data class ScenarioExpandedSelection(
    val dumbSelection: Set<Long> = mutableSetOf(),
    val smartSelection: Set<Long> = mutableSetOf(),
)
