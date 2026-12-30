#ifndef MACRION_CENSUS_GRADIENT_MATCHER_HPP
#define MACRION_CENSUS_GRADIENT_MATCHER_HPP

#include <algorithm>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <limits>
#include <utility>
#include <vector>

#if defined(__ARM_NEON) || defined(__aarch64__)
#include <arm_neon.h>
#define MACRION_CENSUS_HAS_NEON 1
#else
#define MACRION_CENSUS_HAS_NEON 0
#endif

namespace smartautoclicker {

    /**
     * Explicitly distinct approximate detection semantics using bit-packed binary gradient
     * (signed spatial difference / Census-family) descriptors, masked Hamming distance with
     * POPCNT/NEON, and coarse-to-fine pyramid pruning.
     *
     * Robust to monotonic brightness shifts, gamma, global tint, light noise, and small partial
     * overlays. NOT equivalent to OpenCV TM_CCOEFF_NORMED + HSV mean color verification:
     * - Low-texture / uniform / tiny templates explicitly fall back to the original engine.
     * - Pure luminance gradients intentionally do not reject tint/grayscale copies of the same
     *   shape; callers requiring exact color parity must use the original OpenCV engine.
     * - Header-only with zero OpenCV/Android dependencies so it can be unit-tested on host
     *   and cross-compiled for ARM64 NEON verification.
     */

    enum class CensusFallbackReason : uint8_t {
        None = 0,
        Disabled = 1,
        InvalidRoi = 2,
        TemplateTooSmall = 3,
        LowTexture = 4,
        Ambiguous = 5,
        CacheBudgetExceeded = 6,
    };

    inline const char* censusFallbackReasonName(CensusFallbackReason reason) {
        switch (reason) {
            case CensusFallbackReason::None: return "none";
            case CensusFallbackReason::Disabled: return "disabled";
            case CensusFallbackReason::InvalidRoi: return "invalid_roi";
            case CensusFallbackReason::TemplateTooSmall: return "template_too_small";
            case CensusFallbackReason::LowTexture: return "low_texture";
            case CensusFallbackReason::Ambiguous: return "ambiguous";
            case CensusFallbackReason::CacheBudgetExceeded: return "cache_budget_exceeded";
        }
        return "unknown";
    }

    enum class CensusStage : uint8_t {
        None = 0,
        CoarseL4 = 1,
        MidL2 = 2,
        FineL1 = 3,
    };

    struct CensusConfig {
        bool enabled = false;  // Explicitly opt-in, default off.
        int minTemplateDim = 16;
        uint8_t coarseGradThreshold = 10;
        uint8_t midGradThreshold = 8;
        uint8_t fineGradThreshold = 8;
        uint32_t minCoarseActiveBits = 20;
        uint32_t minFineActiveBits = 48;
        float coarseMaxError = 0.45f;
        float midMaxError = 0.44f;
        int maxTopCoarseCandidates = 32;
        int maxTopMidCandidates = 8;
        float ambiguityMargin = 0.05f;
        float ambiguitySkipScore = 0.92f;
        int coarseSearchStride = 1;  // In L4 coordinates (1 => 4 px step in full-res space; guarantees <=2 px phase error)
        uint8_t minScreenGrad = 2;   // Deadband suppressing flat-region false positives
        size_t maxScreenCacheBytes = 6 * 1024 * 1024;
        size_t maxTemplateCacheBytes = 4 * 1024 * 1024;
    };

    struct CensusMatchResult {
        bool attempted = false;
        bool matched = false;
        bool fellBack = false;
        CensusFallbackReason fallbackReason = CensusFallbackReason::None;
        CensusStage deepestStage = CensusStage::None;
        int x = 0;
        int y = 0;
        int width = 0;
        int height = 0;
        float confidence = 0.0f;          // 1.0f - fineBestError
        float coarseBestError = 1.0f;
        float midBestError = 1.0f;
        float fineBestError = 1.0f;
        float runnerUpError = 1.0f;
        float candidateMargin = 1.0f;     // runnerUpError - fineBestError
        uint32_t coarseActiveBits = 0;
        uint32_t midActiveBits = 0;
        uint32_t fineActiveBits = 0;
        uint32_t coarsePositionsChecked = 0;
        uint32_t coarseCandidatesPassed = 0;
        uint32_t midPositionsChecked = 0;
        uint32_t finePositionsChecked = 0;
    };

    namespace census_detail {

        inline uint32_t popcount64(uint64_t v) noexcept {
#if defined(__GNUC__) || defined(__clang__)
            return static_cast<uint32_t>(__builtin_popcountll(v));
#else
            v = v - ((v >> 1) & 0x5555555555555555ULL);
            v = (v & 0x3333333333333333ULL) + ((v >> 2) & 0x3333333333333333ULL);
            return static_cast<uint32_t>((((v + (v >> 4)) & 0x0F0F0F0F0F0F0F0FULL) * 0x0101010101010101ULL) >> 56);
#endif
        }

        /**
         * Masked Hamming distance between two contiguous byte arrays using NEON vcntq_u8 on
         * ARM64 or hardware POPCNT on x86-64.
         */
        inline uint32_t maskedHammingBytes(
                const uint8_t* a,
                const uint8_t* b,
                const uint8_t* mask,
                size_t len) noexcept {
            uint32_t dist = 0;
            size_t i = 0;
#if MACRION_CENSUS_HAS_NEON
            uint64x2_t acc = vdupq_n_u64(0);
            for (; i + 16 <= len; i += 16) {
                uint8x16_t va = vld1q_u8(a + i);
                uint8x16_t vb = vld1q_u8(b + i);
                uint8x16_t vm = vld1q_u8(mask + i);
                uint8x16_t diff = vandq_u8(veorq_u8(va, vb), vm);
                uint8x16_t cnt = vcntq_u8(diff);
                acc = vpadalq_u32(acc, vpaddlq_u16(vpaddlq_u8(cnt)));
            }
            dist += static_cast<uint32_t>(vgetq_lane_u64(acc, 0) + vgetq_lane_u64(acc, 1));
#endif
            for (; i + 8 <= len; i += 8) {
                uint64_t wa, wb, wm;
                std::memcpy(&wa, a + i, 8);
                std::memcpy(&wb, b + i, 8);
                std::memcpy(&wm, mask + i, 8);
                dist += popcount64((wa ^ wb) & wm);
            }
            for (; i < len; ++i) {
                dist += popcount64(static_cast<uint64_t>((a[i] ^ b[i]) & mask[i]));
            }
            return dist;
        }

