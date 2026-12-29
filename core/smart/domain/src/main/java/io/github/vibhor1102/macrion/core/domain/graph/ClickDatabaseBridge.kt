/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.domain.graph

import androidx.room.withTransaction
import io.github.vibhor1102.macrion.core.database.ClickDatabase
import io.github.vibhor1102.macrion.core.database.entity.ActionEntity
import io.github.vibhor1102.macrion.core.database.entity.ActionType
import io.github.vibhor1102.macrion.core.database.entity.CompleteActionEntity
import io.github.vibhor1102.macrion.core.database.entity.CompleteEventEntity
import io.github.vibhor1102.macrion.core.database.entity.CompleteScenario
import io.github.vibhor1102.macrion.core.database.entity.ConditionEntity
import io.github.vibhor1102.macrion.core.database.entity.ConditionType
import io.github.vibhor1102.macrion.core.database.entity.CountersEntity
import io.github.vibhor1102.macrion.core.database.entity.EventEntity
import io.github.vibhor1102.macrion.core.database.entity.EventToggleEntity
import io.github.vibhor1102.macrion.core.database.entity.IntentExtraEntity
import io.github.vibhor1102.macrion.core.database.entity.ScenarioEntity
import io.github.vibhor1102.macrion.core.database.entity.ScenarioFolderEntity
import io.github.vibhor1102.macrion.core.database.entity.ScenarioStatsEntity
import io.github.vibhor1102.macrion.core.database.entity.SplitActionItemEntity

/**
 * Lossless bidirectional bridge between Room's 9-table normalized schema (`ClickDatabase`)
 * and the compact dense-ID compiled scenario graph (`CompiledScenarioSnapshot`).
 *
 * Also supports lazy single-event, single-condition, and single-action materialization
 * so callers never have to materialize an entire scenario just to inspect or edit one node.
 */
object ClickDatabaseBridge {

    /** Compile a real Room `ClickDatabase` scenario into an immutable CSG-v1 snapshot. */
    suspend fun compileFromClickDatabase(
        database: ClickDatabase,
        scenarioId: Long,
    ): CompiledScenarioSnapshot? = database.withTransaction {
        val complete = database.scenarioDao().getCompleteScenario(scenarioId) ?: return@withTransaction null
        val stats = database.scenarioDao().getScenarioStats(scenarioId).firstOrNull()
        compileFromCompleteScenario(complete, stats)
    }

