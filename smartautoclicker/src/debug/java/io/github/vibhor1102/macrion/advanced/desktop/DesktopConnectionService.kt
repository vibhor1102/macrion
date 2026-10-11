/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.desktop

import android.app.Service
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.net.ConnectivityManager
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import androidx.core.app.ServiceCompat
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.core.base.notifications.NotificationIds
import io.github.vibhor1102.macrion.advanced.library.AdvancedMacroCatalogRepository
import io.github.vibhor1102.macrion.advanced.storage.*
import io.github.vibhor1102.macrion.feature.notifications.createDeviceConnectionNotification
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Semaphore
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Date
import java.util.Collections
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.HttpsURLConnection
import javax.security.auth.x500.X500Principal
import org.json.JSONArray
import org.json.JSONObject

internal data class DesktopConnectionState(val active: Boolean = false, val starting: Boolean = false,
    val addresses: List<String> = emptyList(), val port: Int = 0, val fingerprint: String = "",
    val computers: List<DesktopComputer> = emptyList(), val connecting: String? = null,
    val computerName: String? = null, val paired: Boolean = false, val error: String? = null)
internal object DesktopConnection {
    val state = MutableStateFlow(DesktopConnectionState())
}

/** User-started LAN editing session. No capture permission or active macro is required. */
internal class DesktopConnectionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleLock = Any()
    private var server: SSLServerSocket? = null
    private val clients = Collections.synchronizedSet(mutableSetOf<Socket>())
    private val pairingLock = Any()
    private val grant = DesktopConnectionGrant()
    private var token = ""
    private var selectedComputer: DesktopComputer? = null
    private var computerDiscovery: DesktopComputerDiscovery? = null
    private var invitation: HttpsURLConnection? = null
    private var discovery: NsdManager.RegistrationListener? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val preferences by lazy { getSharedPreferences("desktop-connection", MODE_PRIVATE) }
    private val store by lazy { AdvancedMacroStore(File(filesDir, AdvancedMacroCatalogRepository.ROOT_DIRECTORY)) }

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == DISCONNECT) { stopSelf(); return START_NOT_STICKY }
        if (intent?.action == STOP_SEARCH) {
            computerDiscovery?.stop()
            if (server == null && !DesktopConnection.state.value.starting) stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == CONNECT) {
            DesktopConnection.state.value.computers.firstOrNull { it.id == intent.getStringExtra(COMPUTER_ID) }?.let(::connectComputer)
            return START_NOT_STICKY
        }
        if (intent?.action == SEARCH && DesktopConnection.state.value.active) {
            DesktopConnection.state.update { it.copy(error = null) }; computerDiscovery?.start(); return START_NOT_STICKY
        }
        if (DesktopConnection.state.value.active || DesktopConnection.state.value.starting) return START_NOT_STICKY
        val disconnect = PendingIntent.getService(this, 0, Intent(this, javaClass).setAction(DISCONNECT), PendingIntent.FLAG_IMMUTABLE)
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let { PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE) }
        ServiceCompat.startForeground(this, NotificationIds.DESKTOP_CONNECTION_NOTIFICATION_ID,
            createDeviceConnectionNotification(this, getString(R.string.advanced_desktop_notification),
                getString(R.string.advanced_desktop_disconnect), disconnect, open),
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0)
        DesktopConnection.state.value = DesktopConnectionState(starting = true)
        scope.launch {
            var ownedSocket: SSLServerSocket? = null
            try {
                val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                if (!keys.containsAlias(KEY_ALIAS)) {
                    KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore").apply {
                        initialize(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_DECRYPT)
                            .setKeySize(2048).setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                            .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1, KeyProperties.SIGNATURE_PADDING_RSA_PSS)
                            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_PKCS1)
                            .setCertificateSubject(X500Principal("CN=Macrion desktop connection"))
                            .setCertificateSerialNumber(BigInteger.ONE)
                            .setCertificateNotBefore(Date(0))
                            .setCertificateNotAfter(Date(4_102_444_800_000L)).build())
                        generateKeyPair()
                    }
                }
                val fingerprint = MessageDigest.getInstance("SHA-256").digest(keys.getCertificate(KEY_ALIAS).encoded).joinToString("") { "%02x".format(it) }
                val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, null) }
                val tls = SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, SecureRandom()) }
                val socket = tls.serverSocketFactory.createServerSocket(0, 4) as SSLServerSocket
                ownedSocket = socket
                synchronized(lifecycleLock) {
                    scope.ensureActive()
                    server = socket
                    socket.enabledProtocols = socket.supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
                    synchronized(pairingLock) {
                        token = preferences.getString("token", "").orEmpty()
                    }
                    DesktopConnection.state.value = DesktopConnectionState(active = true, addresses = addresses(), port = socket.localPort,
                        fingerprint = fingerprint, computerName = preferences.getString("computerName", null))
                    computerDiscovery = DesktopComputerDiscovery(this@DesktopConnectionService,
                        onComputers = { list -> if (scope.isActive) DesktopConnection.state.update { it.copy(computers = list) } },
                        onError = { message -> if (scope.isActive) DesktopConnection.state.update { it.copy(error = message) } })
                    computerDiscovery?.start()
                    registerDiscovery(socket.localPort, fingerprint)
                    val callback = object : ConnectivityManager.NetworkCallback() {
                        override fun onAvailable(network: Network) { DesktopConnection.state.update { it.copy(addresses = addresses()) } }
                        override fun onLost(network: Network) { DesktopConnection.state.update { it.copy(addresses = addresses()) } }
                    }
                    networkCallback = callback
                    getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(callback)
                }
                // Bound peak memory: image-bearing JSON documents are processed one at a time.
                val permits = Semaphore(1)
                while (isActive) {
                    permits.acquire()
                    val client = try { socket.accept() } catch (failure: Exception) { permits.release(); throw failure }
                    clients.add(client)
                    launch {
                        try { client.use { serve(it) } }
                        catch (failure: IOException) { /* Disconnects and sleeping clients are expected. */ }
                        finally { clients.remove(client); permits.release() }
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (scope.isActive) DesktopConnection.state.value = DesktopConnectionState(error = failure.message ?: "Cannot start desktop connection")
                stopSelf()
            } finally { runCatching { ownedSocket?.close() } }
        }
        return START_NOT_STICKY
    }

    private fun serve(client: Socket) {
        client.soTimeout = 15_000
        val input = BufferedInputStream(client.getInputStream())
        try {
            var headerBytes = 0
            fun line(): String {
                val bytes = ArrayList<Byte>()
                while (true) {
                    val byte = input.read()
                    require(byte >= 0 && ++headerBytes <= 8192) { "Invalid request headers" }
                    if (byte == 10) break
                    bytes.add(byte.toByte())
                }
                require(bytes.lastOrNull() == 13.toByte()) { "Invalid header line" }
                return bytes.dropLast(1).toByteArray().toString(Charsets.US_ASCII)
            }
            val request = line().split(' ')
            require(request.size == 3 && request[2] == "HTTP/1.1") { "Invalid request" }
            val headers = mutableMapOf<String, String>()
            while (true) {
                val header = line(); if (header.isEmpty()) break
                val key = header.substringBefore(':').lowercase()
                require(':' in header && key !in headers) { "Invalid request header" }
                headers[key] = header.substringAfter(':').trim()
            }
            require("transfer-encoding" !in headers) { "Chunked requests are unsupported" }
            val length = headers["content-length"]?.let { value ->
                require(value.matches(Regex("[0-9]+"))) { "Invalid content length" }
                requireNotNull(value.toIntOrNull()) { "Invalid content length" }
            } ?: 0
            val pairing = request[0] == "POST" && request[1] == "/v1/pair"
            if (pairing) require(length <= 1024) { "Pairing request is too large" }
            else {
                val authorized = synchronized(pairingLock) { token.isNotEmpty() && equal(headers["authorization"].orEmpty(), "Bearer $token") }
                if (!authorized) { respond(client, 401, JSONObject().put("error", "Pair this computer with the phone")); return }
            }
            require(length in 0..AdvancedDesktopDocument.MAX_WIRE_BYTES) { "Request is too large" }
            val bytes = ByteArray(length)
            var count = 0
            while (count < length) {
                val read = input.read(bytes, count, length - count)
                require(read > 0) { "Incomplete request" }; count += read
            }
            fun body(): JSONObject {
                val text = Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(bytes)).toString()
                requireJsonDepth(text)
                return JSONObject(text)
            }
            if (pairing) {
                val supplied = body().optString("code")
                val credential = synchronized(pairingLock) {
                    if (!grant.consume(supplied)) {
                        null
                    } else {
                        token = ByteArray(32).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
                        preferences.edit().putString("token", token).putString("computerName", selectedComputer?.name).apply()
                        token
                    }
                }
                if (credential == null) respond(client, 403, JSONObject().put("error", "Connection request expired. Select this computer on the phone again."))
                else {
                    DesktopConnection.state.update { it.copy(paired = true, computerName = selectedComputer?.name) }
                    respond(client, 200, JSONObject().put("protocol", 1).put("token", credential))
                }
                return
            }
            val authorized = synchronized(pairingLock) { token.isNotEmpty() && equal(headers["authorization"].orEmpty(), "Bearer $token") }
            if (!authorized) { respond(client, 401, JSONObject().put("error", "Pair this computer with the phone")); return }
            DesktopConnection.state.update { it.copy(paired = true) }
            when {
                request[0] == "GET" && request[1] == "/v1/status" -> respond(client, 200, JSONObject().put("protocol", 1))
                request[0] == "GET" && request[1] == "/v1/macros" -> respond(client, 200,
                    JSONObject().put("protocol", 1).put("macros", JSONArray().also { list ->
                        store.list().forEach { list.put(JSONObject().put("id", it.id).put("name", it.name).put("revision", it.revision)) }
                    }))
                request[1].matches(Regex("/v1/macros/[a-f0-9-]{36}")) -> {
                    val id = request[1].substringAfterLast('/')
                    if (request[0] == "GET") respond(client, 200, AdvancedDesktopDocument.encode(store.load(id)))
                    else if (request[0] == "PUT") {
                        val payload = body()
                        require(payload.getString("id") == id) { "Macro identity mismatch" }
                        val revision = payload.get("revision")
                        require(revision is Number && revision.toLong() > 0 && revision.toDouble() == revision.toLong().toDouble()) { "Invalid revision" }
                        val saved = store.saveFromComputer(id, AdvancedDesktopDocument.decode(payload), revision.toLong())
                        respond(client, 200, JSONObject().put("protocol", 1).put("revision", saved.revision))
                    } else respond(client, 405, JSONObject().put("error", "Unsupported operation"))
                }
                else -> respond(client, 404, JSONObject().put("error", "Unknown desktop operation"))
            }
        } catch (conflict: AdvancedMacroRevisionConflictException) { respond(client, 409, JSONObject().put("error", "The phone has a newer revision. Your local files were kept; download into another folder to compare.")) }
        catch (failure: AdvancedMacroEditorOpenException) { respond(client, 409, JSONObject().put("error", failure.message)) }
        catch (failure: java.nio.charset.CharacterCodingException) { respond(client, 400, JSONObject().put("error", "Invalid UTF-8 document")) }
        catch (failure: IllegalStateException) { respond(client, 409, JSONObject().put("error", failure.message)) }
        catch (failure: IllegalArgumentException) { respond(client, 400, JSONObject().put("error", failure.message)) }
        catch (failure: org.json.JSONException) { respond(client, 400, JSONObject().put("error", "Invalid macro document")) }
        catch (failure: AdvancedMacroStorageException) { respond(client, 400, JSONObject().put("error", failure.message)) }
    }

    private fun respond(client: Socket, status: Int, body: JSONObject) {
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 $status Result\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\nCache-Control: no-store\r\n\r\n"
        client.getOutputStream().apply { write(header.toByteArray(Charsets.US_ASCII)); write(bytes); flush() }
    }

    private fun registerDiscovery(port: Int, fingerprint: String) {
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(info: NsdServiceInfo, error: Int) = Unit
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, error: Int) = Unit
        }
        discovery = listener
        getSystemService(NsdManager::class.java).registerService(NsdServiceInfo().apply {
            serviceName = "Macrion"; serviceType = "_macrion._tcp."; setPort(port)
            setAttribute("fingerprint", fingerprint)
        }, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    private fun connectComputer(computer: DesktopComputer) {
        val state = DesktopConnection.state.value
        if (!state.active || state.connecting != null) return
        val invitationCode = grant.issue()
        synchronized(pairingLock) {
            selectedComputer = computer
        }
        DesktopConnection.state.update { it.copy(connecting = computer.id, error = null) }
        scope.launch {
            var connection: HttpsURLConnection? = null
            try {
                val opened = desktopInvitationConnection(computer)
                connection = opened
                synchronized(lifecycleLock) { scope.ensureActive(); invitation = opened }
                sendDesktopInvitation(opened, JSONObject().put("protocol", 1).put("code", invitationCode)
                    .put("phone", JSONObject().put("name", Build.MODEL.take(80)).put("port", state.port).put("fingerprint", state.fingerprint)))
                if (scope.isActive) DesktopConnection.state.update { it.copy(computerName = computer.name, error = null) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (scope.isActive) DesktopConnection.state.update { it.copy(error = failure.message ?: "Cannot connect. Check VS Code and try again.") }
            } finally {
                grant.revoke(invitationCode)
                connection?.disconnect()
                synchronized(lifecycleLock) { if (invitation === connection) invitation = null }
                if (scope.isActive) DesktopConnection.state.update { it.copy(connecting = null) }
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        synchronized(lifecycleLock) {
            invitation?.disconnect(); invitation = null
            runCatching { server?.close() }
            synchronized(clients) { clients.forEach { runCatching { it.close() } }; clients.clear() }
            discovery?.let { runCatching { getSystemService(NsdManager::class.java).unregisterService(it) } }
            computerDiscovery?.stop()
            networkCallback?.let { runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } }
            DesktopConnection.state.update { DesktopConnectionState(error = it.error) }
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        const val DISCONNECT = "io.github.vibhor1102.macrion.desktop.DISCONNECT"
        const val SEARCH = "io.github.vibhor1102.macrion.desktop.SEARCH"
        const val STOP_SEARCH = "io.github.vibhor1102.macrion.desktop.STOP_SEARCH"
        const val CONNECT = "io.github.vibhor1102.macrion.desktop.CONNECT"
        const val COMPUTER_ID = "computerId"
        private const val KEY_ALIAS = "macrion-desktop-tls"
        private fun equal(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
        private fun addresses(): List<String> = runCatching {
            NetworkInterface.getNetworkInterfaces().toList().filter { !it.isLoopback && it.isUp }
                .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>()
                .filter { it.isSiteLocalAddress }.mapNotNull { it.hostAddress }.distinct()
        }.getOrDefault(emptyList())
        /** Reject deep untrusted JSON before Android's recursive parser sees it. Strings are opaque. */
        private fun requireJsonDepth(text: String) {
            var depth = 0; var string = false; var escape = false
            for (c in text) {
                if (string) { if (escape) escape = false else if (c == '\\') escape = true else if (c == '"') string = false }
                else if (c == '"') string = true
                else if (c == '[' || c == '{') { depth++; require(depth <= 32) { "Macro document is nested too deeply" } }
                else if (c == ']' || c == '}') depth--
            }
        }
    }
}
