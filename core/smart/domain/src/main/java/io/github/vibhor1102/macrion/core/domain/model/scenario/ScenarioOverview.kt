/* Copyright (C) 2026 Vibhor Goel */
package io.github.vibhor1102.macrion.core.domain.model.scenario

import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition

data class ScenarioOverview(
    val scenario: Scenario,
    val screenEvents: List<ScreenEventOverview> = emptyList(),
    val triggerEventCount: Int = 0,
)

data class ScreenEventOverview(
    val id: Long,
    val name: String,
    val actionCount: Int,
    val conditionCount: Int,
    val firstCondition: ScreenCondition?,
)
