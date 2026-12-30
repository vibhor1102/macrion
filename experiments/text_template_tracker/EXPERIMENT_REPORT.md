# Experiment: Self-Calibrating Text-to-Template Promotion & Tracking

- **Status:** Prototype (explicitly approximate, **default-off**, experimental)
- **Base commit:** `d1df1334a0dd69972d4a7753f0c115de564c594e` (`experiment-base/20261229`)
- **Branch:** `experiment/text-to-template-tracker`

## Summary

Eliminates repeated neural DBNet/SVTR OCR inference for known, repeated UI text labels — including on continuously changing, animated, moving, or translucent backgrounds — by harvesting compact stroke-weighted signed-gradient templates from high-confidence teacher OCR hits and matching them via localized sparse correlation with strong independent anti-distractor gates, periodic baseline revalidation, and immediate full OCR fallback on any miss or uncertainty.

On real production host ncnn/OpenCV benchmarks (linking the real `TextDetector`, `TextRecognizer`, `TextMatcher`, and bundled PP-OCR DBNet/SVTR models):
- **Real repository OCR fixtures (60 synthetically perturbed held-out checks derived from 6 static calibration screenshots):**
  - Fast-path latency: **355.8 µs mean / 411.0 µs p50** vs **96,936.5 µs mean / 92,486.5 µs p50** baseline OCR (**272.5× mean / 225.0× p50 speedup**).
  - End-to-end mixed latency (including full OCR fallbacks and 6 absent-label negatives): **26,129.3 µs mean / 451.9 µs p50** (**3.7× mean / 204.7× p50 speedup**).
  - Ground truth accuracy: **TP=52, FP=0, TN=6, FN=2** (zero false positives).
  - Hit rate: **41/60 (68.3%)** overall across aggressive synthetic transforms including 55% translucent waves, 45% random noise, polarity inversion, brightness scaling, and absent-label negatives (which properly abstain and fall back).
- **Synthetic repeated game-UI label stream (240 `cv::putText` checks with animated/moving/translucent wave backgrounds at α=0.20–0.39, `maxAgeMs = 0` so revalidation fires deterministically every 25 hits):**
  - Hit rate: **232/240 (96.7%)** — all 8 non-hits are the scheduled periodic baseline revalidations.
  - Fast-path latency: **247.4 µs mean / 242.1 µs p50** vs **45,458.2 µs mean / 45,129.5 µs p50** baseline OCR (**183.8× mean / 186.4× p50 speedup**).
  - End-to-end mixed latency (including periodic full OCR revalidation): **1,744.2 µs mean / 244.2 µs p50** (**26.1× mean / 184.8× p50 speedup**).
- **Multi-label same-ROI & scale pulse (`PLAY`, `SHOP`, `QUIT`):**
  - **30/30** fast-path hits with independent cache entries totaling **50,687 bytes (~49.5 KiB)**.

## Architecture

- **Default-off safety boundary:** `TextTemplateTrackerConfig::enabled` defaults to `false`. When disabled, `TextMatcher::matchText` executes the exact existing code path with zero extra allocations or behavior change.
- **High-confidence teacher promotion:** Only promotes a template when real DBNet/SVTR OCR returns:
  - `isDetected == true`
  - `matchScore >= 99.0` (exact/near-exact match)
  - `recognitionConfidence >= 0.90` (SVTR mean token probability)
  - Tight valid box within `[12×8, 512×128]`
  - No ambiguous duplicate matching candidate in the same ROI
- **Compact stroke-weighted signed-gradient representation:**
  - Keeps standard UI labels crisp at 1:1 resolution (capped at `maxTemplateHeight = 48`, `maxTemplateWidth = 384`).
  - Converts **only** the localized search window directly `RGBA → GRAY` on fast-path attempts (avoiding full-ROI `RGBA → RGB` conversion unless falling back to neural OCR).
  - Applies 3×3 Gaussian smoothing + Sobel `(Gx, Gy)` and retains strong stroke edges above `max(12.0, 0.22 * p95)`.
  - Stores compact evenly spaced `StrokeSample` arrays (up to 160 for coarse-to-fine search, 512 for dense verification, per-strip buckets of up to 96).
- **Independent runtime confidence gates (any failure triggers immediate full OCR fallback):**
  1. Global masked signed-gradient correlation (`>= 0.78`, or `>= 0.85` if global polarity inverted).
  2. Spatially separated peak margin (`>= 0.10`) to reject repeated identical distractors in the local window.
  3. Worst active horizontal strip correlation (`>= 0.65`, same global polarity) to catch single-character substitutions (`START` vs `STARE`, `CLAIM` vs `CLIMB`).
  4. Stroke-pixel gradient orientation agreement fraction (`cos > 0.35` on `>= 66%` of verified stroke pixels).
  5. Stroke energy ratio floor (`>= 0.20`) to reject faded/occluded/blank frames.
- **Localized search & small scale tolerance:**
  - Searches `pad = clamp(origHeight / 3, 8, 24)` around the last matched anchor box using stride-2 coarse search + 1px local refinement.
  - Optional `±10%` scale fallback runs only when `1.0×` fails, under identical strict confidence gates.
- **Stale-condition, cache-bound, and privacy guarantees:**
  - Keyed by exact `(conditionText, recognitionModelId, detectionArea, threshold)` in memory only (zero cross-condition leakage).
  - Periodic baseline revalidation after `revalidateIntervalChecks` (default `25`) consecutive hits or `maxAgeMs` (default `5000 ms`).
  - Teacher disagreement or low-confidence re-check immediately evicts the cached entry.
  - Hard LRU limits: `maxEntries = 16`, `maxTotalBytes = 2 MiB`.
  - **Privacy:** Zero disk persistence, zero logging of raw text or image crops, cleared on `init()` and via `clearTemplateTracker()`.

