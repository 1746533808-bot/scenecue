"""Method 3: Depth Anything V2 + RGB-Only Multi-View Metric Alignment (`depth_anything_v2_aligned`).

STRICT ZERO GT-DEPTH LEAKAGE:
  - Uses ONLY `load_rgb_only_inputs()` (RGB images + known camera poses & intrinsics).
  - Runs pretrained `Depth-Anything-V2-Base-hf` (or Small fallback) on RTX 4060 CUDA.
  - Recovers true metric scale & shift per keyframe ONLY from RGB SIFT triangulation
    with known camera baselines, followed by multi-view cross-frame consistency
    refinement and depth-discontinuity + multi-view geometric filtering.
"""

from __future__ import annotations

import time
from pathlib import Path
from typing import Any

import cv2
import numpy as np
import torch
from PIL import Image
from transformers import AutoImageProcessor, AutoModelForDepthEstimation

from .common import (
    CameraIntrinsics,
    filter_depth_discontinuities,
    load_rgb_only_inputs,
    read_rgb_image,
    statistical_outlier_removal,
    triangulate_sparse_rgb_points,
    unproject_depth_map,
    voxel_downsample_pointcloud,
)


def _fit_robust_affine_ransac(
    x: np.ndarray,
    y: np.ndarray,
    weights: np.ndarray | None = None,
    prior_ab: tuple[float, float] | None = None,
    prior_strength: float = 0.0,
    n_iter: int = 300,
    inlier_thresh: float = 0.06,
) -> tuple[float, float, float]:
    """Fit y ~= a * x + b robustly via RANSAC + Huber IRLS.

    Returns (a, b, inlier_ratio). Enforces a > 0 when fitting disparity -> 1/depth.
    """
    n = len(x)
    if n < 3:
        if prior_ab is not None:
            return prior_ab[0], prior_ab[1], 0.0
        return 1.0, 0.0, 0.0

    x = x.astype(np.float64)
    y = y.astype(np.float64)
    w = np.ones(n, dtype=np.float64) if weights is None else weights.astype(np.float64)

    rng = np.random.default_rng(42)
    best_a, best_b = (prior_ab if prior_ab is not None else (1.0, 0.0))
    best_score = -1.0

    # Adaptive inlier threshold based on y scale
    y_scale = max(float(np.median(np.abs(y))), 0.1)
    thr = max(inlier_thresh * y_scale, 0.02)

    for _ in range(n_iter):
        i0, i1 = rng.choice(n, size=2, replace=False)
        dx = x[i1] - x[i0]
        if abs(dx) < 1e-6:
            continue
        a = (y[i1] - y[i0]) / dx
        if a <= 1e-6:
            continue
        b = y[i0] - a * x[i0]
        resid = np.abs(a * x + b - y)
        inliers = resid < thr
        score = float(np.sum(w[inliers]))
        if score > best_score:
            best_score = score
            best_a, best_b = float(a), float(b)

    # Huber IRLS refinement on inliers
    a, b = best_a, best_b
    for _ in range(12):
        resid = a * x + b - y
        abs_r = np.abs(resid)
        huber_w = np.where(abs_r <= thr, 1.0, thr / np.maximum(abs_r, 1e-8))
        eff_w = w * huber_w

        # Weighted normal equations with optional prior regularization
        s_xx = float(np.sum(eff_w * x * x))
        s_x = float(np.sum(eff_w * x))
        s_1 = float(np.sum(eff_w))
        s_xy = float(np.sum(eff_w * x * y))
        s_y = float(np.sum(eff_w * y))

        if prior_ab is not None and prior_strength > 0.0:
            # Normalize prior strength relative to total data weight
            lam = float(prior_strength) * max(1.0, float(np.sum(w)) * 0.08)
            x_med = float(np.median(x))
            # Anchor both slope and value at median x
            s_xx += lam * (1.0 + x_med * x_med)
            s_x += lam * x_med
            s_1 += lam
            s_xy += lam * (prior_ab[0] + x_med * (prior_ab[0] * x_med + prior_ab[1]))
            s_y += lam * (prior_ab[0] * x_med + prior_ab[1])

        det = s_xx * s_1 - s_x * s_x
        if det <= 1e-12:
            break
        a_new = (s_1 * s_xy - s_x * s_y) / det
        b_new = (s_xx * s_y - s_x * s_xy) / det
        if a_new <= 1e-6:
            break
        a, b = float(a_new), float(b_new)

    inlier_ratio = float(np.mean(np.abs(a * x + b - y) < thr))
    return a, b, inlier_ratio


