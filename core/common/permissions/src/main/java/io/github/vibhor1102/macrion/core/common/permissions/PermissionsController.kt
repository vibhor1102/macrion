/*
 * Copyright (C) 2024 Kevin Buzeau
 * Copyright (C) 2026 Vibhor Goel
 *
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

    private val permissionsRequestedLeft: MutableSet<Permission> = mutableSetOf()

    private val _uiState: MutableStateFlow<PermissionUiState> = MutableStateFlow(PermissionUiState.Idle)
    val uiState: StateFlow<PermissionUiState> = _uiState

    private var currentContext: Context? = null
    private var allGrantedCallback: (() -> Unit)? = null
    private var mandatoryDeniedCallback: (() -> Unit)? = null

    fun startPermissionsUiFlow(
        activity: Context,
        permissions: List<Permission>,
        onAllGranted: () -> Unit,
        onMandatoryDenied: (() -> Unit)? = null,
        resumeExisting: Boolean = false,
    ) {
        if (permissions.isEmpty()) return

        allGrantedCallback = onAllGranted
        mandatoryDeniedCallback = onMandatoryDenied
        currentContext = activity
        // ActivityRetainedScoped: replace callbacks capturing the old Activity after rotation,
        // while preserving a permission dialog/result already in progress.
        if (resumeExisting && _uiState.value != PermissionUiState.Idle) return

        permissionsRequestedLeft.clear()

        permissions.forEach { permission ->
            if (!permission.checkIfGranted(activity)) permissionsRequestedLeft.add(permission)
        }

        Log.i(TAG, "Requesting missing permissions $permissions")

        handleNextPermission(activity)
    }

    private fun handleNextPermission(context: Context) {
        while (permissionsRequestedLeft.isNotEmpty()) {
            val nextPermission = permissionsRequestedLeft.first()
            permissionsRequestedLeft.remove(nextPermission)
            if (nextPermission.isOptionalAndRequestedBefore(context)) {
                Log.d(TAG, "Skipping already requested permission $nextPermission")
                continue
            }

            Log.i(TAG, "show permission dialog for $nextPermission")
            _uiState.value = PermissionUiState.Request(nextPermission)
            return
        }
        notifyAllGranted()
    }

    fun onPermissionResult(request: PermissionUiState.Request, isGranted: Boolean) {
        if (_uiState.value !== request) return
        val currentPermission = request.permission
        Log.i(TAG, "onPermissionResult: $currentPermission isGranted=$isGranted")

        val context = currentContext
        if (isGranted || currentPermission.isOptional) {
            if (context != null) {
                handleNextPermission(context)
            } else {
                notifyAllGranted()
            }
        } else {
            _uiState.value = PermissionUiState.MandatoryDenied()
        }
    }

    fun onMandatoryDeniedDismissed(denial: PermissionUiState.MandatoryDenied) {
        if (_uiState.value !== denial) return
        val callback = mandatoryDeniedCallback
        clear()
        callback?.invoke()
    }

    private fun notifyAllGranted() {
        val callback = allGrantedCallback
        clear()
        callback?.invoke()
    }

    private fun clear() {
        allGrantedCallback = null
        mandatoryDeniedCallback = null
        currentContext = null
        permissionsRequestedLeft.clear()
        _uiState.value = PermissionUiState.Idle
    }

    private fun Permission.isOptionalAndRequestedBefore(context: Context) =
        isOptional && hasBeenRequestedBefore(context)
}

private const val TAG = "PermissionsController"
