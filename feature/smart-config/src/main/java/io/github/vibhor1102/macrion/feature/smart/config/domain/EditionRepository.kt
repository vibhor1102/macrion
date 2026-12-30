/*
 * Copyright (C) 2024 Kevin Buzeau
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
@file:OptIn(ExperimentalCoroutinesApi::class)

package io.github.vibhor1102.macrion.feature.smart.config.domain

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Log

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.bitmaps.BitmapRepository
import io.github.vibhor1102.macrion.core.domain.ConditionImageWrites
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.domain.data.ScenarioSaveResult
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.SplitAction
import io.github.vibhor1102.macrion.core.domain.model.action.intent.IntentExtra
import io.github.vibhor1102.macrion.core.domain.model.condition.Condition
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.feature.smart.config.data.ScenarioEditor
import io.github.vibhor1102.macrion.feature.smart.config.domain.model.IEditionState

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

import javax.inject.Inject
import javax.inject.Singleton


@Singleton
class EditionRepository @Inject constructor(
    private val repository: IRepository,
    private val bitmapRepository: BitmapRepository,
    private val conditionImageWrites: ConditionImageWrites,
) {

    /** Keep tracks of all changes in the currently edited scenario. */
    private val scenarioEditor: ScenarioEditor = ScenarioEditor()
    internal val currentScenarioDraft: ScenarioEditor.ScenarioDraft? get() = scenarioEditor.currentScenarioDraft
    internal val currentEventDraft: ScenarioEditor.EventDraft? get() = scenarioEditor.currentEventDraft
    private val draftOperationMutex = Mutex()
    private val retainedImages = mutableListOf<ConditionImageWrites.Retained<*>>()
    private val retainedPaths = mutableSetOf<String>()
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** Provides creators for all elements in an edited scenario. */
    val editedItemsBuilder: EditedItemsBuilder = EditedItemsBuilder(bitmapRepository, scenarioEditor)
    /** Provides the states of all elements in the edited scenario. */
    val editionState: IEditionState = EditionState(scenarioEditor)

    /** Tells if the editions made on the scenario are synchronized with the database values. */
    val isEditionSynchronized: Flow<Boolean> = scenarioEditor.editedScenario
        .map { it == null }
    /** Tells if the user is currently editing a scenario. */
    val isEditingScenario: Flow<Boolean> = scenarioEditor.editedScenario
        .map { it?.id != null }
    /** Tells if the user is currently editing an event. */
    val isEditingEvent: Flow<Boolean> = scenarioEditor.currentEventEditor
        .flatMapLatest { eventsEditor -> eventsEditor?.editedItem ?: flowOf(null) }
        .map { it?.id != null }
    /** Tells if the user is currently editing a condition. */
    val isEditingCondition: Flow<Boolean> = scenarioEditor.currentEventEditor
        .flatMapLatest { eventsEditor -> eventsEditor?.conditionsEditor?.editedItem ?: flowOf(null) }
        .map { it?.id != null }
    /** Tells if the user is currently editing an action. */
    val isEditingAction: Flow<Boolean> = scenarioEditor.currentEventEditor
        .flatMapLatest { eventsEditor -> eventsEditor?.actionsEditor?.editedItem ?: flowOf(null) }
        .map { it?.id != null }
    /** Tells if the user is currently editing an Intent Extra. */
    val isEditingIntentExtra: Flow<Boolean> = scenarioEditor.currentEventEditor
        .flatMapLatest { eventsEditor -> eventsEditor?.actionsEditor?.intentExtraEditor?.editedItem ?: flowOf(null) }
        .map { it?.id != null }

    // --- SCENARIO

    /** Set the scenario to be configured. */
    suspend fun startEdition(scenarioId: Long, isStillRequested: () -> Boolean = { true }): Boolean = draftOperationMutex.withLock {
        if (!isStillRequested()) return@withLock false
        if (scenarioEditor.editedScenario.value?.id?.databaseId == scenarioId) return@withLock true
        val retained = try {
            conditionImageWrites.retainForRead(
                paths = { content -> content?.let { collectImagePaths(it.screenEvents) }.orEmpty() },
                read = { repository.getScenarioContent(scenarioId) },
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Could not read Smart scenario $scenarioId", error)
            return@withLock false
        }
        var opened = false
        try {
            val content = retained.value ?: run {
                Log.e(TAG, "Can't start edition, scenario $scenarioId not found")
                return@withLock false
            }
            if (!isStillRequested()) return@withLock false

            closeDraft()
            currentCoroutineContext().ensureActive()
            if (!isStillRequested()) return@withLock false

            Log.d(TAG, "Start edition of scenario $scenarioId")
            scenarioEditor.startEdition(
                scenario = content.scenario,
                screenEvents = content.screenEvents,
                triggerEvents = content.triggerEvents,
                counters = content.counters,
                graphRevision = content.graphRevision,
            )
            retainedImages.add(retained)
            retainedPaths.addAll(collectImagePaths(content.screenEvents))
            opened = true
            true
        } finally {
            if (!opened) withContext(NonCancellable) { discardImages(retained.release()) }
        }
    }

    /** Save editions changes in the database. */
    suspend fun saveEditions(): Boolean = saveEditionsResult() == ScenarioSaveResult.Saved

    /** Save editions changes incrementally against Room's `graph_revision` fence and return the typed outcome. */
    suspend fun saveEditionsResult(): ScenarioSaveResult = draftOperationMutex.withLock {
        val delta = try {
            scenarioEditor.buildSaveDelta()
        } catch (error: Exception) {
            Log.e(TAG, "Error while building scenario save delta", error)
            return@withLock ScenarioSaveResult.Error
        } ?: return@withLock ScenarioSaveResult.Error

        // Once the user saves, finish the database write and relinquish draft image ownership
        // together. If the overlay closes after commit, discard must not delete those images.
        withContext(NonCancellable) {
            Log.d(TAG, "Save editions incrementally (noOp=${delta.isNoOp}, rev=${delta.expectedGraphRevision})")
            val result = repository.updateScenarioDelta(delta)
            if (result == ScenarioSaveResult.Saved) closeDraft()
            result
        }
    }

    /** Cancel all changes made during the edition. */
    suspend fun stopEdition(): Unit = draftOperationMutex.withLock { closeDraft() }

    /** Queue cleanup before the next toolbar can open a draft, independent of overlay lifetime. */
    internal fun closeOnToolbarDestroyed() {
        cleanupScope.launch(start = CoroutineStart.UNDISPATCHED) { stopEdition() }
    }

    private suspend fun closeDraft() = withContext(NonCancellable) {
        val draftImagePaths = editedItemsBuilder.newImageConditionsPaths.toList()
        scenarioEditor.stopEdition()
        editedItemsBuilder.resetBuilder()
        val deferredPaths = retainedImages.flatMap { it.release() }
        retainedImages.clear()
        retainedPaths.clear()
        discardImages(draftImagePaths + deferredPaths)
    }

    private suspend fun discardImages(paths: List<String>) {
        if (paths.isNotEmpty()) repository.discardUnreferencedConditionImages(paths.distinct())
    }

    internal suspend fun createImageCondition(
        draft: ScenarioEditor.EventDraft,
        context: Context,
        area: Rect,
        bitmap: Bitmap,
    ): ScreenCondition.Image? =
        draftOperationMutex.withLock {
            if (currentEventDraft !== draft) return@withLock null
            // Once an image is written, the draft must own its path even if the capture caller has closed.
            val condition = withContext(NonCancellable) {
                val retained = conditionImageWrites.retainForRead(paths = { listOf(it.path) }) {
                    editedItemsBuilder.createNewImageCondition(context, area, bitmap)
                }
                retainedImages.add(retained)
                retained.value.also { retainedPaths.add(it.path) }
            }
            currentCoroutineContext().ensureActive()
            condition.takeIf { currentEventDraft === draft }
        }

    /** Retain the selected images through copy review and until the draft closes. */
    internal suspend fun <T> prepareCopy(
        conditions: List<Condition>,
        destinationIsOpen: () -> Boolean,
        buildCopy: () -> T,
    ): T? =
        draftOperationMutex.withLock {
            if (!destinationIsOpen()) return@withLock null
            val paths = conditions.imagePaths()
            if (paths.isEmpty()) return@withLock buildCopy()
            val retained = conditionImageWrites.retainForRead(paths = { it.orEmpty() }) {
                if (bitmapRepository.conditionImageFilesExist(paths)) paths - retainedPaths else null
            }
            val newPaths = retained.value ?: return@withLock null
            if (newPaths.isNotEmpty()) {
                retainedImages.add(retained)
                retainedPaths.addAll(newPaths)
            }
            if (destinationIsOpen()) buildCopy() else null
        }

    private fun List<Condition>.imagePaths(): Set<String> =
        filterIsInstance<ScreenCondition.Image>().mapTo(mutableSetOf()) { it.path }

    private fun collectImagePaths(screenEvents: List<ScreenEvent>): Set<String> = buildSet {
        for (event in screenEvents) {
            for (condition in event.conditions) {
                if (condition is ScreenCondition.Image) add(condition.path)
            }
        }
    }

    /** Update the currently edited scenario. */
    fun updateEditedScenario(scenario: Scenario): Unit = scenarioEditor.updateEditedScenario(scenario)
    /** Update the priority of the events in the scenario. */
    fun updateImageEventsOrder(newEvents: List<ScreenEvent>) {
        scenarioEditor.updateImageEventsOrder(newEvents)
    }

    fun deleteScreenEvents(events: List<ScreenEvent>) = scenarioEditor.deleteScreenEvents(events)

    internal fun actionsFor(event: Event) = EventListActions(event, this, scenarioEditor)

    fun getScreenEvents(): List<ScreenEvent> = scenarioEditor.getScreenEvents()

    fun addNewCounter(counter: Counter) {
        scenarioEditor.addCounter(counter)
    }

    fun updateCounter(counter: Counter) {
        scenarioEditor.updateCounter(counter)
    }

    fun deleteCounter(counter: Counter) {
        scenarioEditor.deleteCounter(counter)
    }

    fun saveCounterEditionsAsReference() {
        scenarioEditor.saveCountersEditionAsReference()
    }

    // --- EVENT

    fun startEventEdition(event: Event): Boolean =
        scenarioEditor.startEventEdition(event)
    fun updateEditedEvent(event: Event) =
        scenarioEditor.updateEditedEvent(event)
    internal fun replaceEventReferences(events: List<Event>) =
        scenarioEditor.replaceEventReferences(events)
    internal fun applyReviewedEventChildren(draft: ScenarioEditor.EventDraft, review: Event): Boolean =
        currentEventDraft === draft && scenarioEditor.applyReviewedEventChildren(review)

    internal fun reorderActions(draft: ScenarioEditor.EventDraft, order: List<Identifier>) =
        scenarioEditor.reorderActions(draft, order)
    internal fun reorderScreenConditions(draft: ScenarioEditor.EventDraft, order: List<Identifier>) =
        scenarioEditor.reorderScreenConditions(draft, order)

    fun upsertEditedEvent() =
        scenarioEditor.upsertEditedEvent()
    fun deleteEditedEvent() =
        scenarioEditor.deleteEditedEvent()
    fun stopEventEdition(): Unit =
        scenarioEditor.stopEventEdition()


    // --- CONDITION

    fun startConditionEdition(condition: Condition): Boolean =
        scenarioEditor.startConditionEdition(condition)
    fun updateEditedCondition(condition: Condition) =
        scenarioEditor.currentEventEditor.value?.conditionsEditor?.updateEditedItem(condition)
    fun upsertEditedCondition() =
        scenarioEditor.currentEventEditor.value?.conditionsEditor?.upsertEditedItem()
    fun deleteEditedCondition() =
        scenarioEditor.currentEventEditor.value?.conditionsEditor?.deleteEditedItem()
    fun stopConditionEdition() =
        scenarioEditor.currentEventEditor.value?.conditionsEditor?.stopItemEdition()


    // --- ACTION

    fun startActionEdition(action: Action): Boolean {
        val editor = scenarioEditor.currentEventEditor.value ?: return false
        if (editor.editedItem.value?.id != action.eventId) return false
        editor.actionsEditor.startItemEdition(action)
        return true
    }
    fun startSubActionEdition(parent: SplitAction, subIndex: Int): Action? =
        scenarioEditor.currentEventEditor.value?.actionsEditor?.startSubActionEdition(parent, subIndex)
    fun updateEditedAction(action: Action) =
        scenarioEditor.currentEventEditor.value?.actionsEditor?.updateEditedItem(action)
    fun upsertEditedAction() =
        scenarioEditor.currentEventEditor.value?.actionsEditor?.upsertEditedItem()
    fun deleteEditedAction() =
        scenarioEditor.currentEventEditor.value?.actionsEditor?.deleteEditedItem()
    fun stopActionEdition() =
        scenarioEditor.currentEventEditor.value?.actionsEditor?.stopItemEdition()
    fun addSubAction(newSubAction: Action): Identifier? =
        scenarioEditor.currentEventEditor.value?.actionsEditor?.addSubAction(newSubAction)
    fun removeSubAction(subIndex: Int) =
        scenarioEditor.currentEventEditor.value?.actionsEditor?.removeSubAction(subIndex)
    fun unsplitAction(splitAction: SplitAction) =
        scenarioEditor.currentEventEditor.value?.actionsEditor?.unsplitAction(splitAction) {
            editedItemsBuilder.actionsIdCreator.generateNewIdentifier()
        }
    fun combineActions(actionA: Action, actionB: Action): SplitAction? =
        scenarioEditor.currentEventEditor.value?.actionsEditor?.combineActions(
            actionA, actionB, editedItemsBuilder.actionsIdCreator.generateNewIdentifier(),
            editedItemsBuilder.actionsIdCreator::generateNewIdentifier
        )
    fun combineActionWithNew(action: Action, newSubAction: Action): SplitAction? =
        scenarioEditor.currentEventEditor.value?.actionsEditor?.combineActionWithNew(
            action, newSubAction, editedItemsBuilder.actionsIdCreator.generateNewIdentifier(),
            editedItemsBuilder.actionsIdCreator::generateNewIdentifier
        )


    // --- INTENT EXTRA

    fun startIntentExtraEdition(extra: IntentExtra<out Any>) =
        scenarioEditor.currentEventEditor.value?.actionsEditor?.intentExtraEditor?.startItemEdition(extra)
    fun updateEditedIntentExtra(extra: IntentExtra<out Any>) =
        scenarioEditor.currentEventEditor.value?.actionsEditor?.intentExtraEditor?.updateEditedItem(extra)
    fun upsertEditedIntentExtra() =
        scenarioEditor.currentEventEditor.value?.actionsEditor?.intentExtraEditor?.upsertEditedItem()
    fun deleteEditedIntentExtra() =
        scenarioEditor.currentEventEditor.value?.actionsEditor?.intentExtraEditor?.deleteEditedItem()
    fun stopIntentExtraEdition() =
        scenarioEditor.currentEventEditor.value?.actionsEditor?.intentExtraEditor?.stopItemEdition()
}


/** Tag for logs */
private const val TAG = "EditionRepository"
