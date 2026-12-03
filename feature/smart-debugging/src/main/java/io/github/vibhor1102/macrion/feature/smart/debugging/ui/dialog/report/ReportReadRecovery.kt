/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch

internal fun <T> Flow<T>.recoverReportRead(unavailable: T): Flow<T> = catch { error ->
    if (error is CancellationException || error !is Exception) throw error
    Log.w("DebugReport", "Could not load report contents", error)
    emit(unavailable)
}
