/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.desktop

import java.net.URL
import java.security.MessageDigest
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import org.json.JSONObject

/** Pin before sending the one-use invitation. Discovery is presence, not authorization. */
internal fun desktopInvitationConnection(computer: DesktopComputer): HttpsURLConnection {
    val trust = object : X509TrustManager {
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = error("Not a server")
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            val pin = MessageDigest.getInstance("SHA-256").digest(chain.first().encoded).joinToString("") { "%02x".format(it) }
            require(pin == computer.fingerprint) { "Computer identity changed. Search again before connecting." }
        }
    }
    val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
    val host = if (':' in computer.host) "[${computer.host.replace("%", "%25")}]" else computer.host
    return (URL("https://$host:${computer.port}/v1/connect").openConnection() as HttpsURLConnection).apply {
        sslSocketFactory = tls.socketFactory
        // LAN certificates identify their instance by the pin, not by a DNS hostname.
        hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }
        instanceFollowRedirects = false
        connectTimeout = 6000; readTimeout = 75000
        requestMethod = "POST"; doOutput = true
        setRequestProperty("Content-Type", "application/json")
    }
}

internal fun sendDesktopInvitation(connection: HttpsURLConnection, body: JSONObject) {
    val bytes = body.toString().toByteArray(Charsets.UTF_8)
    connection.setFixedLengthStreamingMode(bytes.size)
    connection.outputStream.use { it.write(bytes) }
    val status = connection.responseCode
    val response = (if (status == 200) connection.inputStream else connection.errorStream)?.use {
        val bytesRead = it.readBytesBounded(8192)
        JSONObject(bytesRead.toString(Charsets.UTF_8))
    } ?: error("Computer did not answer. Check VS Code and try again.")
    require(status == 200 && response.optInt("protocol") == 1 && response.optBoolean("accepted")) {
        response.optString("error", "Connection was not accepted.")
    }
}

private fun java.io.InputStream.readBytesBounded(maximum: Int): ByteArray {
    val output = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(1024)
    while (true) {
        val count = read(buffer); if (count == -1) return output.toByteArray()
        require(output.size() + count <= maximum) { "Computer response is too large" }
        output.write(buffer, 0, count)
    }
}
