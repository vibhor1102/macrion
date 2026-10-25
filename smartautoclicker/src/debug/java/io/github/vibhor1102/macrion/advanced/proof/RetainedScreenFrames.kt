/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.graphics.Bitmap

/** Session-owned snapshots. Caller serializes access with the screen capability mutex. */
internal class RetainedScreenFrames(
    private val maxPixels: Long = 16L * 1024 * 1024,
    private val maxFrames: Int = 8,
) : AutoCloseable {
    private val frames = mutableMapOf<String, Bitmap>()
    private var pixels = 0L
    private var closed = false

    /** Check before acquiring/copying pixels; admission rechecks the actual dimensions. */
    fun checkCapacity(id: String, width: Int, height: Int) {
        check(!closed) { "The screen session has ended." }
        validateId(id)
        require(id !in frames) { "This frame ID is already retained." }
        require(width > 0 && height > 0) { "A retained frame needs nonempty dimensions." }
        val size = width.toLong() * height
        check(frames.size < maxFrames && size <= maxPixels - pixels) {
            "Too many retained screen pixels. Close an earlier Frame before capturing another."
        }
    }

    /** Ownership transfers only on success. The caller cleans up if admission fails. */
    fun adopt(id: String, owned: Bitmap) {
        require(!owned.isRecycled) { "Cannot retain recycled screen pixels." }
        checkCapacity(id, owned.width, owned.height)
        frames[id] = owned
        pixels += owned.width.toLong() * owned.height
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
