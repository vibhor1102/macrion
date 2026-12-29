package io.github.vibhor1102.macrion.core.smart.debugging.utils

import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.live.DebugLiveEventOccurrence
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class DebugValuesFormatterTest {
    @Test fun confidenceIsCompactClampedAndStillLocalized() {
        val old = Locale.getDefault()
        try {
            Locale.setDefault(Locale.US)
            assertEquals("100 %", 1.0.formatDebugConfidenceRate())
            assertEquals("0 %", (-0.1).formatDebugConfidenceRate())
            assertEquals("95.5 %", 0.955.formatDebugConfidenceRate())
            assertEquals("12.35 %", 0.123456.formatDebugConfidenceRate())
            Locale.setDefault(Locale.GERMANY)
            assertEquals("95,5 %", 0.955.formatDebugConfidenceRate())
        } finally { Locale.setDefault(old) }
    }

    @Test fun formatConditionResultsDisplayTextHandlesEmptySingleConditionResults() {
        val condition = mockk<ScreenCondition> { every { name } returns "Only condition" }
        val event = mockk<ScreenEvent> { every { conditions } returns listOf(condition) }
        val occurrence = mockk<DebugLiveEventOccurrence> {
            every { this@mockk.event } returns event
            every { conditionsResults } returns emptyList()
        }
        assertEquals("0/1", occurrence.formatConditionResultsDisplayText())
    }
}
