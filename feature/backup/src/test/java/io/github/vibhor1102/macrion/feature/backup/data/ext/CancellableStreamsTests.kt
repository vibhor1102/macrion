/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.backup.data.ext

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.OutputStream

class CancellableStreamsTests {
    @Test
    fun aCancelledExportStopsBeforeWritingTheNextPayloadChunk() {
        val job = Job()
        val destination = ByteArrayOutputStream()
        val underlying = object : OutputStream() {
            override fun write(value: Int) {
                destination.write(value)
                job.cancel()
            }

            override fun write(buffer: ByteArray, offset: Int, length: Int) {
                destination.write(buffer, offset, length)
                job.cancel()
            }
        }
        val entry = underlying.checkingCancellation(job)

        // A chunk that is already writing is allowed to finish.
        entry.write(byteArrayOf(1, 2, 3))
        assertThrows(CancellationException::class.java) { entry.write(byteArrayOf(4, 5)) }
        assertThrows(CancellationException::class.java) { entry.write(6) }

        assertArrayEquals(byteArrayOf(1, 2, 3), destination.toByteArray())
    }
}
