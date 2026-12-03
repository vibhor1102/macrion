/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.externallaunch.qstile.ui

import android.app.PendingIntent
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class QSTileLaunchIntentTest {

    @Test
    fun differentSelectionsHaveDistinctPendingIntentIdentities() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        fun pending(scenarioId: Long, isSmart: Boolean): PendingIntent {
            val intent = QSTileLauncherActivity.getLaunchIntent(context, scenarioId, isSmart)
            assertEquals(QSTileLauncherActivity::class.java.name, intent.component?.className)
            return PendingIntent.getActivity(
                context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT,
            )
        }

        val simple = pending(17, isSmart = false)
        val smart = pending(17, isSmart = true)
        val otherSimple = pending(18, isSmart = false)
        try {
            assertNotEquals(simple, smart)
            assertNotEquals(simple, otherSimple)
            assertEquals(simple, pending(17, isSmart = false))
        } finally {
            simple.cancel()
            smart.cancel()
            otherSimple.cancel()
        }
    }
}
