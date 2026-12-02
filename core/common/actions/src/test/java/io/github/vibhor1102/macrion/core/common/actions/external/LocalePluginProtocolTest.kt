/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.actions.external

import android.content.Intent
import android.os.BadParcelableException
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class LocalePluginProtocolTest {
    @Test
    fun conditionConfigurationKeepsTheHostEnvelope() {
        val result = LocalePluginProtocol.createConditionResult("configuration", "Summary", arrayOf("%scenario"))

        val settings = result.getBundleExtra("com.twofortyfouram.locale.intent.extra.BUNDLE")
        assertEquals("configuration", settings?.getString("com.twofortyfouram.locale.intent.extra.STRING_JSON"))
        assertEquals("configuration", LocalePluginProtocol.readConfigurationJson(result))
        assertEquals("Summary", result.getStringExtra("com.twofortyfouram.locale.intent.extra.BLURB"))
        assertArrayEquals(
            arrayOf("%scenario"),
            result.getStringArrayExtra("net.dinglisch.android.tasker.RELEVANT_VARIABLES"),
        )
    }

    @Test
    fun externalActionRequestKeepsItsActivityAndPayload() {
        val request = ExternalActionEventContract.createRequestQueryIntent("  Kitchen timer  ")

        assertEquals("com.twofortyfouram.locale.intent.action.REQUEST_QUERY", request.action)
        assertEquals(
            ExternalActionEventContract.EVENT_CONFIGURATION_ACTIVITY_CLASS_NAME,
            request.getStringExtra("com.twofortyfouram.locale.intent.extra.ACTIVITY"),
        )
        assertEquals("Kitchen timer", ExternalActionEventContract.readFiredExternalActionName(request))
    }

    @Test
    fun anUnreadableBundleIsTreatedAsMissingConfiguration() {
        val intent = mockk<Intent> {
            every { getBundleExtra(any()) } throws BadParcelableException("Unreadable settings")
        }

        assertNull(LocalePluginProtocol.readConfigurationJson(intent))
        assertNull(ExternalActionEventContract.readFiredExternalActionName(intent))
    }
}
