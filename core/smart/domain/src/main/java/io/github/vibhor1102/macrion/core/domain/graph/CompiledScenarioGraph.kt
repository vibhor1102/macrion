/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.domain.graph

import io.github.vibhor1102.macrion.core.base.gesture.SwipeNode
import io.github.vibhor1102.macrion.core.base.gesture.SwipePath
import io.github.vibhor1102.macrion.core.base.gesture.SwipePoint
import io.github.vibhor1102.macrion.core.database.entity.ActionType
import io.github.vibhor1102.macrion.core.database.entity.ChangeCounterOperationType
import io.github.vibhor1102.macrion.core.database.entity.ClickPositionType
import io.github.vibhor1102.macrion.core.database.entity.ConditionType
import io.github.vibhor1102.macrion.core.database.entity.CounterComparisonOperation
import io.github.vibhor1102.macrion.core.database.entity.CounterOperationConditionPositionType
import io.github.vibhor1102.macrion.core.database.entity.CounterOperationValueType
import io.github.vibhor1102.macrion.core.database.entity.EventToggleType
import io.github.vibhor1102.macrion.core.database.entity.EventType
import io.github.vibhor1102.macrion.core.database.entity.IntentExtraType
import io.github.vibhor1102.macrion.core.database.entity.NumberFormatType
import io.github.vibhor1102.macrion.core.database.entity.PositionCountersEntity
import io.github.vibhor1102.macrion.core.database.entity.SystemActionType
import java.util.Arrays

const val CSG_MAGIC: Int = 0x31475343 // "CSG1" little-endian
const val CSG_VERSION: Int = 1
const val CSG_SUMMARY_MAGIC: Int = 0x314D5343 // "CSM1" little-endian
const val NO_INDEX: Int = -1
const val NO_STRING: Int = -1
const val CSG_HEADER_SIZE: Int = 40

/**
 * Deduplicated UTF-8 string pool with dense integer IDs.
 * Allows lazy materialization of individual strings without allocating strings for untouched nodes.
 */
class StringPool internal constructor(
    private val utf8Bytes: ByteArray,
    private val offsets: IntArray, // size = count + 1
) {
    val size: Int get() = offsets.size - 1

    @Volatile
    private var cache: Array<String?> = arrayOfNulls(size)

    fun get(id: Int): String {
        if (id < 0 || id >= size) {
            throw CsgCorruptException("StringPool index out of bounds: $id (size=$size)")
        }
        cache[id]?.let { return it }
        val start = offsets[id]
        val end = offsets[id + 1]
        val value = String(utf8Bytes, start, end - start, Charsets.UTF_8)
        cache[id] = value
        return value
    }

    fun getOrNull(id: Int): String? = if (id == NO_STRING) null else get(id)

    fun rawBytes(): ByteArray = utf8Bytes

    fun rawOffsets(): IntArray = offsets

    fun toBuilder(): StringPoolBuilder = StringPoolBuilder.from(this)

    /** Update a single name without reconstructing the entire string interner. IDs remain stable. */
    internal fun withInterned(value: String): Pair<StringPool, Int> {
        val bytes = value.toByteArray(Charsets.UTF_8)
        for (id in 0 until size) {
            val start = offsets[id]
            if (offsets[id + 1] - start != bytes.size) continue
            var offset = 0
            while (offset < bytes.size && utf8Bytes[start + offset] == bytes[offset]) offset++
            if (offset == bytes.size) return this to id
        }
        val newBytes = utf8Bytes.copyOf(utf8Bytes.size + bytes.size)
        bytes.copyInto(newBytes, utf8Bytes.size)
        val newOffsets = offsets.copyOf(offsets.size + 1)
        newOffsets[newOffsets.lastIndex] = newBytes.size
        return StringPool(newBytes, newOffsets) to size
    }

    internal fun writeTo(writer: CsgWriter) {
        writer.writeVarInt(size)
        writer.writeVarInt(utf8Bytes.size)
        for (i in 0 until size) {
            writer.writeVarInt(offsets[i + 1] - offsets[i])
        }
        writer.writeBytes(utf8Bytes)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is StringPool) return false
        return Arrays.equals(offsets, other.offsets) && Arrays.equals(utf8Bytes, other.utf8Bytes)
    }

    override fun hashCode(): Int = 31 * Arrays.hashCode(offsets) + Arrays.hashCode(utf8Bytes)

    companion object {
        val EMPTY = StringPool(ByteArray(0), intArrayOf(0))

        internal fun readFrom(reader: CsgReader): StringPool {
            val count = reader.readVarInt()
            val totalBytes = reader.readVarInt()
            if (totalBytes !in 0..reader.remaining || count !in 0..(reader.remaining - totalBytes)) {
                throw CsgCorruptException("Invalid StringPool header: count=$count bytes=$totalBytes")
            }
            val offsets = IntArray(count + 1)
            var cursor = 0
            for (i in 0 until count) {
                offsets[i] = cursor
                val len = reader.readVarInt()
                if (len !in 0..(totalBytes - cursor)) {
                    throw CsgCorruptException("Invalid StringPool entry length: $len at $i")
                }
                cursor += len
            }
            offsets[count] = cursor
            if (cursor != totalBytes) {
                throw CsgCorruptException("StringPool byte length mismatch: $cursor != $totalBytes")
            }
            val bytes = reader.readBytes(totalBytes)
            return StringPool(bytes, offsets)
        }
    }
}

/** Mutable deduplicating string interner used when compiling snapshots or applying deltas. */
class StringPoolBuilder {
    private val map = HashMap<String, Int>()
    private val list = ArrayList<String>()
    private val byteBuf = CsgWriter(256)
    private var lengths = IntArray(64)

    fun intern(value: String): Int {
        map[value]?.let { return it }
        val id = list.size
        map[value] = id
        list.add(value)
        val encoded = value.toByteArray(Charsets.UTF_8)
        if (id >= lengths.size) lengths = lengths.copyOf(lengths.size shl 1)
        lengths[id] = encoded.size
        byteBuf.writeBytes(encoded)
        return id
    }

    fun internOrNull(value: String?): Int = if (value == null) NO_STRING else intern(value)

