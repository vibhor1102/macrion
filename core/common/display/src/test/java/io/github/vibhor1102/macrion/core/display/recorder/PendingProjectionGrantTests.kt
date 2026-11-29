/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.core.display.recorder

import android.content.Intent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class PendingProjectionGrantTests {
    @Test
    fun staleConsumerCannotClearAReplacementGrant() {
        val pending = PendingProjectionGrant<Long>()
        val data = Intent()
        pending.record(5, -1, data)
        val previous = checkNotNull(pending.grant.value)
        pending.record(5, -1, data)
        val replacement = checkNotNull(pending.grant.value)

        assertFalse(pending.consume(previous))
        assertSame(replacement, pending.grant.value)
        assertTrue(pending.consume(replacement))
        assertNull(pending.grant.value)
        assertFalse(pending.consume(replacement))
    }
}
