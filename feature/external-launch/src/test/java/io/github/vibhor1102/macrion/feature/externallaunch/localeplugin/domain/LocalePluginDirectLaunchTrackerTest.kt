/*
 * Copyright (C) 2026 Vibhor Goel
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalePluginDirectLaunchTrackerTest {

    private val tracker = LocalePluginDirectLaunchTracker()

    private fun registerDirectLaunch(requestId: String) {
        tracker.registerLaunch(requestId)
        tracker.markDirectLaunchPending(requestId)
    }

    @Test
    fun `a launch whose lookup is still pending does not occupy the execution activity`() {
        tracker.registerLaunch("lookup")
        tracker.registerLaunch("next")

        assertFalse(tracker.hasAnotherInFlightRequest("next"))
        assertFalse(tracker.claimDirectLaunch("lookup"))
    }

    @Test
    fun `opening one request does not acknowledge another pending request`() {
        registerDirectLaunch("first")
        assertTrue(tracker.claimDirectLaunch("first"))
        registerDirectLaunch("second")

        assertTrue(tracker.consumeOpened("first"))
        assertFalse(tracker.consumeOpened("second"))
    }

    @Test
    fun `an acknowledgement is consumed only once`() {
        registerDirectLaunch("request")
        tracker.claimDirectLaunch("request")

        assertTrue(tracker.consumeOpened("request"))
        assertFalse(tracker.consumeOpened("request"))
    }

    @Test
    fun `a fallback notification acknowledgement does not remain in memory`() {
        registerDirectLaunch("request")
        tracker.abandon("request")
        assertFalse(tracker.claimDirectLaunch("request"))

        assertFalse(tracker.consumeOpened("request"))
    }

    @Test
    fun `a newer request supersedes an older request`() {
        registerDirectLaunch("first")
        registerDirectLaunch("second")

        assertFalse(tracker.isLatest("first"))
        assertTrue(tracker.isLatest("second"))
    }

    @Test
    fun `a late direct launch cannot revive a superseded request`() {
        registerDirectLaunch("first")
        registerDirectLaunch("second")

        assertFalse(tracker.claimDirectLaunch("first"))
        assertTrue(tracker.claimDirectLaunch("second"))
    }

    @Test
    fun `only the latest fallback request can be claimed`() {
        registerDirectLaunch("first")
        tracker.abandon("first")
        registerDirectLaunch("second")
        tracker.abandon("second")

        assertFalse(tracker.claimFallbackLaunch("first"))
        assertTrue(tracker.claimFallbackLaunch("second"))
    }

    @Test
    fun `recovered fallback claim restores process state`() {
        assertTrue(tracker.claimRecoveredLaunch("recovered"))

        assertTrue(tracker.isLatest("recovered"))
        assertTrue(tracker.isCurrentExecution("recovered"))
    }

    @Test
    fun `stored recovery cannot replace a newer request or revive an abandoned launch`() {
        assertTrue(tracker.canRecoverLaunch())
        registerDirectLaunch("latest")
        tracker.abandon("latest")

        assertFalse(tracker.canRecoverLaunch())
        assertFalse(tracker.claimRecoveredLaunch("old"))
        assertFalse(tracker.claimRecoveredLaunch("latest"))
        assertFalse(tracker.claimDirectLaunch("latest"))
        assertTrue(tracker.claimFallbackLaunch("latest"))
    }

    @Test
    fun `stopping invalidates direct and fallback requests even if Android delivers them late`() {
        registerDirectLaunch("stopped")
        tracker.stopPendingLaunches()

        assertFalse(tracker.claimDirectLaunch("stopped"))
        assertFalse(tracker.claimFallbackLaunch("stopped"))
        assertFalse(tracker.claimRecoveredLaunch("stopped"))
        registerDirectLaunch("new")
        assertTrue(tracker.claimDirectLaunch("new"))
    }

    @Test
    fun `a pending request makes a later request in flight`() {
        registerDirectLaunch("first")
        registerDirectLaunch("second")

        assertTrue(tracker.hasAnotherInFlightRequest("second"))

        tracker.abandon("first")
        assertFalse(tracker.hasAnotherInFlightRequest("second"))
    }

    @Test
    fun `an open execution makes a later request in flight until it closes`() {
        registerDirectLaunch("first")
        tracker.claimDirectLaunch("first")
        registerDirectLaunch("second")

        assertTrue(tracker.hasAnotherInFlightRequest("second"))

        tracker.markExecutionClosed("first")
        assertFalse(tracker.hasAnotherInFlightRequest("second"))
    }

    @Test
    fun `fallback claim does not replace an active execution`() {
        registerDirectLaunch("first")
        assertTrue(tracker.claimDirectLaunch("first"))
        registerDirectLaunch("second")
        tracker.abandon("second")

        assertFalse(tracker.claimFallbackLaunch("second"))
        assertTrue(tracker.hasAnotherInFlightRequest("second"))
        assertFalse(tracker.isCurrentExecution("second"))
    }

    @Test
    fun `awaiting projection tracks active execution and allows auto-run pending`() {
        registerDirectLaunch("first")
        assertTrue(tracker.claimDirectLaunch("first"))

        tracker.markAwaitingProjection("first")
        org.junit.Assert.assertEquals("first", tracker.getAwaitingProjectionRequestId())

        tracker.markAutoRunPending("first")
        assertTrue(tracker.consumeAutoRun("first"))
        assertFalse(tracker.consumeAutoRun("first"))
        assertNull(tracker.getAwaitingProjectionRequestId())
    }

    @Test
    fun `awaiting projection is ignored for non-current execution`() {
        registerDirectLaunch("first")
        tracker.markAwaitingProjection("first")

        assertNull(tracker.getAwaitingProjectionRequestId())
    }

    @Test
    fun `a newer launch request clears in-flight awaiting projection and auto-run`() {
        registerDirectLaunch("first")
        assertTrue(tracker.claimDirectLaunch("first"))
        tracker.markAwaitingProjection("first")
        tracker.markAutoRunPending("first")

        registerDirectLaunch("second")

        assertNull(tracker.getAwaitingProjectionRequestId())
        assertFalse(tracker.consumeAutoRun("first"))
    }

    @Test
    fun `clearAllAutoRun clears awaiting projection and auto run`() {
        registerDirectLaunch("first")
        assertTrue(tracker.claimDirectLaunch("first"))
        tracker.markAwaitingProjection("first")
        tracker.markAutoRunPending("first")

        tracker.clearAllAutoRun()

        assertNull(tracker.getAwaitingProjectionRequestId())
        assertFalse(tracker.consumeAutoRun("first"))
    }
}