    fun build(): StringPool {
        val count = list.size
        if (count == 0) return StringPool.EMPTY
        val offsets = IntArray(count + 1)
        var cursor = 0
        for (i in 0 until count) {
            offsets[i] = cursor
            cursor += lengths[i]
        }
        offsets[count] = cursor
        return StringPool(byteBuf.toByteArray(), offsets)
    }

    companion object {
        fun from(pool: StringPool): StringPoolBuilder {
            val builder = StringPoolBuilder()
            val count = pool.size
            val offsets = pool.rawOffsets()
            val raw = pool.rawBytes()
            if (count > builder.lengths.size) builder.lengths = IntArray(count)
            builder.byteBuf.writeBytes(raw)
            for (i in 0 until count) {
                val s = pool.get(i)
                builder.map[s] = i
                builder.list.add(s)
                builder.lengths[i] = offsets[i + 1] - offsets[i]
            }
            return builder
        }
    }
}

/** Compact fixed-purpose overview metadata stored separately from the graph body for O(1) app-open reads. */
data class ScenarioSummaryHeader(
    val scenarioId: Long,
    val version: Long,
    val name: String,
    val detectionQuality: Int,
    val computeRate: Double,
    val randomize: Boolean,
    val keepScreenOn: Boolean,
    val eventCount: Int,
    val screenEventCount: Int,
    val triggerEventCount: Int,
    val conditionCount: Int,
    val actionCount: Int,
    val uniqueImageAssetCount: Int,
    val folderCount: Int,
    val firstScreenEventId: Long,
    val firstScreenEventName: String?,
    val firstScreenConditionPath: String?,
    val firstScreenConditionAreaLeft: Int,
    val firstScreenConditionAreaTop: Int,
    val firstScreenConditionAreaRight: Int,
    val firstScreenConditionAreaBottom: Int,
    val hasFirstScreenCondition: Boolean,
    val lastStartTimestampMs: Long,
    val startCount: Long,
) {
    fun encode(): ByteArray {
        val w = CsgWriter(128)
        w.writeIntLE(CSG_SUMMARY_MAGIC)
        w.writeVarInt(CSG_VERSION)
        val crcPos = w.size
        w.writeIntLE(0)
        val payloadStart = w.size
        w.writeSignedVarLong(scenarioId)
        w.writeVarLong(version)
        w.writeUtf8(name)
        w.writeSignedVarInt(detectionQuality)
        w.writeDoubleLE(computeRate)
        w.writeBoolean(randomize)
        w.writeBoolean(keepScreenOn)
        w.writeVarInt(eventCount)
        w.writeVarInt(screenEventCount)
        w.writeVarInt(triggerEventCount)
        w.writeVarInt(conditionCount)
        w.writeVarInt(actionCount)
        w.writeVarInt(uniqueImageAssetCount)
        w.writeVarInt(folderCount)
        w.writeSignedVarLong(firstScreenEventId)
        w.writeNullableUtf8(firstScreenEventName)
        w.writeBoolean(hasFirstScreenCondition)
        if (hasFirstScreenCondition) {
            w.writeNullableUtf8(firstScreenConditionPath)
            w.writeSignedVarInt(firstScreenConditionAreaLeft)
            w.writeSignedVarInt(firstScreenConditionAreaTop)
            w.writeSignedVarInt(firstScreenConditionAreaRight)
            w.writeSignedVarInt(firstScreenConditionAreaBottom)
        }
        w.writeSignedVarLong(lastStartTimestampMs)
        w.writeSignedVarLong(startCount)
        val crc = w.crc32(payloadStart, w.size)
        w.setIntLE(crcPos, crc)
        return w.toByteArray()
    }

    companion object {
        fun decode(bytes: ByteArray): ScenarioSummaryHeader {
            val r = CsgReader(bytes)
            val magic = r.readIntLE()
            if (magic != CSG_SUMMARY_MAGIC) throw CsgCorruptException("Bad summary magic: 0x${magic.toString(16)}")
            val version = r.readVarInt()
            if (version != CSG_VERSION) throw CsgCorruptException("Unsupported summary version: $version")
            val expectedCrc = r.readIntLE()
            val payloadStart = r.position
            val actualCrc = r.crc32(payloadStart, bytes.size)
            if (actualCrc != expectedCrc) {
                throw CsgCorruptException("Summary CRC mismatch: expected=0x${expectedCrc.toString(16)} actual=0x${actualCrc.toString(16)}")
            }
            val scenarioId = r.readSignedVarLong()
            val snapVersion = r.readVarLong()
            val name = r.readUtf8()
            val detectionQuality = r.readSignedVarInt()
            val computeRate = r.readDoubleLE()
            val randomize = r.readBoolean()
            val keepScreenOn = r.readBoolean()
            val eventCount = r.readVarInt()
            val screenEventCount = r.readVarInt()
            val triggerEventCount = r.readVarInt()
            val conditionCount = r.readVarInt()
            val actionCount = r.readVarInt()
            val uniqueImageAssetCount = r.readVarInt()
            val folderCount = r.readVarInt()
            val firstScreenEventId = r.readSignedVarLong()
            val firstScreenEventName = r.readNullableUtf8()
            val hasFirst = r.readBoolean()
            var path: String? = null
            var l = 0; var t = 0; var ri = 0; var b = 0
            if (hasFirst) {
                path = r.readNullableUtf8()
                l = r.readSignedVarInt()
                t = r.readSignedVarInt()
                ri = r.readSignedVarInt()
                b = r.readSignedVarInt()
            }
            val lastStart = r.readSignedVarLong()
            val startCount = r.readSignedVarLong()
            return ScenarioSummaryHeader(
                scenarioId = scenarioId,
                version = snapVersion,
                name = name,
                detectionQuality = detectionQuality,
                computeRate = computeRate,
                randomize = randomize,
                keepScreenOn = keepScreenOn,
                eventCount = eventCount,
                screenEventCount = screenEventCount,
                triggerEventCount = triggerEventCount,
                conditionCount = conditionCount,
                actionCount = actionCount,
                uniqueImageAssetCount = uniqueImageAssetCount,
                folderCount = folderCount,
                firstScreenEventId = firstScreenEventId,
                firstScreenEventName = firstScreenEventName,
                firstScreenConditionPath = path,
                firstScreenConditionAreaLeft = l,
                firstScreenConditionAreaTop = t,
                firstScreenConditionAreaRight = ri,
                firstScreenConditionAreaBottom = b,
                hasFirstScreenCondition = hasFirst,
                lastStartTimestampMs = lastStart,
                startCount = startCount,
            )
        }
    }
}

