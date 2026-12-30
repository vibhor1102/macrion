/* SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef MACRION_OCR_INCREMENTAL_BACKBONE_HPP
#define MACRION_OCR_INCREMENTAL_BACKBONE_HPP

#include <algorithm>
#include <array>
#include <cstdint>
#include <cstring>
#include <list>
#include <net.h>
#include <string>
#include <vector>

#include "paddle_ctc_input.hpp"

namespace smartautoclicker {

/**
 * Exact 5-stage Incremental Split-Backbone Cascade for PP-OCRv3 SVTR_LCNet.
 *
 * Profiling rec.ncnn shows ~69% of total runtime is spent in the purely
 * 1D-local convolutional backbone (in0 -> blob "48", before the first global
 * pooling / SE block and before SVTR self-attention):
 *   - Stage 0: in0 -> "16" (H=12, W=160, C=64,  strideW=2, radius=4 cols)
 *   - Stage 1: "16" -> "24" (H=6,  W=160, C=128, strideW=1, radius=2 cols)
 *   - Stage 2: "24" -> "32" (H=6,  W=160, C=256, strideW=1, radius=4 cols)
 *   - Stage 3: "32" -> "40" (H=6,  W=160, C=256, strideW=1, radius=4 cols)
 *   - Stage 4: "40" -> "48" (H=3,  W=160, C=256, strideW=1, radius=4 cols)
 *   - Tail:    "48" -> "out0" (unchanged full W=320 SE + SVTR + CTC head)
 *
 * Because the output tensor at blob "48" keeps the exact full W=320 geometry
 * (160x3x256), SE, SVTR attention, and CTC probabilities match the unmodified
 * W=320 recognizer up to floating-point rounding (no param patching, no extra
 * model weights, no accuracy or confidence regression).
 *
 * Two exact savings are unified by the same invariant:
 *   1. Cold zero-pad tail skipping: on a fresh crop with sliceWidth < 320,
 *      columns outside the active crop + halo are copied from precomputed
 *      all-zero-input activations instead of running convolutions on zeros.
 *   2. Warm dirty-column reuse: on changing text frames sharing a prefix or
 *      suffix (scores, timers, HP bars, prices), only the dirty horizontal
 *      span plus exact receptive-field halo is recomputed per stage.
 *
 * Automatically falls back to standard full in0 -> out0 inference if the
 * model graph does not expose the expected PP-OCRv3 blobs or shapes.
 */
class OcrIncrementalBackbone {
public:
    static constexpr size_t kNumStages = 5;
    static constexpr int kDefaultMaxEntries = 4;

    struct StageSpec {
        const char* inBlob;
        const char* outBlob;
        int radius;       // Horizontal receptive-field radius in output cols
        int inPadRadius;  // Input halo radius (+1 on stride2 for conv_5 pad boundary)
        bool stride2;
        int expectedW;
        int expectedH;
        int expectedC;
    };

    static constexpr std::array<StageSpec, kNumStages> kStages = {{
        {"in0", "16", 4, 5, true,  160, 12, 64},
        {"16",  "24", 2, 2, false, 160, 6,  128},
        {"24",  "32", 4, 4, false, 160, 6,  256},
        {"32",  "40", 4, 4, false, 160, 6,  256},
        {"40",  "48", 4, 4, false, 160, 3,  256},
    }};

    struct CacheKey {
        std::string modelId;
        int roiX = 0;
        int roiY = 0;
        int boxX = 0;
        int boxY = 0;
        int boxW = 0;
        int boxH = 0;
        int windowStartX = 0;
        bool isRtl = false;

        bool operator==(const CacheKey& o) const {
            return roiX == o.roiX && roiY == o.roiY &&
                   boxX == o.boxX && boxY == o.boxY && boxW == o.boxW && boxH == o.boxH &&
                   windowStartX == o.windowStartX && isRtl == o.isRtl && modelId == o.modelId;
        }
    };

    struct Stats {
        uint64_t totalCalls = 0;
        uint64_t exactFullSkips = 0;
        uint64_t partialUpdates = 0;
        uint64_t coldZeroTailSkips = 0;
        uint64_t fullFallbacks = 0;
        uint64_t stageFullRuns = 0;
        uint64_t stageSlicedRuns = 0;
    };

