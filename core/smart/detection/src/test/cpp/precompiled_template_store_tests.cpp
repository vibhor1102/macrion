#include <algorithm>
#include <array>
#include <cassert>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <limits>
#include <random>
#include <sstream>
#include <string>
#include <sys/resource.h>
#include <sys/stat.h>
#include <unistd.h>
#include <vector>

#include <opencv2/core.hpp>
#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>

#include "detector/images/condition_image.hpp"
#include "detector/images/precompiled_template_store.hpp"
#include "detector/images/prepared_template_cache.hpp"
#include "detector/images/screen_image.hpp"
#include "detector/matching/template/template_matcher.hpp"

// Host stub for Android logger used by template_matcher.cpp.
void logMessage(int, const char*, const char*, ...) {}

namespace fs = std::filesystem;
using smartautoclicker::ConditionImage;
using smartautoclicker::PrecompiledTemplateStore;
using smartautoclicker::PreparedConditionData;
using smartautoclicker::PreparedTemplateLru;
using smartautoclicker::ScreenImage;
using smartautoclicker::TemplateMatcher;

namespace {

// Minimal dependency-free SHA-256 for host benchmark/test file digesting.
std::array<uint8_t, 32> sha256Bytes(const uint8_t* data, size_t len) {
    static constexpr uint32_t k[64] = {
        0x428a2f98u,0x71374491u,0xb5c0fbcfu,0xe9b5dba5u,0x3956c25bu,0x59f111f1u,0x923f82a4u,0xab1c5ed5u,
        0xd807aa98u,0x12835b01u,0x243185beu,0x550c7dc3u,0x72be5d74u,0x80deb1feu,0x9bdc06a7u,0xc19bf174u,
        0xe49b69c1u,0xefbe4786u,0x0fc19dc6u,0x240ca1ccu,0x2de92c6fu,0x4a7484aau,0x5cb0a9dcu,0x76f988dau,
        0x983e5152u,0xa831c66du,0xb00327c8u,0xbf597fc7u,0xc6e00bf3u,0xd5a79147u,0x06ca6351u,0x14292967u,
        0x27b70a85u,0x2e1b2138u,0x4d2c6dfcu,0x53380d13u,0x650a7354u,0x766a0abbu,0x81c2c92eu,0x92722c85u,
        0xa2bfe8a1u,0xa81a664bu,0xc24b8b70u,0xc76c51a3u,0xd192e819u,0xd6990624u,0xf40e3585u,0x106aa070u,
        0x19a4c116u,0x1e376c08u,0x2748774cu,0x34b0bcb5u,0x391c0cb3u,0x4ed8aa4au,0x5b9cca4fu,0x682e6ff3u,
        0x748f82eeu,0x78a5636fu,0x84c87814u,0x8cc70208u,0x90befffau,0xa4506cebu,0xbef9a3f7u,0xc67178f2u
    };
    auto rotr = [](uint32_t x, uint32_t n) { return (x >> n) | (x << (32 - n)); };
    uint32_t h[8] = {
        0x6a09e667u,0xbb67ae85u,0x3c6ef372u,0xa54ff53au,
        0x510e527fu,0x9b05688cu,0x1f83d9abu,0x5be0cd19u
    };
    std::vector<uint8_t> msg(data, data + len);
    msg.push_back(0x80u);
    while ((msg.size() % 64) != 56) msg.push_back(0);
    const uint64_t bitLen = static_cast<uint64_t>(len) * 8ull;
    for (int i = 7; i >= 0; --i) msg.push_back(static_cast<uint8_t>((bitLen >> (i * 8)) & 0xFFu));
    for (size_t off = 0; off < msg.size(); off += 64) {
        uint32_t w[64]{};
        for (int i = 0; i < 16; ++i) {
            w[i] = (uint32_t(msg[off + i * 4]) << 24) |
                   (uint32_t(msg[off + i * 4 + 1]) << 16) |
                   (uint32_t(msg[off + i * 4 + 2]) << 8) |
                   uint32_t(msg[off + i * 4 + 3]);
        }
        for (int i = 16; i < 64; ++i) {
            uint32_t s0 = rotr(w[i - 15], 7) ^ rotr(w[i - 15], 18) ^ (w[i - 15] >> 3);
            uint32_t s1 = rotr(w[i - 2], 17) ^ rotr(w[i - 2], 19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16] + s0 + w[i - 7] + s1;
        }
        uint32_t a=h[0], b=h[1], c=h[2], d=h[3], e=h[4], f=h[5], g=h[6], hh=h[7];
        for (int i = 0; i < 64; ++i) {
            uint32_t S1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25);
            uint32_t ch = (e & f) ^ ((~e) & g);
            uint32_t temp1 = hh + S1 + ch + k[i] + w[i];
            uint32_t S0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22);
            uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
            uint32_t temp2 = S0 + maj;
            hh=g; g=f; f=e; e=d+temp1; d=c; c=b; b=a; a=temp1+temp2;
        }
        h[0]+=a; h[1]+=b; h[2]+=c; h[3]+=d; h[4]+=e; h[5]+=f; h[6]+=g; h[7]+=hh;
    }
    std::array<uint8_t, 32> out{};
    for (int i = 0; i < 8; ++i) {
        out[i*4]   = static_cast<uint8_t>((h[i] >> 24) & 0xFFu);
        out[i*4+1] = static_cast<uint8_t>((h[i] >> 16) & 0xFFu);
        out[i*4+2] = static_cast<uint8_t>((h[i] >> 8) & 0xFFu);
        out[i*4+3] = static_cast<uint8_t>(h[i] & 0xFFu);
    }
    return out;
}