/** Dense SoA storage for scenario folders. */
class CompiledFolders(
    val nameIds: IntArray,
    val eventIndices: IntArray,
) {
    val size: Int get() = nameIds.size

    companion object {
        val EMPTY = CompiledFolders(IntArray(0), IntArray(0))
    }
}

/** Dense SoA storage for scenario counters. */
class CompiledCounters(
    val nameIds: IntArray,
    val startingValues: DoubleArray,
) {
    val size: Int get() = nameIds.size

    companion object {
        val EMPTY = CompiledCounters(IntArray(0), DoubleArray(0))
    }
}

/** Dense SoA storage for events with CSR adjacency offsets into conditions & actions. */
class CompiledEvents(
    val dbIds: LongArray,
    val nameIds: IntArray,
    val operators: IntArray,
    val priorities: IntArray,
    val typeOrdinals: ByteArray, // EventType.ordinal
    val flags: ByteArray, // bit 0: enabledOnStart, bit 1: keepDetecting==true, bit 2: keepDetecting!=null, bit 3: cooldown!=null
    val cooldownMs: LongArray,
    val folderNameIds: IntArray, // NO_STRING if null
    val conditionStart: IntArray, // CSR size = count + 1
    val actionStart: IntArray, // CSR size = count + 1
) {
    val size: Int get() = dbIds.size

    fun enabledOnStart(i: Int): Boolean = (flags[i].toInt() and FLAG_ENABLED_ON_START) != 0
    fun keepDetecting(i: Int): Boolean? =
        if ((flags[i].toInt() and FLAG_KEEP_DETECTING_PRESENT) == 0) null
        else (flags[i].toInt() and FLAG_KEEP_DETECTING_VALUE) != 0
    fun detectionCooldownMs(i: Int): Long? =
        if ((flags[i].toInt() and FLAG_COOLDOWN_PRESENT) == 0) null else cooldownMs[i]

    fun eventType(i: Int): EventType = EVENT_TYPES[typeOrdinals[i].toInt() and 0xFF]

    fun findByDbId(dbId: Long): Int {
        for (i in dbIds.indices) if (dbIds[i] == dbId) return i
        return NO_INDEX
    }

    companion object {
        const val FLAG_ENABLED_ON_START = 1
        const val FLAG_KEEP_DETECTING_VALUE = 2
        const val FLAG_KEEP_DETECTING_PRESENT = 4
        const val FLAG_COOLDOWN_PRESENT = 8
        private val EVENT_TYPES = EventType.entries.toTypedArray()

        val EMPTY = CompiledEvents(
            LongArray(0), IntArray(0), IntArray(0), IntArray(0),
            ByteArray(0), ByteArray(0), LongArray(0), IntArray(0),
            intArrayOf(0), intArrayOf(0),
        )

        fun packFlags(enabledOnStart: Boolean, keepDetecting: Boolean?, cooldown: Long?): Byte {
            var f = 0
            if (enabledOnStart) f = f or FLAG_ENABLED_ON_START
            if (keepDetecting != null) {
                f = f or FLAG_KEEP_DETECTING_PRESENT
                if (keepDetecting) f = f or FLAG_KEEP_DETECTING_VALUE
            }
            if (cooldown != null) f = f or FLAG_COOLDOWN_PRESENT
            return f.toByte()
        }
    }
}

/**
 * Dense SoA storage for conditions. Type-specific fields live in a compact binary payload stream
 * addressed by [payloadOffsets], eliminating the 25+ sparse NULL columns per row in Klick'r's schema.
 */
class CompiledConditions(
    val dbIds: LongArray,
    val eventIndices: IntArray,
    val nameIds: IntArray,
    val typeOrdinals: ByteArray, // ConditionType.ordinal
    val priorities: IntArray,
    val shouldBeDetectedFlags: ByteArray, // 0=null, 1=false, 2=true
    val computeRates: DoubleArray,
    val imagePathIds: IntArray, // NO_STRING unless ON_IMAGE_DETECTED with non-null path
    val payloadBytes: ByteArray,
    val payloadOffsets: IntArray, // size = count + 1
) {
    val size: Int get() = dbIds.size

    fun type(i: Int): ConditionType = CONDITION_TYPES[typeOrdinals[i].toInt() and 0xFF]

    fun shouldBeDetected(i: Int): Boolean? = when (shouldBeDetectedFlags[i].toInt()) {
        1 -> false
        2 -> true
        else -> null
    }

    internal fun payloadReader(i: Int): CsgReader = CsgReader(payloadBytes, payloadOffsets[i], payloadOffsets[i + 1])

    fun findByDbId(dbId: Long): Int {
        for (i in dbIds.indices) if (dbIds[i] == dbId) return i
        return NO_INDEX
    }

    companion object {
        private val CONDITION_TYPES = ConditionType.entries.toTypedArray()

        val EMPTY = CompiledConditions(
            LongArray(0), IntArray(0), IntArray(0), ByteArray(0),
            IntArray(0), ByteArray(0), DoubleArray(0), IntArray(0),
            ByteArray(0), intArrayOf(0),
        )
    }
}

/**
 * Dense SoA storage for actions. Type-specific fields live in a compact binary payload stream
 * addressed by [payloadOffsets], eliminating 40+ sparse NULL columns per row.
 * Cross-references to conditions are stored directly as dense indices ([clickConditionIndices],
 * [counterConditionIndices]) for O(1) dependency analysis and runtime lookup.
 */