def _select_neighbor_indices(poses_wc: list[np.ndarray], max_neighbors: int = 4) -> list[list[int]]:
    """Select covisible neighboring keyframes per frame using known camera poses."""
    n = len(poses_wc)
    centers = [p[:3, 3] for p in poses_wc]
    forwards = [p[:3, 2] for p in poses_wc]
    neighbors: list[list[int]] = []
    for i in range(n):
        cands: list[tuple[float, int]] = []
        for j in range(n):
            if i == j:
                continue
            baseline = float(np.linalg.norm(centers[i] - centers[j]))
            cos_ang = float(np.dot(forwards[i], forwards[j]))
            if baseline < 0.04 or cos_ang < 0.45:
                continue
            score = cos_ang - 0.3 * abs(baseline - 0.30)
            cands.append((score, j))
        cands.sort(reverse=True)
        neighbors.append([j for _, j in cands[:max_neighbors]])
    return neighbors


def _sample_bilinear(img: np.ndarray, u: np.ndarray, v: np.ndarray) -> np.ndarray:
    """Fast bilinear sampling of 2D or 3D image at float coordinates (u, v)."""
    h, w = img.shape[:2]
    u0 = np.floor(u).astype(np.int32)
    v0 = np.floor(v).astype(np.int32)
    u1 = np.clip(u0 + 1, 0, w - 1)
    v1 = np.clip(v0 + 1, 0, h - 1)
    u0 = np.clip(u0, 0, w - 1)
    v0 = np.clip(v0, 0, h - 1)

    du = (u - u0).astype(np.float32)
    dv = (v - v0).astype(np.float32)
    if img.ndim == 3:
        du = du[:, None]
        dv = dv[:, None]

    val = (
        img[v0, u0] * (1.0 - du) * (1.0 - dv)
        + img[v0, u1] * du * (1.0 - dv)
        + img[v1, u0] * (1.0 - du) * dv
        + img[v1, u1] * du * dv
    )
    return val


