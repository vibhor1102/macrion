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
package io.github.vibhor1102.macrion.core.common.overlays.manager

import android.app.Dialog
import android.content.Context
import android.graphics.Point
import android.util.Log
import android.view.KeyEvent
import android.view.WindowManager
import androidx.lifecycle.Lifecycle

import io.github.vibhor1102.macrion.core.base.Dumpable
import io.github.vibhor1102.macrion.core.base.crash.CrashDiagnostics
import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.Main
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import io.github.vibhor1102.macrion.core.base.addDumpTabulationLvl
import io.github.vibhor1102.macrion.core.common.overlays.base.BaseOverlay
import io.github.vibhor1102.macrion.core.display.config.DisplayConfigManager
import io.github.vibhor1102.macrion.core.common.overlays.base.Overlay
import io.github.vibhor1102.macrion.core.common.overlays.dialog.OverlayDialog
import io.github.vibhor1102.macrion.core.common.overlays.dialog.OverlayDialogHost
import io.github.vibhor1102.macrion.core.common.overlays.dialog.OverlayHostOptimizations
import io.github.vibhor1102.macrion.core.common.overlays.manager.navigation.OverlayNavigationRequest
import io.github.vibhor1102.macrion.core.common.overlays.manager.navigation.OverlayNavigationRequestStack
import io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.common.OverlayMenuPositionDataSource
import io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.common.requiresOverlayOrientationUpdate
import io.github.vibhor1102.macrion.core.display.config.DisplayConfig
import io.github.vibhor1102.macrion.core.common.overlays.other.FullscreenOverlay

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.map

import java.io.PrintWriter
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manages the overlays navigation and backstack.
 * Can be seen as the equivalent of the Android FragmentManager, but for [Overlay].
 */
