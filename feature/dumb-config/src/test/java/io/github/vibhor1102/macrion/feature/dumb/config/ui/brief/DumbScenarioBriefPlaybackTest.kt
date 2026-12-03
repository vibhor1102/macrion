package io.github.vibhor1102.macrion.feature.dumb.config.ui.brief

import android.content.Context
import androidx.lifecycle.ViewModelStore
import io.github.vibhor1102.macrion.core.base.PlaybackPreview
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbAction
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbScenario
import io.github.vibhor1102.macrion.core.dumb.engine.DumbEngine
import io.github.vibhor1102.macrion.feature.dumb.config.domain.DumbEditionRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class DumbScenarioBriefPlaybackTest {
    private val action = DumbAction.DumbPause(Identifier(databaseId = 2), Identifier(databaseId = 1), "Pause", pauseDurationMs = 100)
    private lateinit var draft: MutableStateFlow<DumbScenario?>
    private lateinit var draftIdentity: DumbEditionRepository.Draft
    private lateinit var engine: DumbEngine
    private lateinit var viewModel: DumbScenarioBriefViewModel
    private lateinit var store: ViewModelStore

    @Before fun setup() {
        val dispatcher = StandardTestDispatcher()
        Dispatchers.setMain(dispatcher)
        engine = mock { on { isRunning } doReturn MutableStateFlow(false) }
        val scenario = DumbScenario(Identifier(databaseId = 1), "Test", listOf(action), 1, false, 1, true, false)
        draft = MutableStateFlow(scenario)
        draftIdentity = DumbEditionRepository.Draft()
        val edition = mock<DumbEditionRepository> {
            on { editedDumbScenario } doReturn draft
            on { currentDraft } doAnswer { draftIdentity }
        }
        viewModel = DumbScenarioBriefViewModel(mock<Context>(), dispatcher, edition, engine)
        store = ViewModelStore().apply { put("test", viewModel) }
    }

    @After fun teardown() { store.clear(); Dispatchers.resetMain() }

    @Test fun volumeStopDuringPreparationCancelsPendingTryAndResetsUi() = runTest {
        whenever(engine.isRunning).thenReturn(MutableStateFlow(true))
        var completed = 0
        viewModel.playAction(action) { completed++ }
        advanceTimeBy(200)
        assertTrue(viewModel.stopAction())
        advanceTimeBy(1_000)
        runCurrent()
        verify(engine, never()).tryDumbAction(any(), any())
        verify(engine, never()).stopDumbScenario()
        assertEquals(1, completed)
        assertFalse(viewModel.stopAction())
    }

    @Test fun destroyingMenuCancelsDelayedTry() = runTest {
        viewModel.playAction(action) {}
        advanceTimeBy(200)
        store.clear()
        advanceTimeBy(1_000)
        runCurrent()
        verify(engine, never()).tryDumbAction(any(), any())
    }

    @Test fun staleCompletionCannotFinishNewTry() = runTest {
        val preview = mock<PlaybackPreview>()
        whenever(engine.tryDumbAction(any(), any())).thenReturn(preview)
        var completed = 0
        viewModel.playAction(action) { completed++ }
        advanceTimeBy(501)
        runCurrent()
        val callback = argumentCaptor<() -> Unit>()
        verify(engine).tryDumbAction(eq(action), callback.capture())
        val oldCallback = callback.firstValue
        viewModel.stopAction()
        verify(preview).stop()
        viewModel.playAction(action) { completed++ }
        oldCallback()
        runCurrent()
        assertEquals(1, completed)
        assertTrue(viewModel.stopAction())
        assertEquals(2, completed)
    }

    @Test fun reorderDuringPreparationUsesTheLatestVersionOfTheSelectedAction() = runTest {
        val scenario = checkNotNull(draft.value)
        val other = action.copy(id = Identifier(databaseId = 3))
        val changed = action.copy(pauseDurationMs = 200)
        var completed = false

        assertTrue(viewModel.playAction(action) { completed = true })
        draft.value = scenario.copy(dumbActions = listOf(other, changed))
        advanceTimeBy(501)

        verify(engine).tryDumbAction(eq(changed), any())
        assertTrue(completed)
    }

    @Test fun removalDuringPreparationReleasesReplayControlsWithoutDispatching() = runTest {
        val scenario = checkNotNull(draft.value)
        var completed = false

        assertTrue(viewModel.playAction(action) { completed = true })
        draft.value = scenario.copy(dumbActions = emptyList())
        advanceTimeBy(501)

        assertTrue(completed)
        verify(engine, never()).tryDumbAction(any(), any())
        assertFalse(viewModel.playAction(action) { error("Rejected requests have no completion callback") })
    }

    @Test fun reopeningTheSameScenarioBeforeTryDoesNotDispatch() = runTest {
        var completed = false
        assertTrue(viewModel.playAction(action) { completed = true })

        draftIdentity = DumbEditionRepository.Draft()
        advanceTimeBy(501)

        assertTrue(completed)
        verify(engine, never()).tryDumbAction(any(), any())
    }
}
