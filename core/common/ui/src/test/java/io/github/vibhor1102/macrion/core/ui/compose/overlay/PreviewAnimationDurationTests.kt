/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.ui.compose.overlay

import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.ClickDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.SplitDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.SwipeDescription
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PreviewAnimationDurationTests {
    @Test fun longPausesRemainPositiveInsteadOfWrapping() {
        assertEquals(Int.MAX_VALUE, 2_160_000_000L.toPreviewAnimationDuration(500))
        assertEquals(Int.MAX_VALUE, Long.MAX_VALUE.toPreviewAnimationDuration(500))
    }

    @Test fun ordinaryDurationsKeepTheirTimingAndMinimum() {
        assertEquals(500, 0L.toPreviewAnimationDuration(500))
        assertEquals(500, (-1L).toPreviewAnimationDuration(500))
        assertEquals(250, 1L.toPreviewAnimationDuration(250))
        assertEquals(60_000, 60_000L.toPreviewAnimationDuration(500))
    }

    @Test fun invalidStrokesCannotExtendTheCombinedPreview() {
        val valid = SwipeDescription(swipeDurationMs = 100, startOffsetMs = 200)
        val invalid = ClickDescription(pressDurationMs = 2, startOffsetMs = Long.MAX_VALUE)
        val outsideGesture = ClickDescription(pressDurationMs = 1, startOffsetMs = 59_999)

        assertEquals(300L, SplitDescription(listOf(valid, invalid, outsideGesture)).animationEndMs())
        assertEquals(0L, SplitDescription(listOf(invalid, outsideGesture)).animationEndMs())
        assertEquals(0.5f, childProgress(250f, 200L, 100L))
        assertNull(childProgress(300f, 200L, 100L))
        assertNull(childProgress(59_999f, 59_999L, 1L))
    }
}
