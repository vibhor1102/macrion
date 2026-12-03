/*
 * Copyright (C) 2024 Kevin Buzeau
 * Copyright (C) 2026 Vibhor Goel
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
package io.github.vibhor1102.macrion.core.database.serialization.compat

import android.util.Log
import androidx.annotation.VisibleForTesting

import io.github.vibhor1102.macrion.core.base.extensions.getBoolean
import io.github.vibhor1102.macrion.core.base.extensions.getDouble
import io.github.vibhor1102.macrion.core.base.extensions.getEnum
import io.github.vibhor1102.macrion.core.base.extensions.getInt
import io.github.vibhor1102.macrion.core.base.extensions.getJsonArray
import io.github.vibhor1102.macrion.core.base.extensions.getJsonObject
import io.github.vibhor1102.macrion.core.base.extensions.getLong
import io.github.vibhor1102.macrion.core.base.extensions.getString
import io.github.vibhor1102.macrion.core.base.extensions.getListOf
import io.github.vibhor1102.macrion.core.database.entity.CompleteEventEntity
import io.github.vibhor1102.macrion.core.database.entity.CompleteScenario
import io.github.vibhor1102.macrion.core.database.entity.CountersEntity
import io.github.vibhor1102.macrion.core.database.entity.EventEntity
import io.github.vibhor1102.macrion.core.database.entity.EventType
import io.github.vibhor1102.macrion.core.database.entity.ScenarioEntity
import io.github.vibhor1102.macrion.core.database.serialization.Deserializer

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** Assembles scenario graphs from legacy JSON. The version-specific readers override individual decoding rules. */
internal open class CompatDeserializer : Deserializer, CompatActionDeserializer, CompatConditionDeserializer {

    protected companion object {
        /** Scenario detection quality lower bound on compat deserialization. */
        const val DETECTION_QUALITY_LOWER_BOUND = 400
        /** Scenario detection quality upper bound on compat deserialization. */
        const val DETECTION_QUALITY_UPPER_BOUND = 10000
        /** Scenario detection quality default value on compat deserialization. */
        const val DETECTION_QUALITY_DEFAULT_VALUE = 1200

        /** Operators lower bound on compat deserialization. */
        const val OPERATOR_LOWER_BOUND = 1
        /** Operators upper bound on compat deserialization. */
        const val OPERATOR_UPPER_BOUND = 2
        /** Operators default value on compat deserialization. */
        const val OPERATOR_DEFAULT_VALUE = OPERATOR_LOWER_BOUND

        /** Tag for logs */
        private const val TAG = "DeserializerCompat"
    }

    override fun deserializeCompleteScenario(jsonCompleteScenario: JsonObject): CompleteScenario {
        val scenarioEntity = jsonCompleteScenario.getJsonObject("scenario")?.let(::deserializeScenario)
            ?: throw IllegalArgumentException("Json CompleteScenario doesn't contains a valid Scenario")

        val jsonCompleteEvents = jsonCompleteScenario.getJsonArray("events")?.let { jsonEvents ->
            deserializeCompleteEvents(jsonEvents)
        } ?: emptyList()


        val counters = jsonCompleteScenario.getJsonArray("counters")?.let { jsonCounters ->
            deserializeCounters(jsonCounters)
        } ?: emptyList()

        return CompleteScenario(
            scenario = scenarioEntity,
            events =  jsonCompleteEvents,
            counters = counters,
        )
    }

    open fun deserializeCounters(jsonCounters: JsonArray): List<CountersEntity> =
        jsonCounters.mapNotNull { jsonCounter ->
            // Import name normalization assigns a usable name to explicitly empty legacy counters.
            val name = jsonCounter.jsonObject.getString("name") ?: return@mapNotNull null

            CountersEntity(
                name = name,
                scenarioId = jsonCounter.jsonObject.getLong("scenarioId") ?: return@mapNotNull null,
                startingValue = jsonCounter.jsonObject.getDouble("startingValue") ?: return@mapNotNull null,
            )
        }

