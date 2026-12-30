/* SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef MACRION_OCR_SVTR_PACK_HPP
#define MACRION_OCR_SVTR_PACK_HPP

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <string>
#include <vector>

#include "recognition/paddle_ctc_input.hpp"

namespace smartautoclicker {

/**
 * OPT-IN APPROXIMATE: Multi-Crop Gutter-Isolated SVTR Packer (`SVTR-Pack`).
 *
 * Motivation (from inspecting rec.ncnn.param):
 *   rec.ncnn has FROZEN input geometry 320x48 with T=40 sequence timesteps (2x MultiHeadAttention
 *   + FFN + Softmax(40x187)). For a 2-6 character HUD number or label (naturalWidth 32..100px),
 *   70-90% of EVERY SVTR inference computes convolutions, attention, and softmax on zero-padded
 *   empty black space!
 *
 *   By packing multiple short height-48 crops horizontally into ONE 320x48 normalized-zero canvas
 *   separated by generous normalized-zero gutters (default >= 24px = >= 3 CTC timesteps), we turn
 *   wasted zero-padding FLOPs into real parallel recognition — cutting SVTR inference calls by
 *   3-6x even on 100% dynamic changing frames with zero weight modifications!
 *
 * Honesty / Safety:
 *   Because MultiHeadAttention couples all T=40 tokens globally, packing multiple crops is NOT
 *   mathematically identical to isolated single-crop inference. Therefore this path is STRICTLY
 *   OPT-IN and verifies every packed slot conservatively:
 *     1. Zero bleed in gutters (no non-blank token with conf >= gutterBleedThreshold inside a gutter).
 *     2. Every token assigned to slot i stays inside slot i's interior bounds.
 *     3. High minimum token confidence (>= minTokenConfidence, default 0.78f).
 *     4. Clear top1-top2 probability margin (>= minMargin, default 0.35f) per token.
 *     5. Optional high-contrast non-empty slot sanity check.
 *   ANY slot failing ANY check is marked needsIsolatedFallback = true and re-run isolated!
 */

struct SvtrPackCropRequest {
    int cropIndex = -1;
    int naturalWidth = 0; // height-48 aspect-preserving width
    bool highContrastLikelyText = false;
};

struct SvtrPackSlot {
    int cropIndex = -1;
    int startX = 0;
    int width = 0;
    int leftGutterStartX = 0;  // exclusive of previous slot
    int rightGutterEndX = 0;   // exclusive of next slot
};

struct SvtrPackBatch {
    std::vector<SvtrPackSlot> slots;
    int usedWidth = 0;
};

struct SvtrPackToken {
    std::string text;
    float confidence = 0.0f;
    float margin = 0.0f; // top1 - top2 probability
    float centerX = 0.0f;
};

struct SvtrPackSlotResult {
    int cropIndex = -1;
    bool accepted = false;
    bool needsIsolatedFallback = false;
    std::string text;
    float confidence = 0.0f;
};

struct SvtrPackConfig {
    int gutterPx = 24;                // >= 3 CTC timesteps (320 / 40 = 8px per timestep)
    int maxPackableCropWidth = 148;   // crops wider than this run isolated (or windowed)
    float gutterBleedThreshold = 0.25f;
    float minTokenConfidence = 0.78f;
    float minTokenMargin = 0.35f;
    float boundaryMarginPx = 2.0f;
};

/**
 * First-fit decreasing packer for short height-48 crops into fixed 320px SVTR canvases.
 * Only packs LTR crops whose naturalWidth <= cfg.maxPackableCropWidth.
 */
inline std::vector<SvtrPackBatch> ocrPlanSvtrBatches(
        const std::vector<SvtrPackCropRequest>& requests,
        const SvtrPackConfig& cfg = SvtrPackConfig{}
) {
    std::vector<SvtrPackBatch> batches;
    if (requests.empty()) return batches;

    // Sort by width descending (best packing ratio).
    std::vector<size_t> order(requests.size());
    for (size_t i = 0; i < requests.size(); ++i) order[i] = i;
    std::stable_sort(order.begin(), order.end(), [&](size_t a, size_t b) {
        return requests[a].naturalWidth > requests[b].naturalWidth;
    });

    for (size_t idx : order) {
        const auto& req = requests[idx];
        if (req.naturalWidth <= 0) continue;

        // Wide crops are not packable; give them a solo batch so caller routes to standard windowed path.
        if (req.naturalWidth > cfg.maxPackableCropWidth || req.naturalWidth >= PADDLE_CTC_INPUT_WIDTH) {
            SvtrPackBatch solo;
            solo.slots.push_back(SvtrPackSlot{req.cropIndex, 0, req.naturalWidth, 0, req.naturalWidth});
            solo.usedWidth = std::min(req.naturalWidth, PADDLE_CTC_INPUT_WIDTH);
            batches.push_back(std::move(solo));
            continue;
        }

        // First-fit into an existing batch.
        bool placed = false;
        for (auto& batch : batches) {
            if (batch.slots.size() == 1 && batch.slots.front().width > cfg.maxPackableCropWidth) {
                continue; // skip solo wide batch
            }
            const int neededX = batch.usedWidth + cfg.gutterPx;
            if (neededX + req.naturalWidth <= PADDLE_CTC_INPUT_WIDTH) {
                SvtrPackSlot& prev = batch.slots.back();
                prev.rightGutterEndX = neededX;
                batch.slots.push_back(SvtrPackSlot{
                    req.cropIndex,
                    neededX,
                    req.naturalWidth,
                    batch.usedWidth,
                    PADDLE_CTC_INPUT_WIDTH
                });
                batch.usedWidth = neededX + req.naturalWidth;
                placed = true;
                break;
            }
        }

        if (!placed) {
            SvtrPackBatch fresh;
            fresh.slots.push_back(SvtrPackSlot{
                req.cropIndex,
                0,
                req.naturalWidth,
                0,
                PADDLE_CTC_INPUT_WIDTH
            });
            fresh.usedWidth = req.naturalWidth;
            batches.push_back(std::move(fresh));
        }
    }

    return batches;
}

