/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.library

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.vibhor1102.macrion.advanced.navigation.AdvancedAlphaNavigation
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroStore
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroSummary
import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.IO
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update

/** Observes host-owned Advanced macros without making legacy list loading depend on storage success. */
@Singleton
class AdvancedMacroCatalogRepository internal constructor(
    val enabled: Boolean,
    private val createStore: () -> AdvancedMacroStore,
    private val ioDispatcher: CoroutineDispatcher,
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        @Dispatcher(IO) ioDispatcher: CoroutineDispatcher,
    ) : this(
        enabled = AdvancedAlphaNavigation.isAvailable(context),
        createStore = { AdvancedMacroStore(File(context.filesDir, ROOT_DIRECTORY)) },
        ioDispatcher = ioDispatcher,
    )

    val store: AdvancedMacroStore by lazy(createStore)
    private val refreshRequests = MutableStateFlow(0L)
    private val lastSnapshot = MutableStateFlow<List<AdvancedMacroSummary>>(emptyList())
    private val mutableError = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = mutableError.asStateFlow()

    /** Alpha-off builds never instantiate the store or inspect its files. */
    val catalog: Flow<List<AdvancedMacroSummary>> = if (!enabled) flowOf(emptyList()) else flow {
        combine(store.catalogChanges, refreshRequests) { _, _ ->
            try {
                store.list().also {
                    lastSnapshot.value = it
                    mutableError.value = null
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                mutableError.value = failure.message ?: "Cannot read Advanced macros"
                lastSnapshot.value
            }
        }.collect { emit(it) }
    }.distinctUntilChanged().flowOn(ioDispatcher)

    fun refresh() {
        if (enabled) refreshRequests.update { it + 1 }
    }

    companion object {
        const val ROOT_DIRECTORY = "advanced-macros-alpha"
    }
}