def _multiview_consistency_check(
    depth_maps: list[np.ndarray],
    rgb_floats: list[np.ndarray],
    poses_wc: list[np.ndarray],
    neighbors: list[list[int]],
    intr: CameraIntrinsics,
) -> tuple[list[np.ndarray], list[np.ndarray]]:
    """Compute per-frame multi-view geometric+photometric consistency mask & confidence."""
    poses_cw = [np.linalg.inv(p) for p in poses_wc]
    h, w = depth_maps[0].shape
    ys, xs = np.mgrid[0:h, 0:w].astype(np.float32)
    ray_x = (xs - intr.cx) / intr.fx
    ray_y = (ys - intr.cy) / intr.fy

    valid_masks: list[np.ndarray] = []
    conf_maps: list[np.ndarray] = []

    for i in range(len(depth_maps)):
        di = depth_maps[i]
        disc_ok = filter_depth_discontinuities(di, rel_grad_thresh=0.048, min_depth_m=0.25, max_depth_m=55.0)

        R_wi = poses_wc[i][:3, :3].astype(np.float32)
        t_wi = poses_wc[i][:3, 3].astype(np.float32)

        # World coordinates for all pixels in frame i
        pc_i = np.stack([ray_x * di, ray_y * di, di], axis=-1).reshape(-1, 3)
        pw = pc_i @ R_wi.T + t_wi

        consistent_cnt = np.zeros((h * w,), dtype=np.float32)
        visible_cnt = np.zeros((h * w,), dtype=np.float32)
        photo_acc = np.zeros((h * w,), dtype=np.float32)
        rgb_i_flat = rgb_floats[i].reshape(-1, 3)

        for j in neighbors[i]:
            R_cj = poses_cw[j][:3, :3].astype(np.float32)
            t_cj = poses_cw[j][:3, 3].astype(np.float32)
            pc_j = pw @ R_cj.T + t_cj
            zj = pc_j[:, 2]
            uj = intr.fx * pc_j[:, 0] / np.maximum(zj, 1e-5) + intr.cx
            vj = intr.fy * pc_j[:, 1] / np.maximum(zj, 1e-5) + intr.cy

            in_view = (zj > 0.25) & (uj >= 1.0) & (uj < w - 2.0) & (vj >= 1.0) & (vj < h - 2.0)
            idx = np.nonzero(in_view)[0]
            if len(idx) == 0:
                continue

            u_sel = uj[idx]
            v_sel = vj[idx]
            z_proj = zj[idx]

            z_j_samp = _sample_bilinear(depth_maps[j], u_sel, v_sel)
            rgb_j_samp = _sample_bilinear(rgb_floats[j], u_sel, v_sel)

            rel_d = np.abs(z_proj - z_j_samp) / np.maximum(z_proj, 0.1)
            rgb_diff = np.mean(np.abs(rgb_i_flat[idx] - rgb_j_samp), axis=1)

            visible_cnt[idx] += 1.0
            geom_ok = rel_d < 0.085
            photo_ok = rgb_diff < 0.22
            both_ok = geom_ok & photo_ok

            consistent_cnt[idx] += both_ok.astype(np.float32)
            photo_acc[idx] += np.where(both_ok, np.exp(-rgb_diff / 0.14) * np.exp(-rel_d / 0.045), 0.0)

        consistent_2d = consistent_cnt.reshape(h, w)
        visible_2d = visible_cnt.reshape(h, w)
        photo_2d = photo_acc.reshape(h, w)

        # Keep pixels that agree with >=1 neighbor (or aren't contradicted when only visible in <=1 view)
        ratio = consistent_2d / np.maximum(visible_2d, 1.0)
        keep = disc_ok & ((consistent_2d >= 1.0) | (visible_2d <= 1.0))

        # Smooth confidence score in [0.15, 1.0] separating high-agreement core from edge regions
        mean_score = photo_2d / np.maximum(consistent_2d, 1.0)
        conf = np.where(
            consistent_2d > 0.0,
            0.22 + 0.45 * np.clip(ratio, 0.0, 1.0) + 0.33 * np.clip(mean_score, 0.0, 1.0),
            0.22,
        )
        conf[~keep] = 0.0
        valid_masks.append(keep)
        conf_maps.append(np.clip(conf, 0.0, 1.0).astype(np.float32))

    return valid_masks, conf_maps


