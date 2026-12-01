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

/** The Klick'r portable format targeted by compatible exports, including its verification status. */
internal data class KlickrCompatibilityProfile(
    val id: String,
    val displayName: String,
    val portableDatabaseVersion: Int,
    val crossReaderVerified: Boolean,
)

internal val CURRENT_KLICKR_COMPATIBILITY_PROFILE = KlickrCompatibilityProfile(
    id = "klickr-legacy-smart23-simple1",
    displayName = "Klick’r 4.0–4.1 legacy format (verification pending)",
    portableDatabaseVersion = 23,
    crossReaderVerified = false,
)

internal enum class KlickrCompatibilityLossReason {
    UNSUPPORTED_COMPONENT,
    CURVED_SWIPE,
    BROKEN_REFERENCE,
    MEANINGLESS_EVENT,
    MEANINGLESS_SCENARIO,
}

internal data class KlickrCompatibilityLoss(
    val reason: KlickrCompatibilityLossReason,
    val componentCount: Int,
    val scenarioId: Long,
    val scenarioName: String = "",
    val componentNames: List<String> = emptyList(),
)

internal data class KlickrCompatibilityProjection<T>(
    val value: T?,
    val losses: List<KlickrCompatibilityLoss> = emptyList(),
) {
    val isExportable: Boolean get() = value != null
}

internal data class BackupExportPlan(
    val dumbScenarios: List<DumbScenarioWithActions>,
    val smartScenarios: List<CompleteScenario>,
    val format: BackupArchiveFormat,
    val profile: KlickrCompatibilityProfile? = null,
    val losses: List<KlickrCompatibilityLoss> = emptyList(),
    val excludedScenarioCount: Int = 0,
) {
    val omittedComponentCount: Int = losses.sumOf(KlickrCompatibilityLoss::componentCount)
    val omittedCurvedSwipeCount: Int = losses.filter { it.reason == KlickrCompatibilityLossReason.CURVED_SWIPE }
        .sumOf(KlickrCompatibilityLoss::componentCount)
}
