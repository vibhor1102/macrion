/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.smart.config.ui.copy.fix.eventchildren

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class CopyReviewArgumentsTest {
    private val draftId = Identifier(tempId = 1)
    private val draft = eventWithId(draftId)
    private val other = eventWithId(Identifier(databaseId = 2))

    @Test
    fun newParentIsAvailableAsAToggleTarget() {
        val args = FixEventChildrenCopyDialog.Arguments.forChildCopy(listOf(other), draft)

        assertSame(draft, args.parent)
        assertEquals(listOf(other, draft), args.resultingEventList)
    }

    @Test
    fun editedParentReplacesTheSavedEventInPlace() {
        val saved = eventWithId(draftId)
        val args = FixEventChildrenCopyDialog.Arguments.forChildCopy(listOf(saved, other), draft)

        assertSame(draft, args.parent)
        assertEquals(listOf(draft, other), args.resultingEventList)
    }

    @Test
    fun changingTheDraftUpdatesTheParentUsedForReferenceLookup() {
        val args = FixEventChildrenCopyDialog.Arguments.forChildCopy(listOf(draft, other), draft)
        val repaired = eventWithId(draftId)

        val updated = args.withParent(repaired)

        assertSame(repaired, updated.parent)
        assertEquals(listOf(repaired, other), updated.resultingEventList)
        assertEquals(listOf(draft, other), args.resultingEventList)
    }

    private fun eventWithId(eventId: Identifier): Event = mockk<Event> {
        every { id } returns eventId
    }
}
