package io.github.vibhor1102.macrion.core.processing.data.processor.sustained

/**
 * Zero-allocation per-frame primitive scratch arena.
 *
 * Call [reset] once per frame boundary to rewind all cursors in O(1).
 * When a request exceeds pre-allocated capacity, it falls back cleanly and records
 * the overflow so sizing diagnostics are completely honest.
 */
class SustainedScratchArena(
    val intCapacity: Int = 4096,
    val longCapacity: Int = 1024,
    val floatCapacity: Int = 2048,
    val byteCapacity: Int = 128 * 1024,
) {
    private val ints = IntArray(intCapacity)
    private val longs = LongArray(longCapacity)
    private val floats = FloatArray(floatCapacity)
    private val bytes = ByteArray(byteCapacity)

    private var intCursor = 0
    private var longCursor = 0
    private var floatCursor = 0
    private var byteCursor = 0

    var highWaterInts = 0
        private set
    var highWaterLongs = 0
        private set
    var highWaterFloats = 0
        private set
    var highWaterBytes = 0
        private set
    var resets = 0L
        private set
    var overflowCount = 0L
        private set

    fun reset() {
        intCursor = 0
        longCursor = 0
        floatCursor = 0
        byteCursor = 0
        resets++
    }

    /** Reserve a slice `[offset, offset + count)` in the backing `IntArray`. */
    fun allocIntOffset(count: Int): Int {
        if (count <= 0) return 0
        if (intCursor + count <= intCapacity) {
            val start = intCursor
            intCursor += count
            if (intCursor > highWaterInts) highWaterInts = intCursor
            return start
        }
        overflowCount++
        return -1
    }

    fun intBuffer(): IntArray = ints

    fun allocLongOffset(count: Int): Int {
        if (count <= 0) return 0
        if (longCursor + count <= longCapacity) {
            val start = longCursor
            longCursor += count
            if (longCursor > highWaterLongs) highWaterLongs = longCursor
            return start
        }
        overflowCount++
        return -1
    }

    fun longBuffer(): LongArray = longs

    fun allocFloatOffset(count: Int): Int {
        if (count <= 0) return 0
        if (floatCursor + count <= floatCapacity) {
            val start = floatCursor
            floatCursor += count
            if (floatCursor > highWaterFloats) highWaterFloats = floatCursor
            return start
        }
        overflowCount++
        return -1
    }

    fun floatBuffer(): FloatArray = floats

    fun allocByteOffset(count: Int): Int {
        if (count <= 0) return 0
        if (byteCursor + count <= byteCapacity) {
            val start = byteCursor
            byteCursor += count
            if (byteCursor > highWaterBytes) highWaterBytes = byteCursor
            return start
        }
        overflowCount++
        return -1
    }

    fun byteBuffer(): ByteArray = bytes

    fun retainedBytes(): Long =
        ints.size.toLong() * 4L +
            longs.size.toLong() * 8L +
            floats.size.toLong() * 4L +
            bytes.size.toLong()
}

/**
 * Bounded LRU pool of reusable pixel/frame `ByteArray` buffers.
 *
 * Uses integer handles so frame queues and schedulers never allocate wrapper objects per acquire/release.
 * Supports exact-shape reuse, bounded capacity reuse (<= 2x required), and Android memory-pressure trimming.
 */
