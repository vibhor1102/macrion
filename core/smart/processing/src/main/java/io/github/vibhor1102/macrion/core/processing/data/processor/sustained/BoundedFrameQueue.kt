package io.github.vibhor1102.macrion.core.processing.data.processor.sustained

/**
 * Adaptive bounded frame work queue with:
 * - Zero per-frame allocation (fixed primitive backing arrays)
 * - Generation-aware coalescing of unstarted superseded frames
 * - Protection for semantically required frames (e.g., trigger/timer/broadcast barriers)
 * - Geometry-epoch fencing (immediately drops stale frames from prior rotations)
 *
 * Thread-safe via lightweight synchronization (intended for low-rate frame submission vs
 * single processing consumer, zero lock-contention spin).
 */
class BoundedFrameQueue(private val capacity: Int) {
    init {
        require(capacity >= 1) { "capacity must be >= 1" }
    }

    class FrameEnvelope {
        var generation: Long = 0L
        var geometryEpoch: Long = 0L
        var enqueuedAtNs: Long = 0L
        var semanticRequired: Boolean = false
        var bufferHandle: Int = ReusableFrameBufferPool.INVALID_HANDLE
        var payloadTag: Int = 0
        var valid: Boolean = false

        fun clear() {
            generation = 0L
            geometryEpoch = 0L
            enqueuedAtNs = 0L
            semanticRequired = false
            bufferHandle = ReusableFrameBufferPool.INVALID_HANDLE
            payloadTag = 0
            valid = false
        }
    }

    data class EnqueueResult(
        val accepted: Boolean,
        val droppedSuperseded: Int = 0,
        val droppedStaleEpoch: Int = 0,
        val releasedBufferHandles: Int = 0,
    )

    private val generations = LongArray(capacity)
    private val geometryEpochs = LongArray(capacity)
    private val enqueuedAtNs = LongArray(capacity)
    private val semanticRequired = BooleanArray(capacity)
    private val bufferHandles = IntArray(capacity) { ReusableFrameBufferPool.INVALID_HANDLE }
    private val payloadTags = IntArray(capacity)

    private var head: Int = 0
    private var tail: Int = 0
    private var size: Int = 0
    private var currentGeometryEpoch: Long = 0L
    private var latestGeneration: Long = -1L

    var enqueuedCount: Long = 0L
        private set
    var dequeuedCount: Long = 0L
        private set
    var droppedSupersededCount: Long = 0L
        private set
    var droppedStaleEpochCount: Long = 0L
        private set
    var protectedSemanticCount: Long = 0L
        private set
    var maxObservedDepth: Int = 0
        private set

    @Synchronized
    fun currentEpoch(): Long = currentGeometryEpoch

    /**
     * Advance geometry epoch on rotation/display resize.
     * Immediately drops all queued frames belonging to the superseded epoch and releases their buffers.
     */
    @Synchronized
    fun advanceGeometryEpoch(onReleaseBuffer: ((Int) -> Unit)? = null): Int {
        currentGeometryEpoch++
        var dropped = 0
        if (size > 0) {
            val newEpoch = currentGeometryEpoch
            var write = head
            var remaining = 0
            for (i in 0 until size) {
                val idx = (head + i) % capacity
                if (geometryEpochs[idx] < newEpoch) {
                    val handle = bufferHandles[idx]
                    bufferHandles[idx] = ReusableFrameBufferPool.INVALID_HANDLE
                    if (handle != ReusableFrameBufferPool.INVALID_HANDLE) {
                        onReleaseBuffer?.invoke(handle)
                    }
                    dropped++
                } else {
                    if (write != idx) {
                        generations[write] = generations[idx]
                        geometryEpochs[write] = geometryEpochs[idx]
                        enqueuedAtNs[write] = enqueuedAtNs[idx]
                        semanticRequired[write] = semanticRequired[idx]
                        bufferHandles[write] = bufferHandles[idx]
                        payloadTags[write] = payloadTags[idx]
                    }
                    write = (write + 1) % capacity
                    remaining++
                }
            }
            tail = write
            size = remaining
            droppedStaleEpochCount += dropped
        }
        return dropped
    }

