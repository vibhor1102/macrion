package io.github.vibhor1102.macrion.core.processing.tests

import io.github.vibhor1102.macrion.core.detection.*

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class TileWaveRuntimeTest {

    @Test
    fun baselineIsDefaultMode() {
        val dummyDetector = object : ImageDetector {
            override fun init() {}
            override fun loadTextDetectionModels(detectionModelPath: String, recognitionModels: Map<String, String>) = false
            override fun setScreenBitmap(screenBitmap: android.graphics.Bitmap, metadata: String) {}
            override fun detectImage(
                conditionBitmap: android.graphics.Bitmap,
                conditionWidth: Int,
                conditionHeight: Int,
                detectionArea: android.graphics.Rect,
                threshold: Int,
            ) = DetectionResult()
            override fun detectColor(conditionColor: Int, detectionArea: android.graphics.Rect, threshold: Int) = DetectionResult()
            override fun detectText(conditionText: String, recognitionModelId: String, detectionArea: android.graphics.Rect, threshold: Int) = DetectionResult()
            override fun detectNumber(detectionArea: android.graphics.Rect, threshold: Int, numberFormatType: NumberFormatType) = DetectionResult()
            override fun releaseScreenBitmap(screenBitmap: android.graphics.Bitmap) {}
            override fun close() {}
        }
        assertEquals(TileWaveRuntimeMode.BASELINE, dummyDetector.getTileWaveMode())
        assertEquals(0, TileWaveRuntimeMode.BASELINE.nativeValue)
    }

    @Test
    fun contractClassifierConservativelyPromotesToFullMetadata() {
        assertEquals(
            TileWaveSlotContract.DECISION_ONLY,
            TileWaveContractClassifier.classify(
                type = TileWaveQueryType.COLOR,
                observesPosition = false,
                observesSize = false,
                observesConfidenceOrDiff = false,
                observesParsedNumber = false,
                hasDebugListener = false,
            ),
        )
        assertEquals(
            TileWaveSlotContract.FULL_METADATA,
            TileWaveContractClassifier.classify(
                type = TileWaveQueryType.COLOR,
                observesPosition = false,
                observesSize = false,
                observesConfidenceOrDiff = true,
                observesParsedNumber = false,
                hasDebugListener = false,
            ),
        )
        assertEquals(
            TileWaveSlotContract.FULL_METADATA,
            TileWaveContractClassifier.classify(
                type = TileWaveQueryType.IMAGE,
                observesPosition = true,
                observesSize = false,
                observesConfidenceOrDiff = false,
                observesParsedNumber = false,
                hasDebugListener = false,
            ),
        )
        assertEquals(
            TileWaveSlotContract.FULL_METADATA,
            TileWaveContractClassifier.classify(
                type = TileWaveQueryType.NUMBER,
                observesPosition = false,
                observesSize = false,
                observesConfidenceOrDiff = false,
                observesParsedNumber = true,
                hasDebugListener = false,
            ),
        )
        assertEquals(
            TileWaveSlotContract.FULL_METADATA,
            TileWaveContractClassifier.classify(
                type = TileWaveQueryType.COLOR,
                observesPosition = false,
                observesSize = false,
                observesConfidenceOrDiff = false,
                observesParsedNumber = false,
                hasDebugListener = true,
            ),
        )
    }

    @Test
    fun plannerDeduplicatesIdenticalQueriesAndIsolatesContracts() {
        val qColorFull = TileWaveQuerySpec(
            type = TileWaveQueryType.COLOR,
            targetKey = "rgb:ff0000",
            targetDigest = 0xFF0000L,
            roiLeft = 10,
            roiTop = 20,
            roiWidth = 100,
            roiHeight = 100,
            threshold = 10,
            contract = TileWaveSlotContract.FULL_METADATA,
        )
        val qColorFullDup = qColorFull.copy()
        val qColorDecision = qColorFull.copy(contract = TileWaveSlotContract.DECISION_ONLY)

        val plan = TileWaveBatchPlanner.plan(
            queries = listOf(qColorFull, qColorFullDup, qColorDecision),
            events = listOf(
                TileWaveEventSpec(isAnd = true, conditions = listOf(TileWaveConditionRef(0), TileWaveConditionRef(1, negated = true))),
                TileWaveEventSpec(isAnd = false, conditions = listOf(TileWaveConditionRef(2))),
            ),
            mode = TileWaveRuntimeMode.DECISION_ONLY,
        )

        assertEquals(1, plan.deduplicatedCount)
        assertEquals(2, plan.canonicalQueries.size)
        assertEquals(plan.originalToCanonical[0], plan.originalToCanonical[1])
        assertNotEquals(plan.originalToCanonical[0], plan.originalToCanonical[2])

        // EXACT_FULL must promote DECISION_ONLY back to FULL_METADATA so all 3 collapse safely.
        val exactPlan = TileWaveBatchPlanner.plan(
            queries = listOf(qColorFull, qColorFullDup, qColorDecision),
            events = emptyList(),
            mode = TileWaveRuntimeMode.EXACT_FULL,
        )
        assertEquals(2, exactPlan.deduplicatedCount)
        assertEquals(1, exactPlan.canonicalQueries.size)
        assertEquals(TileWaveSlotContract.FULL_METADATA, exactPlan.canonicalQueries[0].contract)
    }
}
