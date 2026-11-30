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

import androidx.annotation.VisibleForTesting

import io.github.vibhor1102.macrion.core.base.extensions.getBoolean
import io.github.vibhor1102.macrion.core.base.extensions.getDouble
import io.github.vibhor1102.macrion.core.base.extensions.getEnum
import io.github.vibhor1102.macrion.core.base.extensions.getInt
import io.github.vibhor1102.macrion.core.base.extensions.getLong
import io.github.vibhor1102.macrion.core.base.extensions.getString
import io.github.vibhor1102.macrion.core.base.extensions.getRect
import io.github.vibhor1102.macrion.core.database.entity.ConditionEntity
import io.github.vibhor1102.macrion.core.database.entity.ConditionType
import io.github.vibhor1102.macrion.core.database.entity.CounterComparisonOperation
import io.github.vibhor1102.macrion.core.database.entity.CounterOperationValueType
import io.github.vibhor1102.macrion.core.database.entity.NumberFormatType

import kotlinx.serialization.json.JsonObject

/** Decodes legacy condition rows. Older versions override their condition types and field rules. */
internal interface CompatConditionDeserializer {

    /** @return the deserialized condition list. */
    @VisibleForTesting(otherwise = VisibleForTesting.PROTECTED)
    fun deserializeCondition(jsonCondition: JsonObject): ConditionEntity? =
        when (deserializeConditionType(jsonCondition)) {
            ConditionType.ON_BROADCAST_RECEIVED -> deserializeConditionBroadcastReceived(jsonCondition)
            ConditionType.ON_COLOR_DETECTED -> deserializeConditionColorDetected(jsonCondition)
            ConditionType.ON_COUNTER_REACHED -> deserializeConditionCounterReached(jsonCondition)
            ConditionType.ON_IMAGE_DETECTED -> deserializeConditionImageDetected(jsonCondition)
            ConditionType.ON_NUMBER_DETECTED -> deserializeConditionNumberDetected(jsonCondition)
            ConditionType.ON_TEXT_DETECTED -> deserializeConditionTextDetected(jsonCondition)
            ConditionType.ON_TIMER_REACHED -> deserializeConditionTimerReached(jsonCondition)
            null -> null
        }

    /** @return the type of condition. */
    @VisibleForTesting(otherwise = VisibleForTesting.PROTECTED)
    fun deserializeConditionImageDetected(jsonCondition: JsonObject): ConditionEntity? {
        val id = jsonCondition.getLong("id", true) ?: return null
        val eventId = jsonCondition.getLong("eventId", true) ?: return null
        val area = jsonCondition.getRect("areaLeft", "areaTop", "areaRight", "areaBottom")
            ?: return null
        val path = jsonCondition.getString("path", true) ?: return null

        return ConditionEntity(
            id = id,
            eventId = eventId,
            name = jsonCondition.getString("name") ?: "",
            priority = jsonCondition.getInt("priority") ?: 0,
            type = ConditionType.ON_IMAGE_DETECTED,
            path = path,
            areaLeft = area.left,
            areaTop = area.top,
            areaRight = area.right,
            areaBottom = area.bottom,
            shouldBeDetected = jsonCondition.getBoolean("shouldBeDetected") ?: true,
            detectionType = jsonCondition.getInt("detectionType")
                ?.coerceIn(DETECTION_TYPE_LOWER_BOUND, DETECTION_TYPE_UPPER_BOUND)
                ?: DETECTION_TYPE_DEFAULT_VALUE,
            threshold = jsonCondition.getInt("threshold")
                ?.coerceIn(CONDITION_THRESHOLD_LOWER_BOUND, CONDITION_THRESHOLD_UPPER_BOUND)
                ?: CONDITION_THRESHOLD_DEFAULT_VALUE,
            detectionAreaLeft = jsonCondition.getInt("detectionAreaLeft"),
            detectionAreaTop = jsonCondition.getInt("detectionAreaTop"),
            detectionAreaRight = jsonCondition.getInt("detectionAreaRight"),
            detectionAreaBottom = jsonCondition.getInt("detectionAreaBottom"),
            computeRate = jsonCondition.getDouble("computeRate") ?: 0.0,
        )
    }

