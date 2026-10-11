/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.navigation

import android.content.Context
import android.content.Intent
import android.graphics.Point
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.Multibinds

/** Runtime plug-in for the shared home permission/capture flow. No additional Activity. */
interface AdvancedScenarioLoader {
    /** Probe an existing Advanced session; null means this runtime does not own the loaded macro. */
    suspend fun selectFromHome(context: Context, selection: HomeMacroSelection): Boolean? = null
    suspend fun switchFromSmart(context: Context, id: String): Boolean = false
    suspend fun load(context: Context, id: String, resultCode: Int, data: Intent, size: Point): Boolean
}

sealed interface HomeMacroSelection {
    data class Smart(val scenario: io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario) : HomeMacroSelection
    data class Simple(val scenario: io.github.vibhor1102.macrion.core.dumb.domain.model.DumbScenario) : HomeMacroSelection
    data class Advanced(val id: String) : HomeMacroSelection
}

@Module
@InstallIn(SingletonComponent::class)
abstract class AdvancedScenarioLoaderModule {
    @Multibinds abstract fun loaders(): Set<AdvancedScenarioLoader>
}
