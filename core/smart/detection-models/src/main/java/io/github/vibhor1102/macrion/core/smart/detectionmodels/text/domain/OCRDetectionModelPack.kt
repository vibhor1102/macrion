/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.smart.detectionmodels.text.domain

/**
 * Selects which DBNet text-detection weight pack to resolve.
 *
 * [BASELINE_FP16] is always the default and preserves exact upstream FP16-storage outputs.
 * [APPROXIMATE_INT8_DBNET] is an explicit opt-in post-training INT8 pack (ACIQ calibrated,
 * ~46% smaller weights / ~45% smaller combined bin+param on disk) intended for ARM64 dot-product
 * devices; callers automatically fall back to [BASELINE_FP16] if the optional pack is missing or
 * cannot be extracted.
 */
enum class OCRDetectionModelPack {
    BASELINE_FP16,
    APPROXIMATE_INT8_DBNET,
}