class CompiledActions(
    val dbIds: LongArray,
    val eventIndices: IntArray,
    val priorities: IntArray,
    val nameIds: IntArray,
    val typeOrdinals: ByteArray, // ActionType.ordinal
    val clickConditionIndices: IntArray, // NO_INDEX if null or unresolved
    val clickConditionDbIds: LongArray, // raw DB id preserved for lossless round-trip
    val counterConditionIndices: IntArray, // NO_INDEX if null or unresolved
    val counterConditionDbIds: LongArray, // raw DB id preserved for lossless round-trip
    val extraStart: IntArray, // CSR size = count + 1
    val toggleStart: IntArray, // CSR size = count + 1
    val splitStart: IntArray, // CSR size = count + 1
    val payloadBytes: ByteArray,
    val payloadOffsets: IntArray, // size = count + 1
) {
    val size: Int get() = dbIds.size

    fun type(i: Int): ActionType = ACTION_TYPES[typeOrdinals[i].toInt() and 0xFF]

    internal fun payloadReader(i: Int): CsgReader = CsgReader(payloadBytes, payloadOffsets[i], payloadOffsets[i + 1])

    fun findByDbId(dbId: Long): Int {
        for (i in dbIds.indices) if (dbIds[i] == dbId) return i
        return NO_INDEX
    }

    companion object {
        private val ACTION_TYPES = ActionType.entries.toTypedArray()

        val EMPTY = CompiledActions(
            LongArray(0), IntArray(0), IntArray(0), IntArray(0),
            ByteArray(0), IntArray(0), LongArray(0), IntArray(0), LongArray(0),
            intArrayOf(0), intArrayOf(0), intArrayOf(0),
            ByteArray(0), intArrayOf(0),
        )
    }
}

class CompiledIntentExtras(
    val dbIds: LongArray,
    val typeOrdinals: ByteArray,
    val keyIds: IntArray,
    val valueIds: IntArray,
) {
    val size: Int get() = dbIds.size
    fun type(i: Int): IntentExtraType = TYPES[typeOrdinals[i].toInt() and 0xFF]

    companion object {
        private val TYPES = IntentExtraType.entries.toTypedArray()
        val EMPTY = CompiledIntentExtras(LongArray(0), ByteArray(0), IntArray(0), IntArray(0))
    }
}

class CompiledEventToggles(
    val dbIds: LongArray,
    val typeOrdinals: ByteArray,
    val targetEventIndices: IntArray, // dense index in owning scenario, NO_INDEX if external/missing
    val targetEventDbIds: LongArray,
) {
    val size: Int get() = dbIds.size
    fun type(i: Int): EventToggleType = TYPES[typeOrdinals[i].toInt() and 0xFF]

    companion object {
        private val TYPES = EventToggleType.entries.toTypedArray()
        val EMPTY = CompiledEventToggles(LongArray(0), ByteArray(0), IntArray(0), LongArray(0))
    }
}

class CompiledSplitItems(
    val dbIds: LongArray,
    val priorities: IntArray,
    val nameIds: IntArray,
    val typeOrdinals: ByteArray,
    val clickConditionIndices: IntArray,
    val clickConditionDbIds: LongArray,
    val payloadBytes: ByteArray,
    val payloadOffsets: IntArray,
) {
    val size: Int get() = dbIds.size
    fun type(i: Int): ActionType = ACTION_TYPES[typeOrdinals[i].toInt() and 0xFF]
    internal fun payloadReader(i: Int): CsgReader = CsgReader(payloadBytes, payloadOffsets[i], payloadOffsets[i + 1])

    companion object {
        private val ACTION_TYPES = ActionType.entries.toTypedArray()
        val EMPTY = CompiledSplitItems(
            LongArray(0), IntArray(0), IntArray(0), ByteArray(0),
            IntArray(0), LongArray(0), ByteArray(0), intArrayOf(0),
        )
    }
}

/** Precomputed dense runtime dependency and evaluation indices for O(1) run startup. */
class RuntimeGraphIndex(
    val screenEventOrder: IntArray,
    val triggerEventOrder: IntArray,
    /** Reverse CSR: actions that toggle event `e` are in `reverseToggleActions[reverseToggleStart[e] until reverseToggleStart[e+1]]`. */
    val reverseToggleStart: IntArray,
    val reverseToggleActions: IntArray,
    /** Reverse CSR: actions referencing condition `c` are in `reverseCondActions[reverseCondStart[c] until reverseCondStart[c+1]]`. */
    val reverseCondStart: IntArray,
    val reverseCondActions: IntArray,
    /** Unique interned image path IDs referenced by ON_IMAGE_DETECTED conditions, with ref counts. */
    val uniqueImagePathIds: IntArray,
    val imagePathRefCounts: IntArray,
) {
    companion object {
        fun build(
            events: CompiledEvents,
            conditions: CompiledConditions,
            actions: CompiledActions,
            toggles: CompiledEventToggles,
        ): RuntimeGraphIndex {
            val eventCount = events.size
            val condCount = conditions.size
            var screenCount = 0
            var triggerCount = 0
            val imageType = EventType.IMAGE_EVENT.ordinal.toByte()
            for (i in 0 until eventCount) {
                if (events.typeOrdinals[i] == imageType) screenCount++ else triggerCount++
            }
            val screenOrder = IntArray(screenCount)
            val triggerOrder = IntArray(triggerCount)
            var si = 0
            var ti = 0
            for (i in 0 until eventCount) {
                if (events.typeOrdinals[i] == imageType) screenOrder[si++] = i else triggerOrder[ti++] = i
            }
            // Insertion/stable sort by priority for screen events (usually already sorted)
            sortIndicesByPriority(screenOrder, events.priorities)

            // Reverse toggle adjacency
            val toggleCounts = IntArray(eventCount)
            for (a in 0 until actions.size) {
                for (t in actions.toggleStart[a] until actions.toggleStart[a + 1]) {
                    val target = toggles.targetEventIndices[t]
                    if (target in 0 until eventCount) toggleCounts[target]++
                }
            }
            val revToggleStart = IntArray(eventCount + 1)
            for (e in 0 until eventCount) revToggleStart[e + 1] = revToggleStart[e] + toggleCounts[e]
            val revToggleActions = IntArray(revToggleStart[eventCount])
            val revToggleCursor = revToggleStart.copyOf()
            for (a in 0 until actions.size) {
                for (t in actions.toggleStart[a] until actions.toggleStart[a + 1]) {
                    val target = toggles.targetEventIndices[t]
                    if (target in 0 until eventCount) {
                        revToggleActions[revToggleCursor[target]++] = a
                    }
                }
            }

            // Reverse condition reference adjacency
            val condRefCounts = IntArray(condCount)
            for (a in 0 until actions.size) {
                val cc = actions.clickConditionIndices[a]
                if (cc in 0 until condCount) condRefCounts[cc]++
                val co = actions.counterConditionIndices[a]
                if (co in 0 until condCount && co != cc) condRefCounts[co]++
            }
            val revCondStart = IntArray(condCount + 1)
            for (c in 0 until condCount) revCondStart[c + 1] = revCondStart[c] + condRefCounts[c]
            val revCondActions = IntArray(revCondStart[condCount])
            val revCondCursor = revCondStart.copyOf()
            for (a in 0 until actions.size) {
                val cc = actions.clickConditionIndices[a]
                if (cc in 0 until condCount) revCondActions[revCondCursor[cc]++] = a
                val co = actions.counterConditionIndices[a]
                if (co in 0 until condCount && co != cc) revCondActions[revCondCursor[co]++] = a
            }

            // Deduplicated image asset counts
            val assetCounts = LinkedHashMap<Int, Int>()
            val imgCondOrdinal = ConditionType.ON_IMAGE_DETECTED.ordinal.toByte()
            for (c in 0 until condCount) {
                if (conditions.typeOrdinals[c] == imgCondOrdinal) {
                    val pathId = conditions.imagePathIds[c]
                    if (pathId != NO_STRING) {
                        assetCounts[pathId] = (assetCounts[pathId] ?: 0) + 1
                    }
                }
            }
            val uniquePaths = IntArray(assetCounts.size)
            val pathRefCounts = IntArray(assetCounts.size)
            var idx = 0
            for ((pathId, count) in assetCounts) {
                uniquePaths[idx] = pathId
                pathRefCounts[idx] = count
                idx++
            }

            return RuntimeGraphIndex(
                screenEventOrder = screenOrder,
                triggerEventOrder = triggerOrder,
                reverseToggleStart = revToggleStart,
                reverseToggleActions = revToggleActions,
                reverseCondStart = revCondStart,
                reverseCondActions = revCondActions,
                uniqueImagePathIds = uniquePaths,
                imagePathRefCounts = pathRefCounts,
            )
        }

        private fun sortIndicesByPriority(indices: IntArray, priorities: IntArray) {
            // Fast check if already sorted
            var sorted = true
            for (i in 1 until indices.size) {
                if (priorities[indices[i]] < priorities[indices[i - 1]]) {
                    sorted = false
                    break
                }
            }
            if (sorted) return
            // Simple insertion sort (or merge sort for huge graphs) — keep O(n log n) safe for pathological scenarios
            val boxed = indices.toTypedArray()
            Arrays.sort(boxed) { a, b -> priorities[a].compareTo(priorities[b]) }
            for (i in indices.indices) indices[i] = boxed[i]
        }
    }
}

