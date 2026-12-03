/*
 * Copyright (C) 2026 Vibhor Goel
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.receiver

import android.content.Context
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain.LocalePluginActionExecutor
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain.LocalePluginCommandAdmission
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain.LocalePluginConfiguration
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain.LocalePluginConfigurationCodec
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain.LocalePluginDirectLaunchTracker
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain.LocalePluginLaunchFailureStore
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain.LocalePluginOperation
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain.ResolvedLocalePluginAction
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.notification.LocalePluginNotificationController
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import io.github.vibhor1102.macrion.core.ui.R as UiR

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class LocalePluginFireReceiverTest {

    private val context = mockk<Context>()
    private val codec = mockk<LocalePluginConfigurationCodec>()
    private val executor = mockk<LocalePluginActionExecutor>(relaxed = true)
    private val notifications = mockk<LocalePluginNotificationController>(relaxed = true)
    private val failureStore = mockk<LocalePluginLaunchFailureStore>(relaxed = true)
    private val tracker = LocalePluginDirectLaunchTracker()
    private val admission = LocalePluginCommandAdmission()

    @Test
    fun `stop invalidates a launch while its scenario lookup is outstanding`() = runTest {
        val resolveFirst = pauseFirstLookup()
        every { codec.decode("stop") } returns LocalePluginConfiguration(operation = LocalePluginOperation.STOP)

        receiver().handleFire(context, "stop")
        verify(exactly = 1) { executor.executeStop() }

        resolveFirst.complete(Unit)
        testScheduler.runCurrent()
        verify(exactly = 0) { executor.launchDumb(any()) }
        verify(exactly = 0) { notifications.showLaunchFallback(any(), any(), any()) }
        coVerify(exactly = 0) { failureStore.markLaunchPending(any(), any()) }
    }

    @Test
    fun `a newer quick lookup wins over an older slow lookup`() = runTest {
        val resolveFirst = pauseFirstLookup()
        val second = launchConfiguration(2)
        val secondAction = ResolvedLocalePluginAction.LaunchDumb(2L, "Second")
        every { codec.decode("second") } returns second
        coEvery { executor.resolve(second) } returns secondAction

        receiver().handleFire(context, "second")
        resolveFirst.complete(Unit)
        testScheduler.runCurrent()

        verify(exactly = 1) { executor.launchDumb(any()) }
        verify(exactly = 1) { executor.launchDumb(secondAction) }
        coVerify(exactly = 1) { failureStore.markLaunchPending(any(), any()) }
    }

    @Test
    fun `a failed lookup reports a retry and the next launch can proceed`() = runTest {
        val configuration = launchConfiguration(1)
        val action = ResolvedLocalePluginAction.LaunchDumb(1L, "Simple")
        every { codec.decode("launch") } returns configuration
        every { executor.areBasePermissionsReady(context) } returns true
        coEvery { executor.resolve(configuration) } throws IllegalStateException("Cannot read the database")

        receiver().handleFire(context, "launch")

        verify(exactly = 1) { notifications.showError(UiR.string.toast_scenario_launch_failed) }
        verify(exactly = 0) { executor.launchDumb(any()) }
        coVerify(exactly = 1) { failureStore.clearPendingLaunches(any()) }

        coEvery { executor.resolve(configuration) } returns action
        receiver().handleFire(context, "launch")

        verify(exactly = 1) { executor.launchDumb(action) }
    }

    @Test
    fun `a late lookup failure cannot report an error after Stop`() = runTest {
        val finishLookup = pauseFirstLookup { throw IllegalStateException("Cannot read the database") }
        every { codec.decode("stop") } returns LocalePluginConfiguration(operation = LocalePluginOperation.STOP)
        receiver().handleFire(context, "stop")

        finishLookup.complete(Unit)
        testScheduler.runCurrent()

        verify(exactly = 0) { notifications.showError(any()) }
        coVerify(exactly = 1) { failureStore.clearPendingLaunches(any()) }
    }

    private suspend fun TestScope.pauseFirstLookup(
        result: () -> ResolvedLocalePluginAction = { ResolvedLocalePluginAction.LaunchDumb(1L, "First") },
    ): CompletableDeferred<Unit> {
        val first = launchConfiguration(1)
        val firstStarted = CompletableDeferred<Unit>()
        val resolveFirst = CompletableDeferred<Unit>()
        every { codec.decode("first") } returns first
        every { executor.areBasePermissionsReady(context) } returns true
        coEvery { executor.resolve(first) } coAnswers {
            firstStarted.complete(Unit)
            resolveFirst.await()
            result()
        }
        launch { receiver().handleFire(context, "first") }
        firstStarted.await()
        return resolveFirst
    }

    private fun TestScope.receiver() = LocalePluginFireReceiver().also {
        it.codec = codec
        it.executor = executor
        it.notifications = notifications
        it.launchFailureStore = failureStore
        it.directLaunchTracker = tracker
        it.commandAdmission = admission
        it.ioDispatcher = StandardTestDispatcher(testScheduler)
    }

    private fun launchConfiguration(id: Long) =
        LocalePluginConfiguration(operation = LocalePluginOperation.LAUNCH, scenarioId = id, isSmart = false)

}
