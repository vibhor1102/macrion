/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
import android.accessibilityservice.AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
import io.github.vibhor1102.macrion.compat.requestFilterKeyEvents
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AccessibilityServiceCompatTest {

    @Test
    fun changingKeyFilteringPreservesOtherFlags() {
        val service = mock<AccessibilityService>()
        val info = AccessibilityServiceInfo().apply { flags = FLAG_REPORT_VIEW_IDS }
        whenever(service.serviceInfo).thenReturn(info)

        service.requestFilterKeyEvents(true)
        assertEquals(FLAG_REPORT_VIEW_IDS or FLAG_REQUEST_FILTER_KEY_EVENTS, info.flags)

        service.requestFilterKeyEvents(false)
        assertEquals(FLAG_REPORT_VIEW_IDS, info.flags)
    }

    @Test
    fun missingServiceInfoIsReplacedWithTheRequestedFlag() {
        val service = mock<AccessibilityService>()
        val info = argumentCaptor<AccessibilityServiceInfo>()

        service.requestFilterKeyEvents(true)

        verify(service).serviceInfo = info.capture()
        assertEquals(FLAG_REQUEST_FILTER_KEY_EVENTS, info.firstValue.flags)
    }
}
