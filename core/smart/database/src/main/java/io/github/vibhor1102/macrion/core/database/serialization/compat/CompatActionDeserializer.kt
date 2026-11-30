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
import io.github.vibhor1102.macrion.core.base.interfaces.containsId
import io.github.vibhor1102.macrion.core.database.entity.ActionEntity
import io.github.vibhor1102.macrion.core.database.entity.ActionType
import io.github.vibhor1102.macrion.core.database.entity.ChangeCounterOperationType
import io.github.vibhor1102.macrion.core.database.entity.ClickPositionType
import io.github.vibhor1102.macrion.core.database.entity.CompleteActionEntity
import io.github.vibhor1102.macrion.core.database.entity.ConditionEntity
import io.github.vibhor1102.macrion.core.database.entity.CounterOperationValueType
import io.github.vibhor1102.macrion.core.database.entity.EventEntity
import io.github.vibhor1102.macrion.core.database.entity.EventToggleEntity
import io.github.vibhor1102.macrion.core.database.entity.EventToggleType
import io.github.vibhor1102.macrion.core.database.entity.IntentExtraEntity
import io.github.vibhor1102.macrion.core.database.entity.IntentExtraType
import io.github.vibhor1102.macrion.core.database.entity.SystemActionType

import kotlinx.serialization.json.JsonObject

/** Decodes legacy action rows and their child records. Older versions override the fields they stored differently. */
internal interface CompatActionDeserializer {

    fun deserializeCompleteAction(
        jsonCompleteAction: JsonObject,
        scenarioEvents: List<EventEntity>,
        eventConditions: List<ConditionEntity>,
        conditionsOperator: Int,
    ): CompleteActionEntity? {
        val actionEntity = jsonCompleteAction.getJsonObject("action")?.let { jsonAction ->
            deserializeAction(jsonAction, eventConditions, conditionsOperator)
        } ?: return null

        val extraEntityList = jsonCompleteAction.getJsonArray("intentExtras")
            ?.getListOf(::deserializeIntentExtra)
            ?: emptyList()

        val eventToggleList = jsonCompleteAction.getJsonArray("eventsToggle")
            ?.getListOf { jsonEventToggle -> deserializeEventToggle(jsonEventToggle, scenarioEvents)}
            ?: emptyList()

        return CompleteActionEntity(
            action = actionEntity,
            intentExtras = extraEntityList,
            eventsToggle = eventToggleList,
        )
    }

    @VisibleForTesting(otherwise = VisibleForTesting.PROTECTED)
    fun deserializeAction(
        jsonAction: JsonObject,
        eventConditions: List<ConditionEntity>,
        conditionsOperator: Int,
    ): ActionEntity? =
        when (deserializeActionType(jsonAction)) {
            ActionType.CLICK -> deserializeActionClick(jsonAction, eventConditions, conditionsOperator)
            ActionType.SWIPE -> deserializeActionSwipe(jsonAction)
            ActionType.PAUSE -> deserializeActionPause(jsonAction)
            ActionType.INTENT -> deserializeActionIntent(jsonAction)
            ActionType.TOGGLE_EVENT -> deserializeActionToggleEvent(jsonAction)
            ActionType.CHANGE_COUNTER -> deserializeActionChangeCounter(jsonAction)
            ActionType.EXTERNAL_ACTION -> deserializeActionExternalAction(jsonAction)
            ActionType.NOTIFICATION -> deserializeActionNotification(jsonAction)
            ActionType.SYSTEM -> deserializeActionSystem(jsonAction)
            ActionType.TEXT -> deserializeActionSetText(jsonAction)
            ActionType.PLAY_SOUND -> deserializeActionPlaySound(jsonAction)
            ActionType.CAPTURE_SCREENSHOT -> deserializeActionCaptureScreenshot(jsonAction)
            ActionType.SPLIT_ACTION -> deserializeActionSplit(jsonAction)
            null -> null
        }