        /** Extract 64 contiguous horizontal bits starting at bit offset [bitX]. */
        inline uint64_t loadShiftedWord(const uint64_t* row, int wordsPerRow, int bitX) noexcept {
            const int wordIdx = bitX >> 6;
            const int shift = bitX & 63;
            const uint64_t lo = row[wordIdx];
            if (shift == 0) return lo;
            const uint64_t hi = (wordIdx + 1 < wordsPerRow) ? row[wordIdx + 1] : 0ULL;
            return (lo >> shift) | (hi << (64 - shift));
        }

        /** Branchless-bounds extraction when [row] has a padded trailing zero word. */
        inline uint64_t loadShiftedWordPadded(const uint64_t* row, int wordIdx, int shift) noexcept {
            const uint64_t lo = row[wordIdx];
            if (shift == 0) return lo;
            const uint64_t hi = row[wordIdx + 1];
            return (lo >> shift) | (hi << (64 - shift));
        }

        inline uint8_t rgbToLuma(uint8_t r, uint8_t g, uint8_t b) noexcept {
            return static_cast<uint8_t>((77u * r + 150u * g + 29u * b + 128u) >> 8);
        }

        /** Compute a single-channel luminance image from 1/3/4-channel row-strided input. */
        inline void convertToGray(
                const uint8_t* src,
                int width,
                int height,
                size_t srcStride,
                int channels,
                bool isBgrOrder,
                std::vector<uint8_t>& dst) {
            dst.resize(static_cast<size_t>(width) * height);
            for (int y = 0; y < height; ++y) {
                const uint8_t* sRow = src + static_cast<size_t>(y) * srcStride;
                uint8_t* dRow = dst.data() + static_cast<size_t>(y) * width;
                if (channels == 1) {
                    std::memcpy(dRow, sRow, static_cast<size_t>(width));
                } else if (channels == 3 || channels == 4) {
                    const int rIdx = isBgrOrder ? 2 : 0;
                    const int gIdx = 1;
                    const int bIdx = isBgrOrder ? 0 : 2;
                    for (int x = 0; x < width; ++x) {
                        const uint8_t* px = sRow + static_cast<size_t>(x) * channels;
                        dRow[x] = rgbToLuma(px[rIdx], px[gIdx], px[bIdx]);
                    }
                }
            }
        }

        /** Fast 2x2 box downsample of a single-channel image. */
        inline void downsample2x(
                const uint8_t* src,
                int srcW,
                int srcH,
                int& dstW,
                int& dstH,
                std::vector<uint8_t>& dst) {
            dstW = srcW / 2;
            dstH = srcH / 2;
            if (dstW <= 0 || dstH <= 0) {
                dst.clear();
                return;
            }
            dst.resize(static_cast<size_t>(dstW) * dstH);
            for (int y = 0; y < dstH; ++y) {
                const uint8_t* r0 = src + static_cast<size_t>(y * 2) * srcW;
                const uint8_t* r1 = r0 + srcW;
                uint8_t* out = dst.data() + static_cast<size_t>(y) * dstW;
                for (int x = 0; x < dstW; ++x) {
                    const int sx = x * 2;
                    const uint32_t sum = r0[sx] + r0[sx + 1] + r1[sx] + r1[sx + 1];
                    out[x] = static_cast<uint8_t>((sum + 2u) >> 2);
                }
            }
        }

        /** Fused direct 2x2 box downsample from 1/3/4-channel input to L2 gray (avoids L1 copy). */
        inline void convertAndDownsample2x(
                const uint8_t* src,
                int srcW,
                int srcH,
                size_t srcStride,
                int channels,
                bool isBgrOrder,
                int& dstW,
                int& dstH,
                std::vector<uint8_t>& dst) {
            dstW = srcW / 2;
            dstH = srcH / 2;
            if (dstW <= 0 || dstH <= 0) {
                dst.clear();
                return;
            }
            dst.resize(static_cast<size_t>(dstW) * dstH);
            if (channels == 1) {
                for (int y = 0; y < dstH; ++y) {
                    const uint8_t* r0 = src + static_cast<size_t>(y * 2) * srcStride;
                    const uint8_t* r1 = r0 + srcStride;
                    uint8_t* out = dst.data() + static_cast<size_t>(y) * dstW;
                    for (int x = 0; x < dstW; ++x) {
                        const int sx = x * 2;
                        out[x] = static_cast<uint8_t>((r0[sx] + r0[sx + 1] + r1[sx] + r1[sx + 1] + 2u) >> 2);
                    }
                }
                return;
            }
            const int rIdx = isBgrOrder ? 2 : 0;
            const int gIdx = 1;
            const int bIdx = isBgrOrder ? 0 : 2;
            for (int y = 0; y < dstH; ++y) {
                const uint8_t* r0 = src + static_cast<size_t>(y * 2) * srcStride;
                const uint8_t* r1 = r0 + srcStride;
                uint8_t* out = dst.data() + static_cast<size_t>(y) * dstW;
                for (int x = 0; x < dstW; ++x) {
                    const int sx = x * 2 * channels;
                    const uint32_t r = r0[sx + rIdx] + r0[sx + channels + rIdx] + r1[sx + rIdx] + r1[sx + channels + rIdx];
                    const uint32_t g = r0[sx + gIdx] + r0[sx + channels + gIdx] + r1[sx + gIdx] + r1[sx + channels + gIdx];
                    const uint32_t b = r0[sx + bIdx] + r0[sx + channels + bIdx] + r1[sx + bIdx] + r1[sx + channels + bIdx];
                    out[x] = static_cast<uint8_t>((77u * r + 150u * g + 29u * b + 512u) >> 10);
                }
            }
        }

        /**
         * Four-orientation bit-packed binary gradient planes (gx, gy, gd1, gd2).
         * Bit x of row[plane][y * wordsPerRow + (x >> 6)] is 1 iff the signed central
         * difference along that orientation is strictly positive.
         */
        struct BitPlanes4 {
            int width = 0;
            int height = 0;
            int wordsPerRow = 0;  // Includes 1 trailing zero sentinel word for safe unbranched shift reads.
            std::vector<uint64_t> data; // Layout: [plane * height * wordsPerRow + y * wordsPerRow + w]

