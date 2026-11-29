/* Copyright (C) 2026 Vibhor Goel */
package io.github.vibhor1102.macrion.scenarios.creation

import android.content.Context
import android.graphics.Point
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.core.display.config.DisplayConfigManager
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.dumb.domain.IDumbRepository
import io.github.vibhor1102.macrion.feature.revenue.IRevenueRepository
import io.github.vibhor1102.macrion.feature.revenue.UserBillingState
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ScenarioCreationViewModelTests {
    private val smartRepository = mockk<IRepository>()
    private val dumbRepository = mockk<IDumbRepository>()
    private val context = mockk<Context> {
        every { getString(R.string.default_scenario_name) } returns "Default"
    }
    private val display = mockk<DisplayConfigManager> {
        every { displayConfig.sizePx } returns Point(1080, 1920)
    }
    private val revenue = mockk<IRevenueRepository> {
        every { userBillingState } returns MutableStateFlow(UserBillingState.PURCHASED)
    }
    private val model = ScenarioCreationViewModel(context, revenue, smartRepository, dumbRepository, display)

    @Test
    fun simpleSaveKeepsTheSubmittedNameAndTypeUntilItFinishes() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val finishSave = CompletableDeferred<Unit>()
        try {
            coEvery { dumbRepository.addDumbScenario(any()) } coAnswers { finishSave.await() }
            model.setName(" First draft ")
            model.setSelectedType(ScenarioTypeSelection.DUMB)

            model.createScenario()
            assertFalse(model.canDismiss())
            model.reset()
            model.setName("Changed")
            model.setSelectedType(ScenarioTypeSelection.SMART)
            model.createScenario()
            runCurrent()

            coVerify(exactly = 1) { dumbRepository.addDumbScenario(match { it.name == "First draft" }) }
            coVerify(exactly = 0) { smartRepository.addScenario(any()) }
            assertEquals(CreationStatus.Saving, model.state.value.status)
            finishSave.complete(Unit)
            runCurrent()
            assertEquals(CreationStatus.Saved, model.state.value.status)
        } finally {
            finishSave.complete(Unit)
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun smartInsertRejectionKeepsTheDraftForRetry() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            coEvery { smartRepository.addScenario(match { it.name == "Smart draft" }) } returnsMany listOf(-1L, 12L)
            model.setName("Smart draft")
            model.createScenario()
            runCurrent()
            assertEquals(ScenarioCreationDraft("Smart draft", status = CreationStatus.Failed), model.state.value)

            model.createScenario()
            runCurrent()
            assertEquals(CreationStatus.Saved, model.state.value.status)
        } finally {
            Dispatchers.resetMain()
        }
    }
}