    /** Compile a `CompleteScenario` (+ optional stats) into an immutable CSG-v1 snapshot. */
    fun compileFromCompleteScenario(
        complete: CompleteScenario,
        stats: ScenarioStatsEntity? = null,
        version: Long = 1L,
    ): CompiledScenarioSnapshot {
        val pool = StringPoolBuilder()
        val scenario = complete.scenario
        val nameId = pool.intern(scenario.name)

        // Folders
        val folderNameIds = IntArray(scenario.folders.size)
        val folderEventIndices = IntArray(scenario.folders.size)
        for (i in scenario.folders.indices) {
            folderNameIds[i] = pool.intern(scenario.folders[i].name)
            folderEventIndices[i] = scenario.folders[i].eventIndex
        }
        val folders = CompiledFolders(folderNameIds, folderEventIndices)

        // Counters
        val counterNameIds = IntArray(complete.counters.size)
        val counterValues = DoubleArray(complete.counters.size)
        for (i in complete.counters.indices) {
            counterNameIds[i] = pool.intern(complete.counters[i].name)
            counterValues[i] = complete.counters[i].startingValue
        }
        val counters = CompiledCounters(counterNameIds, counterValues)

        // First pass: assign dense event indices and count total children
        val eventCount = complete.events.size
        val eventDbIdToIdx = HashMap<Long, Int>(eventCount * 2)
        var totalConds = 0
        var totalActions = 0
        var totalExtras = 0
        var totalToggles = 0
        var totalSplits = 0
        for (e in 0 until eventCount) {
            val ev = complete.events[e]
            eventDbIdToIdx[ev.event.id] = e
            totalConds += ev.conditions.size
            totalActions += ev.actions.size
            for (a in ev.actions) {
                totalExtras += a.intentExtras.size
                totalToggles += a.eventsToggle.size
                totalSplits += a.splitItems.size
            }
        }

        // Events arrays
        val evDbIds = LongArray(eventCount)
        val evNameIds = IntArray(eventCount)
        val evOps = IntArray(eventCount)
        val evPrios = IntArray(eventCount)
        val evTypes = ByteArray(eventCount)
        val evFlags = ByteArray(eventCount)
        val evCooldowns = LongArray(eventCount)
        val evFolderIds = IntArray(eventCount)
        val evCondStart = IntArray(eventCount + 1)
        val evActionStart = IntArray(eventCount + 1)

        // Conditions arrays
        val condDbIdToIdx = HashMap<Long, Int>(totalConds * 2)
        val condDbIds = LongArray(totalConds)
        val condEventIdx = IntArray(totalConds)
        val condNameIds = IntArray(totalConds)
        val condTypes = ByteArray(totalConds)
        val condPrios = IntArray(totalConds)
        val condShouldDetect = ByteArray(totalConds)
        val condRates = DoubleArray(totalConds)
        val condImgPathIds = IntArray(totalConds)
        val condPayloadOffsets = IntArray(totalConds + 1)
        val condPayloadWriter = CsgWriter(totalConds * 16 + 16)

        var ci = 0
        for (e in 0 until eventCount) {
            val ce = complete.events[e]
            val ev = ce.event
            evDbIds[e] = ev.id
            evNameIds[e] = pool.intern(ev.name)
            evOps[e] = ev.conditionOperator
            evPrios[e] = ev.priority
            evTypes[e] = ev.type.ordinal.toByte()
            evFlags[e] = CompiledEvents.packFlags(ev.enabledOnStart, ev.keepDetecting, ev.detectionCooldownMs)
            evCooldowns[e] = ev.detectionCooldownMs ?: 0L
            evFolderIds[e] = pool.internOrNull(ev.folderName)
            evCondStart[e] = ci

            for (c in ce.conditions) {
                condDbIdToIdx[c.id] = ci
                condDbIds[ci] = c.id
                condEventIdx[ci] = e
                condNameIds[ci] = pool.intern(c.name)
                condTypes[ci] = c.type.ordinal.toByte()
                condPrios[ci] = c.priority
                condShouldDetect[ci] = when (c.shouldBeDetected) {
                    null -> 0
                    false -> 1
                    true -> 2
                }
                condRates[ci] = c.computeRate
                condImgPathIds[ci] = if (c.type == ConditionType.ON_IMAGE_DETECTED) pool.internOrNull(c.path) else NO_STRING
                condPayloadOffsets[ci] = condPayloadWriter.size
                writeConditionPayload(condPayloadWriter, c, pool)
                ci++
            }
        }
        evCondStart[eventCount] = ci
        condPayloadOffsets[totalConds] = condPayloadWriter.size

        // Actions + nested children arrays
        val actDbIds = LongArray(totalActions)
        val actEventIdx = IntArray(totalActions)
        val actPrios = IntArray(totalActions)
        val actNameIds = IntArray(totalActions)
        val actTypes = ByteArray(totalActions)
        val actClickCondIdx = IntArray(totalActions)
        val actClickCondDbId = LongArray(totalActions)
        val actCounterCondIdx = IntArray(totalActions)
        val actCounterCondDbId = LongArray(totalActions)
        val actExtraStart = IntArray(totalActions + 1)
        val actToggleStart = IntArray(totalActions + 1)
        val actSplitStart = IntArray(totalActions + 1)
        val actPayloadOffsets = IntArray(totalActions + 1)
        val actPayloadWriter = CsgWriter(totalActions * 20 + 16)

        val exDbIds = LongArray(totalExtras)
        val exTypes = ByteArray(totalExtras)
        val exKeyIds = IntArray(totalExtras)
        val exValIds = IntArray(totalExtras)

        val tgDbIds = LongArray(totalToggles)
        val tgTypes = ByteArray(totalToggles)
        val tgTargetIdx = IntArray(totalToggles)
        val tgTargetDbIds = LongArray(totalToggles)

        val spDbIds = LongArray(totalSplits)
        val spPrios = IntArray(totalSplits)
        val spNameIds = IntArray(totalSplits)
        val spTypes = ByteArray(totalSplits)
        val spClickCondIdx = IntArray(totalSplits)
        val spClickCondDbId = LongArray(totalSplits)
        val spPayloadOffsets = IntArray(totalSplits + 1)
        val spPayloadWriter = CsgWriter(totalSplits * 24 + 16)

        var ai = 0
        var ei = 0
        var ti = 0
        var si = 0
        for (e in 0 until eventCount) {
            evActionStart[e] = ai
            for (ca in complete.events[e].actions) {
                val a = ca.action
                actDbIds[ai] = a.id
                actEventIdx[ai] = e
                actPrios[ai] = a.priority
                actNameIds[ai] = pool.intern(a.name)
                actTypes[ai] = a.type.ordinal.toByte()

                val clickCondId = a.clickOnConditionId
                actClickCondDbId[ai] = clickCondId ?: NO_DB_ID_SENTINEL
                actClickCondIdx[ai] = if (clickCondId != null) (condDbIdToIdx[clickCondId] ?: NO_INDEX) else NO_INDEX

                val counterCondId = a.counterOperationConditionId
                actCounterCondDbId[ai] = counterCondId ?: NO_DB_ID_SENTINEL
                actCounterCondIdx[ai] = if (counterCondId != null) (condDbIdToIdx[counterCondId] ?: NO_INDEX) else NO_INDEX

                actPayloadOffsets[ai] = actPayloadWriter.size
                writeActionPayload(actPayloadWriter, a, pool)

                actExtraStart[ai] = ei
                for (ex in ca.intentExtras) {
                    exDbIds[ei] = ex.id
                    exTypes[ei] = ex.type.ordinal.toByte()
                    exKeyIds[ei] = pool.intern(ex.key)
                    exValIds[ei] = pool.intern(ex.value)
                    ei++
                }

                actToggleStart[ai] = ti
                for (tg in ca.eventsToggle) {
                    tgDbIds[ti] = tg.id
                    tgTypes[ti] = tg.type.ordinal.toByte()
                    tgTargetDbIds[ti] = tg.toggleEventId
                    tgTargetIdx[ti] = eventDbIdToIdx[tg.toggleEventId] ?: NO_INDEX
                    ti++
                }

                actSplitStart[ai] = si
                for (sp in ca.splitItems) {
                    spDbIds[si] = sp.id
                    spPrios[si] = sp.priority
                    spNameIds[si] = pool.internOrNull(sp.name)
                    spTypes[si] = sp.type.ordinal.toByte()
                    val spCondId = sp.clickOnConditionId
                    spClickCondDbId[si] = spCondId ?: NO_DB_ID_SENTINEL
                    spClickCondIdx[si] = if (spCondId != null) (condDbIdToIdx[spCondId] ?: NO_INDEX) else NO_INDEX
                    spPayloadOffsets[si] = spPayloadWriter.size
                    writeSplitItemPayload(spPayloadWriter, sp, pool)
                    si++
                }
                ai++
            }
        }
        evActionStart[eventCount] = ai
        actExtraStart[totalActions] = ei
        actToggleStart[totalActions] = ti
        actSplitStart[totalActions] = si
        actPayloadOffsets[totalActions] = actPayloadWriter.size
        spPayloadOffsets[totalSplits] = spPayloadWriter.size

        return CompiledScenarioSnapshot(
            scenarioId = scenario.id,
            version = version,
            nameId = nameId,
            detectionQuality = scenario.detectionQuality,
            computeRate = scenario.computeRate,
            randomize = scenario.randomize,
            keepScreenOn = scenario.keepScreenOn,
            lastStartTimestampMs = stats?.lastStartTimestampMs ?: 0L,
            startCount = stats?.startCount ?: 0L,
            strings = pool.build(),
            folders = folders,
            counters = counters,
            events = CompiledEvents(
                dbIds = evDbIds,
                nameIds = evNameIds,
                operators = evOps,
                priorities = evPrios,
                typeOrdinals = evTypes,
                flags = evFlags,
                cooldownMs = evCooldowns,
                folderNameIds = evFolderIds,
                conditionStart = evCondStart,
                actionStart = evActionStart,
            ),
            conditions = CompiledConditions(
                dbIds = condDbIds,
                eventIndices = condEventIdx,
                nameIds = condNameIds,
                typeOrdinals = condTypes,
                priorities = condPrios,
                shouldBeDetectedFlags = condShouldDetect,
                computeRates = condRates,
                imagePathIds = condImgPathIds,
                payloadBytes = condPayloadWriter.toByteArray(),
                payloadOffsets = condPayloadOffsets,
            ),
            actions = CompiledActions(
                dbIds = actDbIds,
                eventIndices = actEventIdx,
                priorities = actPrios,
                nameIds = actNameIds,
                typeOrdinals = actTypes,
                clickConditionIndices = actClickCondIdx,
                clickConditionDbIds = actClickCondDbId,
                counterConditionIndices = actCounterCondIdx,
                counterConditionDbIds = actCounterCondDbId,
                extraStart = actExtraStart,
                toggleStart = actToggleStart,
                splitStart = actSplitStart,
                payloadBytes = actPayloadWriter.toByteArray(),
                payloadOffsets = actPayloadOffsets,
            ),
            intentExtras = CompiledIntentExtras(exDbIds, exTypes, exKeyIds, exValIds),
            eventToggles = CompiledEventToggles(tgDbIds, tgTypes, tgTargetIdx, tgTargetDbIds),
            splitItems = CompiledSplitItems(
                spDbIds, spPrios, spNameIds, spTypes,
                spClickCondIdx, spClickCondDbId,
                spPayloadWriter.toByteArray(), spPayloadOffsets,
            ),
        )
    }

