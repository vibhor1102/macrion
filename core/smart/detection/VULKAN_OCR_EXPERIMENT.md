# Adaptive Vulkan OCR Experiment

## Scope

This experiment investigates **cost-gated, failure-safe Vulkan inference** for Macrion's PaddleOCR DBNet detector (`det.ncnn`) using real hardware execution where available, without changing the shipping CPU default.

It is distinct from PR #127 (which only adds opt-in Gradle native build flags such as `-PmacrionNativeVulkan=true`): this branch adds the runtime dispatch policy (`ocr_backend_policy.hpp`), host unit tests (`ocr_backend_policy_tests.cpp`), and guarded `TextDetector` wiring that keeps CPU as the default and falls back seamlessly on errors, NaNs, software GPUs, memory pressure, or tail-latency spikes.

## Environment & Binary Verification

- **Android shipped `libncnn.so`** (`core/smart/detection/src/debug/ncnn/libs/*/libncnn.so`, version `1.0.20260512`):
  - `core/smart/detection/src/debug/ncnn/include/platform.h` defines `#define NCNN_VULKAN 0`.
  - `readelf -d` shows no `libvulkan.so` dependency and `nm -D` exports no `create_gpu_instance` / `get_gpu_count` / `destroy_gpu_instance` symbols (only stub `ncnn_option_*_use_vulkan_compute` / `ncnn_layer_*_support_vulkan` C wrappers).
  - `core/smart/detection/build.gradle.kts` sets `-DNCNN_VULKAN=OFF` for release builds (`ncnn = "20260113"`).
- **Host `ncnn-20260113`** (`/home/vibhor/.local/opt/ncnn-20260113`):
  - `platform.h` defines `#define NCNN_VULKAN 1`, exports `create_gpu_instance` / `get_gpu_count` / `destroy_gpu_instance`, and dynamically loads `libvulkan.so.1` via `simplevk.h`.
  - Compiled host benchmark using Vulkan headers from the local Android NDK (`28.2.13676358`, symlinked under a private include dir so glibc headers are not shadowed).
- **Host GPU**:
  - `GPU[0]`: `Intel(R) UHD Graphics 620 (KBL GT2)` (`type=1` integrated GPU, Vulkan `1.4.363`, Mesa `26.3.3`, `fp16-p/s/u/a=1/1/1/1`, `int8-p/s/u/a=1/1/1/1`, `subgroup=32`, no cooperative matrix).
  - `GPU[1]`: `llvmpipe (LLVM 22.1.8, 256 bits)` (`type=3` CPU software rasterizer — must be rejected by runtime policy).

## Measured Results (Host Intel UHD 620, Real Production Models & Fixture Pixels)

All DBNet timings include full CPU-to-GPU upload, inference, and GPU-to-CPU readback (`from_pixels` + `substract_mean_normalize` + `input("in0")` + `extract("out0")`) on pixels from `01_sizes_weights_fonts.png` (`1080×2400`).

### Model Initialization & RSS

| Backend | DBNet Load Time | RSS Delta |
|---|---:|---:|
| `ncnn::create_gpu_instance()` | — | +36.0 MB |
| `CPU-1t` | 21.48 ms | +6.5 MB |
| `CPU-2t` | 12.00 ms | +4.9 MB |
| `CPU-4t` | 7.74 ms | +2.7 MB |
| `VK-FP32` | **4,338.55 ms** | **+51.7 MB** |
| `VK-FP16-full` | 2,304.95 ms | +0.1 MB (shared device) |

*(Load time and RSS for `VK-FP16-storage` (`p=0 s=1 a=0`) were not separately recorded in this run.)*

### DBNet Paired Benchmark (vs `CPU-1t`)