    @VisibleForTesting(otherwise = VisibleForTesting.PROTECTED)
    fun deserializeActionClick(
        jsonClick: JsonObject,
        eventConditions: List<ConditionEntity>,
        conditionsOperator: Int,
    ): ActionEntity? {
        val id = jsonClick.getLong("id", true) ?: return null
        val eventId = jsonClick.getLong("eventId", true) ?: return null

        val x: Int?
        val y: Int?
        val clickOnConditionId: Long?
        val clickPositionType = jsonClick.getEnum<ClickPositionType>("clickPositionType", true)
            ?: return null
        val clickOffsetX: Int?
        val clickOffsetY: Int?

        val isAndConditionsOperator = conditionsOperator == 1

        when (clickPositionType) {
            ClickPositionType.ON_DETECTED_CONDITION -> {
                x = null
                y = null
                clickOnConditionId = jsonClick.getLong("clickOnConditionId", isAndConditionsOperator)
                if (isAndConditionsOperator && (clickOnConditionId == null || !eventConditions.containsId(clickOnConditionId))) {
                    Log.w(TAG, "Can't deserialize action, clickOnConditionId is not valid.")
                    return null
                }
                clickOffsetX = jsonClick.getInt("clickOffsetX")
                clickOffsetY = jsonClick.getInt("clickOffsetY")
            }

            ClickPositionType.USER_SELECTED -> {
                x = jsonClick.getInt("x", true) ?: return null
                y = jsonClick.getInt("y", true) ?: return null
                clickOnConditionId = null
                clickOffsetX = null
                clickOffsetY = null
            }
        }

        return ActionEntity(
            id = id,
            eventId = eventId,
            name = jsonClick.getString("name") ?: "",
            priority = jsonClick.getInt("priority")?.coerceAtLeast(0) ?: 0,
            type = ActionType.CLICK,
            clickPositionType = clickPositionType,
            clickOnConditionId = clickOnConditionId,
            x = x,
            y = y,
            pressDuration = jsonClick.getLong("pressDuration")
                ?.coerceIn(DURATION_LOWER_BOUND..DURATION_GESTURE_UPPER_BOUND)
                ?: DEFAULT_CLICK_DURATION,
            clickOffsetX = clickOffsetX,
            clickOffsetY = clickOffsetY,
        )
    }

    @VisibleForTesting(otherwise = VisibleForTesting.PROTECTED)
    fun deserializeActionSwipe(jsonSwipe: JsonObject): ActionEntity? {
        val id = jsonSwipe.getLong("id", true) ?: return null
        val eventId = jsonSwipe.getLong("eventId", true) ?: return null
        val fromX = jsonSwipe.getInt("fromX", true) ?: return null
        val fromY = jsonSwipe.getInt("fromY", true) ?: return null
        val toX = jsonSwipe.getInt("toX", true) ?: return null
        val toY = jsonSwipe.getInt("toY", true) ?: return null

        return ActionEntity(
            id = id,
            eventId = eventId,
            name = jsonSwipe.getString("name") ?: "",
            priority = jsonSwipe.getInt("priority")?.coerceAtLeast(0) ?: 0,
            type = ActionType.SWIPE,
            fromX = fromX,
            fromY = fromY,
            toX = toX,
            toY = toY,
            swipeDuration = jsonSwipe.getLong("swipeDuration")
                ?.coerceIn(DURATION_LOWER_BOUND..DURATION_GESTURE_UPPER_BOUND)
                ?: DEFAULT_SWIPE_DURATION,
        )
    }

    @VisibleForTesting(otherwise = VisibleForTesting.PROTECTED)
    fun deserializeActionPause(jsonPause: JsonObject): ActionEntity? {
        val id = jsonPause.getLong("id", true) ?: return null
        val eventId = jsonPause.getLong("eventId", true) ?: return null

        return ActionEntity(
            id = id,
            eventId = eventId,
            name = jsonPause.getString("name") ?: "",
            priority = jsonPause.getInt("priority")?.coerceAtLeast(0) ?: 0,
            type = ActionType.PAUSE,
            pauseDuration = jsonPause.getLong("pauseDuration")?.coerceAtLeast(0) ?: DEFAULT_PAUSE_DURATION,
        )
    }

    @VisibleForTesting(otherwise = VisibleForTesting.PROTECTED)
    fun deserializeActionIntent(jsonIntent: JsonObject): ActionEntity? {
        val id = jsonIntent.getLong("id", true) ?: return null
        val eventId = jsonIntent.getLong("eventId", true) ?: return null
        val intentAction = jsonIntent.getString("intentAction", true) ?: return null

        return ActionEntity(
            id = id,
            eventId = eventId,
            name = jsonIntent.getString("name") ?: "",
            priority = jsonIntent.getInt("priority")?.coerceAtLeast(0) ?: 0,
            type = ActionType.INTENT,
            isAdvanced = jsonIntent.getBoolean("isAdvanced") ?: false,
            isBroadcast = jsonIntent.getBoolean("isBroadcast") ?: false,
            intentAction = intentAction,
            componentName = jsonIntent.getString("componentName"),
            flags = jsonIntent.getInt("flags")?.coerceAtLeast(0) ?: 0,
        )
    }

