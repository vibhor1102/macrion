package io.github.vibhor1102.macrion.feature.smart.config.ui.scenario.switcher

import android.content.res.Configuration
import android.view.ViewGroup
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.common.overlays.base.viewModels
import io.github.vibhor1102.macrion.core.common.overlays.dialog.OverlayDialog
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.processing.domain.model.ScenarioSwitchResult
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import io.github.vibhor1102.macrion.core.ui.compose.OverlayDialogShape
import io.github.vibhor1102.macrion.feature.smart.config.R
import io.github.vibhor1102.macrion.feature.smart.config.di.ScenarioConfigViewModelsEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import io.github.vibhor1102.macrion.core.ui.R as UiR

class ScenarioSwitchDialog(private val onScenarioSelected: suspend (Scenario) -> ScenarioSwitchResult) :
    OverlayDialog(R.style.ScenarioConfigTheme) {
    private val viewModel: ScenarioSwitchViewModel by viewModels(
        entryPoint = ScenarioConfigViewModelsEntryPoint::class.java, creator = { scenarioSwitchViewModel() })
    private class SwitchAttempt(val scenarioId: Identifier)

    private var activeAttempt by mutableStateOf<SwitchAttempt?>(null)
    private val isSwitching: Boolean get() = activeAttempt != null
    private var isShowingSwitchProgress by mutableStateOf(false)
    private var confirmedScenario by mutableStateOf<Scenario?>(null)
    private val snackbar = SnackbarHostState()
    private var errorJob: Job? = null

    override fun onCreateView(): ViewGroup = ComposeView(context).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        setContent { MacrionTheme { this@ScenarioSwitchDialog.Content() } }
    }
    override fun back() {
        if (!isSwitching) super.back()
    }

    override fun onStop() {
        clearError()
        activeAttempt = null
        isShowingSwitchProgress = false
        confirmedScenario = null
        super.onStop()
    }

    @Composable private fun Content() {
        val state = viewModel.uiState.collectAsStateWithLifecycle().value
        val columns = if (LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE) 2 else 1
        Surface(
            shape = OverlayDialogShape,
            color = MaterialTheme.colorScheme.surfaceContainerLowest,
        ) {
            Scaffold(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                snackbarHost = { SnackbarHost(snackbar) },
                topBar = {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = ::back, enabled = !isSwitching) {
                            Icon(painterResource(io.github.vibhor1102.macrion.core.ui.R.drawable.ic_back), null)
                        }
                        Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                            Text(context.getString(R.string.dialog_title_scenario_switcher), style = MaterialTheme.typography.titleLarge)
                        }
                    }
                },
            ) { padding ->
                val contentModifier = Modifier.fillMaxSize().padding(padding)
                when (state) {
                    ScenarioSwitchUiState.Loading -> Box(contentModifier, contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                    ScenarioSwitchUiState.Unavailable -> SwitcherMessage(
                        io.github.vibhor1102.macrion.core.ui.R.string.message_scenario_list_load_retrying, contentModifier,
                    )
                    is ScenarioSwitchUiState.Ready -> if (state.scenarios.isEmpty()) {
                        SwitcherMessage(R.string.scenario_switcher_empty, contentModifier)
                    } else {
                        LazyVerticalGrid(
                            GridCells.Fixed(columns), contentModifier,
                            contentPadding = PaddingValues(bottom = 16.dp),
                        ) {
                            items(state.scenarios, key = { it.id.toString() }) { scenario ->
                                ScenarioCard(
                                    scenario,
                                    isCurrent = scenario.id == state.currentScenario?.id,
                                    enabled = !isSwitching && state.isPaused,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun SwitcherMessage(@StringRes message: Int, modifier: Modifier) {
        Box(modifier.padding(24.dp), contentAlignment = Alignment.Center) {
            Text(context.getString(message), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }

    @Composable private fun ScenarioCard(scenario: Scenario, isCurrent: Boolean, enabled: Boolean) {
        Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)
            .clickable(enabled = enabled) { selectScenario(scenario.id) }, shape = RoundedCornerShape(10.dp),
            colors = CardDefaults.cardColors(containerColor = if (isCurrent) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 72.dp).padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.ic_smart), null, Modifier.size(28.dp))
                Text(scenario.name, Modifier.weight(1f).padding(horizontal = 12.dp), style = MaterialTheme.typography.titleMedium,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                when {
                    isShowingSwitchProgress && activeAttempt?.scenarioId == scenario.id -> CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 3.dp)
                    confirmedScenario?.id == scenario.id -> Icon(painterResource(UiR.drawable.ic_confirm), null, Modifier.size(28.dp))
                }
            }
        }
    }

    private fun selectScenario(id: Identifier) {
        if (isSwitching) return
        clearError()

        val state = viewModel.uiState.value as? ScenarioSwitchUiState.Ready ?: return
        val scenario = state.scenarios.firstOrNull { it.id == id }
        when {
            !state.isPaused || state.currentScenario == null -> showError(R.string.scenario_switcher_error_paused)
            scenario == null -> showError(R.string.scenario_switcher_error_unavailable)
            state.currentScenario.id == id -> super.back()
            else -> startSwitch(scenario)
        }
    }

    private fun startSwitch(scenario: Scenario) {
        val attempt = SwitchAttempt(scenario.id)
        activeAttempt = attempt
        lifecycleScope.launch {
            val progressJob = launch {
                delay(SWITCH_PROGRESS_DELAY_MS)
                if (activeAttempt === attempt) isShowingSwitchProgress = true
            }
            val errorMessage = try {
                when (onScenarioSelected(scenario)) {
                    ScenarioSwitchResult.Success -> null
                    ScenarioSwitchResult.ServiceUnavailable -> R.string.scenario_switcher_error_service
                    ScenarioSwitchResult.InvalidProcessingState -> R.string.scenario_switcher_error_paused
                    ScenarioSwitchResult.ProjectionUnavailable -> R.string.scenario_switcher_error_projection
                    ScenarioSwitchResult.CurrentScenario -> R.string.scenario_switcher_error_current
                    ScenarioSwitchResult.ScenarioUnavailable -> R.string.scenario_switcher_error_unavailable
                    ScenarioSwitchResult.PersistenceFailure -> R.string.scenario_switcher_error_persistence
                }
            } catch (cancelled: CancellationException) {
                if (activeAttempt === attempt) {
                    isShowingSwitchProgress = false
                    activeAttempt = null
                }
                throw cancelled
            } catch (_: Exception) {
                R.string.scenario_switcher_error_unknown
            } finally {
                progressJob.cancel()
                if (activeAttempt === attempt) isShowingSwitchProgress = false
            }

            if (activeAttempt !== attempt) return@launch
            if (errorMessage != null) {
                activeAttempt = null
                showError(errorMessage, retryId = scenario.id)
                return@launch
            }

            confirmedScenario = scenario
            delay(SWITCH_CONFIRMATION_DURATION_MS)
            if (activeAttempt === attempt) super@ScenarioSwitchDialog.back()
        }
    }

    private fun clearError() {
        errorJob?.cancel()
        errorJob = null
    }

    private fun showError(message: Int, retryId: Identifier? = null) {
        val state = viewModel.uiState.value as? ScenarioSwitchUiState.Ready
        val canRetry = retryId != null && state?.scenarios?.any { it.id == retryId } == true
        errorJob = lifecycleScope.launch {
            val result = snackbar.showSnackbar(
                message = context.getString(message),
                actionLabel = if (canRetry) context.getString(R.string.scenario_switcher_retry) else null,
            )
            if (result == SnackbarResult.ActionPerformed && retryId != null) {
                errorJob = null
                selectScenario(retryId)
            }
        }
    }
}

private const val SWITCH_CONFIRMATION_DURATION_MS = 100L
private const val SWITCH_PROGRESS_DELAY_MS = 200L