            [[nodiscard]] size_t planeStride() const noexcept {
                return static_cast<size_t>(height) * wordsPerRow;
            }

            [[nodiscard]] const uint64_t* planeRow(int plane, int y) const noexcept {
                return data.data() + static_cast<size_t>(plane) * planeStride() + static_cast<size_t>(y) * wordsPerRow;
            }

            [[nodiscard]] uint64_t* planeRowMut(int plane, int y) noexcept {
                return data.data() + static_cast<size_t>(plane) * planeStride() + static_cast<size_t>(y) * wordsPerRow;
            }

            [[nodiscard]] size_t byteSize() const noexcept {
                return data.size() * sizeof(uint64_t);
            }
        };

        /** Compact sparse active word used for branch-and-bound coarse template scan. */
        struct SparseMaskWord {
            uint8_t plane = 0;
            uint16_t row = 0;
            uint16_t wordCol = 0;
            uint16_t weight = 0;  // popcount(mask)
            uint64_t bits = 0;
            uint64_t mask = 0;
        };

        /**
         * Build 4-orientation binary gradient bit-planes (and optional active mask planes)
         * from a single-channel luminance image.
         * Border pixels (x=0, x=w-1, y=0, y=h-1) stay 0 in both bits and mask.
         */
        inline void buildBitPlanes4(
                const uint8_t* gray,
                int w,
                int h,
                size_t grayStride,
                uint8_t gradThreshold,
                BitPlanes4& outBits,
                BitPlanes4* outMask,
                uint32_t* outActiveCount) {
            outBits.width = w;
            outBits.height = h;
            outBits.wordsPerRow = (w + 63) / 64 + 1;  // +1 trailing zero sentinel word
            outBits.data.assign(static_cast<size_t>(4) * h * outBits.wordsPerRow, 0ULL);

            if (outMask) {
                outMask->width = w;
                outMask->height = h;
                outMask->wordsPerRow = outBits.wordsPerRow;
                outMask->data.assign(outBits.data.size(), 0ULL);
            }

            uint32_t active = 0;
            const int thr = static_cast<int>(gradThreshold);

            for (int y = 1; y < h - 1; ++y) {
                const uint8_t* rUp = gray + static_cast<size_t>(y - 1) * grayStride;
                const uint8_t* rMid = rUp + grayStride;
                const uint8_t* rDn = rMid + grayStride;

                uint64_t* b0 = outBits.planeRowMut(0, y);
                uint64_t* b1 = outBits.planeRowMut(1, y);
                uint64_t* b2 = outBits.planeRowMut(2, y);
                uint64_t* b3 = outBits.planeRowMut(3, y);

                uint64_t* m0 = outMask ? outMask->planeRowMut(0, y) : nullptr;
                uint64_t* m1 = outMask ? outMask->planeRowMut(1, y) : nullptr;
                uint64_t* m2 = outMask ? outMask->planeRowMut(2, y) : nullptr;
                uint64_t* m3 = outMask ? outMask->planeRowMut(3, y) : nullptr;

                for (int x = 1; x < w - 1; ++x) {
                    const int wi = x >> 6;
                    const uint64_t bit = 1ULL << (x & 63);

                    const int gx = static_cast<int>(rMid[x + 1]) - static_cast<int>(rMid[x - 1]);
                    const int gy = static_cast<int>(rDn[x]) - static_cast<int>(rUp[x]);
                    const int gd1 = static_cast<int>(rDn[x + 1]) - static_cast<int>(rUp[x - 1]);
                    const int gd2 = static_cast<int>(rDn[x - 1]) - static_cast<int>(rUp[x + 1]);

                    if (gx > 0) b0[wi] |= bit;
                    if (gy > 0) b1[wi] |= bit;
                    if (gd1 > 0) b2[wi] |= bit;
                    if (gd2 > 0) b3[wi] |= bit;

                    if (outMask) {
                        if (gx >= thr || gx <= -thr) { m0[wi] |= bit; ++active; }
                        if (gy >= thr || gy <= -thr) { m1[wi] |= bit; ++active; }
                        if (gd1 >= thr || gd1 <= -thr) { m2[wi] |= bit; ++active; }
                        if (gd2 >= thr || gd2 <= -thr) { m3[wi] |= bit; ++active; }
                    }
                }
            }

            if (outActiveCount) *outActiveCount = active;
        }

        /**
         * Compare a template's masked binary gradient descriptors directly against a screen
         * luminance buffer inside a tiny window around (screenX, screenY).
         * Avoids building full-screen L1 bit-planes while evaluating exact 1-pixel alignment.
         *
         * A masked template bit agrees iff the screen gradient has the same sign AND magnitude
         * >= [minScreenGrad], preventing flat/smooth screen regions from matching negative bits.
         */
        inline uint32_t evaluateDirectL1At(
                const uint8_t* screenGray,
                int screenW,
                int screenH,
                size_t screenStride,
                int sx,
                int sy,
                const std::vector<uint16_t>& sampleOffsetsX,
                const std::vector<uint16_t>& sampleOffsetsY,
                const std::vector<uint8_t>& sampleBits,
                const std::vector<uint8_t>& sampleMask,
                int minScreenGrad,
                uint32_t maxAllowedErrors) noexcept {
            const size_t n = sampleBits.size();
            uint32_t err = 0;
            for (size_t i = 0; i < n; ++i) {
                const int px = sx + sampleOffsetsX[i];
                const int py = sy + sampleOffsetsY[i];
                if (px <= 0 || py <= 0 || px >= screenW - 1 || py >= screenH - 1) {
                    err += popcount64(sampleMask[i]);
                    if (err > maxAllowedErrors) return err;
                    continue;
                }
                const uint8_t* rUp = screenGray + static_cast<size_t>(py - 1) * screenStride;
                const uint8_t* rMid = rUp + screenStride;
                const uint8_t* rDn = rMid + screenStride;

                const int gx = static_cast<int>(rMid[px + 1]) - static_cast<int>(rMid[px - 1]);
                const int gy = static_cast<int>(rDn[px]) - static_cast<int>(rUp[px]);
                const int gd1 = static_cast<int>(rDn[px + 1]) - static_cast<int>(rUp[px - 1]);
                const int gd2 = static_cast<int>(rDn[px - 1]) - static_cast<int>(rUp[px + 1]);

                uint8_t sBits = 0;
                uint8_t sAct = 0;
                if (gx >= minScreenGrad) { sBits |= 1u; sAct |= 1u; } else if (gx <= -minScreenGrad) { sAct |= 1u; }
                if (gy >= minScreenGrad) { sBits |= 2u; sAct |= 2u; } else if (gy <= -minScreenGrad) { sAct |= 2u; }
                if (gd1 >= minScreenGrad) { sBits |= 4u; sAct |= 4u; } else if (gd1 <= -minScreenGrad) { sAct |= 4u; }
                if (gd2 >= minScreenGrad) { sBits |= 8u; sAct |= 8u; } else if (gd2 <= -minScreenGrad) { sAct |= 8u; }

                const uint8_t mismatch = static_cast<uint8_t>(((sBits ^ sampleBits[i]) | ~sAct) & sampleMask[i]);
                err += popcount64(mismatch);
                if (err > maxAllowedErrors) return err;
            }
            return err;
        }

