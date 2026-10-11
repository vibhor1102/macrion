/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.desktop

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import java.net.Inet4Address

internal data class DesktopComputer(val name: String, val host: String, val port: Int, val fingerprint: String) {
    val id: String get() = "$name@$host:$port"
}

/** DNS-SD is shared with Bonjour in VS Code; only the connection screen browses computers. */
internal class DesktopComputerDiscovery(context: Context,
    private val onComputers: (List<DesktopComputer>) -> Unit, private val onError: (String) -> Unit) {
    private val manager = context.getSystemService(NsdManager::class.java)
    private val lock = Any()
    private var listener: NsdManager.DiscoveryListener? = null
    private var generation = 0
    private val found = mutableSetOf<String>()
    private val computers = mutableMapOf<String, DesktopComputer>()

    fun start() = synchronized(lock) {
        stop()
        val version = ++generation
        val current = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) = Unit
            override fun onStartDiscoveryFailed(type: String, error: Int) = synchronized(lock) {
                if (version == generation) onError("Cannot search for computers. Check the local network and try again.")
            }
            override fun onStopDiscoveryFailed(type: String, error: Int) = Unit
            override fun onServiceLost(info: NsdServiceInfo) = synchronized(lock) {
                if (version == generation) {
                    found.remove(info.serviceName); computers.remove(info.serviceName); publish()
                }
            }
            override fun onServiceFound(info: NsdServiceInfo) = synchronized(lock) {
                if (version != generation || found.size >= 64 || !found.add(info.serviceName)) return@synchronized
                @Suppress("DEPRECATION")
                val resolving = runCatching { manager.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(service: NsdServiceInfo, error: Int) = synchronized(lock) {
                        if (version == generation) found.remove(info.serviceName)
                    }
                    override fun onServiceResolved(service: NsdServiceInfo) {
                        synchronized(lock) {
                            if (version != generation || info.serviceName !in found) return@synchronized
                            computer(service)?.let { computers[info.serviceName] = it; publish() }
                        }
                    }
                }) }
                if (resolving.isFailure) found.remove(info.serviceName)
                Unit
            }
        }
        listener = current
        try { manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, current) }
        catch (_: RuntimeException) { onError("Cannot search for computers. Check the local network and try again.") }
    }

    fun stop() = synchronized(lock) {
        generation++
        listener?.let { runCatching { manager.stopServiceDiscovery(it) } }; listener = null
        found.clear(); computers.clear(); publish()
    }

    private fun publish() { onComputers(computers.values.sortedBy { it.name.lowercase() }) }

    companion object {
        const val SERVICE_TYPE = "_macrion-code._tcp."
        internal fun computer(info: NsdServiceInfo): DesktopComputer? {
            val attributes = info.attributes
            if (attributes["protocol"]?.toString(Charsets.UTF_8) != "1") return null
            val fingerprint = attributes["fingerprint"]?.toString(Charsets.UTF_8).orEmpty()
            if (!fingerprint.matches(Regex("[a-f0-9]{64}")) || info.port !in 1..65535) return null
            val address = if (Build.VERSION.SDK_INT >= 34) {
                info.hostAddresses.let { hosts -> hosts.firstOrNull { it is Inet4Address } ?: hosts.firstOrNull() }
            } else {
                @Suppress("DEPRECATION")
                info.host
            } ?: return null
            val host = address.hostAddress ?: return null
            if (info.serviceName.isBlank() || info.serviceName.length > 160 ||
                info.serviceName.any { it.isISOControl() }) return null
            return DesktopComputer(info.serviceName, host, info.port, fingerprint)
        }
    }
}
