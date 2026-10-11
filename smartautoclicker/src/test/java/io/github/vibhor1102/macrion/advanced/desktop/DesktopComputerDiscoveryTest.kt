/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.desktop

import android.app.Application
import android.net.nsd.NsdServiceInfo
import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DesktopComputerDiscoveryTest {
    private fun service(): NsdServiceInfo = NsdServiceInfo().apply {
        serviceName = "VS Code · Laptop · Macro"
        serviceType = DesktopComputerDiscovery.SERVICE_TYPE
        @Suppress("DEPRECATION")
        host = InetAddress.getByName("192.168.1.2")
        port = 54321
        setAttribute("protocol", "1"); setAttribute("fingerprint", "a".repeat(64))
    }
    @Test fun `resolved computer retains its advertised name and pinned endpoint`() {
        val result = DesktopComputerDiscovery.computer(service())!!
        assertEquals("VS Code · Laptop · Macro", result.name)
        assertEquals("192.168.1.2", result.host)
        assertEquals(54321, result.port)
        assertEquals("a".repeat(64), result.fingerprint)
    }
    @Test fun `unresolved invalid and incompatible announcements are not selectable`() {
        assertNull(DesktopComputerDiscovery.computer(service().apply { setAttribute("protocol", "2") }))
        assertNull(DesktopComputerDiscovery.computer(service().apply { setAttribute("fingerprint", "not-a-certificate") }))
        assertNull(DesktopComputerDiscovery.computer(service().apply { serviceName = "Spoof\nname" }))
        assertNull(DesktopComputerDiscovery.computer(NsdServiceInfo().apply {
            serviceName = "Unresolved"; port = 54321
            setAttribute("protocol", "1"); setAttribute("fingerprint", "a".repeat(64))
        }))
    }
    @Test fun `dual stack advertisement prefers IPv4 regardless of record order`() {
        val info = service().apply {
            hostAddresses = listOf(InetAddress.getByName("fd00::2"), InetAddress.getByName("192.168.1.2"))
        }
        assertEquals("192.168.1.2", DesktopComputerDiscovery.computer(info)!!.host)
    }
}
