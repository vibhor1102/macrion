/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.desktop

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.util.Date
import javax.security.auth.x500.X500Principal

internal object DesktopTlsIdentity {
    const val ALIAS = "macrion-desktop-tls"

    /** Keystore authorizations cannot be changed on an existing private key. */
    fun ensure(keys: KeyStore): Boolean {
        if (keys.containsAlias(ALIAS)) {
            val key = keys.getKey(ALIAS, null) as PrivateKey
            val info = KeyFactory.getInstance(key.algorithm, "AndroidKeyStore").getKeySpec(key, KeyInfo::class.java)
            if (supportsTls(info.digests, info.encryptionPaddings)) return false
            keys.deleteEntry(ALIAS)
        }
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore").apply {
            initialize(spec())
            generateKeyPair()
        }
        return true
    }

    fun supportsTls(digests: Array<String>, encryptionPaddings: Array<String>): Boolean =
        KeyProperties.DIGEST_NONE in digests && KeyProperties.ENCRYPTION_PADDING_NONE in encryptionPaddings &&
            KeyProperties.ENCRYPTION_PADDING_RSA_PKCS1 in encryptionPaddings

    fun spec(): KeyGenParameterSpec =
        KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(2048)
            // Conscrypt hashes the TLS transcript itself and performs the RSA private-key
            // operation through Cipher. Both prehashed PKCS#1 and raw PSS must be allowed.
            .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256,
                KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
            .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1, KeyProperties.SIGNATURE_PADDING_RSA_PSS)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE, KeyProperties.ENCRYPTION_PADDING_RSA_PKCS1)
            .setCertificateSubject(X500Principal("CN=Macrion desktop connection"))
            .setCertificateSerialNumber(BigInteger.ONE)
            .setCertificateNotBefore(Date(0))
            .setCertificateNotAfter(Date(4_102_444_800_000L))
            .build()
}
