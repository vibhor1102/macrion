package io.github.vibhor1102.macrion.core.domain.model.action.mapper

import android.content.ComponentName
import io.github.vibhor1102.macrion.core.domain.model.action.PositionCounters
import android.graphics.Point
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.database.entity.ActionEntity
import io.github.vibhor1102.macrion.core.database.entity.ActionType
import io.github.vibhor1102.macrion.core.database.entity.ChangeCounterOperationType
import io.github.vibhor1102.macrion.core.database.entity.ClickPositionType
import io.github.vibhor1102.macrion.core.database.entity.CompleteActionEntity
import io.github.vibhor1102.macrion.core.database.entity.EventToggleEntity
import io.github.vibhor1102.macrion.core.database.entity.EventToggleType
import io.github.vibhor1102.macrion.core.database.entity.IntentExtraEntity
import io.github.vibhor1102.macrion.core.database.entity.SplitActionItemEntity
import io.github.vibhor1102.macrion.core.database.entity.SystemActionType
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.ChangeCounter
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.action.Intent
import io.github.vibhor1102.macrion.core.domain.model.action.Notification
import io.github.vibhor1102.macrion.core.domain.model.action.Pause
import io.github.vibhor1102.macrion.core.domain.model.action.SetText
import io.github.vibhor1102.macrion.core.domain.model.action.Swipe
import io.github.vibhor1102.macrion.core.domain.model.action.SystemAction
import io.github.vibhor1102.macrion.core.domain.model.action.ToggleEvent
import io.github.vibhor1102.macrion.core.domain.model.action.intent.toDomainIntentExtra
import io.github.vibhor1102.macrion.core.domain.model.action.toggleevent.toDomain
import io.github.vibhor1102.macrion.core.domain.model.action.ExternalAction
import io.github.vibhor1102.macrion.core.domain.model.action.PlaySound
import io.github.vibhor1102.macrion.core.domain.model.action.CaptureScreenshot
import io.github.vibhor1102.macrion.core.domain.model.action.SplitAction

/** Convert an Action entity into a Domain Action. */
internal fun CompleteActionEntity.toDomain(cleanIds: Boolean = false): Action =
    action.toDomain(
        intentExtras = intentExtras,
        eventsToggle = eventsToggle,
        splitItems = splitItems,
        cleanIds = cleanIds,
    )

/**
 * Convert an [ActionEntity] and its child rows into a domain [Action] without allocating a
 * [CompleteActionEntity] wrapper.
 */
internal fun ActionEntity.toDomain(
    intentExtras: List<IntentExtraEntity>,
    eventsToggle: List<EventToggleEntity>,
    splitItems: List<SplitActionItemEntity>,
    cleanIds: Boolean = false,
): Action = when (type) {
    ActionType.CLICK -> toDomainClick(cleanIds)
    ActionType.SWIPE -> toDomainSwipe(cleanIds)
    ActionType.PAUSE -> toDomainPause(cleanIds)
    ActionType.INTENT -> toDomainIntent(intentExtras, cleanIds)
    ActionType.TOGGLE_EVENT -> toDomainToggleEvent(eventsToggle, cleanIds)
    ActionType.CHANGE_COUNTER -> toDomainChangeCounter(cleanIds)
    ActionType.EXTERNAL_ACTION -> toDomainExternalAction(cleanIds)
    ActionType.NOTIFICATION -> toDomainNotification(cleanIds)
    ActionType.SYSTEM -> toDomainSystem(cleanIds)
    ActionType.TEXT -> toDomainSetText(cleanIds)
    ActionType.PLAY_SOUND -> toDomainPlaySound(cleanIds)
    ActionType.CAPTURE_SCREENSHOT -> toDomainCaptureScreenshot(cleanIds)
    ActionType.SPLIT_ACTION -> toDomainSplitAction(splitItems, cleanIds)
}

private fun ActionEntity.toDomainClick(cleanIds: Boolean = false) = Click(
    id = Identifier(id = id, asTemporary = cleanIds),
    eventId = Identifier(id = eventId, asTemporary = cleanIds),
    name = name,
    priority = priority,
    pressDuration = pressDuration!!,
    positionType = clickPositionType!!.toDomain(),
    position = getPositionIfValid(x, y),
    positionCounters = positionCounters?.let { PositionCounters(it.x, it.y) },
    clickOnConditionId = clickOnConditionId?.let { Identifier(id = it, asTemporary = cleanIds) },
    clickOffset =
        if (clickOffsetX != null && clickOffsetY != null) Point(clickOffsetX!!, clickOffsetY!!)
        else null,
    waitBeforeMs = waitBeforeMs,
    waitAfterMs = waitAfterMs,
)