    open fun deserializeCompleteEvents(jsonCompleteEvents: JsonArray): List<CompleteEventEntity> {
        val eventEntityList = mutableListOf<EventEntity>()
        val eventMap = jsonCompleteEvents.mapNotNull { jsonCompleteEvent ->
            jsonCompleteEvent.jsonObject.getJsonObject("event", true)?.let { jsonEvent ->
                jsonEvent.let(::deserializeEvent)?.let { eventEntity ->
                    eventEntityList.add(eventEntity)
                    jsonCompleteEvent.jsonObject to eventEntity
                }
            }
        }

        return eventMap.mapNotNull { (jsonCompleteEvent, eventEntity) ->
            val conditions = jsonCompleteEvent.getJsonArray("conditions")
                ?.getListOf(::deserializeCondition)
            if (conditions.isNullOrEmpty()) {
                Log.w(TAG, "There is no conditions in this event")
                return@mapNotNull null
            }

            val completeActions = jsonCompleteEvent.jsonObject.getJsonArray("actions")
                ?.getListOf { jsonAction -> deserializeCompleteAction(
                    jsonAction,
                    eventEntityList,
                    conditions,
                    eventEntity.conditionOperator,
                )
            }
            if (completeActions.isNullOrEmpty()) {
                Log.w(TAG, "Can't deserialize this complete event, there is no actions")
                return@mapNotNull null
            }

            CompleteEventEntity(
                event = eventEntity,
                actions = completeActions,
                conditions = conditions,
            )
        }
    }

    // ======================= SCENARIO

    /** @return the deserialized scenario. */
    @VisibleForTesting(otherwise = VisibleForTesting.PROTECTED)
    open fun deserializeScenario(jsonScenario: JsonObject): ScenarioEntity? {
        val id = jsonScenario.getLong("id", true) ?: return null

        val detectionQuality = deserializeScenarioDetectionQuality(jsonScenario)
            .coerceIn(DETECTION_QUALITY_LOWER_BOUND, DETECTION_QUALITY_UPPER_BOUND)

        return ScenarioEntity(
            id = id,
            name = jsonScenario.getString("name") ?: "",
            computeRate = jsonScenario.getDouble("computeRate") ?: 0.0,
            detectionQuality = detectionQuality,
            randomize = jsonScenario.getBoolean("randomize") ?: false,
            keepScreenOn = jsonScenario.getBoolean("keepScreenOn") ?: false,
        )
    }

    /** @return the scenario detection quality. */
    @VisibleForTesting(otherwise = VisibleForTesting.PROTECTED)
    open fun deserializeScenarioDetectionQuality(jsonScenario: JsonObject): Int =
        jsonScenario.getInt("detectionQuality") ?: DETECTION_QUALITY_DEFAULT_VALUE


    // ======================= EVENT

    open fun deserializeEvent(jsonEvent: JsonObject): EventEntity? {
        val id = jsonEvent.getLong("id", true) ?: return null
        val scenarioId = jsonEvent.getLong("scenarioId", true) ?: return null
        val type = deserializeEventType(jsonEvent) ?: return null

        val conditionOperator = jsonEvent.getInt("conditionOperator")
            ?.coerceIn(OPERATOR_LOWER_BOUND, OPERATOR_UPPER_BOUND)
            ?: OPERATOR_DEFAULT_VALUE

        var keepDetecting: Boolean? = null
        var cooldownMs: Long? = null
        if (type == EventType.IMAGE_EVENT) {
            keepDetecting = jsonEvent.getBoolean("keepDetecting") ?: false
            cooldownMs = jsonEvent.getLong("detectionCooldownMs") ?: 0L
        }

        return EventEntity(
            id = id,
            scenarioId = scenarioId,
            name = jsonEvent.getString("name") ?: "",
            conditionOperator = conditionOperator,
            priority = jsonEvent.getInt("priority")?.coerceAtLeast(0) ?: 0,
            enabledOnStart = jsonEvent.getBoolean("enabledOnStart") ?: true,
            type = type,
            keepDetecting = keepDetecting,
            detectionCooldownMs = cooldownMs,
        )
    }

    /** @return the type of event. */
    @VisibleForTesting(otherwise = VisibleForTesting.PROTECTED)
    open fun deserializeEventType(jsonEvent: JsonObject): EventType? =
        jsonEvent.getEnum<EventType>("type", shouldLogError = true)
}
