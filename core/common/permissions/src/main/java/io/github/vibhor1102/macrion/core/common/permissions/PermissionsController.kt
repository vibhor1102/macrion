/*
 * Copyright (C) 2024 Kevin Buzeau
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package io.github.vibhor1102.macrion.core.common.permissions

import android.content.Context
import android.util.Log
import dagger.hilt.android.scopes.ActivityRetainedScoped
import io.github.vibhor1102.macrion.core.common.permissions.model.Permission
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject

sealed interface PermissionUiState {
    data object Idle : PermissionUiState
    class Request(val permission: Permission) : PermissionUiState
    class MandatoryDenied internal constructor() : PermissionUiState
}

@ActivityRetainedScoped
class PermissionsController @Inject constructor() {

    private data class PendingFlow(
        val activity: Context,
        val remaining: ArrayDeque<Permission>,
        val onAllGranted: () -> Unit,
        val onMandatoryDenied: (() -> Unit)?,
    )

    private val _uiState: MutableStateFlow<PermissionUiState> = MutableStateFlow(PermissionUiState.Idle)
    val uiState: StateFlow<PermissionUiState> = _uiState

    private var pendingFlow: PendingFlow? = null

    fun startPermissionsUiFlow(
        activity: Context,
        permissions: List<Permission>,
        onAllGranted: () -> Unit,
        onMandatoryDenied: (() -> Unit)? = null,
        resumeExisting: Boolean = false,
    ) {
        if (permissions.isEmpty()) return

        val previous = pendingFlow
        if (resumeExisting && previous != null) {
            // Rebind callbacks to the recreated Activity without replacing the in-flight request.
            pendingFlow = previous.copy(
                activity = activity,
                onAllGranted = onAllGranted,
                onMandatoryDenied = onMandatoryDenied,
            )
            return
        }

        val flow = PendingFlow(activity, ArrayDeque(permissions.distinct()), onAllGranted, onMandatoryDenied)
        pendingFlow = flow
        Log.i(TAG, "Checking permissions $permissions")
        requestNextPermission(flow)
    }

    private fun requestNextPermission(flow: PendingFlow) {
        while (flow.remaining.isNotEmpty()) {
            val permission = flow.remaining.removeFirst()
            if (permission.checkIfGranted(flow.activity)) continue
            if (permission.isOptionalAndRequestedBefore(flow.activity)) {
                Log.d(TAG, "Skipping already requested permission $permission")
                continue
            }

            Log.i(TAG, "show permission dialog for $permission")
            _uiState.value = PermissionUiState.Request(permission)
            return
        }
        clear()
        flow.onAllGranted()
    }

    fun onPermissionResult(request: PermissionUiState.Request, isGranted: Boolean) {
        if (_uiState.value !== request) return
        val flow = pendingFlow ?: return
        val permission = request.permission
        Log.i(TAG, "onPermissionResult: $permission isGranted=$isGranted")

        if (isGranted || permission.isOptional) {
            requestNextPermission(flow)
        } else {
            _uiState.value = PermissionUiState.MandatoryDenied()
        }
    }

    fun onMandatoryDeniedDismissed(denial: PermissionUiState.MandatoryDenied) {
        if (_uiState.value !== denial) return
        val flow = pendingFlow ?: return
        clear()
        flow.onMandatoryDenied?.invoke()
    }

    /** Release any in-flight Activity reference and callbacks when the hosting flow exits early. */
    fun clearPendingFlow() {
        clear()
    }

    private fun clear() {
        pendingFlow = null
        _uiState.value = PermissionUiState.Idle
    }

    private fun Permission.isOptionalAndRequestedBefore(context: Context) =
        isOptional && hasBeenRequestedBefore(context)
}

private const val TAG = "PermissionsController"
