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
package io.github.vibhor1102.macrion.core.common.overlays.dialog

import io.github.vibhor1102.macrion.core.base.crash.CrashDiagnostics
import android.app.Dialog
import android.os.Build
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout

import androidx.activity.ComponentDialog
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.activity.addCallback
import androidx.activity.setViewTreeOnBackPressedDispatcherOwner
import androidx.annotation.CallSuper
import androidx.annotation.StyleRes
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner

import io.github.vibhor1102.macrion.core.base.addDumpTabulationLvl
import io.github.vibhor1102.macrion.core.common.overlays.base.BaseOverlay
import io.github.vibhor1102.macrion.core.common.overlays.manager.OverlayManager
import io.github.vibhor1102.macrion.core.common.overlays.manager.OverlayManager.Companion.tryShowAsOverlay

import java.io.PrintWriter

/**
 * Controller for a dialog opened from a service as an overlay.
 *
 * This class ensure that all dialogs opened from a service will have the same behaviour. It provides basic lifecycle
 * alike methods to ease the view initialization/cleaning.
 */
abstract class OverlayDialog(@StyleRes theme: Int? = null) : BaseOverlay(theme, recreateOnRotation = true) {

    /** The Android InputMethodManger, for ensuring the keyboard dismiss on dialog dismiss. */
    private lateinit var inputMethodManager: InputMethodManager

    /** Tells if the dialog is visible. */
    private var isShown = false

    /** Effective Android theme resource used for this dialog's window/host segment. */
    internal val effectiveDialogTheme: Int
        get() = theme ?: io.github.vibhor1102.macrion.core.ui.R.style.AppTheme

    /**
     * Whether this dialog can be hosted inside a shared [OverlayDialogHost] window when
     * [OverlayHostOptimizations.sharedDialogWindowEnabled] is enabled.
     *
     * Subclasses that mutate `dialog` or `dialog.window` directly inside [onDialogCreated]
     * should override this to return `false` so they receive an isolated OS window.
     */
    protected open val supportsSharedDialogHost: Boolean = true

    internal val canUseSharedDialogHost: Boolean
        get() = supportsSharedDialogHost

    /** Shared persistent window host when opted in via [OverlayHostOptimizations.sharedDialogWindowEnabled]. */
    internal var hostedDialogHost: OverlayDialogHost? = null

    /**
     * The dialog currently displayed by this controller.
     * Null until [onDialogCreated] is called, or if it has been dismissed.
     */
    protected var dialog: Dialog? = null
        private set

    /**
     * Creates the dialog shown by this controller.
     * Note that the cancelable value and the dismiss listener will be overridden with internal values once, so any
     * values for them defined here will not be kept.
     *
     * @return the builder for the dialog to be created.
     */
    protected abstract fun onCreateView(): ViewGroup

    /**
     * Setup the dialog view.
     * Called once the dialog is created and first show, it allows the implementation to initialize the content views.
     *
     * @param dialog the newly created dialog.
     */
    open fun onDialogCreated(dialog: Dialog) = Unit

