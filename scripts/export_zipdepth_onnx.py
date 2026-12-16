"""Download fabiotosi92/ZipDepth NPU checkpoint and export static 320x192 FP32 ONNX for Quest 3."""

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
    ROOT / "quest-spatial-app" / "src" / "main" / "assets" / "models" / "zipdepth_base_npu_320x192.onnx"
)

INPUT_W = 320
INPUT_H = 192

SOURCES = {
    "architecture.py": "https://raw.githubusercontent.com/fabiotosi92/ZipDepth/main/zipdepth/model/architecture.py",
    "model_utils.py": "https://raw.githubusercontent.com/fabiotosi92/ZipDepth/main/zipdepth/utils/model_utils.py",
    "zipdepth_base_npu.pth": "https://github.com/fabiotosi92/ZipDepth/raw/main/checkpoints/zipdepth_base_npu.pth",
    "driving_night_rgb.jpg": "https://raw.githubusercontent.com/fabiotosi92/ZipDepth/main/assets/qualitative/driving_night_rgb.jpg",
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
    img[0, 0, 115:175, 110:210] = 0.78
    img[0, 1, 115:175, 110:210] = 0.18
    img[0, 2, 115:175, 110:210] = 0.14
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

    ensure_package("onnx")
    with torch.no_grad():
        torch.onnx.export(model, test_t, str(OUTPUT_ONNX), **export_kwargs)

    if external_data_path.exists():
        raise RuntimeError(f"External ONNX data file was emitted unexpectedly: {external_data_path}")
    if not OUTPUT_ONNX.exists():
        raise RuntimeError(f"ONNX export failed to create {OUTPUT_ONNX}")

    size_bytes = OUTPUT_ONNX.stat().st_size
    size_mb = size_bytes / (1024.0 * 1024.0)
    print(f"[ZipDepth] Exported {OUTPUT_ONNX} ({size_mb:.2f} MB)")
    if not (20_000_000 <= size_bytes <= 30_000_000):
        raise RuntimeError(f"Unexpected ONNX file size: {size_bytes} bytes")

    ort = ensure_package("onnxruntime")
    sess = ort.InferenceSession(str(OUTPUT_ONNX), providers=["CPUExecutionProvider"])
    ort_out = sess.run(["depth"], {"image": test_np})[0]
    if tuple(ort_out.shape) != (1, 1, INPUT_H, INPUT_W):
        raise RuntimeError(f"Unexpected ORT output shape: {ort_out.shape}")

    max_diff = float(np.max(np.abs(eager_ref - ort_out)))
    print(f"[ZipDepth] Parity OK: max_abs_diff={max_diff:.6e}")
    if max_diff >= 1e-3:
        raise RuntimeError(f"ONNX parity check failed: max_abs_diff={max_diff}")

    # Verify inverse-depth polarity on a real driving photo from fabiotosi92/ZipDepth
    import cv2
    real_img_path = download_cached("driving_night_rgb.jpg", SOURCES["driving_night_rgb.jpg"])
    bgr = cv2.imread(str(real_img_path), cv2.IMREAD_COLOR)
    if bgr is not None:
        rgb_resized = cv2.resize(bgr[:, :, ::-1], (INPUT_W, INPUT_H), interpolation=cv2.INTER_LINEAR)
        real_in = (rgb_resized.astype(np.float32) / 255.0).transpose(2, 0, 1)[None, ...]
        real_out = sess.run(["depth"], {"image": real_in})[0]
        sky_mean = float(real_out[0, 0, :36, :].mean())
        ground_mean = float(real_out[0, 0, 130:, :].mean())
        print(
            f"[ZipDepth] Driving photo check: top_sky_inv_depth={sky_mean:.4f} | "
            f"bottom_road_inv_depth={ground_mean:.4f}"
        )
        if ground_mean <= sky_mean:
            raise RuntimeError(
                f"Inverse-depth polarity check failed on real driving photo: ground={ground_mean:.4f} <= sky={sky_mean:.4f}"
            )


if __name__ == "__main__":
    main()