class ReusableFrameBufferPool(
    private val maxBytes: Long = 16L * 1024L * 1024L,
    private val maxSlots: Int = 12,
) {
    private val arrays = arrayOfNulls<ByteArray>(maxSlots)
    private val capacities = IntArray(maxSlots)
    private val widths = IntArray(maxSlots)
    private val heights = IntArray(maxSlots)
    private val bpps = IntArray(maxSlots)
    private val inUse = BooleanArray(maxSlots)
    private val lastUsedTick = LongArray(maxSlots)

    private var tick = 0L

    var acquires = 0L
        private set
    var exactHits = 0L
        private set
    var capacityHits = 0L
        private set
    var misses = 0L
        private set
    var evictions = 0L
        private set
    var trims = 0L
        private set
    var retainedBytes = 0L
        private set
    var peakRetainedBytes = 0L
        private set

    @Synchronized
    fun acquire(width: Int, height: Int, bytesPerPixel: Int = 4): Int {
        val requiredLong = width.toLong() * height.toLong() * bytesPerPixel.toLong()
        if (requiredLong <= 0L || requiredLong > Int.MAX_VALUE) return INVALID_HANDLE
        val required = requiredLong.toInt()

        acquires++
        tick++

        // 1. Exact shape match.
        for (i in 0 until maxSlots) {
            if (!inUse[i] && arrays[i] != null &&
                widths[i] == width && heights[i] == height && bpps[i] == bytesPerPixel
            ) {
                inUse[i] = true
                lastUsedTick[i] = tick
                exactHits++
                return i
            }
        }

        // 2. Smallest idle buffer with capacity in [required, 2 * required].
        var bestIdx = -1
        var bestCap = Int.MAX_VALUE
        val maxWasteCap = if (required > Int.MAX_VALUE / 2) Int.MAX_VALUE else required * 2
        for (i in 0 until maxSlots) {
            val cap = capacities[i]
            if (!inUse[i] && arrays[i] != null && cap >= required && cap <= maxWasteCap && cap < bestCap) {
                bestCap = cap
                bestIdx = i
            }
        }
        if (bestIdx >= 0) {
            inUse[bestIdx] = true
            widths[bestIdx] = width
            heights[bestIdx] = height
            bpps[bestIdx] = bytesPerPixel
            lastUsedTick[bestIdx] = tick
            capacityHits++
            return bestIdx
        }

        // 3. Allocate into a free slot, evicting LRU idle slots if needed.
        misses++
        ensureBudgetFor(requiredLong)
        var targetSlot = findFreeSlot()
        if (targetSlot < 0) {
            val victim = findLruIdleSlot()
            if (victim >= 0) {
                evict(victim)
                targetSlot = victim
            } else {
                return INVALID_HANDLE
            }
        }

        val buffer = ByteArray(required)
        arrays[targetSlot] = buffer
        capacities[targetSlot] = required
        widths[targetSlot] = width
        heights[targetSlot] = height
        bpps[targetSlot] = bytesPerPixel
        inUse[targetSlot] = true
        lastUsedTick[targetSlot] = tick
        retainedBytes += requiredLong
        if (retainedBytes > peakRetainedBytes) peakRetainedBytes = retainedBytes
        return targetSlot
    }

    @Synchronized
    fun bufferOrNull(handle: Int): ByteArray? =
        if (handle in 0 until maxSlots) arrays[handle] else null

    @Synchronized
    fun release(handle: Int) {
        if (handle !in 0 until maxSlots) return
        if (inUse[handle]) {
            inUse[handle] = false
            lastUsedTick[handle] = ++tick
        }
    }

    @Synchronized
    fun trimToBytes(targetBytes: Long): Long {
        trims++
        var freed = 0L
        while (retainedBytes > targetBytes) {
            val victim = findLruIdleSlot()
            if (victim < 0) break
            freed += capacities[victim].toLong()
            evict(victim)
        }
        return freed
    }

    @Synchronized
    fun clear() {
        for (i in 0 until maxSlots) {
            arrays[i] = null
            capacities[i] = 0
            widths[i] = 0
            heights[i] = 0
            bpps[i] = 0
            inUse[i] = false
            lastUsedTick[i] = 0L
        }
        retainedBytes = 0L
    }

    private fun findFreeSlot(): Int {
        for (i in 0 until maxSlots) {
            if (arrays[i] == null) return i
        }
        return -1
    }

    private fun findLruIdleSlot(): Int {
        var victim = -1
        var oldest = Long.MAX_VALUE
        for (i in 0 until maxSlots) {
            if (!inUse[i] && arrays[i] != null && lastUsedTick[i] < oldest) {
                oldest = lastUsedTick[i]
                victim = i
            }
        }
        return victim
    }

    private fun ensureBudgetFor(incomingBytes: Long) {
        while (retainedBytes + incomingBytes > maxBytes) {
            val victim = findLruIdleSlot()
            if (victim < 0) break
            evict(victim)
        }
    }

    private fun evict(slot: Int) {
        if (arrays[slot] != null) {
            retainedBytes -= capacities[slot].toLong()
            arrays[slot] = null
            capacities[slot] = 0
            widths[slot] = 0
            heights[slot] = 0
            bpps[slot] = 0
            inUse[slot] = false
            lastUsedTick[slot] = 0L
            evictions++
        }
    }

    companion object {
        const val INVALID_HANDLE = -1
    }
}
