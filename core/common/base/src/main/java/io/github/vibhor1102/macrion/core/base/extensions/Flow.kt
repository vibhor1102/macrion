/*
 * Copyright (C) 2022 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.base.extensions

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen

/** Returns a flow containing the results of applying the given transform function to each value of the original flow. */
inline fun <T, R> Flow<List<T>>.mapList(crossinline transform: suspend (value: T) -> R): Flow<List<R>> =
    map { list ->
        list.map { mapValue ->
            transform(mapValue)
        }
    }

/** Returns a flow containing the results of applying the given transform function to each value of the original flow. */
inline fun <T, R> Flow<List<T>>.mapListIndexed(crossinline transform: suspend (index: Int, value: T) -> R): Flow<List<R>> =
    map { list ->
        list.mapIndexed { index, mapValue ->
            transform(index, mapValue)
        }
    }

/** Clear stale data and retry a failed read for as long as the caller observes it. */
fun <T : Any> Flow<T?>.retryFailedRead(onFailure: (Exception) -> Unit): Flow<T?> =
    retryWhen { error, attempt ->
        if (error !is Exception || error is CancellationException) return@retryWhen false
        if (attempt == 0L) onFailure(error)
        emit(null)
        delay(OBSERVED_READ_RETRY_MS)
        true
    }

private const val OBSERVED_READ_RETRY_MS = 5_000L
