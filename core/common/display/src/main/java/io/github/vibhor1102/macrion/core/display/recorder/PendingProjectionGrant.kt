/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.core.display.recorder

import android.content.Intent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Keeps screen capture consent across Activity recreation and lets exactly one caller consume it. */
class PendingProjectionGrant<T> {
    class Grant<T>(val target: T, val resultCode: Int, val data: Intent)

    private val pending = MutableStateFlow<Grant<T>?>(null)
    val grant = pending.asStateFlow()

    fun record(target: T, resultCode: Int, data: Intent) {
        pending.value = Grant(target, resultCode, data)
    }

    fun consume(expected: Grant<T>): Boolean = pending.compareAndSet(expected, null)

    /** A cancelled lookup leaves consent available to the next Activity instance. */
    suspend fun <R : Any> resolveAndConsume(expected: Grant<T>, resolve: suspend (T) -> R?): ProjectionTargetResolution<R> {
        if (pending.value !== expected) return ProjectionTargetResolution.Superseded

        val resolution = try {
            resolve(expected.target)?.let { ProjectionTargetResolution.Resolved(it) }
                ?: ProjectionTargetResolution.Missing
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ProjectionTargetResolution.Failed(error)
        }

        currentCoroutineContext().ensureActive()
        if (!consume(expected)) return ProjectionTargetResolution.Superseded
        return resolution
    }
}

sealed interface ProjectionTargetResolution<out T> {
    data class Resolved<T>(val target: T) : ProjectionTargetResolution<T>
    data class Failed(val error: Exception) : ProjectionTargetResolution<Nothing>
    data object Missing : ProjectionTargetResolution<Nothing>
    data object Superseded : ProjectionTargetResolution<Nothing>
}