| Padded ROI | Backend | cold ms | p50 ms | p95 ms | Speedup vs CPU-1t | max_abs | mean_abs | IoU@0.3 | mis@0.3 |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|
| `192×128` | CPU-1t | 6.13 | 5.97 | 6.33 | 1.00× | 0 | 0 | 1.00000 | 0 |
| `192×128` | CPU-4t | 5.38 | 3.44 | 3.64 | 1.74× | 0 | 0 | 1.00000 | 0 |
| `192×128` | VK-FP32 | 55.76 | 16.17 | 16.45 | **0.37×** | 1.46e-5 | 2.73e-9 | 1.00000 | 0 |
| `320×160` | CPU-1t | 42.35 | 13.14 | 13.59 | 1.00× | 0 | 0 | 1.00000 | 0 |
| `320×160` | CPU-4t | 9.70 | 7.83 | 8.02 | 1.68× | 0 | 0 | 1.00000 | 0 |
| `320×160` | VK-FP32 | 27.28 | 22.84 | 23.27 | **0.58×** | 1.54e-5 | 3.42e-9 | 1.00000 | 0 |
| `576×256` | CPU-1t | 104.91 | 40.06 | 43.31 | 1.00× | 0 | 0 | 1.00000 | 0 |
| `576×256` | CPU-4t | 38.66 | 30.26 | 36.34 | 1.32× | 0 | 0 | 1.00000 | 0 |
| `576×256` | VK-FP32 | 69.33 | 50.41 | 97.34 | **0.79×** | 6.41e-5 | 9.08e-9 | 1.00000 | 0 |
| `1024×224` | CPU-1t | 83.57 | 64.53 | 68.13 | 1.00× | 0 | 0 | 1.00000 | 0 |
| `1024×224` | CPU-4t | 52.28 | 47.01 | 52.56 | 1.37× | 0 | 0 | 1.00000 | 0 |
| `1024×224` | VK-FP32 | 86.26 | 66.00 | 68.97 | **0.98×** | 1.30e-5 | 6.58e-10 | 1.00000 | 0 |
| `544×1024` | CPU-1t | 297.52 | 167.38 | 176.47 | 1.00× | 0 | 0 | 1.00000 | 0 |
| `544×1024` | CPU-4t | 161.69 | 126.28 | 145.48 | 1.33× | 0 | 0 | 1.00000 | 0 |
| `544×1024` | VK-FP32 | 263.41 | 164.87 | 183.59 | **1.02×** | 1.13e-4 | 1.07e-7 | 1.00000 | 0 |
| `1024×608` | CPU-1t | 333.84 | 205.36 | 295.24 | 1.00× | 0 | 0 | 1.00000 | 0 |
| `1024×608` | CPU-4t | 160.77 | 146.86 | 154.92 | 1.40× | 0 | 0 | 1.00000 | 0 |
| `1024×608` | VK-FP32 | 244.73 | 165.82 | 169.63 | **1.24×** | 6.94e-5 | 2.78e-8 | 1.00000 | 0 |
| `1024×1024` | CPU-1t | 531.03 | 325.63 | 339.92 | 1.00× | 0 | 0 | 1.00000 | 0 |
| `1024×1024` | CPU-4t | 276.73 | 245.03 | 248.55 | 1.33× | 0 | 0 | 1.00000 | 0 |
| `1024×1024` | VK-FP32 | 375.52 | 280.84 | 285.81 | **1.16×** | 2.19e-4 | 2.90e-7 | 1.00000 | 0 |

### DBNet `1024×608` FP16 Flag Isolation (vs `CPU-4t` 144.98 ms p50)

| Config | p50 ms | p95 ms | vs CPU-4t | max_abs | mean_abs | IoU@0.3 | mis@0.3 | NaNs |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| `VK-FP32 (p=0 s=0 a=0)` | 165.10 | 173.13 | 0.88× | 6.94e-5 | 2.78e-8 | **1.00000** | **0** | **0** |
| `VK-packed (p=1 s=0 a=0)` | 160.31 | 160.98 | 0.90× | 5.05e-2 | 1.16e-5 | 0.99773 | 3 | 0 |
| `VK-storage (p=0 s=1 a=0)` | **116.30** | **121.95** | **1.25×** | 5.16e-2 | 1.18e-5 | **0.99924** | **1** | **0** |
| `VK-p+s (p=1 s=1 a=0)` | 117.86 | 118.50 | 1.23× | 5.16e-2 | 1.18e-5 | **0.99924** | **1** | **0** |
| `VK-p+s+a (p=1 s=1 a=1)` | 80.80 | 81.08 | 1.79× | 1.00e+0 | 8.97e-2 | **0.00330** | **76,797** | **77,694** |