private fun ActionEntity.toDomainSwipe(cleanIds: Boolean = false) = Swipe(
    id = Identifier(id = id, asTemporary = cleanIds),
    eventId = Identifier(id = eventId, asTemporary = cleanIds),
    name = name,
    priority = priority,
    swipeDuration = swipeDuration!!,
    from = getPositionIfValid(fromX, fromY),
    to = getPositionIfValid(toX, toY),
    path = swipePath,
    fromCounters = fromCounters?.let { PositionCounters(it.x, it.y) },
    toCounters = toCounters?.let { PositionCounters(it.x, it.y) },
    waitBeforeMs = waitBeforeMs,
    waitAfterMs = waitAfterMs,
)

private fun ActionEntity.toDomainPause(cleanIds: Boolean = false) = Pause(
    id = Identifier(id = id, asTemporary = cleanIds),
    eventId = Identifier(id = eventId, asTemporary = cleanIds),
    name = name,
    priority = priority,
    pauseDuration = pauseDuration!!,
)

private fun ActionEntity.toDomainIntent(
    intentExtras: List<IntentExtraEntity>,
    cleanIds: Boolean = false,
) = Intent(
    id = Identifier(id = id, asTemporary = cleanIds),
    eventId = Identifier(id = eventId, asTemporary = cleanIds),
    name = name,
    priority = priority,
    isAdvanced = isAdvanced,
    isBroadcast = isBroadcast ?: false,
    intentAction = intentAction,
    componentName = componentName.toComponentName(),
    flags = flags,
    extras = intentExtras.map { it.toDomainIntentExtra(cleanIds) }.toMutableList(),
)

private fun ActionEntity.toDomainToggleEvent(
    eventsToggle: List<EventToggleEntity>,
    cleanIds: Boolean = false,
) = ToggleEvent(
    id = Identifier(id = id, asTemporary = cleanIds),
    eventId = Identifier(id = eventId, asTemporary = cleanIds),
    name = name,
    priority = priority,
    toggleAll = toggleAll == true,
    toggleAllType = toggleAllType?.toDomain(),
    eventToggles = eventsToggle.map { it.toDomain(cleanIds) }.toMutableList(),
)

private fun ActionEntity.toDomainChangeCounter(cleanIds: Boolean = false) = ChangeCounter(
    id = Identifier(id = id, asTemporary = cleanIds),
    eventId = Identifier(id = eventId, asTemporary = cleanIds),
    name = name,
    priority = priority,
    counterName = counterName!!,
    operation = counterOperation!!.toDomain(),
    operationValue = CounterOperationValue.getCounterOperationValue(
        type = counterOperationValueType,
        numberValue = counterOperationValue,
        counterName = counterOperationCounterName,
        conditionId = counterOperationConditionId?.let { Identifier(id = it, asTemporary = cleanIds) },
        coordinate = counterOperationConditionPositionType,
    ),
)

private fun ActionEntity.toDomainExternalAction(cleanIds: Boolean = false) = ExternalAction(
    id = Identifier(id = id, asTemporary = cleanIds),
    eventId = Identifier(id = eventId, asTemporary = cleanIds),
    name = name,
    priority = priority,
    externalActionName = externalActionName ?: "",
)

private fun ActionEntity.toDomainNotification(cleanIds: Boolean = false) = Notification(
    id = Identifier(id = id, asTemporary = cleanIds),
    eventId = Identifier(id = eventId, asTemporary = cleanIds),
    name = name,
    priority = priority,
    channelImportance = notificationImportance!!,
    messageText = notificationMessageText!!,
)

private fun ActionEntity.toDomainSystem(cleanIds: Boolean = false) = SystemAction(
    id = Identifier(id = id, asTemporary = cleanIds),
    eventId = Identifier(id = eventId, asTemporary = cleanIds),
    name = name,
    priority = priority,
    type = systemActionType?.toDomain()!!,
)

private fun ActionEntity.toDomainSetText(cleanIds: Boolean = false) = SetText(
    id = Identifier(id = id, asTemporary = cleanIds),
    eventId = Identifier(id = eventId, asTemporary = cleanIds),
    name = name,
    priority = priority,
    text = textValue ?: "",
    validateInput = textValidateInput ?: false,
)

