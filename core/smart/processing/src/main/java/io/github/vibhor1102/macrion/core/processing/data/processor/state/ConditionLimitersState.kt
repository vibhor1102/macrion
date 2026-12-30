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
package io.github.vibhor1102.macrion.core.processing.data.processor.state

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.processing.data.executionIntervalNs
import io.github.vibhor1102.macrion.core.processing.domain.model.ProcessedConditionResult

interface IConditionLimitersState {

    fun isConditionEligible(conditionId: Identifier, computeRate: Double, currentTsNs: Long): Boolean
    fun recordConditionRun(conditionId: Identifier, currentTsNs: Long, result: ProcessedConditionResult)
    fun getCachedConditionResult(conditionId: Identifier): ProcessedConditionResult?
    fun invalidateConditionResults(conditionIds: Collection<Identifier>)
    fun clearScreenConditionResults()
    fun clearConditionLimitersState()
}

internal class ConditionLimitersState : IConditionLimitersState {

    /** Map of condition identifier to the monotonic timestamp in nanoseconds of its last run. */
    private val conditionLastRunNs: MutableMap<Identifier, Long> = mutableMapOf()

    /** Map of condition identifier to its latest evaluation result. */
    private val conditionCachedResults: MutableMap<Identifier, ProcessedConditionResult> = mutableMapOf()

    override fun isConditionEligible(conditionId: Identifier, computeRate: Double, currentTsNs: Long): Boolean {
        val minIntervalNs = executionIntervalNs(computeRate) ?: return true
        val lastRun = conditionLastRunNs[conditionId] ?: return true

        return (currentTsNs - lastRun) >= minIntervalNs
    }

    /** Monotonic nanosecond timestamp when this condition becomes eligible again, or null if eligible now. */
    fun getNextEligibleNs(conditionId: Identifier, computeRate: Double, currentTsNs: Long): Long? {
        val minIntervalNs = executionIntervalNs(computeRate) ?: return null
        val lastRun = conditionLastRunNs[conditionId] ?: return null
        val elapsed = currentTsNs - lastRun
        if (elapsed >= minIntervalNs) return null
        val remaining = minIntervalNs - elapsed
        return if (Long.MAX_VALUE - remaining < currentTsNs) Long.MAX_VALUE else currentTsNs + remaining
    }

    override fun recordConditionRun(conditionId: Identifier, currentTsNs: Long, result: ProcessedConditionResult) {
        conditionLastRunNs[conditionId] = currentTsNs
        conditionCachedResults[conditionId] = result
    }

    override fun getCachedConditionResult(conditionId: Identifier): ProcessedConditionResult? =
        conditionCachedResults[conditionId]

    override fun invalidateConditionResults(conditionIds: Collection<Identifier>) {
        for (id in conditionIds) {
            val cached = conditionCachedResults[id] ?: continue
            conditionCachedResults[id] = when (cached) {
                is ProcessedConditionResult.Screen -> cached.copy(
                    isFulfilled = false,
                    haveBeenDetected = false,
                    position = null,
                    size = null,
                )
                is ProcessedConditionResult.Trigger -> cached.copy(isFulfilled = false)
            }
        }
    }

    override fun clearConditionLimitersState() {
        conditionLastRunNs.clear()
        conditionCachedResults.clear()
    }

    override fun clearScreenConditionResults() {
        conditionCachedResults.entries.removeAll { (id, result) ->
            if (result !is ProcessedConditionResult.Screen) return@removeAll false
            conditionLastRunNs.remove(id)
            true
        }
    }
}