@Singleton
class OverlayManager @Inject internal constructor(
    private val displayConfigManager: DisplayConfigManager,
    private val menuPositionDataSource: OverlayMenuPositionDataSource,
    private val keyguardStateDataSource: KeyguardStateDataSource,
    private val settingsRepository: SettingsRepository,
    @Dispatcher(Main) mainDispatcher: CoroutineDispatcher,
): Dumpable {

    companion object {
        /** The type of window used for the overlays. */
        const val OVERLAY_WINDOW_TYPE: Int = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY

        fun Dialog.tryShowAsOverlay(): Boolean {
            window?.setType(OVERLAY_WINDOW_TYPE)
            return try {
                show()
                true
            } catch (error: WindowManager.BadTokenException) {
                // The service can lose its token before receiving the unbind callback.
                CrashDiagnostics.recordFailure(error)
                Log.w(TAG, "Android rejected the overlay dialog window", error)
                false
            }
        }
    }


    private var lastDisplay: DisplayConfig? = null

    /** The listener for rotation and display resize. */
    private val displayGeometryListener: (Context) -> Unit = { onDisplayGeometryChanged() }

    /** Contains all overlays, from root to top visible overlay. */
    private val overlayBackStack: LifoStack<Overlay> = LifoStack()
    /** The stack containing the navigation requests. */
    private val overlayNavigationRequestStack = OverlayNavigationRequestStack()
    /**
     * Keep track of all overlay lifecycle state in the back stack when required.
     * Useful when you need to save the state of the ui, change it and then restore its previous state.
     */
    private val lifecyclesRegistry = LifecycleStatesRegistry()

    private sealed interface NavigationStatus {
        data class Settled(val top: Overlay?) : NavigationStatus
        data class Executing(val request: OverlayNavigationRequest) : NavigationStatus
        data object Resuming : NavigationStatus
    }

    private val navigationStatus = MutableStateFlow<NavigationStatus>(NavigationStatus.Settled(null))
    private val currentRequest: OverlayNavigationRequest?
        get() = (navigationStatus.value as? NavigationStatus.Executing)?.request
    /** The overlay at the top of the stack (the top visible one). Null if the stack is empty. */
    private var topOverlay: Overlay? = null
    private var closeAllRequested = false
    /** Whether the stack is hidden by [hideAll]. */
    private val _isStackHidden: MutableStateFlow<Boolean> = MutableStateFlow(false)
    val isStackHidden: StateFlow<Boolean> = _isStackHidden
    @Volatile private var hideRequested = false
    private var isHiddenByKeyguard = false
    private var stackWindowsHidden = false
    private var applyingStackVisibility = false
    private var topOverlaySavedState: Lifecycle.State? = null
    private val mainScope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private var dialogHostFactory: (Context, Int) -> OverlayDialogHost = { context, theme ->
        OverlayDialogHost(context, theme)
    }

    internal fun setDialogHostFactoryForTesting(factory: (Context, Int) -> OverlayDialogHost) {
        dialogHostFactory = factory
    }

    /** The stack top after navigation completes, or null once the stack is empty. */
    val backStackTopFlow: Flow<Overlay?> = navigationStatus
        .filterIsInstance<NavigationStatus.Settled>()
        .map { it.top }
        .distinctUntilChanged()

    @OptIn(ExperimentalCoroutinesApi::class)
    private val keyguardObservation = overlayBackStack.topFlow
        .combine(settingsRepository.showOverlaysOnLockScreenFlow) { top, show -> top != null && !show }
        .distinctUntilChanged()
        .flatMapLatest { observe -> if (observe) keyguardStateDataSource.isKeyguardVisibleFlow else flowOf(false) }
        .onEach(::onKeyguardStateChanged)
        .launchIn(mainScope)

    /** Returns the last published stack top, including for readers outside the main thread. */
    fun getBackStackTop(): Overlay? =
        overlayBackStack.topFlow.value

    /** Whether [overlay] still owns the top of the stack and no request is executing. */
    fun isCurrentOverlay(overlay: Overlay): Boolean =
        !closeAllRequested && currentRequest == null && overlayBackStack.topFlow.value === overlay

    /** Wait for an overlay to return to the top, for example after a background save completes. */
    suspend fun awaitCurrentOverlay(overlay: Overlay) {
        combine(overlay.lifecycle.currentStateFlow, backStackTopFlow) { state, top ->
            state == Lifecycle.State.RESUMED && top === overlay && isCurrentOverlay(overlay)
        }.first { it }
    }

    /** Whether no overlay from a previous scenario session remains. */
    fun isEmpty(): Boolean = topOverlay == null && overlayBackStack.isEmpty()

    /** Start a new root only when navigation can report whether its setup succeeded. */
    fun navigateToRoot(context: Context, overlay: BaseOverlay): Boolean {
        if (closeAllRequested || !isEmpty() || currentRequest != null) return false
        navigateTo(context, overlay)
        return overlayBackStack.top === overlay
    }

    /** Display the provided overlay and pause the current one, if any. */
    fun navigateTo(context: Context, newOverlay: Overlay, hideCurrent: Boolean = false) {
        if (closeAllRequested) return
        // Do not attach a visible window before the broadcast collector gets its first value.
        onKeyguardStateChanged(!settingsRepository.showOverlaysOnLockScreen() && keyguardStateDataSource.isKeyguardVisible())
        Log.d(
            TAG, "Pushing NavigateTo request: HideCurrent=$hideCurrent, Overlay=${newOverlay.hashCode()}" +
                    ", currently navigating: $currentRequest")

        overlayNavigationRequestStack.push(OverlayNavigationRequest.NavigateTo(newOverlay, hideCurrent))
        if (currentRequest == null) executeNextNavigationRequest(context)
    }

    /** Destroys the currently shown overlay. */
    fun navigateUp(context: Context): Boolean {
        if (closeAllRequested || overlayBackStack.isEmpty()) return false
        Log.d(TAG, "Pushing NavigateUp request, currently navigating: $currentRequest")

        overlayNavigationRequestStack.push(OverlayNavigationRequest.NavigateUp)
        if (currentRequest == null) executeNextNavigationRequest(context)
        return true
    }

    /** Close this overlay if it still owns the top when its Back request runs. */
    internal fun navigateBackFrom(context: Context, overlay: Overlay): Boolean {
        if (!overlayBackStack.contains(overlay)) return false
        if (closeAllRequested) return true
        overlayNavigationRequestStack.push(OverlayNavigationRequest.BackFrom(overlay))
        if (currentRequest == null) executeNextNavigationRequest(context)
        return true
    }

    /** Destroys all overlays on the back stack. */
    fun closeAll(context: Context) {
        if (closeAllRequested || (isEmpty() && currentRequest !is OverlayNavigationRequest.NavigateTo)) return

        Log.d(TAG, "Close all overlays (${overlayBackStack.size}, currently navigating: $currentRequest")

        closeAllRequested = true
        activityHideRequest = null
        overlayNavigationRequestStack.clear()
        lifecyclesRegistry.clearStates()
        removeTopOverlay()
        if (currentRequest == null) executeNextNavigationRequest(context)

        // Once everything is closed, reset the stack hidden state
        hideRequested = false
        if (!applyingStackVisibility) {
            stackWindowsHidden = isHiddenByKeyguard
            _isStackHidden.value = false
        }
    }

    /** Propagate the provided touch event to the focused overlay, if any. */
    fun propagateKeyEvent(event: KeyEvent): Boolean {
        Log.d(TAG, "Propagating key event $event")

        return topOverlay?.handleKeyEvent(event)
            ?: overlayBackStack.top?.handleKeyEvent(event)
            ?: false
    }

    /**
     * Hide all overlays on the backstack.
     * Their lifecycles will be saved, and can be restored using [restoreVisibility].
     */
    fun hideAll() {
        activityHideRequest = null
        hideOverlays()
    }

    private fun hideOverlays() {
        if (isOverlayStackHidden()) return

        Log.d(TAG, "Hide all overlays from the stack")

        hideRequested = true
        applyStackVisibility()
    }

    /**
     * Restore the states of all overlays on the backstack.
     * The states must have been saved using [hideAll].
     */
    fun restoreVisibility() {
        activityHideRequest = null
        if (!isOverlayStackHidden()) return

        hideRequested = false
        applyStackVisibility()
    }

    private var activityHideRequest: String? = null

    /** Hide for a temporary activity and return the identity of the hide it owns. */
    fun hideAllForActivity(): String? {
        if (isEmpty() || isOverlayStackHidden()) return null
        val requestId = UUID.randomUUID().toString()
        activityHideRequest = requestId
        hideOverlays()
        return requestId
    }

    fun restoreVisibilityForActivity(requestId: String) {
        if (activityHideRequest == requestId) restoreVisibility()
    }

    private fun hideStack() {
        val overlays = overlayBackStack.toList()
        lifecyclesRegistry.saveStates(overlays)
        topOverlaySavedState = topOverlay?.lifecycle?.currentState
        topOverlay?.hide()
        overlays.asReversed().forEach { overlay ->
            if (overlayBackStack.contains(overlay)) overlay.hide()
        }
    }

    private fun showStack() {
        val overlayStates = lifecyclesRegistry.restoreStates()
        val savedTop = topOverlay
        val savedTopState = topOverlaySavedState
        topOverlaySavedState = null

        Log.d(TAG, "Restore overlays visibility")

        // Restore from bottom to top
        overlayBackStack.toList().forEach { overlay ->
            if (!overlayBackStack.contains(overlay)) return@forEach
            overlayStates[overlay]?.let { state ->
                Log.d(TAG, "Restoring ${overlay.hashCode()} state to $state")

                when (state) {
                    Lifecycle.State.STARTED -> overlay.start()
                    Lifecycle.State.RESUMED -> overlay.resume()
                    else -> Unit
                }

            } ?: Log.w(TAG, "State for overlay ${overlay.hashCode()} not found, can't restore state")
        }

        if (topOverlay !== savedTop) return
        when (savedTopState) {
            Lifecycle.State.RESUMED -> savedTop?.resume()
            Lifecycle.State.STARTED -> savedTop?.start()
            else -> Unit
        }
    }

    private fun shouldHideStack(): Boolean = isOverlayStackHidden() || isHiddenByKeyguard

    private fun isHiddenForAnyReason(): Boolean = stackWindowsHidden || shouldHideStack()

    private fun onKeyguardStateChanged(hidden: Boolean) {
        if (hidden == isHiddenByKeyguard) return
        isHiddenByKeyguard = hidden
        applyStackVisibility()
    }

    /** Lifecycle callbacks can navigate or request a new visibility while a hide or restore is running. */
    private fun applyStackVisibility() {
        if (applyingStackVisibility) return
        applyingStackVisibility = true
        try {
            while (stackWindowsHidden != shouldHideStack()) {
                stackWindowsHidden = shouldHideStack()
                if (stackWindowsHidden) hideStack() else showStack()
            }
        } finally {
            applyingStackVisibility = false
        }
        _isStackHidden.value = hideRequested
    }

    /** @return true if the overlay stack has been hidden via [hideAll], false if not. */
    fun isOverlayStackHidden(): Boolean = hideRequested

    fun isOverlayStackVisible(): Boolean =
        getBackStackTop()?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) ?: false

    /**
     * @return true when a visible child overlay is open above a scenario's main menu.
     *
     * The root overlay is the scenario menu. Any further overlay is an editor, dialog, or other
     * foreground interaction that should not be interrupted by an external scenario replacement.
     */
    fun hasVisibleOverlayAboveRoot(): Boolean =
        !isHiddenForAnyReason() && overlayBackStack.size > 1

    /** @return true when a child overlay is open above a scenario's main menu, even if the stack is hidden. */
    fun hasOverlayAboveRoot(): Boolean = overlayBackStack.size > 1

    /**
     * Set an overlay as being shown above all overlays in the backstack.
     * It will not be added to the backstack, and can be seen as "an overlay for overlays".
     */
    fun setTopOverlay(overlay: FullscreenOverlay) {
        if (closeAllRequested || topOverlay != null) return
        val stackTop = overlayBackStack.top ?: return

        Log.d(TAG, "Create top overlay ${overlay.hashCode()} using context of ${stackTop.hashCode()}")

        topOverlay = overlay
        overlay.apply {
            create(
                appContext = stackTop.context,
                dismissListener = { _, _ ->
                    if (topOverlay === overlay) {
                        topOverlay = null
                        topOverlaySavedState = null
                    }
                },
            )

            if (topOverlay !== overlay) {
                destroy()
                return
            }
            if (isHiddenForAnyReason()) topOverlaySavedState = Lifecycle.State.RESUMED else resume()
        }
    }

    /** Remove and destroys the top overlay defined with [setTopOverlay]. */
    fun removeTopOverlay() {
        Log.d(TAG, "Remove top overlay")

        topOverlay?.destroy()
        topOverlay = null
        topOverlaySavedState = null
    }

    fun lockMenuPosition(position: Point) {
        Log.d(TAG, "Locking menu position to $position")
        menuPositionDataSource.lockPosition(position)
    }

    fun unlockMenuPosition() {
        Log.d(TAG, "Unlocking menu position")
        menuPositionDataSource.unlockPosition()
    }

    private fun executeNextNavigationRequest(context: Context) {
        // A lifecycle callback can request a close while a new overlay is still being installed.
        // Check the live stack after each dismissal so that outstanding navigation cannot leave a window behind.
        val request = if (closeAllRequested && overlayBackStack.isNotEmpty()) {
            OverlayNavigationRequest.NavigateUp
        } else {
            closeAllRequested = false
            overlayNavigationRequestStack.top?.let { overlayNavigationRequestStack.pop() }
        }
        navigationStatus.value =
            if (request == null) NavigationStatus.Resuming else NavigationStatus.Executing(request)
        Log.d(TAG, "Executing next navigation request $request")

        when (request) {
            is OverlayNavigationRequest.NavigateTo -> executeNavigateTo(context, request)
            OverlayNavigationRequest.NavigateUp -> executeNavigateUp(context)
            is OverlayNavigationRequest.BackFrom -> {
                if (overlayBackStack.top === request.overlay) executeNavigateUp(context)
                else executeNextNavigationRequest(context)
            }
            null -> onNavigationCompleted()
        }
    }

    private fun executeNavigateTo(context: Context, request: OverlayNavigationRequest.NavigateTo) {
        // Get the current top overlay
        val currentOverlay: Overlay? =
            if (overlayBackStack.isEmpty()) {
                // The first overlay establishes the orientation before listening for changes.
                lastDisplay = displayConfigManager.displayConfig
                displayConfigManager.addDisplayGeometryListener(displayGeometryListener)
                null
            } else {
                overlayBackStack.peek()
            }

        // Create the new one and add it to the stack
        val sharedHost = resolveSharedDialogHost(context, currentOverlay, request.overlay)
        if (sharedHost != null && request.overlay is OverlayDialog) {
            request.overlay.hostedDialogHost = sharedHost
        }

        var addedToStack = false
        val executeTransition: () -> Unit = transition@{
            try {
                request.overlay.create(
                    appContext = context,
                    dismissListener = { dismissContext, overlay ->
                        if (addedToStack) onOverlayDismissed(dismissContext, overlay)
                    },
                )
            } finally {
                if (sharedHost != null && sharedHost.entryCount == 0 && !sharedHost.isDestroyed) {
                    sharedHost.dismissIfEmpty()
                }
            }
            if (request.overlay is BaseOverlay && request.overlay.lifecycle.currentState == Lifecycle.State.DESTROYED) {
                finishNavigateTo(context)
                return@transition
            }

            // Update current lifecycle
            currentOverlay?.apply {
                if (isHiddenForAnyReason()) {
                    lifecyclesRegistry.saveNewOverlayState(this, if (request.hideCurrent) Lifecycle.State.CREATED else Lifecycle.State.STARTED)
                } else {
                    pause()
                    if (request.hideCurrent) stop()
                }
            }

            if (!closeAllRequested) {
                if (isHiddenForAnyReason()) {
                    Log.d(TAG, "Stack is hidden, stay in created state")
                    lifecyclesRegistry.saveNewOverlayState(request.overlay, Lifecycle.State.RESUMED)
                } else {
                    request.overlay.start()
                    if (request.overlay is BaseOverlay && request.overlay.lifecycle.currentState == Lifecycle.State.DESTROYED) {
                        finishNavigateTo(context)
                        return@transition
                    }
                }
            }

            addedToStack = true
            overlayBackStack.push(request.overlay)
            finishNavigateTo(context)
        }

        if (sharedHost != null && currentOverlay is OverlayDialog && currentOverlay.hostedDialogHost === sharedHost) {
            sharedHost.withTransition(executeTransition)
        } else {
            executeTransition()
        }
    }

    private fun resolveSharedDialogHost(
        context: Context,
        currentOverlay: Overlay?,
        newOverlay: Overlay,
    ): OverlayDialogHost? {
        if (!OverlayHostOptimizations.sharedDialogWindowEnabled || newOverlay !is OverlayDialog) return null
        if (!newOverlay.canUseSharedDialogHost) return null

        val targetTheme = newOverlay.effectiveDialogTheme
        val existingHost = (currentOverlay as? OverlayDialog)?.hostedDialogHost?.takeIf {
            !it.isDestroyed && it.dialogTheme == targetTheme
        }
        if (existingHost != null) return existingHost

        return dialogHostFactory(context, targetTheme)
    }

    private fun finishNavigateTo(context: Context) {
        unregisterDisplayListenerIfEmpty()
        executeNextNavigationRequest(context)
    }

    private fun executeNavigateUp(context: Context) {
        if (overlayBackStack.isEmpty()) {
            executeNextNavigationRequest(context)
            return
        }

        overlayBackStack.peek().apply {
            pause()
            stop()
            destroy()
        }
    }

    private fun onOverlayDismissed(context: Context, overlay: Overlay) {
        Log.d(TAG, "Overlay dismissed ${overlay.hashCode()}")

        val wasTop = overlayBackStack.top === overlay
        // A background overlay can fail to reattach during rotation or visibility restoration.
        if (!overlayBackStack.remove(overlay)) return
        lifecyclesRegistry.removeState(overlay)
        if (!wasTop) return

        // The incoming overlay can dismiss the previous top while its lifecycle is changing.
        // Let NavigateTo settle the new top before advancing queued operations.
        if (currentRequest is OverlayNavigationRequest.NavigateTo) return
        unregisterDisplayListenerIfEmpty()
        executeNextNavigationRequest(context)
    }

    private fun unregisterDisplayListenerIfEmpty() {
        if (overlayBackStack.isNotEmpty()) return
        displayConfigManager.removeDisplayGeometryListener(displayGeometryListener)
        lastDisplay = null
    }

    private fun onNavigationCompleted() {
        // If there is no more navigation requests, resume the top overlay
        if (overlayBackStack.isNotEmpty()) {
            // If the overlay stack was requested hidden, do nothing
            if (!isHiddenForAnyReason()) {
                Log.d(TAG, "No more pending request, resume stack top overlay")
                overlayBackStack.peek().resume()
            } else {
                lifecyclesRegistry.saveNewOverlayState(overlayBackStack.peek(), Lifecycle.State.RESUMED)
                Log.d(TAG, "No more pending request, but stack is hidden, delaying resume...")
            }
        }

        // Resume can start a new request, including a dismissal that completes later.
        if (navigationStatus.value == NavigationStatus.Resuming) {
            navigationStatus.value = NavigationStatus.Settled(overlayBackStack.top)
        }
    }

    private fun onDisplayGeometryChanged() {
        val display = displayConfigManager.displayConfig
        val orientationChanged = display.requiresOverlayOrientationUpdate(lastDisplay)
        lastDisplay = display
        val update: (Overlay) -> Unit = if (orientationChanged) Overlay::changeOrientation else Overlay::changeDisplaySize
        overlayBackStack.toList().forEach { overlay ->
            if (overlayBackStack.contains(overlay)) update(overlay)
        }
        topOverlay?.let(update)
    }

    override fun dump(writer: PrintWriter, prefix: CharSequence) {
        val contentPrefix = prefix.addDumpTabulationLvl()
        val itemPrefix = contentPrefix.addDumpTabulationLvl()

        writer.apply {
            append(prefix).println("* OverlayManager:")

            overlayNavigationRequestStack.dump(this, contentPrefix)

            append(contentPrefix).println("- BackStack:")
            overlayBackStack.forEach { overlay -> (overlay as BaseOverlay).dump(this, itemPrefix) }
        }
    }
}

/** Tag for logs. */
private const val TAG = "OverlayManager"
