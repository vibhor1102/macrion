/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class AdvancedOverlayLoadStage {
    IDLE, PREPARING, READY_FOR_PROJECTION, AWAITING_PROJECTION, AWAITING_HOST, LOADING, LOADED,
}

internal enum class AdvancedOverlayLoadFailure {
    RESERVED, PROJECTION_DENIED, OWNERSHIP_LOST, HOST_REJECTED, PREPARATION_FAILED, LOAD_FAILED,
}

internal data class AdvancedOverlayLoadState(
    val stage: AdvancedOverlayLoadStage = AdvancedOverlayLoadStage.IDLE,
    val failure: AdvancedOverlayLoadFailure? = null,
) {
    val isBusy: Boolean get() = stage != AdvancedOverlayLoadStage.IDLE && stage != AdvancedOverlayLoadStage.LOADED
}

/** Retained by the launcher ViewModel: projection consent and capture ownership outlive its Activity. */
internal class AdvancedOverlayLoadCoordinator<Grant>(
    private val acquire: (owner: Any) -> Boolean,
    private val owns: (owner: Any) -> Boolean,
    private val release: (owner: Any) -> Unit,
) {
    val owner = Any()
    private val mutableState = MutableStateFlow(AdvancedOverlayLoadState())
    val state = mutableState.asStateFlow()
    private var pendingGrant: Grant? = null
    private var transferred = false
    private var closed = false

    fun begin(): Boolean {
        if (closed || mutableState.value.stage != AdvancedOverlayLoadStage.IDLE) return false
        mutableState.value = AdvancedOverlayLoadState(AdvancedOverlayLoadStage.PREPARING)
        return true
    }

    fun readyForProjection() {
        if (!closed && mutableState.value.stage == AdvancedOverlayLoadStage.PREPARING) {
            mutableState.value = AdvancedOverlayLoadState(AdvancedOverlayLoadStage.READY_FOR_PROJECTION)
        }
    }

    fun beginProjection(): Boolean {
        if (closed || mutableState.value.stage != AdvancedOverlayLoadStage.READY_FOR_PROJECTION) return false
        if (!acquire(owner)) {
            fail(AdvancedOverlayLoadFailure.RESERVED)
            return false
        }
        mutableState.value = AdvancedOverlayLoadState(AdvancedOverlayLoadStage.AWAITING_PROJECTION)
        return true
    }

    fun projectionResult(grant: Grant?) {
        if (closed || mutableState.value.stage != AdvancedOverlayLoadStage.AWAITING_PROJECTION) return
        if (grant == null) {
            fail(AdvancedOverlayLoadFailure.PROJECTION_DENIED)
            return
        }
        if (!owns(owner)) {
            fail(AdvancedOverlayLoadFailure.OWNERSHIP_LOST)
            return
        }
        pendingGrant = grant
        mutableState.value = AdvancedOverlayLoadState(AdvancedOverlayLoadStage.AWAITING_HOST)
    }

    /** Consume consent only when a host is bound; a successful acceptance transfers the lease. */
    fun transferPending(accept: (Grant) -> Boolean): Boolean {
        if (closed || mutableState.value.stage != AdvancedOverlayLoadStage.AWAITING_HOST) return false
        val grant = pendingGrant ?: return false
        if (!owns(owner)) {
            fail(AdvancedOverlayLoadFailure.OWNERSHIP_LOST)
            return false
        }
        pendingGrant = null
        if (!accept(grant)) {
            fail(AdvancedOverlayLoadFailure.HOST_REJECTED)
            return false
        }
        transferred = true
        mutableState.value = AdvancedOverlayLoadState(AdvancedOverlayLoadStage.LOADING)
        return true
    }

    /** Loading succeeds after the service reports an attached toolbar, rather than just accepting consent. */
    fun loaded() {
        if (!closed && transferred && mutableState.value.stage == AdvancedOverlayLoadStage.LOADING) {
            mutableState.value = AdvancedOverlayLoadState(AdvancedOverlayLoadStage.LOADED)
        }
    }

    /** Called only after the service has completed cleanup and relinquished capture. */
    fun sessionEnded(failed: Boolean) {
        if (closed || !transferred) return
        transferred = false
        release(owner)
        mutableState.value = AdvancedOverlayLoadState(failure =
            if (failed) AdvancedOverlayLoadFailure.LOAD_FAILED else null)
    }

    fun fail(failure: AdvancedOverlayLoadFailure = AdvancedOverlayLoadFailure.PREPARATION_FAILED) {
        if (closed || transferred) return
        pendingGrant = null
        release(owner)
        mutableState.value = AdvancedOverlayLoadState(failure = failure)
    }

    /** Activity recreation does not call this. A departed launcher cannot release a service-owned session. */
    fun close() {
        if (closed) return
        closed = true
        pendingGrant = null
        if (!transferred) release(owner)
        mutableState.value = AdvancedOverlayLoadState()
    }
}
