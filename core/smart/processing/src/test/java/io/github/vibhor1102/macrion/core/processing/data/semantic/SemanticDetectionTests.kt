package io.github.vibhor1102.macrion.core.processing.data.semantic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Point
import android.graphics.Rect
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.EXACT
import io.github.vibhor1102.macrion.core.domain.model.action.Pause
import io.github.vibhor1102.macrion.core.domain.model.condition.NumberFormatType
import io.github.vibhor1102.macrion.core.domain.model.condition.OCRAlphabet
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.condition.TriggerCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.ComparisonOperation
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
import io.github.vibhor1102.macrion.core.processing.data.processor.ScenarioProcessor
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScalingManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class SemanticDetectionTests {

    private fun textCondition(
        id: Long = 1L,
        eventId: Long = 10L,
        text: String = "Confirm",
        area: Rect = Rect(0, 0, 1080, 2400),
        threshold: Int = 10,
        shouldBeDetected: Boolean = true,
    ) = ScreenCondition.Text(
        id = Identifier(databaseId = id),
        eventId = Identifier(databaseId = eventId),
        name = "TextCond",
        threshold = threshold,
        shouldBeDetected = shouldBeDetected,
        priority = 0,
        text = text,
        detectionArea = area,
        alphabet = OCRAlphabet.LATIN,
    )

    private fun numberCondition(
        id: Long = 2L,
        eventId: Long = 10L,
        area: Rect = Rect(0, 0, 1080, 2400),
        op: ComparisonOperation = ComparisonOperation.GREATER_OR_EQUALS,
        target: Double = 100.0,
        format: NumberFormatType = NumberFormatType.AUTO,
    ) = ScreenCondition.Number(
        id = Identifier(databaseId = id),
        eventId = Identifier(databaseId = eventId),
        name = "NumCond",
        threshold = 10,
        shouldBeDetected = true,
        priority = 0,
        detectionArea = area,
        comparisonOperation = op,
        counterValue = CounterOperationValue.Number(target),
        numberFormatType = format,
    )

    private fun imageCondition(id: Long = 3L, eventId: Long = 10L) = ScreenCondition.Image(
        id = Identifier(databaseId = id),
        eventId = Identifier(databaseId = eventId),
        name = "ImgCond",
        threshold = 5,
        shouldBeDetected = true,
        priority = 0,
        path = "/tmp/sample.png",
        area = Rect(0, 0, 100, 100),
        detectionType = EXACT,
    )

    private fun colorCondition(id: Long = 4L, eventId: Long = 10L) = ScreenCondition.Color(
        id = Identifier(databaseId = id),
        eventId = Identifier(databaseId = eventId),
        name = "ColorCond",
        threshold = 5,
        shouldBeDetected = true,
        priority = 0,
        color = 0xFF00FF00.toInt(),
        detectionArea = Rect(10, 10, 50, 50),
    )

    private fun node(
        text: String? = null,
        desc: String? = null,
        left: Int = 100,
        top: Int = 200,
        right: Int = 300,
        bottom: Int = 300,
        windowId: Int = 7,
        visible: Boolean = true,
        clickable: Boolean = true,
        password: Boolean = false,
        sensitive: Boolean = false,
        surface: Boolean = false,
        packageName: String? = "com.example.nativeapp",
    ) = SemanticNode(
        windowId = windowId,
        packageName = packageName,
        className = if (surface) "android.view.SurfaceView" else "android.widget.Button",
        text = text,
        contentDescription = desc,
        left = left,
        top = top,
        right = right,
        bottom = bottom,
        isVisibleToUser = visible,
        isEnabled = true,
        isClickable = clickable,
        isPassword = password,
        isSensitive = sensitive,
        isSurfaceOrCustomView = surface,
    )

    private fun snapshot(
        nodes: List<SemanticNode>,
        windowId: Int = 7,
        capturedAtMs: Long = 1000L,
        geometryRevision: Long = 1L,
        displayWidth: Int = 1080,
        displayHeight: Int = 2400,
        truncated: Boolean = false,
        containsCustomSurface: Boolean = false,
        fallbackReason: SemanticFallbackReason? = null,
    ) = SemanticSnapshot(
        windowId = windowId,
        packageName = "com.example.nativeapp",
        capturedAtElapsedMs = capturedAtMs,
        geometryRevision = geometryRevision,
        displayWidth = displayWidth,
        displayHeight = displayHeight,
        nodes = nodes,
        truncated = truncated,
        containsCustomSurface = containsCustomSurface,
        fallbackReason = fallbackReason,
    )

    private fun screenEvent(
        id: Long = 10L,
        conditions: List<ScreenCondition>,
        cooldownMs: Long = 0L,
        keepDetecting: Boolean = false,
    ) = ScreenEvent(
        id = Identifier(databaseId = id),
        scenarioId = Identifier(databaseId = 1L),
        name = "Event-$id",
        conditionOperator = AND,
        priority = 0,
        conditions = conditions,
        actions = listOf(
            Pause(
                id = Identifier(databaseId = id * 100),
                eventId = Identifier(databaseId = id),
                name = "NoOp",
                priority = 0,
                pauseDuration = 0L,
            )
        ),
        keepDetecting = keepDetecting,
        enabledOnStart = true,
        cooldownMs = cooldownMs,
    )

    @Test
    fun eligibility_defaultOffAndConditionTypes() {
        val textEvt = screenEvent(conditions = listOf(textCondition()))
        val numEvt = screenEvent(conditions = listOf(numberCondition()))
        val imgEvt = screenEvent(conditions = listOf(imageCondition()))
        val colEvt = screenEvent(conditions = listOf(colorCondition()))

        val disabled = SemanticScenarioEligibility.evaluate(listOf(textEvt), isEnabled = false)
        assertFalse(disabled.eligible)
        assertEquals(SemanticFallbackReason.DISABLED, disabled.reason)

        val eligible = SemanticScenarioEligibility.evaluate(listOf(textEvt, numEvt), isEnabled = true)
        assertTrue(eligible.eligible)
        assertNull(eligible.reason)
        assertEquals(1, eligible.textConditionCount)
        assertEquals(1, eligible.numberConditionCount)

        val mixed = SemanticScenarioEligibility.evaluate(listOf(textEvt, imgEvt), isEnabled = true)
        assertFalse(mixed.eligible)
        assertEquals(SemanticFallbackReason.MIXED_CONDITION_UNSUPPORTED, mixed.reason)

        val pixelOnly = SemanticScenarioEligibility.evaluate(listOf(colEvt), isEnabled = true)
        assertFalse(pixelOnly.eligible)
        assertEquals(SemanticFallbackReason.SCENARIO_HAS_PIXEL_CONDITIONS, pixelOnly.reason)
    }

    @Test
    fun matcher_clipsVisibleBoundsAndTagsExplicitSemanticSource() {
        val snap = snapshot(listOf(node(text = "Confirm", left = 980, top = 500, right = 1280, bottom = 600)))
        val result = SemanticMatcher.matchText(snap, textCondition(text = "Confirm"), nowElapsedMs = 1050L, expectedGeometryRevision = 1L)

        assertTrue(result.isDetected)
        assertFalse(result.requiresFallback)
        assertEquals(DetectionSource.NATIVE_SEMANTIC, result.detectionSource)
        // Visible clipped X range is [980, 1080] -> center 1030, NOT unclipped 1130.
        assertEquals(Point(1030, 550), result.position)
        assertEquals(Point(100, 100), result.size)
    }

    @Test
    fun matcher_rejectsStaleGeometryWindowAndCustomSurface() {
        val snap = snapshot(listOf(node(text = "Confirm")), capturedAtMs = 1000L, geometryRevision = 1L)

        val staleTime = SemanticMatcher.matchText(snap, textCondition(), nowElapsedMs = 2000L, expectedGeometryRevision = 1L)
        assertEquals(SemanticFallbackReason.STALE_SNAPSHOT, staleTime.fallbackReason)

        val staleRev = SemanticMatcher.matchText(snap, textCondition(), nowElapsedMs = 1050L, expectedGeometryRevision = 2L)
        assertEquals(SemanticFallbackReason.STALE_SNAPSHOT, staleRev.fallbackReason)

        val windowMismatch = SemanticMatcher.matchText(
            snapshot(listOf(node(text = "Confirm", windowId = 99)), windowId = 7),
            textCondition(),
            nowElapsedMs = 1050L,
            expectedGeometryRevision = 1L,
        )
        assertEquals(SemanticFallbackReason.WINDOW_MISMATCH, windowMismatch.fallbackReason)

        val surface = SemanticMatcher.matchText(
            snapshot(listOf(node(text = "Confirm")), containsCustomSurface = true),
            textCondition(),
            nowElapsedMs = 1050L,
            expectedGeometryRevision = 1L,
        )
        assertEquals(SemanticFallbackReason.GAME_OR_CUSTOM_SURFACE, surface.fallbackReason)
    }

    @Test
    fun matcher_skipsSensitiveHiddenAndSpoofedNodesAndRedactsToString() {
        val secret = "SuperSecretPassword123!"
        val pwNode = node(text = secret, password = true)
        val sensitiveNode = node(text = secret, sensitive = true)
        val hiddenNode = node(text = "Confirm", visible = false)
        val offscreenNode = node(text = "Confirm", left = -500, top = -500, right = -100, bottom = -100)
        val snap = snapshot(listOf(pwNode, sensitiveNode, hiddenNode, offscreenNode))

        val result = SemanticMatcher.matchText(snap, textCondition(text = "Confirm"), nowElapsedMs = 1050L, expectedGeometryRevision = 1L)
        assertFalse(result.isDetected)
        assertEquals(2, result.sensitiveSkipped)
        assertEquals(1, result.spoofedRejected)
        assertFalse(pwNode.toString().contains(secret))
        assertFalse(snap.toString().contains("com.example.nativeapp"))
        assertFalse(result.toString().contains(secret))
    }

    @Test
    fun matcher_refusesAmbiguousDuplicateMatches() {
        val snap = snapshot(
            listOf(
                node(text = "Buy", left = 50, top = 200, right = 250, bottom = 300),
                node(text = "Buy", left = 500, top = 200, right = 700, bottom = 300),
            )
        )
        val result = SemanticMatcher.matchText(snap, textCondition(text = "Buy"), nowElapsedMs = 1050L, expectedGeometryRevision = 1L)
        assertFalse(result.isDetected)
        assertTrue(result.requiresFallback)
        assertEquals(SemanticFallbackReason.AMBIGUOUS_OR_SPOOFED_NODE, result.fallbackReason)
    }

    @Test
    fun matcher_parsesNumbersAlignedWithNativeRules() {
        assertEquals(1234.5, SemanticMatcher.parseSemanticNumber("1,234.5", NumberFormatType.AUTO))
        assertEquals(1234.5, SemanticMatcher.parseSemanticNumber("1.234,5", NumberFormatType.COMMA_DECIMAL))
        assertEquals(12345.0, SemanticMatcher.parseSemanticNumber("12 345", NumberFormatType.AUTO))
        assertNull(SemanticMatcher.parseSemanticNumber("(123)", NumberFormatType.AUTO))
        assertNull(SemanticMatcher.parseSemanticNumber("abc", NumberFormatType.AUTO))
    }

    @Test
    fun eventLoop_coalescesStormWakesOnTimerCooldownBroadcastAndCancelsCleanly() = runTest {
        val nowMs = AtomicLong(1_000L)
        val eventFlow = MutableSharedFlow<SemanticEvent>(extraBufferCapacity = 64)
        var locked = false
        val provider = object : SemanticTreeProvider {
            override val events: Flow<SemanticEvent> = eventFlow
            override fun isKeyguardLocked(): Boolean = locked
            override fun captureSnapshot(
                geometryRevision: Long,
                displayWidth: Int,
                displayHeight: Int,
                budget: SemanticTraversalBudget,
            ) = snapshot(listOf(node(text = "Confirm")), capturedAtMs = nowMs.get(), geometryRevision = geometryRevision)
        }

        val reasons = mutableListOf<SemanticTriggerReason>()
        val fallbackReasons = mutableListOf<SemanticFallbackReason>()
        val evalCount = AtomicInteger(0)
        val runner = SemanticEventLoopRunner(
            treeProvider = provider,
            budget = SemanticTraversalBudget(minEventIntervalMs = 20L),
            nextTimerDeadlineMs = { if (evalCount.get() == 1) nowMs.get() + 10L else null },
            elapsedRealtimeMs = nowMs::get,
            onEvaluate = { reason ->
                reasons.add(reason)
                val count = evalCount.incrementAndGet()
                if (count >= 4) SemanticLoopAction.Stop else SemanticLoopAction.Continue
            },
            onFallbackRequired = { fallbackReasons.add(it) },
        )

        val job = launch { runner.run() }
        withTimeout(3.seconds) {
            repeat(20) {
                runner.signal(SemanticTriggerReason.ACCESSIBILITY_EVENT)
            }
            runner.signal(SemanticTriggerReason.BROADCAST_RECEIVED)
            runner.signal(SemanticTriggerReason.GEOMETRY_CHANGED)
            job.join()
        }

        val metrics = runner.snapshotMetrics()
        assertTrue(metrics.eventsReceived >= 20L)
        assertTrue(metrics.eventsCoalesced > 0L)
        assertEquals(metrics.evaluations, metrics.captureBypassedCount)
        assertTrue(reasons.first() == SemanticTriggerReason.INITIAL_EVALUATION)
        assertTrue(fallbackReasons.isEmpty())

        // Lockscreen rejection check.
        locked = true
        val lockedRunner = SemanticEventLoopRunner(
            treeProvider = provider,
            elapsedRealtimeMs = nowMs::get,
            onEvaluate = { SemanticLoopAction.Continue },
            onFallbackRequired = { fallbackReasons.add(it) },
        )
        lockedRunner.run()
        assertEquals(listOf(SemanticFallbackReason.LOCKSCREEN_ACTIVE), fallbackReasons)
    }

    @Test
    fun scenarioProcessor_semanticRouteExecutesWithZeroImageDetectorCallsAndRespectsCooldown() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val nowMs = AtomicLong(5_000L)
        val textEvt = screenEvent(id = 11L, conditions = listOf(textCondition(id = 1L, eventId = 11L, text = "Claim")), cooldownMs = 1_000L, keepDetecting = true)
        val timerTrigger = TriggerEvent(
            id = Identifier(databaseId = 20L),
            scenarioId = Identifier(databaseId = 1L),
            name = "Timer",
            conditionOperator = AND,
            enabledOnStart = true,
            conditions = listOf(
                TriggerCondition.OnTimerReached(
                    id = Identifier(databaseId = 21L),
                    eventId = Identifier(databaseId = 20L),
                    name = "500ms",
                    durationMs = 500L,
                    restartWhenReached = false,
                )
            ),
            actions = emptyList(),
        )

        val processor = ScenarioProcessor(
            processingTag = "test",
            imageDetector = ZeroCaptureGuardImageDetector,
            scalingManager = mock(ScalingManager::class.java),
            randomize = false,
            screenEvents = listOf(textEvt),
            triggerEvents = listOf(timerTrigger),
            counters = emptyList(),
            bitmapSupplier = { _, _, _ -> throw AssertionError("Bitmap supplier must never be called") },
            androidExecutor = mock(AndroidActionExecutor::class.java),
            onStopRequested = {},
            progressListener = null,
            elapsedRealtimeMs = nowMs::get,
            elapsedRealtimeNanos = { nowMs.get() * 1_000_000L },
        )

        processor.onScenarioStart(context)
        assertNotNull(processor.processingState.getNextTimerEndMs())

        val snap = snapshot(listOf(node(text = "Claim")), capturedAtMs = nowMs.get(), geometryRevision = 1L)
        val fallback = processor.processSemantic(snap, geometryRevision = 1L)
        assertNull(fallback)
        // Cooldown should be armed after matching event.
        assertNotNull(processor.processingState.getNextCooldownEndMs())
        processor.onScenarioEnd()
    }

    @Test
    fun matcher_rejectsDuplicateNumbersAndTruncatedTreesEvenWithCandidate() {
        val dupNumbers = snapshot(
            listOf(
                node(text = "100", left = 40, top = 200, right = 200, bottom = 300),
                node(text = "100", left = 600, top = 200, right = 760, bottom = 300),
            )
        )
        val dupResult = SemanticMatcher.matchNumber(dupNumbers, numberCondition(), nowElapsedMs = 1050L, expectedGeometryRevision = 1L)
        assertFalse(dupResult.isDetected)
        assertEquals(SemanticFallbackReason.AMBIGUOUS_OR_SPOOFED_NODE, dupResult.fallbackReason)

        val truncatedWithMatch = snapshot(
            listOf(node(text = "Confirm", left = 100, top = 200, right = 300, bottom = 300)),
            truncated = true,
        )
        val truncText = SemanticMatcher.matchText(truncatedWithMatch, textCondition(), nowElapsedMs = 1050L, expectedGeometryRevision = 1L)
        assertFalse(truncText.isDetected)
        assertEquals(SemanticFallbackReason.TRAVERSAL_BUDGET_EXCEEDED, truncText.fallbackReason)

        val truncNum = SemanticMatcher.matchNumber(
            snapshot(listOf(node(text = "150")), truncated = true),
            numberCondition(),
            nowElapsedMs = 1050L,
            expectedGeometryRevision = 1L,
        )
        assertFalse(truncNum.isDetected)
        assertEquals(SemanticFallbackReason.TRAVERSAL_BUDGET_EXCEEDED, truncNum.fallbackReason)
    }

    @Test
    fun scenarioProcessor_throttledConditionPreservesSemanticFallbackReason() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val nowMs = AtomicLong(2_000L)
        val throttledText = ScreenCondition.Text(
            id = Identifier(databaseId = 99L),
            eventId = Identifier(databaseId = 19L),
            name = "Throttled",
            threshold = 10,
            shouldBeDetected = true,
            priority = 0,
            text = "Confirm",
            detectionArea = Rect(0, 0, 1080, 2400),
            alphabet = OCRAlphabet.LATIN,
            computeRate = 1.0, // 1 Hz -> next call at +100ms hits cache
        )
        val evt = screenEvent(id = 19L, conditions = listOf(throttledText), keepDetecting = true)
        val processor = ScenarioProcessor(
            processingTag = "test",
            imageDetector = ZeroCaptureGuardImageDetector,
            scalingManager = mock(ScalingManager::class.java),
            randomize = false,
            screenEvents = listOf(evt),
            triggerEvents = emptyList(),
            counters = emptyList(),
            bitmapSupplier = { _, _, _ -> null },
            androidExecutor = mock(AndroidActionExecutor::class.java),
            onStopRequested = {},
            progressListener = null,
            elapsedRealtimeMs = nowMs::get,
            elapsedRealtimeNanos = { nowMs.get() * 1_000_000L },
        )
        processor.onScenarioStart(context)
        val surfaceSnap = snapshot(listOf(node(text = "Confirm")), capturedAtMs = nowMs.get(), containsCustomSurface = true)
        assertEquals(SemanticFallbackReason.GAME_OR_CUSTOM_SURFACE, processor.processSemantic(surfaceSnap, geometryRevision = 1L))
        nowMs.addAndGet(100L)
        // Cached fallback must still surface as fallback instead of looking like a clean non-match.
        assertEquals(SemanticFallbackReason.GAME_OR_CUSTOM_SURFACE, processor.processSemantic(surfaceSnap, geometryRevision = 1L))
        processor.onScenarioEnd()
    }

    @Test
    fun scenarioProcessor_fallbackBlocksScreenActionsButStillRunsTimerTrigger() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val nowMs = AtomicLong(1_000L)
        val screenEvt = screenEvent(
            id = 31L,
            conditions = listOf(textCondition(id = 32L, eventId = 31L, text = "Confirm")),
            keepDetecting = true,
        )
        val timerCond = TriggerCondition.OnTimerReached(
            id = Identifier(databaseId = 42L),
            eventId = Identifier(databaseId = 41L),
            name = "DueTimer",
            durationMs = 100L,
            restartWhenReached = false,
        )
        val timerEvt = TriggerEvent(
            id = Identifier(databaseId = 41L),
            scenarioId = Identifier(databaseId = 1L),
            name = "TimerEvent",
            conditionOperator = AND,
            enabledOnStart = true,
            conditions = listOf(timerCond),
            actions = emptyList(),
        )
        val processor = ScenarioProcessor(
            processingTag = "test",
            imageDetector = ZeroCaptureGuardImageDetector,
            scalingManager = mock(ScalingManager::class.java),
            randomize = false,
            screenEvents = listOf(screenEvt),
            triggerEvents = listOf(timerEvt),
            counters = emptyList(),
            bitmapSupplier = { _, _, _ -> throw AssertionError("No bitmaps allowed") },
            androidExecutor = mock(AndroidActionExecutor::class.java),
            onStopRequested = {},
            progressListener = null,
            elapsedRealtimeMs = nowMs::get,
            elapsedRealtimeNanos = { nowMs.get() * 1_000_000L },
        )

        processor.onScenarioStart(context)
        val timerEnd = processor.processingState.getNextTimerEndMs()
        assertNotNull(timerEnd)
        // Advance past timer deadline so trigger is due during a stale/custom-surface fallback.
        nowMs.set(timerEnd!! + 10L)

        val staleSnap = snapshot(listOf(node(text = "Confirm")), capturedAtMs = 1_000L, geometryRevision = 1L)
        val fallback = processor.processSemantic(staleSnap, geometryRevision = 2L)
        assertEquals(SemanticFallbackReason.STALE_SNAPSHOT, fallback)
        // Non-repeating timer was evaluated and disabled (not missed/dropped during fallback).
        assertNull(processor.processingState.getNextTimerEndMs())
        // Screen event cooldown must NOT have been armed (no screen action emitted).
        assertNull(processor.processingState.getNextCooldownEndMs())
        processor.onScenarioEnd()
    }
}
