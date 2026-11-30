/*
 * Copyright (C) 2023 Kevin Buzeau
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package io.github.vibhor1102.macrion.core.dumb.engine

import io.github.vibhor1102.macrion.core.dumb.domain.model.Repeatable
import io.github.vibhor1102.macrion.core.dumb.domain.model.RepeatableWithDelay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

internal suspend fun Repeatable.repeat(action: suspend () -> Unit) {
    val context = currentCoroutineContext()
    val infinite = isRepeatInfinite
    val delayMs = (this as? RepeatableWithDelay)?.repeatDelayMs ?: 0L
    val count = repeatCount
    var completed = 0
    while (infinite || completed < count) {
        // An action such as a legacy zero-duration wait may never suspend.
        context.ensureActive()
        action()
        if (delayMs > 0) delay(delayMs)
        if (!infinite) completed++
    }
}
