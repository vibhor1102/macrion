/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.scenarios.switcher

import android.view.ViewGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import dagger.hilt.EntryPoint
import dagger.hilt.EntryPoints
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.advanced.library.AdvancedMacroCatalogRepository
import io.github.vibhor1102.macrion.advanced.navigation.AdvancedScenarioLoader
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroSummary
import io.github.vibhor1102.macrion.core.common.overlays.dialog.OverlayDialog
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import io.github.vibhor1102.macrion.core.settings.domain.model.ScenarioSortItem
import io.github.vibhor1102.macrion.core.settings.domain.model.sortedByScenarioSortSettings
import io.github.vibhor1102.macrion.core.ui.compose.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import io.github.vibhor1102.macrion.core.ui.R as UiR

internal sealed interface ScreenScenarioChoice {
    val key: String
    val name: String
    val sort: ScenarioSortItem
    data class Smart(val scenario: Scenario) : ScreenScenarioChoice {
        override val key = "smart:${scenario.id.databaseId}"
        override val name = scenario.name
        override val sort = ScenarioSortItem(scenario.id.databaseId, name,
            scenario.stats?.lastStartTimestampMs ?: 0L, scenario.stats?.startCount ?: 0L)
    }
    data class Advanced(val macro: AdvancedMacroSummary) : ScreenScenarioChoice {
        override val key = "advanced:${macro.id}"
        override val name = macro.name
        override val sort = ScenarioSortItem(macro.id.hashCode().toLong(), name, macro.lastStartTimestamp, macro.startCount)
    }
}

/** One picker for both screen-automation modes, regardless of the currently loaded engine. */
internal class ScreenScenarioSwitchDialog(
    private val currentKey: String,
    private val onSwitch: suspend (ScreenScenarioChoice) -> Boolean,
) : OverlayDialog(UiR.style.AppTheme) {
    private val dependencies by lazy { EntryPoints.get(context.applicationContext, ScreenScenarioSwitchDependencies::class.java) }
    private var switching by mutableStateOf(false)
    private var loading by mutableStateOf(true)
    private var choices by mutableStateOf<List<ScreenScenarioChoice>>(emptyList())
    private var error by mutableStateOf(false)
    override fun onCreateView(): ViewGroup = ComposeView(context).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        setContent { MacrionTheme {
            LaunchedEffect(Unit) {
                combine(dependencies.smart().scenarios, dependencies.advanced().catalog,
                    dependencies.settings().scenarioSortSettings) { smart, advanced, sort ->
                    (smart.map { ScreenScenarioChoice.Smart(it) } + advanced.map { ScreenScenarioChoice.Advanced(it) })
                        .sortedByScenarioSortSettings(sort) { it.sort }
                }.collect { choices = it; loading = false }
            }
            Surface(shape = OverlayDialogShape, color = MaterialTheme.colorScheme.surfaceContainerLowest) {
                Column(Modifier.fillMaxWidth()) {
                    Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        IconButton(onClick = { back() }, enabled = !switching) {
                            Icon(painterResource(UiR.drawable.ic_back), stringResource(R.string.content_desc_back))
                        }
                        Text(stringResource(io.github.vibhor1102.macrion.feature.smart.config.R.string.dialog_title_scenario_switcher),
                            style = MaterialTheme.typography.titleLarge)
                    }
                    if (loading || switching) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (error) Text(stringResource(io.github.vibhor1102.macrion.feature.smart.config.R.string.scenario_switcher_error_unknown), Modifier.padding(16.dp),
                        color = MaterialTheme.colorScheme.error)
                    val columns = if (LocalConfiguration.current.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) 2 else 1
                    LazyVerticalGrid(GridCells.Fixed(columns), Modifier.fillMaxWidth().weight(1f, fill = false)) {
                        items(choices, key = { it.key }) { choice ->
                            ScenarioPickerCard(choice.name, if (choice is ScreenScenarioChoice.Smart) R.drawable.ic_smart else R.drawable.ic_advanced_code,
                                choice.key == currentKey, !loading && !switching) {
                                if (choice.key == currentKey) back()
                                else {
                                    switching = true; error = false
                                    lifecycleScope.launch {
                                        try {
                                            // Resolve again so a stale catalog row cannot resurrect a deleted Smart macro.
                                            val live = if (choice is ScreenScenarioChoice.Smart)
                                                dependencies.smart().getScenario(choice.scenario.id.databaseId)?.let { ScreenScenarioChoice.Smart(it) }
                                            else choice
                                            if (live != null && onSwitch(live)) { switching = false; if (overlayManager.getBackStackTop() === this@ScreenScenarioSwitchDialog) back() } else error = true
                                        } catch (cancelled: CancellationException) { throw cancelled }
                                        catch (failure: Exception) { android.util.Log.e("ScenarioSwitcher", "Unable to switch", failure); error = true }
                                        finally { switching = false }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } }
    }
    override fun back() { if (!switching) super.back() }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface ScreenScenarioSwitchDependencies {
    fun smart(): IRepository
    fun advanced(): AdvancedMacroCatalogRepository
    fun settings(): SettingsRepository
    fun loaders(): Set<@JvmSuppressWildcards AdvancedScenarioLoader>
}
