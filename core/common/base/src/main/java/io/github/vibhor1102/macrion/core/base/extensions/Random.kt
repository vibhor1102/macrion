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
package io.github.vibhor1102.macrion.core.base.extensions

import android.graphics.PointF
import android.graphics.RectF

import kotlin.random.Random
import kotlin.random.nextInt
import kotlin.random.nextLong

fun Random.nextFloat(from: Float, until: Float): Float =
    (until - from) * nextFloat() + from

fun Random.nextPositionIn(area: RectF): PointF =
    PointF(nextFloat(area.left, area.right), nextFloat(area.top, area.bottom))

/** Select from the inclusive offset range, clipped at the bounds of the number type. */
fun Random.nextIntInOffset(value: Int, offset: Int): Int {
    require(offset >= 0)
    val from = (value.toLong() - offset).coerceAtLeast(Int.MIN_VALUE.toLong()).toInt()
    val to = (value.toLong() + offset).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    return nextInt(from..to)
}

fun Random.nextLongInOffset(value: Long, offset: Long): Long {
    require(offset >= 0)
    val from = if (value < Long.MIN_VALUE + offset) Long.MIN_VALUE else value - offset
    val to = if (value > Long.MAX_VALUE - offset) Long.MAX_VALUE else value + offset
    return nextLong(from..to)
}
