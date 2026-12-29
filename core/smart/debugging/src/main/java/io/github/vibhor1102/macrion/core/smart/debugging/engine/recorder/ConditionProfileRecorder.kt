/*
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package io.github.vibhor1102.macrion.core.smart.debugging.engine.recorder

import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.ConditionProfile
import javax.inject.Inject

/**
 * Fixed-size, allocation-free-on-record aggregate condition profiler backed by an
 * open-addressed primitive hash table for O(1) lookups.
 */
internal class ConditionProfileRecorder @Inject constructor() {

    private var conditionIds = LongArray(0)
    private var checkCounts = LongArray(0)
    private var fulfilledCounts = LongArray(0)
    private var totalDurationsNs = LongArray(0)
    private var minDurationsNs = LongArray(0)
    private var maxDurationsNs = LongArray(0)

    // Open-addressed hash table mapping conditionId -> dense array index (-1 = empty slot).
    private var slotKeys = LongArray(0)
    private var slotIndices = IntArray(0)
    private var slotMask = -1

    fun start(conditionIds: LongArray) {
        val uniqueSorted = conditionIds.distinct().sorted().toLongArray()
        this.conditionIds = uniqueSorted
        val size = uniqueSorted.size
        checkCounts = LongArray(size)
        fulfilledCounts = LongArray(size)
        totalDurationsNs = LongArray(size)
        minDurationsNs = LongArray(size) { Long.MAX_VALUE }
        maxDurationsNs = LongArray(size)

        if (size == 0) {
            slotKeys = LongArray(0)
            slotIndices = IntArray(0)
            slotMask = -1
            return
        }

        // Power-of-two capacity with load factor <= 0.5 for short probe chains.
        var capacity = 4
        val minCapacity = size * 2
        while (capacity < minCapacity) capacity = capacity shl 1

        val keys = LongArray(capacity)
        val indices = IntArray(capacity) { -1 }
        val mask = capacity - 1
        for (i in 0 until size) {
            val id = uniqueSorted[i]
            var slot = hash(id) and mask
            while (indices[slot] != -1) {
                slot = (slot + 1) and mask
            }
            keys[slot] = id
            indices[slot] = i
        }
        slotKeys = keys
        slotIndices = indices
        slotMask = mask
    }

    fun record(conditionId: Long, durationNs: Long, fulfilled: Boolean) {
        val mask = slotMask
        if (mask < 0) return

        val keys = slotKeys
        val indices = slotIndices
        var slot = hash(conditionId) and mask
        var index = indices[slot]
        while (index != -1 && keys[slot] != conditionId) {
            slot = (slot + 1) and mask
            index = indices[slot]
        }
        if (index < 0) return

        checkCounts[index] += 1L
        if (fulfilled) fulfilledCounts[index] += 1L
        totalDurationsNs[index] += durationNs
        if (durationNs < minDurationsNs[index]) minDurationsNs[index] = durationNs
        if (durationNs > maxDurationsNs[index]) maxDurationsNs[index] = durationNs
    }

    fun snapshot(): List<ConditionProfile> =
        buildList(conditionIds.size) {
            for (index in conditionIds.indices) {
                add(
                    ConditionProfile(
                        conditionId = conditionIds[index],
                        checkCount = checkCounts[index],
                        fulfilledCount = fulfilledCounts[index],
                        totalDurationNs = totalDurationsNs[index],
                        minDurationNs = minDurationsNs[index].takeUnless { it == Long.MAX_VALUE } ?: 0L,
                        maxDurationNs = maxDurationsNs[index],
                    )
                )
            }
        }

    fun reset() {
        conditionIds = LongArray(0)
        checkCounts = LongArray(0)
        fulfilledCounts = LongArray(0)
        totalDurationsNs = LongArray(0)
        minDurationsNs = LongArray(0)
        maxDurationsNs = LongArray(0)
        slotKeys = LongArray(0)
        slotIndices = IntArray(0)
        slotMask = -1
    }

    private fun hash(value: Long): Int {
        val mixed = (value xor (value ushr 32)) * -0x61c8864680b583ebL
        return (mixed xor (mixed ushr 32)).toInt()
    }
}