std::array<uint8_t, 32> sha256File(const std::string& path) {
    std::ifstream in(path, std::ios::binary | std::ios::ate);
    const std::streamsize sz = in.tellg();
    in.seekg(0, std::ios::beg);
    std::vector<uint8_t> buf(sz > 0 ? static_cast<size_t>(sz) : 0);
    if (!buf.empty()) {
        in.read(reinterpret_cast<char*>(buf.data()), sz);
    }
    return sha256Bytes(buf.data(), buf.size());
}

std::vector<uint8_t> readFileBytes(const std::string& path) {
    std::ifstream in(path, std::ios::binary);
    return std::vector<uint8_t>((std::istreambuf_iterator<char>(in)), std::istreambuf_iterator<char>());
}

void writeFileBytes(const std::string& path, const std::vector<uint8_t>& bytes) {
    std::ofstream out(path, std::ios::binary | std::ios::trunc);
    out.write(reinterpret_cast<const char*>(bytes.data()), static_cast<std::streamsize>(bytes.size()));
}

void assertPreparedEqual(const PreparedConditionData& a, const PreparedConditionData& b) {
    assert(a.flatTemplate == b.flatTemplate);
    assert(a.width == b.width && a.height == b.height);
    assert(a.sourceWidth == b.sourceWidth && a.sourceHeight == b.sourceHeight);
    assert(a.hsvMean[0] == b.hsvMean[0]);
    assert(a.hsvMean[1] == b.hsvMean[1]);
    assert(a.hsvMean[2] == b.hsvMean[2]);
    assert(a.grayMat.size() == b.grayMat.size() && a.grayMat.type() == b.grayMat.type());
    assert(cv::countNonZero(a.grayMat != b.grayMat) == 0);
    if (a.flatTemplate) {
        assert(!b.colorMat.empty() && a.colorMat.size() == b.colorMat.size());
        assert(a.colorMat.type() == b.colorMat.type());
        cv::Mat diff;
        cv::absdiff(a.colorMat, b.colorMat, diff);
        std::vector<cv::Mat> ch;
        cv::split(diff, ch);
        for (const auto& c : ch) assert(cv::countNonZero(c) == 0);
    } else {
        assert(b.colorMat.empty());
    }
}

