# `[Experiment]` API 29+ GPU ROI / Luma Capture Producer

Status: **Default-off experiment** (`GpuRoiCaptureConfig.enabled = false`), NOT wired into live `DisplayRecorder` or UI flows.
Base commit: `83bce70ba` (`experiment-base/20261229`).

## Goal

Reduce capture-producer memory bandwidth and CPU copy cost on modest Android hardware (Adreno, Mali, PowerVR) by replacing implicit CPU-readable full-frame `ImageReader` buffers with an API 29+ `HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE` producer and a compact GLES 3.0 ROI/Luma pre-pass.

## Why Beyond CPU Zero-Copy (#107 / #129 / #160)

Previous zero-copy experiments avoided the `Bitmap` copy on the CPU, but **still** asked SurfaceFlinger / HWC to produce a full **1080×2400 RGBA_8888 (10.37 MB / 9.89 MiB)** CPU-readable buffer every frame. On modest mobile SoCs that forces linear uncompressed buffer layouts and CPU cache maintenance across all 10.37 MB even when detectors only inspect a few small HUD ROIs.

This experiment changes the **capture producer itself**:
1. Allocates `ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2, HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE)` (API 29+, **no `USAGE_CPU_READ_*`**), allowing compressed/tiled GPU formats (UBWC / AFBC / IMGIC) on the producer side.
2. Imports the `AHardwareBuffer` zero-copy into GLES 3.0 via `EGL_ANDROID_get_native_client_buffer` + `EGL_ANDROID_image_native_buffer` (`EGLImageKHR`) + `glEGLImageTargetTexture2DOES`.
3. Extracts **only genuinely requested ROIs** into compact packed FBOs using exact `GL_NEAREST` pixel-center sampling (zero downscaling, zero alpha premultiplication):
   - **RGBA8888 ROI atlas** (bit-exact lossless, preserves alpha/color/HSV)
   - **Luma8 ROI atlas** (`R8`, exact OpenCV BT.601 fixed-point `(4899*R + 9617*G + 1868*B + 8192) >> 14`)
4. Supports optional **Stage-2 on-demand RGBA escalation** (`readCandidateRgbaRoi`) from the *same* live imported `AHardwareBuffer` when a Stage-1 luma match needs HSV color verification — without ever transferring the full 10.37 MB frame to CPU.

## Safety & Fallback Matrix

| Condition | Path Taken | Reason |
| --- | --- | --- |
| Default config (`enabled = false`) | Full baseline RGBA | `DISABLED_BY_DEFAULT` |
| API level < 29 | Full baseline RGBA | `API_LEVEL_UNSUPPORTED` |
| Missing EGL/GLES3/AHB extension or shader compile fail | Full baseline RGBA (sticky) | `GPU_CAPABILITY_UNAVAILABLE` |
| Screenshot capture | Full baseline RGBA | `SCREENSHOT_REQUIRES_FULL_FRAME` |
| Full-frame metadata required | Full baseline RGBA | `METADATA_REQUIRES_FULL_FRAME` |
| OCR / text detection required | Full baseline RGBA | `OCR_REQUIRES_FULL_FRAME` |
| ROI requires original alpha or color/HSV | Upgraded to lossless `RGBA_8888` ROI slot | Never silently drops alpha/color |
| Requested ROI area sum > 50% of frame (conservative for overlaps) | Full baseline RGBA | `COVERAGE_EXCEEDS_THRESHOLD` |
| Effective readback >= 65% of full RGBA frame | Full baseline RGBA | `BYTE_SAVINGS_BELOW_THRESHOLD` |
| Atlas exceeds `GL_MAX_TEXTURE_SIZE` | Full baseline RGBA | `ATLAS_EXCEEDS_MAX_TEXTURE_SIZE` |
| Any driver/import/extraction runtime error | Full baseline RGBA (sticky) | `DRIVER_ERROR` |

## Analytical Byte-Transfer Model vs. Measured Latency

> **Important:** The table below is an **analytical byte-transfer model** (`ByteTransferModel.isMeasuredLatency = false`), NOT measured mobile-GPU latency. On real hardware, the net wall-clock win depends on whether saving ~9.5–10.2 MB of linear CPU readback outweighs `EGLImage` import + fragment shader + `glReadPixels` sync overhead on the target SoC.

| 1080×2400 Scenario | Full Baseline | Packed Readback | Effective (incl. HSV escalation) | Byte Reduction |
| --- | --- | --- | --- | --- |
| 3 HUD ROIs (luma only) | 10,125.00 KiB | 93.75 KiB | 93.75 KiB | **108.0×** |
| 3 HUD ROIs (luma + 64×64 HSV) | 10,125.00 KiB | 93.75 KiB | 109.75 KiB | **92.3×** |
| 3 HUD ROIs (2 luma + 1 RGBA) | 10,125.00 KiB | 150.47 KiB | 150.47 KiB | **67.3×** |
| Single 400×300 ROI (RGBA) | 10,125.00 KiB | 468.75 KiB | 468.75 KiB | **21.6×** |
| Single 400×300 ROI (Luma) | 10,125.00 KiB | 117.19 KiB | 117.19 KiB | **86.4×** |

## Real-World Mobile Driver Tradeoffs & Sync Semantics

- **Sync fences (API 33+ vs API 29–32):** On API 33+, `GpuRoiCaptureProducer` awaits the public-SDK `image.fence` (`SyncFence`) bounded to 250 ms before GPU sampling, avoiding hidden-API reflection for raw fence FDs. On API 29–32, it relies on `ImageReader` implicit handoff plus explicit `glFinish()` inside `releaseFrame()` before releasing `EGLImageKHR` and `AHardwareBuffer`.
- **Single-frame `glFinish()` cost:** Calling `glFinish()` guarantees zero producer-overwrite races on Adreno/Mali/PowerVR without leaking sync FDs, at the cost of a synchronous GPU bubble per frame. Future work (after real-device baseline measurement) can test double-buffered PBOs / async `EGLSyncKHR` readback pipelines if shader+readback latency dominates.
- **`samplerExternalOES` vs `sampler2D`:** The capability probe prefers `GL_OES_EGL_image_external_essl3` when exposed (broadest `AHardwareBuffer` support on mobile drivers) and falls back to `GL_TEXTURE_2D` + `GL_OES_EGL_image`.
- **Host comparator note:** `gpu_roi_capture_gles_host_test.cpp` runs the production GLSL ES 3.00 shaders on host Mesa OpenGL ES 3.2 (`Intel(R) UHD Graphics 620 (KBL GT2)` on this machine) to verify shader compilation, bit-exact RGBA alpha preservation, exact OpenCV BT.601 luma parity, stride/alignment, and Y-origin (`flipY = 0` & `1`). Host desktop/integrated-GPU timings are **not** mobile GPU benchmarks.

## Running Device Verification Later

1. Connect an API 29+ device or emulator.
2. Run the instrumented entry point:
   `core/common/display/src/androidTest/java/io/github/vibhor1102/macrion/core/display/recorder/experimental/GpuRoiCaptureInstrumentedTest.kt`
3. Inspect logcat tag `GpuRoiCaptureBench` for real driver capability probe summary, `GL_RENDERER`, `probeMs`, and whether `extOes` or `sampler2D` was selected.
