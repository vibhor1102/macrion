/*
 * Copyright (C) 2026 Vibhor Goel
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain

import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class LocalePluginDirectLaunchTracker @Inject constructor() {

    private val pendingRequests = mutableSetOf<String>()
    private val openedRequests = mutableSetOf<String>()
    private var diskRecoveryAllowed = true
    private var latestRequestId: String? = null
    private var activeExecutionRequestId: String? = null
    private var awaitingProjectionDirectRequestId: String? = null
    private val autoRunRequestIds = mutableSetOf<String>()

    @Synchronized
    fun registerLaunch(requestId: String) {
        clearAllAutoRun()
        diskRecoveryAllowed = false
        latestRequestId = requestId
    }

    @Synchronized
    fun markDirectLaunchPending(requestId: String) {
        if (isLatest(requestId)) pendingRequests.add(requestId)
    }

    /**
     * Claims a direct background launch. A request which timed out, was replaced, or was stopped
     * must never be allowed to revive when Android delivers its PendingIntent late.
     */
    @Synchronized
    fun claimDirectLaunch(requestId: String): Boolean {
        if (!isLatest(requestId)) return false
        if (activeExecutionRequestId == requestId) return true
        if (activeExecutionRequestId != null || !pendingRequests.remove(requestId)) return false

        activeExecutionRequestId = requestId
        openedRequests.add(requestId)
        return true
    }

    /** Claims the latest notification continuation only when another launch is not already on screen. */
    @Synchronized
    fun claimFallbackLaunch(requestId: String): Boolean {
        if (!isLatest(requestId)) return false
        if (activeExecutionRequestId?.let { it != requestId } == true) return false
        activeExecutionRequestId = requestId
        return true
    }

    /** Recovery from disk is for process restart. A live request already owns the launch. */
    @Synchronized
    fun claimRecoveredLaunch(requestId: String): Boolean {
        if (!diskRecoveryAllowed) return false
        diskRecoveryAllowed = false
        latestRequestId = requestId
        activeExecutionRequestId = requestId
        return true
    }

    @Synchronized
    fun canRecoverLaunch(): Boolean = diskRecoveryAllowed

    @Synchronized
    fun stopPendingLaunches() {
        diskRecoveryAllowed = false
        latestRequestId = null
        pendingRequests.clear()
        openedRequests.clear()
        clearAllAutoRun()
    }

    @Synchronized
    fun hasLatestRequest(): Boolean = latestRequestId != null

    @Synchronized
    fun consumeOpened(requestId: String): Boolean {
        pendingRequests.remove(requestId)
        return openedRequests.remove(requestId)
    }

    @Synchronized
    fun abandon(requestId: String) {
        clearAwaitingProjection(requestId)
        autoRunRequestIds.remove(requestId)
        pendingRequests.remove(requestId)
        openedRequests.remove(requestId)
    }

    /**
     * A second background request must not be sent to the same translucent helper Activity while
     * a first request is awaiting permission or being displayed. The caller should offer the
     * notification continuation instead.
     */
    @Synchronized
    fun hasAnotherInFlightRequest(requestId: String): Boolean =
        (activeExecutionRequestId?.let { it != requestId } == true) ||
            pendingRequests.any { it != requestId }

    @Synchronized
    fun markExecutionClosed(requestId: String?) {
        if (requestId != null) {
            clearAwaitingProjection(requestId)
            autoRunRequestIds.remove(requestId)
            if (activeExecutionRequestId == requestId) activeExecutionRequestId = null
        }
    }

    @Synchronized
    fun markAwaitingProjection(requestId: String) {
        if (isCurrentExecution(requestId)) {
            awaitingProjectionDirectRequestId = requestId
        }
    }

    @Synchronized
    fun clearAwaitingProjection(requestId: String?) {
        if (awaitingProjectionDirectRequestId == requestId) awaitingProjectionDirectRequestId = null
    }

    @Synchronized
    fun getAwaitingProjectionRequestId(): String? {
        val id = awaitingProjectionDirectRequestId ?: return null
        return if (isCurrentExecution(id)) id else null
    }

    @Synchronized
    fun markAutoRunPending(requestId: String) {
        if (getAwaitingProjectionRequestId() == requestId) {
            autoRunRequestIds.add(requestId)
        }
    }

    @Synchronized
    fun consumeAutoRun(requestId: String): Boolean {
        clearAwaitingProjection(requestId)
        return autoRunRequestIds.remove(requestId)
    }

    @Synchronized
    fun clearAllAutoRun() {
        awaitingProjectionDirectRequestId = null
        autoRunRequestIds.clear()
    }

    @Synchronized
    fun isLatest(requestId: String): Boolean = latestRequestId == requestId

    @Synchronized
    fun isCurrentExecution(requestId: String?): Boolean =
        requestId != null && isLatest(requestId) && activeExecutionRequestId == requestId
}
