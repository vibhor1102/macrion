/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.base.extensions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class RandomOffsetTests {

    @Test
    fun ordinaryOffsetsKeepTheirInclusiveRange() {
        val expected = Random(42)
        val actual = Random(42)
        repeat(32) {
            assertEquals(expected.nextInt(45, 56), actual.nextIntInOffset(50, 5))
            assertEquals(expected.nextLong(495, 506), actual.nextLongInOffset(500, 5))
        }
    }

    @Test
    fun offsetsDoNotWrapAtTheBoundsOfAnInt() {
        val random = Random(42)
        repeat(32) {
            assertTrue(random.nextIntInOffset(Int.MAX_VALUE, 5) in (Int.MAX_VALUE - 5)..Int.MAX_VALUE)
            assertTrue(random.nextIntInOffset(Int.MIN_VALUE, 5) in Int.MIN_VALUE..(Int.MIN_VALUE + 5))
        }
        assertEquals(Int.MAX_VALUE, random.nextIntInOffset(Int.MAX_VALUE, 0))
    }

    @Test
    fun offsetsDoNotWrapAtTheBoundsOfALong() {
        val random = Random(42)
        repeat(32) {
            assertTrue(random.nextLongInOffset(Long.MAX_VALUE, 5) in (Long.MAX_VALUE - 5)..Long.MAX_VALUE)
            assertTrue(random.nextLongInOffset(Long.MIN_VALUE, 5) in Long.MIN_VALUE..(Long.MIN_VALUE + 5))
        }
        assertEquals(Long.MAX_VALUE, random.nextLongInOffset(Long.MAX_VALUE, 0))
    }
}