/**
 * Immutable, versioned, dense-ID compiled scenario graph snapshot.
 * Edits produce a new snapshot reusing untouched primitive arrays & string pools via structural sharing.
 */
class CompiledScenarioSnapshot(
    val scenarioId: Long,
    val version: Long,
    val nameId: Int,
    val detectionQuality: Int,
    val computeRate: Double,
    val randomize: Boolean,
    val keepScreenOn: Boolean,
    val lastStartTimestampMs: Long,
    val startCount: Long,
    val strings: StringPool,
    val folders: CompiledFolders,
    val counters: CompiledCounters,
    val events: CompiledEvents,
    val conditions: CompiledConditions,
    val actions: CompiledActions,
    val intentExtras: CompiledIntentExtras,
    val eventToggles: CompiledEventToggles,
    val splitItems: CompiledSplitItems,
    @Volatile private var cachedRuntimeIndex: RuntimeGraphIndex? = null,
) {
    val name: String get() = strings.get(nameId)

    val runtimeIndex: RuntimeGraphIndex
        get() = cachedRuntimeIndex ?: RuntimeGraphIndex.build(events, conditions, actions, eventToggles).also {
            cachedRuntimeIndex = it
        }

    fun uniqueImagePaths(): List<String> {
        val ids = runtimeIndex.uniqueImagePathIds
        if (ids.isEmpty()) return emptyList()
        val out = ArrayList<String>(ids.size)
        for (id in ids) out.add(strings.get(id))
        return out
    }

    fun imagePathRefCounts(): Map<String, Int> {
        val idx = runtimeIndex
        val map = LinkedHashMap<String, Int>(idx.uniqueImagePathIds.size)
        for (i in idx.uniqueImagePathIds.indices) {
            map[strings.get(idx.uniqueImagePathIds[i])] = idx.imagePathRefCounts[i]
        }
        return map
    }

    fun buildSummaryHeader(): ScenarioSummaryHeader {
        val idx = runtimeIndex
        var firstScreenEventId = -1L
        var firstScreenEventName: String? = null
        var hasFirstCond = false
        var firstPath: String? = null
        var fl = 0; var ft = 0; var fr = 0; var fb = 0

        if (idx.screenEventOrder.isNotEmpty()) {
            val e = idx.screenEventOrder[0]
            firstScreenEventId = events.dbIds[e]
            firstScreenEventName = strings.get(events.nameIds[e])
            val cStart = events.conditionStart[e]
            val cEnd = events.conditionStart[e + 1]
            if (cEnd > cStart) {
                // Find lowest priority condition
                var best = cStart
                for (c in cStart + 1 until cEnd) {
                    if (conditions.priorities[c] < conditions.priorities[best]) best = c
                }
                hasFirstCond = true
                firstPath = strings.getOrNull(conditions.imagePathIds[best])
                if (conditions.type(best) == ConditionType.ON_IMAGE_DETECTED) {
                    val pr = conditions.payloadReader(best)
                    fl = pr.readNullableInt() ?: 0
                    ft = pr.readNullableInt() ?: 0
                    fr = pr.readNullableInt() ?: 0
                    fb = pr.readNullableInt() ?: 0
                }
            }
        }

        return ScenarioSummaryHeader(
            scenarioId = scenarioId,
            version = version,
            name = name,
            detectionQuality = detectionQuality,
            computeRate = computeRate,
            randomize = randomize,
            keepScreenOn = keepScreenOn,
            eventCount = events.size,
            screenEventCount = idx.screenEventOrder.size,
            triggerEventCount = idx.triggerEventOrder.size,
            conditionCount = conditions.size,
            actionCount = actions.size,
            uniqueImageAssetCount = idx.uniqueImagePathIds.size,
            folderCount = folders.size,
            firstScreenEventId = firstScreenEventId,
            firstScreenEventName = firstScreenEventName,
            firstScreenConditionPath = firstPath,
            firstScreenConditionAreaLeft = fl,
            firstScreenConditionAreaTop = ft,
            firstScreenConditionAreaRight = fr,
            firstScreenConditionAreaBottom = fb,
            hasFirstScreenCondition = hasFirstCond,
            lastStartTimestampMs = lastStartTimestampMs,
            startCount = startCount,
        )
    }

    /**
     * Structural-sharing metadata patch: reuses EVERY event, condition, action, extra, toggle,
     * split item, counter, folder, and runtime index array by reference!
     */
    fun withMetadata(
        newScenarioId: Long = scenarioId,
        newName: String? = null,
        newDetectionQuality: Int = detectionQuality,
        newComputeRate: Double = computeRate,
        newRandomize: Boolean = randomize,
        newKeepScreenOn: Boolean = keepScreenOn,
        newLastStartMs: Long = lastStartTimestampMs,
        newStartCount: Long = startCount,
        nextVersion: Long = version + 1,
    ): CompiledScenarioSnapshot {
        val newStrings: StringPool
        val newNameId: Int
        if (newName == null || newName == name) {
            newStrings = strings
            newNameId = nameId
        } else {
            val sb = strings.toBuilder()
            newNameId = sb.intern(newName)
            newStrings = sb.build()
        }
        return CompiledScenarioSnapshot(
            scenarioId = newScenarioId,
            version = nextVersion,
            nameId = newNameId,
            detectionQuality = newDetectionQuality,
            computeRate = newComputeRate,
            randomize = newRandomize,
            keepScreenOn = newKeepScreenOn,
            lastStartTimestampMs = newLastStartMs,
            startCount = newStartCount,
            strings = newStrings,
            folders = folders,
            counters = counters,
            events = events,
            conditions = conditions,
            actions = actions,
            intentExtras = intentExtras,
            eventToggles = eventToggles,
            splitItems = splitItems,
            cachedRuntimeIndex = cachedRuntimeIndex,
        )
    }

    /**
     * Encode to the compact binary CSG-v1 format with CRC32 integrity protection.
     * Layout:
     *   [0..4)   magic "CSG1"
     *   [4..8)   version (u32 LE)
     *   [8..12)  flags (u32 LE)
     *   [12..16) crc32 over [40..end)
     *   [16..20) eventCount
     *   [20..24) conditionCount
     *   [24..28) actionCount
     *   [28..32) stringCount
     *   [32..36) stringPoolOffset (for lazy opening)
     *   [36..40) payloadEndOffset
     *   [40..)   body sections
     */
    fun encode(): ByteArray {
        val estSize = 128 + events.size * 24 + conditions.size * 20 + actions.size * 28 +
            conditions.payloadBytes.size + actions.payloadBytes.size +
            splitItems.payloadBytes.size + strings.rawBytes().size
        val w = CsgWriter(estSize)

        // Fixed 40-byte header
        w.writeIntLE(CSG_MAGIC)
        w.writeIntLE(CSG_VERSION)
        w.writeIntLE(0) // flags
        w.writeIntLE(0) // crc32 placeholder at offset 12
        w.writeIntLE(events.size)
        w.writeIntLE(conditions.size)
        w.writeIntLE(actions.size)
        w.writeIntLE(strings.size)
        w.writeIntLE(0) // stringPoolOffset placeholder at offset 32
        w.writeIntLE(0) // totalSize placeholder at offset 36

        val bodyStart = w.size // 40

        // Scenario metadata
        w.writeSignedVarLong(scenarioId)
        w.writeVarLong(version)
        w.writeSignedVarInt(nameId)
        w.writeSignedVarInt(detectionQuality)
        w.writeDoubleLE(computeRate)
        w.writeBoolean(randomize)
        w.writeBoolean(keepScreenOn)
        w.writeSignedVarLong(lastStartTimestampMs)
        w.writeSignedVarLong(startCount)

        // String pool offset recorded so lazy readers can jump directly to metadata/strings
        val stringPoolOffset = w.size
        w.setIntLE(32, stringPoolOffset)
        strings.writeTo(w)

        // Folders
        w.writeIntArray(folders.nameIds)
        w.writeIntArray(folders.eventIndices)

        // Counters
        w.writeIntArray(counters.nameIds)
        w.writeVarInt(counters.startingValues.size)
        for (v in counters.startingValues) w.writeDoubleLE(v)

        // Events SoA + CSR
        w.writeLongArray(events.dbIds)
        w.writeIntArray(events.nameIds)
        w.writeIntArray(events.operators)
        w.writeIntArray(events.priorities)
        w.writeRawByteArray(events.typeOrdinals)
        w.writeRawByteArray(events.flags)
        w.writeLongArray(events.cooldownMs)
        w.writeIntArray(events.folderNameIds)
        w.writeIntArray(events.conditionStart)
        w.writeIntArray(events.actionStart)

        // Conditions SoA + type-discriminated payload stream
        w.writeLongArray(conditions.dbIds)
        w.writeIntArray(conditions.eventIndices)
        w.writeIntArray(conditions.nameIds)
        w.writeRawByteArray(conditions.typeOrdinals)
        w.writeIntArray(conditions.priorities)
        w.writeRawByteArray(conditions.shouldBeDetectedFlags)
        w.writeVarInt(conditions.computeRates.size)
        for (v in conditions.computeRates) w.writeDoubleLE(v)
        w.writeIntArray(conditions.imagePathIds)
        w.writeIntArray(conditions.payloadOffsets)
        w.writeRawByteArray(conditions.payloadBytes)

        // Actions SoA + CSR + type-discriminated payload stream
        w.writeLongArray(actions.dbIds)
        w.writeIntArray(actions.eventIndices)
        w.writeIntArray(actions.priorities)
        w.writeIntArray(actions.nameIds)
        w.writeRawByteArray(actions.typeOrdinals)
        w.writeIntArray(actions.clickConditionIndices)
        w.writeLongArray(actions.clickConditionDbIds)
        w.writeIntArray(actions.counterConditionIndices)
        w.writeLongArray(actions.counterConditionDbIds)
        w.writeIntArray(actions.extraStart)
        w.writeIntArray(actions.toggleStart)
        w.writeIntArray(actions.splitStart)
        w.writeIntArray(actions.payloadOffsets)
        w.writeRawByteArray(actions.payloadBytes)

        // Intent extras
        w.writeLongArray(intentExtras.dbIds)
        w.writeRawByteArray(intentExtras.typeOrdinals)
        w.writeIntArray(intentExtras.keyIds)
        w.writeIntArray(intentExtras.valueIds)

        // Event toggles
        w.writeLongArray(eventToggles.dbIds)
        w.writeRawByteArray(eventToggles.typeOrdinals)
        w.writeIntArray(eventToggles.targetEventIndices)
        w.writeLongArray(eventToggles.targetEventDbIds)

        // Split action items
        w.writeLongArray(splitItems.dbIds)
        w.writeIntArray(splitItems.priorities)
        w.writeIntArray(splitItems.nameIds)
        w.writeRawByteArray(splitItems.typeOrdinals)
        w.writeIntArray(splitItems.clickConditionIndices)
        w.writeLongArray(splitItems.clickConditionDbIds)
        w.writeIntArray(splitItems.payloadOffsets)
        w.writeRawByteArray(splitItems.payloadBytes)

        val totalSize = w.size
        w.setIntLE(36, totalSize)
        val crc = w.crc32(bodyStart, totalSize)
        w.setIntLE(12, crc)
        return w.toByteArray()
    }

    companion object {
        fun validateHeader(bytes: ByteArray): CsgHeaderInfo {
            if (bytes.size < CSG_HEADER_SIZE) {
                throw CsgCorruptException("CSG blob too short: ${bytes.size} bytes")
            }
            val r = CsgReader(bytes)
            val magic = r.readIntLE()
            if (magic != CSG_MAGIC) {
                throw CsgCorruptException("Invalid CSG magic: 0x${magic.toString(16)}")
            }
            val version = r.readIntLE()
            if (version != CSG_VERSION) {
                throw CsgCorruptException("Unsupported CSG version: $version")
            }
            val flags = r.readIntLE()
            val crc32 = r.readIntLE()
            val eventCount = r.readIntLE()
            val conditionCount = r.readIntLE()
            val actionCount = r.readIntLE()
            val stringCount = r.readIntLE()
            val stringPoolOffset = r.readIntLE()
            val totalSize = r.readIntLE()
            if (totalSize != bytes.size) {
                throw CsgCorruptException("CSG size mismatch: header=$totalSize actual=${bytes.size}")
            }
            return CsgHeaderInfo(
                version = version,
                flags = flags,
                crc32 = crc32,
                eventCount = eventCount,
                conditionCount = conditionCount,
                actionCount = actionCount,
                stringCount = stringCount,
                stringPoolOffset = stringPoolOffset,
                totalSize = totalSize,
            )
        }

        fun decode(bytes: ByteArray, verifyCrc: Boolean = true): CompiledScenarioSnapshot {
            val header = validateHeader(bytes)
            if (verifyCrc) {
                val actualCrc = computeCrc32(bytes, CSG_HEADER_SIZE, bytes.size - CSG_HEADER_SIZE)
                if (actualCrc != header.crc32) {
                    throw CsgCorruptException(
                        "CSG CRC mismatch: expected=0x${header.crc32.toString(16)} actual=0x${actualCrc.toString(16)}"
                    )
                }
            }
            val r = CsgReader(bytes, CSG_HEADER_SIZE, bytes.size)
            val scenarioId = r.readSignedVarLong()
            val version = r.readVarLong()
            val nameId = r.readSignedVarInt()
            val detectionQuality = r.readSignedVarInt()
            val computeRate = r.readDoubleLE()
            val randomize = r.readBoolean()
            val keepScreenOn = r.readBoolean()
            val lastStartMs = r.readSignedVarLong()
            val startCount = r.readSignedVarLong()

            if (r.position != header.stringPoolOffset) {
                throw CsgCorruptException("CSG string pool offset mismatch: ${r.position} != ${header.stringPoolOffset}")
            }
            val strings = StringPool.readFrom(r)

            val folders = CompiledFolders(r.readIntArray(), r.readIntArray())

            val counterNames = r.readIntArray()
            val counterValCount = r.readVarInt()
            val counterValues = DoubleArray(counterValCount) { r.readDoubleLE() }
            val counters = CompiledCounters(counterNames, counterValues)

            val events = CompiledEvents(
                dbIds = r.readLongArray(),
                nameIds = r.readIntArray(),
                operators = r.readIntArray(),
                priorities = r.readIntArray(),
                typeOrdinals = r.readRawByteArray(),
                flags = r.readRawByteArray(),
                cooldownMs = r.readLongArray(),
                folderNameIds = r.readIntArray(),
                conditionStart = r.readIntArray(),
                actionStart = r.readIntArray(),
            )

            val condDbIds = r.readLongArray()
            val condEventIdx = r.readIntArray()
            val condNameIds = r.readIntArray()
            val condTypes = r.readRawByteArray()
            val condPriorities = r.readIntArray()
            val condShouldDetect = r.readRawByteArray()
            val condRateCount = r.readVarInt()
            val condRates = DoubleArray(condRateCount) { r.readDoubleLE() }
            val condImgPathIds = r.readIntArray()
            val condPayloadOffsets = r.readIntArray()
            val condPayloadBytes = r.readRawByteArray()
            val conditions = CompiledConditions(
                dbIds = condDbIds,
                eventIndices = condEventIdx,
                nameIds = condNameIds,
                typeOrdinals = condTypes,
                priorities = condPriorities,
                shouldBeDetectedFlags = condShouldDetect,
                computeRates = condRates,
                imagePathIds = condImgPathIds,
                payloadBytes = condPayloadBytes,
                payloadOffsets = condPayloadOffsets,
            )

            val actions = CompiledActions(
                dbIds = r.readLongArray(),
                eventIndices = r.readIntArray(),
                priorities = r.readIntArray(),
                nameIds = r.readIntArray(),
                typeOrdinals = r.readRawByteArray(),
                clickConditionIndices = r.readIntArray(),
                clickConditionDbIds = r.readLongArray(),
                counterConditionIndices = r.readIntArray(),
                counterConditionDbIds = r.readLongArray(),
                extraStart = r.readIntArray(),
                toggleStart = r.readIntArray(),
                splitStart = r.readIntArray(),
                payloadOffsets = r.readIntArray(),
                payloadBytes = r.readRawByteArray(),
            )

            val intentExtras = CompiledIntentExtras(
                dbIds = r.readLongArray(),
                typeOrdinals = r.readRawByteArray(),
                keyIds = r.readIntArray(),
                valueIds = r.readIntArray(),
            )

            val eventToggles = CompiledEventToggles(
                dbIds = r.readLongArray(),
                typeOrdinals = r.readRawByteArray(),
                targetEventIndices = r.readIntArray(),
                targetEventDbIds = r.readLongArray(),
            )

            val splitItems = CompiledSplitItems(
                dbIds = r.readLongArray(),
                priorities = r.readIntArray(),
                nameIds = r.readIntArray(),
                typeOrdinals = r.readRawByteArray(),
                clickConditionIndices = r.readIntArray(),
                clickConditionDbIds = r.readLongArray(),
                payloadOffsets = r.readIntArray(),
                payloadBytes = r.readRawByteArray(),
            )

            if (r.remaining != 0) {
                throw CsgCorruptException("Trailing bytes in CSG snapshot: ${r.remaining}")
            }

            return CompiledScenarioSnapshot(
                scenarioId = scenarioId,
                version = version,
                nameId = nameId,
                detectionQuality = detectionQuality,
                computeRate = computeRate,
                randomize = randomize,
                keepScreenOn = keepScreenOn,
                lastStartTimestampMs = lastStartMs,
                startCount = startCount,
                strings = strings,
                folders = folders,
                counters = counters,
                events = events,
                conditions = conditions,
                actions = actions,
                intentExtras = intentExtras,
                eventToggles = eventToggles,
                splitItems = splitItems,
            )
        }
    }
}