    void clear() {
        zeroByModel.clear();
        lru.clear();
        unsupportedModels.clear();
        stats = {};
    }

    void setMaxEntries(size_t maxEntries) {
        maxCacheEntries = std::max<size_t>(1, maxEntries);
        while (lru.size() > maxCacheEntries) {
            lru.pop_back();
        }
    }

    const Stats& getStats() const { return stats; }

    /**
     * Run recognition on a normalized 320x48x3 input tensor using exact
     * incremental split-backbone caching when supported.
     *
     * @param createExtractor Factory returning a fresh ncnn::Extractor for the model.
     * @param key Slot key identifying the model + crop box + window.
     * @param fullInput Normalized 320x48x3 float input tensor (padding already zeroed).
     * @param sliceWidth Width of the real (non-padding) image slice in pixels [1..320].
     * @param isRtl True if the slice is right-aligned inside [0..320).
     * @param output Receives the exact CTC probability tensor (out0).
     * @return true if the split-backbone path succeeded; false if the caller
     *         should run standard full in0 -> out0 inference as fallback.
     */
    template<typename ExtractorFactory>
    bool run(
            ExtractorFactory&& createExtractor,
            const CacheKey& key,
            const ncnn::Mat& fullInput,
            int sliceWidth,
            bool isRtl,
            ncnn::Mat& output)
    {
        stats.totalCalls++;
        if (fullInput.w != PADDLE_CTC_INPUT_WIDTH || fullInput.h != PADDLE_CTC_INPUT_HEIGHT ||
            fullInput.c != 3 || fullInput.elempack != 1) {
            stats.fullFallbacks++;
            return false;
        }
        if (isUnsupported(key.modelId)) {
            stats.fullFallbacks++;
            return false;
        }

        const ModelZeroTemplate* zeroTpl = ensureZeroTemplate(createExtractor, key.modelId);
        if (zeroTpl == nullptr) {
            unsupportedModels.push_back(key.modelId);
            stats.fullFallbacks++;
            return false;
        }

        // Look up or initialize the LRU entry for this crop slot.
        auto it = findEntry(key);
        bool isCold = (it == lru.end());
        if (isCold) {
            if (lru.size() >= maxCacheEntries) {
                lru.pop_back();
            }
            CacheEntry fresh;
            fresh.key = key;
            fresh.input = ncnn::Mat(PADDLE_CTC_INPUT_WIDTH, PADDLE_CTC_INPUT_HEIGHT, 3);
            fresh.input.fill(0.f);
            for (size_t s = 0; s < kNumStages; ++s) {
                fresh.activations[s] = zeroTpl->activations[s].clone();
            }
            lru.push_front(std::move(fresh));
            it = lru.begin();
        } else if (it != lru.begin()) {
            lru.splice(lru.begin(), lru, it);
        }

        // Find exact dirty horizontal pixel span [d0, d1] (inclusive).
        int d0 = 0;
        int d1 = -1;
        if (isCold) {
            // Against the all-zero template, only the non-padding slice differs.
            const int clampedSlice = std::clamp(sliceWidth, 0, PADDLE_CTC_INPUT_WIDTH);
            if (clampedSlice > 0) {
                d0 = isRtl ? (PADDLE_CTC_INPUT_WIDTH - clampedSlice) : 0;
                d1 = isRtl ? (PADDLE_CTC_INPUT_WIDTH - 1) : (clampedSlice - 1);
            }
        } else {
            findDirtyColumns(it->input, fullInput, d0, d1);
        }

        if (d1 < d0) {
            // Input is bit-exact identical to cached frame: skip entire CNN backbone!
            if (!runTail(createExtractor, it->activations.back(), output)) {
                invalidateEntry(it);
                stats.fullFallbacks++;
                return false;
            }
            stats.exactFullSkips++;
            return true;
        }

        // Snapshot into a scratch entry if needed? No — on failure we erase `it`
        // so stale partial activations can never survive.
        const ncnn::Mat* prevIn = &fullInput;
        int curD0 = d0;
        int curD1 = d1;
        bool anySliced = false;

        for (size_t s = 0; s < kNumStages; ++s) {
            const auto& st = kStages[s];
            const int outW = st.expectedW;

            int base0 = 0;
            int base1 = 0;
            if (st.stride2) {
                base0 = std::max(0, curD0 - 1) / 2;
                base1 = std::min(outW - 1, (curD1 + 1) / 2);
            } else {
                base0 = curD0;
                base1 = curD1;
            }
            const int out0 = std::max(0, base0 - st.radius);
            const int out1 = std::min(outW, base1 + st.radius + 1); // exclusive

            const int pad0 = std::max(0, st.stride2 ? 2 * (out0 - st.inPadRadius) : (out0 - st.inPadRadius));
            const int pad1 = std::min(prevIn->w, st.stride2 ? 2 * (out1 + st.inPadRadius) : (out1 + st.inPadRadius));

            if (pad1 - pad0 >= prevIn->w) {
                ncnn::Mat fullStageOut;
                ncnn::Extractor ex = createExtractor();
                ex.set_light_mode(true);
                if (ex.input(st.inBlob, *prevIn) != 0 || ex.extract(st.outBlob, fullStageOut) != 0 ||
                    !matchesShape(fullStageOut, st.expectedW, st.expectedH, st.expectedC)) {
                    invalidateEntry(it);
                    stats.fullFallbacks++;
                    return false;
                }
                it->activations[s] = std::move(fullStageOut);
                curD0 = 0;
                curD1 = outW - 1;
                stats.stageFullRuns++;
            } else {
                ncnn::Mat subIn = sliceHorizontal(*prevIn, pad0, pad1);
                ncnn::Mat subOut;
                ncnn::Extractor ex = createExtractor();
                ex.set_light_mode(true);
                if (ex.input(st.inBlob, subIn) != 0 || ex.extract(st.outBlob, subOut) != 0 ||
                    subOut.empty() || subOut.c != st.expectedC || subOut.h != st.expectedH ||
                    subOut.elempack != 1 || subOut.elemsize != sizeof(float)) {
                    invalidateEntry(it);
                    stats.fullFallbacks++;
                    return false;
                }
                const int srcBase = st.stride2 ? (pad0 / 2) : pad0;
                const int srcOff = out0 - srcBase;
                const int copyLen = out1 - out0;
                if (srcOff < 0 || copyLen <= 0 || srcOff + copyLen > subOut.w ||
                    out0 + copyLen > it->activations[s].w) {
                    invalidateEntry(it);
                    stats.fullFallbacks++;
                    return false;
                }
                pasteHorizontal(it->activations[s], subOut, out0, srcOff, copyLen);
                curD0 = out0;
                curD1 = out1 - 1;
                anySliced = true;
                stats.stageSlicedRuns++;
            }
            prevIn = &it->activations[s];
        }

        if (!runTail(createExtractor, it->activations.back(), output)) {
            invalidateEntry(it);
            stats.fullFallbacks++;
            return false;
        }

        // Commit cached input only after all stages and tail succeeded.
        copyMat(it->input, fullInput);
        if (isCold && anySliced) {
            stats.coldZeroTailSkips++;
        } else if (!isCold && anySliced) {
            stats.partialUpdates++;
        }
        return true;
    }

private:
    struct ModelZeroTemplate {
        std::string modelId;
        std::array<ncnn::Mat, kNumStages> activations;
    };