/**
 * Demultiplex CTC tokens decoded from a packed 320x48 SVTR pass back to individual slots.
 * Runs conservative uncertainty checks: gutter bleed, boundary clearance, confidence, and margin.
 */
inline std::vector<SvtrPackSlotResult> ocrDemuxSvtrPackedTokens(
        const SvtrPackBatch& batch,
        const std::vector<SvtrPackToken>& tokens,
        const SvtrPackConfig& cfg = SvtrPackConfig{},
        const std::vector<bool>& highContrastFlags = {}
) {
    const size_t n = batch.slots.size();
    std::vector<SvtrPackSlotResult> out(n);
    for (size_t i = 0; i < n; ++i) {
        out[i].cropIndex = batch.slots[i].cropIndex;
    }

    if (n == 0) return out;

    // Single-slot batch has zero cross-crop attention bleed -> accept directly.
    if (n == 1) {
        float sumConf = 0.0f;
        for (const auto& t : tokens) {
            out[0].text += t.text;
            sumConf += t.confidence;
        }
        out[0].confidence = tokens.empty() ? 0.0f : sumConf / static_cast<float>(tokens.size());
        out[0].accepted = true;
        out[0].needsIsolatedFallback = false;
        return out;
    }

    // Track per-slot tokens and mark adjacent slots if a gutter contains bleed.
    std::vector<std::vector<const SvtrPackToken*>> slotTokens(n);
    std::vector<bool> fallback(n, false);

    for (const auto& tok : tokens) {
        if (tok.text.empty()) continue;
        bool assigned = false;
        for (size_t i = 0; i < n; ++i) {
            const auto& s = batch.slots[i];
            const float lo = static_cast<float>(s.startX) - cfg.boundaryMarginPx;
            const float hi = static_cast<float>(s.startX + s.width) + cfg.boundaryMarginPx;
            if (tok.centerX >= lo && tok.centerX <= hi) {
                slotTokens[i].push_back(&tok);
                if (tok.confidence < cfg.minTokenConfidence || tok.margin < cfg.minTokenMargin) {
                    fallback[i] = true;
                }
                assigned = true;
                break;
            }
        }
        if (!assigned && tok.confidence >= cfg.gutterBleedThreshold) {
            // Token fell in leading/trailing padding or a gutter between two slots -> conservatively invalidate neighbor(s).
            if (tok.centerX < static_cast<float>(batch.slots.front().startX) - cfg.boundaryMarginPx) {
                fallback[0] = true;
            } else if (tok.centerX > static_cast<float>(batch.slots.back().startX + batch.slots.back().width) + cfg.boundaryMarginPx) {
                fallback[n - 1] = true;
            } else {
                for (size_t i = 0; i + 1 < n; ++i) {
                    const auto& s = batch.slots[i];
                    const float gLo = static_cast<float>(s.startX + s.width) + cfg.boundaryMarginPx;
                    const float gHi = static_cast<float>(batch.slots[i + 1].startX) - cfg.boundaryMarginPx;
                    if (tok.centerX > gLo && tok.centerX < gHi) {
                        fallback[i] = true;
                        fallback[i + 1] = true;
                    }
                }
            }
        }
    }

    for (size_t i = 0; i < n; ++i) {
        const bool expectNonEmpty = (i < highContrastFlags.size()) && highContrastFlags[i];
        if (slotTokens[i].empty() && expectNonEmpty) {
            fallback[i] = true;
        }
        if (fallback[i]) {
            out[i].accepted = false;
            out[i].needsIsolatedFallback = true;
            continue;
        }
        float sumConf = 0.0f;
        for (const auto* t : slotTokens[i]) {
            out[i].text += t->text;
            sumConf += t->confidence;
        }
        out[i].confidence = slotTokens[i].empty()
                ? 0.0f
                : sumConf / static_cast<float>(slotTokens[i].size());
        out[i].accepted = true;
        out[i].needsIsolatedFallback = false;
    }

    return out;
}

} // namespace smartautoclicker

#endif // MACRION_OCR_SVTR_PACK_HPP