        /** Compact precomputed bit-packed template descriptor for a single (w, h). */
        struct PreparedCensusTemplate {
            int width = 0;
            int height = 0;
            int w2 = 0, h2 = 0;
            int w4 = 0, h4 = 0;
            uint32_t coarseActiveBits = 0;
            uint32_t midActiveBits = 0;
            uint32_t fineActiveBits = 0;
            bool lowTexture = false;
            bool tooSmall = false;
            size_t byteSize = 0;

            std::vector<SparseMaskWord> coarseSparse;  // Sorted descending by weight for fast abort
            std::vector<SparseMaskWord> midSparse;

            // Fine L1 sparse active pixels (subsampled/full, deterministic stride so cache stays tiny)
            std::vector<uint16_t> fineX;
            std::vector<uint16_t> fineY;
            std::vector<uint8_t> fineBits;
            std::vector<uint8_t> fineMask;
        };

        /**
         * Build a compact [PreparedCensusTemplate] from a 1/3/4-channel condition image.
         */
        inline PreparedCensusTemplate prepareTemplate(
                const uint8_t* src,
                int width,
                int height,
                size_t srcStride,
                int channels,
                bool isBgrOrder,
                const CensusConfig& config) {
            PreparedCensusTemplate tmpl;
            tmpl.width = width;
            tmpl.height = height;

            if (width < config.minTemplateDim || height < config.minTemplateDim ||
                width < 16 || height < 16 || !src ||
                (channels != 1 && channels != 3 && channels != 4)) {
                tmpl.tooSmall = true;
                tmpl.byteSize = sizeof(PreparedCensusTemplate);
                return tmpl;
            }

            std::vector<uint8_t> g1;
            convertToGray(src, width, height, srcStride, channels, isBgrOrder, g1);

            std::vector<uint8_t> g2, g4;
            downsample2x(g1.data(), width, height, tmpl.w2, tmpl.h2, g2);
            downsample2x(g2.data(), tmpl.w2, tmpl.h2, tmpl.w4, tmpl.h4, g4);

            // Build L4 sparse masked words (if large enough)
            if (tmpl.w4 >= 4 && tmpl.h4 >= 4) {
                BitPlanes4 b4, m4;
                buildBitPlanes4(g4.data(), tmpl.w4, tmpl.h4, static_cast<size_t>(tmpl.w4),
                                config.coarseGradThreshold, b4, &m4, &tmpl.coarseActiveBits);
                for (int p = 0; p < 4; ++p) {
                    for (int y = 1; y < tmpl.h4 - 1; ++y) {
                        const uint64_t* br = b4.planeRow(p, y);
                        const uint64_t* mr = m4.planeRow(p, y);
                        for (int wi = 0; wi < b4.wordsPerRow; ++wi) {
                            const uint32_t w = popcount64(mr[wi]);
                            if (w > 0) {
                                tmpl.coarseSparse.push_back(SparseMaskWord{
                                    static_cast<uint8_t>(p),
                                    static_cast<uint16_t>(y),
                                    static_cast<uint16_t>(wi),
                                    static_cast<uint16_t>(w),
                                    br[wi],
                                    mr[wi]
                                });
                            }
                        }
                    }
                }
                std::sort(tmpl.coarseSparse.begin(), tmpl.coarseSparse.end(),
                          [](const SparseMaskWord& a, const SparseMaskWord& b) {
                              return a.weight > b.weight;
                          });
            }

            // Build L2 sparse masked words
            if (tmpl.w2 >= 4 && tmpl.h2 >= 4) {
                BitPlanes4 b2, m2;
                buildBitPlanes4(g2.data(), tmpl.w2, tmpl.h2, static_cast<size_t>(tmpl.w2),
                                config.midGradThreshold, b2, &m2, &tmpl.midActiveBits);
                for (int p = 0; p < 4; ++p) {
                    for (int y = 1; y < tmpl.h2 - 1; ++y) {
                        const uint64_t* br = b2.planeRow(p, y);
                        const uint64_t* mr = m2.planeRow(p, y);
                        for (int wi = 0; wi < b2.wordsPerRow; ++wi) {
                            const uint32_t w = popcount64(mr[wi]);
                            if (w > 0) {
                                tmpl.midSparse.push_back(SparseMaskWord{
                                    static_cast<uint8_t>(p),
                                    static_cast<uint16_t>(y),
                                    static_cast<uint16_t>(wi),
                                    static_cast<uint16_t>(w),
                                    br[wi],
                                    mr[wi]
                                });
                            }
                        }
                    }
                }
                std::sort(tmpl.midSparse.begin(), tmpl.midSparse.end(),
                          [](const SparseMaskWord& a, const SparseMaskWord& b) {
                              return a.weight > b.weight;
                          });
            }

            // Build L1 fine active pixel list (stride 2 on large templates keeps verification O(1) bounded!)
            const int l1Stride = (static_cast<int64_t>(width) * height > 20000) ? 2 : 1;
            const int fThr = static_cast<int>(config.fineGradThreshold);
            tmpl.fineActiveBits = 0;
            for (int y = 1; y < height - 1; y += l1Stride) {
                const uint8_t* rUp = g1.data() + static_cast<size_t>(y - 1) * width;
                const uint8_t* rMid = rUp + width;
                const uint8_t* rDn = rMid + width;
                for (int x = 1; x < width - 1; x += l1Stride) {
                    const int gx = static_cast<int>(rMid[x + 1]) - static_cast<int>(rMid[x - 1]);
                    const int gy = static_cast<int>(rDn[x]) - static_cast<int>(rUp[x]);
                    const int gd1 = static_cast<int>(rDn[x + 1]) - static_cast<int>(rUp[x - 1]);
                    const int gd2 = static_cast<int>(rDn[x - 1]) - static_cast<int>(rUp[x + 1]);

                    uint8_t bits = 0;
                    uint8_t mask = 0;
                    if (gx >= fThr || gx <= -fThr) { mask |= 1u; if (gx > 0) bits |= 1u; }
                    if (gy >= fThr || gy <= -fThr) { mask |= 2u; if (gy > 0) bits |= 2u; }
                    if (gd1 >= fThr || gd1 <= -fThr) { mask |= 4u; if (gd1 > 0) bits |= 4u; }
                    if (gd2 >= fThr || gd2 <= -fThr) { mask |= 8u; if (gd2 > 0) bits |= 8u; }

                    if (mask != 0) {
                        tmpl.fineX.push_back(static_cast<uint16_t>(x));
                        tmpl.fineY.push_back(static_cast<uint16_t>(y));
                        tmpl.fineBits.push_back(bits);
                        tmpl.fineMask.push_back(mask);
                        tmpl.fineActiveBits += popcount64(mask);
                    }
                }
            }

            // Cap fine verification samples deterministically at 2048 pixels (evenly strided) so
            // huge templates stay ultra-fast while remaining spatially representative.
            constexpr size_t kMaxFineSamples = 2048;
            if (tmpl.fineBits.size() > kMaxFineSamples) {
                std::vector<uint16_t> sx, sy;
                std::vector<uint8_t> sb, sm;
                sx.reserve(kMaxFineSamples);
                sy.reserve(kMaxFineSamples);
                sb.reserve(kMaxFineSamples);
                sm.reserve(kMaxFineSamples);
                uint32_t newActive = 0;
                const size_t total = tmpl.fineBits.size();
                for (size_t i = 0; i < kMaxFineSamples; ++i) {
                    const size_t idx = (i * total) / kMaxFineSamples;
                    sx.push_back(tmpl.fineX[idx]);
                    sy.push_back(tmpl.fineY[idx]);
                    sb.push_back(tmpl.fineBits[idx]);
                    sm.push_back(tmpl.fineMask[idx]);
                    newActive += popcount64(tmpl.fineMask[idx]);
                }
                tmpl.fineX.swap(sx);
                tmpl.fineY.swap(sy);
                tmpl.fineBits.swap(sb);
                tmpl.fineMask.swap(sm);
                tmpl.fineActiveBits = newActive;
            }

            if (tmpl.coarseActiveBits < config.minCoarseActiveBits ||
                tmpl.fineActiveBits < config.minFineActiveBits) {
                tmpl.lowTexture = true;
            }

            tmpl.byteSize = sizeof(PreparedCensusTemplate)
                    + tmpl.coarseSparse.size() * sizeof(SparseMaskWord)
                    + tmpl.midSparse.size() * sizeof(SparseMaskWord)
                    + tmpl.fineX.size() * (sizeof(uint16_t) * 2 + sizeof(uint8_t) * 2);
            return tmpl;
        }

