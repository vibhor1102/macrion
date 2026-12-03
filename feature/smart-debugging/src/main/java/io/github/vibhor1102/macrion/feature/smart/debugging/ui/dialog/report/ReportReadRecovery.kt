/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report

import android.util.Log
import io.github.vibhor1102.macrion.core.base.extensions.retryFailedRead
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/** Retry reads for the current recording. A replacement recording cancels the previous lookup. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun <Recording : Any, Contents : Any> Flow<Recording?>.observeReportContents(
    unavailable: Contents,
    read: (Recording) -> Flow<Contents>,
): Flow<Contents> = flatMapLatest { recording ->
    if (recording == null) return@flatMapLatest flowOf(unavailable)

    flow<Contents?> { emitAll(read(recording)) }
        .retryFailedRead { error -> Log.w("DebugReport", "Could not load report contents", error) }
        .map { it ?: unavailable }
}.catch { error ->
    if (error is CancellationException || error !is Exception) throw error
    Log.w("DebugReport", "Could not observe saved reports", error)
    emit(unavailable)
}