    /** Materialize a full `CompleteScenario` losslessly from a compiled snapshot. */
    fun materializeCompleteScenario(snapshot: CompiledScenarioSnapshot): CompleteScenario {
        val pool = snapshot.strings
        val folders = ArrayList<ScenarioFolderEntity>(snapshot.folders.size)
        for (i in 0 until snapshot.folders.size) {
            folders.add(ScenarioFolderEntity(pool.get(snapshot.folders.nameIds[i]), snapshot.folders.eventIndices[i]))
        }
        val scenario = ScenarioEntity(
            id = snapshot.scenarioId,
            name = snapshot.name,
            detectionQuality = snapshot.detectionQuality,
            computeRate = snapshot.computeRate,
            randomize = snapshot.randomize,
            keepScreenOn = snapshot.keepScreenOn,
            folders = folders,
        )
        val counters = ArrayList<CountersEntity>(snapshot.counters.size)
        for (i in 0 until snapshot.counters.size) {
            counters.add(
                CountersEntity(
                    name = pool.get(snapshot.counters.nameIds[i]),
                    scenarioId = snapshot.scenarioId,
                    startingValue = snapshot.counters.startingValues[i],
                )
            )
        }
        val events = ArrayList<CompleteEventEntity>(snapshot.events.size)
        for (e in 0 until snapshot.events.size) {
            events.add(materializeEvent(snapshot, e))
        }
        return CompleteScenario(scenario, events, counters)
    }

    /** Lazy single-event materialization: touches ONLY the CSR slice of event [eventIdx]. */
    fun materializeEvent(snapshot: CompiledScenarioSnapshot, eventIdx: Int): CompleteEventEntity {
        val evs = snapshot.events
        val pool = snapshot.strings
        val eventEntity = EventEntity(
            id = evs.dbIds[eventIdx],
            scenarioId = snapshot.scenarioId,
            name = pool.get(evs.nameIds[eventIdx]),
            conditionOperator = evs.operators[eventIdx],
            priority = evs.priorities[eventIdx],
            enabledOnStart = evs.enabledOnStart(eventIdx),
            type = evs.eventType(eventIdx),
            keepDetecting = evs.keepDetecting(eventIdx),
            detectionCooldownMs = evs.detectionCooldownMs(eventIdx),
            folderName = pool.getOrNull(evs.folderNameIds[eventIdx]),
        )
        val cStart = evs.conditionStart[eventIdx]
        val cEnd = evs.conditionStart[eventIdx + 1]
        val conditions = ArrayList<ConditionEntity>(cEnd - cStart)
        for (c in cStart until cEnd) conditions.add(materializeCondition(snapshot, c))

        val aStart = evs.actionStart[eventIdx]
        val aEnd = evs.actionStart[eventIdx + 1]
        val actions = ArrayList<CompleteActionEntity>(aEnd - aStart)
        for (a in aStart until aEnd) actions.add(materializeAction(snapshot, a))

        return CompleteEventEntity(eventEntity, actions, conditions)
    }