        /**
         * Cached per-frame pyramid for a single screen capture.
         * Built once per frameId and amortized across all templates evaluated on that frame.
         */
        struct ScreenCensusPyramid {
            uint64_t frameId = 0;
            int width = 0;
            int height = 0;
            int w2 = 0, h2 = 0;
            int w4 = 0, h4 = 0;
            uint8_t cachedMinScreenGrad = 0;
            bool valid = false;
            size_t byteSize = 0;

            std::vector<uint8_t> g2;
            std::vector<uint8_t> g4;
            BitPlanes4 b4;
            BitPlanes4 a4;  // Screen active mask (|grad| >= minScreenGrad)
            BitPlanes4 b2;
            BitPlanes4 a2;
            bool b2Valid = false;

            void clear() {
                frameId = 0;
                width = height = w2 = h2 = w4 = h4 = 0;
                cachedMinScreenGrad = 0;
                valid = false;
                b2Valid = false;
                byteSize = 0;
                g2.clear();
                g4.clear();
                b4.data.clear();
                a4.data.clear();
                b2.data.clear();
                a2.data.clear();
            }

            bool build(
                    uint64_t newFrameId,
                    const uint8_t* src,
                    int srcW,
                    int srcH,
                    size_t srcStride,
                    int channels,
                    bool isBgrOrder,
                    size_t maxCacheBytes,
                    uint8_t minScreenGrad = 2) {
                if (maxCacheBytes == 0) {
                    clear();
                    return false;
                }
                if (valid && frameId == newFrameId && width == srcW && height == srcH &&
                    cachedMinScreenGrad == minScreenGrad && byteSize <= maxCacheBytes) {
                    return true;
                }
                clear();
                if (!src || srcW < 16 || srcH < 16 || (channels != 1 && channels != 3 && channels != 4)) return false;

                const int estW2 = srcW / 2;
                const int estH2 = srcH / 2;
                const int estW4 = estW2 / 2;
                const int estH4 = estH2 / 2;
                const size_t estBytes = static_cast<size_t>(estW2) * estH2
                        + static_cast<size_t>(estW4) * estH4
                        + static_cast<size_t>(2) * 4 * estH4 * ((estW4 + 63) / 64 + 1) * sizeof(uint64_t);
                if (estBytes > maxCacheBytes) {
                    return false;
                }

                convertAndDownsample2x(src, srcW, srcH, srcStride, channels, isBgrOrder, w2, h2, g2);
                downsample2x(g2.data(), w2, h2, w4, h4, g4);
                buildBitPlanes4(g4.data(), w4, h4, static_cast<size_t>(w4), minScreenGrad, b4, &a4, nullptr);

                frameId = newFrameId;
                width = srcW;
                height = srcH;
                cachedMinScreenGrad = minScreenGrad;
                valid = true;
                b2Valid = false;
                byteSize = estBytes;
                return true;
            }

