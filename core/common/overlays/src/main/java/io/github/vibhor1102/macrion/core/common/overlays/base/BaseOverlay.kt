/*
 * Copyright (C) 2024 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.common.overlays.base

import io.github.vibhor1102.macrion.core.base.crash.CrashDiagnostics

import android.app.Application
import android.content.Context
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.View

import androidx.annotation.CallSuper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.Lifecycle.State
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelLazy
import androidx.lifecycle.lifecycleScope
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner

import io.github.vibhor1102.macrion.core.base.Dumpable
import io.github.vibhor1102.macrion.core.base.addDumpTabulationLvl
import io.github.vibhor1102.macrion.core.common.overlays.di.OverlayComponent
import io.github.vibhor1102.macrion.core.common.overlays.di.OverlayComponentBuilderEntryPoint
import io.github.vibhor1102.macrion.core.common.overlays.di.OverlaysEntryPoint
import io.github.vibhor1102.macrion.core.common.overlays.di.createHiltViewModelFactory
import io.github.vibhor1102.macrion.core.common.overlays.manager.OverlayManager
import io.github.vibhor1102.macrion.core.display.config.DisplayConfigManager
import io.github.vibhor1102.macrion.core.display.di.DisplayEntryPoint

import dagger.hilt.EntryPoints

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

import java.io.PrintWriter

/**
 * Base class for an overlay based ui providing lifecycle management.
 *
 * Initialization starts with the [create] method, which will call the correct implementation methods to creates and
 * show the overlay ui object.
 */