    /** Lazy single-condition materialization. */
    fun materializeCondition(snapshot: CompiledScenarioSnapshot, condIdx: Int): ConditionEntity {
        val conds = snapshot.conditions
        val pool = snapshot.strings
        val eventDbId = snapshot.events.dbIds[conds.eventIndices[condIdx]]
        val type = conds.type(condIdx)
        val r = conds.payloadReader(condIdx)
        val baseId = conds.dbIds[condIdx]
        val baseName = pool.get(conds.nameIds[condIdx])
        val basePriority = conds.priorities[condIdx]
        val shouldDetect = conds.shouldBeDetected(condIdx)
        val rate = conds.computeRates[condIdx]

        return when (type) {
            ConditionType.ON_IMAGE_DETECTED -> ConditionEntity(
                id = baseId, eventId = eventDbId, name = baseName, type = type,
                priority = basePriority, shouldBeDetected = shouldDetect, computeRate = rate,
                path = pool.getOrNull(conds.imagePathIds[condIdx]),
                areaLeft = r.readNullableInt(),
                areaTop = r.readNullableInt(),
                areaRight = r.readNullableInt(),
                areaBottom = r.readNullableInt(),
                threshold = r.readNullableInt(),
                detectionType = r.readNullableInt(),
                detectionAreaLeft = r.readNullableInt(),
                detectionAreaTop = r.readNullableInt(),
                detectionAreaRight = r.readNullableInt(),
                detectionAreaBottom = r.readNullableInt(),
            )
            ConditionType.ON_COLOR_DETECTED -> ConditionEntity(
                id = baseId, eventId = eventDbId, name = baseName, type = type,
                priority = basePriority, shouldBeDetected = shouldDetect, computeRate = rate,
                threshold = r.readNullableInt(),
                colorRgba = r.readNullableInt(),
                detectionAreaLeft = r.readNullableInt(),
                detectionAreaTop = r.readNullableInt(),
                detectionAreaRight = r.readNullableInt(),
                detectionAreaBottom = r.readNullableInt(),
            )
            ConditionType.ON_NUMBER_DETECTED -> ConditionEntity(
                id = baseId, eventId = eventDbId, name = baseName, type = type,
                priority = basePriority, shouldBeDetected = shouldDetect, computeRate = rate,
                threshold = r.readNullableInt(),
                detectionAreaLeft = r.readNullableInt(),
                detectionAreaTop = r.readNullableInt(),
                detectionAreaRight = r.readNullableInt(),
                detectionAreaBottom = r.readNullableInt(),
                numberCounterComparisonOperation = r.readNullableEnum(COUNTER_COMPARISON_OPS),
                numberCounterOperationValueType = r.readNullableEnum(COUNTER_OP_VALUE_TYPES),
                numberCounterValue = r.readNullableDouble(),
                numberCounterOperationCounterName = pool.getOrNull(r.readSignedVarInt()),
                numberFormatType = r.readNullableEnum(NUMBER_FORMAT_TYPES),
            )
            ConditionType.ON_TEXT_DETECTED -> ConditionEntity(
                id = baseId, eventId = eventDbId, name = baseName, type = type,
                priority = basePriority, shouldBeDetected = shouldDetect, computeRate = rate,
                threshold = r.readNullableInt(),
                detectionAreaLeft = r.readNullableInt(),
                detectionAreaTop = r.readNullableInt(),
                detectionAreaRight = r.readNullableInt(),
                detectionAreaBottom = r.readNullableInt(),
                textToDetect = pool.getOrNull(r.readSignedVarInt()),
                textAlphabet = pool.getOrNull(r.readSignedVarInt()),
            )
            ConditionType.ON_BROADCAST_RECEIVED -> ConditionEntity(
                id = baseId, eventId = eventDbId, name = baseName, type = type,
                priority = basePriority, shouldBeDetected = shouldDetect, computeRate = rate,
                broadcastAction = pool.getOrNull(r.readSignedVarInt()),
            )
            ConditionType.ON_COUNTER_REACHED -> ConditionEntity(
                id = baseId, eventId = eventDbId, name = baseName, type = type,
                priority = basePriority, shouldBeDetected = shouldDetect, computeRate = rate,
                counterName = pool.getOrNull(r.readSignedVarInt()),
                counterComparisonOperation = r.readNullableEnum(COUNTER_COMPARISON_OPS),
                counterOperationValueType = r.readNullableEnum(COUNTER_OP_VALUE_TYPES),
                counterValue = r.readNullableDouble(),
                counterOperationCounterName = pool.getOrNull(r.readSignedVarInt()),
            )
            ConditionType.ON_TIMER_REACHED -> ConditionEntity(
                id = baseId, eventId = eventDbId, name = baseName, type = type,
                priority = basePriority, shouldBeDetected = shouldDetect, computeRate = rate,
                timerValueMs = r.readNullableLong(),
                restartWhenReached = r.readNullableBoolean(),
            )
        }
    }