    /**
     * Submit a frame into the bounded queue.
     *
     * Rules:
     * 1. Frames older than [currentGeometryEpoch] or <= [latestGeneration] are dropped immediately.
     * 2. If the queue is full (or coalescing can drop an older *non-semantic-required* frame), the oldest
     *    superseded non-semantic frame is evicted in O(1)/O(cap) and its buffer released.
     * 3. Semantic-required frames (trigger/timer/broadcast barriers) are never displaced by ordinary frames.
     */
    @Synchronized
    fun enqueue(
        generation: Long,
        geometryEpoch: Long,
        nowNs: Long,
        isSemanticRequired: Boolean,
        bufferHandle: Int = ReusableFrameBufferPool.INVALID_HANDLE,
        payloadTag: Int = 0,
        coalescePendingNonSemantic: Boolean = true,
        onReleaseBuffer: ((Int) -> Unit)? = null,
    ): EnqueueResult {
        if (geometryEpoch < currentGeometryEpoch) {
            droppedStaleEpochCount++
            if (bufferHandle != ReusableFrameBufferPool.INVALID_HANDLE) {
                onReleaseBuffer?.invoke(bufferHandle)
            }
            return EnqueueResult(accepted = false, droppedStaleEpoch = 1, releasedBufferHandles = if (bufferHandle != ReusableFrameBufferPool.INVALID_HANDLE) 1 else 0)
        }
        if (generation <= latestGeneration) {
            droppedSupersededCount++
            if (bufferHandle != ReusableFrameBufferPool.INVALID_HANDLE) {
                onReleaseBuffer?.invoke(bufferHandle)
            }
            return EnqueueResult(accepted = false, droppedSuperseded = 1, releasedBufferHandles = if (bufferHandle != ReusableFrameBufferPool.INVALID_HANDLE) 1 else 0)
        }

        var droppedSup = 0
        var released = 0

        if (coalescePendingNonSemantic && size > 0 && !isSemanticRequired) {
            // Coalesce: drop any unstarted non-semantic frame already superseded by this newer frame.
            var write = head
            var remaining = 0
            for (i in 0 until size) {
                val idx = (head + i) % capacity
                if (!semanticRequired[idx] && generations[idx] < generation) {
                    val handle = bufferHandles[idx]
                    bufferHandles[idx] = ReusableFrameBufferPool.INVALID_HANDLE
                    if (handle != ReusableFrameBufferPool.INVALID_HANDLE) {
                        onReleaseBuffer?.invoke(handle)
                        released++
                    }
                    droppedSup++
                } else {
                    if (write != idx) {
                        generations[write] = generations[idx]
                        geometryEpochs[write] = geometryEpochs[idx]
                        enqueuedAtNs[write] = enqueuedAtNs[idx]
                        semanticRequired[write] = semanticRequired[idx]
                        bufferHandles[write] = bufferHandles[idx]
                        payloadTags[write] = payloadTags[idx]
                    }
                    write = (write + 1) % capacity
                    remaining++
                }
            }
            tail = write
            size = remaining
        }

        if (size >= capacity) {
            // Queue is full: try evicting the oldest non-semantic frame first.
            val evictPos = findOldestNonSemanticPos()
            if (evictPos >= 0) {
                released += removeAtOffset(evictPos, onReleaseBuffer)
                droppedSup++
            } else if (isSemanticRequired) {
                // All queued frames are semantic-required: preserve existing semantic frames unless caller retries.
                droppedSupersededCount += droppedSup
                if (bufferHandle != ReusableFrameBufferPool.INVALID_HANDLE) {
                    onReleaseBuffer?.invoke(bufferHandle)
                    released++
                }
                return EnqueueResult(accepted = false, droppedSuperseded = droppedSup, releasedBufferHandles = released)
            } else {
                // Reject incoming non-semantic frame so semantic-required frames are NEVER lost.
                droppedSup++
                droppedSupersededCount += droppedSup
                if (bufferHandle != ReusableFrameBufferPool.INVALID_HANDLE) {
                    onReleaseBuffer?.invoke(bufferHandle)
                    released++
                }
                return EnqueueResult(accepted = false, droppedSuperseded = droppedSup, releasedBufferHandles = released)
            }
        }

        generations[tail] = generation
        geometryEpochs[tail] = geometryEpoch
        enqueuedAtNs[tail] = nowNs
        semanticRequired[tail] = isSemanticRequired
        bufferHandles[tail] = bufferHandle
        payloadTags[tail] = payloadTag
        tail = (tail + 1) % capacity
        size++
        latestGeneration = generation
        enqueuedCount++
        if (isSemanticRequired) protectedSemanticCount++
        if (size > maxObservedDepth) maxObservedDepth = size
        droppedSupersededCount += droppedSup

        return EnqueueResult(
            accepted = true,
            droppedSuperseded = droppedSup,
            droppedStaleEpoch = 0,
            releasedBufferHandles = released,
        )
    }

