/*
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
package io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.conditions

import io.github.vibhor1102.macrion.core.domain.model.condition.Condition
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.condition.TriggerCondition
import io.github.vibhor1102.macrion.core.domain.model.scenario.ScenarioConditionsSnapshot
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.ConditionProfile
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.text.NumberFormat
import java.util.Locale

enum class ConditionPerformanceSort {
    TOTAL_TIME,
    AVERAGE_PER_CHECK,
    CHECKS,
    SCENARIO_ORDER,
}

data class ConditionPerformanceSource(
    val condition: Condition,
    val eventName: String,
    val scenarioOrder: Int,
)

data class ConditionPerformanceEntry(
    val condition: Condition,
    val eventName: String,
    val checkCount: Long,
    val fulfilledCount: Long,
    val totalDurationNs: Long,
    val minDurationNs: Long,
    val maxDurationNs: Long,
    val totalMeasuredDurationNs: Long,
    val scenarioOrder: Int,
) {
    val averageDurationNs: BigDecimal?
        get() = if (checkCount == 0L) null
        else BigDecimal.valueOf(totalDurationNs).divide(BigDecimal.valueOf(checkCount), 12, RoundingMode.HALF_UP)
}

internal fun buildConditionPerformanceReport(
    conditions: List<ConditionPerformanceSource>,
    profiles: List<ConditionProfile>,
    sort: ConditionPerformanceSort = ConditionPerformanceSort.TOTAL_TIME,
): List<ConditionPerformanceEntry> {
    val aggregatedProfiles = profiles
        .groupBy(ConditionProfile::conditionId)
        .mapValues { (_, entries) -> entries.aggregate() }
    val totalMeasuredDurationNs = aggregatedProfiles.values.sumOf(ConditionProfile::totalDurationNs)

    return conditions.map { source ->
        val profile = aggregatedProfiles[source.condition.id.databaseId]
        ConditionPerformanceEntry(
            condition = source.condition,
            eventName = source.eventName,
            checkCount = profile?.checkCount ?: 0L,
            fulfilledCount = profile?.fulfilledCount ?: 0L,
            totalDurationNs = profile?.totalDurationNs ?: 0L,
            minDurationNs = profile?.minDurationNs ?: 0L,
            maxDurationNs = profile?.maxDurationNs ?: 0L,
            totalMeasuredDurationNs = totalMeasuredDurationNs,
            scenarioOrder = source.scenarioOrder,
        )
    }.sortedWith(sort.comparator())
}

internal fun ScenarioConditionsSnapshot.toConditionPerformanceSources(): List<ConditionPerformanceSource> {
    var order = 0
    val sources = mutableListOf<ConditionPerformanceSource>()
    for (event in screenEvents) {
        val screenConditions = conditionsByEventId[event.id]
            .orEmpty()
            .filterIsInstance<ScreenCondition>()
            .sortedBy { it.priority }
        for (condition in screenConditions) {
            sources.add(ConditionPerformanceSource(condition, event.name, scenarioOrder = order++))
        }
    }
    for (event in triggerEvents) {
        val triggerConditions = conditionsByEventId[event.id]
            .orEmpty()
            .filterIsInstance<TriggerCondition>()
        for (condition in triggerConditions) {
            sources.add(ConditionPerformanceSource(condition, event.name, scenarioOrder = order++))
        }
    }
    return sources
}

private fun List<ConditionProfile>.aggregate(): ConditionProfile =
    ConditionProfile(
        conditionId = first().conditionId,
        checkCount = sumOf(ConditionProfile::checkCount),
        fulfilledCount = sumOf(ConditionProfile::fulfilledCount),
        totalDurationNs = sumOf(ConditionProfile::totalDurationNs),
        minDurationNs = filter { it.checkCount > 0 }.minOfOrNull(ConditionProfile::minDurationNs) ?: 0L,
        maxDurationNs = maxOfOrNull(ConditionProfile::maxDurationNs) ?: 0L,
    )

private fun ConditionPerformanceSort.comparator(): Comparator<ConditionPerformanceEntry> =
    Comparator { left, right ->
        val comparison = when (this) {
            ConditionPerformanceSort.TOTAL_TIME -> right.totalDurationNs.compareTo(left.totalDurationNs)
            ConditionPerformanceSort.CHECKS -> right.checkCount.compareTo(left.checkCount)
            ConditionPerformanceSort.AVERAGE_PER_CHECK -> compareAverageDescending(left, right)
            ConditionPerformanceSort.SCENARIO_ORDER -> left.scenarioOrder.compareTo(right.scenarioOrder)
        }
        if (comparison != 0) comparison else left.scenarioOrder.compareTo(right.scenarioOrder)
    }

private fun compareAverageDescending(
    left: ConditionPerformanceEntry,
    right: ConditionPerformanceEntry,
): Int {
    if (left.checkCount == 0L) return if (right.checkCount == 0L) 0 else 1
    if (right.checkCount == 0L) return -1

    val leftRatio = BigInteger.valueOf(left.totalDurationNs).multiply(BigInteger.valueOf(right.checkCount))
    val rightRatio = BigInteger.valueOf(right.totalDurationNs).multiply(BigInteger.valueOf(left.checkCount))
    return rightRatio.compareTo(leftRatio)
}

internal fun formatTotalDuration(totalDurationNs: Long): String =
    formatWithFourSignificantDigits(BigDecimal.valueOf(totalDurationNs, 9))

internal fun formatAverageDuration(totalDurationNs: Long, checkCount: Long): String? {
    if (checkCount == 0L) return null
    val averageMs = BigDecimal.valueOf(totalDurationNs)
        .divide(BigDecimal.valueOf(checkCount), 6, RoundingMode.HALF_UP)
        .movePointLeft(6)
    return formatWithFourSignificantDigits(averageMs)
}

internal fun formatPercentage(totalDurationNs: Long, totalMeasuredDurationNs: Long): String {
    if (totalDurationNs == 0L || totalMeasuredDurationNs == 0L) return "0%"
    if (totalDurationNs == totalMeasuredDurationNs) return "100%"

    val percentage = BigDecimal.valueOf(totalDurationNs)
        .multiply(BigDecimal.valueOf(100))
        .divide(BigDecimal.valueOf(totalMeasuredDurationNs), 8, RoundingMode.HALF_UP)
    if (percentage < BigDecimal("0.01")) return "<0.01%"

    val rounded = percentage.setScale(2, RoundingMode.HALF_UP).min(BigDecimal("99.99"))
    return "${rounded.toPlainString()}%"
}

internal fun formatCount(value: Long, locale: Locale = Locale.getDefault()): String =
    NumberFormat.getIntegerInstance(locale).format(value)

private fun formatWithFourSignificantDigits(value: BigDecimal): String {
    if (value.signum() == 0) return "0"

    val normalized = value.abs().stripTrailingZeros()
    val digitsBeforeDecimal = normalized.precision() - normalized.scale()
    val decimalPlaces = (SIGNIFICANT_DIGITS - digitsBeforeDecimal).coerceAtLeast(0)
    val rounded = value.setScale(decimalPlaces, RoundingMode.HALF_UP).stripTrailingZeros()
    return rounded.toPlainString()
}

private const val SIGNIFICANT_DIGITS = 4
