/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.crash

import android.content.Context
import androidx.annotation.MainThread
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.IO
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/** Coordinates the one startup recovery with the first check for reports on Home. */
@Singleton
internal class NativeCrashRecovery(
    ioDispatcher: CoroutineDispatcher,
    private val hasCheckpoint: () -> Boolean,
    private val capture: () -> Unit,
) {
    @Inject constructor(
        @ApplicationContext context: Context,
        @Dispatcher(IO) ioDispatcher: CoroutineDispatcher,
    ) : this(ioDispatcher, context::hasNativeExitCheckpoint, context::captureHistoricalNativeCrash)

    private val scope = CoroutineScope(ioDispatcher)
    private val completed = CompletableDeferred<Unit>()
    private var started = false

    @MainThread
    fun start() {
        if (started) return
        started = true
        // Avoid main-thread disk stats, ActivityManager IPC, and AtomicFile writes during Application.onCreate().
        // Home's crash-report check still gates on awaitCompletion().
        scope.launch {
            hasCheckpoint()
            captureAndComplete()
        }
    }

    @MainThread
    suspend fun awaitCompletion() {
        start()
        completed.await()
    }

    private fun captureAndComplete() {
        try {
            capture()
        } finally {
            completed.complete(Unit)
        }
    }
}