## Adversarial Similar-Label & Semantics Comparison

Tested 32 clean, unshifted `cv::putText` distractor pairs across 8 UI labels (`START`, `PLAY`, `CLAIM`, `OK`, `RETRY`, `CANCEL`, `BUY`, `100`):
- **Baseline DBNet/SVTR:** `TP=0, FP=2, TN=30, FN=0`
  - `OK` vs `0K`: baseline OCR misread `0K` as `OK` (score `100.0`).
  - `CANCEL` vs `CANCELED`: exact substring match under Macrion's `bestSubstringSimilarity` semantics (score `100.0`).
- **Tracker fast-path alone:** `TP=0, FP=1, TN=31, FN=0`
  - Rejected `OK` vs `0K` and **every** non-substring distractor (`STAGE`, `STARE`, `STARK`, `SMART`, `SPORT`, `CHART`, `PRAY`, `PLAN`, `PLANS`, `CLAY`, `SLAY`, `CLIMB`, `CLANG`, `CALM`, `CLEAN`, `ON`, `OR`, `OX`, `ENTRY`, `REPLY`, `READY`, `CANDLE`, `CANCER`, `BY`, `GUY`, `BUN`, `108`, `109`, `101`, `180`).
  - Matched `CANCEL` on `CANCELED` (`98.6`), which is consistent with baseline OCR's exact substring semantics.
- **Full tracker (with fallback):** `TP=0, FP=2, TN=30, FN=0` (identical to baseline OCR).

### Real Repository OCR Fixture Confusion Matrix (60 held-out checks)
- **Vs ground truth:** `TP=52, FP=0, TN=6, FN=2`
- **Vs baseline OCR:** `TP=46, FP=6, TN=8, FN=0` — all 6 disagreements (`04_play_now/anim_a25`, `anim_a40`, `anim_a55`, `bright_1.30`, `02_score_hud/noise_a45`, `raw_cand0/noise_a45`) are true labels present in the image that baseline DBNet/SVTR missed under perturbation.

## Limitations & Safety Disclaimer

- This prototype is **explicitly approximate** and **not** exact DBNet/SVTR equivalence. It makes no unsafe-action guarantee and must remain **default-off** behind an explicit experimental opt-in.
- Large position jumps beyond the local search window, font/style changes, or severe occlusion trigger fallback to full neural OCR (no tracking across arbitrary relocations).
- Substring matching (`CANCEL` inside `CANCELED`) mirrors `TextMatcher`'s existing semantics; callers requiring whole-word exclusion need separate boundary checks.
- Host timings were measured on x86_64 Linux with production ncnn/OpenCV (`-O2 -DNDEBUG`). On-device ARM64 mobile speedups and thermal behavior have not yet been measured in this experiment.
- Note: No Kotlin/JNI toggle was wired in this prototype so the runtime surface remains zero-risk until evaluated further.

## Reproducing

```bash
# Focused OpenCV unit test
g++ -std=c++20 -O2 -Wall -Wextra \
  -I/home/vibhor/.local/opt/opencv-4.13.0/include/opencv4 \
  core/smart/detection/src/test/cpp/text_template_tracker_tests.cpp \
  -L/home/vibhor/.local/opt/opencv-4.13.0/lib64 \
  -Wl,-rpath,/home/vibhor/.local/opt/opencv-4.13.0/lib64 \
  -lopencv_core -lopencv_imgproc \
  -o /tmp/text_template_tracker_tests && /tmp/text_template_tracker_tests

# Real production ncnn/OpenCV host evaluation
g++ -std=c++20 -O2 -DNDEBUG \
  -Iexperiments/text_template_tracker/android_stub \
  -Icore/smart/detection/src/main/cpp \
  -I/home/vibhor/.local/opt/opencv-4.13.0/include/opencv4 \
  -I/home/vibhor/.local/opt/ncnn-20260113/include/ncnn \
  experiments/text_template_tracker/host_eval.cpp \
  core/smart/detection/src/main/cpp/detector/images/detection_image.cpp \
  core/smart/detection/src/main/cpp/detector/images/screen_image.cpp \
  core/smart/detection/src/main/cpp/detector/matching/text/text_matcher.cpp \
  core/smart/detection/src/main/cpp/detector/matching/text/text_matching_result.cpp \
  core/smart/detection/src/main/cpp/detector/matching/text/detection/text_detector.cpp \
  core/smart/detection/src/main/cpp/detector/matching/text/recognition/text_recognizer.cpp \
  core/smart/detection/src/main/cpp/detector/matching/text/recognition/alphabet_recognizer.cpp \
  -L/home/vibhor/.local/opt/opencv-4.13.0/lib64 \
  -L/home/vibhor/.local/opt/ncnn-20260113/lib \
  -Wl,-rpath,/home/vibhor/.local/opt/opencv-4.13.0/lib64 \
  -Wl,-rpath,/home/vibhor/.local/opt/ncnn-20260113/lib \
  -lopencv_core -lopencv_imgproc -lopencv_imgcodecs -lncnn -fopenmp \
  -o /tmp/host_eval && \
  /tmp/host_eval \
    core/smart/detection/src/androidTest/assets/models/text/detect \
    core/smart/detection/src/androidTest/assets/models/text/recognize/latin \
    core/smart/detection/src/androidTest/assets/fixtures \
    core/smart/detection/src/androidTest/res/raw
```
