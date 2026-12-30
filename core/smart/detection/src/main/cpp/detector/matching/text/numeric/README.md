# TinyNumCNN-CTC (Experimental, Default-Off Prototype)

A standalone **12,728-parameter** variable-width 2D depthwise-separable **CNN-CTC** numeric recognizer trained locally on CPU in pure C++17 (no PyTorch, TensorFlow, ONNX, GPU, or downloads).

> **Approximate Opt-In Contract:** This recognizer is **default-off** and explicitly **approximate**. It is never wired into the default `TextMatcher` path, never replaces DBNet+SVTR for unknown/general text, and conservatively rejects low-confidence, low-margin, blank, extreme-aspect, or `NON_NUM`-flagged crops so callers fall back cleanly to the exact production DBNet+SVTR pipeline.

## Why This Does Not Overlap With #122 or #132

- **#122** (`experiment/hud-numeric-ocr-fast-path`): teacher-bootstrapped 1-bit `16×24` Hamming glyph bank cached per fixed-font ROI.
- **#132** (`experiment/nextgen-ocr-pipeline`): dynamic-width/atlas packing (`DBNet-Atlas`, `SVTR-Pack`), direct-plane preprocessing, and dual-polarity multi-template glyph bank.
- **This experiment:** a **cold-start trained neural CNN-CTC sequence recognizer** (no teacher bootstrap, no glyph segmentation, no template bank, no Hamming matching). It handles unseen fonts, variable string widths natively (no 320px black padding), and both light/dark/colored HUD palettes via per-crop z-normalization.

## Local Tooling Feasibility

- **Available locally:** `g++` (OpenMP, AVX2/`-march=native`), `python3` (`numpy 2.5.5`, `PIL 13.0.0`, `cv2 5.1.0`), 766 system fonts, and host `libncnn.so.1` (`/home/vibhor/.local/opt/ncnn-20260113`) for direct comparison against production `rec.ncnn` / `det.ncnn`.
- **Not installed locally:** PyTorch, TensorFlow, ONNX, scikit-learn, `pnnx`, `onnx2ncnn`, or GPU.
- **Solution:** Self-contained C++17 OpenMP CNN-CTC trainer with exact log-space CTC forward-backward loss, AdamW + cosine decay, and per-channel symmetric INT8 export. Total training time: **2m37s** (8 epochs, 23,942 multi-font samples across 21 font files / 10 families).

## Architecture (12,728 params, `H=32`, variable `W ∈ [16, 256]`, `T = W/4`)

| Layer | Type | Output Shape |
| --- | --- | --- |
| L1 | Conv `1→16`, `3×3`, `s=(2,2)`, `p=(1,1)` + ReLU | `16 × 16 × W/2` |
| L2 | DW `3×3`, `s=(2,1)` + PW `16→24` + ReLU | `24 × 8 × W/2` |
| L3 | DW `3×3`, `s=(2,1)` + PW `24→32` + ReLU | `32 × 4 × W/2` |
| L4 | DW `3×3`, `s=(2,2)` + PW `32→48` + ReLU | `48 × 2 × W/4` |
| L5 | DW `2×3`, `s=(1,1)`, `p=(0,1)` + PW `48→64` + ReLU | `64 × 1 × W/4` |
| L6 | DW `1×5`, `s=(1,1)`, `p=(0,2)` + PW `64→64` + ReLU | `64 × 1 × W/4` |
| Head | PW `64→16` (raw CTC logits) | `16 × T` |

**Vocabulary (16 classes):** `0`=blank, `1..10`=`'0'..'9'`, `11`=`'-'`, `12`=`'+'`, `13`=`'.'`, `14`=`','`, `15`=`NON_NUM` (explicit rejection class for any letter, currency, `%`, `/`, `:`, or symbol).

## Head-to-Head Benchmark vs Production `rec.ncnn` SVTR

Measured on host `Intel Core i5-8350U` (`g++ -O3 -std=c++17 -march=native`), 200 matched HUD crop runs:

| Metric | Production `rec.ncnn` SVTR | `TinyNumCNN-CTC` FP32 | `TinyNumCNN-CTC` INT8 | Ratio |
| --- | ---: | ---: | ---: | ---: |
| Model bytes (`param+bin`) | `4,458,629 B` (4.25 MiB) | `50,928 B` (49.7 KB) | `15,880 B` (15.5 KB) | **87.5× / 280.8× smaller** |
| Host RSS delta (load)* | `+24,932 KB` (2T) | `+836 KB` *(both loaded)* | `+836 KB` *(both loaded)* | **~30× lower** |
| Inference p50 (vs 2T SVTR) | `19.077 ms` | **`0.536 ms`** | **`0.533 ms`** | **35.6× / 35.8× faster** |
| Inference p50 (vs 1T SVTR) | `33.869 ms` | **`0.536 ms`** | **`0.533 ms`** | **63.2× / 63.5× faster** |
| Inference p95 (vs 2T SVTR) | `19.739 ms` | `0.783 ms` | `0.779 ms` | **25.2× / 25.3× faster** |

