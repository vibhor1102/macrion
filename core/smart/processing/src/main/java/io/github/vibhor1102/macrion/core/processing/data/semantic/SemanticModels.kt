package io.github.vibhor1102.macrion.core.processing.data.semantic

import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent

/**
 * Explicitly distinguishes how a screen condition was evaluated.
 *
 * Accessibility-tree text and bounds reflect the target app's semantic node hierarchy and are
 * NOT guaranteed to be pixel-equivalent to neural OCR output.
 */
enum class DetectionSource {
    /** Evaluated against a captured screen bitmap via native image/color/OCR detection. */
    PIXEL_DETECTION,

    /** Evaluated locally against a validated AccessibilityNodeInfo snapshot without screen capture. */
    NATIVE_SEMANTIC,
}

/** Structured reason explaining why native semantic detection could not safely decide. */
enum class SemanticFallbackReason {
    DISABLED,
    NO_ENABLED_EVENTS,
    SCENARIO_HAS_PIXEL_CONDITIONS,
    MIXED_CONDITION_UNSUPPORTED,
    LOCKSCREEN_ACTIVE,
    NO_ACTIVE_WINDOW,
    EMPTY_TREE,
    GAME_OR_CUSTOM_SURFACE,
    STALE_SNAPSHOT,
    WINDOW_MISMATCH,
    SENSITIVE_OR_PASSWORD_NODE,
    TRAVERSAL_BUDGET_EXCEEDED,
    AMBIGUOUS_OR_SPOOFED_NODE,
    UNAVAILABLE_ON_DEVICE,
}

/** Cause that woke the event-driven semantic loop. */
enum class SemanticTriggerReason {
    INITIAL_EVALUATION,
    ACCESSIBILITY_EVENT,
    TIMER_DEADLINE,
    BROADCAST_RECEIVED,
    COOLDOWN_EXPIRED,
    GEOMETRY_CHANGED,
}

/** Bounded traversal, IPC, staleness, and event-storm guardrails. */
data class SemanticTraversalBudget(
    val maxNodes: Int = 256,
    val maxDepth: Int = 24,
    val maxDurationMs: Long = 12L,
    val maxSnapshotAgeMs: Long = 500L,
    val maxTextLength: Int = 512,
    val minEventIntervalMs: Long = 50L,
    val minVisibleBoundsPx: Int = 2,
    val maxAmbiguousMatches: Int = 1,
)

/**
 * Lightweight immutable copy of an accessibility node.
 *
 * Never retains platform AccessibilityNodeInfo references after traversal, and redacts text
 * and package metadata in [toString] so sensitive screen content is never accidentally logged.
 */
data class SemanticNode(
    val windowId: Int,
    val packageName: String?,
    val className: String?,
    val text: String?,
    val contentDescription: String?,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val isVisibleToUser: Boolean,
    val isEnabled: Boolean,
    val isClickable: Boolean,
    val isPassword: Boolean,
    val isEditable: Boolean = false,
    val isSensitive: Boolean = false,
    val childCount: Int = 0,
    val isSurfaceOrCustomView: Boolean = false,
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top

    override fun toString(): String =
        "SemanticNode(windowId=$windowId, visible=$isVisibleToUser, clickable=$isClickable, " +
            "password=$isPassword, sensitive=$isSensitive, surface=$isSurfaceOrCustomView, " +
            "bounds=[$left,$top,$right,$bottom], hasText=${!text.isNullOrEmpty()}, " +
            "hasDesc=${!contentDescription.isNullOrEmpty()})"
}

/** Metadata-only accessibility event emitted by a live or mocked tree source. */
data class SemanticEvent(
    val eventType: Int,
    val windowId: Int,
    val packageName: String?,
    val timestampMs: Long,
) {
    override fun toString(): String =
        "SemanticEvent(type=$eventType, windowId=$windowId, timestampMs=$timestampMs)"
}

/**
 * Immutable snapshot of one bounded accessibility tree traversal.
 *
 * [toString] intentionally omits package names and node contents.
 */
