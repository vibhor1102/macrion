# Native Release Profiles (Experimental)

`core/smart/detection/build.gradle.kts` now supports an **opt-in** native release profile while keeping the shipping default unchanged:

- **Default (`baseline`)**: Exact flags inherited from upstream (`de3f6a969`, `9f1064c63`), `673056a91`, and `84cdc4a51`.
- **Opt-in (`-PmacrionNativeProfile=fast`)**:
  - **OpenCV**: Omits `-DCV_DISABLE_OPTIMIZATION=ON` (enables baseline ABI SIMD such as mandatory NEON on `arm64-v8a` and universal intrinsics) and sets `-DWITH_PTHREADS_PF=ON`. Keeps `-DENABLE_SSE=OFF` and `-DENABLE_SSE2=OFF` conservative for legacy x86.
  - **ncnn**: Enables `-DNCNN_BF16=ON`, `-DNCNN_FP16=ON`, and `-DNCNN_INT8=ON` alongside `-DNCNN_RUNTIME_CPU=ON`, matching the runtime-dispatched feature set already compiled into the repo's debug `libncnn.so` (`src/debug/ncnn/include/platform.h`). Keeps `-DNCNN_AVX=OFF`, `-DNCNN_AVX2=OFF`, `-DNCNN_AVX512=OFF`, and `-DNCNN_FMA=OFF` disabled per commit `673056a91`.
  - **Optional Tier B sub-toggles** (default `false`):
    - `-PmacrionNativeOpenMp=true` → `-DNCNN_OPENMP=ON`
    - `-PmacrionNativeVulkan=true` → `-DNCNN_VULKAN=ON`
- **Reproducibility preserved**: `-ffile-prefix-map=...`, `-DOPENCV_SKIP_STATUS_FINALIZATION=ON`, `-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON`, OpenCV metadata sanitization in `src/CMakeLists.txt`, and `fDroid` `-DWITH_BUILD_ID=OFF` are identical across both profiles.

## Local Host OpenCV Benchmark Proxy

Host `/usr/lib64/libopencv_*.so.4.13.0` is installed without `opencv4` C++ development headers, and `src/debug/opencv` is OpenCV `4.11.0`. The table below measures the locally installed OpenCV `5.1.0` Python runtime (`cv2`) on x86_64 (`SSE4.1/4.2/AVX/FP16/AVX2`) toggling `cv2.setUseOptimized(...)` and `cv2.setNumThreads(...)` on identical synthetic `1080×2400` fixtures:

| Operation | OFF/1t | ON/1t | ON/2t | ON/4t | ON/8t | max_abs_diff | Best Speedup |
|---|---:|---:|---:|---:|---:|---:|---:|
| `matchTemplate CCOEFF_NORMED 1080×2400 / 128×128` | 89.86 ms | 70.59 ms | 71.50 ms | **69.37 ms** | 69.83 ms | `4.852e-06` | **1.30×** |
| `matchTemplate SQDIFF 1080×2400 / 64×64 flat` | 389.11 ms | 327.33 ms | 268.28 ms | **232.18 ms** | 242.03 ms | `1.600e+01` | **1.68×** |
| `cvtColor RGBA2GRAY 1080×2400` | 2.63 ms | 1.55 ms | 0.85 ms | 0.62 ms | **0.59 ms** | `0.000e+00` | **4.44×** |
| `cvtColor RGBA2RGB+RGB2HSV 1080×2400` | 11.39 ms | 8.32 ms | 5.56 ms | 3.81 ms | **2.84 ms** | `0.000e+00` | **4.01×** |
| `resize INTER_AREA 1080×2400 → 540×1200` | 1.27 ms | 1.19 ms | 0.66 ms | **0.55 ms** | 0.67 ms | `0.000e+00` | **2.29×** |
| `meanStdDev 1080×2400 gray` | 0.30 ms | 0.18 ms | 0.10 ms | **0.06 ms** | 0.10 ms | `1.421e-14` | **4.72×** |
| `morphologyEx CLOSE 960×540` | 0.24 ms | 0.20 ms | 0.19 ms | **0.19 ms** | 0.19 ms | `0.000e+00` | **1.26×** |
| `dilate 40×3 960×540` | 0.43 ms | 0.29 ms | 0.26 ms | **0.26 ms** | 0.26 ms | `0.000e+00` | **1.66×** |

Notes:
- `ON/4t` tied or beat `ON/8t` on 6 of 8 ops—worth testing `cv::setNumThreads(4)` on Android big.LITTLE CPUs.
- `SQDIFF` `max_abs_diff = 16.0` is relative error `~1.5e-8` on 4-channel float32 squared sums (`~1.06e9`), matching single-precision ULP tolerances.
- Because the host RPM still uses `-O2` compiler auto-vectorization even when `setUseOptimized(false)`, removing `-DCV_DISABLE_OPTIMIZATION=ON` on ARM64 release builds has strictly larger upside than the runtime-toggle proxy.

## Android / Release Verification Plan (CI or Device)

1. Build `arm64-v8a` release native libs twice (`-PmacrionAbi=arm64-v8a`):
   - Baseline: default (no extra property).
   - Fast: `-PmacrionNativeProfile=fast`.
   - Optional Tier B: `-PmacrionNativeProfile=fast -PmacrionNativeOpenMp=true` (and separately `macrionNativeVulkan=true`).
2. Compare APK size delta for `libopencv_core.so`, `libopencv_imgproc.so`, and `libncnn.so`.
3. Measure on real ARM64 hardware (and verify no `SIGILL` on an older ARMv7 / non-AVX x86 target) using `DebugReportTimingListener` timings for:
   - `cv::matchTemplate` (normal + flat `TM_SQDIFF`), `cvtColor`, `resize`.
   - `TextDetector::detectText` and `TextRecognizer::recognizeText` latency (FP32 vs BF16 storage, single-thread vs OpenMP with low `openmp_blocktime`).
4. Verify byte-for-byte F-Droid reproducibility (`-DWITH_BUILD_ID=OFF`, sanitized OpenCV metadata, no host-CPU-dependent flags).
