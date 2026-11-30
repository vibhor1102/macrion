/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.core.display.recorder

import android.content.Intent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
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

    @Test
    fun cancelledConsumerLeavesConsentForItsReplacementEvenIfLookupCompletes() = runTest {
        val pending = PendingProjectionGrant<Long>()
        pending.record(5, -1, Intent())
        val grant = checkNotNull(pending.grant.value)
        val lookupStarted = CompletableDeferred<Unit>()
        val finishLookup = CompletableDeferred<Unit>()
        val oldConsumer = launch {
            pending.resolveAndConsume(grant) {
                withContext(NonCancellable) {
                    lookupStarted.complete(Unit)
                    finishLookup.await()
                    "Scenario"
                }
            }
        }
        lookupStarted.await()
        oldConsumer.cancel()
        finishLookup.complete(Unit)
        oldConsumer.cancelAndJoin()

        assertSame(grant, pending.grant.value)
        assertEquals(
            ProjectionTargetResolution.Resolved("Scenario"),
            pending.resolveAndConsume(grant) { "Scenario" },
        )
        assertNull(pending.grant.value)
    }

    @Test
    fun lookupFailureClearsOnlyTheGrantThatWasLookedUp() = runTest {
        val pending = PendingProjectionGrant<Long>()
        pending.record(5, -1, Intent())
        val old = checkNotNull(pending.grant.value)
        val lookupStarted = CompletableDeferred<Unit>()
        val finishLookup = CompletableDeferred<Unit>()
        val failure = IllegalStateException("Test database failure")
        val oldLookup = async {
            pending.resolveAndConsume<String>(old) {
                lookupStarted.complete(Unit)
                finishLookup.await()
                throw failure
            }
        }
        lookupStarted.await()
        pending.record(5, -1, Intent())
        val replacement = checkNotNull(pending.grant.value)
        finishLookup.complete(Unit)

        assertEquals(ProjectionTargetResolution.Superseded, oldLookup.await())
        assertSame(replacement, pending.grant.value)
        assertEquals(
            ProjectionTargetResolution.Failed(failure),
            pending.resolveAndConsume<String>(replacement) { throw failure },
        )
        assertNull(pending.grant.value)
    }

    @Test
    fun aDeletedScenarioConsumesTheGrantWithoutResolvingATarget() = runTest {
        val pending = PendingProjectionGrant<Long>()
        pending.record(5, -1, Intent())
        val grant = checkNotNull(pending.grant.value)

        assertEquals(ProjectionTargetResolution.Missing, pending.resolveAndConsume<String>(grant) { null })
        assertNull(pending.grant.value)
    }

}