    @VisibleForTesting(otherwise = VisibleForTesting.PROTECTED)
    fun deserializeActionToggleEvent(jsonToggleEvent: JsonObject): ActionEntity? {
        val id = jsonToggleEvent.getLong("id", true) ?: return null
        val eventId = jsonToggleEvent.getLong("eventId", true) ?: return null
        val toggleAll = jsonToggleEvent.getBoolean("toggleAll") ?: return null

        return ActionEntity(
            id = id,
            eventId = eventId,
            name = jsonToggleEvent.getString("name") ?: "",
            priority = jsonToggleEvent.getInt("priority")?.coerceAtLeast(0) ?: 0,
            type = ActionType.TOGGLE_EVENT,
            toggleAll = toggleAll,
            toggleAllType = jsonToggleEvent.getEnum<EventToggleType>("toggleAllType"),
        )
    }

    @VisibleForTesting(otherwise = VisibleForTesting.PROTECTED)
    fun deserializeActionChangeCounter(jsonChangeCounter: JsonObject): ActionEntity? {
        val id = jsonChangeCounter.getLong("id", true) ?: return null
        val eventId = jsonChangeCounter.getLong("eventId", true) ?: return null
        val counterName = jsonChangeCounter.getString("counterName") ?: return null
        val counterOperation = jsonChangeCounter.getEnum<ChangeCounterOperationType>("counterOperation") ?: return null

        val counterOperationValueType = jsonChangeCounter.getEnum<CounterOperationValueType>("counterOperationValueType")
            ?: CounterOperationValueType.NUMBER
        val counterOperationCounterName = jsonChangeCounter.getString("counterOperationCounterName") ?: ""

        return ActionEntity(
            id = id,
            eventId = eventId,
            name = jsonChangeCounter.getString("name") ?: "",
            priority = jsonChangeCounter.getInt("priority")?.coerceAtLeast(0) ?: 0,
            type = ActionType.CHANGE_COUNTER,
            counterName = counterName,
            counterOperation = counterOperation,
            counterOperationValueType = counterOperationValueType,
            counterOperationValue = deserializeCounterActionValue(jsonChangeCounter),
            counterOperationCounterName = counterOperationCounterName,
        )
    }

    @VisibleForTesting(otherwise = VisibleForTesting.PROTECTED)
    fun deserializeActionExternalAction(jsonExternalAction: JsonObject): ActionEntity? {
        val id = jsonExternalAction.getLong("id", true) ?: return null
        val eventId = jsonExternalAction.getLong("eventId", true) ?: return null
        val externalActionName = jsonExternalAction.getString("externalActionName", true)?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return null

        return ActionEntity(
            id = id,
            eventId = eventId,
            name = jsonExternalAction.getString("name") ?: "",
            priority = jsonExternalAction.getInt("priority")?.coerceAtLeast(0) ?: 0,
            type = ActionType.EXTERNAL_ACTION,
            externalActionName = externalActionName,
        )
    }

    @VisibleForTesting(otherwise = VisibleForTesting.PROTECTED)
    fun deserializeActionNotification(jsonNotification: JsonObject): ActionEntity? {
        val id = jsonNotification.getLong("id", true) ?: return null
        val eventId = jsonNotification.getLong("eventId", true) ?: return null
        val channelImportance = jsonNotification.getInt("notificationImportance") ?: return null

        return ActionEntity(
            id = id,
            eventId = eventId,
            name = jsonNotification.getString("name") ?: "",
            priority = jsonNotification.getInt("priority")?.coerceAtLeast(0) ?: 0,
            type = ActionType.NOTIFICATION,
            notificationImportance = channelImportance,
            notificationMessageText = jsonNotification.getString("notificationMessageText") ?: "",
        )
    }

    @VisibleForTesting(otherwise = VisibleForTesting.PROTECTED)
    fun deserializeActionSystem(jsonSystem: JsonObject): ActionEntity? {
        val id = jsonSystem.getLong("id", true) ?: return null
        val eventId = jsonSystem.getLong("eventId", true) ?: return null
        val type = jsonSystem.getEnum<SystemActionType>("systemActionType") ?: return null

        return ActionEntity(
            id = id,
            eventId = eventId,
            name = jsonSystem.getString("name") ?: "",
            priority = jsonSystem.getInt("priority")?.coerceAtLeast(0) ?: 0,
            type = ActionType.SYSTEM,
            systemActionType = type,
        )
    }

    @VisibleForTesting(otherwise = VisibleForTesting.PROTECTED)
    fun deserializeActionSetText(jsonSetText: JsonObject): ActionEntity? {
        val id = jsonSetText.getLong("id", true) ?: return null
        val eventId = jsonSetText.getLong("eventId", true) ?: return null

        return ActionEntity(
            id = id,
            eventId = eventId,
            name = jsonSetText.getString("name") ?: "",
            priority = jsonSetText.getInt("priority")?.coerceAtLeast(0) ?: 0,
            type = ActionType.TEXT,
            textValue = jsonSetText.getString("textValue") ?: "",
            textValidateInput = jsonSetText.getBoolean("textValidateInput") ?: false,
        )
    }