            void ensureL2BitPlanes(size_t maxCacheBytes, uint8_t minScreenGrad = 2) {
                if (b2Valid || !valid || w2 < 4 || h2 < 4 || maxCacheBytes == 0) return;
                const size_t b2Bytes = static_cast<size_t>(2) * 4 * h2 * ((w2 + 63) / 64 + 1) * sizeof(uint64_t);
                if (b2Bytes > maxCacheBytes || byteSize > maxCacheBytes - b2Bytes) {
                    return;
                }
                buildBitPlanes4(g2.data(), w2, h2, static_cast<size_t>(w2), minScreenGrad, b2, &a2, nullptr);
                b2Valid = true;
                byteSize += b2Bytes;
            }
        };

        struct Candidate {
            int x = 0;  // In current level coords
            int y = 0;
            float error = 1.0f;
        };

        inline void insertTopK(std::vector<Candidate>& list, const Candidate& c, int k, int minSepX, int minSepY) {
            for (auto& existing : list) {
                if (std::abs(existing.x - c.x) <= minSepX && std::abs(existing.y - c.y) <= minSepY) {
                    if (c.error < existing.error) {
                        existing = c;
                    }
                    return;
                }
            }
            if (static_cast<int>(list.size()) < k) {
                list.push_back(c);
                return;
            }
            int worstIdx = 0;
            for (int i = 1; i < static_cast<int>(list.size()); ++i) {
                if (list[i].error > list[worstIdx].error) worstIdx = i;
            }
            if (c.error < list[worstIdx].error) {
                list[worstIdx] = c;
            }
        }

