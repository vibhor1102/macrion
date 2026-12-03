/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.core.domain.model.scenario

import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent

/** The settings, events, and counters read together for an editor or a detection session. */
data class ScenarioContent(
    val scenario: Scenario,
    val screenEvents: List<ScreenEvent>,
    val triggerEvents: List<TriggerEvent>,
    val counters: List<Counter>,
)

/** Screen and trigger events from the same database read, ordered by priority within each type. */
data class ScenarioEvents(
    val screenEvents: List<ScreenEvent>,
    val triggerEvents: List<TriggerEvent>,
)
