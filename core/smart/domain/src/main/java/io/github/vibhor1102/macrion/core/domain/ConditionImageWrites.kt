/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.domain

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/** Orders condition file publication and deletion with the Room writes that change their references. */
@Singleton
class ConditionImageWrites @Inject constructor() {
    private val mutex = Mutex()

    // Acquire this before starting a Room write transaction. Hold it until any related file work is done.
    suspend fun <T> withLock(action: suspend () -> T): T = mutex.withLock { action() }
}
