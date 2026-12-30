package io.github.vibhor1102.macrion.core.domain.model.scenario

import io.github.vibhor1102.macrion.core.domain.model.condition.Condition
import io.github.vibhor1102.macrion.core.domain.model.event.EventLabel

/** Lightweight action kind projection avoiding full action/extra/toggle/split-item hydration. */
enum class ActionKind {
    CLICK,
    SWIPE,
    PAUSE,
    INTENT,
    TOGGLE_EVENT,
    CHANGE_COUNTER,
    NOTIFICATION,
    SYSTEM,
    TEXT,
    EXTERNAL_ACTION,
    PLAY_SOUND,
    CAPTURE_SCREENSHOT,
    SPLIT_ACTION,
}

/** Distinct `(eventId, externalActionName)` reference projected from `action_table`. */
data class ExternalActionNameRef(
    val eventId: Long,
    val externalActionName: String,
)

/** Lightweight scenario event labels partitioned into screen and trigger events in priority order. */
data class ScenarioEventLabels(
    val screenEvents: List<EventLabel>,
    val triggerEvents: List<EventLabel>,
)

/** Lightweight projection for debug report timeline rendering without full entity graphs. */
data class ScenarioTimelineMetadata(
    val screenEvents: List<EventLabel>,
    val triggerEvents: List<EventLabel>,
    val conditionNamesById: Map<Long, String>,
    val actionKindsByEventId: Map<Long, List<ActionKind>>,
)

/** Projection containing event labels and conditions without loading actions or child tables. */
data class ScenarioConditionsSnapshot(
    val screenEvents: List<EventLabel>,
    val triggerEvents: List<EventLabel>,
    val conditionsByEventId: Map<Long, List<Condition>>,
)
