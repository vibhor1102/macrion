/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.quality.domain

import android.content.Intent
import android.os.Build
import android.os.Looper
import io.github.vibhor1102.macrion.core.common.quality.data.INVALID_TIME
import io.github.vibhor1102.macrion.core.common.quality.data.QualityMetrics
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.time.Duration.Companion.minutes

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class QualityRepositoryTest {
    @Test
    fun newerQualityOwnsTheRecoveryDelay() = runTest {
        val monitor = mockk<QualityMetricsMonitor> {
            every { startingQualityMetrics } returns flowOf(
                QualityMetrics(
                    lastServiceStartTimeMs = 1,
                    lastScenarioStartTimeMs = INVALID_TIME,
                    accessibilityLossCount = 1,
                    troubleshootingDisplayCount = 0,
                ),
            )
        }
        val context = RuntimeEnvironment.getApplication()
        val repository = QualityRepository(context, monitor, StandardTestDispatcher(testScheduler))
        runCurrent()
        assertEquals(Quality.ExternalIssue, repository.quality.value)

        advanceTimeBy(4.minutes)
        context.sendBroadcast(
            Intent("io.github.vibhor1102.macrion.core.common.quality.domain.TEST_STATE")
                .setPackage(context.packageName)
                .putExtra("EXTRA_STATE", "Crashed"),
        )
        shadowOf(Looper.getMainLooper()).idle()
        runCurrent()

        advanceTimeBy(2.minutes)
        runCurrent()
        assertEquals(Quality.Crashed, repository.quality.value)

        advanceTimeBy(58.minutes)
        runCurrent()
        assertEquals(Quality.High, repository.quality.value)
    }
}