*\*Notes: INT8 quantization is **storage-only** (`loadFromMemory` dequantizes weights into FP32 + ~380 KB scratch buffers at load time and runs identical FP32 kernels, so INT8 saves APK/disk bytes rather than runtime RAM or compute). The `+24,932 KB` host RSS delta for `rec.ncnn` also includes dictionary loading and ncnn packing/runtime initialization.*

## Real Repository Screenshots (`n = 47` crops)

Extracted from `screen_text_conditions.png`, `02_numbers_formats_hud.png`, `03_contrast_colors_backgrounds.png`, `04_outlines_shadows_effects.png`, and `05_spacing_rotation_layout.png`:

- **Positive numeric HUD crops (`n = 36`):**
  - Production `rec.ncnn` SVTR: `34/36` exact (truncated `1.234.567,890` and `1,234,567.890` at 320px fixed width).
  - `TinyNumCNN-CTC` FP32: **`31/36` accepted, `31/31` exact, `0` wrong (`100.0%` precision)**, `5` safely fell back to SVTR (`hud_1024`, `card_score`, `ctr_bw`, `out_2px`, `out_shadow`).
  - `TinyNumCNN-CTC` INT8: **`29/36` accepted, `29/29` exact, `0` wrong (`100.0%` precision)**, `7` safely fell back to SVTR.
- **Negative HUD crops (`n = 11`: `99.5%`, `x12`, `$49.99`, `Lv.88`, `03:45`, `x4.25`, `845 / 1000`, `SCORE`, yellow `99.5%`, `00:15`, `18.5%`):**
  - `TinyNumCNN-CTC` FP32: **`11/11` safely rejected (`0` false accepts)**.
  - `TinyNumCNN-CTC` INT8: **`11/11` safely rejected (`0` false accepts)**.

*(Real-screenshot evaluation uses tight hand-cropped boxes from the fixture PNGs rather than DBNet outputs; live end-to-end coverage may differ.)*

## Strictly Held-Out Unseen Fonts (`n = 2,600`, 12 unseen font files)

Disjoint families never seen during training: `Inter`, `Montserrat`, `OpenSans`, `Comfortaa`, `AdwaitaSans`, `AdwaitaMono`, `LiberationSerif`. Rejected examples are **not** counted as correct detections.

Default gates: `minMeanConfidence=0.88`, `minCharConfidence=0.72`, `minCharMargin=0.40`, `maxNonNumProb=0.12`. *(Note: the benchmark run above printed rounded 1-decimal values `0.9/0.7/0.4/0.1`.)*

| Category | Total | Accept | Exact | Wrong | Reject | Prec% (Exact/Acc) | Cov% | FA (neg) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `clean_int` (FP32) | 250 | 211 | 209 | 2 | 39 | 99.1% | 84.4% | 0 |
| `leading_zeros` (FP32) | 200 | 153 | 151 | 2 | 47 | 98.7% | 76.5% | 0 |
| `decimals` (FP32) | 250 | 197 | 183 | 14 | 53 | 92.9% | 78.8% | 0 |
| `grouped_sep` (FP32) | 250 | 163 | 150 | 13 | 87 | 92.0% | 65.2% | 0 |
| `signed` (FP32) | 250 | 192 | 187 | 5 | 58 | 97.4% | 76.8% | 0 |
| `glare_noise` (FP32) | 250 | 197 | 191 | 6 | 53 | 97.0% | 78.8% | 0 |
| `mild_rot_4deg` (FP32) | 150 | 101 | 92 | 9 | 49 | 91.1% | 67.3% | 0 |
| `steep_rot_12_28` (FP32) | 150 | 5 | 1 | 4 | 145 | 20.0% | 3.3% | 0 |
| `neg_confusable` (FP32) | 300 | 4 | 0 | 0 | 296 | — | 1.3% | 4 |
| `neg_affix_unit` (FP32) | 250 | 0 | 0 | 0 | 250 | — | 0.0% | 0 |
| `neg_words` (FP32) | 150 | 0 | 0 | 0 | 150 | — | 0.0% | 0 |
| `neg_slash_colon` (FP32) | 150 | 6 | 0 | 0 | 144 | — | 4.0% | 6 |

**INT8 (15,880 B) parity:** virtually identical across every category (`clean_int` 99.1%, `leading_zeros` 98.7%, `decimals` 93.0%, `grouped_sep` 91.6%, `signed` 97.4%, `glare_noise` 96.4%, `neg_affix_unit` 0 FA, `neg_words` 0 FA, `neg_confusable` 4 FA, `neg_slash_colon` 6 FA).

## Known Limitations & Next Steps Before Graduation

1. **Dot vs comma & tiny separator confusion** on unseen serif/display fonts (`decimals` 92.9%, `grouped_sep` 92.0% precision) — more high-res separator augmentation or slightly taller input (`H=40`) would help.
2. **Rare negative false accepts** on single-character look-alikes (`1.3%` on `neg_confusable`) and faint colons/slashes (`4.0%` on `neg_slash_colon`) — caller should remain strictly opt-in with DBNet+SVTR fallback and existing `parseOcrNumber` validation.
3. **Heavy outlines/drop shadows** currently trigger conservative `NON_NUM` fallback to SVTR (`out_2px`, `out_shadow`), which is safe but reduces fast-path coverage on stylized game fonts.
4. **No Android ARM64 on-device benchmark yet** — only host x86_64 timings were measured in this experiment.
