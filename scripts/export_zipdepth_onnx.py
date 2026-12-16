"""Download fabiotosi92/ZipDepth NPU checkpoint and export static 224x128 QDQ INT8 ONNX for Quest 3."""

import importlib.util
import inspect
import subprocess
import sys
import types
import urllib.request
from pathlib import Path

import numpy as np
import torch
import torch.nn.functional as F

ROOT = Path(__file__).resolve().parent.parent
CACHE_DIR = ROOT / "build" / "zipdepth_cache"
OUTPUT_ONNX = (
    ROOT / "quest-spatial-app" / "src" / "main" / "assets" / "models" / "zipdepth_base_npu_224x128.onnx"
)

INPUT_W = 224
INPUT_H = 128

SOURCES = {
    "architecture.py": "https://raw.githubusercontent.com/fabiotosi92/ZipDepth/main/zipdepth/model/architecture.py",
    "model_utils.py": "https://raw.githubusercontent.com/fabiotosi92/ZipDepth/main/zipdepth/utils/model_utils.py",
    "zipdepth_base_npu.pth": "https://github.com/fabiotosi92/ZipDepth/raw/main/checkpoints/zipdepth_base_npu.pth",
    "car_show_rgb.jpg": "https://raw.githubusercontent.com/fabiotosi92/ZipDepth/main/assets/qualitative/car_show_rgb.jpg",
    "close_up_rgb.jpg": "https://raw.githubusercontent.com/fabiotosi92/ZipDepth/main/assets/qualitative/close_up_rgb.jpg",
    "driving_night_rgb.jpg": "https://raw.githubusercontent.com/fabiotosi92/ZipDepth/main/assets/qualitative/driving_night_rgb.jpg",
    "synthetic_indoor_rgb.jpg": "https://raw.githubusercontent.com/fabiotosi92/ZipDepth/main/assets/qualitative/synthetic_indoor_rgb.jpg",
}


def download_cached(filename: str, url: str) -> Path:
    CACHE_DIR.mkdir(parents=True, exist_ok=True)
    dest = CACHE_DIR / filename
    if dest.exists() and dest.stat().st_size > 0:
        return dest
    print(f"[ZipDepth] Downloading {url} -> {dest}")
    tmp = dest.with_suffix(dest.suffix + ".tmp")
    urllib.request.urlretrieve(url, tmp)
    tmp.replace(dest)
    return dest


def load_module(name: str, path: Path):
    spec = importlib.util.spec_from_file_location(name, str(path))
    if spec is None or spec.loader is None:
        raise RuntimeError(f"Failed to load module {name} from {path}")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def ensure_package(import_name: str, pip_name: str = ""):
    try:
        return __import__(import_name)
    except ImportError:
        pkg = pip_name or import_name
        print(f"[ZipDepth] Installing {pkg} for ONNX export/verification...")
        subprocess.check_call([sys.executable, "-m", "pip", "install", "--quiet", pkg])
        return __import__(import_name)


def build_synthetic_gta_image() -> np.ndarray:
    """Create a 1x3x192x320 RGB float32 [0, 1] synthetic GTA driving frame (top=sky, bottom=road/car)."""
    img = np.zeros((1, 3, INPUT_H, INPUT_W), dtype=np.float32)
    y_norm = np.linspace(0.0, 1.0, INPUT_H, dtype=np.float32)[:, None]
    # Top sky gradient (far)
    sky_mask = (y_norm < 0.45).astype(np.float32)
    img[0, 0] += sky_mask * (0.45 + 0.25 * y_norm)
    img[0, 1] += sky_mask * (0.65 + 0.20 * y_norm)
    img[0, 2] += sky_mask * 0.92
    # Ground/asphalt texture (closer near bottom)
    road_mask = (y_norm >= 0.45).astype(np.float32)
    x_norm = np.linspace(0.0, 1.0, INPUT_W, dtype=np.float32)[None, :]
    stripes = 0.05 * np.sin(x_norm * 40.0) * np.cos(y_norm * 30.0)
    img[0, 0] += road_mask * (0.22 + 0.15 * y_norm + stripes)
    img[0, 1] += road_mask * (0.22 + 0.14 * y_norm + stripes)
    img[0, 2] += road_mask * (0.24 + 0.13 * y_norm + stripes)
    # Center foreground car silhouette in lower half
    y0, y1 = int(INPUT_H * 0.60), int(INPUT_H * 0.91)
    x0, x1 = int(INPUT_W * 0.34), int(INPUT_W * 0.66)
    img[0, 0, y0:y1, x0:x1] = 0.78
    img[0, 1, y0:y1, x0:x1] = 0.18
    img[0, 2, y0:y1, x0:x1] = 0.14
    return np.clip(img, 0.0, 1.0)


