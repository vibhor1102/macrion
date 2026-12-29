package io.github.vibhor1102.macrion.core.common.overlays.dialog

import android.app.Dialog
import android.content.Context
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import androidx.activity.ComponentDialog
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.addCallback
import androidx.activity.setViewTreeOnBackPressedDispatcherOwner
import androidx.annotation.StyleRes
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import io.github.vibhor1102.macrion.core.common.overlays.manager.OverlayManager
import io.github.vibhor1102.macrion.core.common.overlays.manager.OverlayManager.Companion.tryShowAsOverlay

/**
 * Opt-in architectural toggles for the overlay dialog and navigation-bar host layer.
 *
 * Both flags default to `false` so existing single-window-per-dialog and
 * detach-on-tab-switch behavior remains untouched unless explicitly opted in.
 */
object OverlayHostOptimizations {
    /**
     * When `true`, contiguous [OverlayDialog] instances pushed onto [OverlayManager]
     * share one persistent `TYPE_ACCESSIBILITY_OVERLAY` [ComponentDialog] window and
     * root container instead of allocating one OS window per dialog.
     */
    @Volatile
    var sharedDialogWindowEnabled: Boolean = false

    /**
     * When `true`, [io.github.vibhor1102.macrion.core.common.overlays.dialog.implementation.navbar.NavBarDialog]
     * keeps previously created tab views attached inside its content container and toggles
     * `VISIBLE`/`GONE` on tab switch instead of removing views and disposing Compose
     * compositions on every switch. Compositions are still disposed when the dialog closes.
     */
    @Volatile
    var retainNavBarTabCompositionsEnabled: Boolean = false
}

/**
 * Shared persistent `TYPE_ACCESSIBILITY_OVERLAY` host window for a contiguous stack
 * segment of [OverlayDialog] instances.
 *
 * Each hosted dialog keeps its own content [View] and its own ViewTree Lifecycle,
 * SavedStateRegistry, and ViewModelStore owners. The host owns only the single OS
 * window, root [FrameLayout], dimming surface, IME token, and back-press dispatcher.
 */