    /**
     * Pop the next valid frame into [out] without allocating.
     * Any stale-epoch entries discovered on dequeue are automatically skipped and released.
     */
    @Synchronized
    fun dequeueInto(out: FrameEnvelope, onReleaseBuffer: ((Int) -> Unit)? = null): Boolean {
        while (size > 0) {
            val idx = head
            head = (head + 1) % capacity
            size--

            val epoch = geometryEpochs[idx]
            val handle = bufferHandles[idx]
            bufferHandles[idx] = ReusableFrameBufferPool.INVALID_HANDLE

            if (epoch < currentGeometryEpoch) {
                droppedStaleEpochCount++
                if (handle != ReusableFrameBufferPool.INVALID_HANDLE) {
                    onReleaseBuffer?.invoke(handle)
                }
                continue
            }

            out.generation = generations[idx]
            out.geometryEpoch = epoch
            out.enqueuedAtNs = enqueuedAtNs[idx]
            out.semanticRequired = semanticRequired[idx]
            out.bufferHandle = handle
            out.payloadTag = payloadTags[idx]
            out.valid = true
            dequeuedCount++
            return true
        }
        out.clear()
        return false
    }

    @Synchronized
    fun pendingCount(): Int = size

    @Synchronized
    fun clear(onReleaseBuffer: ((Int) -> Unit)? = null) {
        for (i in 0 until size) {
            val idx = (head + i) % capacity
            val handle = bufferHandles[idx]
            bufferHandles[idx] = ReusableFrameBufferPool.INVALID_HANDLE
            if (handle != ReusableFrameBufferPool.INVALID_HANDLE) {
                onReleaseBuffer?.invoke(handle)
            }
        }
        head = 0
        tail = 0
        size = 0
    }

    private fun findOldestNonSemanticPos(): Int {
        for (i in 0 until size) {
            val idx = (head + i) % capacity
            if (!semanticRequired[idx]) return i
        }
        return -1
    }

    private fun removeAtOffset(offset: Int, onReleaseBuffer: ((Int) -> Unit)?): Int {
        val removeIdx = (head + offset) % capacity
        val handle = bufferHandles[removeIdx]
        var released = 0
        if (handle != ReusableFrameBufferPool.INVALID_HANDLE) {
            onReleaseBuffer?.invoke(handle)
            released = 1
        }
        for (i in offset until size - 1) {
            val dst = (head + i) % capacity
            val src = (head + i + 1) % capacity
            generations[dst] = generations[src]
            geometryEpochs[dst] = geometryEpochs[src]
            enqueuedAtNs[dst] = enqueuedAtNs[src]
            semanticRequired[dst] = semanticRequired[src]
            bufferHandles[dst] = bufferHandles[src]
            payloadTags[dst] = payloadTags[src]
        }
        tail = (tail - 1 + capacity) % capacity
        bufferHandles[tail] = ReusableFrameBufferPool.INVALID_HANDLE
        size--
        return released
    }
}
