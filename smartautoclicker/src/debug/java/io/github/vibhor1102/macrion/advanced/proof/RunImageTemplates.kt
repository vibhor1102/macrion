/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.graphics.Bitmap
import android.graphics.Rect
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageGeometry
import io.github.vibhor1102.macrion.advanced.storage.AdvancedScreenRect
import io.github.vibhor1102.macrion.advanced.storage.validateAdvancedImageGeometry

/** Run-local overrides, serialized by the host screen mutex, never written into authored assets. */
internal class RunImageTemplates(
    private val maxImages: Int = 64,
    private val maxPixels: Long = 8L * 1024 * 1024,
    private val maxImagePixels: Long = 4L * 1024 * 1024,
) : AutoCloseable {
    data class Image(val bitmap: Bitmap, val geometry: AdvancedImageGeometry)
    data class Catalog(val generation: Long, val names: List<String>)
    private val images = mutableMapOf<String, Image>()
    private var pixels = 0L
    private var closed = false
    private var generation = 0L

    fun catalog(): Catalog {
        check(!closed) { "The image capture session has ended." }
        return Catalog(generation, images.keys.toList())
    }

    fun get(name: String): Image? {
        check(!closed) { "The image capture session has ended." }
        return images[name]
    }

    /** Check the replacement budget before acquiring a screenshot or allocating a crop. */
    fun checkCapacity(name: String, width: Int, height: Int) {
        check(!closed) { "The image capture session has ended." }
        validateName(name)
        val size = width.toLong() * height
        require(width > 0 && height > 0 && size <= maxImagePixels) { "The captured image exceeds its pixel budget." }
        val previous = images[name]?.bitmap?.let { it.width.toLong() * it.height } ?: 0L
        check((name in images || images.size < maxImages) && size <= maxPixels - pixels + previous) {
            "Too many run-local image pixels. Clear or reuse a name, or capture a smaller region."
        }
    }

    /** Transfer independent pixels only on success; failures retain the previous named capture. */
    fun adopt(name: String, owned: Bitmap, frameWidth: Int, frameHeight: Int, region: Rect) {
        require(!owned.isRecycled) { "Cannot retain recycled image pixels." }
        val geometry = AdvancedImageGeometry(frameWidth, frameHeight,
            AdvancedScreenRect(region.left, region.top, region.right, region.bottom))
        validateAdvancedImageGeometry(geometry)
        require(owned.width == region.width() && owned.height == region.height()) { "The captured image and crop disagree." }
        checkCapacity(name, owned.width, owned.height)
        val previous = images[name]
        require(previous?.bitmap !== owned) { "A replacement capture must own new pixels." }
        check(generation < Long.MAX_VALUE) { "The image capture revision limit was reached." }
        images[name] = Image(owned, geometry)
        generation++
        pixels += owned.width.toLong() * owned.height - (previous?.bitmap?.let { it.width.toLong() * it.height } ?: 0L)
        previous?.bitmap?.recycle()
    }

    /** Caller holds the same screen mutex as searches; saved assets have separate ownership. */
    fun clear(name: String): Boolean {
        check(!closed) { "The image capture session has ended." }
        validateName(name)
        val previous = images[name] ?: return false
        check(generation < Long.MAX_VALUE) { "The image capture revision limit was reached." }
        images.remove(name)
        generation++
        pixels -= previous.bitmap.width.toLong() * previous.bitmap.height
        previous.bitmap.recycle()
        return true
    }

    override fun close() {
        if (closed) return
        closed = true
        images.values.forEach { it.bitmap.recycle() }
        images.clear()
        pixels = 0
    }

    companion object {
        fun validateName(name: String) {
            require(name.isNotBlank() && name.codePointCount(0, name.length) <= 160 && '\u0000' !in name) {
                "A captured image needs a nonblank name of at most 160 characters without NUL."
            }
        }
    }
}