def run_depth_anything_v2_aligned(
    scene_dir: Path,
    intr: CameraIntrinsics,
    model_id: str = "depth-anything/Depth-Anything-V2-Base-hf",
    max_points: int = 120_000,
) -> dict[str, Any]:
    """Run Depth Anything V2 on GPU with pure RGB+Pose triangulation metric alignment."""
    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    if torch.cuda.is_available():
        torch.cuda.empty_cache()
        torch.cuda.reset_peak_memory_stats()

    t0 = time.perf_counter()

    # STRICT RGB-ONLY INPUT LOADER (gt_depth_path is never loaded!)
    frames = load_rgb_only_inputs(scene_dir)
    n_frames = len(frames)

    # 1. Load Depth Anything V2 pretrained model on RTX 4060 (prefer local workspace cache for offline sandbox execution)
    local_base = Path(__file__).resolve().parent / ".hf_cache" / "Depth-Anything-V2-Base-hf"
    local_small = Path(__file__).resolve().parent / ".hf_cache" / "Depth-Anything-V2-Small-hf"
    candidates = [
        (str(local_base), "Depth-Anything-V2-Base-hf", True),
        (str(local_small), "Depth-Anything-V2-Small-hf", True),
        (model_id, model_id.split("/")[-1], False),
        ("depth-anything/Depth-Anything-V2-Small-hf", "Depth-Anything-V2-Small-hf", False),
    ]
    processor = None
    model = None
    used_model = model_id.split("/")[-1]
    last_err: Exception | None = None
    for src, label, is_local in candidates:
        if is_local and not Path(src).exists():
            continue
        try:
            processor = AutoImageProcessor.from_pretrained(src, local_files_only=is_local)
            model = AutoModelForDepthEstimation.from_pretrained(src, local_files_only=is_local).to(device).eval()
            used_model = label
            break
        except Exception as exc:
            last_err = exc
    if model is None or processor is None:
        raise RuntimeError(f"Failed to load Depth Anything V2 model: {last_err}")

    rgbs: list[np.ndarray] = []
    rgb_floats: list[np.ndarray] = []
    raw_disps: list[np.ndarray] = []

    with torch.inference_mode():
        for fr in frames:
            rgb = read_rgb_image(fr.rgb_abs_path)
            if rgb.shape[1] != intr.width or rgb.shape[0] != intr.height:
                rgb = cv2.resize(rgb, (intr.width, intr.height), interpolation=cv2.INTER_AREA)
            rgbs.append(rgb)
            rgb_floats.append(rgb.astype(np.float32) / 255.0)

            pil_img = Image.fromarray(rgb)
            inputs = processor(images=pil_img, return_tensors="pt")
            inputs = {k: v.to(device) for k, v in inputs.items()}
            with torch.amp.autocast(device_type=device.type, dtype=torch.float16, enabled=(device.type == "cuda")):
                outputs = model(**inputs)
                pred = outputs.predicted_depth  # (1, h', w')
            pred_up = torch.nn.functional.interpolate(
                pred.unsqueeze(1).float(),
                size=(intr.height, intr.width),
                mode="bicubic",
                align_corners=False,
            ).squeeze(0).squeeze(0)
            disp = pred_up.cpu().numpy().astype(np.float32)
            # Normalize raw prediction mildly per frame? NO — keep native scale so global prior holds!
            raw_disps.append(disp)

    # Free model VRAM immediately after inference while keeping peak VRAM stats intact
    del model
    del processor
    if torch.cuda.is_available():
        torch.cuda.synchronize()

    # 2. Pure RGB + Pose SIFT triangulation (ZERO GT depth!)
    tri = triangulate_sparse_rgb_points(frames, intr, max_features=2200 if n_frames >= 32 else 4000, max_depth_m=45.0)
    per_frame_obs = tri["per_frame_obs"]
    p02, _, p98 = tri["depth_percentiles"]
    d_min = max(0.25, p02 * 0.65)
    d_max = max(p98 * 1.5, 4.0)

    # Collect global (disp, 1/z_tri) pairs across all keyframes
    glob_x: list[np.ndarray] = []
    glob_y: list[np.ndarray] = []
    glob_w: list[np.ndarray] = []
    frame_xyw: list[tuple[np.ndarray, np.ndarray, np.ndarray]] = []

    for i, fr in enumerate(frames):
        obs = per_frame_obs[fr.frame_id]
        u = obs["u"]
        v = obs["v"]
        z = obs["z"]
        par = obs["parallax_deg"]
        if len(z) > 0:
            disp_samp = _sample_bilinear(raw_disps[i], u, v)
            inv_z = 1.0 / np.maximum(z, 1e-4)
            # Weight higher-parallax triangulated points more strongly
            w_pts = np.clip(par / 10.0, 0.3, 2.0)
            glob_x.append(disp_samp)
            glob_y.append(inv_z)
            glob_w.append(w_pts)
            frame_xyw.append((disp_samp, inv_z, w_pts))
        else:
            frame_xyw.append((np.zeros((0,), np.float32), np.zeros((0,), np.float32), np.zeros((0,), np.float32)))

    if glob_x:
        gx = np.concatenate(glob_x)
        gy = np.concatenate(glob_y)
        gw = np.concatenate(glob_w)
        a_glob, b_glob, _ = _fit_robust_affine_ransac(gx, gy, weights=gw, n_iter=400, inlier_thresh=0.08)
    else:
        a_glob, b_glob = 1.0 / max(float(np.median(raw_disps[0])), 1e-3), 0.0

    # Round 1: Per-frame robust scale+shift aligned to RGB triangulated anchors
    ab_params: list[tuple[float, float]] = []
    for i in range(n_frames):
        fx_i, fy_i, fw_i = frame_xyw[i]
        if len(fx_i) >= 15:
            ai, bi, _ = _fit_robust_affine_ransac(
                fx_i,
                fy_i,
                weights=fw_i,
                prior_ab=(a_glob, b_glob),
                prior_strength=0.15,
                n_iter=300,
                inlier_thresh=0.06,
            )
            ab_params.append((ai, bi))
        else:
            ab_params.append((a_glob, b_glob))

    def _disps_to_depths(params: list[tuple[float, float]]) -> list[np.ndarray]:
        out: list[np.ndarray] = []
        inv_min = 1.0 / d_max
        inv_max = 1.0 / d_min
        for i in range(n_frames):
            ai, bi = params[i]
            inv_d = np.clip(ai * raw_disps[i] + bi, inv_min, inv_max)
            out.append((1.0 / inv_d).astype(np.float32))
        return out

    poses_wc = [fr.pose_wc for fr in frames]
    poses_cw = [np.linalg.inv(p) for p in poses_wc]
    neighbors = _select_neighbor_indices(poses_wc, max_neighbors=4)

    # Round 2: Cross-frame photometric+geometric consistency joint refinement
    # Aligns scale/shift across overlapping views without ever touching GT depth!
    stride_ref = 8
    ys_s, xs_s = np.mgrid[0:intr.height:stride_ref, 0:intr.width:stride_ref].astype(np.float32)
    rx_s = (xs_s - intr.cx) / intr.fx
    ry_s = (ys_s - intr.cy) / intr.fy

    for _round in range(2):
        curr_depths = _disps_to_depths(ab_params)
        new_params: list[tuple[float, float]] = []
        for i in range(n_frames):
            fx_i, fy_i, fw_i = frame_xyw[i]
            xs_all = [fx_i] if len(fx_i) > 0 else []
            ys_all = [fy_i] if len(fy_i) > 0 else []
            ws_all = [fw_i * 2.5] if len(fw_i) > 0 else []  # Anchor to triangulated metric scale

            di_s = curr_depths[i][::stride_ref, ::stride_ref]
            disp_i_s = raw_disps[i][::stride_ref, ::stride_ref].reshape(-1)
            rgb_i_s = rgb_floats[i][::stride_ref, ::stride_ref].reshape(-1, 3)

            R_wi = poses_wc[i][:3, :3].astype(np.float32)
            t_wi = poses_wc[i][:3, 3].astype(np.float32)
            pc_i = np.stack([rx_s * di_s, ry_s * di_s, di_s], axis=-1).reshape(-1, 3)
            pw = pc_i @ R_wi.T + t_wi

            for j in neighbors[i]:
                R_cj = poses_cw[j][:3, :3].astype(np.float32)
                t_cj = poses_cw[j][:3, 3].astype(np.float32)
                pc_j = pw @ R_cj.T + t_cj
                zj = pc_j[:, 2]
                uj = intr.fx * pc_j[:, 0] / np.maximum(zj, 1e-5) + intr.cx
                vj = intr.fy * pc_j[:, 1] / np.maximum(zj, 1e-5) + intr.cy
                in_v = (zj > d_min) & (zj < d_max) & (uj >= 1.0) & (uj < intr.width - 2.0) & (vj >= 1.0) & (vj < intr.height - 2.0)
                idx = np.nonzero(in_v)[0]
                if len(idx) < 20:
                    continue
                zj_map = _sample_bilinear(curr_depths[j], uj[idx], vj[idx])
                rgb_j_samp = _sample_bilinear(rgb_floats[j], uj[idx], vj[idx])
                rgb_diff = np.mean(np.abs(rgb_i_s[idx] - rgb_j_samp), axis=1)
                rel_d = np.abs(zj[idx] - zj_map) / np.maximum(zj_map, 0.1)

                ok = (rgb_diff < 0.08) & (rel_d < 0.12)
                if int(ok.sum()) < 15:
                    continue

                # Project neighbor's metric 3D point back into frame i to get implied depth in frame i
                idx_ok = idx[ok]
                u_ok = uj[idx_ok]
                v_ok = vj[idx_ok]
                z_ok = zj_map[ok]
                pc_j_3d = np.stack(
                    [(u_ok - intr.cx) * z_ok / intr.fx, (v_ok - intr.cy) * z_ok / intr.fy, z_ok],
                    axis=1,
                )
                R_wj = poses_wc[j][:3, :3].astype(np.float32)
                t_wj = poses_wc[j][:3, 3].astype(np.float32)
                pw_j = pc_j_3d @ R_wj.T + t_wj
                R_ci = poses_cw[i][:3, :3].astype(np.float32)
                t_ci = poses_cw[i][:3, 3].astype(np.float32)
                z_in_i = (pw_j @ R_ci.T + t_ci)[:, 2]
                valid_zi = (z_in_i > d_min) & (z_in_i < d_max)
                if np.any(valid_zi):
                    xs_all.append(disp_i_s[idx_ok[valid_zi]])
                    ys_all.append(1.0 / z_in_i[valid_zi])
                    ws_all.append(np.full((int(valid_zi.sum()),), 0.18, dtype=np.float32))

            if xs_all:
                ai, bi, _ = _fit_robust_affine_ransac(
                    np.concatenate(xs_all),
                    np.concatenate(ys_all),
                    weights=np.concatenate(ws_all),
                    prior_ab=ab_params[i],
                    prior_strength=0.10,
                    n_iter=200,
                    inlier_thresh=0.05,
                )
                new_params.append((ai, bi))
            else:
                new_params.append(ab_params[i])
        ab_params = new_params

    metric_depths = _disps_to_depths(ab_params)

    # 3. Multi-view consistency filtering & confidence estimation
    valid_masks, conf_maps = _multiview_consistency_check(
        metric_depths, rgb_floats, poses_wc, neighbors, intr
    )

    # 4. Unproject and fuse into clean 3D point cloud
    stride_unproj = 2 if n_frames >= 28 else 1
    all_pts: list[np.ndarray] = []
    all_cols: list[np.ndarray] = []
    all_conf: list[np.ndarray] = []
    for i, fr in enumerate(frames):
        pts, cols, conf = unproject_depth_map(
            depth_m=metric_depths[i],
            rgb=rgbs[i],
            intr=intr,
            pose_wc=fr.pose_wc,
            valid_mask=valid_masks[i],
            confidence_map=conf_maps[i],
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
        std_ratio=2.2,
        max_mean_dist=0.10,
    )

    build_time_sec = time.perf_counter() - t0
    peak_vram_mb = (
        float(torch.cuda.max_memory_allocated()) / (1024.0 * 1024.0)
        if torch.cuda.is_available()
        else 0.0
    )

    return {
        "method_id": "depth_anything_v2_aligned",
        "display_name": "Depth Anything V2 + RGB Metric Align",
        "display_name_zh": "Depth Anything V2（纯RGB三角化尺度对齐）",
        "description": f"Pretrained {used_model.split('/')[-1]} monocular depth on RTX 4060, scale/shift aligned using ONLY RGB SIFT triangulation + multi-view consistency (zero GT depth).",
        "category": "rgb_monocular_aligned",
        "uses_gt_depth": False,
        "points": pts_v,
        "colors": cols_v,
        "confidence": conf_v,
        "build_time_sec": build_time_sec,
        "peak_vram_mb": peak_vram_mb,
        "point_radius": 2,
    }
