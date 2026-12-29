/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.smart.config.ui.common.model.condition

import android.content.Context
import android.graphics.Rect
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.model.EXACT
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.feature.smart.config.R
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiScreenConditionTest {
    private val context = mockk<Context> {
        every { getString(any(), any()) } returns "4%"
    }

    @Test
    fun unsupportedImageModeShowsARepairableCondition() {
        val ui = imageCondition(detectionType = 99).toUiScreenCondition(context, shortThreshold = true, inError = false)

        assertTrue(ui.haveError)
        assertEquals(ui.iconRes, ui.detectionTypeIconRes)
        assertEquals(99, (ui.condition as ScreenCondition.Image).detectionType)
    }

    @Test
    fun recognizedImageModeKeepsItsIcon() {
        val ui = imageCondition(detectionType = EXACT).toUiScreenCondition(context, shortThreshold = true, inError = false)

        assertFalse(ui.haveError)
        assertEquals(io.github.vibhor1102.macrion.core.ui.R.drawable.ic_detect_exact, ui.detectionTypeIconRes)
    }

    private fun imageCondition(detectionType: Int) = ScreenCondition.Image(
        id = Identifier(databaseId = 2),
        eventId = Identifier(databaseId = 1),
        name = "Condition",
        threshold = 4,
        shouldBeDetected = true,
        priority = 0,
        path = "condition.png",
        area = mockk<Rect>(),
        detectionType = detectionType,
    )
}
