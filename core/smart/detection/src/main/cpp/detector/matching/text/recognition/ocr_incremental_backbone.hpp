/* SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef MACRION_OCR_INCREMENTAL_BACKBONE_HPP
#define MACRION_OCR_INCREMENTAL_BACKBONE_HPP

#include <algorithm>
#include <array>
#include <cstdint>
#include <cstring>
#include <fstream>
#include <list>
#include <map>
#include <mutex>
#include <net.h>
#include <sstream>
#include <string>
#include <vector>

#include "paddle_ctc_input.hpp"

namespace smartautoclicker {

namespace detail {

/** Minimal self-contained SHA-256 implementation for exact .param identity allowlisting. */
inline std::string ocrSha256Hex(const uint8_t* data, size_t len) {
    static constexpr uint32_t K[64] = {
        0x428a2f98u, 0x71374491u, 0xb5c0fbcfu, 0xe9b5dba5u, 0x3956c25bu, 0x59f111f1u, 0x923f82a4u, 0xab1c5ed5u,
        0xd807aa98u, 0x12835b01u, 0x243185beu, 0x550c7dc3u, 0x72be5d74u, 0x80deb1feu, 0x9bdc06a7u, 0xc19bf174u,
        0xe49b69c1u, 0xefbe4786u, 0x0fc19dc6u, 0x240ca1ccu, 0x2de92c6fu, 0x4a7484aau, 0x5cb0a9dcu, 0x76f988dau,
        0x983e5152u, 0xa831c66du, 0xb00327c8u, 0xbf597fc7u, 0xc6e00bf3u, 0xd5a79147u, 0x06ca6351u, 0x14292967u,
        0x27b70a85u, 0x2e1b2138u, 0x4d2c6dfcu, 0x53380d13u, 0x650a7354u, 0x766a0abbu, 0x81c2c92eu, 0x92722c85u,
        0xa2bfe8a1u, 0xa81a664bu, 0xc24b8b70u, 0xc76c51a3u, 0xd192e819u, 0xd6990624u, 0xf40e3585u, 0x106aa070u,
        0x19a4c116u, 0x1e376c08u, 0x2748774cu, 0x34b0bcb5u, 0x391c0cb3u, 0x4ed8aa4au, 0x5b9cca4fu, 0x682e6ff3u,
        0x748f82eeu, 0x78a5636fu, 0x84c87814u, 0x8cc70208u, 0x90befffau, 0xa4506cebu, 0xbef9a3f7u, 0xc67178f2u,
    };
    auto rotr = [](uint32_t x, uint32_t n) { return (x >> n) | (x << (32u - n)); };
    uint32_t h[8] = {
        0x6a09e667u, 0xbb67ae85u, 0x3c6ef372u, 0xa54ff53au,
        0x510e527fu, 0x9b05688cu, 0x1f83d9abu, 0x5be0cd19u,
    };
    const uint64_t bitLen = static_cast<uint64_t>(len) * 8u;
    const size_t paddedLen = ((len + 9u + 63u) / 64u) * 64u;
    std::vector<uint8_t> buf(paddedLen, 0u);
    if (len > 0) std::memcpy(buf.data(), data, len);
    buf[len] = 0x80u;
    for (int i = 0; i < 8; ++i) {
        buf[paddedLen - 1u - static_cast<size_t>(i)] = static_cast<uint8_t>((bitLen >> (i * 8)) & 0xFFu);
    }
    for (size_t off = 0; off < paddedLen; off += 64u) {
        uint32_t w[64];
        for (int i = 0; i < 16; ++i) {
            const size_t idx = off + static_cast<size_t>(i) * 4u;
            w[i] = (uint32_t(buf[idx]) << 24) | (uint32_t(buf[idx + 1]) << 16) |
                   (uint32_t(buf[idx + 2]) << 8) | uint32_t(buf[idx + 3]);
        }
        for (int i = 16; i < 64; ++i) {
            const uint32_t s0 = rotr(w[i - 15], 7) ^ rotr(w[i - 15], 18) ^ (w[i - 15] >> 3);
            const uint32_t s1 = rotr(w[i - 2], 17) ^ rotr(w[i - 2], 19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16] + s0 + w[i - 7] + s1;
        }
        uint32_t a = h[0], b = h[1], c = h[2], d = h[3], e = h[4], f = h[5], g = h[6], hh = h[7];
        for (int i = 0; i < 64; ++i) {
            const uint32_t S1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25);
            const uint32_t ch = (e & f) ^ ((~e) & g);
            const uint32_t t1 = hh + S1 + ch + K[i] + w[i];
            const uint32_t S0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22);
            const uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
            const uint32_t t2 = S0 + maj;
            hh = g; g = f; f = e; e = d + t1; d = c; c = b; b = a; a = t1 + t2;
        }
        h[0] += a; h[1] += b; h[2] += c; h[3] += d;
        h[4] += e; h[5] += f; h[6] += g; h[7] += hh;
    }
    static constexpr char kHex[] = "0123456789abcdef";
    std::string out(64, '0');
    for (int i = 0; i < 8; ++i) {
        for (int j = 0; j < 8; ++j) {
            out[static_cast<size_t>(i * 8 + j)] = kHex[(h[i] >> (28 - j * 4)) & 0xFu];
        }
    }
    return out;
}