long readVmRssKiB() {
    std::ifstream in("/proc/self/status");
    std::string line;
    while (std::getline(in, line)) {
        if (line.rfind("VmRSS:", 0) == 0) {
            std::istringstream iss(line.substr(6));
            long kb = 0;
            iss >> kb;
            return kb;
        }
    }
    return 0;
}

cv::Mat makeTexturedRgba(int w, int h, uint32_t seed) {
    std::mt19937 rng(seed);
    cv::Mat mat(h, w, CV_8UC4);
    for (int y = 0; y < h; ++y) {
        uint8_t* row = mat.ptr<uint8_t>(y);
        for (int x = 0; x < w; ++x) {
            // Mix structured shapes with subtle texture to resemble app UI icons/crops.
            const uint8_t baseR = static_cast<uint8_t>((x * 7 + y * 3 + seed) & 0xFF);
            const uint8_t baseG = static_cast<uint8_t>((x * 5 - y * 11 + seed * 3) & 0xFF);
            const uint8_t baseB = static_cast<uint8_t>(((x ^ y) * 13 + seed * 7) & 0xFF);
            const uint8_t noise = static_cast<uint8_t>(rng() & 0x1F);
            const uint8_t alpha = ((x + y) % 17 == 0) ? 128 : 255;
            row[x * 4 + 0] = static_cast<uint8_t>(baseR ^ noise);
            row[x * 4 + 1] = static_cast<uint8_t>(baseG ^ noise);
            row[x * 4 + 2] = static_cast<uint8_t>(baseB ^ noise);
            row[x * 4 + 3] = alpha;
        }
    }
    return mat;
}

void test_exactness_and_matching(const fs::path& dir) {
    PrecompiledTemplateStore store;
    store.configure((dir / "exact_cache").string());
    assert(store.isEnabled());

    // Build a synthetic RGBA screen containing both a textured and flat patch.
    cv::Mat screenRgba(600, 800, CV_8UC4, cv::Scalar(20, 30, 40, 255));
    cv::Mat textured = makeTexturedRgba(120, 96, 42);
    textured.copyTo(screenRgba(cv::Rect(150, 120, 120, 96)));
    cv::Mat flat(48, 48, CV_8UC4, cv::Scalar(220, 50, 90, 255));
    flat.copyTo(screenRgba(cv::Rect(420, 260, 48, 48)));

    // 1) Textured exact size
    std::array<uint8_t, 32> d1 = sha256Bytes(textured.data, textured.total() * textured.elemSize());
    PreparedConditionData p1 = ConditionImage::prepareFromMat(textured, 120, 96);
    assert(!p1.flatTemplate);
    assert(store.store(d1, p1));
    auto l1 = store.load(d1, 120, 96);
    assert(l1.status == PrecompiledTemplateStore::LoadStatus::kHit);
    assert(l1.data.backingMapping != nullptr);
    assertPreparedEqual(p1, l1.data);

    // 2) Textured resized (INTER_AREA)
    std::array<uint8_t, 32> d2 = sha256Bytes(textured.data, textured.total() * textured.elemSize());
    PreparedConditionData p2 = ConditionImage::prepareFromMat(textured, 80, 64);
    assert(!p2.flatTemplate);
    assert(store.store(d2, p2));
    auto l2 = store.load(d2, 80, 64);
    assert(l2.status == PrecompiledTemplateStore::LoadStatus::kHit);
    assertPreparedEqual(p2, l2.data);

    // 3) Flat template (retains 4-channel RGBA colorMat)
    std::array<uint8_t, 32> d3 = sha256Bytes(flat.data, flat.total() * flat.elemSize());
    PreparedConditionData p3 = ConditionImage::prepareFromMat(flat, 48, 48);
    assert(p3.flatTemplate);
    assert(!p3.colorMat.empty());
    assert(store.store(d3, p3));
    auto l3 = store.load(d3, 48, 48);
    assert(l3.status == PrecompiledTemplateStore::LoadStatus::kHit);
    assertPreparedEqual(p3, l3.data);

    // Verify real TemplateMatcher produces identical detection results on both direct & mmapped loaded.
    ScreenImage screen;
    screen.processNewData(std::make_unique<cv::Mat>(screenRgba.clone()), "host-test");
    TemplateMatcher matcher;
    ConditionImage directCond, mappedCond;
    cv::Rect roi(0, 0, screenRgba.cols, screenRgba.rows);

    directCond.loadPrepared(p1);
    matcher.reset();
    matcher.matchTemplate(screen, directCond, roi, 5);
    const auto directRes1 = *matcher.getMatchingResults();

    mappedCond.loadPrepared(l1.data);
    matcher.reset();
    matcher.matchTemplate(screen, mappedCond, roi, 5);
    const auto mappedRes1 = *matcher.getMatchingResults();

    assert(directRes1.isDetected() == mappedRes1.isDetected() && directRes1.isDetected());
    assert(directRes1.getResultAreaCenterX() == mappedRes1.getResultAreaCenterX());
    assert(directRes1.getResultAreaCenterY() == mappedRes1.getResultAreaCenterY());
    assert(directRes1.getResultConfidence() == mappedRes1.getResultConfidence());

    directCond.loadPrepared(p3);
    matcher.reset();
    matcher.matchTemplate(screen, directCond, roi, 5);
    const auto directRes3 = *matcher.getMatchingResults();

    mappedCond.loadPrepared(l3.data);
    matcher.reset();
    matcher.matchTemplate(screen, mappedCond, roi, 5);
    const auto mappedRes3 = *matcher.getMatchingResults();

    assert(directRes3.isDetected() == mappedRes3.isDetected() && directRes3.isDetected());
    assert(directRes3.getResultAreaCenterX() == mappedRes3.getResultAreaCenterX());
    assert(directRes3.getResultAreaCenterY() == mappedRes3.getResultAreaCenterY());
    assert(directRes3.getResultConfidence() == mappedRes3.getResultConfidence());

    std::cout << "[PASS] exactness_and_matching (textured, resized, flat, alpha, TemplateMatcher parity)\n";
}