    @VisibleForTesting(otherwise = VisibleForTesting.PROTECTED)
    fun deserializeConditionNumberDetected(jsonCondition: JsonObject): ConditionEntity? {
        val id = jsonCondition.getLong("id", true) ?: return null
        val eventId = jsonCondition.getLong("eventId", true) ?: return null
        val area = jsonCondition.getRect("detectionAreaLeft", "detectionAreaTop", "detectionAreaRight", "detectionAreaBottom")
            ?: return null

        val counterComparisonOperation = jsonCondition.getEnum<CounterComparisonOperation>("numberCounterComparisonOperation")
            ?: return null
        val counterOperationValueType = jsonCondition.getEnum<CounterOperationValueType>("numberCounterOperationValueType")
            ?: CounterOperationValueType.NUMBER
        val counterOperationValue = jsonCondition.getDouble("numberCounterValue") ?: 0.0
        val counterOperationCounterName = jsonCondition.getString("numberCounterOperationCounterName") ?: ""

        return ConditionEntity(
            id = id,
            eventId = eventId,
            name = jsonCondition.getString("name") ?: "",
            priority = 0,
            type = ConditionType.ON_NUMBER_DETECTED,
            detectionAreaLeft = area.left,
            detectionAreaTop = area.top,
            detectionAreaRight = area.right,
            detectionAreaBottom = area.bottom,
            numberCounterComparisonOperation = counterComparisonOperation,
            numberCounterOperationValueType = counterOperationValueType,
            numberCounterValue = counterOperationValue,
            numberCounterOperationCounterName = counterOperationCounterName,
            numberFormatType = jsonCondition.getEnum<NumberFormatType>("numberFormatType") ?: NumberFormatType.AUTO,
            threshold = jsonCondition.getInt("threshold")
                ?.coerceIn(CONDITION_THRESHOLD_LOWER_BOUND, CONDITION_THRESHOLD_UPPER_BOUND)
                ?: CONDITION_THRESHOLD_DEFAULT_VALUE,
            computeRate = jsonCondition.getDouble("computeRate") ?: 0.0,
        )
    }

    @VisibleForTesting(otherwise = VisibleForTesting.PROTECTED)
    fun deserializeConditionBroadcastReceived(jsonCondition: JsonObject): ConditionEntity? {
        val id = jsonCondition.getLong("id", true) ?: return null
        val eventId = jsonCondition.getLong("eventId", true) ?: return null
        val broadcastAction = jsonCondition.getString("broadcastAction") ?: return null

        return ConditionEntity(
            id = id,
            eventId = eventId,
            priority = 0,
            name = jsonCondition.getString("name") ?: "",
            type = ConditionType.ON_BROADCAST_RECEIVED,
            broadcastAction = broadcastAction,
        )
    }

    @VisibleForTesting(otherwise = VisibleForTesting.PROTECTED)
    fun deserializeConditionColorDetected(jsonCondition: JsonObject): ConditionEntity? {
        val id = jsonCondition.getLong("id", true) ?: return null
        val eventId = jsonCondition.getLong("eventId", true) ?: return null
        val colorRgba = jsonCondition.getInt("colorRgba") ?: return null
        val area = jsonCondition.getRect("detectionAreaLeft", "detectionAreaTop", "detectionAreaRight", "detectionAreaBottom")
            ?: return null

        return ConditionEntity(
            id = id,
            eventId = eventId,
            priority = 0,
            name = jsonCondition.getString("name") ?: "",
            type = ConditionType.ON_COLOR_DETECTED,
            shouldBeDetected = jsonCondition.getBoolean("shouldBeDetected") ?: true,
            colorRgba = colorRgba,
            threshold = jsonCondition.getInt("threshold")
                ?.coerceIn(CONDITION_THRESHOLD_LOWER_BOUND, CONDITION_THRESHOLD_UPPER_BOUND)
                ?: CONDITION_THRESHOLD_DEFAULT_VALUE,
            detectionAreaLeft = area.left,
            detectionAreaTop = area.top,
            detectionAreaRight = area.right,
            detectionAreaBottom = area.bottom,
            computeRate = jsonCondition.getDouble("computeRate") ?: 0.0,
        )
    }

