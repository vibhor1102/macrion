/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import android.graphics.Bitmap
import android.graphics.Rect
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.core.common.overlays.menu.OverlayMenu
import io.github.vibhor1102.macrion.core.common.overlays.menu.OverlayMenuButton
import io.github.vibhor1102.macrion.core.common.overlays.menu.createOverlayMenuLayout
import io.github.vibhor1102.macrion.core.common.overlays.menu.findOverlayView
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.selector.SelectorController
import io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.selector.SelectorOverlay
import io.github.vibhor1102.macrion.core.common.overlays.R as OverlaysR
import io.github.vibhor1102.macrion.core.ui.R as UiR

/** The existing physical-pixel crop selector, independent of Smart's edition repository. */
internal class AdvancedOverlayImageCaptureMenu(
    private val onRequestScreenshot: () -> Unit,
    private val onSave: (Rect, Bitmap) -> Unit,
    private val onCancelled: () -> Unit,
    private val onClose: () -> Unit,
    private val colorCapture: Boolean = false,
    private val returnToParent: Boolean = false,
) : OverlayMenu(theme = UiR.style.AppTheme) {
    private enum class Stage { SELECT, CAPTURE, ADJUST, SAVE }

    private val confirmId = View.generateViewId()
    private val retryId = View.generateViewId()
    private val cancelId = View.generateViewId()
    private val closeId = View.generateViewId()
    private lateinit var menuView: ViewGroup
    private var selectionValid = false
    private val selector = SelectorController(hasCapture = true) { valid ->
        selectionValid = valid
        updateControls()
    }
    private var frame: Bitmap? = null
    private var stage = Stage.SELECT
    private var completed = false
    private var disposed = false

    override fun animateOverlayView(): Boolean = false

    override fun onCreateMenu(layoutInflater: LayoutInflater): ViewGroup = createOverlayMenuLayout(
        context = context,
        buttons = listOfNotNull(
            OverlayMenuButton(confirmId, UiR.drawable.ic_capture, R.string.advanced_capture_proof_take),
            OverlayMenuButton(retryId, UiR.drawable.ic_capture, R.string.advanced_capture_proof_retry),
            OverlayMenuButton(cancelId, UiR.drawable.ic_cancel, R.string.advanced_capture_proof_cancel),
            if (!returnToParent) OverlayMenuButton(closeId, UiR.drawable.ic_cancel, R.string.overlay_macro_proof_close) else null,
            OverlayMenuButton(OverlaysR.id.btn_move, UiR.drawable.ic_move, R.string.overlay_macro_proof_move),
        ),
    ).also { menuView = it }

    override fun onCreateOverlayView(): View = ComposeView(context).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        setContent { MacrionTheme { SelectorOverlay(selector) } }
    }

    override fun onStart() {
        super.onStart()
        setOverlayViewVisibility(stage == Stage.ADJUST || stage == Stage.SAVE)
        updateControls()
    }

    override fun shouldDebounceMenuItemClick(viewId: Int): Boolean = viewId != closeId

    override fun onMenuItemClicked(viewId: Int) {
        when (viewId) {
            confirmId -> when (stage) {
                Stage.SELECT -> requestScreenshot()
                Stage.ADJUST -> saveSelection()
                else -> Unit
            }
            retryId -> if (stage == Stage.ADJUST) requestScreenshot()
            cancelId -> if (stage != Stage.SAVE) back()
            closeId -> onClose()
        }
    }

    private fun requestScreenshot() {
        stage = Stage.CAPTURE
        updateControls()
        onRequestScreenshot()
    }

    /** Called only after the host drains the pending frame while these windows are visible. */
    fun hideForCapture(): Boolean {
        if (disposed || stage != Stage.CAPTURE) return false
        // Hiding dirties the display even if the underlying app is static. A fresh-only
        // acquisition can then observe this redraw without accepting an old cached frame.
        setMenuVisibility(View.GONE)
        setOverlayViewVisibility(false)
        releaseFrame()
        return true
    }

    /** Ownership of this detached bitmap transfers to the menu only on success. */
    fun showCapture(bitmap: Bitmap): Boolean {
        if (disposed || stage != Stage.CAPTURE) return false
        frame = bitmap
        selector.showCapture(bitmap)
        stage = Stage.ADJUST
        setMenuVisibility(View.VISIBLE)
        setOverlayViewVisibility(true)
        updateControls()
        return true
    }

    fun showError(message: String) {
        if (disposed) return
        stage = if (frame == null) Stage.SELECT else Stage.ADJUST
        setMenuVisibility(View.VISIBLE)
        setOverlayViewVisibility(frame != null)
        updateControls()
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }

    private fun saveSelection() {
        var selected: Bitmap? = null
        var owned: Bitmap? = null
        try {
            val (area, bitmap) = selector.getCaptureSelection()
            selected = bitmap
            // createBitmap may return the source for a full-frame crop. The submitted
            // image must survive destruction of the selector during Close.
            owned = checkNotNull(bitmap.copy(Bitmap.Config.ARGB_8888, false))
            stage = Stage.SAVE
            updateControls()
            onSave(area, owned)
            owned = null
        } catch (error: Exception) {
            showError("Unable to select this ${if (colorCapture) "color area" else "image"}: ${error.message}")
        } finally {
            owned?.recycle()
            selected?.takeIf { it !== frame }?.recycle()
        }
    }

    fun complete(onCompleted: () -> Unit) {
        if (disposed) return
        completed = true
        if (returnToParent) { overlayManager.navigateUp(context); onCompleted() }
        else overlayManager.navigateUpToRoot(context, onCompleted)
    }

    private fun updateControls() {
        if (!this::menuView.isInitialized || disposed) return
        val confirm = menuView.findOverlayView<io.github.vibhor1102.macrion.core.common.overlays.menu.OverlayMenuButtonView>(confirmId)
        confirm.setImageResource(if (stage == Stage.SELECT) UiR.drawable.ic_capture else UiR.drawable.ic_confirm)
        confirm.contentDescription = context.getString(
            if (stage == Stage.SELECT) R.string.advanced_capture_proof_take
            else if (colorCapture) R.string.advanced_color_capture_proof_save else R.string.advanced_capture_proof_save,
        )
        setMenuItemViewEnabled(confirm, stage == Stage.SELECT || (stage == Stage.ADJUST && selectionValid))
        setMenuItemVisibility(menuView.findOverlayView(retryId), stage == Stage.ADJUST)
        setMenuItemViewEnabled(menuView.findOverlayView(cancelId), stage != Stage.SAVE)
        if (!returnToParent) setMenuItemViewEnabled(menuView.findOverlayView(closeId), true)
    }

    override fun back() {
        if (stage == Stage.SAVE) return
        if (returnToParent) overlayManager.navigateUp(context) else overlayManager.navigateUpToRoot(context)
    }

    private fun releaseFrame() {
        selector.setShown(false)
        frame?.recycle()
        frame = null
    }

    override fun onDestroy() {
        disposed = true
        selector.setShown(false)
        val ownedFrame = frame
        frame = null
        super.onDestroy()
        // The lifecycle has disposed the Compose selector before its bitmap is recycled.
        ownedFrame?.recycle()
        if (!completed) onCancelled()
    }
}
