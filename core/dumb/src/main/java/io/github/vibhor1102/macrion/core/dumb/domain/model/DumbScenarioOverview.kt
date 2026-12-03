/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.dumb.domain.model

import io.github.vibhor1102.macrion.core.base.ScenarioStats
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.base.interfaces.Identifiable

/** A Simple scenario as displayed by the scenario list. */
data class DumbScenarioOverview(
    override val id: Identifier,
    val name: String,
    override val repeatCount: Int,
    override val isRepeatInfinite: Boolean,
    val maxDurationMin: Int,
    val isDurationInfinite: Boolean,
    val stats: ScenarioStats,
    val actionCount: Int,
    val clickCount: Int,
    val swipeCount: Int,
    val pauseCount: Int,
) : Identifiable, Repeatable
