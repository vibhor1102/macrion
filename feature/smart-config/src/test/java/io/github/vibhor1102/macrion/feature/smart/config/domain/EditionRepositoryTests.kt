package io.github.vibhor1102.macrion.feature.smart.config.domain

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.bitmaps.BitmapRepository
import io.github.vibhor1102.macrion.core.domain.ConditionImageWrites
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.domain.data.ScenarioSaveResult
import io.github.vibhor1102.macrion.core.domain.model.OR
import io.github.vibhor1102.macrion.core.domain.model.action.Pause
import io.github.vibhor1102.macrion.core.domain.model.action.ToggleEvent
import io.github.vibhor1102.macrion.core.domain.model.action.toggleevent.EventToggle
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.ScenarioFolder
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.domain.model.scenario.ScenarioContent
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class EditionRepositoryTests {
    @Test
    fun rowDuplicateKeepsTheFolderAndShiftsLaterHeadersWithoutReusingIds() = runTest {
        val scenario = Scenario(Identifier(databaseId = 3), "Draft", 600).copy(
            folders = listOf(ScenarioFolder("A", 0), ScenarioFolder("Empty", 1)),
        )
        val source = ScreenEvent(Identifier(databaseId = 4), scenario.id, "Read", OR,
            priority = 0, keepDetecting = false, cooldownMs = 0, folder = "A")
        val next = source.copy(id = Identifier(databaseId = 5), name = "Read (2)", folder = null, priority = 1)
        val repository = mockk<IRepository> {
            coEvery { getScenarioContent(3) } returns ScenarioContent(scenario, listOf(source, next), emptyList(), emptyList())
        }
        val edition = EditionRepository(repository, mockk(), ConditionImageWrites())
        assertTrue(edition.startEdition(3))
        val menu = edition.actionsFor(source)
        assertTrue(menu.duplicate())
        val result = edition.getScreenEvents()
        assertEquals(listOf("Read", "Read (3)", "Read (2)"), result.map { it.name })
        assertEquals(listOf(0, 1, 2), result.map { it.priority })
        assertEquals("A", result[1].folder)
        assertEquals(3, result.map { it.id }.distinct().size)
        assertEquals(ScenarioFolder("Empty", 2), edition.editionState.getScenario()?.folders?.last())

        edition.stopEdition()
        assertTrue(edition.startEdition(3))
        menu.delete()
        menu.toggleInitialState()
        assertFalse(menu.duplicate())
        assertEquals(listOf(source, next), edition.getScreenEvents())
    }

    @Test
    fun triggerMenuUsesTheCurrentDraftAndCleansUpScreenReferences() = runTest {
        val scenario = Scenario(Identifier(databaseId = 3), "Draft", 600)
        val trigger = TriggerEvent(Identifier(databaseId = 4), scenario.id, "Timer", OR)
        val screenId = Identifier(databaseId = 5)
        val actionId = Identifier(databaseId = 6)
        val action = ToggleEvent(actionId, screenId, priority = 0, eventToggles = listOf(
            EventToggle(Identifier(databaseId = 7), actionId, trigger.id, ToggleEvent.ToggleType.ENABLE),
        ))
        val screen = ScreenEvent(screenId, scenario.id, "Read", OR, actions = listOf(action),
            priority = 0, keepDetecting = false, cooldownMs = 0)
        val repository = mockk<IRepository> {
            coEvery { getScenarioContent(3) } returns ScenarioContent(scenario, listOf(screen), listOf(trigger), emptyList())
        }
        val edition = EditionRepository(repository, mockk(), ConditionImageWrites())
        assertTrue(edition.startEdition(3))
        val menu = edition.actionsFor(trigger)
        assertTrue(menu.isReferenced())
        assertTrue(menu.duplicate())
        menu.toggleInitialState()
        val events = edition.editionState.getAllEditedEvents().filterIsInstance<TriggerEvent>()
        assertEquals(listOf(false, true), events.map { it.enabledOnStart })
        edition.actionsFor(events.first()).delete()
        assertEquals(listOf(screenId, events.last().id), edition.editionState.getAllEditedEvents().map { it.id })
        assertTrue((edition.getScreenEvents().single().actions.single() as ToggleEvent).eventToggles.isEmpty())
    }

    @Test
    fun withdrawnEditorRequestDoesNotCreateADraftAfterTheScenarioLoads() = runTest {
        val scenario = Scenario(Identifier(databaseId = 3), "Draft", 600)
        val loadStarted = CompletableDeferred<Unit>()
        val finishLoad = CompletableDeferred<Unit>()
        val repository = mockk<IRepository> {
            coEvery { getScenarioContent(3) } coAnswers {
                loadStarted.complete(Unit)
                finishLoad.await()
                ScenarioContent(scenario, emptyList(), emptyList(), emptyList())
            }
        }
        val edition = EditionRepository(repository, mockk(), ConditionImageWrites())
        var isStillRequested = true
        val opening = async { edition.startEdition(3) { isStillRequested } }
        loadStarted.await()

        isStillRequested = false
        finishLoad.complete(Unit)

        assertFalse(opening.await())
        assertNull(edition.editionState.getScenario())
        assertTrue(edition.startEdition(3))
        assertEquals(scenario, edition.editionState.getScenario())
    }

    @Test
    fun aFailedReadLeavesTheCurrentDraftAvailableAndAllowsRetry() = runTest {
        val current = Scenario(Identifier(databaseId = 3), "Draft", 600)
        val next = Scenario(Identifier(databaseId = 4), "Next", 600)
        val repository = mockk<IRepository> {
            coEvery { getScenarioContent(3) } returns ScenarioContent(current, emptyList(), emptyList(), emptyList())
            coEvery { getScenarioContent(4) } throws IllegalStateException("Test read failure")
        }
        val edition = EditionRepository(repository, mockk(), ConditionImageWrites())
        assertTrue(edition.startEdition(3))

        assertFalse(edition.startEdition(4))
        assertEquals(current, edition.editionState.getScenario())

        coEvery { repository.getScenarioContent(4) } returns ScenarioContent(next, emptyList(), emptyList(), emptyList())
        assertTrue(edition.startEdition(4))
        assertEquals(next, edition.editionState.getScenario())
    }

    @Test
    fun applyingAChildCopyReviewUpdatesBothListsAndPreservesTheParentDraft() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val scenario = Scenario(Identifier(databaseId = 3), "Draft", 600)
        val repository = mockk<IRepository> {
            coEvery { getScenarioContent(3) } returns ScenarioContent(scenario, emptyList(), emptyList(), emptyList())
        }
        val edition = EditionRepository(repository, mockk(), ConditionImageWrites())
        assertTrue(edition.startEdition(3))
        val parent = edition.editedItemsBuilder.createNewImageEvent(context)
        edition.startEventEdition(parent)
        edition.updateEditedEvent(parent.copy(name = "Unsaved draft name"))
        val action = Pause(Identifier(tempId = 6), parent.id, "Wait", priority = 0, pauseDuration = 100L)
        val condition = ScreenCondition.Color(
            id = Identifier(tempId = 7), eventId = parent.id, name = "Color", threshold = 4,
            shouldBeDetected = true, priority = 0, color = 0, detectionArea = Rect(0, 0, 1, 1),
        )
        val review = parent.copy(actions = listOf(action), conditions = listOf(condition))
        val draft = checkNotNull(edition.currentEventDraft)

        assertFalse(edition.applyReviewedEventChildren(draft, review.copy(id = Identifier(tempId = 99))))
        assertTrue(edition.applyReviewedEventChildren(draft, review))
        assertEquals("Unsaved draft name", edition.editionState.getEditedEvent()?.name)
        assertEquals(listOf(action), edition.editionState.getEditedEventActions<Pause>())
        assertEquals(listOf(condition), edition.editionState.getEditedEventConditions<ScreenCondition.Color>())

        edition.stopEventEdition()
        edition.startEventEdition(parent)
        assertFalse(edition.applyReviewedEventChildren(draft, review))
        assertTrue(edition.editionState.getEditedEventActions<Pause>().orEmpty().isEmpty())
    }

    @Test
    fun cancelledImageCaptureStillRegistersTheWrittenFileForDiscard() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val scenario = Scenario(Identifier(databaseId = 3), "Draft", 600)
        val repository = mockk<IRepository> {
            coEvery { getScenarioContent(3) } returns ScenarioContent(scenario, emptyList(), emptyList(), emptyList())
            coEvery { discardUnreferencedConditionImages(any()) } returns Unit
        }
        val writeStarted = CompletableDeferred<Unit>()
        val finishWrite = CompletableDeferred<String>()
        val bitmaps = mockk<BitmapRepository>(relaxed = true) {
            coEvery { createImageConditionBitmap(any()) } coAnswers {
                writeStarted.complete(Unit)
                finishWrite.await()
            }
        }
        val edition = EditionRepository(repository, bitmaps, ConditionImageWrites())
        assertTrue(edition.startEdition(3))
        edition.startEventEdition(edition.editedItemsBuilder.createNewImageEvent(context))
        val draft = checkNotNull(edition.currentEventDraft)
        val capture = async { edition.createImageCondition(draft, context, Rect(0, 0, 1, 1), mockk<Bitmap>()) }
        writeStarted.await()

        capture.cancel()
        finishWrite.complete("Condition_42.png")
        capture.join()
        edition.stopEdition()

        assertTrue(capture.isCancelled)
        coVerify(exactly = 1) { repository.discardUnreferencedConditionImages(listOf("Condition_42.png")) }
    }

    @Test
    fun imageCaptureCannotPublishIntoAReopenedEvent() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val scenario = Scenario(Identifier(databaseId = 3), "Draft", 600)
        val path = "Condition_42.png"
        val repository = mockk<IRepository> {
            coEvery { getScenarioContent(3) } returns ScenarioContent(scenario, emptyList(), emptyList(), emptyList())
            coEvery { discardUnreferencedConditionImages(listOf(path)) } returns Unit
        }
        val writeStarted = CompletableDeferred<Unit>()
        val finishWrite = CompletableDeferred<String>()
        val bitmaps = mockk<BitmapRepository>(relaxed = true) {
            coEvery { createImageConditionBitmap(any()) } coAnswers {
                writeStarted.complete(Unit)
                finishWrite.await()
            }
        }
        val edition = EditionRepository(repository, bitmaps, ConditionImageWrites())
        assertTrue(edition.startEdition(3))
        val event = edition.editedItemsBuilder.createNewImageEvent(context)
        edition.startEventEdition(event)
        val draft = checkNotNull(edition.currentEventDraft)
        val area = Rect(0, 0, 1, 1)
        val bitmap = mockk<Bitmap>()
        val capture = async { edition.createImageCondition(draft, context, area, bitmap) }
        writeStarted.await()

        edition.stopEventEdition()
        edition.startEventEdition(event)
        finishWrite.complete(path)

        assertNull(capture.await())
        assertNull(edition.createImageCondition(draft, context, area, bitmap))
        coVerify(exactly = 1) { bitmaps.createImageConditionBitmap(bitmap) }
        edition.stopEdition()
        coVerify(exactly = 1) { repository.discardUnreferencedConditionImages(listOf(path)) }
    }

    @Test
    fun anActionCannotOpenUnderAnEventThatDoesNotOwnIt() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val scenario = Scenario(Identifier(databaseId = 3), "Draft", 600)
        val repository = mockk<IRepository> {
            coEvery { getScenarioContent(3) } returns ScenarioContent(scenario, emptyList(), emptyList(), emptyList())
        }
        val edition = EditionRepository(repository, mockk(), ConditionImageWrites())
        assertTrue(edition.startEdition(3))
        val first = edition.editedItemsBuilder.createNewImageEvent(context)
        edition.startEventEdition(first)
        val staleAction = edition.editedItemsBuilder.createNewPause(context)
        val second = edition.editedItemsBuilder.createNewImageEvent(context)
        edition.startEventEdition(second)
        val activeAction = edition.editedItemsBuilder.createNewPause(context)
        assertTrue(edition.startActionEdition(activeAction))

        assertFalse(edition.startActionEdition(staleAction))
        assertEquals(activeAction, edition.editionState.getEditedAction<Pause>())
    }

    @Test
    fun copyWaitsForImageDeletionAndDoesNotBuildWithAMissingFile() = runTest {
        val scenario = Scenario(Identifier(databaseId = 3), "Draft", 600)
        val repository = mockk<IRepository> {
            coEvery { getScenarioContent(3) } returns ScenarioContent(scenario, emptyList(), emptyList(), emptyList())
        }
        val imageWrites = ConditionImageWrites()
        val path = "Condition_42.png"
        val source = mockk<ScreenCondition.Image>().also { image -> every { image.path } returns path }
        var imageExists = true
        val bitmaps = mockk<BitmapRepository> {
            coEvery { conditionImageFilesExist(setOf(path)) } coAnswers { imageExists }
        }
        val edition = EditionRepository(repository, bitmaps, imageWrites)
        assertTrue(edition.startEdition(3))
        val draft = checkNotNull(edition.currentScenarioDraft)
        val stillOpen = { edition.currentScenarioDraft === draft }

        val copying = imageWrites.withLock {
            val pending = async {
                edition.prepareCopy(listOf(source), stillOpen) { error("Cannot build a copy with a deleted image") }
            }
            runCurrent()
            assertFalse(pending.isCompleted)
            imageExists = false
            pending
        }

        assertNull(copying.await())
        imageExists = true
        assertEquals("copied", edition.prepareCopy(listOf(source), stillOpen) { "copied" })
    }

    @Test
    fun copyCannotBuildWhenItsEventClosesWhileWaitingForTheImages() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val scenario = Scenario(Identifier(databaseId = 3), "Draft", 600)
        val repository = mockk<IRepository> {
            coEvery { getScenarioContent(3) } returns ScenarioContent(scenario, emptyList(), emptyList(), emptyList())
        }
        val imageWrites = ConditionImageWrites()
        val path = "Condition_42.png"
        val source = mockk<ScreenCondition.Image>().also { image -> every { image.path } returns path }
        val bitmaps = mockk<BitmapRepository> {
            coEvery { conditionImageFilesExist(setOf(path)) } returns true
        }
        val edition = EditionRepository(repository, bitmaps, imageWrites)
        assertTrue(edition.startEdition(3))
        val event = edition.editedItemsBuilder.createNewImageEvent(context)
        edition.startEventEdition(event)
        val draft = checkNotNull(edition.currentEventDraft)

        val copying = imageWrites.withLock {
            val pending = async {
                edition.prepareCopy(listOf(source), { edition.currentEventDraft === draft }) {
                    error("Cannot copy into a reopened event")
                }
            }
            runCurrent()
            assertFalse(pending.isCompleted)
            edition.stopEventEdition()
            edition.startEventEdition(event)
            pending
        }
        assertNull(copying.await())
        edition.stopEdition()
    }

    @Test
    fun failedSaveKeepsTheDraftAndItsNewImagesUntilDiscard() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val scenario = Scenario(Identifier(databaseId = 3), "Draft", 600)
        val path = "Condition_42.png"
        val repository = mockk<IRepository> {
            coEvery { getScenarioContent(3) } returns ScenarioContent(scenario, emptyList(), emptyList(), emptyList())
            coEvery { updateScenarioDelta(any()) } returns ScenarioSaveResult.Error
            coEvery { discardUnreferencedConditionImages(listOf(path)) } returns Unit
        }
        val bitmaps = mockk<BitmapRepository>(relaxed = true) {
            coEvery { createImageConditionBitmap(any()) } returns path
        }
        val edition = EditionRepository(repository, bitmaps, ConditionImageWrites())
        assertTrue(edition.startEdition(3))
        edition.startEventEdition(edition.editedItemsBuilder.createNewImageEvent(context))
        edition.createImageCondition(checkNotNull(edition.currentEventDraft), context, Rect(0, 0, 1, 1), mockk<Bitmap>())

        assertFalse(edition.saveEditions())
        assertEquals(scenario, edition.editionState.getScenario())
        coVerify(exactly = 0) { repository.discardUnreferencedConditionImages(any()) }

        edition.stopEdition()
        coVerify(exactly = 1) { repository.discardUnreferencedConditionImages(listOf(path)) }
    }

    @Test
    fun closingEditorWhileSaveCommitsStillClearsTheSavedDraft() = runTest {
        val scenario = Scenario(Identifier(databaseId = 3), "Draft", 600)
        val started = CompletableDeferred<Unit>()
        val finishSave = CompletableDeferred<ScenarioSaveResult>()
        val repository = mockk<IRepository> {
            coEvery { getScenarioContent(3) } returns ScenarioContent(scenario, emptyList(), emptyList(), emptyList())
            coEvery { updateScenarioDelta(any()) } coAnswers {
                started.complete(Unit)
                finishSave.await()
            }
        }
        val edition = EditionRepository(repository, mockk(), ConditionImageWrites())
        assertTrue(edition.startEdition(3))
        val saving = launch { edition.saveEditions() }
        started.await()

        saving.cancel()
        finishSave.complete(ScenarioSaveResult.Saved)
        saving.join()

        assertNull(edition.editionState.getScenario())
    }

    @Test
    fun discardWaitsForTheInFlightSaveBeforeClearingTheDraft() = runTest {
        val scenario = Scenario(Identifier(databaseId = 3), "Draft", 600)
        val finishSave = CompletableDeferred<ScenarioSaveResult>()
        val repository = mockk<IRepository> {
            coEvery { getScenarioContent(3) } returns ScenarioContent(scenario, emptyList(), emptyList(), emptyList())
            coEvery { updateScenarioDelta(any()) } coAnswers { finishSave.await() }
        }
        val edition = EditionRepository(repository, mockk(), ConditionImageWrites())
        assertTrue(edition.startEdition(3))

        val saving = async { edition.saveEditions() }
        runCurrent()
        val discarding = async { edition.stopEdition() }
        runCurrent()

        assertFalse(discarding.isCompleted)
        assertEquals(scenario, edition.editionState.getScenario())
        finishSave.complete(ScenarioSaveResult.Saved)
        assertTrue(saving.await())
        discarding.await()
        assertNull(edition.editionState.getScenario())
    }
}