data class SemanticSnapshot(
    val windowId: Int,
    val packageName: String?,
    val capturedAtElapsedMs: Long,
    val geometryRevision: Long,
    val displayWidth: Int,
    val displayHeight: Int,
    val nodes: List<SemanticNode>,
    val truncated: Boolean = false,
    val containsCustomSurface: Boolean = false,
    val containsPasswordOrSensitiveField: Boolean = false,
    val traversalCount: Int = 1,
    val ipcCallCount: Int = 0,
    val traversalDurationNs: Long = 0L,
    val fallbackReason: SemanticFallbackReason? = null,
) {
    override fun toString(): String =
        "SemanticSnapshot(windowId=$windowId, nodes=${nodes.size}, truncated=$truncated, " +
            "customSurface=$containsCustomSurface, sensitive=$containsPasswordOrSensitiveField, " +
            "rev=$geometryRevision, fallback=$fallbackReason)"
}

/** Result of evaluating whether a whole scenario can safely bypass MediaProjection. */
data class SemanticScenarioEligibility(
    val eligible: Boolean,
    val reason: SemanticFallbackReason?,
    val textConditionCount: Int,
    val numberConditionCount: Int,
    val pixelConditionCount: Int,
    val triggerConditionCount: Int,
) {
    companion object {
        fun evaluate(
            screenEvents: List<ScreenEvent>,
            triggerEvents: List<TriggerEvent> = emptyList(),
            isEnabled: Boolean,
        ): SemanticScenarioEligibility {
            var textCount = 0
            var numberCount = 0
            var pixelCount = 0
            var triggerCount = 0

            for (event in screenEvents) {
                for (condition in event.conditions) {
                    when (condition) {
                        is ScreenCondition.Text -> textCount++
                        is ScreenCondition.Number -> numberCount++
                        is ScreenCondition.Color, is ScreenCondition.Image -> pixelCount++
                        else -> triggerCount++
                    }
                }
            }
            for (event in triggerEvents) {
                triggerCount += event.conditions.size
            }

            if (!isEnabled) {
                return SemanticScenarioEligibility(false, SemanticFallbackReason.DISABLED, textCount, numberCount, pixelCount, triggerCount)
            }
            if (screenEvents.isEmpty() && triggerEvents.isEmpty()) {
                return SemanticScenarioEligibility(false, SemanticFallbackReason.NO_ENABLED_EVENTS, textCount, numberCount, pixelCount, triggerCount)
            }
            if (pixelCount > 0) {
                val reason = if (textCount > 0 || numberCount > 0) {
                    SemanticFallbackReason.MIXED_CONDITION_UNSUPPORTED
                } else {
                    SemanticFallbackReason.SCENARIO_HAS_PIXEL_CONDITIONS
                }
                return SemanticScenarioEligibility(false, reason, textCount, numberCount, pixelCount, triggerCount)
            }
            return SemanticScenarioEligibility(true, null, textCount, numberCount, pixelCount, triggerCount)
        }
    }
}

/** Aggregate non-sensitive counters for benchmarking and observability. */
data class SemanticEvaluationMetrics(
    val evaluations: Long = 0L,
    val eventsReceived: Long = 0L,
    val eventsCoalesced: Long = 0L,
    val snapshotsCaptured: Long = 0L,
    val nodesVisited: Long = 0L,
    val ipcCalls: Long = 0L,
    val captureBypassedCount: Long = 0L,
    val fallbackCount: Long = 0L,
    val sensitiveSkippedCount: Long = 0L,
    val staleRejectedCount: Long = 0L,
    val windowMismatchCount: Long = 0L,
    val spoofedRejectedCount: Long = 0L,
    val timerWakeups: Long = 0L,
    val broadcastWakeups: Long = 0L,
    val cooldownWakeups: Long = 0L,
    val geometryWakeups: Long = 0L,
    val totalTraversalNs: Long = 0L,
    val totalMatchNs: Long = 0L,
)
