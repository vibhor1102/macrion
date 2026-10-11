/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.desktop

import android.app.Application
import android.security.keystore.KeyProperties
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DesktopTlsIdentityTest {
    @Test fun `old SHA-only key must be replaced even though it can sign ordinary data`() {
        assertFalse(DesktopTlsIdentity.supportsTls(arrayOf(KeyProperties.DIGEST_SHA256,
            KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512),
            arrayOf(KeyProperties.ENCRYPTION_PADDING_RSA_PKCS1)))
    }

    @Test fun `prehashed authorization alone does not permit raw TLS PSS operations`() {
        assertFalse(DesktopTlsIdentity.supportsTls(arrayOf(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256),
            arrayOf(KeyProperties.ENCRYPTION_PADDING_RSA_PKCS1)))
    }

    @Test fun `replacement key permits both Conscrypt RSA paths and survives the next startup`() {
        val spec = DesktopTlsIdentity.spec()
        assertTrue(DesktopTlsIdentity.supportsTls(spec.digests, spec.encryptionPaddings))
        assertEquals(KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_DECRYPT, spec.purposes)
        assertEquals(2048, spec.keySize)
        assertTrue(KeyProperties.DIGEST_SHA256 in spec.digests)
        assertTrue(KeyProperties.SIGNATURE_PADDING_RSA_PSS in spec.signaturePaddings)
    }
}