inline std::string ocrSha256File(const std::string& path) {
    std::ifstream in(path, std::ios::binary | std::ios::ate);
    if (!in.is_open()) return {};
    const auto sz = in.tellg();
    if (sz <= 0 || sz > 4 * 1024 * 1024) return {};
    std::vector<uint8_t> bytes(static_cast<size_t>(sz));
    in.seekg(0, std::ios::beg);
    if (!in.read(reinterpret_cast<char*>(bytes.data()), sz)) return {};
    return ocrSha256Hex(bytes.data(), bytes.size());
}

} // namespace detail

/**
 * Exact 5-stage Incremental Split-Backbone Cascade + Compressed-Tail SE/Conv
 * Folding for allowlisted PP-OCRv3 SVTR_LCNet models.
 *
 * Strictly opt-in (default OFF in TextRecognizer until ARM64 NEON parity & RSS
 * are verified on-device). Requires an exact rec.ncnn.param SHA-256 match
 * against kAllowedParamSha256 (shape/name checks alone cannot prove receptive
 * field compatibility).
 *
 * Architecture:
 *   1. Local CNN backbone (in0 -> "48", ~68% of total rec.ncnn runtime):
 *      - Stage 0: in0 -> "16" (H=12, W=160, C=64,  strideW=2, radius=4, inPad=5)
 *      - Stage 1: "16" -> "24" (H=6, W=160, C=128, strideW=1, radius=2, inPad=2)
 *      - Stage 2: "24" -> "32" (H=6, W=160, C=256, strideW=1, radius=4, inPad=4)
 *      - Stage 3: "32" -> "40" (H=6, W=160, C=256, strideW=1, radius=4, inPad=4)
 *      - Stage 4: "40" -> "48" (H=3, W=160, C=256, strideW=1, radius=4, inPad=4)
 *      Unifies cold zero-pad tail skipping and warm dirty-column partial-glyph
 *      recomputation against precomputed all-zero activations.
 *   2. Exact Compressed-Tail SE/Conv folding ("48" -> "71", ~17% of runtime):
 *      - On narrow/medium LTR crops (a48 <= 112), blob "48" is identical across
 *        all interior zero-pad columns [18..141]. Analytical SE1/SE2 global
 *        pooling + compressed-width conv_19/convdw_97/conv_22/avgpool2d_37
 *        computes exact blob "71" (40x1x512) up to float32 rounding, avoiding
 *        redundant convolutions over duplicate constant-tail columns.
 *   3. Unmodified full W=320 SVTR transformer + CTC head ("71" -> "out0").
 *
 * Ownership & Concurrency:
 *   - All cache/scratch state is owned exclusively by this instance and guarded
 *     by an internal mutex. Enforces both entry count and byte budget caps.
 */
