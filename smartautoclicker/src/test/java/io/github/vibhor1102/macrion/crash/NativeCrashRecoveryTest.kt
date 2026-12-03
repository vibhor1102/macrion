/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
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
    fun firstCheckpointIsEstablishedBeforeStartupContinues() = runTest {
        var captures = 0
        val recovery = NativeCrashRecovery(StandardTestDispatcher(testScheduler), hasCheckpoint = { false }) {
            captures++
        }

        recovery.start()
        assertEquals(1, captures)

        recovery.awaitCompletion()
        runCurrent()
        assertEquals(1, captures)
    }
}
