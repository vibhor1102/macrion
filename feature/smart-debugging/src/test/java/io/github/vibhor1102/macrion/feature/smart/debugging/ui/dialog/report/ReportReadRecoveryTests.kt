/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report

import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class ReportReadRecoveryTests {

    @Test
    fun aFailedLookupReplacesReportContentsWithUnavailable() = runTest {
        val report = flow {
            emit(true)
            throw IllegalStateException("Database unavailable")
        }

        assertEquals(listOf(true, false), report.recoverReportRead(false).toList())
    }

    @Test
    fun cancellationStillClosesTheReportReadWithoutPublishingUnavailable() = runTest {
        val cancelled = CancellationException("Report closed")
        val emitted = mutableListOf<Boolean>()
        val result = runCatching {
            flow<Boolean> { throw cancelled }.recoverReportRead(false).toList(emitted)
        }

        assertSame(cancelled, result.exceptionOrNull())
        assertEquals(emptyList<Boolean>(), emitted)
    }
}