    /** Lazy single-action materialization. */
    fun materializeAction(snapshot: CompiledScenarioSnapshot, actionIdx: Int): CompleteActionEntity {
        val acts = snapshot.actions
        val pool = snapshot.strings
        val eventDbId = snapshot.events.dbIds[acts.eventIndices[actionIdx]]
        val type = acts.type(actionIdx)
        val r = acts.payloadReader(actionIdx)
        val baseId = acts.dbIds[actionIdx]
        val baseName = pool.get(acts.nameIds[actionIdx])
        val basePriority = acts.priorities[actionIdx]
        val clickCondId = acts.clickConditionDbIds[actionIdx].takeIf { it != NO_DB_ID_SENTINEL }
        val counterCondId = acts.counterConditionDbIds[actionIdx].takeIf { it != NO_DB_ID_SENTINEL }

        val actionEntity = when (type) {
            ActionType.CLICK -> ActionEntity(
                id = baseId, eventId = eventDbId, priority = basePriority, name = baseName, type = type,
                clickPositionType = r.readNullableEnum(CLICK_POSITION_TYPES),
                x = r.readNullableInt(),
                y = r.readNullableInt(),
                clickOnConditionId = clickCondId,
                pressDuration = r.readNullableLong(),
                clickOffsetX = r.readNullableInt(),
                clickOffsetY = r.readNullableInt(),
                waitBeforeMs = r.readNullableLong(),
                waitAfterMs = r.readNullableLong(),
                positionCounters = r.readPositionCounters(pool),
            )
            ActionType.SWIPE -> ActionEntity(
                id = baseId, eventId = eventDbId, priority = basePriority, name = baseName, type = type,
                fromX = r.readNullableInt(),
                fromY = r.readNullableInt(),
                toX = r.readNullableInt(),
                toY = r.readNullableInt(),
                swipeDuration = r.readNullableLong(),
                swipePath = r.readSwipePath(),
                waitBeforeMs = r.readNullableLong(),
                waitAfterMs = r.readNullableLong(),
                fromCounters = r.readPositionCounters(pool),
                toCounters = r.readPositionCounters(pool),
            )
            ActionType.PAUSE -> ActionEntity(
                id = baseId, eventId = eventDbId, priority = basePriority, name = baseName, type = type,
                pauseDuration = r.readNullableLong(),
            )
            ActionType.INTENT -> ActionEntity(
                id = baseId, eventId = eventDbId, priority = basePriority, name = baseName, type = type,
                isAdvanced = r.readNullableBoolean(),
                isBroadcast = r.readNullableBoolean(),
                intentAction = pool.getOrNull(r.readSignedVarInt()),
                componentName = pool.getOrNull(r.readSignedVarInt()),
                flags = r.readNullableInt(),
            )
            ActionType.TOGGLE_EVENT -> ActionEntity(
                id = baseId, eventId = eventDbId, priority = basePriority, name = baseName, type = type,
                toggleAll = r.readNullableBoolean(),
                toggleAllType = r.readNullableEnum(EVENT_TOGGLE_TYPES),
            )
            ActionType.CHANGE_COUNTER -> ActionEntity(
                id = baseId, eventId = eventDbId, priority = basePriority, name = baseName, type = type,
                counterName = pool.getOrNull(r.readSignedVarInt()),
                counterOperation = r.readNullableEnum(CHANGE_COUNTER_OPS),
                counterOperationValueType = r.readNullableEnum(COUNTER_OP_VALUE_TYPES),
                counterOperationValue = r.readNullableDouble(),
                counterOperationCounterName = pool.getOrNull(r.readSignedVarInt()),
                counterOperationConditionId = counterCondId,
                counterOperationConditionPositionType = r.readNullableEnum(COUNTER_POS_TYPES),
            )
            ActionType.NOTIFICATION -> ActionEntity(
                id = baseId, eventId = eventDbId, priority = basePriority, name = baseName, type = type,
                notificationMessageText = pool.getOrNull(r.readSignedVarInt()),
                notificationImportance = r.readNullableInt(),
            )
            ActionType.SYSTEM -> ActionEntity(
                id = baseId, eventId = eventDbId, priority = basePriority, name = baseName, type = type,
                systemActionType = r.readNullableEnum(SYSTEM_ACTION_TYPES),
            )
            ActionType.TEXT -> ActionEntity(
                id = baseId, eventId = eventDbId, priority = basePriority, name = baseName, type = type,
                textValue = pool.getOrNull(r.readSignedVarInt()),
                textValidateInput = r.readNullableBoolean(),
            )
            ActionType.EXTERNAL_ACTION -> ActionEntity(
                id = baseId, eventId = eventDbId, priority = basePriority, name = baseName, type = type,
                externalActionName = pool.getOrNull(r.readSignedVarInt()),
            )
            ActionType.PLAY_SOUND -> ActionEntity(
                id = baseId, eventId = eventDbId, priority = basePriority, name = baseName, type = type,
                soundUri = pool.getOrNull(r.readSignedVarInt()),
                soundTitle = pool.getOrNull(r.readSignedVarInt()),
            )
            ActionType.CAPTURE_SCREENSHOT -> ActionEntity(
                id = baseId, eventId = eventDbId, priority = basePriority, name = baseName, type = type,
                screenshotFolderUri = pool.getOrNull(r.readSignedVarInt()),
                screenshotFolderName = pool.getOrNull(r.readSignedVarInt()),
            )
            ActionType.SPLIT_ACTION -> ActionEntity(
                id = baseId, eventId = eventDbId, priority = basePriority, name = baseName, type = type,
            )
        }

        val exStart = acts.extraStart[actionIdx]
        val exEnd = acts.extraStart[actionIdx + 1]
        val extras = ArrayList<IntentExtraEntity>(exEnd - exStart)
        for (i in exStart until exEnd) {
            extras.add(
                IntentExtraEntity(
                    id = snapshot.intentExtras.dbIds[i],
                    actionId = baseId,
                    type = snapshot.intentExtras.type(i),
                    key = pool.get(snapshot.intentExtras.keyIds[i]),
                    value = pool.get(snapshot.intentExtras.valueIds[i]),
                )
            )
        }

        val tgStart = acts.toggleStart[actionIdx]
        val tgEnd = acts.toggleStart[actionIdx + 1]
        val toggles = ArrayList<EventToggleEntity>(tgEnd - tgStart)
        for (i in tgStart until tgEnd) {
            toggles.add(
                EventToggleEntity(
                    id = snapshot.eventToggles.dbIds[i],
                    actionId = baseId,
                    type = snapshot.eventToggles.type(i),
                    toggleEventId = snapshot.eventToggles.targetEventDbIds[i],
                )
            )
        }

        val spStart = acts.splitStart[actionIdx]
        val spEnd = acts.splitStart[actionIdx + 1]
        val splits = ArrayList<SplitActionItemEntity>(spEnd - spStart)
        for (i in spStart until spEnd) {
            val sr = snapshot.splitItems.payloadReader(i)
            val spClickCondId = snapshot.splitItems.clickConditionDbIds[i].takeIf { it != NO_DB_ID_SENTINEL }
            splits.add(
                SplitActionItemEntity(
                    id = snapshot.splitItems.dbIds[i],
                    actionId = baseId,
                    name = pool.getOrNull(snapshot.splitItems.nameIds[i]),
                    clickPositionType = sr.readNullableEnum(CLICK_POSITION_TYPES),
                    clickOnConditionId = spClickCondId,
                    clickOffsetX = sr.readNullableInt(),
                    clickOffsetY = sr.readNullableInt(),
                    priority = snapshot.splitItems.priorities[i],
                    type = snapshot.splitItems.type(i),
                    fromX = sr.readNullableInt(),
                    fromY = sr.readNullableInt(),
                    toX = sr.readNullableInt(),
                    toY = sr.readNullableInt(),
                    duration = sr.readNullableLong(),
                    swipePath = sr.readSwipePath(),
                    startOffset = sr.readSignedVarLong(),
                    waitAfterMs = sr.readNullableLong(),
                    positionCounters = sr.readPositionCounters(pool),
                    fromCounters = sr.readPositionCounters(pool),
                    toCounters = sr.readPositionCounters(pool),
                )
            )
        }

        return CompleteActionEntity(actionEntity, extras, toggles, splits)
    }