private fun ActionEntity.toDomainPlaySound(cleanIds: Boolean = false) = PlaySound(
    id = Identifier(id = id, asTemporary = cleanIds),
    eventId = Identifier(id = eventId, asTemporary = cleanIds),
    name = name,
    priority = priority,
    soundUri = soundUri,
    soundTitle = soundTitle,
)

private fun ActionEntity.toDomainCaptureScreenshot(cleanIds: Boolean = false) = CaptureScreenshot(
    id = Identifier(id = id, asTemporary = cleanIds),
    eventId = Identifier(id = eventId, asTemporary = cleanIds),
    name = name,
    priority = priority,
    screenshotFolderUri = screenshotFolderUri,
    screenshotFolderName = screenshotFolderName,
)

private fun ClickPositionType.toDomain(): Click.PositionType =
    Click.PositionType.valueOf(name)

private fun EventToggleType.toDomain(): ToggleEvent.ToggleType =
    ToggleEvent.ToggleType.valueOf(name)

private fun ChangeCounterOperationType.toDomain(): ChangeCounter.OperationType =
    ChangeCounter.OperationType.valueOf(name)

private fun SystemActionType.toDomain(): SystemAction.Type =
    SystemAction.Type.valueOf(name)

private fun String?.toComponentName(): ComponentName? = this?.let {
    ComponentName.unflattenFromString(it)
}

private fun getPositionIfValid(x: Int?, y: Int?): Point? =
    if (x != null && y != null) Point(x, y) else null

private fun ActionEntity.toDomainSplitAction(
    splitItems: List<SplitActionItemEntity>,
    cleanIds: Boolean = false,
) = SplitAction(
    id = Identifier(id = id, asTemporary = cleanIds),
    eventId = Identifier(id = eventId, asTemporary = cleanIds),
    name = name,
    priority = priority,
    subActions = splitItems.sortedBy { it.priority }.map { item ->
        when (item.type) {
            ActionType.SWIPE -> Swipe(
                id = Identifier(id = item.id, asTemporary = cleanIds),
                eventId = Identifier(id = eventId, asTemporary = cleanIds),
                name = item.name ?: "Swipe ${item.priority + 1}",
                priority = item.priority,
                swipeDuration = item.duration,
                from = getPositionIfValid(item.fromX, item.fromY),
                to = getPositionIfValid(item.toX, item.toY),
                path = item.swipePath,
                fromCounters = item.fromCounters?.let { PositionCounters(it.x, it.y) },
                toCounters = item.toCounters?.let { PositionCounters(it.x, it.y) },
                waitBeforeMs = item.startOffset.takeIf { it > 0 },
                waitAfterMs = item.waitAfterMs,
            )
            ActionType.CLICK -> Click(
                id = Identifier(id = item.id, asTemporary = cleanIds),
                eventId = Identifier(id = eventId, asTemporary = cleanIds),
                name = item.name ?: "Click ${item.priority + 1}",
                priority = item.priority,
                pressDuration = item.duration ?: 50L,
                positionType = item.clickPositionType?.let { Click.PositionType.valueOf(it.name) } ?: Click.PositionType.USER_SELECTED,
                clickOnConditionId = item.clickOnConditionId?.let { Identifier(id = it, asTemporary = cleanIds) },
                clickOffset = getPositionIfValid(item.clickOffsetX, item.clickOffsetY),
                position = getPositionIfValid(item.fromX, item.fromY),
                positionCounters = item.positionCounters?.let { PositionCounters(it.x, it.y) },
                waitBeforeMs = item.startOffset.takeIf { it > 0 },
                waitAfterMs = item.waitAfterMs,
            )
            else -> Swipe(
                id = Identifier(id = item.id, asTemporary = cleanIds),
                eventId = Identifier(id = eventId, asTemporary = cleanIds),
                name = item.name ?: "Swipe ${item.priority + 1}",
                priority = item.priority,
                swipeDuration = item.duration,
                from = getPositionIfValid(item.fromX, item.fromY),
                to = getPositionIfValid(item.toX, item.toY),
                path = item.swipePath,
                fromCounters = item.fromCounters?.let { PositionCounters(it.x, it.y) },
                toCounters = item.toCounters?.let { PositionCounters(it.x, it.y) },
                waitBeforeMs = item.startOffset.takeIf { it > 0 },
                waitAfterMs = item.waitAfterMs,
            )
        }
    }
)
