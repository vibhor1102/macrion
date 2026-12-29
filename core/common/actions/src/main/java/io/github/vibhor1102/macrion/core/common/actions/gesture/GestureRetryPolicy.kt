/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.actions.gesture

/**
 * Controls automatic retry behavior when Android rejects or cancels a dispatched gesture.
 */
enum class GestureRetryPolicy(
    val retryOnRejected: Boolean,
    val retryOnCancelled: Boolean,
) {
    /**
     * Baseline policy for single-gesture dispatches: retry once after explicit rejection or cancellation.
     */
    DEFAULT(retryOnRejected = true, retryOnCancelled = true),

    /**
     * Safe policy for multi-stroke bursts: retry once only when Android explicitly rejects submission
     * (0 strokes accepted). Never automatically retry after cancellation, because Android's
     * GestureResultCallback does not identify which earlier strokes already landed.
     */
    NO_RETRY_AFTER_ACCEPT(retryOnRejected = true, retryOnCancelled = false),
}
