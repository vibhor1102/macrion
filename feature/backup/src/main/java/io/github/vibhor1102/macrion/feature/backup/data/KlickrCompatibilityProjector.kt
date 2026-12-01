/*
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package io.github.vibhor1102.macrion.feature.backup.data

import io.github.vibhor1102.macrion.core.database.entity.CompleteScenario
import io.github.vibhor1102.macrion.core.dumb.data.database.DumbScenarioWithActions
import io.github.vibhor1102.macrion.feature.backup.data.base.BackupArchiveFormat

/**
 * Creates the subset that the supported Klick'r backup format can represent.
 * At database version 23, Macrion and Klick'r still share the same scenario model.
 */
internal object KlickrCompatibilityProjector {

    fun createPlan(
        dumbScenarios: List<DumbScenarioWithActions>,
        smartScenarios: List<CompleteScenario>,
    ): BackupExportPlan {
        val dumbProjections = dumbScenarios.map(::projectSimpleScenario)
        val smartProjections = smartScenarios.map(::projectSmartScenario)

        return BackupExportPlan(
            dumbScenarios = dumbProjections.mapNotNull { it.value },
            smartScenarios = smartProjections.mapNotNull { it.value },
            format = BackupArchiveFormat.KLICKR_COMPATIBLE,
            profile = CURRENT_KLICKR_COMPATIBILITY_PROFILE,
            losses = dumbProjections.flatMapIndexed { index, projection ->
                projection.losses.map { it.copy(scenarioName = dumbScenarios[index].scenario.name) }
            } + smartProjections.flatMapIndexed { index, projection ->
                projection.losses.map { it.copy(scenarioName = smartScenarios[index].scenario.name) }
            },
            excludedScenarioCount = dumbProjections.count { !it.isExportable } +
                smartProjections.count { !it.isExportable },
        )
    }
}

/** Pause IDs must not collide with retained or subsequently pruned source actions. */
internal class ExportPauseIds(ids: List<Long>) {
    private val occupied = ids.toMutableSet()
    private var candidate = -1L

    fun next(): Long {
        while (candidate in occupied) candidate--
        return candidate.also { occupied += it }
    }
}
