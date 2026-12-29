/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.crash

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NativeCrashRecoveryTest {
    @Test
    fun existingCheckpointRecoversOnceWhileHomeCanWaitAcrossRecreation() = runTest {
        var captures = 0
        val recovery = NativeCrashRecovery(StandardTestDispatcher(testScheduler), hasCheckpoint = { true }) {
            captures++
        }

        recovery.start()
        assertEquals(0, captures)

        val initialHome = launch(start = CoroutineStart.UNDISPATCHED) { recovery.awaitCompletion() }
        initialHome.cancel()

        var homeCanCheckReports = false
        val recreatedHome = launch(start = CoroutineStart.UNDISPATCHED) {
            recovery.awaitCompletion()
            homeCanCheckReports = true
        }
        assertFalse(homeCanCheckReports)

        runCurrent()
        initialHome.join()
        recreatedHome.join()
        assertTrue(homeCanCheckReports)
        assertEquals(1, captures)
    }

    @Test
    fun firstCheckpointIsEstablishedOffMainThreadWhileHomeWaits() = runTest {
        var captures = 0
        var checkpointChecks = 0
        val recovery = NativeCrashRecovery(
            StandardTestDispatcher(testScheduler),
            hasCheckpoint = { checkpointChecks++; false },
        ) {
            captures++
        }

        recovery.start()
        assertEquals(0, checkpointChecks)
        assertEquals(0, captures)

        var homeCanCheckReports = false
        val home = launch(start = CoroutineStart.UNDISPATCHED) {
            recovery.awaitCompletion()
            homeCanCheckReports = true
        }
        assertFalse(homeCanCheckReports)

        runCurrent()
        home.join()
        assertTrue(homeCanCheckReports)
        assertEquals(1, checkpointChecks)
        assertEquals(1, captures)
    }
}
