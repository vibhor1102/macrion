/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.desktop

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

/** Runtime permission requests need an Activity even when editing from the overlay. */
internal class DesktopConnectionPermissionActivity : ComponentActivity() {
    private val request = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startSession() else {
            DesktopConnection.state.value = DesktopConnectionState(error = "Local-network access is required to connect your computer")
            finish()
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return
        if (Build.VERSION.SDK_INT >= 37 && checkSelfPermission(LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED)
            request.launch(LOCAL_NETWORK)
        else startSession()
    }
    private fun startSession() {
        try { ContextCompat.startForegroundService(this, Intent(this, DesktopConnectionService::class.java)) }
        catch (failure: Exception) { DesktopConnection.state.value = DesktopConnectionState(error = failure.message) }
        finish()
    }
    companion object { private const val LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK" }
}