void test_corruption_stale_and_eviction(const fs::path& dir) {
    PrecompiledTemplateStore store;
    const std::string cacheDir = (dir / "validation_cache").string();
    store.configure(cacheDir, 1024 * 1024, 512 * 1024);

    cv::Mat img = makeTexturedRgba(64, 64, 7);
    auto digest = sha256Bytes(img.data, img.total() * img.elemSize());
    auto wrongDigest = digest;
    wrongDigest[0] ^= 0xFF;

    // Missing file
    assert(store.load(digest, 64, 64).status == PrecompiledTemplateStore::LoadStatus::kMiss);

    PreparedConditionData prepared = ConditionImage::prepareFromMat(img, 64, 64);
    assert(store.store(digest, prepared));
    const std::string path = store.entryPathFor(digest, 64, 64);
    const auto goodBytes = readFileBytes(path);

    // Payload bit-flip rejected by CRC32
    auto flipped = goodBytes;
    flipped.back() ^= 0x01;
    writeFileBytes(path, flipped);
    assert(store.load(digest, 64, 64).status == PrecompiledTemplateStore::LoadStatus::kCorruptOrInvalid);

    // Truncated file rejected
    auto truncated = goodBytes;
    truncated.pop_back();
    writeFileBytes(path, truncated);
    assert(store.load(digest, 64, 64).status == PrecompiledTemplateStore::LoadStatus::kCorruptOrInvalid);

    // Bad magic rejected
    auto badMagic = goodBytes;
    badMagic[0] ^= 0x55;
    writeFileBytes(path, badMagic);
    assert(store.load(digest, 64, 64).status == PrecompiledTemplateStore::LoadStatus::kCorruptOrInvalid);

    // Stale OpenCV version rejected
    auto staleCv = goodBytes;
    staleCv[12] ^= 0x01;
    writeFileBytes(path, staleCv);
    assert(store.load(digest, 64, 64).status == PrecompiledTemplateStore::LoadStatus::kStaleVersionOrAlgo);

    // Unknown flag rejected
    auto badFlag = goodBytes;
    badFlag[6] |= 0x02;
    writeFileBytes(path, badFlag);
    assert(store.load(digest, 64, 64).status == PrecompiledTemplateStore::LoadStatus::kCorruptOrInvalid);

    // NaN hsvMean with valid recomputed CRC32 rejected
    auto nanHsv = goodBytes;
    const double nanVal = std::numeric_limits<double>::quiet_NaN();
    std::memcpy(nanHsv.data() + 48, &nanVal, sizeof(double));
    const uint32_t newCrc = PrecompiledTemplateStore::computeEntryCrc32(nanHsv.data(), nanHsv.size());
    std::memcpy(nanHsv.data() + 40, &newCrc, sizeof(uint32_t));
    writeFileBytes(path, nanHsv);
    assert(store.load(digest, 64, 64).status == PrecompiledTemplateStore::LoadStatus::kCorruptOrInvalid);

    // Restore valid bytes, verify wrong digest and wrong dimension
    writeFileBytes(path, goodBytes);
    // Copying valid file to wrongDigest filename should trigger kDigestMismatch
    const std::string wrongPath = store.entryPathFor(wrongDigest, 64, 64);
    writeFileBytes(wrongPath, goodBytes);
    assert(store.load(wrongDigest, 64, 64).status == PrecompiledTemplateStore::LoadStatus::kDigestMismatch);
    ::unlink(wrongPath.c_str());

    // Copying valid 64x64 file to 32x32 filename should trigger kDimensionMismatch
    const std::string wrongDimPath = store.entryPathFor(digest, 32, 32);
    writeFileBytes(wrongDimPath, goodBytes);
    assert(store.load(digest, 32, 32).status == PrecompiledTemplateStore::LoadStatus::kDimensionMismatch);
    ::unlink(wrongDimPath.c_str());

    // Bounded disk LRU eviction
    PrecompiledTemplateStore smallStore;
    const std::string evictDir = (dir / "evict_cache").string();
    const size_t entrySize = 128 + 100 * 100; // 10,128 bytes
    smallStore.configure(evictDir, entrySize * 3 + 50, entrySize * 2);

    std::vector<std::array<uint8_t, 32>> digests;
    for (int i = 0; i < 6; ++i) {
        cv::Mat m = makeTexturedRgba(100, 100, 100 + i);
        auto d = sha256Bytes(m.data, m.total() * m.elemSize());
        digests.push_back(d);
        auto p = ConditionImage::prepareFromMat(m, 100, 100);
        assert(smallStore.store(d, p));
        // Ensure distinct mtime order across filesystems with coarse timestamps.
        usleep(5000);
    }
    assert(smallStore.computeDiskUsageBytes() <= entrySize * 3 + 50);
    assert(smallStore.load(digests[0], 100, 100).status == PrecompiledTemplateStore::LoadStatus::kMiss);
    assert(smallStore.load(digests[5], 100, 100).status == PrecompiledTemplateStore::LoadStatus::kHit);

    std::cout << "[PASS] corruption_stale_and_eviction (CRC32, magic, version, flags, NaN, digest, LRU cap)\n";
}