    struct CacheEntry {
        CacheKey key;
        ncnn::Mat input;
        std::array<ncnn::Mat, kNumStages> activations;
    };

    size_t maxCacheEntries = kDefaultMaxEntries;
    std::vector<ModelZeroTemplate> zeroByModel;
    std::vector<std::string> unsupportedModels;
    std::list<CacheEntry> lru;
    Stats stats;

    bool isUnsupported(const std::string& modelId) const {
        return std::find(unsupportedModels.begin(), unsupportedModels.end(), modelId) != unsupportedModels.end();
    }

    static bool matchesShape(const ncnn::Mat& m, int w, int h, int c) {
        return !m.empty() && m.w == w && m.h == h && m.c == c && m.elempack == 1 && m.elemsize == sizeof(float);
    }

    template<typename ExtractorFactory>
    bool runTail(ExtractorFactory&& createExtractor, const ncnn::Mat& blob48, ncnn::Mat& output) const {
        ncnn::Extractor ex = createExtractor();
        ex.set_light_mode(true);
        if (ex.input("48", blob48) != 0 || ex.extract("out0", output) != 0) {
            return false;
        }
        if (output.empty() || output.c != 1 || output.elempack != 1 || output.elemsize != sizeof(float) ||
            (output.dims != 2 && output.dims != 3)) {
            return false;
        }
        return true;
    }

