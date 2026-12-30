package io.github.vibhor1102.macrion.core.detection

/**
 * Execution modes for the opt-in Macrion Tile-Wave Runtime (MTWR).
 *
 * Strictly default-OFF: [BASELINE] preserves original untouched detection paths with zero arena allocation.
 */
enum class TileWaveRuntimeMode(val nativeValue: Int) {
    /** Untouched original baseline pipeline (default). */
    BASELINE(0),

    /** Full metadata exactness across dirty-tile caching, exact RGB tile sums, exact HSV verifier, and CSE waves. */
    EXACT_FULL(1),

    /** Exact boolean decision with opt-in lower-bound early exit for decision-only slots. */
    DECISION_ONLY(2),

    /** Opt-in approximate fast vision/OCR mode (FastTextLineProposer + packed dynamic SVTR). */
    APPROX_FAST_VISION(3),
}

enum class TileWaveQueryType(val nativeValue: Int) {
    COLOR(0),
    IMAGE(1),
    TEXT(2),
    NUMBER(3),
}

/**
 * Consumer contract indicating whether downstream logic observes only the boolean decision
 * or full result metadata (position, size, confidence, color diff, or parsed number).
 */
enum class TileWaveSlotContract {
    FULL_METADATA,
    DECISION_ONLY,
}

data class TileWaveQuerySpec(
    val type: TileWaveQueryType,
    val targetKey: String,
    val targetDigest: Long,
    val roiLeft: Int,
    val roiTop: Int,
    val roiWidth: Int,
    val roiHeight: Int,
    val threshold: Int,
    val targetWidth: Int = 0,
    val targetHeight: Int = 0,
    val marginPx: Int = if (type == TileWaveQueryType.TEXT || type == TileWaveQueryType.NUMBER) 2 else 0,
    val contract: TileWaveSlotContract = TileWaveSlotContract.FULL_METADATA,
)

data class TileWaveConditionRef(
    val queryIndex: Int,
    val negated: Boolean = false,
)

data class TileWaveEventSpec(
    val isAnd: Boolean,
    val conditions: List<TileWaveConditionRef>,
    val requireAllConditions: Boolean = false,
)

enum class TileWaveEventState(val nativeValue: Int) {
    UNDECIDED(0),
    MATCHED(1),
    REJECTED(2),
}

data class TileWaveQueryResult(
    val valid: Boolean,
    val detected: Boolean,
    val confidence: Double,
    val diff: Double,
    val centerX: Int,
    val centerY: Int,
    val width: Int,
    val height: Int,
    val parsedNumber: Double?,
)

data class TileWaveBatchResult(
    val eventStates: List<TileWaveEventState>,
    val queryResults: List<TileWaveQueryResult>,
)

/**
 * Conservative contract classifier that never silently downgrades metadata exactness.
 * Any consumer observing position, size, confidence, diff, parsed number, or debug listeners
 * promotes the slot to [TileWaveSlotContract.FULL_METADATA].
 */
object TileWaveContractClassifier {

    fun classify(
        type: TileWaveQueryType,
        observesPosition: Boolean,
        observesSize: Boolean,
        observesConfidenceOrDiff: Boolean,
        observesParsedNumber: Boolean,
        hasDebugListener: Boolean,
    ): TileWaveSlotContract {
        if (hasDebugListener || observesPosition || observesSize || observesConfidenceOrDiff) {
            return TileWaveSlotContract.FULL_METADATA
        }
        if (type == TileWaveQueryType.NUMBER && observesParsedNumber) {
            return TileWaveSlotContract.FULL_METADATA
        }
        return TileWaveSlotContract.DECISION_ONLY
    }
}

/**
 * Canonical CSE planner that deduplicates identical queries across events while keeping
 * contract isolation (a FULL_METADATA query never aliases a DECISION_ONLY slot).
 */
object TileWaveBatchPlanner {

    data class PlannedBatch(
        val canonicalQueries: List<TileWaveQuerySpec>,
        val originalToCanonical: IntArray,
        val canonicalEvents: List<TileWaveEventSpec>,
        val deduplicatedCount: Int,
    )

    private data class CanonicalKey(
        val type: TileWaveQueryType,
        val targetKey: String,
        val targetDigest: Long,
        val roiLeft: Int,
        val roiTop: Int,
        val roiWidth: Int,
        val roiHeight: Int,
        val threshold: Int,
        val targetWidth: Int,
        val targetHeight: Int,
        val marginPx: Int,
        val contract: TileWaveSlotContract,
    )

    fun plan(
        queries: List<TileWaveQuerySpec>,
        events: List<TileWaveEventSpec>,
        mode: TileWaveRuntimeMode,
    ): PlannedBatch {
        val keyToIndex = LinkedHashMap<CanonicalKey, Int>(queries.size)
        val canonicalQueries = ArrayList<TileWaveQuerySpec>(queries.size)
        val originalToCanonical = IntArray(queries.size)
        var deduplicated = 0

        for (i in queries.indices) {
            val raw = queries[i]
            val effectiveContract = if (mode == TileWaveRuntimeMode.EXACT_FULL || mode == TileWaveRuntimeMode.BASELINE) {
                TileWaveSlotContract.FULL_METADATA
            } else {
                raw.contract
            }
            val key = CanonicalKey(
                type = raw.type,
                targetKey = raw.targetKey,
                targetDigest = raw.targetDigest,
                roiLeft = raw.roiLeft,
                roiTop = raw.roiTop,
                roiWidth = raw.roiWidth,
                roiHeight = raw.roiHeight,
                threshold = raw.threshold,
                targetWidth = raw.targetWidth,
                targetHeight = raw.targetHeight,
                marginPx = raw.marginPx,
                contract = effectiveContract,
            )
            val existing = keyToIndex[key]
            if (existing != null) {
                originalToCanonical[i] = existing
                deduplicated++
            } else {
                val idx = canonicalQueries.size
                keyToIndex[key] = idx
                canonicalQueries.add(raw.copy(contract = effectiveContract))
                originalToCanonical[i] = idx
            }
        }

        val canonicalEvents = events.map { ev ->
            ev.copy(
                conditions = ev.conditions.map { ref ->
                    ref.copy(queryIndex = originalToCanonical[ref.queryIndex])
                },
            )
        }

        return PlannedBatch(
            canonicalQueries = canonicalQueries,
            originalToCanonical = originalToCanonical,
            canonicalEvents = canonicalEvents,
            deduplicatedCount = deduplicated,
        )
    }
}