void run_benchmark(const fs::path& dir, int totalConditions, int uniqueCount, int srcSize, int dstSize, bool allFlat) {
    const std::string tag = std::to_string(totalConditions) + "_" + std::to_string(uniqueCount) +
                            "_" + std::to_string(srcSize) + "x" + std::to_string(dstSize) +
                            (allFlat ? "_flat" : "_tex");
    const fs::path pngDir = dir / ("bench_png_" + tag);
    const fs::path cacheDir = dir / ("bench_cache_" + tag);
    fs::create_directories(pngDir);

    std::vector<std::string> uniquePaths;
    size_t uniquePngBytes = 0;
    for (int i = 0; i < uniqueCount; ++i) {
        cv::Mat img = allFlat
                ? cv::Mat(srcSize, srcSize, CV_8UC4, cv::Scalar((i * 19) & 0xFF, (i * 43) & 0xFF, (i * 71) & 0xFF, 255))
                : makeTexturedRgba(srcSize, srcSize, 1000 + i);
        cv::Mat bgra;
        cv::cvtColor(img, bgra, cv::COLOR_RGBA2BGRA);
        std::string p = (pngDir / ("Condition_" + std::to_string(i) + ".png")).string();
        assert(cv::imwrite(p, bgra));
        uniquePngBytes += fs::file_size(p);
        uniquePaths.push_back(p);
    }

    std::vector<std::string> conditionPaths;
    conditionPaths.reserve(totalConditions);
    for (int i = 0; i < totalConditions; ++i) {
        conditionPaths.push_back(uniquePaths[i % uniqueCount]);
    }

    const long rssBefore = readVmRssKiB();

    // 1) Baseline: cold PNG decode + cvtColor + prepareFromMat (simulating fresh process start)
    auto t0 = std::chrono::steady_clock::now();
    PreparedTemplateLru<PreparedConditionData> baselineLru(64u * 1024u * 1024u);
    for (int i = 0; i < totalConditions; ++i) {
        const std::string key = conditionPaths[i] + "|" + std::to_string(dstSize);
        if (baselineLru.get(key)) continue;
        cv::Mat raw = cv::imread(conditionPaths[i], cv::IMREAD_UNCHANGED);
        cv::Mat rgba;
        cv::cvtColor(raw, rgba, raw.channels() == 4 ? cv::COLOR_BGRA2RGBA : cv::COLOR_BGR2RGBA);
        PreparedConditionData prepared = ConditionImage::prepareFromMat(rgba, dstSize, dstSize);
        const size_t sz = prepared.byteSize;
        baselineLru.put(key, std::move(prepared), sz);
    }
    auto t1 = std::chrono::steady_clock::now();
    const double baselineMs = std::chrono::duration<double, std::milli>(t1 - t0).count();
    const long rssAfterBaseline = readVmRssKiB();

    // 2) Precompiled first build (cold miss): decode + prepareFromMat + SHA-256 + atomic .mtpl write
    PrecompiledTemplateStore store;
    store.configure(cacheDir.string(), 64u * 1024u * 1024u, 8u * 1024u * 1024u);
    PreparedTemplateLru<PreparedConditionData> buildLru(64u * 1024u * 1024u);
    auto t2 = std::chrono::steady_clock::now();
    for (int i = 0; i < totalConditions; ++i) {
        const std::string key = conditionPaths[i] + "|" + std::to_string(dstSize);
        if (buildLru.get(key)) continue;
        auto digest = sha256File(conditionPaths[i]);
        auto loaded = store.load(digest, dstSize, dstSize);
        if (loaded.status == PrecompiledTemplateStore::LoadStatus::kHit) {
            const size_t sz = loaded.data.byteSize;
            buildLru.put(key, std::move(loaded.data), sz);
            continue;
        }
        cv::Mat raw = cv::imread(conditionPaths[i], cv::IMREAD_UNCHANGED);
        cv::Mat rgba;
        cv::cvtColor(raw, rgba, raw.channels() == 4 ? cv::COLOR_BGRA2RGBA : cv::COLOR_BGR2RGBA);
        PreparedConditionData prepared = ConditionImage::prepareFromMat(rgba, dstSize, dstSize);
        store.store(digest, prepared);
        const size_t sz = prepared.byteSize;
        buildLru.put(key, std::move(prepared), sz);
    }
    auto t3 = std::chrono::steady_clock::now();
    const double firstBuildMs = std::chrono::duration<double, std::milli>(t3 - t2).count();
    const size_t cacheBytes = store.computeDiskUsageBytes();

    // 3) Precompiled warm reopen (fresh empty LRU, split into SHA-256 vs direct mmap load)
    buildLru.clear();
    const long rssBeforeReopen = readVmRssKiB();
    double sha256Ms = 0.0;
    double mmapLoadMs = 0.0;
    PreparedTemplateLru<PreparedConditionData> reopenLru(64u * 1024u * 1024u);
    auto t4 = std::chrono::steady_clock::now();
    for (int i = 0; i < totalConditions; ++i) {
        const std::string key = conditionPaths[i] + "|" + std::to_string(dstSize);
        if (reopenLru.get(key)) continue;
        auto ts0 = std::chrono::steady_clock::now();
        auto digest = sha256File(conditionPaths[i]);
        auto ts1 = std::chrono::steady_clock::now();
        auto loaded = store.load(digest, dstSize, dstSize);
        auto ts2 = std::chrono::steady_clock::now();
        sha256Ms += std::chrono::duration<double, std::milli>(ts1 - ts0).count();
        mmapLoadMs += std::chrono::duration<double, std::milli>(ts2 - ts1).count();
        assert(loaded.status == PrecompiledTemplateStore::LoadStatus::kHit);
        const size_t sz = loaded.data.byteSize;
        reopenLru.put(key, std::move(loaded.data), sz);
    }
    auto t5 = std::chrono::steady_clock::now();
    const double warmReopenMs = std::chrono::duration<double, std::milli>(t5 - t4).count();
    const long rssAfterReopen = readVmRssKiB();

    // 4) Ordinary in-memory warm hit (already in LRU)
    auto t6 = std::chrono::steady_clock::now();
    for (int i = 0; i < totalConditions; ++i) {
        const std::string key = conditionPaths[i] + "|" + std::to_string(dstSize);
        assert(reopenLru.get(key) != nullptr);
    }
    auto t7 = std::chrono::steady_clock::now();
    const double memWarmMs = std::chrono::duration<double, std::milli>(t7 - t6).count();

    std::cout << std::fixed << std::setprecision(2)
              << "BENCH " << (allFlat ? "FLAT" : "TEX ")
              << " cond=" << std::setw(3) << totalConditions
              << " uniq=" << std::setw(3) << uniqueCount
              << " " << srcSize << "->" << dstSize
              << " | baseCold=" << std::setw(6) << baselineMs << "ms"
              << " | firstBuild=" << std::setw(6) << firstBuildMs << "ms"
              << " | reopenTotal=" << std::setw(5) << warmReopenMs << "ms"
              << " (" << std::setw(5) << (baselineMs / std::max(0.001, warmReopenMs)) << "x)"
              << " [sha=" << sha256Ms << "ms mmap=" << mmapLoadMs << "ms ("
              << (baselineMs / std::max(0.001, mmapLoadMs)) << "x)]"
              << " | memWarm=" << std::setw(4) << memWarmMs << "ms"
              << " | png=" << (uniquePngBytes / 1024.0) << "KiB"
              << " | mtpl=" << (cacheBytes / 1024.0) << "KiB"
              << " | rssBase=+" << (rssAfterBaseline - rssBefore) << "KiB"
              << " | rssReopen=+" << (rssAfterReopen - rssBeforeReopen) << "KiB\n";
}

} // namespace

int main() {
    fs::path tmpDir = fs::temp_directory_path() / ("macrion_precompiled_test_" + std::to_string(getpid()));
    fs::create_directories(tmpDir);

    std::cout << "OpenCV host version: " << CV_VERSION << " (code=0x"
              << std::hex << PrecompiledTemplateStore::currentOpenCvVersionCode() << std::dec << ")\n";

    test_exactness_and_matching(tmpDir);
    test_corruption_stale_and_eviction(tmpDir);

    std::cout << "\n--- Host OpenCV 4.13 Benchmarks ---\n";
    run_benchmark(tmpDir, 40, 40, 400, 233, false);
    run_benchmark(tmpDir, 100, 100, 400, 233, false);
    run_benchmark(tmpDir, 250, 250, 400, 233, false);
    run_benchmark(tmpDir, 250, 60, 400, 233, false);
    run_benchmark(tmpDir, 100, 100, 128, 96, false);
    run_benchmark(tmpDir, 40, 40, 200, 120, true);

    fs::remove_all(tmpDir);
    std::cout << "\nprecompiled_template_store_tests: ALL PASSED\n";
    return 0;
}
