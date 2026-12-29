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
package io.github.vibhor1102.macrion.core.common.overlays.dialog.implementation.navbar

import io.github.vibhor1102.macrion.core.base.crash.CrashDiagnostics
import android.app.Application
import android.content.Context
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.platform.AbstractComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.annotation.DrawableRes

import androidx.lifecycle.HasDefaultViewModelProviderFactory
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelLazy
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import io.github.vibhor1102.macrion.core.common.overlays.di.OverlayComponent
import io.github.vibhor1102.macrion.core.common.overlays.di.OverlayComponentBuilderEntryPoint

import io.github.vibhor1102.macrion.core.ui.bindings.dialogs.DialogNavigationButton
import io.github.vibhor1102.macrion.core.common.overlays.dialog.OverlayHostOptimizations
import io.github.vibhor1102.macrion.core.common.overlays.di.createHiltViewModelFactory
import io.github.vibhor1102.macrion.core.ui.R
import dagger.hilt.EntryPoints
import androidx.compose.runtime.Composable

abstract class NavBarDialogContent(
    appContext: Context,
) : LifecycleOwner, ViewModelStoreOwner, HasDefaultViewModelProviderFactory {

    /** The lifecycle of the ui component controlled by this class */
    private val lifecycleRegistry: LifecycleRegistry by lazy { LifecycleRegistry(this) }
    override val lifecycle: Lifecycle = lifecycleRegistry

    /** The store for the view models of the [NavBarDialogContent] implementations. */
    private val modelStore: ViewModelStore by lazy { ViewModelStore() }
    override val viewModelStore: ViewModelStore
        get() = modelStore

    override val defaultViewModelProviderFactory: ViewModelProvider.Factory by lazy {
        ViewModelProvider.AndroidViewModelFactory.getInstance((appContext as Application))
    }

    val hiltComponent: OverlayComponent by lazy {
        EntryPoints.get(context.applicationContext, OverlayComponentBuilderEntryPoint::class.java)
            .overlayComponentBuilder()
            .overlay(dialogController)
            .build()
    }

    /** The container for the dialog content. */
    private lateinit var rootContainer: ViewGroup
    /** The root view of the content. Provided by the implementation via [onCreateView]. */
    private lateinit var root: ViewGroup
    /** Whether tab views remain attached (HIDDEN via View.GONE) across tab switches until dialog destroy. */
    private var retainCompositionOnStop: Boolean = false

    /** The owner of the dialog. */
    lateinit var dialogController: NavBarDialog
    /** The identifier of this content in the navigation bar. */
    protected var navBarId: Int = -1
        private set
    /** The Android context. */
    protected val context: Context
        get() = rootContainer.context

    /** Active in-tree modal dialog displayed on top of the entire dialog scaffold. */
    var activeModal: (@Composable () -> Unit)?
        get() = dialogController.activeModal
        set(value) {
            if (!retainCompositionOnStop ||
                value == null ||
                lifecycleRegistry.currentState.isAtLeast(Lifecycle.State.STARTED)
            ) {
                dialogController.activeModal = value
            }
        }

    /**
     * Creates the content.
     * The views will be inflated, but not attached nor shown yet.
     *
     * @param controller the owner of the dialog.
     * @param container the container view for this content.
     * @param identifier the identifier of this content in the parent navigation bar.
     */
    fun create(controller: NavBarDialog, container: ViewGroup, identifier: Int) {
        if (lifecycleRegistry.currentState != Lifecycle.State.INITIALIZED) return

        navBarId = identifier
        dialogController = controller
        rootContainer = container
        retainCompositionOnStop = OverlayHostOptimizations.retainNavBarTabCompositionsEnabled
        root = onCreateView(container).apply { disposeTabCompositionsOnDetach() }

        lifecycleRegistry.currentState = Lifecycle.State.CREATED
        onViewCreated()
    }

    /**
     * Attach this content to the container.
     * The content is the current one, but the dialog is hidden.
     */
    fun start() {
        if (lifecycleRegistry.currentState != Lifecycle.State.CREATED) return

        if (root.parent == null) {
            rootContainer.addView(root)
        }
        root.visibility = View.VISIBLE
        CrashDiagnostics.record(CrashDiagnostics.Event.TAB_SHOWN, javaClass.name,
            lifecycleRegistry.currentState.ordinal, root.isAttachedToWindow)

        if (floatingActionButtonsAreAvailable()) {
            dialogController.floatingActionButtons.configure(
                primaryIcon = primaryFloatingActionButtonIcon(),
                secondaryIcon = secondaryFloatingActionButtonIcon(),
                onPrimary = ::onPrimaryFloatingActionButtonClicked,
                onSecondary = ::onSecondaryFloatingActionButtonClicked,
            )
        }

        lifecycleRegistry.currentState = Lifecycle.State.STARTED
        onStart()
    }

    /** The content is visible. */
    fun resume() {
        if (lifecycleRegistry.currentState != Lifecycle.State.STARTED) return
        lifecycleRegistry.currentState = Lifecycle.State.RESUMED
    }

    /** The dialog has been hidden. */
    fun pause() {
        if (lifecycleRegistry.currentState != Lifecycle.State.RESUMED) return
        lifecycleRegistry.currentState = Lifecycle.State.STARTED
    }

    /**
     * Detach this content from the container.
     * The content is no longer the selected one.
     */
    fun stop() {
        if (lifecycleRegistry.currentState != Lifecycle.State.STARTED) return

        onStop()
        if (retainCompositionOnStop) {
            root.visibility = View.GONE
        } else {
            rootContainer.removeView(root)
        }
        CrashDiagnostics.record(CrashDiagnostics.Event.TAB_HIDDEN, javaClass.name,
            lifecycleRegistry.currentState.ordinal, root.isAttachedToWindow)

        lifecycleRegistry.currentState = Lifecycle.State.CREATED
    }

    /**
     * Destroy this content.
     * The dialog has been destroyed. Once this method is called, this content can no longer be used.
     */
    fun destroy() {
        if (!lifecycleRegistry.currentState.isAtLeast(Lifecycle.State.CREATED)) return

        pause()
        stop()
        if (::root.isInitialized && root.parent === rootContainer) {
            rootContainer.removeView(root)
        }

        lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
        viewModelStore.clear()
    }

    protected fun debounceUserInteraction(userInteraction: () -> Unit) {
        if (lifecycleRegistry.currentState == Lifecycle.State.RESUMED) {
            dialogController.debounceInteraction(userInteraction)
        }
    }

    protected abstract fun onCreateView(container: ViewGroup): ViewGroup

    protected abstract fun onViewCreated()

    protected open fun onStart() = Unit

    protected open fun onStop() = Unit

    open fun onDialogButtonClicked(buttonType: DialogNavigationButton) = Unit

    protected open fun onPrimaryFloatingActionButtonClicked() = Unit

    protected open fun onSecondaryFloatingActionButtonClicked() = Unit

    open fun floatingActionButtonsAreAvailable(): Boolean = false

    @DrawableRes
    protected open fun primaryFloatingActionButtonIcon(): Int = R.drawable.ic_add

    @DrawableRes
    protected open fun secondaryFloatingActionButtonIcon(): Int = R.drawable.ic_copy
}

inline fun <reified VM : ViewModel, EP : Any> NavBarDialogContent.viewModels(
    entryPoint: Class<EP>,
    crossinline creator: EP.() -> VM,
): Lazy<VM> =
    ViewModelLazy(
        VM::class,
        { viewModelStore },
        { hiltComponent.createHiltViewModelFactory(entryPoint, creator) },
        { defaultViewModelCreationExtras },
    )

inline fun <reified VM : ViewModel, EP : Any> NavBarDialogContent.dialogViewModels(
    entryPoint: Class<EP>,
    crossinline creator: EP.() -> VM,
): Lazy<VM> =
    ViewModelLazy(
        VM::class,
        { dialogController.viewModelStore },
        { dialogController.hiltComponent.createHiltViewModelFactory(entryPoint, creator) },
        { defaultViewModelCreationExtras },
    )

/** Tab compositions must not outlive attachment to their dialog window. */
internal fun View.disposeTabCompositionsOnDetach() {
    if (this is AbstractComposeView) {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
    } else if (this is ViewGroup) {
        for (index in 0 until childCount) getChildAt(index).disposeTabCompositionsOnDetach()
    }
}