        /**
         * Run the 3-stage coarse-to-fine masked Hamming search inside [roiX, roiY, roiW, roiH].
         * [screenGray1x] is optional; if null, L1 verification converts only the tiny candidate patches.
         */
        inline CensusMatchResult match(
                ScreenCensusPyramid& pyramid,
                const PreparedCensusTemplate& tmpl,
                const uint8_t* screenSrc,
                size_t screenStride,
                int screenChannels,
                bool isBgrOrder,
                int roiX,
                int roiY,
                int roiW,
                int roiH,
                int threshold,
                const CensusConfig& config,
                const uint8_t* screenGray1x = nullptr,
                size_t screenGray1xStride = 0) {
            CensusMatchResult res;
            res.width = tmpl.width;
            res.height = tmpl.height;
            res.coarseActiveBits = tmpl.coarseActiveBits;
            res.midActiveBits = tmpl.midActiveBits;
            res.fineActiveBits = tmpl.fineActiveBits;

            if (!config.enabled) {
                res.fellBack = true;
                res.fallbackReason = CensusFallbackReason::Disabled;
                return res;
            }
            if (!pyramid.valid) {
                res.fellBack = true;
                res.fallbackReason = CensusFallbackReason::CacheBudgetExceeded;
                return res;
            }
            if (roiX < 0 || roiY < 0 || roiW <= 0 || roiH <= 0 ||
                roiW > pyramid.width || roiH > pyramid.height ||
                roiX > pyramid.width - roiW || roiY > pyramid.height - roiH ||
                roiW < tmpl.width || roiH < tmpl.height) {
                res.fellBack = true;
                res.fallbackReason = CensusFallbackReason::InvalidRoi;
                return res;
            }
            if (tmpl.tooSmall) {
                res.fellBack = true;
                res.fallbackReason = CensusFallbackReason::TemplateTooSmall;
                return res;
            }
            if (tmpl.lowTexture || tmpl.coarseSparse.empty() || tmpl.fineBits.empty()) {
                res.fellBack = true;
                res.fallbackReason = CensusFallbackReason::LowTexture;
                return res;
            }

            res.attempted = true;
            const int clampedThreshold = std::clamp(threshold, 1, 99);
            const float maxFineError = static_cast<float>(clampedThreshold) / 100.0f;

            // --- Stage 1: Coarse L4 scan with branch-and-bound early abort ---
            const int maxX4 = std::min((roiX + roiW - tmpl.width) / 4, pyramid.w4 - tmpl.w4);
            const int maxY4 = std::min((roiY + roiH - tmpl.height) / 4, pyramid.h4 - tmpl.h4);
            const int minX4 = std::max(roiX / 4, 0);
            const int minY4 = std::max(roiY / 4, 0);

            std::vector<Candidate> coarseTop;
            coarseTop.reserve(static_cast<size_t>(config.maxTopCoarseCandidates));

            const float effectiveCoarseMaxErr = std::max(config.coarseMaxError, maxFineError + 0.18f);
            const uint32_t coarseAbort = static_cast<uint32_t>(
                    std::ceil(effectiveCoarseMaxErr * static_cast<float>(tmpl.coarseActiveBits)));
            const int stride4 = (tmpl.w4 >= 12 && tmpl.h4 >= 12) ? std::max(1, config.coarseSearchStride) : 1;
            const int nmsX4 = std::max(2, tmpl.w4 / 4);
            const int nmsY4 = std::max(2, tmpl.h4 / 4);

            const auto& cWords = tmpl.coarseSparse;
            const size_t cCount = cWords.size();

            if (minX4 <= maxX4 && minY4 <= maxY4) {
                res.deepestStage = CensusStage::CoarseL4;
                const uint64_t* b4Base = pyramid.b4.data.data();
                const uint64_t* a4Base = pyramid.a4.data.data();
                const size_t b4PlaneStride = pyramid.b4.planeStride();
                const int b4Wpr = pyramid.b4.wordsPerRow;

                // Precompute flattened base offsets so the hot (x4, y4) scan avoids per-word multiplies.
                struct PreparedOffsetWord {
                    size_t baseOffset;
                    uint16_t wordCol;
                    uint64_t bits;
                    uint64_t mask;
                };
                std::vector<PreparedOffsetWord> cPlan;
                cPlan.reserve(cCount);
                for (size_t i = 0; i < cCount; ++i) {
                    const SparseMaskWord& sw = cWords[i];
                    cPlan.push_back(PreparedOffsetWord{
                        static_cast<size_t>(sw.plane) * b4PlaneStride + static_cast<size_t>(sw.row) * b4Wpr,
                        sw.wordCol,
                        sw.bits,
                        sw.mask
                    });
                }

                // Spatially interleaved quick prefilter (first ~16 words across orientations/rows):
                // rejects flat/clutter background positions in a few POPCNTs before scanning all words.
                // Pick up to 12 words spread evenly across the sorted list so a localized overlay
                // covering one corner cannot cause a false prefilter rejection.
                constexpr size_t kMaxPreWords = 12;
                std::vector<PreparedOffsetWord> prePlan;
                uint32_t preActive = 0;
                if (cCount > kMaxPreWords) {
                    prePlan.reserve(kMaxPreWords);
                    for (size_t k = 0; k < kMaxPreWords; ++k) {
                        const size_t idx = (k * cCount) / kMaxPreWords;
                        prePlan.push_back(cPlan[idx]);
                        preActive += popcount64(cPlan[idx].mask);
                    }
                }
                const size_t preCount = prePlan.size();
                const uint32_t preAbort = preActive > 0
                        ? static_cast<uint32_t>(std::ceil(std::min(0.80f, effectiveCoarseMaxErr + 0.25f) * static_cast<float>(preActive)))
                        : 0u;

                for (int y4 = minY4; y4 <= maxY4; y4 += stride4) {
                    const size_t yOff = static_cast<size_t>(y4) * b4Wpr;
                    for (int x4 = minX4; x4 <= maxX4; x4 += stride4) {
                        ++res.coarsePositionsChecked;
                        const int baseWordIdx = x4 >> 6;
                        const int shift = x4 & 63;

                        if (preCount > 0) {
                            uint32_t pe = 0;
                            for (size_t k = 0; k < preCount; ++k) {
                                const PreparedOffsetWord& pw = prePlan[k];
                                const size_t offset = pw.baseOffset + yOff;
                                const int wi = baseWordIdx + static_cast<int>(pw.wordCol);
                                const uint64_t sWord = loadShiftedWordPadded(b4Base + offset, wi, shift);
                                const uint64_t sAct = loadShiftedWordPadded(a4Base + offset, wi, shift);
                                pe += popcount64(((sWord ^ pw.bits) | ~sAct) & pw.mask);
                                if (pe > preAbort) goto next_pos;
                            }
                        }

                        {
                            uint32_t err = 0;
                            for (size_t i = 0; i < cCount; ++i) {
                                const PreparedOffsetWord& pw = cPlan[i];
                                const size_t offset = pw.baseOffset + yOff;
                                const int wi = baseWordIdx + static_cast<int>(pw.wordCol);
                                const uint64_t sWord = loadShiftedWordPadded(b4Base + offset, wi, shift);
                                const uint64_t sAct = loadShiftedWordPadded(a4Base + offset, wi, shift);
                                err += popcount64(((sWord ^ pw.bits) | ~sAct) & pw.mask);
                                if (err > coarseAbort) break;
                            }
                            if (err <= coarseAbort) {
                                ++res.coarseCandidatesPassed;
                                const float ferr = static_cast<float>(err) / static_cast<float>(tmpl.coarseActiveBits);
                                if (ferr < res.coarseBestError) res.coarseBestError = ferr;
                                insertTopK(coarseTop, Candidate{x4, y4, ferr}, config.maxTopCoarseCandidates, nmsX4, nmsY4);
                            }
                        }
                    next_pos:;
                    }
                }
            }

            if (coarseTop.empty()) {
                // No coarse candidate survived — clean reject (not a fallback).
                res.matched = false;
                res.confidence = std::max(0.0f, 1.0f - res.coarseBestError);
                return res;
            }

            std::sort(coarseTop.begin(), coarseTop.end(),
                      [](const Candidate& a, const Candidate& b) { return a.error < b.error; });

            // --- Stage 2: Mid L2 refinement around top-K coarse peaks ---
            std::vector<Candidate> midTop;
            midTop.reserve(static_cast<size_t>(config.maxTopMidCandidates));
            const int maxX2 = std::min((roiX + roiW - tmpl.width) / 2, pyramid.w2 - tmpl.w2);
            const int maxY2 = std::min((roiY + roiH - tmpl.height) / 2, pyramid.h2 - tmpl.h2);
            const int minX2 = std::max(roiX / 2, 0);
            const int minY2 = std::max(roiY / 2, 0);
            const int rad2 = stride4 * 2; // ±2 cells for stride 1, ±4 cells for stride 2

            const bool useL2Planes = !tmpl.midSparse.empty() && tmpl.midActiveBits > 0;
            if (useL2Planes) {
                pyramid.ensureL2BitPlanes(config.maxScreenCacheBytes, config.minScreenGrad);
            }

            if (useL2Planes && pyramid.b2Valid) {
                res.deepestStage = CensusStage::MidL2;
                const float effectiveMidMaxErr = std::max(config.midMaxError, maxFineError + 0.14f);
                const uint32_t midAbort = static_cast<uint32_t>(
                        std::ceil(effectiveMidMaxErr * static_cast<float>(tmpl.midActiveBits)));
                const uint64_t* b2Base = pyramid.b2.data.data();
                const uint64_t* a2Base = pyramid.a2.data.data();
                const size_t b2PlaneStride = pyramid.b2.planeStride();
                const int b2Wpr = pyramid.b2.wordsPerRow;
                const auto& mWords = tmpl.midSparse;
                const size_t mCount = mWords.size();
                const int nmsX2 = std::max(4, tmpl.w2 / 3);
                const int nmsY2 = std::max(4, tmpl.h2 / 3);

                for (const Candidate& c : coarseTop) {
                    const int cx2 = c.x * 2;
                    const int cy2 = c.y * 2;
                    const int yStart = std::max(minY2, cy2 - rad2);
                    const int yEnd = std::min(maxY2, cy2 + rad2);
                    const int xStart = std::max(minX2, cx2 - rad2);
                    const int xEnd = std::min(maxX2, cx2 + rad2);

                    for (int y2 = yStart; y2 <= yEnd; ++y2) {
                        for (int x2 = xStart; x2 <= xEnd; ++x2) {
                            ++res.midPositionsChecked;
                            uint32_t err = 0;
                            for (size_t i = 0; i < mCount; ++i) {
                                const SparseMaskWord& sw = mWords[i];
                                const size_t offset = static_cast<size_t>(sw.plane) * b2PlaneStride
                                        + static_cast<size_t>(y2 + sw.row) * b2Wpr;
                                const int bitX = x2 + static_cast<int>(sw.wordCol) * 64;
                                const uint64_t sWord = loadShiftedWord(b2Base + offset, b2Wpr, bitX);
                                const uint64_t sAct = loadShiftedWord(a2Base + offset, b2Wpr, bitX);
                                err += popcount64(((sWord ^ sw.bits) | ~sAct) & sw.mask);
                                if (err > midAbort) break;
                            }
                            if (err <= midAbort) {
                                const float ferr = static_cast<float>(err) / static_cast<float>(tmpl.midActiveBits);
                                if (ferr < res.midBestError) res.midBestError = ferr;
                                insertTopK(midTop, Candidate{x2, y2, ferr}, config.maxTopMidCandidates, nmsX2, nmsY2);
                            }
                        }
                    }
                }
            } else {
                // Skip L2 bit-planes if cache budget prevented allocation; promote coarse peaks directly.
                for (size_t i = 0; i < coarseTop.size() && i < static_cast<size_t>(config.maxTopMidCandidates); ++i) {
                    midTop.push_back(Candidate{coarseTop[i].x * 2, coarseTop[i].y * 2, coarseTop[i].error});
                }
            }

            if (midTop.empty()) {
                res.matched = false;
                res.confidence = std::max(0.0f, 1.0f - res.midBestError);
                return res;
            }

            std::sort(midTop.begin(), midTop.end(),
                      [](const Candidate& a, const Candidate& b) { return a.error < b.error; });

            // --- Stage 3: Full-resolution L1 localized verification (±2 px radius) ---
            res.deepestStage = CensusStage::FineL1;
            const int fineRad = pyramid.b2Valid ? 2 : (stride4 * 4);
            const int maxX1 = roiX + roiW - tmpl.width;
            const int maxY1 = roiY + roiH - tmpl.height;
            const uint32_t fineAbort = static_cast<uint32_t>(
                    std::ceil((maxFineError + 0.15f) * static_cast<float>(tmpl.fineActiveBits)));

            std::vector<uint8_t> patchGray;
            std::vector<Candidate> finePeaks;
            const int sepX = std::max(8, tmpl.width / 2);
            const int sepY = std::max(8, tmpl.height / 2);

            for (const Candidate& c : midTop) {
                const int cx1 = c.x * 2;
                const int cy1 = c.y * 2;
                const int xStart = std::max(roiX, cx1 - fineRad);
                const int xEnd = std::min(maxX1, cx1 + fineRad);
                const int yStart = std::max(roiY, cy1 - fineRad);
                const int yEnd = std::min(maxY1, cy1 + fineRad);
                if (xStart > xEnd || yStart > yEnd) continue;

                const uint8_t* gPtr = screenGray1x;
                size_t gStride = screenGray1xStride;
                int gOffX = 0;
                int gOffY = 0;
                int gW = pyramid.width;
                int gH = pyramid.height;

                if (!gPtr) {
                    const int px0 = std::max(0, xStart - 1);
                    const int py0 = std::max(0, yStart - 1);
                    const int px1 = std::min(pyramid.width, xEnd + tmpl.width + 1);
                    const int py1 = std::min(pyramid.height, yEnd + tmpl.height + 1);
                    const int pw = px1 - px0;
                    const int ph = py1 - py0;
                    const uint8_t* patchSrc = screenSrc
                            + static_cast<size_t>(py0) * screenStride
                            + static_cast<size_t>(px0) * screenChannels;
                    convertToGray(patchSrc, pw, ph, screenStride, screenChannels, isBgrOrder, patchGray);
                    gPtr = patchGray.data();
                    gStride = static_cast<size_t>(pw);
                    gOffX = px0;
                    gOffY = py0;
                    gW = pw;
                    gH = ph;
                }

                Candidate localBest{cx1, cy1, 1.0f};
                for (int y1 = yStart; y1 <= yEnd; ++y1) {
                    for (int x1 = xStart; x1 <= xEnd; ++x1) {
                        ++res.finePositionsChecked;
                        const uint32_t err = evaluateDirectL1At(
                                gPtr, gW, gH, gStride,
                                x1 - gOffX, y1 - gOffY,
                                tmpl.fineX, tmpl.fineY, tmpl.fineBits, tmpl.fineMask,
                                static_cast<int>(config.minScreenGrad),
                                fineAbort);
                        const float ferr = static_cast<float>(err) / static_cast<float>(tmpl.fineActiveBits);
                        if (ferr < localBest.error) {
                            localBest = Candidate{x1, y1, ferr};
                        }
                    }
                }
                insertTopK(finePeaks, localBest, 4, sepX, sepY);
            }

            if (finePeaks.empty()) {
                res.matched = false;
                res.confidence = 0.0f;
                return res;
            }

            std::sort(finePeaks.begin(), finePeaks.end(),
                      [](const Candidate& a, const Candidate& b) { return a.error < b.error; });

            const Candidate& best = finePeaks[0];
            res.x = best.x;
            res.y = best.y;
            res.fineBestError = best.error;
            res.confidence = std::clamp(1.0f - best.error, 0.0f, 1.0f);
            if (finePeaks.size() >= 2) {
                res.runnerUpError = finePeaks[1].error;
                res.candidateMargin = finePeaks[1].error - best.error;
            } else {
                res.runnerUpError = 1.0f;
                res.candidateMargin = 1.0f - best.error;
            }

            // Ambiguity gate: if score is not decisively high and another well-separated peak is
            // nearly tied, explicitly fall back to the original engine rather than guessing.
            if (res.fineBestError <= maxFineError &&
                res.confidence < config.ambiguitySkipScore &&
                finePeaks.size() >= 2 &&
                res.candidateMargin < config.ambiguityMargin) {
                res.fellBack = true;
                res.fallbackReason = CensusFallbackReason::Ambiguous;
                res.matched = false;
                return res;
            }

            res.matched = (res.fineBestError <= maxFineError);
            return res;
        }

    } // namespace census_detail

} // namespace smartautoclicker

#endif // MACRION_CENSUS_GRADIENT_MATCHER_HPP
