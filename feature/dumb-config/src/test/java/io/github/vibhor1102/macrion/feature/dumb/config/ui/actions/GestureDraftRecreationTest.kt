/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.dumb.config.ui.actions

import android.content.Context
import android.graphics.Point
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbAction
import io.github.vibhor1102.macrion.feature.dumb.config.ui.actions.click.DumbClickViewModel
import io.github.vibhor1102.macrion.feature.dumb.config.ui.actions.swipe.DumbSwipeViewModel
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class GestureDraftRecreationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val scenarioId = Identifier(databaseId = 1)

    @Test
    fun recreatingTheClickEditorKeepsThePendingClick() {
        val click = DumbAction.DumbClick(
            id = Identifier(databaseId = 2), scenarioId = scenarioId, name = "Click",
            repeatCount = 1, isRepeatInfinite = false, repeatDelayMs = 0,
            position = Point(12, 34), pressDurationMs = 20,
        )
        val model = DumbClickViewModel(context)
        model.initializeDraft(click)
        model.setName("Longer click")
        model.setPressDurationMs(40)

        model.initializeDraft(click)

        assertEquals(click.copy(name = "Longer click", pressDurationMs = 40), model.getEditedDumbClick())
    }

    @Test
    fun recreatingTheSwipeEditorKeepsThePendingSwipe() {
        val swipe = DumbAction.DumbSwipe(
            id = Identifier(databaseId = 3), scenarioId = scenarioId, name = "Swipe",
            repeatCount = 1, isRepeatInfinite = false, repeatDelayMs = 0,
            fromPosition = Point(12, 34), toPosition = Point(56, 78), swipeDurationMs = 40,
        )
        val model = DumbSwipeViewModel(context)
        model.initializeDraft(swipe)
        model.setName("Repeated swipe")
        model.setRepeatCount(3)

        model.initializeDraft(swipe)

        assertEquals(swipe.copy(name = "Repeated swipe", repeatCount = 3), model.getEditedDumbSwipe())
    }
}
