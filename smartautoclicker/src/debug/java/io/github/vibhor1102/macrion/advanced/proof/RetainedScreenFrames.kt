/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.graphics.Bitmap

/** Session-owned copies. Caller serializes access with the screen capability mutex. */
internal class RetainedScreenFrames(
    private val maxPixels: Long = 16L * 1024 * 1024,
    private val maxFrames: Int = 8,
) : AutoCloseable {
    private val frames = mutableMapOf<String, Bitmap>()
    private var pixels = 0L
    private var closed = false

    fun retain(id: String, source: Bitmap): Bitmap {
        check(!closed) { "The screen session has ended." }
        validateId(id)
        require(id !in frames) { "This frame ID is already retained." }
        val size = source.width.toLong() * source.height
        check(frames.size < maxFrames && size <= maxPixels - pixels) {
            "Too many retained screen pixels. Close an earlier Frame before capturing another."
        }
        val copy = checkNotNull(source.copy(Bitmap.Config.ARGB_8888, false)) { "Could not retain the screen frame." }
        frames[id] = copy
        pixels += size
        return copy
    }

    fun get(id: String): Bitmap {
        check(!closed) { "The screen session has ended." }
        validateId(id)
        return requireNotNull(frames[id]) { "The Frame is closed or does not belong to this run." }
    }

    /** Idempotence also cleans up a capture whose reply was lost to cancellation. */
    fun release(id: String) {
        validateId(id)
        frames.remove(id)?.let { bitmap ->
            pixels -= bitmap.width.toLong() * bitmap.height
            bitmap.recycle()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        frames.values.forEach(Bitmap::recycle)
        frames.clear()
        pixels = 0
    }

    companion object {
        fun validateId(id: String) {
            require(id.length == 32 && id.all { it in '0'..'9' || it in 'a'..'f' }) { "Invalid screen Frame ID." }
        }
    }
}