    template<typename ExtractorFactory>
    const ModelZeroTemplate* ensureZeroTemplate(ExtractorFactory&& createExtractor, const std::string& modelId) {
        for (const auto& t : zeroByModel) {
            if (t.modelId == modelId) return &t;
        }

        ModelZeroTemplate tpl;
        tpl.modelId = modelId;
        ncnn::Mat zeroIn(PADDLE_CTC_INPUT_WIDTH, PADDLE_CTC_INPUT_HEIGHT, 3);
        zeroIn.fill(0.f);
        const ncnn::Mat* cur = &zeroIn;
        for (size_t s = 0; s < kNumStages; ++s) {
            const auto& st = kStages[s];
            ncnn::Extractor ex = createExtractor();
            ex.set_light_mode(true);
            if (ex.input(st.inBlob, *cur) != 0 || ex.extract(st.outBlob, tpl.activations[s]) != 0 ||
                !matchesShape(tpl.activations[s], st.expectedW, st.expectedH, st.expectedC)) {
                return nullptr;
            }
            cur = &tpl.activations[s];
        }
        zeroByModel.push_back(std::move(tpl));
        return &zeroByModel.back();
    }

    typename std::list<CacheEntry>::iterator findEntry(const CacheKey& key) {
        for (auto it = lru.begin(); it != lru.end(); ++it) {
            if (it->key == key) return it;
        }
        return lru.end();
    }

    void invalidateEntry(typename std::list<CacheEntry>::iterator it) {
        lru.erase(it);
    }

    static void findDirtyColumns(const ncnn::Mat& a, const ncnn::Mat& b, int& minX, int& maxX) {
        const int w = a.w;
        const int h = a.h;
        const int ch = a.c;
        minX = w;
        maxX = -1;
        for (int c = 0; c < ch; ++c) {
            for (int y = 0; y < h; ++y) {
                const float* pa = a.channel(c).row(y);
                const float* pb = b.channel(c).row(y);
                for (int x = 0; x < minX; ++x) {
                    if (pa[x] != pb[x]) {
                        minX = x;
                        if (x > maxX) maxX = x;
                        break;
                    }
                }
                for (int x = w - 1; x > maxX && x >= minX; --x) {
                    if (pa[x] != pb[x]) {
                        maxX = x;
                        break;
                    }
                }
                if (minX == 0 && maxX == w - 1) return;
            }
        }
    }

    static ncnn::Mat sliceHorizontal(const ncnn::Mat& src, int x0, int x1) {
        const int w = x1 - x0;
        ncnn::Mat dst(w, src.h, src.c);
        const size_t bytes = static_cast<size_t>(w) * sizeof(float);
        for (int c = 0; c < src.c; ++c) {
            for (int y = 0; y < src.h; ++y) {
                std::memcpy(dst.channel(c).row(y), src.channel(c).row(y) + x0, bytes);
            }
        }
        return dst;
    }

    static void pasteHorizontal(ncnn::Mat& dst, const ncnn::Mat& src, int dstX0, int srcX0, int len) {
        const size_t bytes = static_cast<size_t>(len) * sizeof(float);
        for (int c = 0; c < dst.c; ++c) {
            for (int y = 0; y < dst.h; ++y) {
                std::memcpy(dst.channel(c).row(y) + dstX0, src.channel(c).row(y) + srcX0, bytes);
            }
        }
    }

    static void copyMat(ncnn::Mat& dst, const ncnn::Mat& src) {
        const size_t bytes = static_cast<size_t>(src.w) * sizeof(float);
        for (int c = 0; c < src.c; ++c) {
            for (int y = 0; y < src.h; ++y) {
                std::memcpy(dst.channel(c).row(y), src.channel(c).row(y), bytes);
            }
        }
    }
};

} // namespace smartautoclicker

#endif // MACRION_OCR_INCREMENTAL_BACKBONE_HPP