### Concurrent GPU Contention (`1024×608` `VK-FP32` + background `576×256` `VK-FP32`)

- Solo: p50 `166.05 ms`, p95 `167.24 ms`
- Contended (9 background runs): p50 `194.05 ms` (+17%), **p95 `285.52 ms` (+71%)**

### Key Takeaways & Device Caveats

1. **Blanket Vulkan enablement loses badly on small ROIs** (`0.37×` vs CPU-1t and `0.21×` vs CPU-4t at `192×128`), pays **~4.3 s cold pipeline compilation** and **+51.7 MB RSS** (+36 MB for `create_gpu_instance`).
2. **Never enable `use_fp16_arithmetic` blindly** — on production DBNet it produced **77,694 NaNs** (`IoU=0.0033`). `use_fp16_storage` with FP32 arithmetic was clean (`0` NaNs, `IoU=0.99924`) and beat `CPU-4t` by `1.25×` at `1024×608` on `01_sizes_weights_fonts.png` (not yet swept across all ROI sizes or multiple fixtures).
3. **Never route to CPU software Vulkan ICDs** (`llvmpipe` / `SwiftShader`, `ncnn::GpuInfo::type() == 3`; note raw Vulkan `VK_PHYSICAL_DEVICE_TYPE_CPU` is `4`).
4. **Tail latency spikes sharply under shared-GPU contention** (p95 +71% on Intel UHD 620), justifying automatic cooldown back to CPU.
5. **No mobile 5–10× claim is made from host data.** Intel UHD 620 is a 24-EU laptop integrated GPU. Actual ARM64 Adreno/Mali/Immortalis throughput, game-rendering frame-time impact, and thermal behavior must be measured on-device with a Vulkan-enabled Android `libncnn.so` build.

## Adaptive Policy Design (`ocr_backend_policy.hpp`)

- **CPU default**, explicit `vulkanOptIn = false`.
- Rejects software GPUs, invalid dimensions, memory above budget (`96 MiB` default, pre-load check uses `88 MiB` estimate matching measured host `+36.0 MB` instance + `+51.7 MB` `VK-FP32` = `87.7 MB`, leaving modest headroom), and in-flight GPU work.
- ROI break-even gate (`minPaddedPixelsForGpu = 262144` default, tuned to `CPU-1t` break-even `~230k–557k px`; `VK-FP32` did not break even vs `CPU-4t` on Intel UHD 620) + cold-context repeated-workload gate (`minRepeatedLargeRois = 3`).
- Rolling normalized EMA cost gate (`gpuEmaUsPerMpx <= cpuEmaUsPerMpx * 0.92`, fed only by ROIs at or above `minPaddedPixelsForGpu`).
- Precision safety: `use_fp16_arithmetic` is never enabled; a non-finite result under `Fp16Storage` permanently downgrades to `Fp32`, resets `gpuEmaUsPerMpx` so `Fp32` is re-measured cleanly, and enters cooldown; a non-finite result under `Fp32` latches Vulkan off for the session.
- Failure & tail-spike circuit breaker: cooldown after transient error or `duration > cpuBaseline * 1.35`, permanent latch after `maxConsecutiveFailures` (`2`).
- Caller lifecycle contract: when `NCNN_VULKAN=1`, the caller owns `ncnn::create_gpu_instance()` / `ncnn::destroy_gpu_instance()`. Re-calling `TextDetector::configureVulkan()` resets session telemetry and unloads any cached Vulkan net.