    fun deserializeActionPlaySound(jsonPlaySound: JsonObject): ActionEntity? {
        val id = jsonPlaySound.getLong("id", true) ?: return null
        val eventId = jsonPlaySound.getLong("eventId", true) ?: return null

        return ActionEntity(
            id = id,
            eventId = eventId,
            name = jsonPlaySound.getString("name") ?: "",
            priority = jsonPlaySound.getInt("priority")?.coerceAtLeast(0) ?: 0,
            type = ActionType.PLAY_SOUND,
            soundUri = jsonPlaySound.getString("soundUri"),
            soundTitle = jsonPlaySound.getString("soundTitle"),
        )
    }

    fun deserializeActionCaptureScreenshot(jsonCaptureScreenshot: JsonObject): ActionEntity? {
        val id = jsonCaptureScreenshot.getLong("id", true) ?: return null
        val eventId = jsonCaptureScreenshot.getLong("eventId", true) ?: return null

        return ActionEntity(
            id = id,
            eventId = eventId,
            name = jsonCaptureScreenshot.getString("name") ?: "",
            priority = jsonCaptureScreenshot.getInt("priority")?.coerceAtLeast(0) ?: 0,
            type = ActionType.CAPTURE_SCREENSHOT,
            screenshotFolderUri = jsonCaptureScreenshot.getString("screenshotFolderUri"),
            screenshotFolderName = jsonCaptureScreenshot.getString("screenshotFolderName"),
        )
    }

    @VisibleForTesting(otherwise = VisibleForTesting.PROTECTED)
    fun deserializeActionSplit(jsonSplit: JsonObject): ActionEntity? {
        val id = jsonSplit.getLong("id", true) ?: return null
        val eventId = jsonSplit.getLong("eventId", true) ?: return null

        return ActionEntity(
            id = id,
            eventId = eventId,
            name = jsonSplit.getString("name") ?: "",
            priority = jsonSplit.getInt("priority")?.coerceAtLeast(0) ?: 0,
            type = ActionType.SPLIT_ACTION,
        )
    }

    /** @return the type of action. */
    @VisibleForTesting(otherwise = VisibleForTesting.PROTECTED)
    fun deserializeActionType(jsonAction: JsonObject): ActionType? =
        jsonAction.getEnum<ActionType>("type", shouldLogError = true)


    // ======================= INTENT EXTRA

    /** @return the deserialized intent extra. */
    @VisibleForTesting(otherwise = VisibleForTesting.PROTECTED)
    fun deserializeIntentExtra(jsonExtra: JsonObject): IntentExtraEntity? {
        val id = jsonExtra.getLong("id", true) ?: return null
        val actionId = jsonExtra.getLong("actionId", true) ?: return null
        val type = jsonExtra.getEnum<IntentExtraType>("type", true) ?: return null
        val key = jsonExtra.getString("key", true) ?: return null
        val value = jsonExtra.getString("value", true) ?: return null

        return IntentExtraEntity(id, actionId, type, key, value)
    }


    // ======================= EVENT TOGGLE

    /** @return the deserialized event toggle. */
    @VisibleForTesting(otherwise = VisibleForTesting.PROTECTED)
    fun deserializeEventToggle(jsonExtra: JsonObject, scenarioEvents: List<EventEntity>): EventToggleEntity? {
        val id = jsonExtra.getLong("id", true) ?: return null
        val actionId = jsonExtra.getLong("actionId", true) ?: return null
        val type = jsonExtra.getEnum<EventToggleType>("type", true) ?: return null
        val toggleEventId = jsonExtra.getLong("toggleEventId", true) ?: return null

        if (!scenarioEvents.containsId(toggleEventId)) {
            Log.w(TAG, "Can't deserialize event toggle, toggleEventId is not valid.")
            return null
        }

        return EventToggleEntity(id, actionId, type, toggleEventId)
    }

    @VisibleForTesting(otherwise = VisibleForTesting.PROTECTED)
    fun deserializeCounterActionValue(jsonCounterCondition: JsonObject): Double =
        jsonCounterCondition.getDouble("counterOperationValue") ?: 0.0
}

/** The minimum value for all durations. */
internal const val DURATION_LOWER_BOUND = 1L
/** The maximum value for all gestures durations. */
internal const val DURATION_GESTURE_UPPER_BOUND = 59_999L
/** Default click duration in ms on compat deserialization. */
internal const val DEFAULT_CLICK_DURATION = 1L
/** Default swipe duration in ms on compat deserialization. */
private const val DEFAULT_SWIPE_DURATION = 250L
/** Default pause duration in ms on compat deserialization. */
private const val DEFAULT_PAUSE_DURATION = 50L
private const val TAG = "DeserializerCompat"