class OcrIncrementalBackbone {
public:
    static constexpr size_t kNumStages = 5;
    static constexpr size_t kDefaultMaxEntries = 4;
    static constexpr size_t kDefaultMaxCacheBytes = 16u * 1024u * 1024u; // 16 MiB LRU budget
    static constexpr int kZeroConstCol = 80;       // Pure interior constant column of zero48 [18..141]
    static constexpr int kZeroConstMaxEnd = 142;   // Exclusive end of exact constant range in zero48
    static constexpr int kTailRightStart = 140;    // Largest multiple-of-4 <= kZeroConstMaxEnd
    static constexpr int kTailRightCols = 160 - kTailRightStart; // 20 (preserves [140..159] verbatim)
    static constexpr int kTailConstCols = 12;      // Multiple-of-4 pure interior guard block so c71[a71+1] is strictly pure
    static constexpr int kTailMaxActiveCols = 108; // Break-even threshold (108 + 12 + 20 = 140 <= 160)

    /** Exact SHA-256 digests of verified PP-OCRv3 Latin SVTR_LCNet rec.ncnn.param files. */
    static constexpr std::array<const char*, 2> kAllowedParamSha256 = {{
        // core/smart/detection/src/androidTest/assets/models/text/recognize/latin/rec.ncnn.param
        "7ec19c1f53d7845f6e7491bc2a3009ca073065ca4e40522e904dd13841267806",
        // core/smart/detection-models/src/main/assets/models/text/recognize/latin/rec.ncnn.param
        "2feda1ed1c5f083bb62aea6aff7c3bf0c12aada191dae148fc49757917ccdbff",
    }};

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
        uint64_t compressedTailRuns = 0;
        uint64_t fullFallbacks = 0;
        uint64_t allowlistRejects = 0;
        uint64_t stageFullRuns = 0;
        uint64_t stageSlicedRuns = 0;
        uint64_t evictions = 0;
        size_t cachedBytes = 0;
        size_t cachedEntries = 0;
    };

    static bool isAllowedParamSha256(const std::string& sha256Hex) {
        for (const char* allowed : kAllowedParamSha256) {
            if (sha256Hex == allowed) return true;
        }
        return false;
    }

    /** Register a model's exact rec.ncnn.param SHA-256 digest before use. */
    void registerModelParamSha256(const std::string& modelId, const std::string& sha256Hex) {
        std::lock_guard<std::mutex> lock(mutex);
        modelParamHashes[modelId] = sha256Hex;
        // Remove any prior cached template/entries for this modelId so re-init is clean.
        eraseModelStateLocked(modelId);
    }

    void clear() {
        std::lock_guard<std::mutex> lock(mutex);
        zeroByModel.clear();
        lru.clear();
        unsupportedModels.clear();
        modelParamHashes.clear();
        currentCacheBytes = 0;
        stats = {};
    }

    void clearCacheKeepingModels() {
        std::lock_guard<std::mutex> lock(mutex);
        lru.clear();
        currentCacheBytes = 0;
    }

    void setMaxEntries(size_t maxEntries) {
        std::lock_guard<std::mutex> lock(mutex);
        maxCacheEntries = std::max<size_t>(1, maxEntries);
        enforceBudgetLocked();
    }

    void setMaxCacheBytes(size_t maxBytes) {
        std::lock_guard<std::mutex> lock(mutex);
        maxCacheBytes = std::max<size_t>(entryByteSize(), maxBytes);
        enforceBudgetLocked();
    }

    void setCompressedTailEnabled(bool enabled) {
        std::lock_guard<std::mutex> lock(mutex);
        compressedTailEnabled = enabled;
    }

    [[nodiscard]] bool isCompressedTailEnabled() const {
        std::lock_guard<std::mutex> lock(mutex);
        return compressedTailEnabled;
    }

    [[nodiscard]] Stats getStats() const {
        std::lock_guard<std::mutex> lock(mutex);
        Stats copy = stats;
        copy.cachedBytes = currentCacheBytes;
        copy.cachedEntries = lru.size();
        return copy;
    }

    static constexpr size_t entryByteSize() {
        size_t total = static_cast<size_t>(PADDLE_CTC_INPUT_WIDTH) * PADDLE_CTC_INPUT_HEIGHT * 3u * sizeof(float);
        for (const auto& st : kStages) {
            total += static_cast<size_t>(st.expectedW) * st.expectedH * st.expectedC * sizeof(float);
        }
        return total;
    }

    /**
     * Run recognition on a normalized 320x48x3 input tensor using exact
     * incremental split-backbone caching (+ optional compressed 48->71 tail).
     * Returns false if the caller must fall back to full in0 -> out0 inference.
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
        std::lock_guard<std::mutex> lock(mutex);
        stats.totalCalls++;
        if (fullInput.w != PADDLE_CTC_INPUT_WIDTH || fullInput.h != PADDLE_CTC_INPUT_HEIGHT ||
            fullInput.c != 3 || fullInput.elempack != 1 || fullInput.elemsize != sizeof(float)) {
            stats.fullFallbacks++;
            return false;
        }
        if (isUnsupportedLocked(key.modelId)) {
            stats.fullFallbacks++;
            return false;
        }
        // Fail closed unless the exact .param SHA-256 is in the verified allowlist.
        auto hashIt = modelParamHashes.find(key.modelId);
        if (hashIt == modelParamHashes.end() || !isAllowedParamSha256(hashIt->second)) {
            stats.allowlistRejects++;
            stats.fullFallbacks++;
            return false;
        }

        const ModelZeroTemplate* zeroTpl = ensureZeroTemplateLocked(createExtractor, key.modelId);
        if (zeroTpl == nullptr) {
            unsupportedModels.push_back(key.modelId);
            stats.fullFallbacks++;
            return false;
        }

        auto it = findEntryLocked(key);
        const bool isCold = (it == lru.end());
        if (isCold) {
            evictForOneLocked();
            CacheEntry fresh;
            fresh.key = key;
            fresh.input = ncnn::Mat(PADDLE_CTC_INPUT_WIDTH, PADDLE_CTC_INPUT_HEIGHT, 3);
            fresh.input.fill(0.f);
            // Initialize each cold LRU slot from zeroTpl's exact zero-response activations
            // (bounded to maxCacheEntries; slicing/SE/packing reuse preallocated scratch buffers).
            for (size_t s = 0; s < kNumStages; ++s) {
                fresh.activations[s] = zeroTpl->activations[s].clone();
            }
            fresh.activeEnd48 = 0;
            lru.push_front(std::move(fresh));
            currentCacheBytes += entryByteSize();
            it = lru.begin();
        } else if (it != lru.begin()) {
            lru.splice(lru.begin(), lru, it);
        }

        // Determine exact dirty horizontal pixel span [d0, d1] (inclusive).
        int d0 = 0;
        int d1 = -1;
        if (isCold) {
            const int clampedSlice = std::clamp(sliceWidth, 0, PADDLE_CTC_INPUT_WIDTH);
            if (clampedSlice > 0) {
                d0 = isRtl ? (PADDLE_CTC_INPUT_WIDTH - clampedSlice) : 0;
                d1 = isRtl ? (PADDLE_CTC_INPUT_WIDTH - 1) : (clampedSlice - 1);
            }
        } else {
            findDirtyColumns(it->input, fullInput, d0, d1);
        }

        if (d1 < d0) {
            if (!runTailLocked(createExtractor, *zeroTpl, it->activations.back(), it->activeEnd48, isRtl, output)) {
                invalidateEntryLocked(it);
                stats.fullFallbacks++;
                return false;
            }
            stats.exactFullSkips++;
            return true;
        }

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
                    invalidateEntryLocked(it);
                    stats.fullFallbacks++;
                    return false;
                }
                it->activations[s] = std::move(fullStageOut);
                curD0 = 0;
                curD1 = outW - 1;
                stats.stageFullRuns++;
            } else {
                sliceHorizontalInto(scratchSlice, *prevIn, pad0, pad1);
                ncnn::Mat subOut;
                ncnn::Extractor ex = createExtractor();
                ex.set_light_mode(true);
                if (ex.input(st.inBlob, scratchSlice) != 0 || ex.extract(st.outBlob, subOut) != 0 ||
                    subOut.empty() || subOut.c != st.expectedC || subOut.h != st.expectedH ||
                    subOut.elempack != 1 || subOut.elemsize != sizeof(float)) {
                    invalidateEntryLocked(it);
                    stats.fullFallbacks++;
                    return false;
                }
                const int srcBase = st.stride2 ? (pad0 / 2) : pad0;
                const int srcOff = out0 - srcBase;
                const int copyLen = out1 - out0;
                if (srcOff < 0 || copyLen <= 0 || srcOff + copyLen > subOut.w ||
                    out0 + copyLen > it->activations[s].w) {
                    invalidateEntryLocked(it);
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

        // Update exact LTR active-end watermark for blob "48" (conservative upper bound).
        if (!isRtl) {
            const int sliceActiveEnd = std::min(160, (std::clamp(sliceWidth, 0, 320) + 1) / 2 + 18 + 1);
            it->activeEnd48 = isCold ? sliceActiveEnd : std::max(it->activeEnd48, curD1 + 1);
            // If the new slice shrunk back to zero on the right, keep exact activeEnd48 tight!
            it->activeEnd48 = std::min(it->activeEnd48, sliceActiveEnd);
        } else {
            it->activeEnd48 = 160;
        }

        if (!runTailLocked(createExtractor, *zeroTpl, it->activations.back(), it->activeEnd48, isRtl, output)) {
            invalidateEntryLocked(it);
            stats.fullFallbacks++;
            return false;
        }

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
        bool interiorConstValid = false;
        std::array<float, 256> rightEdgeSum48{};
        std::array<float, 256> constColSum48{};
    };

    struct CacheEntry {
        CacheKey key;
        ncnn::Mat input;
        std::array<ncnn::Mat, kNumStages> activations;
        int activeEnd48 = 160;
    };

    mutable std::mutex mutex;
    size_t maxCacheEntries = kDefaultMaxEntries;
    size_t maxCacheBytes = kDefaultMaxCacheBytes;
    size_t currentCacheBytes = 0;
    bool compressedTailEnabled = true;

    std::map<std::string, std::string> modelParamHashes;
    std::vector<ModelZeroTemplate> zeroByModel;
    std::vector<std::string> unsupportedModels;
    std::list<CacheEntry> lru;
    Stats stats;

    // Reusable scratch mats to avoid per-frame heap allocations on sliced/compressed paths.
    ncnn::Mat scratchSlice;
    ncnn::Mat scratchC56;
    ncnn::Mat scratchFull71;
    ncnn::Mat scratchGap1;
    ncnn::Mat scratchGap2;

    bool isUnsupportedLocked(const std::string& modelId) const {
        return std::find(unsupportedModels.begin(), unsupportedModels.end(), modelId) != unsupportedModels.end();
    }

    void eraseModelStateLocked(const std::string& modelId) {
        zeroByModel.erase(std::remove_if(zeroByModel.begin(), zeroByModel.end(),
                                         [&](const ModelZeroTemplate& t) { return t.modelId == modelId; }),
                          zeroByModel.end());
        unsupportedModels.erase(std::remove(unsupportedModels.begin(), unsupportedModels.end(), modelId),
                                unsupportedModels.end());
        for (auto it = lru.begin(); it != lru.end(); ) {
            if (it->key.modelId == modelId) {
                currentCacheBytes -= std::min(currentCacheBytes, entryByteSize());
                it = lru.erase(it);
            } else {
                ++it;
            }
        }
    }

    void evictForOneLocked() {
        while (!lru.empty() && (lru.size() >= maxCacheEntries || currentCacheBytes + entryByteSize() > maxCacheBytes)) {
            lru.pop_back();
            currentCacheBytes -= std::min(currentCacheBytes, entryByteSize());
            stats.evictions++;
        }
    }

    void enforceBudgetLocked() {
        while (!lru.empty() && (lru.size() > maxCacheEntries || currentCacheBytes > maxCacheBytes)) {
            lru.pop_back();
            currentCacheBytes -= std::min(currentCacheBytes, entryByteSize());
            stats.evictions++;
        }
    }

    static bool matchesShape(const ncnn::Mat& m, int w, int h, int c) {
        return !m.empty() && m.w == w && m.h == h && m.c == c && m.elempack == 1 && m.elemsize == sizeof(float);
    }

    static bool validOutput(const ncnn::Mat& output) {
        return !output.empty() && output.c == 1 && output.elempack == 1 && output.elemsize == sizeof(float) &&
               (output.dims == 2 || output.dims == 3);
    }

    template<typename ExtractorFactory>
    bool runTailLocked(
            ExtractorFactory&& createExtractor,
            const ModelZeroTemplate& zeroTpl,
            const ncnn::Mat& blob48,
            int activeEnd48,
            bool isRtl,
            ncnn::Mat& output)
    {
        // Fast exact compressed-tail path for narrow/medium LTR crops.
        if (compressedTailEnabled && !isRtl && zeroTpl.interiorConstValid) {
            const int a48 = (std::max(0, activeEnd48) + 3) & ~3;
            if (a48 <= kTailMaxActiveCols && a48 + kTailConstCols <= kTailRightStart) {
                if (runCompressed48ToOutLocked(createExtractor, zeroTpl, blob48, a48, output)) {
                    stats.compressedTailRuns++;
                    return true;
                }
            }
        }
        ncnn::Extractor ex = createExtractor();
        ex.set_light_mode(true);
        if (ex.input("48", blob48) != 0 || ex.extract("out0", output) != 0) {
            return false;
        }
        return validOutput(output);
    }

    template<typename ExtractorFactory>
    bool runCompressed48ToOutLocked(
            ExtractorFactory&& createExtractor,
            const ModelZeroTemplate& zeroTpl,
            const ncnn::Mat& blob48,
            int a48,
            ncnn::Mat& output)
    {
        const ncnn::Mat& z48 = zeroTpl.activations.back();
        const int numMissing48 = kTailRightStart - a48 - kTailConstCols;

        // 1. Exact analytical SE1 (gap_35) over active prefix + constant interior + right edge.
        if (scratchGap1.w != 1 || scratchGap1.h != 1 || scratchGap1.c != 256) {
            scratchGap1.create(1, 1, 256);
        }
        constexpr float inv1 = 1.f / (160.f * 3.f);
        const int constCount1 = kTailRightStart - a48;
        for (int c = 0; c < 256; ++c) {
            double s = zeroTpl.rightEdgeSum48[static_cast<size_t>(c)] +
                       static_cast<double>(constCount1) * zeroTpl.constColSum48[static_cast<size_t>(c)];
            for (int y = 0; y < 3; ++y) {
                const float* row = blob48.channel(c).row(y);
                for (int x = 0; x < a48; ++x) s += row[x];
            }
            scratchGap1.channel(c)[0] = static_cast<float>(s * inv1);
        }

        ncnn::Mat se1;
        {
            ncnn::Extractor ex = createExtractor();
            ex.set_light_mode(true);
            if (ex.input("51", scratchGap1) != 0 || ex.extract("55", se1) != 0 ||
                !matchesShape(se1, 1, 1, 256)) {
                return false;
            }
        }

        // 2. Pack compressed blob 56: [0..a48) + [kTailConstCols const] + [kTailRightStart..160).
        const int cw48 = a48 + kTailConstCols + kTailRightCols;
        if (scratchC56.w != cw48 || scratchC56.h != 3 || scratchC56.c != 256) {
            scratchC56.create(cw48, 3, 256);
        }
        copyCols(scratchC56, 0, blob48, 0, a48);
        fillColRepeat(scratchC56, a48, kTailConstCols, z48, kZeroConstCol);
        copyCols(scratchC56, a48 + kTailConstCols, z48, kTailRightStart, kTailRightCols);
        scaleMatByChannel(scratchC56, se1);

        // 3. Run compressed 56 -> 60 (conv_19 + convdw_97, stride_w = 2).
        ncnn::Mat c60;
        {
            ncnn::Extractor ex = createExtractor();
            ex.set_light_mode(true);
            if (ex.input("56", scratchC56) != 0 || ex.extract("60", c60) != 0 ||
                !matchesShape(c60, cw48 / 2, 3, 512)) {
                return false;
            }
        }
        const int a60 = a48 / 2;
        const int kConst60 = kTailConstCols / 2;
        const int r60 = kTailRightCols / 2;
        const int numMissing60 = numMissing48 / 2;
        const int pure60Col = a60 + kConst60 / 2;

        // 4. Exact analytical SE2 (gap_36) + scale.
        if (scratchGap2.w != 1 || scratchGap2.h != 1 || scratchGap2.c != 512) {
            scratchGap2.create(1, 1, 512);
        }
        constexpr float inv2 = 1.f / (80.f * 3.f);
        for (int c = 0; c < 512; ++c) {
            double s = 0.0;
            for (int y = 0; y < 3; ++y) {
                const float* row = c60.channel(c).row(y);
                for (int x = 0; x < c60.w; ++x) s += row[x];
                s += static_cast<double>(numMissing60) * row[pure60Col];
            }
            scratchGap2.channel(c)[0] = static_cast<float>(s * inv2);
        }
        ncnn::Mat se2;
        {
            ncnn::Extractor ex = createExtractor();
            ex.set_light_mode(true);
            if (ex.input("63", scratchGap2) != 0 || ex.extract("67", se2) != 0 ||
                !matchesShape(se2, 1, 1, 512)) {
                return false;
            }
        }
        scaleMatByChannel(c60, se2);

        // 5. Run compressed 68 -> 71 (conv_22 + avgpool2d_37, stride_w = 2).
        ncnn::Mat c71;
        {
            ncnn::Extractor ex = createExtractor();
            ex.set_light_mode(true);
            if (ex.input("68", c60) != 0 || ex.extract("71", c71) != 0 ||
                !matchesShape(c71, cw48 / 4, 1, 512)) {
                return false;
            }
        }

        // 6. Expand back to exact full W=40x1x512 and run unmodified SVTR + CTC head.
        const int a71 = a60 / 2;
        const int kConst71 = kConst60 / 2;
        const int r71 = r60 / 2;
        const int numMissing71 = numMissing60 / 2;
        if (scratchFull71.w != 40 || scratchFull71.h != 1 || scratchFull71.c != 512) {
            scratchFull71.create(40, 1, 512);
        }
        copyCols(scratchFull71, 0, c71, 0, a71 + kConst71);
        fillColRepeat(scratchFull71, a71 + kConst71, numMissing71, c71, a71 + 1);
        copyCols(scratchFull71, a71 + kConst71 + numMissing71, c71, a71 + kConst71, r71);

        ncnn::Extractor ex = createExtractor();
        ex.set_light_mode(true);
        if (ex.input("71", scratchFull71) != 0 || ex.extract("out0", output) != 0) {
            return false;
        }
        return validOutput(output);
    }

    template<typename ExtractorFactory>
    const ModelZeroTemplate* ensureZeroTemplateLocked(ExtractorFactory&& createExtractor, const std::string& modelId) {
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

        // Verify zero48 interior constancy and precompute SE1 right-edge & const sums.
        const ncnn::Mat& z48 = tpl.activations.back();
        bool exactConst = true;
        for (int x = 18; x < kZeroConstMaxEnd && exactConst; ++x) {
            for (int c = 0; c < 256 && exactConst; ++c) {
                for (int y = 0; y < 3 && exactConst; ++y) {
                    if (z48.channel(c).row(y)[x] != z48.channel(c).row(y)[kZeroConstCol]) {
                        exactConst = false;
                    }
                }
            }
        }
        tpl.interiorConstValid = exactConst;
        if (exactConst) {
            for (int c = 0; c < 256; ++c) {
                float colSum = 0.f;
                float edgeSum = 0.f;
                for (int y = 0; y < 3; ++y) {
                    const float* r = z48.channel(c).row(y);
                    colSum += r[kZeroConstCol];
                    for (int x = kTailRightStart; x < 160; ++x) edgeSum += r[x];
                }
                tpl.constColSum48[static_cast<size_t>(c)] = colSum;
                tpl.rightEdgeSum48[static_cast<size_t>(c)] = edgeSum;
            }
        }

        zeroByModel.push_back(std::move(tpl));
        return &zeroByModel.back();
    }

    typename std::list<CacheEntry>::iterator findEntryLocked(const CacheKey& key) {
        for (auto it = lru.begin(); it != lru.end(); ++it) {
            if (it->key == key) return it;
        }
        return lru.end();
    }

    void invalidateEntryLocked(typename std::list<CacheEntry>::iterator it) {
        lru.erase(it);
        currentCacheBytes -= std::min(currentCacheBytes, entryByteSize());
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

    static void sliceHorizontalInto(ncnn::Mat& dst, const ncnn::Mat& src, int x0, int x1) {
        const int w = x1 - x0;
        if (dst.w != w || dst.h != src.h || dst.c != src.c) {
            dst.create(w, src.h, src.c);
        }
        const size_t bytes = static_cast<size_t>(w) * sizeof(float);
        for (int c = 0; c < src.c; ++c) {
            for (int y = 0; y < src.h; ++y) {
                std::memcpy(dst.channel(c).row(y), src.channel(c).row(y) + x0, bytes);
            }
        }
    }

    static void copyCols(ncnn::Mat& dst, int dx, const ncnn::Mat& src, int sx, int len) {
        const size_t bytes = static_cast<size_t>(len) * sizeof(float);
        for (int c = 0; c < dst.c; ++c) {
            for (int y = 0; y < dst.h; ++y) {
                std::memcpy(dst.channel(c).row(y) + dx, src.channel(c).row(y) + sx, bytes);
            }
        }
    }

    static void fillColRepeat(ncnn::Mat& dst, int dx, int count, const ncnn::Mat& src, int sx) {
        for (int c = 0; c < dst.c; ++c) {
            for (int y = 0; y < dst.h; ++y) {
                const float v = src.channel(c).row(y)[sx];
                float* d = dst.channel(c).row(y) + dx;
                for (int i = 0; i < count; ++i) d[i] = v;
            }
        }
    }

    static void scaleMatByChannel(ncnn::Mat& m, const ncnn::Mat& s) {
        for (int c = 0; c < m.c; ++c) {
            const float sc = s.channel(c)[0];
            float* p = m.channel(c);
            const int n = m.w * m.h;
            for (int i = 0; i < n; ++i) p[i] *= sc;
        }
    }

    static void pasteHorizontal(ncnn::Mat& dst, const ncnn::Mat& src, int dstX0, int srcX0, int len) {
        copyCols(dst, dstX0, src, srcX0, len);
    }

    static void copyMat(ncnn::Mat& dst, const ncnn::Mat& src) {
        copyCols(dst, 0, src, 0, src.w);
    }
};

} // namespace smartautoclicker

#endif // MACRION_OCR_INCREMENTAL_BACKBONE_HPP
