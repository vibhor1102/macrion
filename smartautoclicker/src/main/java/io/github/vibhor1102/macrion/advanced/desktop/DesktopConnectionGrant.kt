/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.desktop

import android.os.SystemClock
import java.security.MessageDigest
import java.security.SecureRandom

/** Only an explicit phone selection creates an invitation; a claim consumes it once. */
internal class DesktopConnectionGrant(private val now: () -> Long = SystemClock::elapsedRealtime) {
    private var code = ""
    private var expiry = 0L

    @Synchronized fun issue(): String {
        code = ByteArray(32).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
        expiry = now() + 90_000
        return code
    }

    @Synchronized fun consume(supplied: String): Boolean {
        if (code.isEmpty() || now() >= expiry || !equal(code, supplied)) return false
        code = ""; expiry = 0
        return true
    }

    @Synchronized fun revoke(expected: String) {
        if (equal(code, expected)) { code = ""; expiry = 0 }
    }

    private fun equal(left: String, right: String) = MessageDigest.isEqual(left.toByteArray(), right.toByteArray())
}