    /** Insert-only bridge used by fixtures. Production-facing exports go through the backend. */
    internal suspend fun exportToClickDatabase(
        database: ClickDatabase,
        snapshot: CompiledScenarioSnapshot,
        assignNewScenarioId: Boolean = false,
    ): Long = insertIntoRoom(database, materializeCompleteScenario(snapshot), snapshot.roomUsage(), assignNewScenarioId)

    internal suspend fun insertIntoRoom(
        database: ClickDatabase,
        complete: CompleteScenario,
        stats: ScenarioStatsEntity? = null,
        assignNewScenarioId: Boolean,
    ): Long = database.withTransaction {
        complete.requireLocalChildIds()
        val scenarioDao = database.scenarioDao()
        val eventDao = database.eventDao()
        val condDao = database.conditionDao()
        val actionDao = database.actionDao()
        val countersDao = database.countersDao()

        val targetScenarioId = scenarioDao.add(if (assignNewScenarioId) complete.scenario.copy(id = 0L) else complete.scenario)
        check(targetScenarioId > 0) { "Room scenario ID already exists: ${complete.scenario.id}" }

        // Insert events
        val eventEntities = complete.events.map {
            it.event.copy(id = if (assignNewScenarioId) 0L else it.event.id, scenarioId = targetScenarioId)
        }
        val insertedEventIds = if (eventEntities.isEmpty()) emptyList() else eventDao.addEvents(eventEntities)
        checkInserted("events", eventEntities.size, insertedEventIds)
        val eventIdMap = HashMap<Long, Long>(eventEntities.size * 2)
        for (i in complete.events.indices) {
            eventIdMap[complete.events[i].event.id] = insertedEventIds[i]
        }

        // Insert conditions
        val allConds = ArrayList<ConditionEntity>()
        val condOldIds = ArrayList<Long>()
        for (i in complete.events.indices) {
            val newEvId = insertedEventIds[i]
            for (c in complete.events[i].conditions) {
                condOldIds.add(c.id)
                allConds.add(c.copy(id = if (assignNewScenarioId) 0L else c.id, eventId = newEvId))
            }
        }
        val insertedCondIds = if (allConds.isEmpty()) emptyList() else condDao.addConditions(allConds)
        checkInserted("conditions", allConds.size, insertedCondIds)
        val condIdMap = HashMap<Long, Long>(allConds.size * 2)
        for (i in condOldIds.indices) {
            condIdMap[condOldIds[i]] = insertedCondIds[i]
        }

        // Insert actions with remapped condition refs
        val allActions = ArrayList<ActionEntity>()
        val allActionMeta = ArrayList<CompleteActionEntity>()
        for (i in complete.events.indices) {
            val newEvId = insertedEventIds[i]
            for (ca in complete.events[i].actions) {
                val a = ca.action
                allActionMeta.add(ca)
                allActions.add(
                    a.copy(
                        id = if (assignNewScenarioId) 0L else a.id,
                        eventId = newEvId,
                        clickOnConditionId = a.clickOnConditionId?.let(condIdMap::getValue),
                        counterOperationConditionId = a.counterOperationConditionId?.let(condIdMap::getValue),
                    )
                )
            }
        }
        val insertedActionIds = if (allActions.isEmpty()) emptyList() else actionDao.addActions(allActions)
        checkInserted("actions", allActions.size, insertedActionIds)

        val allExtras = ArrayList<IntentExtraEntity>()
        val allToggles = ArrayList<EventToggleEntity>()
        val allSplits = ArrayList<SplitActionItemEntity>()
        for (i in allActionMeta.indices) {
            val newActId = insertedActionIds[i]
            val ca = allActionMeta[i]
            for (ex in ca.intentExtras) {
                allExtras.add(ex.copy(id = if (assignNewScenarioId) 0L else ex.id, actionId = newActId))
            }
            for (tg in ca.eventsToggle) {
                allToggles.add(
                    tg.copy(
                        id = if (assignNewScenarioId) 0L else tg.id,
                        actionId = newActId,
                        toggleEventId = eventIdMap.getValue(tg.toggleEventId),
                    )
                )
            }
            for (sp in ca.splitItems) {
                allSplits.add(
                    sp.copy(
                        id = if (assignNewScenarioId) 0L else sp.id,
                        actionId = newActId,
                        clickOnConditionId = sp.clickOnConditionId?.let(condIdMap::getValue),
                    )
                )
            }
        }
        if (allExtras.isNotEmpty()) checkInserted("intent extras", allExtras.size, actionDao.addIntentExtras(allExtras))
        if (allToggles.isNotEmpty()) checkInserted("event toggles", allToggles.size, actionDao.addEventToggles(allToggles))
        if (allSplits.isNotEmpty()) checkInserted("split items", allSplits.size, actionDao.addSplitActionItems(allSplits))

        for (c in complete.counters) {
            countersDao.upsertCounter(c.copy(scenarioId = targetScenarioId))
        }

        if (stats != null) {
            val usage = stats.copy(id = 0L, scenarioId = targetScenarioId)
            scenarioDao.addScenarioStats(usage)
            val stored = scenarioDao.getScenarioStats(targetScenarioId).single()
            check(stored.lastStartTimestampMs == usage.lastStartTimestampMs && stored.startCount == usage.startCount)
        }

        targetScenarioId
    }

