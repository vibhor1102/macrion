/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.tutorial.impl.engine.subject

import android.os.Build
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.tutorial.subject.TutorialSubject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class TimingGameEngineTests {
    @Test
    fun scoresEarlyAndLateTapsFromElapsedIntervals() {
        val game = TimingGameEngine(
            TutorialSubject.TimingGame(0, clickCount = 3, frequencyMs = 100, targetTotalDiffMs = 10),
        )
        game.start()
        ShadowSystemClock.advanceBy(Duration.ofMillis(80))
        game.onGameTimingButtonHit()
        assertEquals(20L, game.state.value.lastTimeDiffMs)
        assertNull(game.state.value.isWon)

        ShadowSystemClock.advanceBy(Duration.ofMillis(120))
        game.onGameTimingButtonHit()
        assertEquals(-20L, game.state.value.lastTimeDiffMs)
        assertEquals(0L, game.state.value.cumulativeTimeDiffMs)
        assertEquals(true, game.state.value.isWon)
    }
}