    final override fun onCreate() {
        inputMethodManager = context.getSystemService(InputMethodManager::class.java)

        val dialogTheme = effectiveDialogTheme
        val view = onCreateView()
        val component = javaClass.name
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                CrashDiagnostics.record(CrashDiagnostics.Event.VIEW_ATTACHED, component, attached = true)
            }
            override fun onViewDetachedFromWindow(v: View) {
                CrashDiagnostics.record(CrashDiagnostics.Event.VIEW_DETACHED, component, attached = false)
            }
        })

        val cornerRadius = 28 * context.resources.displayMetrics.density
        view.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(v: View, outline: android.graphics.Outline) {
                if (v.width > 0 && v.height > 0) {
                    outline.setRoundRect(0, 0, v.width, v.height + cornerRadius.toInt(), cornerRadius)
                }
            }
        }
        view.clipToOutline = true
        view.addOnLayoutChangeListener { v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                v.invalidateOutline()
            }
        }

        // WindowManager overlay roots don't inherit Activity view-tree owners. Install this
        // overlay's owners before attaching the view so Compose can create its recomposer safely.
        view.setViewTreeLifecycleOwner(this)
        view.setViewTreeSavedStateRegistryOwner(this)
        view.setViewTreeViewModelStoreOwner(this)

        val wrapper = FrameLayout(context).apply {
            addView(
                view,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM,
                ),
            )
        }

        val activeHost = hostedDialogHost?.takeIf { !it.isDestroyed }
        if (activeHost != null) {
            // Give each hosted dialog its own OnBackPressedDispatcherOwner so Compose
            // BackHandlers inside lower dialogs (hideCurrent = false) cannot intercept
            // Back presses intended for the visible top dialog.
            val entryBackDispatcher = OnBackPressedDispatcher { this@OverlayDialog.back() }
            val entryBackOwner = object : OnBackPressedDispatcherOwner {
                override val lifecycle = this@OverlayDialog.lifecycle
                override val onBackPressedDispatcher = entryBackDispatcher
            }
            view.setViewTreeOnBackPressedDispatcherOwner(entryBackOwner)
            wrapper.setViewTreeOnBackPressedDispatcherOwner(entryBackOwner)

            // Attach into the shared persistent host window (no new ComponentDialog or OS window).
            activeHost.attachEntry(this, wrapper, entryBackDispatcher)
            dialog = activeHost.dialog
        } else {
            hostedDialogHost = null
            dialog = ComponentDialog(context, dialogTheme).apply compDialog@ {
                view.setViewTreeOnBackPressedDispatcherOwner(this)
                onBackPressedDispatcher.addCallback(this@OverlayDialog) {
                    this@OverlayDialog.back()
                }

                // Fit the full-height host around the IME before measuring the editor. This keeps
                // compact sheets above the keyboard and gives scrolling editors the actual viewport.
                setContentView(wrapper)
                setCancelable(false)
                setOnKeyListener { _, keyCode, event ->
                    if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                        onBackPressedDispatcher.onBackPressed()
                        true
                    } else {
                        false
                    }
                }
                create()

                window?.apply {
                    decorView.setViewTreeLifecycleOwner(this@OverlayDialog)
                    decorView.setViewTreeSavedStateRegistryOwner(this@OverlayDialog)
                    decorView.setViewTreeViewModelStoreOwner(this@OverlayDialog)
                    decorView.setViewTreeOnBackPressedDispatcherOwner(this@compDialog)

                    setType(OverlayManager.OVERLAY_WINDOW_TYPE)
                    setLayout(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    setBackgroundDrawableResource(android.R.color.transparent)
                    setDimAmount(0.6f)
                    addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                    // Older Android versions use the legacy resize path.
                    @Suppress("DEPRECATION")
                    setSoftInputMode(
                        WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or
                            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
                    )
                    fitOverlayEditorInsets()
                }
            }
        }

        onDialogCreated(dialog!!)
    }

    @CallSuper
    override fun onStart() {
        if (isShown) return

        val host = hostedDialogHost
        val shown = if (host != null && !host.isDestroyed) {
            host.showEntry(this)
        } else {
            dialog?.tryShowAsOverlay() == true
        }
        if (!shown) {
            finish()
            return
        }
        isShown = true
    }

    @CallSuper
    override fun onPause() {
        super.onPause()
        hideSoftInput()
    }

    @CallSuper
    override fun onStop() {
        if (!isShown) return

        hideSoftInput()
        val host = hostedDialogHost
        if (host != null && !host.isDestroyed) {
            host.hideEntry(this, forRebuild = isRebuildingForRotation)
        } else {
            dialog?.hide()
        }
        isShown = false
    }

    override fun onRecreateAborted() {
        hostedDialogHost?.abortEntryRebuild(this)
        hostedDialogHost = null
    }

    @CallSuper
    override fun onDestroy() {
        val host = hostedDialogHost
        if (host != null && !host.isDestroyed) {
            val rebuilding = isRebuildingForRotation
            host.detachEntry(this, forRebuild = rebuilding)
            if (!rebuilding) hostedDialogHost = null
        } else {
            dialog?.dismiss()
            hostedDialogHost = null
        }
        dialog = null
    }

    /** Hide automatically the software keyboard when the provided view lose the focus. */
    fun hideSoftInputOnFocusLoss(view: View) {
        view.setOnFocusChangeListener { v, hasFocus ->
            if (view.id == v.id && !hasFocus) {
                hideSoftInput()
            }
        }
    }

    /** Hide the software keyboard. */
    private fun hideSoftInput() {
        val host = hostedDialogHost
        if (host != null && !host.isDestroyed) {
            host.hideSoftInput()
        } else {
            dialog?.let {
                inputMethodManager.hideSoftInputFromWindow(it.window!!.decorView.windowToken, 0)
            }
        }
    }

    override fun dump(writer: PrintWriter, prefix: CharSequence) {
        super.dump(writer, prefix)
        val contentPrefix = prefix.addDumpTabulationLvl()

        writer.append(contentPrefix)
            .append("isDialogShown=$isShown; ")
            .append("isHosted=${hostedDialogHost != null}; ")
            .println()
    }
}

internal fun Window.fitOverlayEditorInsets() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return

    // Edge-to-edge disables automatic inset fitting, even with ADJUST_RESIZE.
    attributes = attributes.apply {
        setFitInsetsTypes(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
        setFitInsetsSides(WindowInsets.Side.all())
    }
}
