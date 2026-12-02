/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.smart.config.ui.action.notification

import androidx.core.app.NotificationManagerCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NotificationImportancesTest {
    @Test
    fun supportedImportanceValuesSelectTheMatchingItem() {
        assertEquals(NotificationImportanceItem.Low, NotificationManagerCompat.IMPORTANCE_LOW.toImportanceItemOrNull())
        assertEquals(NotificationImportanceItem.Default, NotificationManagerCompat.IMPORTANCE_DEFAULT.toImportanceItemOrNull())
        assertEquals(NotificationImportanceItem.High, NotificationManagerCompat.IMPORTANCE_HIGH.toImportanceItemOrNull())
    }

    @Test
    fun existingUnsupportedValuesHaveNoValidSelection() {
        assertNull(NotificationManagerCompat.IMPORTANCE_MIN.toImportanceItemOrNull())
        assertNull(99.toImportanceItemOrNull())
    }
}