data class CsgHeaderInfo(
    val version: Int,
    val flags: Int,
    val crc32: Int,
    val eventCount: Int,
    val conditionCount: Int,
    val actionCount: Int,
    val stringCount: Int,
    val stringPoolOffset: Int,
    val totalSize: Int,
)

/**
 * The summary and materialized graph always describe the same logical revision. If the graph
 * has not been read yet and that revision is gone, the supplier reports a conflict.
 */
class LazyScenarioHandle internal constructor(
    val summary: ScenarioSummaryHeader,
    val revision: ScenarioRevision,
    private val snapshotSupplier: () -> CompiledScenarioSnapshot,
) {
    @Volatile
    private var materialized: CompiledScenarioSnapshot? = null

    val isMaterialized: Boolean get() = materialized != null

    fun snapshot(): CompiledScenarioSnapshot {
        materialized?.let { return it }
        synchronized(this) {
            materialized?.let { return it }
            return snapshotSupplier().also { materialized = it }
        }
    }
}

// --- Shared compact encoding helpers for complex nested value objects ---

internal fun CsgWriter.writeSwipePath(path: SwipePath?) {
    if (path == null) {
        writeBoolean(false)
        return
    }
    writeBoolean(true)
    writeVarInt(path.nodes.size)
    for (node in path.nodes) {
        writeFloatLE(node.position.x)
        writeFloatLE(node.position.y)
        val cIn = node.controlIn
        if (cIn == null) writeBoolean(false) else {
            writeBoolean(true)
            writeFloatLE(cIn.x)
            writeFloatLE(cIn.y)
        }
        val cOut = node.controlOut
        if (cOut == null) writeBoolean(false) else {
            writeBoolean(true)
            writeFloatLE(cOut.x)
            writeFloatLE(cOut.y)
        }
    }
}

