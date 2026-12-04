/*
 * Copyright (C) 2026 Vibhor Goel
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package io.github.vibhor1102.macrion.core.smart.debugging.data.mapping

import io.github.vibhor1102.macrion.core.smart.debugging.debugReportMessage
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportEventOccurrence
import io.github.vibhor1102.macrion.core.smart.debugging.triggerEventMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EventOccurrenceTimingMappingTests {

    @Test
    fun `nanosecond boundaries survive protobuf mapping exactly`() {
        val expected = occurrence(
            detectedAtNs = 833_123_456L,
            actionsCompletedAtNs = 900_987_654L,
        )

        assertEquals(expected, expected.toProtobuf().toDomain())
    }

    @Test
    fun `interruption survives protobuf mapping even before the first action`() {
        val interrupted = occurrence(100L, 200L).copy(completedActionCountBeforeInterruption = 0)

        assertEquals(interrupted, interrupted.toProtobuf().toDomain())
    }

    @Test
    fun `failed action indices survive protobuf mapping`() {
        val expected = occurrence(100L, 200L).copy(failedActionIndices = listOf(1, 3))

        assertEquals(expected, expected.toProtobuf().toDomain())
    }

    @Test
    fun `legacy protobuf keeps modern timing absent`() {
        val legacy = debugReportMessage {
            relativeTimestampMs = 900L
            triggerEventMessage = triggerEventMessage { eventId = 42L }
        }.toDomain()!!

        assertEquals(900L, legacy.relativeTimestampMs)
        assertNull(legacy.detectedAtNs)
        assertNull(legacy.actionsCompletedAtNs)
        assertNull(legacy.completedActionCountBeforeInterruption)
    }

    private fun occurrence(
        detectedAtNs: Long,
        actionsCompletedAtNs: Long,
    ) = DebugReportEventOccurrence.TriggerEvent(
        eventId = 42L,
        relativeTimestampMs = detectedAtNs / 1_000_000L,
        detectedAtNs = detectedAtNs,
        actionsCompletedAtNs = actionsCompletedAtNs,
        conditionsResults = emptyList(),
        counterChanges = emptyList(),
        eventStateChanges = emptyList(),
    )
}
