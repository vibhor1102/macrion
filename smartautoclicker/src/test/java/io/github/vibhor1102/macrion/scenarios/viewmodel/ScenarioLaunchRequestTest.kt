/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.scenarios.viewmodel

import androidx.lifecycle.ViewModelStore
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.common.quality.domain.QualityRepository
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.scenarios.list.model.ScenarioListUiState
import io.github.vibhor1102.macrion.scenarios.viewmodel.ScenarioLaunchRequest.Step
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

@OptIn(ExperimentalCoroutinesApi::class)
class ScenarioLaunchRequestTest {
    @Test
    fun aNewSelectionCannotReplaceAnOutstandingPermissionOrTroubleshootingRequest() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val result = CompletableDeferred<Boolean>()
        val store = ViewModelStore()
        try {
            val quality = mock<QualityRepository>()
            whenever(quality.shouldShowTroubleshooting()).doSuspendableAnswer { result.await() }
            val model = model(quality)
            store.put("scenario", model)
            val original = scenarioItem(1)
            val next = scenarioItem(2)

            assertTrue(model.beginLaunch(original))
            val permissions = requireNotNull(model.launchRequest.value)
            assertFalse(model.beginLaunch(next))
            model.onPermissionsGranted(permissions)
            runCurrent()
            assertEquals(Step.CheckingTroubleshooting, model.launchRequest.value?.step)
            assertFalse(model.beginLaunch(next))

            result.complete(true)
            runCurrent()
            val troubleshooting = requireNotNull(model.launchRequest.value)
            assertEquals(Step.Troubleshooting, troubleshooting.step)
            assertEquals(original, troubleshooting.item)
            assertFalse(model.beginLaunch(next))
            assertFalse(model.consumeLaunch(troubleshooting))

            model.onTroubleshootingDismissed(troubleshooting)
            val ready = requireNotNull(model.launchRequest.value)
            assertEquals(Step.Ready, ready.step)
            assertTrue(model.consumeLaunch(ready))
            assertFalse(model.consumeLaunch(ready))
            assertNull(model.launchRequest.value)
            assertTrue(model.beginLaunch(next))
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aLatePermissionCallbackCannotCompleteAReplacementForTheSameScenario() {
        val model = model(mock())
        val item = scenarioItem(1)
        assertTrue(model.beginLaunch(item))
        val closed = requireNotNull(model.launchRequest.value)
        model.onPermissionsDenied(closed)
        assertTrue(model.beginLaunch(item))
        val replacement = requireNotNull(model.launchRequest.value)

        model.onPermissionsGranted(closed)
        model.onPermissionsDenied(closed)

        assertTrue(model.launchRequest.value === replacement)
        assertEquals(Step.Permissions, replacement.step)
    }

    private fun scenarioItem(id: Long) = ScenarioListUiState.Item.ScenarioItem.Empty.Smart(
        scenario = Scenario(Identifier(databaseId = id), "Scenario $id", 600),
        lastStartTimestamp = 0,
        startCount = 0,
    )

    private fun model(quality: QualityRepository) =
        ScenarioViewModel(quality, mock(), mock(), mock(), mock(), mock())
}