internal class OverlayDialogHost(
    context: Context,
    @StyleRes val dialogTheme: Int,
    private val createDialog: (Context, Int) -> ComponentDialog = { ctx, theme -> ComponentDialog(ctx, theme) },
    private val showOverlay: (Dialog) -> Boolean = { it.tryShowAsOverlay() },
) {
    private val inputMethodManager: InputMethodManager? =
        context.getSystemService(InputMethodManager::class.java)

    private val rootContainer = FrameLayout(context)
    private val entries = mutableListOf<HostEntry>()
    private var transitionDepth = 0

    var isShown: Boolean = false
        private set

    var isDestroyed: Boolean = false
        private set

    val dialog: ComponentDialog = createDialog(context, dialogTheme).apply hostDialog@ {
        onBackPressedDispatcher.addCallback(this) {
            dispatchBackToTopVisible()
        }

        setContentView(rootContainer)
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
            decorView.setViewTreeOnBackPressedDispatcherOwner(this@hostDialog)

            setType(OverlayManager.OVERLAY_WINDOW_TYPE)
            setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            setBackgroundDrawableResource(android.R.color.transparent)
            setDimAmount(0.6f)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            @Suppress("DEPRECATION")
            setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
            )
            fitOverlayEditorInsets()
        }
    }

    val entryCount: Int
        get() = entries.size

    val visibleEntryCount: Int
        get() = entries.count { it.visible }

    /**
     * Suppresses intermediate [Dialog.hide] calls while transitioning directly between
     * two dialogs hosted in this same window (for example, push with `hideCurrent = true`).
     */
    inline fun <T> withTransition(block: () -> T): T {
        beginTransition()
        return try {
            block()
        } finally {
            endTransition()
        }
    }

    fun beginTransition() {
        transitionDepth++
    }

    fun endTransition() {
        if (transitionDepth > 0) transitionDepth--
        if (transitionDepth == 0 && !isDestroyed && isShown && visibleEntryCount == 0) {
            hideHostWindow()
        }
    }

    /**
     * Attaches (or replaces, during rotation rebuild) [owner]'s view inside the shared host.
     * Newly attached entries start `GONE` until [showEntry] makes them visible.
     *
     * Each entry supplies its own [entryBackDispatcher] so Compose `BackHandler`s in a
     * lower dialog (`hideCurrent = false`) can never intercept Back presses meant for
     * the actual visible top dialog.
     */
    fun attachEntry(
        owner: OverlayDialog,
        contentView: View,
        entryBackDispatcher: OnBackPressedDispatcher? = null,
    ) {
        check(!isDestroyed) { "Cannot attach overlay to a destroyed OverlayDialogHost" }

        val existingIndex = entries.indexOfFirst { it.owner === owner }
        if (existingIndex >= 0) {
            val existing = entries[existingIndex]
            existing.rebuilding = false
            existing.backDispatcher = entryBackDispatcher
            if (existing.contentView !== contentView) {
                rootContainer.removeView(existing.contentView)
                contentView.visibility = if (existing.visible) View.VISIBLE else View.GONE
                val insertIndex = computeInsertIndex(existingIndex)
                rootContainer.addView(contentView, insertIndex, entryLayoutParams())
                existing.contentView = contentView
            }
        } else {
            contentView.visibility = View.GONE
            rootContainer.addView(contentView, entryLayoutParams())
            entries.add(
                HostEntry(
                    owner = owner,
                    contentView = contentView,
                    visible = false,
                    backDispatcher = entryBackDispatcher,
                ),
            )
        }

        syncTopDecorOwners()
    }

    /** Returns the child index in [rootContainer] that preserves [entries] z-order. */
    private fun computeInsertIndex(entryIndex: Int): Int {
        for (i in entryIndex + 1 until entries.size) {
            val siblingView = entries[i].contentView
            if (siblingView.parent === rootContainer) {
                val childIdx = rootContainer.indexOfChild(siblingView)
                if (childIdx >= 0) return childIdx
            }
        }
        return rootContainer.childCount
    }

    /** Exposes the root child list for z-order verification in tests. */
    internal fun rootChildAtForTesting(index: Int): View = rootContainer.getChildAt(index)

    internal val rootChildCountForTesting: Int
        get() = rootContainer.childCount

    /** Aborts a pending rebuild slot so it cannot leave a zombie `rebuilding = true` flag. */
    fun abortEntryRebuild(owner: OverlayDialog) {
        val entryIndex = entries.indexOfFirst { it.owner === owner }
        if (entryIndex < 0) return
        val entry = entries[entryIndex]
        if (!entry.rebuilding) return
        entry.rebuilding = false
        if (entry.contentView.parent === rootContainer) {
            rootContainer.removeView(entry.contentView)
        }
        entries.removeAt(entryIndex)
        syncTopDecorOwners()
        if (entries.isEmpty()) {
            dismissHost()
        } else if (transitionDepth == 0 && isShown && visibleEntryCount == 0 && !entries.any { it.rebuilding }) {
            hideHostWindow()
        }
    }

    /** Dismisses this host if no entry was ever attached (for example, early `finish()` in `onCreateView()`). */
    fun dismissIfEmpty() {
        if (!isDestroyed && entries.isEmpty()) {
            dismissHost()
        }
    }

    fun showEntry(owner: OverlayDialog): Boolean {
        if (isDestroyed) return false
        val entry = entries.firstOrNull { it.owner === owner } ?: return false
        entry.rebuilding = false
        entry.visible = true
        entry.contentView.visibility = View.VISIBLE
        syncTopDecorOwners()

        if (!isShown) {
            if (!showOverlay(dialog)) {
                entry.visible = false
                entry.contentView.visibility = View.GONE
                syncTopDecorOwners()
                return false
            }
            isShown = true
        }
        return true
    }

    fun hideEntry(owner: OverlayDialog, forRebuild: Boolean = false) {
        val entry = entries.firstOrNull { it.owner === owner } ?: return
        if (!entry.visible && !isShown) return

        entry.visible = false
        if (forRebuild) entry.rebuilding = true
        entry.contentView.visibility = View.GONE
        hideSoftInput()
        syncTopDecorOwners()

        if (transitionDepth == 0 && isShown && visibleEntryCount == 0 && !entries.any { it.rebuilding }) {
            hideHostWindow()
        }
    }

    fun detachEntry(owner: OverlayDialog, forRebuild: Boolean) {
        val entryIndex = entries.indexOfFirst { it.owner === owner }
        if (entryIndex < 0) return
        val entry = entries[entryIndex]

        if (forRebuild) {
            entry.rebuilding = true
            entry.visible = false
            rootContainer.removeView(entry.contentView)
            syncTopDecorOwners()
            return
        }

        entries.removeAt(entryIndex)
        entry.visible = false
        rootContainer.removeView(entry.contentView)
        hideSoftInput()
        syncTopDecorOwners()

        if (entries.isEmpty()) {
            dismissHost()
        } else if (transitionDepth == 0 && isShown && visibleEntryCount == 0 && !entries.any { it.rebuilding }) {
            hideHostWindow()
        }
    }

    fun hideSoftInput() {
        val token = dialog.window?.decorView?.windowToken ?: return
        inputMethodManager?.hideSoftInputFromWindow(token, 0)
    }

    private fun hideHostWindow() {
        if (!isShown) return
        hideSoftInput()
        dialog.hide()
        isShown = false
    }

    private fun dismissHost() {
        if (isDestroyed) return
        isDestroyed = true
        isShown = false
        dialog.dismiss()
    }

    private fun dispatchBackToTopVisible() {
        val top = topVisibleEntry() ?: return
        val dispatcher = top.backDispatcher
        if (dispatcher != null) {
            dispatcher.onBackPressed()
        } else {
            top.owner.back()
        }
    }

    private fun topVisibleEntry(): HostEntry? =
        entries.lastOrNull { it.visible && !it.rebuilding && it.contentView.visibility == View.VISIBLE }

    private fun topActiveEntry(): HostEntry? =
        topVisibleEntry() ?: entries.lastOrNull()

    private fun syncTopDecorOwners() {
        val topOwner = topActiveEntry()?.owner
        dialog.window?.decorView?.apply {
            setViewTreeLifecycleOwner(topOwner)
            setViewTreeSavedStateRegistryOwner(topOwner)
            setViewTreeViewModelStoreOwner(topOwner)
        }
    }

    private fun entryLayoutParams(): FrameLayout.LayoutParams =
        FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )

    private class HostEntry(
        val owner: OverlayDialog,
        var contentView: View,
        var visible: Boolean,
        var rebuilding: Boolean = false,
        var backDispatcher: OnBackPressedDispatcher? = null,
    )
}
