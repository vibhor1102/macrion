/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.core.display.recorder

import android.content.Intent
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
}
