/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.backup.data.ext

import kotlinx.coroutines.ensureActive
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import kotlin.coroutines.CoroutineContext

/** Stop copying or decompressing at the next read after a backup operation is cancelled. */
internal fun InputStream.checkingCancellation(context: CoroutineContext): InputStream =
    object : FilterInputStream(this) {
        override fun read(): Int {
            context.ensureActive()
            return super.read()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            context.ensureActive()
            return super.read(buffer, offset, length)
        }
    }

/** Stop an archive entry at the next write after its export is cancelled. */
internal fun OutputStream.checkingCancellation(context: CoroutineContext): OutputStream =
    object : FilterOutputStream(this) {
        override fun write(value: Int) {
            context.ensureActive()
            out.write(value)
        }

        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            context.ensureActive()
            out.write(buffer, offset, length)
        }
    }