    private fun checkInserted(table: String, count: Int, ids: List<Long>) {
        check(ids.size == count && ids.all { it > 0 }) { "Could not insert every Room $table row" }
    }

    internal const val NO_DB_ID_SENTINEL: Long = Long.MIN_VALUE

    internal fun writeConditionPayload(w: CsgWriter, c: ConditionEntity, pool: StringPoolBuilder) {
        when (c.type) {
            ConditionType.ON_IMAGE_DETECTED -> {
                w.writeNullableInt(c.areaLeft)
                w.writeNullableInt(c.areaTop)
                w.writeNullableInt(c.areaRight)
                w.writeNullableInt(c.areaBottom)
                w.writeNullableInt(c.threshold)
                w.writeNullableInt(c.detectionType)
                w.writeNullableInt(c.detectionAreaLeft)
                w.writeNullableInt(c.detectionAreaTop)
                w.writeNullableInt(c.detectionAreaRight)
                w.writeNullableInt(c.detectionAreaBottom)
            }
            ConditionType.ON_COLOR_DETECTED -> {
                w.writeNullableInt(c.threshold)
                w.writeNullableInt(c.colorRgba)
                w.writeNullableInt(c.detectionAreaLeft)
                w.writeNullableInt(c.detectionAreaTop)
                w.writeNullableInt(c.detectionAreaRight)
                w.writeNullableInt(c.detectionAreaBottom)
            }
            ConditionType.ON_NUMBER_DETECTED -> {
                w.writeNullableInt(c.threshold)
                w.writeNullableInt(c.detectionAreaLeft)
                w.writeNullableInt(c.detectionAreaTop)
                w.writeNullableInt(c.detectionAreaRight)
                w.writeNullableInt(c.detectionAreaBottom)
                w.writeNullableEnumOrdinal(c.numberCounterComparisonOperation)
                w.writeNullableEnumOrdinal(c.numberCounterOperationValueType)
                w.writeNullableDouble(c.numberCounterValue)
                w.writeSignedVarInt(pool.internOrNull(c.numberCounterOperationCounterName))
                w.writeNullableEnumOrdinal(c.numberFormatType)
            }
            ConditionType.ON_TEXT_DETECTED -> {
                w.writeNullableInt(c.threshold)
                w.writeNullableInt(c.detectionAreaLeft)
                w.writeNullableInt(c.detectionAreaTop)
                w.writeNullableInt(c.detectionAreaRight)
                w.writeNullableInt(c.detectionAreaBottom)
                w.writeSignedVarInt(pool.internOrNull(c.textToDetect))
                w.writeSignedVarInt(pool.internOrNull(c.textAlphabet))
            }
            ConditionType.ON_BROADCAST_RECEIVED -> {
                w.writeSignedVarInt(pool.internOrNull(c.broadcastAction))
            }
            ConditionType.ON_COUNTER_REACHED -> {
                w.writeSignedVarInt(pool.internOrNull(c.counterName))
                w.writeNullableEnumOrdinal(c.counterComparisonOperation)
                w.writeNullableEnumOrdinal(c.counterOperationValueType)
                w.writeNullableDouble(c.counterValue)
                w.writeSignedVarInt(pool.internOrNull(c.counterOperationCounterName))
            }
            ConditionType.ON_TIMER_REACHED -> {
                w.writeNullableLong(c.timerValueMs)
                w.writeNullableBoolean(c.restartWhenReached)
            }
        }
    }