internal fun CsgReader.readSwipePath(): SwipePath? {
    if (!readBoolean()) return null
    val count = readVarInt()
    val nodes = ArrayList<SwipeNode>(count)
    for (i in 0 until count) {
        val pos = SwipePoint(readFloatLE(), readFloatLE())
        val cIn = if (readBoolean()) SwipePoint(readFloatLE(), readFloatLE()) else null
        val cOut = if (readBoolean()) SwipePoint(readFloatLE(), readFloatLE()) else null
        nodes.add(SwipeNode(pos, cIn, cOut))
    }
    return SwipePath(nodes)
}

internal fun CsgWriter.writePositionCounters(pc: PositionCountersEntity?, pool: StringPoolBuilder) {
    if (pc == null) {
        writeBoolean(false)
        return
    }
    writeBoolean(true)
    writeSignedVarInt(pool.internOrNull(pc.x))
    writeSignedVarInt(pool.internOrNull(pc.y))
}

internal fun CsgReader.readPositionCounters(pool: StringPool): PositionCountersEntity? {
    if (!readBoolean()) return null
    val x = pool.getOrNull(readSignedVarInt())
    val y = pool.getOrNull(readSignedVarInt())
    return PositionCountersEntity(x, y)
}

internal fun CsgWriter.writeNullableEnumOrdinal(value: Enum<*>?) {
    if (value == null) writeByte(0) else writeByte(value.ordinal + 1)
}

internal inline fun <reified T : Enum<T>> CsgReader.readNullableEnum(entries: Array<T>): T? {
    val b = readByte()
    if (b == 0) return null
    val idx = b - 1
    if (idx < 0 || idx >= entries.size) throw CsgCorruptException("Invalid enum ordinal $idx for ${T::class.simpleName}")
    return entries[idx]
}

internal val COUNTER_COMPARISON_OPS = CounterComparisonOperation.entries.toTypedArray()
internal val COUNTER_OP_VALUE_TYPES = CounterOperationValueType.entries.toTypedArray()
internal val NUMBER_FORMAT_TYPES = NumberFormatType.entries.toTypedArray()
internal val CLICK_POSITION_TYPES = ClickPositionType.entries.toTypedArray()
internal val EVENT_TOGGLE_TYPES = EventToggleType.entries.toTypedArray()
internal val CHANGE_COUNTER_OPS = ChangeCounterOperationType.entries.toTypedArray()
internal val COUNTER_POS_TYPES = CounterOperationConditionPositionType.entries.toTypedArray()
internal val SYSTEM_ACTION_TYPES = SystemActionType.entries.toTypedArray()
