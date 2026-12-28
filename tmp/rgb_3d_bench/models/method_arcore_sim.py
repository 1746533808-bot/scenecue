"""Method 2: Simulated Mobile ARCore Depth Baseline (`arcore_sim_depth`).

Simulates realistic mobile ARCore Depth API characteristics:
  - Low-resolution 160x90 depth map
  - Foreground/background edge bleeding (Gaussian blur across discontinuities)
  - Range-dependent depth noise + low-frequency scale drift + 16mm quantization
Demonstrates why dedicated RGB-to-3D reconstruction matters over raw mobile depth.
"""

from __future__ import annotations

import time
from pathlib import Path
from typing import Any

import cv2
import numpy as np
import torch

from .common import (
    CameraIntrinsics,
    load_rgbd_frames,
    read_depth_meters,
    read_rgb_image,
    statistical_outlier_removal,
    unproject_depth_map,
    voxel_downsample_pointcloud,
)


def _simulate_arcore_depth(depth_m: np.ndarray, rng: np.random.Generator) -> tuple[np.ndarray, np.ndarray]:
    """Degrade depth_m to simulate ARCore 160x90 noisy mobile depth + confidence."""
    orig_h, orig_w = depth_m.shape
    low_w, low_h = 160, 90

    valid_hi = (depth_m > 0.25) & (depth_m < 6.0)
    # Fill small holes with nearest valid before downsampling (like mobile bilateral solver)
    d_fill = depth_m.copy()
    if np.any(valid_hi):
        med_val = float(np.median(depth_m[valid_hi]))
    else:
        med_val = 2.0
    d_fill[~valid_hi] = med_val

    d_low = cv2.resize(d_fill, (low_w, low_h), interpolation=cv2.INTER_AREA)
    v_low = cv2.resize(valid_hi.astype(np.float32), (low_w, low_h), interpolation=cv2.INTER_AREA) > 0.45

    # Edge bleeding / boundary blur typical of mobile depth
    d_blur = cv2.GaussianBlur(d_low, (5, 5), sigmaX=1.35, sigmaY=1.35)

    # Low-frequency spatial & per-frame scale drift (+/- 3%)
    yy, xx = np.mgrid[0:low_h, 0:low_w].astype(np.float32)
    xn = (xx / low_w) * 2.0 - 1.0
    yn = (yy / low_h) * 2.0 - 1.0
    frame_scale = float(rng.uniform(0.965, 1.035))
    tilt_x = float(rng.uniform(-0.025, 0.025))
    tilt_y = float(rng.uniform(-0.025, 0.025))
    bias_field = frame_scale + tilt_x * xn + tilt_y * yn

    # Range-dependent sensor/stereo noise
    sigma = 0.018 * (d_blur ** 2) + 0.015
    noise = rng.normal(0.0, 1.0, size=d_blur.shape).astype(np.float32) * sigma

    # Sparse mobile speckle outliers (~2.5%)
    speckle_mask = rng.random(size=d_blur.shape) < 0.025
    speckle = rng.normal(0.0, 0.22, size=d_blur.shape).astype(np.float32) * speckle_mask

    d_noisy = d_blur * bias_field + noise + speckle
    # 16mm quantization
    d_noisy = np.round(d_noisy / 0.016) * 0.016
    d_noisy = np.clip(d_noisy, 0.25, 6.0).astype(np.float32)

    # ARCore-style confidence map (drops on depth edges and far range)
    gx = cv2.Sobel(d_blur, cv2.CV_32F, 1, 0, ksize=3)
    gy = cv2.Sobel(d_blur, cv2.CV_32F, 0, 1, ksize=3)
    grad = np.hypot(gx, gy) / np.maximum(d_blur, 0.25)
    conf_low = np.exp(-2.8 * grad) * np.clip(1.05 - 0.14 * d_blur, 0.15, 0.95)
    conf_low[~v_low] = 0.0

    # Upsample to 320x240 like mobile client mesh/point fusion
    mid_w, mid_h = min(320, orig_w), min(240, orig_h)
    d_up = cv2.resize(d_noisy, (mid_w, mid_h), interpolation=cv2.INTER_LINEAR)
    v_up = cv2.resize(v_low.astype(np.float32), (mid_w, mid_h), interpolation=cv2.INTER_LINEAR) > 0.55
    conf_up = cv2.resize(conf_low, (mid_w, mid_h), interpolation=cv2.INTER_LINEAR)
    d_up[~v_up] = 0.0
    conf_up[~v_up] = 0.0
    return d_up, np.clip(conf_up, 0.0, 1.0).astype(np.float32)


def run_arcore_sim_depth(
    scene_dir: Path,
    intr: CameraIntrinsics,
    max_points: int = 120_000,
) -> dict[str, Any]:
    """Run simulated mobile ARCore 160x90 depth fusion baseline."""
    if torch.cuda.is_available():
        torch.cuda.empty_cache()
        torch.cuda.reset_peak_memory_stats()

    t0 = time.perf_counter()
    frames = load_rgbd_frames(scene_dir, split="input")
    rng = np.random.default_rng(202604)

    all_pts: list[np.ndarray] = []
    all_cols: list[np.ndarray] = []
    all_conf: list[np.ndarray] = []

    for fr in frames:
        rgb = read_rgb_image(fr.rgb_abs_path)
        gt_depth = read_depth_meters(fr.gt_depth_abs_path, max_depth_m=6.0)
        sim_depth, sim_conf = _simulate_arcore_depth(gt_depth, rng)
        valid = (sim_depth > 0.25) & (sim_depth < 6.0) & (sim_conf > 0.12)

        pts, cols, conf = unproject_depth_map(
            depth_m=sim_depth,
            rgb=rgb,
            intr=intr,
            pose_wc=fr.pose_wc,
            valid_mask=valid,
            confidence_map=sim_conf,
            stride=1,
        )
        if len(pts) > 0:
            all_pts.append(pts)
            all_cols.append(cols)
            all_conf.append(conf)

    pts_cat = np.concatenate(all_pts, axis=0)
    cols_cat = np.concatenate(all_cols, axis=0)
    conf_cat = np.concatenate(all_conf, axis=0)

    pts_v, cols_v, conf_v = voxel_downsample_pointcloud(
        pts_cat,
        cols_cat,
        conf_cat,
        voxel_size=0.012,
        max_points=max_points,
        min_voxel_points=1,
    )
    pts_v, cols_v, conf_v = statistical_outlier_removal(
        pts_v,
        cols_v,
        conf_v,
        k=12,
        std_ratio=2.4,
        max_mean_dist=0.14,
    )

    build_time_sec = time.perf_counter() - t0
    peak_vram_mb = (
        float(torch.cuda.max_memory_allocated()) / (1024.0 * 1024.0)
        if torch.cuda.is_available()
        else 0.0
    )

    return {
        "method_id": "arcore_sim_depth",
        "display_name": "ARCore Mobile Depth (160x90 Sim)",
        "display_name_zh": "移动端 ARCore 深度基线（160×90模拟）",
        "description": "Simulates mobile ARCore 160x90 low-res depth with edge bleeding, range noise, and slight scale drift.",
        "category": "baseline_mobile",
        "uses_gt_depth": True,
        "points": pts_v,
        "colors": cols_v,
        "confidence": conf_v,
        "build_time_sec": build_time_sec,
        "peak_vram_mb": peak_vram_mb,
        "point_radius": 2,
    }
