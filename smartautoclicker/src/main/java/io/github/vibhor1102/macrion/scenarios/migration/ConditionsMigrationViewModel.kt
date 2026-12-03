/*
 * Copyright (C) 2025 Kevin Buzeau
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
package io.github.vibhor1102.macrion.scenarios.migration

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.vibhor1102.macrion.R

import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.IO
import io.github.vibhor1102.macrion.core.base.extensions.retryFailedRead
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.ui.bindings.buttons.LoadableButtonState

import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
@OptIn(ExperimentalCoroutinesApi::class)
class ConditionsMigrationViewModel @Inject constructor(
    @ApplicationContext context: Context,
    @param:Dispatcher(IO) private val ioDispatcher: CoroutineDispatcher,
    private val smartRepository: IRepository,
) : ViewModel() {

    private val migrationState: MutableStateFlow<MigrationState> = MutableStateFlow(MigrationState.NOT_STARTED)
    private val conditionsToMigrate = smartRepository.legacyConditionsCount
        .retryFailedRead { error -> Log.w(TAG, "Could not check for legacy images", error) }
        .onStart { emit(null) }

    val uiState: Flow<ConditionsMigrationUiState> = migrationState.flatMapLatest { state ->
        when (state) {
            MigrationState.NOT_STARTED, MigrationState.STARTED ->
                conditionsToMigrate.map { count -> context.getUiState(state, count) }

            MigrationState.FINISHED, MigrationState.FINISHED_WITH_ERROR ->
                flowOf(context.getUiState(state, conditionsCount = null))
        }
    }

    internal fun hasUnacknowledgedMigration(): Boolean = migrationState.value != MigrationState.NOT_STARTED

    fun startMigration() {
        if (!migrationState.compareAndSet(MigrationState.NOT_STARTED, MigrationState.STARTED)) return

        viewModelScope.launch(ioDispatcher) {
            val succeeded = try {
                smartRepository.migrateLegacyImageConditions()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e(TAG, "Legacy image conversion failed", error)
                false
            }
            migrationState.value = if (succeeded) MigrationState.FINISHED else MigrationState.FINISHED_WITH_ERROR
        }
    }

    fun acknowledgeResult() {
        when (migrationState.value) {
            MigrationState.FINISHED, MigrationState.FINISHED_WITH_ERROR -> migrationState.value = MigrationState.NOT_STARTED
            MigrationState.NOT_STARTED, MigrationState.STARTED -> Unit
        }
    }
}

private fun Context.getUiState(state: MigrationState, conditionsCount: Int?): ConditionsMigrationUiState =
    when (state) {
        MigrationState.NOT_STARTED ->
            ConditionsMigrationUiState(
                migrationState = state,
                textState = conditionsCount?.let { getMigrationCountText(it) },
                buttonState = if (conditionsCount == null) {
                    LoadableButtonState.Loading(getString(R.string.button_condition_migration_start))
                } else {
                    LoadableButtonState.Loaded.Enabled(getString(R.string.button_condition_migration_start))
                },
            )

        MigrationState.STARTED ->
            ConditionsMigrationUiState(
                migrationState = state,
                textState = conditionsCount?.let { getMigrationCountText(it) },
                buttonState = LoadableButtonState.Loading(getString(R.string.button_condition_migration_running))
            )

        MigrationState.FINISHED ->
            ConditionsMigrationUiState(
                migrationState = state,
                textState = getString(R.string.message_condition_migration_success),
                buttonState = LoadableButtonState.Loaded.Enabled(getString(R.string.button_condition_migration_finished))
            )

        MigrationState.FINISHED_WITH_ERROR ->
            ConditionsMigrationUiState(
                migrationState = state,
                textState = getString(R.string.message_condition_migration_error),
                buttonState = LoadableButtonState.Loaded.Enabled(getString(R.string.button_condition_migration_finished))
            )
    }

private fun Context.getMigrationCountText(count: Int): String =
    resources.getQuantityString(R.plurals.message_condition_migration_count, count, count)

data class ConditionsMigrationUiState(
    val migrationState: MigrationState,
    val textState: String?,
    val buttonState: LoadableButtonState,
)

enum class MigrationState {
    NOT_STARTED,
    STARTED,
    FINISHED,
    FINISHED_WITH_ERROR,
}

private const val TAG = "ConditionsMigration"
