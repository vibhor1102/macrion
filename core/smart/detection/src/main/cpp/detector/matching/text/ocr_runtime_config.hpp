/* SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef MACRION_OCR_RUNTIME_CONFIG_HPP
#define MACRION_OCR_RUNTIME_CONFIG_HPP

#include <cstdint>

namespace smartautoclicker {

/**
 * Independent feature bitmask for the experimental OCR runtime.
 * Default (0) strictly preserves Macrion's original baseline DBNet+SVTR path byte-for-byte.
 * Non-proven optimizations and approximate accelerators are ALL independently opt-in.
 */
enum OcrRuntimeFlags : uint32_t {
    OCR_FLAG_NONE                        = 0u,

    // --- EXACT (semantically identical to baseline) ---
    OCR_FLAG_EXACT_SHARED_CACHE          = 1u << 0, // 128-bit digest cross-frame & cross-ROI LRU
    OCR_FLAG_EXACT_FUZZY_MATCHER         = 1u << 1, // 3-layer multi-window OSA DP (#119)

    // --- NON-PROVEN / REQUIRES ON-DEVICE PARITY CHECK (opt-in) ---
    OCR_FLAG_NCNN_TUNING                 = 1u << 2, // TextDetector num_threads=2, packing, lightmode
    OCR_FLAG_FLAT_ROI_SKIP               = 1u << 3, // skip ROIs with maxChannelSpread <= 2
    OCR_FLAG_DIRECT_PLANE_PREPROCESS     = 1u << 4, // fused bilinear RGBA->CHW float tensor
    OCR_FLAG_FAST_POSTPROC               = 1u << 5, // zero-mask scanline Union-Find post-proc

    // --- APPROXIMATE ACCELERATORS (opt-in, conservative fallback to exact DBNet+SVTR) ---
    OCR_FLAG_DBNET_ATLAS                 = 1u << 6, // multi-ROI shelf-packed DBNet pass
    OCR_FLAG_SVTR_DYNAMIC_WIDTH          = 1u << 7, // patched rec.ncnn.param width buckets (same weights)
    OCR_FLAG_SVTR_PACK                   = 1u << 8, // multi-crop gutter-isolated 320x48 SVTR packing
    OCR_FLAG_ADAPTIVE_HUD_GLYPH_BANK     = 1u << 9, // dual-polarity adaptive segmenter + AA glyph bank
};

struct OcrRuntimeConfig {
    bool exactSharedCache = false;
    bool exactFuzzyMatcher = false;
    bool ncnnTuning = false;
    bool flatRoiSkip = false;
    bool directPlanePreprocess = false;
    bool fastPostProc = false;
    bool dbnetAtlas = false;
    bool svtrDynamicWidth = false;
    bool svtrPack = false;
    bool adaptiveHudGlyphBank = false;
    float atlasDetScale = 1.0f; // 1.0 = exact resolution; 0.75 = opt-in faster DBNet-Atlas

    static OcrRuntimeConfig fromFlags(uint32_t flags) noexcept {
        OcrRuntimeConfig c;
        c.exactSharedCache = (flags & OCR_FLAG_EXACT_SHARED_CACHE) != 0;
        c.exactFuzzyMatcher = (flags & OCR_FLAG_EXACT_FUZZY_MATCHER) != 0;
        c.ncnnTuning = (flags & OCR_FLAG_NCNN_TUNING) != 0;
        c.flatRoiSkip = (flags & OCR_FLAG_FLAT_ROI_SKIP) != 0;
        c.directPlanePreprocess = (flags & OCR_FLAG_DIRECT_PLANE_PREPROCESS) != 0;
        c.fastPostProc = (flags & OCR_FLAG_FAST_POSTPROC) != 0;
        c.dbnetAtlas = (flags & OCR_FLAG_DBNET_ATLAS) != 0;
        c.svtrDynamicWidth = (flags & OCR_FLAG_SVTR_DYNAMIC_WIDTH) != 0;
        c.svtrPack = (flags & OCR_FLAG_SVTR_PACK) != 0;
        c.adaptiveHudGlyphBank = (flags & OCR_FLAG_ADAPTIVE_HUD_GLYPH_BANK) != 0;
        return c;
    }

    uint32_t toFlags() const noexcept {
        uint32_t f = 0;
        if (exactSharedCache) f |= OCR_FLAG_EXACT_SHARED_CACHE;
        if (exactFuzzyMatcher) f |= OCR_FLAG_EXACT_FUZZY_MATCHER;
        if (ncnnTuning) f |= OCR_FLAG_NCNN_TUNING;
        if (flatRoiSkip) f |= OCR_FLAG_FLAT_ROI_SKIP;
        if (directPlanePreprocess) f |= OCR_FLAG_DIRECT_PLANE_PREPROCESS;
        if (fastPostProc) f |= OCR_FLAG_FAST_POSTPROC;
        if (dbnetAtlas) f |= OCR_FLAG_DBNET_ATLAS;
        if (svtrDynamicWidth) f |= OCR_FLAG_SVTR_DYNAMIC_WIDTH;
        if (svtrPack) f |= OCR_FLAG_SVTR_PACK;
        if (adaptiveHudGlyphBank) f |= OCR_FLAG_ADAPTIVE_HUD_GLYPH_BANK;
        return f;
    }
};

/**
 * Runtime instrumentation counters exposed across JNI as a fixed-length LongArray.
 */
struct OcrRuntimeStats {
    static constexpr int kSlotCount = 14;

    uint64_t queriesTotal = 0;
    uint64_t sharedCacheHits = 0;
    uint64_t flatRoiSkips = 0;
    uint64_t hudBankHits = 0;
    uint64_t hudBankFallbacks = 0;
    uint64_t hudBankTeacherLearns = 0;
    uint64_t dbnetCalls = 0;
    uint64_t dbnetAtlasBatches = 0;
    uint64_t dbnetAtlasFallbacks = 0;
    uint64_t svtrCalls = 0;
    uint64_t svtrDynamicWidthCalls = 0;
    uint64_t svtrPackedBatches = 0;
    uint64_t svtrPackedFallbacks = 0;
    uint64_t batchDedupHits = 0;

    void reset() noexcept { *this = OcrRuntimeStats{}; }

    void writeToArray(int64_t* out) const noexcept {
        out[0] = static_cast<int64_t>(queriesTotal);
        out[1] = static_cast<int64_t>(sharedCacheHits);
        out[2] = static_cast<int64_t>(flatRoiSkips);
        out[3] = static_cast<int64_t>(hudBankHits);
        out[4] = static_cast<int64_t>(hudBankFallbacks);
        out[5] = static_cast<int64_t>(hudBankTeacherLearns);
        out[6] = static_cast<int64_t>(dbnetCalls);
        out[7] = static_cast<int64_t>(dbnetAtlasBatches);
        out[8] = static_cast<int64_t>(dbnetAtlasFallbacks);
        out[9] = static_cast<int64_t>(svtrCalls);
        out[10] = static_cast<int64_t>(svtrDynamicWidthCalls);
        out[11] = static_cast<int64_t>(svtrPackedBatches);
        out[12] = static_cast<int64_t>(svtrPackedFallbacks);
        out[13] = static_cast<int64_t>(batchDedupHits);
    }
};

} // namespace smartautoclicker

#endif // MACRION_OCR_RUNTIME_CONFIG_HPP
