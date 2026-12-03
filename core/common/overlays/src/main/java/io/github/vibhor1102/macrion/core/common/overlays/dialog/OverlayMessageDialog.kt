/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.overlays.dialog

import android.app.Dialog
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.vibhor1102.macrion.core.common.overlays.manager.OverlayManager.Companion.tryShowAsOverlay
import io.github.vibhor1102.macrion.core.ui.compose.createMacrionMessageDialog

/**
 * A message window owned by an overlay composition. Compose's AlertDialog creates an
 * application window, which cannot use an accessibility service's overlay token.
 */
@Composable
fun OverlayMessageDialog(
    title: String,
    message: String,
    @StringRes confirmLabel: Int = android.R.string.ok,
    @StringRes cancelLabel: Int? = null,
    onConfirm: () -> Unit,
    onDismissRequest: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val confirm by rememberUpdatedState(onConfirm)
    val dismiss by rememberUpdatedState(onDismissRequest)

    DisposableEffect(context, lifecycle, title, message, confirmLabel, cancelLabel) {
        val dialog = context.createMacrionMessageDialog(
            title = title,
            message = message,
            confirmLabel = confirmLabel,
            cancelLabel = cancelLabel,
            onConfirm = { confirm() },
            onCancel = { dismiss() },
        )
        val detach = dialog.bindToOverlay(lifecycle, onShowFailed = { dismiss() })
        onDispose(detach)
    }
}

/** Hides an imperative message with its overlay and dismisses it when the overlay is destroyed. */
fun Dialog.showAsOwnedOverlay(
    lifecycle: Lifecycle,
    onShowFailed: (() -> Unit)? = null,
    onDismissed: (() -> Unit)? = null,
) {
    if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return

    bindToOverlay(lifecycle, onShowFailed, onDismissed)
}

private fun Dialog.bindToOverlay(
    lifecycle: Lifecycle,
    onShowFailed: (() -> Unit)? = null,
    onDismissed: (() -> Unit)? = null,
): () -> Unit {
    var closed = false
    fun detach(observer: DefaultLifecycleObserver) {
        if (closed) return
        closed = true
        lifecycle.removeObserver(observer)
        dismiss()
    }

    val observer = object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) {
            if (!tryShowAsOverlay()) {
                detach(this)
                onShowFailed?.invoke()
            }
        }

        override fun onStop(owner: LifecycleOwner) = hide()

        override fun onDestroy(owner: LifecycleOwner) = detach(this)
    }
    setOnDismissListener {
        val dismissedWhileOpen = !closed && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        closed = true
        lifecycle.removeObserver(observer)
        if (dismissedWhileOpen) onDismissed?.invoke()
    }
    lifecycle.addObserver(observer)
    return { detach(observer) }
}
