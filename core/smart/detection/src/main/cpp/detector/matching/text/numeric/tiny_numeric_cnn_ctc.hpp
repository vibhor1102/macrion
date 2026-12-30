/* SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef MACRION_TINY_NUMERIC_CNN_CTC_HPP
#define MACRION_TINY_NUMERIC_CNN_CTC_HPP

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <fstream>
#include <string>
#include <vector>

namespace smartautoclicker::tiny_numeric {

constexpr int kTargetHeight = 32;
constexpr int kMinWidth = 16;
constexpr int kMaxWidth = 256;
constexpr int kNumClasses = 16;
constexpr int kBlankClass = 0;
constexpr int kNonNumClass = 15;
constexpr uint32_t kModelVersion = 1;
constexpr uint32_t kDtypeFp32 = 0;
constexpr uint32_t kDtypeInt8PerCh = 1;

// Approximate numeric fast-path contract:
// - Default-off. Caller MUST gate on an explicit opt-in flag.
// - Never replaces exact DBNet+SVTR for unknown, low-confidence, mixed, or non-numeric crops.
// - Any rejection MUST fall back to the full exact recognizer pipeline.
struct DecodeConfig {
    float minStdDev = 0.045f;        // Flat / blank crop guard (on [0, 1] luma)
    float minMeanConfidence = 0.88f; // Mean emitted-char softmax probability
    float minCharConfidence = 0.72f; // Minimum single emitted-char softmax probability
    float minCharMargin = 0.40f;     // Minimum (top1 - top2) probability margin
    float maxNonNumProb = 0.12f;     // Reject if ANY timestep assigns > this to NON_NUM
    int maxChars = 16;               // Reject overly long decoded sequences
    int maxAspectRatio = 12;         // Reject ultra-wide banners / multi-word lines
    float minAspectRatio = 0.35f;    // Reject vertical strips
};

enum class RejectReason : uint8_t {
    kAccepted = 0,
    kModelNotLoaded,
    kInvalidCrop,
    kAspectRatio,
    kFlatOrBlank,
    kEmptySequence,
    kNonNumericDetected,
    kLowMeanConfidence,
    kLowCharConfidence,
    kLowCharMargin,
    kTooManyChars,
};

struct Result {
    bool accepted = false;
    RejectReason reason = RejectReason::kModelNotLoaded;
    std::string text;
    float meanConfidence = 0.0f;
    float minCharConfidence = 0.0f;
    float minCharMargin = 0.0f;
    float maxNonNumProb = 0.0f;
    int timesteps = 0;
};

inline char classToChar(int cls) {
    if (cls >= 1 && cls <= 10) return static_cast<char>('0' + (cls - 1));
    if (cls == 11) return '-';
    if (cls == 12) return '+';
    if (cls == 13) return '.';
    if (cls == 14) return ',';
    return '?';
}

inline const char* rejectReasonName(RejectReason r) {
    switch (r) {
        case RejectReason::kAccepted: return "accepted";
        case RejectReason::kModelNotLoaded: return "model_not_loaded";
        case RejectReason::kInvalidCrop: return "invalid_crop";
        case RejectReason::kAspectRatio: return "aspect_ratio";
        case RejectReason::kFlatOrBlank: return "flat_or_blank";
        case RejectReason::kEmptySequence: return "empty_sequence";
        case RejectReason::kNonNumericDetected: return "non_numeric_detected";
        case RejectReason::kLowMeanConfidence: return "low_mean_confidence";
        case RejectReason::kLowCharConfidence: return "low_char_confidence";
        case RejectReason::kLowCharMargin: return "low_char_margin";
        case RejectReason::kTooManyChars: return "too_many_chars";
    }
    return "unknown";
}

struct ConvWeights {
    int outCh = 0;
    int inCh = 0;   // For depthwise, set inCh = 1
    int kh = 0;
    int kw = 0;
    std::vector<float> w;  // Dequantized FP32 weights for fast SIMD-friendly inference
    std::vector<float> b;
};

// Fixed 12,728-parameter compact CNN-CTC architecture.
struct ModelSpec {
    // Index order in binary file:
    // 0: L1 conv (1->16, 3x3, s=2,2, p=1,1)
    // 1: L2 dw   (16, 3x3, s=2,1, p=1,1)
    // 2: L2 pw   (16->24, 1x1)
    // 3: L3 dw   (24, 3x3, s=2,1, p=1,1)
    // 4: L3 pw   (24->32, 1x1)
    // 5: L4 dw   (32, 3x3, s=2,2, p=1,1)
    // 6: L4 pw   (32->48, 1x1)
    // 7: L5 dw   (48, 2x3, s=1,1, p=0,1)
    // 8: L5 pw   (48->64, 1x1)
    // 9: L6 dw   (64, 1x5, s=1,1, p=0,2)
    // 10: L6 pw  (64->64, 1x1)
    // 11: Head   (64->16, 1x1)
    static constexpr int kNumLayers = 12;
    static constexpr std::array<std::array<int, 4>, kNumLayers> kShapes = {{
        {{16, 1, 3, 3}},
        {{16, 1, 3, 3}},
        {{24, 16, 1, 1}},
        {{24, 1, 3, 3}},
        {{32, 24, 1, 1}},
        {{32, 1, 3, 3}},
        {{48, 32, 1, 1}},
        {{48, 1, 2, 3}},
        {{64, 48, 1, 1}},
        {{64, 1, 1, 5}},
        {{64, 64, 1, 1}},
        {{16, 64, 1, 1}},
    }};

    static constexpr int totalParams() {
        int sum = 0;
        for (int i = 0; i < kNumLayers; ++i) {
            sum += kShapes[i][0] * kShapes[i][1] * kShapes[i][2] * kShapes[i][3] + kShapes[i][0];
        }
        return sum;
    }
};

class TinyNumericCnnCtc {
public:
    bool loadFromMemory(const uint8_t* data, size_t size) {
        loaded_ = false;
        dtype_ = kDtypeFp32;
        modelBytes_ = 0;
        if (!data || size < 16) return false;
        if (std::memcmp(data, "TNCT", 4) != 0) return false;

        uint32_t version = 0, dtype = 0, paramCount = 0;
        std::memcpy(&version, data + 4, 4);
        std::memcpy(&dtype, data + 8, 4);
        std::memcpy(&paramCount, data + 12, 4);
        if (version != kModelVersion) return false;
        if (dtype != kDtypeFp32 && dtype != kDtypeInt8PerCh) return false;
        if (paramCount != static_cast<uint32_t>(ModelSpec::totalParams())) return false;

        size_t off = 16;
        for (int li = 0; li < ModelSpec::kNumLayers; ++li) {
            const auto& sh = ModelSpec::kShapes[li];
            ConvWeights& cw = layers_[li];
            cw.outCh = sh[0];
            cw.inCh = sh[1];
            cw.kh = sh[2];
            cw.kw = sh[3];
            const size_t nW = static_cast<size_t>(cw.outCh) * cw.inCh * cw.kh * cw.kw;
            const size_t perOut = static_cast<size_t>(cw.inCh) * cw.kh * cw.kw;
            cw.w.resize(nW);
            cw.b.resize(cw.outCh);

            if (dtype == kDtypeFp32) {
                const size_t wBytes = nW * sizeof(float);
                const size_t bBytes = static_cast<size_t>(cw.outCh) * sizeof(float);
                if (off + wBytes + bBytes > size) return false;
                std::memcpy(cw.w.data(), data + off, wBytes);
                off += wBytes;
                std::memcpy(cw.b.data(), data + off, bBytes);
                off += bBytes;
            } else {
                const size_t sBytes = static_cast<size_t>(cw.outCh) * sizeof(float);
                const size_t wBytes = nW;
                const size_t bBytes = static_cast<size_t>(cw.outCh) * sizeof(float);
                if (off + sBytes + wBytes + bBytes > size) return false;
                std::vector<float> scales(cw.outCh);
                std::memcpy(scales.data(), data + off, sBytes);
                off += sBytes;
                const int8_t* q = reinterpret_cast<const int8_t*>(data + off);
                off += wBytes;
                for (int oc = 0; oc < cw.outCh; ++oc) {
                    const float sc = scales[oc];
                    if (!std::isfinite(sc) || sc < 0.0f) return false;
                    const size_t base = static_cast<size_t>(oc) * perOut;
                    for (size_t k = 0; k < perOut; ++k) {
                        cw.w[base + k] = static_cast<float>(q[base + k]) * sc;
                    }
                }
                std::memcpy(cw.b.data(), data + off, bBytes);
                off += bBytes;
            }
            for (float v : cw.w) {
                if (!std::isfinite(v)) return false;
            }
            for (float v : cw.b) {
                if (!std::isfinite(v)) return false;
            }
        }
        if (off != size) return false;
        loaded_ = true;
        dtype_ = dtype;
        modelBytes_ = size;
        // Pre-allocate scratch buffers for maximum supported width (zero allocs at runtime)
        reserveScratch(kMaxWidth);
        return true;
    }

    bool loadFromFile(const std::string& path) {
        constexpr std::streamoff kMaxModelFileBytes = 1024 * 1024; // 1 MiB safety cap
        std::ifstream f(path, std::ios::binary | std::ios::ate);
        if (!f) return false;
        const auto sz = f.tellg();
        if (sz <= 0 || sz > kMaxModelFileBytes) return false;
        std::vector<uint8_t> buf(static_cast<size_t>(sz));
        f.seekg(0, std::ios::beg);
        if (!f.read(reinterpret_cast<char*>(buf.data()), sz)) return false;
        return loadFromMemory(buf.data(), buf.size());
    }

    bool isLoaded() const { return loaded_; }
    size_t modelBytes() const { return modelBytes_; }
    uint32_t dtype() const { return dtype_; }

    // Recognize from a pre-resized grayscale buffer of shape (kTargetHeight=32, width).
    // `width` must be in [kMinWidth, kMaxWidth] and a multiple of 4.
    Result recognizeGray32(const uint8_t* gray, int width, const DecodeConfig& cfg = {}) {
        Result res;
        if (!loaded_) {
            res.reason = RejectReason::kModelNotLoaded;
            return res;
        }
        if (!gray || width < kMinWidth || width > kMaxWidth || (width % 4) != 0) {
            res.reason = RejectReason::kInvalidCrop;
            return res;
        }

        const int nPix = kTargetHeight * width;
        float sum = 0.0f;
        float sumSq = 0.0f;
        for (int i = 0; i < nPix; ++i) {
            const float v = static_cast<float>(gray[i]) * (1.0f / 255.0f);
            sum += v;
            sumSq += v * v;
        }
        const float mean = sum / static_cast<float>(nPix);
        const float var = std::max(0.0f, sumSq / static_cast<float>(nPix) - mean * mean);
        const float stddev = std::sqrt(var);
        if (stddev < cfg.minStdDev) {
            res.reason = RejectReason::kFlatOrBlank;
            return res;
        }
        const float invStd = 1.0f / (3.0f * std::max(stddev, 0.08f));
        for (int i = 0; i < nPix; ++i) {
            float x = (static_cast<float>(gray[i]) * (1.0f / 255.0f) - mean) * invStd;
            if (x > 1.0f) x = 1.0f;
            if (x < -1.0f) x = -1.0f;
            bufIn_[i] = x;
        }

        return runNetworkAndDecode(width, cfg);
    }

    // Recognize from an arbitrary-size RGB or RGBA crop (stride in bytes).
    // Bilinearly resizes to height 32 preserving aspect ratio and edge-pads to multiple of 4.
    Result recognizeColorCrop(
            const uint8_t* pixels,
            int srcW,
            int srcH,
            int srcStrideBytes,
            int channels,
            const DecodeConfig& cfg = {}) {
        Result res;
        if (!loaded_) {
            res.reason = RejectReason::kModelNotLoaded;
            return res;
        }
        if (!pixels || srcW <= 0 || srcH <= 0 || (channels != 1 && channels != 3 && channels != 4)) {
            res.reason = RejectReason::kInvalidCrop;
            return res;
        }
        const size_t minRowBytes = static_cast<size_t>(srcW) * static_cast<size_t>(channels);
        if (srcStrideBytes <= 0 || static_cast<size_t>(srcStrideBytes) < minRowBytes) {
            res.reason = RejectReason::kInvalidCrop;
            return res;
        }
        const float aspect = static_cast<float>(srcW) / static_cast<float>(srcH);
        if (aspect < cfg.minAspectRatio || aspect > static_cast<float>(cfg.maxAspectRatio)) {
            res.reason = RejectReason::kAspectRatio;
            return res;
        }

        int newW = static_cast<int>(std::lround(static_cast<float>(srcW) * (static_cast<float>(kTargetHeight) / static_cast<float>(srcH))));
        newW = std::clamp(newW, kMinWidth, kMaxWidth);
        const int padW = std::min(kMaxWidth, std::max(kMinWidth, ((newW + 3) / 4) * 4));

        // Direct fused bilinear resize + grayscale conversion (0 allocations)
        const float scaleX = static_cast<float>(srcW) / static_cast<float>(newW);
        const float scaleY = static_cast<float>(srcH) / static_cast<float>(kTargetHeight);
        for (int y = 0; y < kTargetHeight; ++y) {
            const float fy = std::clamp((y + 0.5f) * scaleY - 0.5f, 0.0f, static_cast<float>(srcH - 1));
            const int y0 = static_cast<int>(fy);
            const int y1 = std::min(y0 + 1, srcH - 1);
            const float wy1 = fy - static_cast<float>(y0);
            const float wy0 = 1.0f - wy1;
            const uint8_t* row0 = pixels + static_cast<size_t>(y0) * static_cast<size_t>(srcStrideBytes);
            const uint8_t* row1 = pixels + static_cast<size_t>(y1) * static_cast<size_t>(srcStrideBytes);
            uint8_t* dst = grayScratch_.data() + y * padW;
            for (int x = 0; x < newW; ++x) {
                const float fx = std::clamp((x + 0.5f) * scaleX - 0.5f, 0.0f, static_cast<float>(srcW - 1));
                const int x0 = static_cast<int>(fx);
                const int x1 = std::min(x0 + 1, srcW - 1);
                const float wx1 = fx - static_cast<float>(x0);
                const float wx0 = 1.0f - wx1;
                const auto lumaAt = [&](const uint8_t* r, int ix) -> float {
                    if (channels == 1) return static_cast<float>(r[ix]);
                    const uint8_t* p = r + ix * channels;
                    return 0.299f * p[0] + 0.587f * p[1] + 0.114f * p[2];
                };
                const float v00 = lumaAt(row0, x0);
                const float v01 = lumaAt(row0, x1);
                const float v10 = lumaAt(row1, x0);
                const float v11 = lumaAt(row1, x1);
                const float v = wy0 * (wx0 * v00 + wx1 * v01) + wy1 * (wx0 * v10 + wx1 * v11);
                dst[x] = static_cast<uint8_t>(std::clamp(static_cast<int>(v + 0.5f), 0, 255));
            }
            if (newW < padW) {
                const uint8_t edge = dst[newW - 1];
                std::memset(dst + newW, edge, static_cast<size_t>(padW - newW));
            }
        }
        return recognizeGray32(grayScratch_.data(), padW, cfg);
    }

private:
    void reserveScratch(int maxW) {
        grayScratch_.assign(static_cast<size_t>(kTargetHeight) * maxW, 0);
        bufIn_.assign(static_cast<size_t>(kTargetHeight) * maxW, 0.0f);
        bufA_.assign(static_cast<size_t>(16) * 16 * (maxW / 2), 0.0f);
        bufB_.assign(static_cast<size_t>(24) * 8 * (maxW / 2), 0.0f);
        bufC_.assign(static_cast<size_t>(32) * 4 * (maxW / 2), 0.0f);
        bufD_.assign(static_cast<size_t>(64) * 1 * (maxW / 4), 0.0f);
        logits_.assign(static_cast<size_t>(kNumClasses) * (maxW / 4), 0.0f);
    }

    static void conv2dRelu(
            const float* __restrict in, int inC, int inH, int inW,
            const ConvWeights& cw, int sh, int sw, int ph, int pw,
            float* __restrict out, int outH, int outW) {
        const float* __restrict wData = cw.w.data();
        const int kSize = cw.kh * cw.kw;
        for (int oc = 0; oc < cw.outCh; ++oc) {
            const float bias = cw.b[oc];
            float* __restrict oPlane = out + oc * outH * outW;
            const float* __restrict wOc = wData + oc * inC * kSize;
            for (int oy = 0; oy < outH; ++oy) {
                const int iy0 = oy * sh - ph;
                float* __restrict oRow = oPlane + oy * outW;
                std::fill(oRow, oRow + outW, bias);
                for (int ic = 0; ic < inC; ++ic) {
                    const float* __restrict iPlane = in + ic * inH * inW;
                    const float* __restrict wIc = wOc + ic * kSize;
                    for (int ky = 0; ky < cw.kh; ++ky) {
                        const int iy = iy0 + ky;
                        if (static_cast<unsigned>(iy) >= static_cast<unsigned>(inH)) continue;
                        const float* __restrict iRow = iPlane + iy * inW;
                        const float* __restrict wRow = wIc + ky * cw.kw;
                        for (int kx = 0; kx < cw.kw; ++kx) {
                            const float wv = wRow[kx];
                            const int offset = kx - pw;
                            for (int ox = 0; ox < outW; ++ox) {
                                const int ix = ox * sw + offset;
                                if (static_cast<unsigned>(ix) < static_cast<unsigned>(inW)) {
                                    oRow[ox] += iRow[ix] * wv;
                                }
                            }
                        }
                    }
                }
                for (int ox = 0; ox < outW; ++ox) {
                    if (oRow[ox] < 0.0f) oRow[ox] = 0.0f;
                }
            }
        }
    }

    static void dwConv2d(
            const float* __restrict in, int C, int inH, int inW,
            const ConvWeights& cw, int sh, int sw, int ph, int pw,
            float* __restrict out, int outH, int outW) {
        const float* __restrict wData = cw.w.data();
        const int kSize = cw.kh * cw.kw;
        for (int c = 0; c < C; ++c) {
            const float bias = cw.b[c];
            const float* __restrict iPlane = in + c * inH * inW;
            float* __restrict oPlane = out + c * outH * outW;
            const float* __restrict wC = wData + c * kSize;
            for (int oy = 0; oy < outH; ++oy) {
                const int iy0 = oy * sh - ph;
                float* __restrict oRow = oPlane + oy * outW;
                std::fill(oRow, oRow + outW, bias);
                for (int ky = 0; ky < cw.kh; ++ky) {
                    const int iy = iy0 + ky;
                    if (static_cast<unsigned>(iy) >= static_cast<unsigned>(inH)) continue;
                    const float* __restrict iRow = iPlane + iy * inW;
                    const float* __restrict wRow = wC + ky * cw.kw;
                    for (int kx = 0; kx < cw.kw; ++kx) {
                        const float wv = wRow[kx];
                        const int offset = kx - pw;
                        const int oxStart = (offset < 0) ? ((-offset + sw - 1) / sw) : 0;
                        const int numer = inW - 1 - offset;
                        const int oxEnd = (numer < 0) ? 0 : std::min(outW, numer / sw + 1);
                        if (sw == 1) {
                            const float* __restrict iPtr = iRow + oxStart + offset;
                            for (int ox = oxStart; ox < oxEnd; ++ox) {
                                oRow[ox] += iPtr[ox - oxStart] * wv;
                            }
                        } else {
                            for (int ox = oxStart; ox < oxEnd; ++ox) {
                                oRow[ox] += iRow[ox * sw + offset] * wv;
                            }
                        }
                    }
                }
            }
        }
    }

    static void pwConv(
            const float* __restrict in, int inC, int H, int W,
            const ConvWeights& cw, bool applyRelu, float* __restrict out) {
        const int HW = H * W;
        const float* __restrict wData = cw.w.data();
        for (int oc = 0; oc < cw.outCh; ++oc) {
            const float bias = cw.b[oc];
            const float* __restrict wOc = wData + oc * inC;
            float* __restrict oPlane = out + oc * HW;
            std::fill(oPlane, oPlane + HW, bias);
            for (int ic = 0; ic < inC; ++ic) {
                const float wv = wOc[ic];
                const float* __restrict iPlane = in + ic * HW;
                for (int i = 0; i < HW; ++i) {
                    oPlane[i] += iPlane[i] * wv;
                }
            }
            if (applyRelu) {
                for (int i = 0; i < HW; ++i) {
                    if (oPlane[i] < 0.0f) oPlane[i] = 0.0f;
                }
            }
        }
    }

    Result runNetworkAndDecode(int width, const DecodeConfig& cfg) {
        const int w2 = width / 2;
        const int w4 = width / 4;

        // L1: (1, 32, W) -> (16, 16, W/2)
        conv2dRelu(bufIn_.data(), 1, 32, width, layers_[0], 2, 2, 1, 1, bufA_.data(), 16, w2);
        // L2: (16, 16, W/2) -> DW (16, 8, W/2) -> PW (24, 8, W/2)
        dwConv2d(bufA_.data(), 16, 16, w2, layers_[1], 2, 1, 1, 1, bufC_.data(), 8, w2);
        pwConv(bufC_.data(), 16, 8, w2, layers_[2], true, bufB_.data());
        // L3: (24, 8, W/2) -> DW (24, 4, W/2) -> PW (32, 4, W/2)
        dwConv2d(bufB_.data(), 24, 8, w2, layers_[3], 2, 1, 1, 1, bufA_.data(), 4, w2);
        pwConv(bufA_.data(), 24, 4, w2, layers_[4], true, bufC_.data());
        // L4: (32, 4, W/2) -> DW (32, 2, W/4) -> PW (48, 2, W/4)
        dwConv2d(bufC_.data(), 32, 4, w2, layers_[5], 2, 2, 1, 1, bufA_.data(), 2, w4);
        pwConv(bufA_.data(), 32, 2, w4, layers_[6], true, bufB_.data());
        // L5: (48, 2, W/4) -> DW (48, 1, W/4) -> PW (64, 1, W/4)
        dwConv2d(bufB_.data(), 48, 2, w4, layers_[7], 1, 1, 0, 1, bufA_.data(), 1, w4);
        pwConv(bufA_.data(), 48, 1, w4, layers_[8], true, bufD_.data());
        // L6: (64, 1, W/4) -> DW 1x5 -> PW (64, 1, W/4)
        dwConv2d(bufD_.data(), 64, 1, w4, layers_[9], 1, 1, 0, 2, bufA_.data(), 1, w4);
        pwConv(bufA_.data(), 64, 1, w4, layers_[10], true, bufD_.data());
        // Head: (64, 1, W/4) -> (16, 1, W/4)
        pwConv(bufD_.data(), 64, 1, w4, layers_[11], false, logits_.data());

        // CTC greedy decode with conservative confidence/margin/NON_NUM rejection
        Result res;
        res.timesteps = w4;
        float probs[kNumClasses];
        int prevCls = kBlankClass;
        float sumConf = 0.0f;
        float minConf = 1.0f;
        float minMargin = 1.0f;
        float maxNonNum = 0.0f;
        bool nonNumTriggered = false;
        int charCount = 0;

        for (int t = 0; t < w4; ++t) {
            float maxL = logits_[t];
            for (int c = 1; c < kNumClasses; ++c) {
                const float v = logits_[c * w4 + t];
                if (v > maxL) maxL = v;
            }
            float sumExp = 0.0f;
            for (int c = 0; c < kNumClasses; ++c) {
                const float e = std::exp(logits_[c * w4 + t] - maxL);
                probs[c] = e;
                sumExp += e;
            }
            const float invSum = 1.0f / sumExp;
            int top1 = 0;
            float p1 = -1.0f, p2 = -1.0f;
            for (int c = 0; c < kNumClasses; ++c) {
                probs[c] *= invSum;
                if (probs[c] > p1) {
                    p2 = p1;
                    p1 = probs[c];
                    top1 = c;
                } else if (probs[c] > p2) {
                    p2 = probs[c];
                }
            }
            if (probs[kNonNumClass] > maxNonNum) maxNonNum = probs[kNonNumClass];
            if (top1 == kNonNumClass || probs[kNonNumClass] > cfg.maxNonNumProb) {
                nonNumTriggered = true;
            }
            if (top1 != kBlankClass && top1 != prevCls) {
                if (top1 != kNonNumClass) {
                    res.text.push_back(classToChar(top1));
                    sumConf += p1;
                    if (p1 < minConf) minConf = p1;
                    const float margin = p1 - p2;
                    if (margin < minMargin) minMargin = margin;
                    ++charCount;
                }
            }
            prevCls = top1;
        }

        res.maxNonNumProb = maxNonNum;
        if (charCount > 0) {
            res.meanConfidence = sumConf / static_cast<float>(charCount);
            res.minCharConfidence = minConf;
            res.minCharMargin = minMargin;
        }

        if (nonNumTriggered) {
            res.text.clear();
            res.reason = RejectReason::kNonNumericDetected;
            return res;
        }
        if (charCount == 0 || res.text.empty()) {
            res.text.clear();
            res.reason = RejectReason::kEmptySequence;
            return res;
        }
        if (charCount > cfg.maxChars) {
            res.text.clear();
            res.reason = RejectReason::kTooManyChars;
            return res;
        }
        if (res.meanConfidence < cfg.minMeanConfidence) {
            res.text.clear();
            res.reason = RejectReason::kLowMeanConfidence;
            return res;
        }
        if (res.minCharConfidence < cfg.minCharConfidence) {
            res.text.clear();
            res.reason = RejectReason::kLowCharConfidence;
            return res;
        }
        if (res.minCharMargin < cfg.minCharMargin) {
            res.text.clear();
            res.reason = RejectReason::kLowCharMargin;
            return res;
        }

        res.accepted = true;
        res.reason = RejectReason::kAccepted;
        return res;
    }

    bool loaded_ = false;
    uint32_t dtype_ = kDtypeFp32;
    size_t modelBytes_ = 0;
    std::array<ConvWeights, ModelSpec::kNumLayers> layers_{};
    std::vector<uint8_t> grayScratch_;
    std::vector<float> bufIn_;
    std::vector<float> bufA_;
    std::vector<float> bufB_;
    std::vector<float> bufC_;
    std::vector<float> bufD_;
    std::vector<float> logits_;
};

} // namespace smartautoclicker::tiny_numeric

#endif // MACRION_TINY_NUMERIC_CNN_CTC_HPP
