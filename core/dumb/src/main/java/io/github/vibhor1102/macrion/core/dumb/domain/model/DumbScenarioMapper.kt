/*
 * Copyright (C) 2023 Kevin Buzeau
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package io.github.vibhor1102.macrion.core.dumb.domain.model

import io.github.vibhor1102.macrion.core.base.ScenarioStats
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.dumb.data.database.DumbScenarioEntity
import io.github.vibhor1102.macrion.core.dumb.data.database.DumbScenarioOverviewRow
import io.github.vibhor1102.macrion.core.dumb.data.database.DumbScenarioStatsEntity
import io.github.vibhor1102.macrion.core.dumb.data.database.DumbScenarioRecord
import io.github.vibhor1102.macrion.core.dumb.data.database.combinedUsage

internal fun DumbScenarioRecord.toDomain(): DumbScenario =
    DumbScenario(
        id = Identifier(databaseId = scenario.id),
        name = scenario.name,
        repeatCount = scenario.repeatCount,
        isRepeatInfinite = scenario.isRepeatInfinite,
        maxDurationMin = scenario.maxDurationMin,
        isDurationInfinite = scenario.isDurationInfinite,
        randomize = scenario.randomize,
        dumbActions = actions.sortedBy { it.action.priority }.map { it.toDomain() },
        stats = usage.combinedUsage().toDomain(),
    )

internal fun DumbScenarioOverviewRow.toDomain(): DumbScenarioOverview =
    DumbScenarioOverview(
        id = Identifier(databaseId = scenario.id),
        name = scenario.name,
        repeatCount = scenario.repeatCount,
        isRepeatInfinite = scenario.isRepeatInfinite,
        maxDurationMin = scenario.maxDurationMin,
        isDurationInfinite = scenario.isDurationInfinite,
        stats = usage.combinedUsage().toDomain(),
        actionCount = actionCount,
        clickCount = clickCount,
        swipeCount = swipeCount,
        pauseCount = pauseCount,
    )

internal fun DumbScenario.toEntity(): DumbScenarioEntity =
    DumbScenarioEntity(
        id = id.databaseId,
        name = name.trim(),
        repeatCount = repeatCount,
        isRepeatInfinite = isRepeatInfinite,
        maxDurationMin = maxDurationMin,
        isDurationInfinite = isDurationInfinite,
        randomize = randomize,
    )


private fun DumbScenarioStatsEntity?.toDomain() =
    if (this == null) ScenarioStats(
        lastStartTimestampMs = 0,
        startCount = 0,
    ) else ScenarioStats(
        lastStartTimestampMs = lastStartTimestampMs,
        startCount = startCount,
    )
