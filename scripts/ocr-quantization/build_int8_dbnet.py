#!/usr/bin/env python3
"""
Reproducible post-training INT8 quantization script for Macrion's DBNet detector
using locally installed ncnn-20260113 tooling.

Key findings & constraints documented from experiments:
1. ncnn-20260113 `ncnnoptimize` and `ncnn2int8` SIGFPE (divide-by-zero in
   `ncnn::Mat::reshape(int)` during save_model) on Convolution/Deconvolution
   layers with bias_term=0 (5=0). DBNet has 9 such layers (conv_32, conv_35,
   conv_38, conv_41, conv_44, conv_47, conv_50, conv_53, deconv_58). Adding an
   exact mathematical no-op float32 zero bias (5=1) to the intermediate FP32
   copy resolves both crashes cleanly without altering weights or outputs.
2. ncnn-20260113 `ncnn2table` with `method=eq` segfaults (SIGSEGV) inside its
   weight-scale search on DBNet; `method=aciq` and `method=kl` both succeed.
3. Calibration produces 144 non-finite (inf) weight scales for dead zero-variance
   channels in DBNet; these are sanitized to 1.0 before `ncnn2int8`.
4. `method=aciq` is selected over `method=kl` because on our adverse negative
   screens (solid, gradient, noise, geometric icons) ACIQ produced 0 false
   positives while KL produced 7 false positives.
5. SVTR recognition INT8 is intentionally NOT shipped in this pack: full INT8
   degraded held-out exact text from 128/128 (100%) to 13/128 (10.2%, ACIQ) and
   63/128 (49.2%, KL), and even conv-only selective INT8 reached only 91/128
   (71.1%) while running slower on host x86_64 AVX2 without dot-product ops.
"""
import argparse
import math
import os
import struct
import subprocess
from pathlib import Path

import numpy as np


def prepare_det_nobias_fixed(orig_param: Path, orig_bin: Path, out_param: Path, out_bin: Path) -> list[str]:
    raw = [l.strip() for l in orig_param.read_text().splitlines() if l.strip()]
    layers = raw[2:]
    data = orig_bin.read_bytes()
    pos = 0
    buf = bytearray()
    out_layers = []
    patched = []
    for line in layers:
        parts = line.split()
        ltype, lname = parts[0], parts[1]
        ic, oc = int(parts[2]), int(parts[3])
        rest = parts[4 + ic + oc :]
        params = {t.split("=", 1)[0]: t.split("=", 1)[1] for t in rest if "=" in t}
        if ltype in ("Convolution", "ConvolutionDepthWise", "Deconvolution"):
            wsize = int(params.get("6", 0))
            bias = int(params.get("5", 0))
            num_out = int(params.get("0", 0))
            tag = struct.unpack_from("<I", data, pos)[0]
            if tag != 0x01306B47:
                raise ValueError(f"Expected FP16 storage tag 0x01306b47 at {lname}, got {hex(tag)}")
            w_f16 = np.frombuffer(data, dtype=np.float16, count=wsize, offset=pos + 4)
            buf += struct.pack("<I", 0)
            buf += w_f16.astype(np.float32).tobytes()
            pos = (pos + 4 + wsize * 2 + 3) & ~3
            if bias:
                buf += data[pos : pos + num_out * 4]
                pos += num_out * 4
            else:
                buf += np.zeros(num_out, dtype=np.float32).tobytes()
                if "5" in params:
                    rest = [("5=1" if t == "5=0" else t) for t in rest]
                else:
                    rest = rest + ["5=1"]
                patched.append(lname)
                line = " ".join(parts[: 4 + ic + oc] + rest)
        out_layers.append(line)
    if pos != len(data):
        raise ValueError(f"Model bin byte mismatch: consumed {pos} != {len(data)}")
    out_param.write_text(raw[0] + "\n" + raw[1] + "\n" + "\n".join(out_layers) + "\n")
    out_bin.write_bytes(buf)
    return patched


def sanitize_table(src: Path, dst: Path) -> int:
    fixed = 0
    lines = []
    for line in src.read_text().splitlines():
        toks = line.strip().split()
        if not toks:
            continue
        vals = [float(x) for x in toks[1:]]
        clean = []
        for v in vals:
            if not math.isfinite(v) or v <= 0.0:
                clean.append(1.0)
                fixed += 1
            else:
                clean.append(v)
        lines.append(toks[0] + " " + " ".join(f"{v:.8g}" for v in clean))
    dst.write_text("\n".join(lines) + "\n")
    return fixed


def main() -> None:
    ap = argparse.ArgumentParser(description="Build opt-in INT8 DBNet pack using ncnn-20260113")
    ap.add_argument("--ncnn-dir", type=Path, default=Path.home() / ".local/opt/ncnn-20260113")
    ap.add_argument("--det-dir", type=Path, default=Path("core/smart/detection-models/src/main/assets/models/text/detect"))
    ap.add_argument("--calib-list", type=Path, required=True, help="Text file of disjoint 960x544 calibration PNG paths")
    ap.add_argument("--out-dir", type=Path, default=Path("core/smart/detection-models/src/main/assets/models/text/detect-int8-aciq"))
    ap.add_argument("--work-dir", type=Path, default=Path("/tmp/ocr_int8_build"))
    ap.add_argument("--method", choices=("aciq", "kl"), default="aciq")
    ap.add_argument("--threads", type=int, default=8)
    args = ap.parse_args()

    args.work_dir.mkdir(parents=True, exist_ok=True)
    args.out_dir.mkdir(parents=True, exist_ok=True)

    env = os.environ.copy()
    env["LD_LIBRARY_PATH"] = str(args.ncnn_dir / "lib")
    bin_dir = args.ncnn_dir / "bin"

    det_clean_p = args.work_dir / "det_clean.param"
    det_clean_b = args.work_dir / "det_clean.bin"
    patched = prepare_det_nobias_fixed(
        args.det_dir / "det.ncnn.param", args.det_dir / "det.ncnn.bin", det_clean_p, det_clean_b
    )
    print(f"Patched zero-bias on {len(patched)} layers: {patched}")

    det_opt_p = args.work_dir / "det_opt.param"
    det_opt_b = args.work_dir / "det_opt.bin"
    subprocess.run([str(bin_dir / "ncnnoptimize"), str(det_clean_p), str(det_clean_b), str(det_opt_p), str(det_opt_b), "0"], env=env, check=True)

    raw_tbl = args.work_dir / f"det_opt_{args.method}.table"
    clean_tbl = args.work_dir / f"det_opt_{args.method}_clean.table"
    subprocess.run([
        str(bin_dir / "ncnn2table"), str(det_opt_p), str(det_opt_b), str(args.calib_list), str(raw_tbl),
        "mean=[127.5,127.5,127.5]", "norm=[0.007843137,0.007843137,0.007843137]",
        "shape=[960,544,3]", "pixel=RGB", f"thread={args.threads}", f"method={args.method}",
    ], env=env, check=True)
    fixed = sanitize_table(raw_tbl, clean_tbl)
    print(f"Sanitized {fixed} non-finite dead-channel scales -> {clean_tbl}")

    subprocess.run([
        str(bin_dir / "ncnn2int8"), str(det_opt_p), str(det_opt_b),
        str(args.out_dir / "det.ncnn.param"), str(args.out_dir / "det.ncnn.bin"), str(clean_tbl),
    ], env=env, check=True)
    print(f"Built INT8 DBNet pack at {args.out_dir}")


if __name__ == "__main__":
    main()
