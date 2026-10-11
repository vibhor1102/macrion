/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Point
import android.os.IBinder
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import io.github.vibhor1102.macrion.advanced.navigation.HomeMacroSelection
import io.github.vibhor1102.macrion.advanced.navigation.AdvancedScenarioLoader
import io.github.vibhor1102.macrion.advanced.proof.ScreenProofReservation
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroStore
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Home owns permissions; the bound foreground service owns capture and the floating UI. */
class AdvancedScenarioLoaderImpl @Inject constructor(
    private val accessibility: io.github.vibhor1102.macrion.core.common.accessibility.domain.LocalAccessibilityServiceConnection,
    private val display: io.github.vibhor1102.macrion.core.display.config.DisplayConfigManager,
    private val recorder: io.github.vibhor1102.macrion.core.display.recorder.DisplayRecorder,
) : AdvancedScenarioLoader {
    override suspend fun selectFromHome(context: Context, selection: HomeMacroSelection): Boolean? {
        if (!ScreenProofReservation.isReserved()) return null
        val connected = CompletableDeferred<OverlayMacroProofHostService>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                val host = (binder as? OverlayMacroProofHostService.LocalBinder)?.service
                if (host != null) connected.complete(host)
                else connected.completeExceptionally(IllegalStateException("Overlay service unavailable"))
            }
            override fun onServiceDisconnected(name: ComponentName?) {
                connected.completeExceptionally(IllegalStateException("Overlay service disconnected"))
            }
        }
        val bound = context.bindService(Intent(context, OverlayMacroProofHostService::class.java), connection, 0)
        if (!bound) return false
        return try {
            withTimeout(15_000) { connected.await().selectFromHome(selection) }
        } catch (error: kotlinx.coroutines.TimeoutCancellationException) {
            false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            android.util.Log.e("AdvancedScenarioLoader", "Unable to select loaded macro", error)
            false
        } finally { context.unbindService(connection) }
    }

    override suspend fun switchFromSmart(context: Context, id: String): Boolean = withContext(kotlinx.coroutines.NonCancellable) {
        loadInternal(context, id, 0, Intent(), display.displayConfig.sizePx, useCurrentCapture = true)
    }
    override suspend fun load(context: Context, id: String, resultCode: Int, data: Intent, size: Point): Boolean {
        // Keep the previous macro until permission is granted and the destination is readable.
        return try {
            val store = AdvancedMacroStore(File(context.filesDir, "advanced-macros-alpha"))
            withContext(Dispatchers.IO) { store.snapshot(id) }
            if (accessibility.getLocalService()?.prepareForNewCapture() != true) return false
            loadInternal(context, id, resultCode, data, size, false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            android.util.Log.e("AdvancedScenarioLoader", "Unable to prepare macro", error)
            false
        }
    }
    private suspend fun loadInternal(context: Context, id: String, resultCode: Int, data: Intent, size: Point,
        useCurrentCapture: Boolean): Boolean {
        val owner = Any()
        if (!useCurrentCapture && !ScreenProofReservation.canStart(context)) return false
        val connected = CompletableDeferred<OverlayMacroProofHostService>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                val service = (binder as? OverlayMacroProofHostService.LocalBinder)?.service
                if (service == null) connected.completeExceptionally(IllegalStateException("Overlay service unavailable"))
                else connected.complete(service)
            }
            override fun onServiceDisconnected(name: ComponentName?) {
                connected.completeExceptionally(IllegalStateException("Overlay service disconnected"))
            }
        }
        var bound = false
        var accepted = false
        var detached = false
        var service: OverlayMacroProofHostService? = null
        try {
            val store = AdvancedMacroStore(File(context.filesDir, "advanced-macros-alpha"))
            withContext(Dispatchers.IO) { store.snapshot(id) }
            bound = context.bindService(Intent(context, OverlayMacroProofHostService::class.java), connection, Context.BIND_AUTO_CREATE)
            if (!bound) return false
            return withTimeout(15_000) {
                val host = connected.await().also { service = it }
                // Pin the destination and exclude unrelated launches throughout engine detachment.
                if (!ScreenProofReservation.tryAcquire(owner, id)) return@withTimeout false
                if (useCurrentCapture) {
                    val previous = accessibility.getLocalService() ?: return@withTimeout false
                    // A thrown partial detach still requires capture/foreground cleanup.
                    detached = true
                    detached = previous.detachSmartScenarioForCaptureTransfer()
                    if (!detached) return@withTimeout false
                }
                accepted = if (useCurrentCapture) host.loadWithCurrentCapture(size, owner, id, store)
                    else host.loadGeneral(resultCode, data, size, owner, id, store)
                if (detached && accepted) accessibility.getLocalService()?.completeCaptureTransfer()
                accepted && host.state.first { it.phase in setOf(OverlayMacroProofPhase.LOADED,
                    OverlayMacroProofPhase.ERROR, OverlayMacroProofPhase.EMPTY) }.let { it.isLoaded && it.macroId == id }
            }
        } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
            if (accepted) service?.close()
            return false
        } catch (cancelled: CancellationException) {
            if (accepted) service?.close()
            throw cancelled
        } catch (error: Exception) {
            android.util.Log.e("AdvancedScenarioLoader", "Unable to load overlay", error)
            if (accepted) service?.close()
            return false
        } finally {
            if (bound) context.unbindService(connection)
            if (!accepted) ScreenProofReservation.release(owner)
            if (detached && !accepted) withContext(kotlinx.coroutines.NonCancellable) {
                recorder.stopProjection()
                display.stopMonitoring()
                accessibility.getLocalService()?.completeCaptureTransfer()
            }
        }
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class AdvancedScenarioLoaderBinding {
    @Binds @IntoSet abstract fun bind(loader: AdvancedScenarioLoaderImpl): AdvancedScenarioLoader
}