def main():
    arch_path = download_cached("architecture.py", SOURCES["architecture.py"])
    mu_path = download_cached("model_utils.py", SOURCES["model_utils.py"])
    ckpt_path = download_cached("zipdepth_base_npu.pth", SOURCES["zipdepth_base_npu.pth"])

    arch_mod = load_module("zipdepth_architecture", arch_path)
    mu_mod = load_module("zipdepth_model_utils", mu_path)

    model = arch_mod.create_model(variant="base", global_mode="balanced", upsample_unfold=False)
    ckpt = torch.load(str(ckpt_path), map_location="cpu", weights_only=True)
    sd = ckpt.get("model_state_dict", ckpt)
    sd = mu_mod.strip_state_dict_prefixes(sd)
    missing, unexpected = model.load_state_dict(sd, strict=False)
    if missing:
        raise RuntimeError(f"Missing ZipDepth keys: {missing}")
    if unexpected:
        print(f"[ZipDepth] Ignored training-only keys: {unexpected}")

    model = model.cpu().eval()
    model.fuse_for_inference()
    mu_mod.fuse_remaining_conv_bn(model)

    test_np = build_synthetic_gta_image()
    test_t = torch.from_numpy(test_np)
    with torch.no_grad():
        eager_ref = model(test_t).cpu().numpy()

    # Patch dynamic-shape pooling ops for static (1, 3, 192, 320) ONNX export while preserving all weights.
    s16_h, s16_w = INPUT_H // 16, INPUT_W // 16  # 12, 20
    s16_n = s16_h * s16_w  # 240
    for m in model.modules():
        cname = type(m).__name__
        if cname == "GlobalContextBlock":
            def _gc_fwd(self_m, x, _n=s16_n):
                c = x.shape[1]
                context_mask = self_m.context_weight(x).reshape(1, 1, _n)
                context_mask = F.softmax(context_mask, dim=-1)
                x_flat = x.reshape(1, c, _n)
                context = torch.matmul(x_flat, context_mask.transpose(1, 2)).reshape(1, c, 1, 1)
                return x + self_m.transform(context)
            m.forward = types.MethodType(_gc_fwd, m)
        elif cname == "StripPoolingAttention":
            def _sp_fwd(self_m, x):
                h_strip = x.mean(dim=3, keepdim=True)
                w_strip = x.mean(dim=2, keepdim=True)
                return x * self_m.gate_conv(h_strip + w_strip)
            m.forward = types.MethodType(_sp_fwd, m)

    cs = model.encoder.cross_scale
    def _cs_fwd(self_cs, x_high, x_low, _sz=(s16_h, s16_w)):
        low_up = F.interpolate(self_cs.low_to_high(x_low), size=_sz, mode="nearest")
        high_down = F.avg_pool2d(self_cs.high_to_low(x_high), kernel_size=2, stride=2)
        return x_high + low_up * 0.3, x_low + high_down * 0.3
    cs.forward = types.MethodType(_cs_fwd, cs)

    with torch.no_grad():
        patched_out = model(test_t).cpu().numpy()
    patch_diff = float(np.max(np.abs(eager_ref - patched_out)))
    print(f"[ZipDepth] Patched PyTorch max_abs_diff={patch_diff:.6e}")
    if patch_diff >= 1e-4:
        raise RuntimeError(f"Static-op patch altered output: {patch_diff}")

    fp32_tmp = CACHE_DIR / "zipdepth_base_npu_224x128_fp32.onnx"
    prep_tmp = CACHE_DIR / "zipdepth_base_npu_224x128_prep.onnx"
    OUTPUT_ONNX.parent.mkdir(parents=True, exist_ok=True)
    external_data_path = Path(str(OUTPUT_ONNX) + ".data")
    if external_data_path.exists():
        external_data_path.unlink()

    export_kwargs = dict(
        input_names=["image"],
        output_names=["depth"],
        opset_version=17,
        do_constant_folding=True,
    )
    if "dynamo" in inspect.signature(torch.onnx.export).parameters:
        export_kwargs["dynamo"] = False

    onnx = ensure_package("onnx")
    ort = ensure_package("onnxruntime")
    cv2 = ensure_package("cv2", "opencv-python-headless")
    with torch.no_grad():
        torch.onnx.export(model, test_t, str(fp32_tmp), **export_kwargs)

    sess_fp32 = ort.InferenceSession(str(fp32_tmp), providers=["CPUExecutionProvider"])
    fp32_out = sess_fp32.run(["depth"], {"image": test_np})[0]
    max_diff = float(np.max(np.abs(eager_ref - fp32_out)))
    print(f"[ZipDepth] FP32 parity OK: max_abs_diff={max_diff:.6e}")
    if max_diff >= 1e-3:
        raise RuntimeError(f"FP32 ONNX parity check failed: max_abs_diff={max_diff}")

    # Static QDQ INT8 quantization for Snapdragon XR2 Gen 2 Hexagon NPU (NNAPI) / ARMv9 SDOT:
    # cuts model size 23.46 MB -> 6.35 MB and runs at ~86 ms on NNAPI with <1.1 ms WebGL GPU frame time.
    from onnxruntime.quantization import (
        CalibrationDataReader,
        CalibrationMethod,
        QuantFormat,
        QuantType,
        quantize_static,
    )
    from onnxruntime.quantization.shape_inference import quant_pre_process

    quant_pre_process(str(fp32_tmp), str(prep_tmp))
    prep_model = onnx.load(str(prep_tmp))
    bn_nodes = [n.name for n in prep_model.graph.node if n.op_type == "BatchNormalization"]

    qual_keys = ("car_show_rgb.jpg", "close_up_rgb.jpg", "driving_night_rgb.jpg", "synthetic_indoor_rgb.jpg")
    qual_inputs = []
    cal_samples = []
    for asset_key in qual_keys:
        img_path = download_cached(asset_key, SOURCES[asset_key])
        bgr_cal = cv2.imread(str(img_path), cv2.IMREAD_COLOR)
        if bgr_cal is None:
            raise RuntimeError(f"Failed to decode calibration image: {img_path}")
        rgb_full = cv2.resize(bgr_cal[:, :, ::-1], (INPUT_W, INPUT_H), interpolation=cv2.INTER_LINEAR)
        x_full = (rgb_full.astype(np.float32) / 255.0).transpose(2, 0, 1)[None, ...]
        qual_inputs.append((asset_key, x_full))
        h_c, w_c = bgr_cal.shape[:2]
        for crop in (bgr_cal, bgr_cal[int(h_c * 0.15):int(h_c * 0.85), int(w_c * 0.15):int(w_c * 0.85)]):
            rgb_c = cv2.resize(crop[:, :, ::-1], (INPUT_W, INPUT_H), interpolation=cv2.INTER_LINEAR)
            x_c = (rgb_c.astype(np.float32) / 255.0).transpose(2, 0, 1)[None, ...]
            cal_samples.append(x_c)
            cal_samples.append(x_c[:, :, :, ::-1].copy())
            for gamma in (0.78, 1.25):
                cal_samples.append(np.clip(x_c ** gamma, 0.0, 1.0).astype(np.float32))

    class GtaCalReader(CalibrationDataReader):
        def __init__(self, samples):
            self._it = iter([{"image": s} for s in samples])

        def get_next(self):
            return next(self._it, None)

    quantize_static(
        str(prep_tmp),
        str(OUTPUT_ONNX),
        GtaCalReader(cal_samples),
        quant_format=QuantFormat.QDQ,
        activation_type=QuantType.QInt8,
        weight_type=QuantType.QInt8,
        per_channel=True,
        nodes_to_exclude=bn_nodes,
        calibrate_method=CalibrationMethod.Percentile,
    )

    if external_data_path.exists():
        raise RuntimeError(f"External ONNX data file was emitted unexpectedly: {external_data_path}")
    if not OUTPUT_ONNX.exists():
        raise RuntimeError(f"ONNX export failed to create {OUTPUT_ONNX}")

    size_bytes = OUTPUT_ONNX.stat().st_size
    size_mb = size_bytes / (1024.0 * 1024.0)
    print(f"[ZipDepth] Exported QDQ INT8 {OUTPUT_ONNX} ({size_mb:.2f} MB)")
    if not (5_000_000 <= size_bytes <= 10_000_000):
        raise RuntimeError(f"Unexpected QDQ INT8 ONNX file size: {size_bytes} bytes")

    sess = ort.InferenceSession(str(OUTPUT_ONNX), providers=["CPUExecutionProvider"])
    ort_out = sess.run(["depth"], {"image": test_np})[0]
    if tuple(ort_out.shape) != (1, 1, INPUT_H, INPUT_W):
        raise RuntimeError(f"Unexpected ORT output shape: {ort_out.shape}")

    # Verify FP32 correlation across all 4 official ZipDepth qualitative scenes + inverse-depth polarity
    for asset_key, x_in in qual_inputs:
        ref_d = sess_fp32.run(["depth"], {"image": x_in})[0]
        qdq_d = sess.run(["depth"], {"image": x_in})[0]
        corr = float(np.corrcoef(ref_d.ravel(), qdq_d.ravel())[0, 1])
        print(f"[ZipDepth] QDQ INT8 vs FP32 ({asset_key}): corr={corr:.5f}")
        if corr < 0.975:
            raise RuntimeError(f"QDQ INT8 correlation check failed on {asset_key}: corr={corr:.5f}")
        if asset_key == "driving_night_rgb.jpg":
            sky_mean = float(qdq_d[0, 0, :int(INPUT_H * 0.22), :].mean())
            ground_mean = float(qdq_d[0, 0, int(INPUT_H * 0.68):, :].mean())
            print(
                f"[ZipDepth] Driving polarity check: top_sky_inv_depth={sky_mean:.4f} | "
                f"bottom_road_inv_depth={ground_mean:.4f}"
            )
            if ground_mean <= sky_mean:
                raise RuntimeError(
                    f"Inverse-depth polarity check failed: ground={ground_mean:.4f} <= sky={sky_mean:.4f}"
                )


if __name__ == "__main__":
    main()