    internal fun writeActionPayload(w: CsgWriter, a: ActionEntity, pool: StringPoolBuilder) {
        when (a.type) {
            ActionType.CLICK -> {
                w.writeNullableEnumOrdinal(a.clickPositionType)
                w.writeNullableInt(a.x)
                w.writeNullableInt(a.y)
                w.writeNullableLong(a.pressDuration)
                w.writeNullableInt(a.clickOffsetX)
                w.writeNullableInt(a.clickOffsetY)
                w.writeNullableLong(a.waitBeforeMs)
                w.writeNullableLong(a.waitAfterMs)
                w.writePositionCounters(a.positionCounters, pool)
            }
            ActionType.SWIPE -> {
                w.writeNullableInt(a.fromX)
                w.writeNullableInt(a.fromY)
                w.writeNullableInt(a.toX)
                w.writeNullableInt(a.toY)
                w.writeNullableLong(a.swipeDuration)
                w.writeSwipePath(a.swipePath)
                w.writeNullableLong(a.waitBeforeMs)
                w.writeNullableLong(a.waitAfterMs)
                w.writePositionCounters(a.fromCounters, pool)
                w.writePositionCounters(a.toCounters, pool)
            }
            ActionType.PAUSE -> {
                w.writeNullableLong(a.pauseDuration)
            }
            ActionType.INTENT -> {
                w.writeNullableBoolean(a.isAdvanced)
                w.writeNullableBoolean(a.isBroadcast)
                w.writeSignedVarInt(pool.internOrNull(a.intentAction))
                w.writeSignedVarInt(pool.internOrNull(a.componentName))
                w.writeNullableInt(a.flags)
            }
            ActionType.TOGGLE_EVENT -> {
                w.writeNullableBoolean(a.toggleAll)
                w.writeNullableEnumOrdinal(a.toggleAllType)
            }
            ActionType.CHANGE_COUNTER -> {
                w.writeSignedVarInt(pool.internOrNull(a.counterName))
                w.writeNullableEnumOrdinal(a.counterOperation)
                w.writeNullableEnumOrdinal(a.counterOperationValueType)
                w.writeNullableDouble(a.counterOperationValue)
                w.writeSignedVarInt(pool.internOrNull(a.counterOperationCounterName))
                w.writeNullableEnumOrdinal(a.counterOperationConditionPositionType)
            }
            ActionType.NOTIFICATION -> {
                w.writeSignedVarInt(pool.internOrNull(a.notificationMessageText))
                w.writeNullableInt(a.notificationImportance)
            }
            ActionType.SYSTEM -> {
                w.writeNullableEnumOrdinal(a.systemActionType)
            }
            ActionType.TEXT -> {
                w.writeSignedVarInt(pool.internOrNull(a.textValue))
                w.writeNullableBoolean(a.textValidateInput)
            }
            ActionType.EXTERNAL_ACTION -> {
                w.writeSignedVarInt(pool.internOrNull(a.externalActionName))
            }
            ActionType.PLAY_SOUND -> {
                w.writeSignedVarInt(pool.internOrNull(a.soundUri))
                w.writeSignedVarInt(pool.internOrNull(a.soundTitle))
            }
            ActionType.CAPTURE_SCREENSHOT -> {
                w.writeSignedVarInt(pool.internOrNull(a.screenshotFolderUri))
                w.writeSignedVarInt(pool.internOrNull(a.screenshotFolderName))
            }
            ActionType.SPLIT_ACTION -> Unit
        }
    }

    internal fun writeSplitItemPayload(w: CsgWriter, sp: SplitActionItemEntity, pool: StringPoolBuilder) {
        w.writeNullableEnumOrdinal(sp.clickPositionType)
        w.writeNullableInt(sp.clickOffsetX)
        w.writeNullableInt(sp.clickOffsetY)
        w.writeNullableInt(sp.fromX)
        w.writeNullableInt(sp.fromY)
        w.writeNullableInt(sp.toX)
        w.writeNullableInt(sp.toY)
        w.writeNullableLong(sp.duration)
        w.writeSwipePath(sp.swipePath)
        w.writeSignedVarLong(sp.startOffset)
        w.writeNullableLong(sp.waitAfterMs)
        w.writePositionCounters(sp.positionCounters, pool)
        w.writePositionCounters(sp.fromCounters, pool)
        w.writePositionCounters(sp.toCounters, pool)
    }
}
