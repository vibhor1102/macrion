/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.overlays.menu

import android.graphics.Point
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.compose.ui.platform.AbstractComposeView
import androidx.core.view.isVisible
import io.github.vibhor1102.macrion.core.base.extensions.safeAddView
import io.github.vibhor1102.macrion.core.base.extensions.safeRemoveView
import io.github.vibhor1102.macrion.core.base.extensions.safeUpdateViewLayout

internal class OverlayMenuWindows(
    private val windowManager: WindowManager,
    private val toolbar: ComposeOverlayMenuHost,
    private val toolbarBackground: View,
    private val toolbarParams: WindowManager.LayoutParams,
    preview: View?,
    previewParams: WindowManager.LayoutParams,
) {
    var preview: View? = preview
        private set
    private var previewParams = previewParams.withToolbarGravity()
    private var shown = false

    var previewRequestedVisible = true
        set(visible) {
            field = visible
            updatePreviewVisibility()
        }

    init {
        toolbarParams.withToolbarGravity()
    }

    fun attachInitially(animatePreview: Boolean): Boolean {
        updatePreviewVisibility()
        if (!attachPreview()) return false
        if (animatePreview) toolbarBackground.visibility = View.INVISIBLE
        if (!windowManager.safeAddView(toolbar, toolbarParams)) return false
        if (animatePreview) toolbarBackground.visibility = View.GONE
        return true
    }

    fun replacePreview(view: View?, params: WindowManager.LayoutParams): Boolean {
        val previousPreview = preview
        preview = view
        previewParams = params.withToolbarGravity()
        updatePreviewVisibility()

        previousPreview?.let { windowManager.safeRemoveView(it) }
        if (previousPreview !== view) (previousPreview as? AbstractComposeView)?.disposeComposition()
        // WindowManager layers follow attachment order. Attach the toolbar above the new preview.
        windowManager.safeRemoveView(toolbar)
        return attachPreview() && windowManager.safeAddView(toolbar, toolbarParams)
    }

    fun updateToolbarLayout() {
        windowManager.safeUpdateViewLayout(toolbar, toolbarParams)
    }

    fun resizePreview(size: Point) {
        val view = preview ?: return
        previewParams.width = size.x
        previewParams.height = size.y
        windowManager.safeUpdateViewLayout(view, previewParams)
    }

    fun show() {
        shown = true
        toolbar.visibility = View.VISIBLE
        toolbarBackground.visibility = View.VISIBLE
        updatePreviewVisibility()
    }

    fun hide() {
        shown = false
        toolbar.visibility = View.GONE
        toolbarBackground.visibility = View.GONE
        updatePreviewVisibility()
    }

    fun detach() {
        windowManager.safeRemoveView(toolbar, immediate = !toolbar.isAttachedToWindow)
        preview?.let { windowManager.safeRemoveView(it, immediate = !it.isAttachedToWindow) }
        preview = null
        shown = false
    }

    private fun attachPreview(): Boolean =
        preview?.let { windowManager.safeAddView(it, previewParams) } ?: true

    private fun updatePreviewVisibility() {
        preview?.isVisible = shown && previewRequestedVisible
    }

    private fun WindowManager.LayoutParams.withToolbarGravity() = apply { gravity = Gravity.TOP or Gravity.START }
}
