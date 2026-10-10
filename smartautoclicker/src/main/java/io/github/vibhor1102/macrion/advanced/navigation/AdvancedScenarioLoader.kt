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
    suspend fun switchFromSmart(context: Context, id: String): Boolean = false
    suspend fun load(context: Context, id: String, resultCode: Int, data: Intent, size: Point): Boolean
}

@Module
@InstallIn(SingletonComponent::class)
abstract class AdvancedScenarioLoaderModule {
    @Multibinds abstract fun loaders(): Set<AdvancedScenarioLoader>
}
