/* Copyright (C) 2026 Vibhor Goel */
package io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.scenariostate

import android.content.Context
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.feature.externallaunch.domain.ExternalLaunchActionHandler
import io.github.vibhor1102.macrion.feature.externallaunch.domain.ExternalLaunchRepository
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ScenarioStatusTests {
    private val context = mockk<Context>(relaxed = true)
    private val smart = mockk<IRepository>()

    @Test
    fun changingScenarioTypeWithTheSameIdRequestsARequery() {
        val actions = handler(smartId = 5)
        val repository = ExternalLaunchRepository(context, actions)
        repository.notifyScenarioStateChanged()
        every { actions.getSmartScenarioId() } returns null
        every { actions.getDumbScenarioId() } returns 5L
        repository.notifyScenarioStateChanged()
        repository.notifyScenarioStateChanged()

        verify(exactly = 2) { context.sendBroadcast(any()) }
    }

    @Test
    fun statePublicationCanBeRetriedAfterAndroidRefusesTheBroadcast() {
        val actions = handler(smartId = 5)
        val repository = ExternalLaunchRepository(context, actions)
        var attempts = 0
        every { context.sendBroadcast(any()) } answers {
            if (++attempts == 1) throw SecurityException("Broadcast unavailable")
        }

        repository.notifyScenarioStateChanged()
        repository.notifyScenarioStateChanged()
        repository.notifyScenarioStateChanged()

        verify(exactly = 2) { context.sendBroadcast(any()) }
    }

    @Test
    fun queryKeepsTheStateFromBeforeTheNameLookup() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val actions = handler(smartId = 5)
        val repository = ExternalLaunchRepository(context, actions)
        val nameLookup = CompletableDeferred<String>()
        every { smart.observeScenarioName(5) } returns flow { emit(nameLookup.await()) }
        val provider = ScenarioStateProvider(dispatcher, dispatcher, smart, mockk(), repository)

        val snapshot = async { provider.getSnapshot() }
        runCurrent()
        every { actions.getSmartScenarioId() } returns null
        every { actions.getDumbScenarioId() } returns 5L
        every { actions.isScenarioRunning() } returns true
        nameLookup.complete("Original")

        assertEquals(ScenarioStateSnapshot("Original", ScenarioState.PAUSED), snapshot.await())
    }

    private fun handler(smartId: Long) =
        mockk<ExternalLaunchActionHandler> {
            every { getSmartScenarioId() } returns smartId
            every { getDumbScenarioId() } returns null
            every { isScenarioRunning() } returns false
            every { isOverlayHidden() } returns false
            every { isScenarioConfigurationOpen() } returns false
        }
}
