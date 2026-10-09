/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Point
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.advanced.navigation.AdvancedAlphaNavigation
import io.github.vibhor1102.macrion.advanced.notifications.AdvancedMacroNotificationAuthority
import io.github.vibhor1102.macrion.advanced.notifications.AdvancedMacroNotificationIntents
import io.github.vibhor1102.macrion.advanced.proof.ScreenProofReservation
import io.github.vibhor1102.macrion.advanced.source.AdvancedMacroEditorEntry
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDocument
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroStore
import io.github.vibhor1102.macrion.core.base.data.AppComponentsProvider
import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.IO
import io.github.vibhor1102.macrion.core.common.accessibility.domain.LocalAccessibilityServiceConnection
import io.github.vibhor1102.macrion.core.common.permissions.PermissionsController
import io.github.vibhor1102.macrion.core.common.permissions.model.PermissionAccessibilityService
import io.github.vibhor1102.macrion.core.common.permissions.model.PermissionOverlay
import io.github.vibhor1102.macrion.core.common.permissions.model.PermissionPostNotification
import io.github.vibhor1102.macrion.core.common.quality.domain.QualityRepository
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@HiltViewModel
internal class AdvancedOverlayLauncherViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    savedState: SavedStateHandle,
    val permissions: PermissionsController,
    private val quality: QualityRepository,
    private val appComponents: AppComponentsProvider,
    private val accessibility: LocalAccessibilityServiceConnection,
    @Dispatcher(IO) private val ioDispatcher: CoroutineDispatcher,
) : ViewModel() {
    val macroId: String = savedState[AdvancedAlphaNavigation.EXTRA_MACRO_ID] ?: ""
    val authoring: Boolean = savedState[AdvancedMacroEditorEntry.EXTRA_AUTHORING] ?: false
    val returnAfterLoad: Boolean = savedState[AdvancedAlphaNavigation.EXTRA_RETURN_AFTER_LOAD] ?: false
    val notificationEntry = savedState.contains(AdvancedMacroNotificationIntents.EXTRA_SESSION_TOKEN)
    private val expectedSessionToken: String? = savedState[AdvancedMacroNotificationIntents.EXTRA_SESSION_TOKEN]
    private val store = AdvancedMacroStore(File(context.filesDir, "advanced-macros-alpha"))
    private val loader = AdvancedOverlayLoadCoordinator<ProjectionGrant>(
        acquire = { ScreenProofReservation.tryAcquire(it, macroId) },
        owns = ScreenProofReservation::isOwnedBy,
        release = ScreenProofReservation::release,
    )
    val loadState = loader.state
    private val mutableHostState = MutableStateFlow(OverlayMacroProofState())
    val hostState = mutableHostState.asStateFlow()
    private var host: AdvancedOverlayLauncherHost? = null
    private var hostConnectionOwner: Any? = null
    private var hostObservation: Job? = null
    private var displaySize = Point()
    private var cleared = false
    private var troubleshootingDismissed: (() -> Unit)? = null

    var document by mutableStateOf<AdvancedMacroDocument?>(null)
        private set
    var loading by mutableStateOf(true)
        private set
    var hostConnected by mutableStateOf(false)
        private set
    var message by mutableStateOf<String?>(null)
        private set
    var showTroubleshooting by mutableStateOf(false)
        private set

    init {
        viewModelScope.launch {
            try {
                require(macroId.isNotEmpty()) { "Open the alpha overlay from a saved macro." }
                document = withContext(ioDispatcher) { store.snapshot(macroId) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                message = "Unable to load this macro: ${error.message}"
            } finally { loading = false }
        }
    }

    fun ownsSession(state: OverlayMacroProofState): Boolean = hostConnected && state.generalOverlay && state.macroId == macroId &&
        (!notificationEntry || AdvancedMacroNotificationAuthority.isCurrentSession(
            macroId, expectedSessionToken, state.macroId, state.sessionToken,
        ))

    fun canLoad(state: OverlayMacroProofState): Boolean = !notificationEntry && !loading && document != null &&
        hostConnected && !loadState.value.isBusy &&
        (state.phase == OverlayMacroProofPhase.EMPTY || state.phase == OverlayMacroProofPhase.ERROR)

    fun beginLoad() {
        if (cleared || !canLoad(hostState.value) || !loader.begin()) return
        message = null
        // These checks need only an application Context; requests themselves use PermissionsHost's current Activity.
        permissions.startPermissionsUiFlow(
            activity = context,
            permissions = listOf(
                PermissionOverlay(),
                PermissionAccessibilityService(appComponents.macrionServiceComponentName, accessibility::isServiceStarted),
                PermissionPostNotification(optional = true),
            ),
            onAllGranted = ::permissionsGranted,
            onMandatoryDenied = {
                if (!cleared) {
                    loader.fail()
                    message = context.getString(R.string.screen_proof_preconditions)
                }
            },
        )
    }

    private fun permissionsGranted() {
        if (cleared || loadState.value.stage != AdvancedOverlayLoadStage.PREPARING) return
        quality.startTroubleshootingUiFlowIfNeeded(
            showTroubleshooting = { onDismissed ->
                if (!cleared && loadState.value.stage == AdvancedOverlayLoadStage.PREPARING) {
                    troubleshootingDismissed = onDismissed
                    showTroubleshooting = true
                }
            },
            onCompleted = { if (!cleared) loader.readyForProjection() },
        )
    }

    fun dismissTroubleshooting() {
        showTroubleshooting = false
        val completion = troubleshootingDismissed
        troubleshootingDismissed = null
        if (!cleared) completion?.invoke()
    }

    fun reserveProjection(size: Point): Boolean {
        if (cleared || notificationEntry || loadState.value.stage != AdvancedOverlayLoadStage.READY_FOR_PROJECTION) return false
        if (!ScreenProofReservation.canStart(context)) {
            loader.fail()
            message = context.getString(R.string.screen_proof_preconditions)
            return false
        }
        displaySize = Point(size)
        return loader.beginProjection()
    }

    fun projectionUnavailable(error: Exception) {
        if (cleared) return
        loader.fail()
        message = context.getString(R.string.screen_proof_unavailable, error.message.orEmpty())
    }

    fun projectionResult(resultCode: Int, data: Intent?, size: Point) {
        if (cleared) return
        displaySize = Point(size)
        loader.projectionResult(if (resultCode == Activity.RESULT_OK && data != null) ProjectionGrant(resultCode, data) else null)
        transferPendingProjection()
    }

    /** Connections are Activity-owned; a late detach from an old Activity cannot remove a newer binding. */
    fun attachHost(connectionOwner: Any, service: AdvancedOverlayLauncherHost, size: Point) {
        if (cleared) return
        displaySize = Point(size)
        hostObservation?.cancel()
        hostConnectionOwner = connectionOwner
        host = service
        hostConnected = true
        onHostState(service.state.value)
        hostObservation = viewModelScope.launch { service.state.collect(::onHostState) }
        transferPendingProjection()
    }

    fun detachHost(connectionOwner: Any) {
        if (hostConnectionOwner !== connectionOwner) return
        hostConnectionOwner = null
        host = null
        hostConnected = false
        hostObservation?.cancel()
        hostObservation = null
    }

    private fun transferPendingProjection() {
        if (cleared || notificationEntry) return
        val service = host ?: return
        loader.transferPending { grant ->
            service.loadGeneral(grant.resultCode, grant.data, displaySize, loader.owner, macroId, store)
        }
        // Preparation can fail synchronously after acceptance; don't await another state emission to enable retry.
        onHostState(service.state.value)
    }

    private fun onHostState(state: OverlayMacroProofState) {
        if (cleared) return
        mutableHostState.value = state
        if (ownsSession(state) && state.phase == OverlayMacroProofPhase.LOADED) loader.loaded()
        else if (state.phase == OverlayMacroProofPhase.EMPTY || state.phase == OverlayMacroProofPhase.ERROR) {
            loader.sessionEnded(failed = state.phase == OverlayMacroProofPhase.ERROR)
        }
    }

    fun closeSession() {
        if (!cleared && ownsSession(hostState.value)) host?.close()
    }

    override fun onCleared() {
        cleared = true
        troubleshootingDismissed = null
        hostObservation?.cancel()
        host = null
        loader.close()
        super.onCleared()
    }

    private data class ProjectionGrant(val resultCode: Int, val data: Intent)
}