abstract class BaseOverlay internal constructor(
    protected val theme: Int? = null,
    private val recreateOnRotation: Boolean = false,
) : Overlay(), Dumpable, SavedStateRegistryOwner {

    /** The context for this overlay. */
    override lateinit var context: Context
    private lateinit var parentAppContext: Context

    /** The metrics of the device screen. */
    protected val displayConfigManager: DisplayConfigManager by lazy {
        EntryPoints.get(context.applicationContext, DisplayEntryPoint::class.java)
            .displayMetrics()
    }

    val overlayManager: OverlayManager by lazy {
        EntryPoints.get(context.applicationContext, OverlaysEntryPoint::class.java)
            .overlayManager()
    }

    val hiltComponent: OverlayComponent by lazy {
        EntryPoints.get(context.applicationContext, OverlayComponentBuilderEntryPoint::class.java)
            .overlayComponentBuilder()
            .overlay(this)
            .build()
    }

    /** The lifecycle of the ui component controlled by this class */
    internal var lifecycleRegistry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle
        get() = lifecycleRegistry

    private var savedStateController = SavedStateRegistryController.create(this)
    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateController.savedStateRegistry

    /** The store for the view models of the [BaseOverlay] implementations. */
    private val modelStore: ViewModelStore by lazy { ViewModelStore() }
    override val viewModelStore: ViewModelStore
        get() = modelStore
    override val defaultViewModelProviderFactory: ViewModelProvider.Factory by lazy {
        ViewModelProvider.AndroidViewModelFactory.getInstance((context.applicationContext as Application))
    }

    /** Job used for debouncing the user interactions. */
    private var debounceUserInteractionJob: Job? = null

    /**
     * Listener called when the overlay shown by the controller is dismissed.
     * Null unless the overlay is shown.
     */
    private var onDestroyListener: (() -> Unit)? = null

    private enum class RotationState { Current, WaitingForShow, Rebuilding }

    private var rotationState = RotationState.Current

    protected val isRebuildingForRotation: Boolean
        get() = rotationState == RotationState.Rebuilding

    protected open fun onRecreateAborted() = Unit

    override fun show() {
        resume()
    }

    override fun hide() {
        stop()
    }

    override fun back() {
        if (!overlayManager.navigateBackFrom(context, this)) {
            Log.w(TAG, "Overlay ${hashCode()} can't be removed from back stack, destroying manually...")
            destroy()
        }
    }

    private var creating = false
    protected var isFinishingCreation = false
        private set

    override fun finish() {
        if (creating) {
            isFinishingCreation = true
        } else {
            destroy()
        }
    }

    /**
     * Creates and show the ui object.
     * If the lifecycle doesn't allows it, does nothing.
     *
     * @param appContext the application context.
     * @param dismissListener object notified upon the shown ui dismissing.
     */
    override fun create(appContext: Context, dismissListener: ((Context, Overlay) -> Unit)?) =
        create(appContext, dismissListener, restoredState = null)

    private fun create(
        appContext: Context,
        dismissListener: ((Context, Overlay) -> Unit)?,
        restoredState: Bundle?,
    ) {
        if (lifecycleRegistry.currentState != State.INITIALIZED) return

        val operationStarted = SlowUiOperation.begin()
        try {
            Log.d(TAG, "create overlay ${hashCode()}")
            parentAppContext = appContext
            if (!this::context.isInitialized) context = appContext
            context = newOverlayContext(appContext, theme) { displayConfigManager.displayConfig.orientation }

            dismissListener?.let { listener -> onDestroyListener = { listener(appContext, this@BaseOverlay) } }
            savedStateController.performAttach()
            savedStateController.performRestore(restoredState)
            CrashDiagnostics.record(CrashDiagnostics.Event.OVERLAY_CREATED, javaClass.name, lifecycleRegistry.currentState.ordinal)
            creating = true
            try {
                onCreate()
            } finally {
                creating = false
            }
            lifecycleRegistry.currentState = State.CREATED
            if (isFinishingCreation) {
                isFinishingCreation = false
                destroy()
            }
        } finally {
            SlowUiOperation.end(operationStarted, javaClass.simpleName, "create")
        }
    }

    /**
     * Show the ui object.
     * If the lifecycle doesn't allows it, does nothing.
     */
    override fun start() {
        if (lifecycleRegistry.currentState != State.CREATED) return

        val operationStarted = SlowUiOperation.begin()
        try {
            // During the orientation change, this overlay was hidden (in CREATED state). As it was not displayed, the
            // recreation of the overlay was delayed to its next start request.
            if (rotationState == RotationState.WaitingForShow) {
                recreate()
                if (lifecycleRegistry.currentState != State.CREATED) return
            }

            Log.d(TAG, "show overlay ${hashCode()}")

            CrashDiagnostics.record(CrashDiagnostics.Event.OVERLAY_SHOWN, javaClass.name, lifecycleRegistry.currentState.ordinal)
            val startingLifecycle = lifecycleRegistry
            onStart()
            if (lifecycleRegistry === startingLifecycle && startingLifecycle.currentState == State.CREATED) {
                startingLifecycle.currentState = State.STARTED
            }
        } finally {
            SlowUiOperation.end(operationStarted, javaClass.simpleName, "start")
        }
    }

    override fun resume() {
        if (lifecycleRegistry.currentState == State.CREATED) start()
        if (lifecycleRegistry.currentState != State.STARTED) return

        Log.d(TAG, "resume overlay ${hashCode()}")
        val resumingLifecycle = lifecycleRegistry
        onResume()
        if (lifecycleRegistry === resumingLifecycle && resumingLifecycle.currentState == State.STARTED) {
            resumingLifecycle.currentState = State.RESUMED
        }
    }

    override fun pause() {
        if (lifecycleRegistry.currentState != State.RESUMED) return

        Log.d(TAG, "pause overlay ${hashCode()}")
        lifecycleRegistry.currentState = State.STARTED
        onPause()
    }

    /**
     * Hide the ui object.
     * If the lifecycle doesn't allows it, does nothing.
     */
    override fun stop() {
        val stoppingLifecycle = lifecycleRegistry
        if (!stoppingLifecycle.currentState.isAtLeast(State.STARTED)) return
        if (stoppingLifecycle.currentState.isAtLeast(State.RESUMED)) pause()
        if (lifecycleRegistry !== stoppingLifecycle || stoppingLifecycle.currentState != State.STARTED) return

        Log.d(TAG, "hide overlay ${hashCode()}")
        lifecycleRegistry.currentState = State.CREATED
        CrashDiagnostics.record(CrashDiagnostics.Event.OVERLAY_HIDDEN, javaClass.name, lifecycleRegistry.currentState.ordinal)
        onStop()
    }

    /**
     * Dismiss the ui object. If not hidden, hide it first.
     * If the lifecycle doesn't allows it, does nothing.
     */
    @CallSuper
    override fun destroy() {
        val destroyingLifecycle = lifecycleRegistry
        if (!destroyingLifecycle.currentState.isAtLeast(State.CREATED)) return
        if (destroyingLifecycle.currentState.isAtLeast(State.STARTED)) stop()
        if (lifecycleRegistry !== destroyingLifecycle || !destroyingLifecycle.currentState.isAtLeast(State.CREATED)) return

        Log.d(TAG, "destroy overlay ${hashCode()}")

        // Rotation cancels the lifecycle scope too. Never retain its debounce gate.
        debounceUserInteractionJob?.cancel()
        debounceUserInteractionJob = null
        lifecycleRegistry.currentState = State.DESTROYED
        CrashDiagnostics.record(CrashDiagnostics.Event.OVERLAY_DESTROYED, javaClass.name, lifecycleRegistry.currentState.ordinal)
        onDestroy()

        if (rotationState != RotationState.Rebuilding) {
            rotationState = RotationState.Current
            onDestroyListener?.invoke()
            onDestroyListener = null

            CoroutineScope(Dispatchers.Main).launch {
                delay(5000)
                modelStore.clear()
                cancel()
            }
        }
    }

    protected fun debounceUserInteraction(userInteraction: () -> Unit) {
        if (debounceUserInteractionJob == null && lifecycleRegistry.currentState == State.RESUMED) {
            // Assign before starting: navigation may synchronously destroy this overlay.
            val job = lifecycleScope.launch(start = CoroutineStart.LAZY) {
                userInteraction()
                delay(500)
            }
            debounceUserInteractionJob = job
            job.invokeOnCompletion {
                if (debounceUserInteractionJob === job) debounceUserInteractionJob = null
            }
            job.start()
        }
    }

    protected fun View.setDebouncedOnClickListener(listener: (view: View) -> Unit) {
        setOnClickListener { view -> debounceUserInteraction { listener(view) } }
    }

    /**
     * Destroy and create the overlay. once again.
     * The [onDestroyListener] will not be called during the process.
     */
    private fun recreate() {
        if (!lifecycleRegistry.currentState.isAtLeast(State.CREATED)) return

        Log.d(TAG, "recreating overlay ${hashCode()}")

        // Save before destroying the view and unregistering Compose's state providers.
        val restoredState = Bundle().also(savedStateController::performSave)
        rotationState = RotationState.Rebuilding
        try {
            destroy()
        } finally {
            rotationState = RotationState.Current
        }

        lifecycleRegistry = LifecycleRegistry(this)
        savedStateController = SavedStateRegistryController.create(this)
        val appContext = if (this::parentAppContext.isInitialized) parentAppContext else context
        try {
            create(appContext, dismissListener = null, restoredState = restoredState)
        } catch (error: Throwable) {
            onRecreateAborted()
            throw error
        }
        if (lifecycleRegistry.currentState < State.CREATED) {
            onRecreateAborted()
        }
    }

    /**
     * Update the overlay orientation.
     *
     * In order to avoid recreating the whole overlay tree on each screen rotation (which can be heavy if the user is
     * deep in it), the following behaviour is applied:
     * - If [recreateOnRotation] is true and the lifecycle at least [Lifecycle.State.STARTED]: the overlay is visible
     * and thus, must be recreated => Destroy and Create the overlay again.
     * - If [recreateOnRotation] is but the lifecycle is below [Lifecycle.State.STARTED]: the overlay is created but
     * hidden => Flag the overlay for recreation and delay it until next show call.
     *
     * In all cases, [onOrientationChanged] will be called to notify this [BaseOverlay] implementation for
     * rotation.
     */
    override fun changeOrientation() {
        val operationStarted = SlowUiOperation.begin()
        try {
            Log.d(TAG, "onOrientationChanged for overlay ${hashCode()}")

            if (this::parentAppContext.isInitialized) {
                context = newOverlayContext(parentAppContext, theme) { displayConfigManager.displayConfig.orientation }
            }

            CrashDiagnostics.record(CrashDiagnostics.Event.ROTATION_CHANGED, javaClass.name, lifecycleRegistry.currentState.ordinal)
            onOrientationChanged()

            if (!recreateOnRotation) return

            val preRotationLifecycleState = lifecycleRegistry.currentState
            if (preRotationLifecycleState.isAtLeast(State.STARTED)) {
                recreate()
                start()
                if (preRotationLifecycleState == State.RESUMED) resume()
            } else if (preRotationLifecycleState == State.CREATED) {
                rotationState = RotationState.WaitingForShow
                Log.d(TAG, "not visible, delay recreation of overlay ${hashCode()}")
            }
        } finally {
            SlowUiOperation.end(operationStarted, javaClass.simpleName, "rotate")
        }
    }

    override fun changeDisplaySize() = onDisplaySizeChanged()

    override fun handleKeyEvent(keyEvent: KeyEvent): Boolean =
        onKeyEvent(keyEvent)

    override fun dump(writer: PrintWriter, prefix: CharSequence) {
        val contentPrefix = prefix.addDumpTabulationLvl()

        writer.apply {
            append(prefix).println(this@BaseOverlay.toDumpString())
            append(contentPrefix)
                .append("lifecycle=${lifecycleRegistry.currentState}; ")
                .append("recreateOnRotation=$recreateOnRotation; ")
                .append("rotationState=$rotationState; ")
                .println()
        }
    }

    /** @return the dump representation of this OverlayController. */
    private fun toDumpString() = "${javaClass.simpleName}@${hashCode()}"
}

inline fun <reified VM : ViewModel, EP : Any> BaseOverlay.viewModels(
    entryPoint: Class<EP>,
    crossinline creator: EP.() -> VM,
): Lazy<VM> =
    ViewModelLazy(
        VM::class,
        { viewModelStore },
        { hiltComponent.createHiltViewModelFactory(entryPoint, creator) },
        { defaultViewModelCreationExtras },
    )

/** Tag for logs. */
private const val TAG = "BaseOverlay"