    @VisibleForTesting(otherwise = VisibleForTesting.PROTECTED)
    fun deserializeConditionCounterReached(jsonCondition: JsonObject): ConditionEntity? {
        val id = jsonCondition.getLong("id", true) ?: return null
        val eventId = jsonCondition.getLong("eventId", true) ?: return null
        val counterName = jsonCondition.getString("counterName") ?: return null
        val counterComparisonOperation = jsonCondition.getEnum<CounterComparisonOperation>("counterComparisonOperation")
            ?: return null

        val counterOperationValueType = jsonCondition.getEnum<CounterOperationValueType>("counterOperationValueType")
            ?: CounterOperationValueType.NUMBER
        val counterOperationCounterName = jsonCondition.getString("counterOperationCounterName") ?: ""

        return ConditionEntity(
            id = id,
            eventId = eventId,
            name = jsonCondition.getString("name") ?: "",
            priority = 0,
            type = ConditionType.ON_COUNTER_REACHED,
            counterName = counterName,
            counterComparisonOperation = counterComparisonOperation,
            counterOperationValueType = counterOperationValueType,
            counterValue = deserializeCounterConditionValue(jsonCondition),
            counterOperationCounterName = counterOperationCounterName,
        )
    }

    @VisibleForTesting(otherwise = VisibleForTesting.PROTECTED)
    fun deserializeConditionTextDetected(jsonCondition: JsonObject): ConditionEntity? {
        val id = jsonCondition.getLong("id", true) ?: return null
        val eventId = jsonCondition.getLong("eventId", true) ?: return null
        val textToDetect = jsonCondition.getString("textToDetect") ?: return null
        val area = jsonCondition.getRect("detectionAreaLeft", "detectionAreaTop", "detectionAreaRight", "detectionAreaBottom")
            ?: return null

        return ConditionEntity(
            id = id,
            eventId = eventId,
            priority = 0,
            name = jsonCondition.getString("name") ?: "",
            type = ConditionType.ON_TEXT_DETECTED,
            shouldBeDetected = jsonCondition.getBoolean("shouldBeDetected") ?: true,
            textToDetect = textToDetect,
            threshold = jsonCondition.getInt("threshold")
                ?.coerceIn(CONDITION_THRESHOLD_LOWER_BOUND, CONDITION_THRESHOLD_UPPER_BOUND)
                ?: CONDITION_THRESHOLD_DEFAULT_VALUE,
            detectionAreaLeft = area.left,
            detectionAreaTop = area.top,
            detectionAreaRight = area.right,
            detectionAreaBottom = area.bottom,
            textAlphabet = jsonCondition.getString("textAlphabet") ?: "LATIN",
            computeRate = jsonCondition.getDouble("computeRate") ?: 0.0,
        )
    }

    @VisibleForTesting(otherwise = VisibleForTesting.PROTECTED)
    fun deserializeConditionTimerReached(jsonCondition: JsonObject): ConditionEntity? {
        val id = jsonCondition.getLong("id", true) ?: return null
        val eventId = jsonCondition.getLong("eventId", true) ?: return null
        val timerValueMs = jsonCondition.getLong("timerValueMs") ?: return null
        val restartWhenReached = jsonCondition.getBoolean("restartWhenReached") ?: return null

        return ConditionEntity(
            id = id,
            eventId = eventId,
            name = jsonCondition.getString("name") ?: "",
            priority = 0,
            type = ConditionType.ON_TIMER_REACHED,
            timerValueMs = timerValueMs,
            restartWhenReached = restartWhenReached,
        )
    }

    /** @return the type of condition. */
    @VisibleForTesting(otherwise = VisibleForTesting.PROTECTED)
    fun deserializeConditionType(jsonCondition: JsonObject): ConditionType? =
        jsonCondition.getEnum<ConditionType>("type", shouldLogError = true)


    @VisibleForTesting(otherwise = VisibleForTesting.PROTECTED)
    fun deserializeCounterConditionValue(jsonCounterCondition: JsonObject): Double =
        jsonCounterCondition.getDouble("counterValue") ?: 0.0
}

/** Detection type lower bound on compat deserialization. */
private const val DETECTION_TYPE_LOWER_BOUND = 1
/** Detection type upper bound on compat deserialization. */
private const val DETECTION_TYPE_UPPER_BOUND = 3
/** Detection type default value on compat deserialization. */
private const val DETECTION_TYPE_DEFAULT_VALUE = DETECTION_TYPE_LOWER_BOUND

/** Condition threshold lower bound on compat deserialization. */
private const val CONDITION_THRESHOLD_LOWER_BOUND = 0
/** Condition threshold upper bound on compat deserialization. */
private const val CONDITION_THRESHOLD_UPPER_BOUND = 20
/** Condition threshold default value on compat deserialization. */
private const val CONDITION_THRESHOLD_DEFAULT_VALUE = 4
