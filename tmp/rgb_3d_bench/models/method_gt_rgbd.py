"""Method 1: GT RGB-D Reference Oracle (`gt_rgbd`).

Fuses Ground-Truth RGB-D input frames into a clean 3D point cloud.
Serves as the upper-bound reference for the benchmark (`uses_gt_depth=True`).
"""

from __future__ import annotations

import time
from pathlib import Path
from typing import Any

import numpy as np
import torch

from .common import (
    CameraIntrinsics,
    filter_depth_discontinuities,
    load_rgbd_frames,
    read_depth_meters,
    read_rgb_image,
    statistical_outlier_removal,
    unproject_depth_map,
    voxel_downsample_pointcloud,
)


def run_gt_rgbd(
    scene_dir: Path,
    intr: CameraIntrinsics,
    max_points: int = 120_000,
) -> dict[str, Any]:
    """Fuse GT RGB-D input frames into the reference oracle point cloud."""
    if torch.cuda.is_available():
        torch.cuda.empty_cache()
        torch.cuda.reset_peak_memory_stats()

    t0 = time.perf_counter()
    frames = load_rgbd_frames(scene_dir, split="input")

    all_pts: list[np.ndarray] = []
    all_cols: list[np.ndarray] = []
    all_conf: list[np.ndarray] = []

    stride_unproj = 2 if len(frames) >= 28 else 1
    for fr in frames:
        rgb = read_rgb_image(fr.rgb_abs_path)
        depth_m = read_depth_meters(fr.gt_depth_abs_path, max_depth_m=6.0)
        valid = filter_depth_discontinuities(
            depth_m,
            rel_grad_thresh=0.055,
            min_depth_m=0.25,
            max_depth_m=6.0,
        )
        # Higher confidence for closer, cleaner sensor readings
        conf_map = np.clip(1.05 - 0.06 * depth_m, 0.70, 1.0).astype(np.float32)

        pts, cols, conf = unproject_depth_map(
            depth_m=depth_m,
            rgb=rgb,
            intr=intr,
            pose_wc=fr.pose_wc,
            valid_mask=valid,
            confidence_map=conf_map,
            stride=stride_unproj,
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
        voxel_size=0.008,
        max_points=max_points,
        min_voxel_points=1,
    )
    pts_v, cols_v, conf_v = statistical_outlier_removal(
        pts_v,
        cols_v,
        conf_v,
        k=16,
        std_ratio=2.5,
        max_mean_dist=0.10,
    )

    build_time_sec = time.perf_counter() - t0
    peak_vram_mb = (
        float(torch.cuda.max_memory_allocated()) / (1024.0 * 1024.0)
        if torch.cuda.is_available()
        else 0.0
    )

    return {
        "method_id": "gt_rgbd",
        "display_name": "GT RGB-D (Reference Oracle)",
        "display_name_zh": "真值 RGB-D 融合（参考上限）",
        "description": "Upper-bound reference fused directly from sensor ground-truth RGB-D keyframes with discontinuity filtering.",
        "category": "reference_gt",
        "uses_gt_depth": True,
        "points": pts_v,
        "colors": cols_v,
        "confidence": conf_v,
        "build_time_sec": build_time_sec,
        "peak_vram_mb": peak_vram_mb,
        "point_radius": 2,
    }
