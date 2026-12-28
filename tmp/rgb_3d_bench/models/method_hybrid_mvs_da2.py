"""Method 5: MVS-Guided Deep Depth Fusion (`hybrid_mvs_da2_fusion`).

STRICT ZERO GT-DEPTH LEAKAGE:
  - Uses ONLY `load_rgb_only_inputs()` (RGB images + known camera poses & intrinsics).
  - Combines GPU Plane-Sweep MVS (sub-centimeter geometric accuracy on textured regions)
    with Depth Anything V2 Base (dense structure & crisp boundaries on textureless surfaces)
    via robust affine + normalized-convolution spatially-varying residual alignment.
"""

from __future__ import annotations

import time
from pathlib import Path
from typing import Any

import cv2
import numpy as np
import torch
import torch.nn.functional as F
from PIL import Image
from transformers import AutoImageProcessor, AutoModelForDepthEstimation

from .common import (
    CameraIntrinsics,
    load_rgb_only_inputs,
    read_rgb_image,
    statistical_outlier_removal,
    triangulate_sparse_rgb_points,
    unproject_depth_map,
    voxel_downsample_pointcloud,
)
from .method_depth_anything import (
    _fit_robust_affine_ransac,
    _multiview_consistency_check,
    _sample_bilinear,
    _select_neighbor_indices,
)
from .method_planesweep_mvs import (
    _bilateral_filter_cost_volume,
    _compute_sobel_gradients,
    _multiview_geometric_consistency_mvs,
    _select_mvs_sources,
)


def _compute_mvs_anchors_gpu(
    frames: list[Any],
    rgbs_full: list[np.ndarray],
    intr: CameraIntrinsics,
    d_min: float,
    d_max: float,
    device: torch.device,
    work_width: int = 320,
    work_height: int = 240,
    num_planes: int = 96,
) -> tuple[list[np.ndarray], list[np.ndarray], list[np.ndarray]]:
    """Run GPU Plane-Sweep MVS to extract high-confidence metric depth anchors."""
    intr_w = intr.scaled(work_width, work_height)
    H, W = work_height, work_width
    n_frames = len(frames)

    inv_depths = torch.linspace(1.0 / d_max, 1.0 / d_min, num_planes, device=device, dtype=torch.float32)
    depths_planes = 1.0 / inv_depths

    rgb_list: list[torch.Tensor] = []
    for rgb_full in rgbs_full:
        rgb_w = cv2.resize(rgb_full, (W, H), interpolation=cv2.INTER_AREA)
        rgb_list.append(torch.from_numpy(rgb_w).to(device=device, dtype=torch.float32).permute(2, 0, 1) / 255.0)

    rgb_stack = torch.stack(rgb_list, dim=0)
    gray_stack = 0.299 * rgb_stack[:, 0:1] + 0.587 * rgb_stack[:, 1:2] + 0.114 * rgb_stack[:, 2:3]
    grad_stack = _compute_sobel_gradients(gray_stack)
    feat_stack = torch.cat([rgb_stack, gray_stack, grad_stack], dim=1)

    ys, xs = torch.meshgrid(
        torch.arange(H, device=device, dtype=torch.float32),
        torch.arange(W, device=device, dtype=torch.float32),
        indexing="ij",
    )
    rays = torch.stack([(xs - intr_w.cx) / intr_w.fx, (ys - intr_w.cy) / intr_w.fy, torch.ones_like(xs)], dim=0)

    poses_wc = [fr.pose_wc for fr in frames]
    poses_cw = [np.linalg.inv(p) for p in poses_wc]
    sources_list = _select_mvs_sources(poses_wc, max_sources=6)

    depth_maps: list[np.ndarray] = []
    conf_maps: list[np.ndarray] = []
    chunk_planes = 16
    win = 7
    pad = win // 2

    with torch.inference_mode():
        for i in range(n_frames):
            srcs = sources_list[i]
            if not srcs:
                depth_maps.append(np.zeros((H, W), dtype=np.float32))
                conf_maps.append(np.zeros((H, W), dtype=np.float32))
                continue

            ref_rgb = rgb_stack[i : i + 1]
            ref_gray = gray_stack[i : i + 1]
            ref_grad = grad_stack[i : i + 1]
            mu_r = F.avg_pool2d(ref_gray, win, stride=1, padding=pad)
            var_r = (F.avg_pool2d(ref_gray * ref_gray, win, stride=1, padding=pad) - mu_r * mu_r).clamp(min=1e-5)
            std_r = torch.sqrt(var_r)

            K_src = len(srcs)
            per_src_costs = torch.ones((K_src, num_planes, H, W), device=device, dtype=torch.float16)

            for s_idx, j in enumerate(srcs):
                T_ji = poses_cw[j] @ poses_wc[i]
                R_ji = torch.from_numpy(T_ji[:3, :3]).to(device=device, dtype=torch.float32)
                t_ji = torch.from_numpy(T_ji[:3, 3]).to(device=device, dtype=torch.float32)
                r_rot = torch.einsum("ab,bhw->ahw", R_ji, rays)
                src_feat = feat_stack[j : j + 1]

                for p_s in range(0, num_planes, chunk_planes):
                    p_e = min(num_planes, p_s + chunk_planes)
                    C = p_e - p_s
                    d_c = depths_planes[p_s:p_e].view(C, 1, 1, 1)
                    pts_j = d_c * r_rot.unsqueeze(0) + t_ji.view(1, 3, 1, 1)
                    zj = pts_j[:, 2, :, :]
                    inv_zj = 1.0 / zj.clamp(min=1e-4)
                    uj = intr_w.fx * pts_j[:, 0, :, :] * inv_zj + intr_w.cx
                    vj = intr_w.fy * pts_j[:, 1, :, :] * inv_zj + intr_w.cy
                    valid = (zj > 0.15) & (uj >= 0.0) & (uj <= W - 1.0) & (vj >= 0.0) & (vj <= H - 1.0)

                    grid = torch.stack([2.0 * uj / (W - 1.0) - 1.0, 2.0 * vj / (H - 1.0) - 1.0], dim=-1)
                    warped = F.grid_sample(
                        src_feat.expand(C, -1, -1, -1),
                        grid,
                        mode="bilinear",
                        padding_mode="border",
                        align_corners=True,
                    )
                    w_rgb, w_gray, w_grad = warped[:, 0:3], warped[:, 3:4], warped[:, 4:6]

                    mu_s = F.avg_pool2d(w_gray, win, stride=1, padding=pad)
                    var_s = (F.avg_pool2d(w_gray * w_gray, win, stride=1, padding=pad) - mu_s * mu_s).clamp(min=1e-5)
                    std_s = torch.sqrt(var_s)
                    cov = F.avg_pool2d(ref_gray * w_gray, win, stride=1, padding=pad) - mu_r * mu_s
                    zncc_cost = 0.5 * (1.0 - (cov / (std_r * std_s)).clamp(-1.0, 1.0))

                    rgb_l1 = F.avg_pool2d((ref_rgb - w_rgb).abs().mean(dim=1, keepdim=True), win, stride=1, padding=pad)
                    grad_l1 = F.avg_pool2d((ref_grad - w_grad).abs().mean(dim=1, keepdim=True), win, stride=1, padding=pad)
                    cost = (0.45 * zncc_cost + 0.35 * rgb_l1.clamp(0.0, 1.0) + 0.20 * grad_l1.clamp(0.0, 1.0)).squeeze(1)
                    per_src_costs[s_idx, p_s:p_e] = torch.where(valid, cost, torch.ones_like(cost)).to(torch.float16)

            k_best = min(3, K_src)
            agg_cost = torch.topk(per_src_costs.float(), k=k_best, dim=0, largest=False).values.mean(dim=0)
            agg_cost = _bilateral_filter_cost_volume(agg_cost, rgb_stack[i], kernel_size=7, sigma_color=0.075, sigma_spatial=2.5)
            agg_cost = _bilateral_filter_cost_volume(agg_cost, rgb_stack[i], kernel_size=5, sigma_color=0.065, sigma_spatial=1.8)

            best_cost, best_idx = torch.min(agg_cost, dim=0)
            idx_m = (best_idx - 1).clamp(0, num_planes - 1)
            idx_p = (best_idx + 1).clamp(0, num_planes - 1)
            c_m = agg_cost.gather(0, idx_m.unsqueeze(0)).squeeze(0)
            c_p = agg_cost.gather(0, idx_p.unsqueeze(0)).squeeze(0)
            denom = (c_m - 2.0 * best_cost + c_p).clamp(min=1e-6)
            delta = torch.where(
                (best_idx > 0) & (best_idx < num_planes - 1),
                (0.5 * (c_m - c_p) / denom).clamp(-0.5, 0.5),
                torch.zeros_like(best_cost),
            )
            sub_idx = best_idx.float() + delta
            inv_d_step = (1.0 / d_min - 1.0 / d_max) / float(num_planes - 1)
            depth_est = 1.0 / ((1.0 / d_max) + sub_idx * inv_d_step).clamp(min=1.0 / d_max, max=1.0 / d_min)

            plane_ids = torch.arange(num_planes, device=device).view(num_planes, 1, 1)
            far = (plane_ids - best_idx.unsqueeze(0)).abs() >= 4
            second_best = torch.where(far, agg_cost, torch.full_like(agg_cost, 2.0)).min(dim=0).values
            margin = (second_best - best_cost).clamp(min=0.0)
            conf_est = (
                0.50 * torch.exp(-best_cost / 0.22)
                + 0.35 * (margin / 0.08).clamp(0.0, 1.0)
                + 0.15 * (std_r.squeeze(0).squeeze(0) / 0.025).clamp(0.15, 1.0)
            ).clamp(0.0, 1.0)

            depth_maps.append(depth_est.cpu().numpy().astype(np.float32))
            conf_maps.append(conf_est.cpu().numpy().astype(np.float32))
            del per_src_costs, agg_cost

    valid_masks, final_confs = _multiview_geometric_consistency_mvs(
        depth_maps, conf_maps, poses_wc, sources_list, intr_w
    )
    return depth_maps, valid_masks, final_confs


def run_hybrid_mvs_da2_fusion(
    scene_dir: Path,
    intr: CameraIntrinsics,
    max_points: int = 120_000,
) -> dict[str, Any]:
    """Run MVS-Guided Deep Depth Fusion purely from RGB + Pose (ZERO GT depth)."""
    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    if torch.cuda.is_available():
        torch.cuda.empty_cache()
        torch.cuda.reset_peak_memory_stats()

    t0 = time.perf_counter()

    # STRICT RGB-ONLY INPUT LOADER (gt_depth_path is never loaded!)
    frames = load_rgb_only_inputs(scene_dir)
    n_frames = len(frames)

    rgbs: list[np.ndarray] = []
    rgb_floats: list[np.ndarray] = []
    for fr in frames:
        rgb = read_rgb_image(fr.rgb_abs_path)
        if rgb.shape[1] != intr.width or rgb.shape[0] != intr.height:
            rgb = cv2.resize(rgb, (intr.width, intr.height), interpolation=cv2.INTER_AREA)
        rgbs.append(rgb)
        rgb_floats.append(rgb.astype(np.float32) / 255.0)

    # 1. Sparse RGB SIFT triangulation for automatic depth range & fallback anchors
    tri = triangulate_sparse_rgb_points(frames, intr, max_features=2200 if n_frames >= 32 else 3000, max_depth_m=45.0)
    per_frame_obs = tri["per_frame_obs"]
    p02, _, p98 = tri["depth_percentiles"]
    d_min = max(0.28, p02 * 0.72)
    d_max = min(15.0, max(p98 * 1.35, 3.0))

    # 2. GPU Plane-Sweep MVS for dense sub-cm metric anchors on textured regions
    mvs_depths_low, mvs_valid_low, mvs_confs_low = _compute_mvs_anchors_gpu(
        frames, rgbs, intr, d_min=d_min, d_max=d_max, device=device
    )

    # 3. Pretrained Depth Anything V2 Base on GPU for dense structure & sharp edges
    local_base = Path(__file__).resolve().parent / ".hf_cache" / "Depth-Anything-V2-Base-hf"
    src = str(local_base) if local_base.exists() else "depth-anything/Depth-Anything-V2-Base-hf"
    processor = AutoImageProcessor.from_pretrained(src, local_files_only=local_base.exists())
    model = AutoModelForDepthEstimation.from_pretrained(src, local_files_only=local_base.exists()).to(device).eval()

    raw_disps: list[np.ndarray] = []
    with torch.inference_mode():
        for rgb in rgbs:
            inputs = processor(images=Image.fromarray(rgb), return_tensors="pt")
            inputs = {k: v.to(device) for k, v in inputs.items()}
            with torch.amp.autocast(device_type=device.type, dtype=torch.float16, enabled=(device.type == "cuda")):
                pred = model(**inputs).predicted_depth
            pred_up = F.interpolate(
                pred.unsqueeze(1).float(),
                size=(intr.height, intr.width),
                mode="bicubic",
                align_corners=False,
            ).squeeze(0).squeeze(0)
            raw_disps.append(pred_up.cpu().numpy().astype(np.float32))

    del model, processor
    if torch.cuda.is_available():
        torch.cuda.synchronize()

    # 4. Fit global + per-frame affine scale/shift from dense high-conf MVS + SIFT anchors
    glob_x, glob_y, glob_w = [], [], []
    per_frame_anchors: list[tuple[np.ndarray, np.ndarray, np.ndarray]] = []

    for i, fr in enumerate(frames):
        disp_low = cv2.resize(raw_disps[i], (mvs_depths_low[i].shape[1], mvs_depths_low[i].shape[0]), interpolation=cv2.INTER_AREA)
        m_ok = mvs_valid_low[i] & (mvs_confs_low[i] >= 0.55) & (mvs_depths_low[i] > d_min) & (mvs_depths_low[i] < d_max)

        xs_i, ys_i, ws_i = [], [], []
        if int(m_ok.sum()) >= 50:
            # Subsample up to 4000 high-confidence MVS anchors per frame for fast RANSAC
            idx_flat = np.nonzero(m_ok.reshape(-1))[0]
            if len(idx_flat) > 4000:
                rng = np.random.default_rng(100 + i)
                idx_flat = rng.choice(idx_flat, size=4000, replace=False)
            d_mvs_s = mvs_depths_low[i].reshape(-1)[idx_flat]
            c_mvs_s = mvs_confs_low[i].reshape(-1)[idx_flat]
            disp_s = disp_low.reshape(-1)[idx_flat]
            xs_i.append(disp_s)
            ys_i.append(1.0 / d_mvs_s)
            ws_i.append(c_mvs_s)

        # Also add sparse SIFT triangulated anchors (high geometric reliability)
        obs = per_frame_obs[fr.frame_id]
        if len(obs["z"]) > 0:
            disp_tri = _sample_bilinear(raw_disps[i], obs["u"], obs["v"])
            xs_i.append(disp_tri)
            ys_i.append(1.0 / np.maximum(obs["z"], 1e-4))
            ws_i.append(np.clip(obs["parallax_deg"] / 8.0, 0.5, 2.5))

        if xs_i:
            xi = np.concatenate(xs_i)
            yi = np.concatenate(ys_i)
            wi = np.concatenate(ws_i)
            glob_x.append(xi)
            glob_y.append(yi)
            glob_w.append(wi)
            per_frame_anchors.append((xi, yi, wi))
        else:
            per_frame_anchors.append((np.zeros((0,), np.float32), np.zeros((0,), np.float32), np.zeros((0,), np.float32)))

    a_glob, b_glob, _ = _fit_robust_affine_ransac(
        np.concatenate(glob_x), np.concatenate(glob_y), weights=np.concatenate(glob_w), n_iter=400, inlier_thresh=0.07
    )

    # 5. Per-frame affine + spatially-varying normalized-convolution residual warp onto MVS metric geometry
    inv_min = 1.0 / d_max
    inv_max = 1.0 / d_min
    fused_depths: list[np.ndarray] = []

    for i in range(n_frames):
        xi, yi, wi = per_frame_anchors[i]
        if len(xi) >= 20:
            ai, bi, _ = _fit_robust_affine_ransac(
                xi, yi, weights=wi, prior_ab=(a_glob, b_glob), prior_strength=0.12, n_iter=300, inlier_thresh=0.05
            )
        else:
            ai, bi = a_glob, b_glob

        inv_da_full = np.clip(ai * raw_disps[i] + bi, inv_min, inv_max)

        # Compute smooth spatially-varying inverse-depth residual from high-confidence MVS pixels
        low_h, low_w = mvs_depths_low[i].shape
        inv_da_low = cv2.resize(inv_da_full, (low_w, low_h), interpolation=cv2.INTER_AREA)
        m_ok = mvs_valid_low[i] & (mvs_confs_low[i] >= 0.58) & (mvs_depths_low[i] > d_min) & (mvs_depths_low[i] < d_max)

        if int(m_ok.sum()) >= 80:
            inv_mvs_low = np.where(m_ok, 1.0 / np.maximum(mvs_depths_low[i], 0.1), inv_da_low)
            resid_low = inv_mvs_low - inv_da_low
            # Reject residual outliers (>14% relative disagreement with global affine DA2)
            inlier_r = m_ok & (np.abs(resid_low) < 0.14 * np.maximum(inv_da_low, 0.1))
            w_map = np.where(inlier_r, mvs_confs_low[i] ** 2, 0.0).astype(np.float32)
            r_weighted = np.where(inlier_r, resid_low * w_map, 0.0).astype(np.float32)

            # Multi-scale normalized convolution on coarse grid (fast & smooth, preserves DA2 sharp edges!)
            grid_w, grid_h = 80, 60
            w_coarse = cv2.resize(w_map, (grid_w, grid_h), interpolation=cv2.INTER_AREA)
            rw_coarse = cv2.resize(r_weighted, (grid_w, grid_h), interpolation=cv2.INTER_AREA)

            w_blur = cv2.GaussianBlur(w_coarse, (0, 0), sigmaX=4.5, sigmaY=4.5)
            rw_blur = cv2.GaussianBlur(rw_coarse, (0, 0), sigmaX=4.5, sigmaY=4.5)
            # Smooth residual decays gracefully to 0 in unanchored regions
            resid_coarse = rw_blur / (w_blur + 0.025)
            resid_full = cv2.resize(resid_coarse, (intr.width, intr.height), interpolation=cv2.INTER_CUBIC)
            inv_hybrid = np.clip(inv_da_full + resid_full, inv_min, inv_max)
        else:
            inv_hybrid = inv_da_full

        fused_depths.append((1.0 / inv_hybrid).astype(np.float32))

    # 6. Multi-view photometric + geometric consistency confidence check & voxel fusion
    poses_wc = [fr.pose_wc for fr in frames]
    neighbors = _select_neighbor_indices(poses_wc, max_neighbors=4)
    valid_masks, conf_maps = _multiview_consistency_check(
        fused_depths, rgb_floats, poses_wc, neighbors, intr
    )

    # Boost confidence slightly where MVS also verified the pixel geometrically
    stride_unproj = 2 if n_frames >= 28 else 1
    all_pts, all_cols, all_conf = [], [], []
    for i, fr in enumerate(frames):
        mvs_c_up = cv2.resize(mvs_confs_low[i], (intr.width, intr.height), interpolation=cv2.INTER_LINEAR)
        c_comb = np.clip(0.80 * conf_maps[i] + 0.20 * mvs_c_up, 0.0, 1.0)
        pts, cols, conf = unproject_depth_map(
            depth_m=fused_depths[i],
            rgb=rgbs[i],
            intr=intr,
            pose_wc=fr.pose_wc,
            valid_mask=valid_masks[i],
            confidence_map=c_comb,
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
        pts_cat, cols_cat, conf_cat, voxel_size=0.008, max_points=max_points, min_voxel_points=1
    )
    pts_v, cols_v, conf_v = statistical_outlier_removal(
        pts_v, cols_v, conf_v, k=16, std_ratio=2.1, max_mean_dist=0.095
    )

    build_time_sec = time.perf_counter() - t0
    peak_vram_mb = (
        float(torch.cuda.max_memory_allocated()) / (1024.0 * 1024.0)
        if torch.cuda.is_available()
        else 0.0
    )

    return {
        "method_id": "hybrid_mvs_da2_fusion",
        "display_name": "Hybrid MVS + Depth Anything V2 (RGB)",
        "display_name_zh": "多视图MVS引导深度融合（纯RGB旗舰方案）",
        "description": "SceneCue RGB-only hybrid: GPU Plane-Sweep MVS sub-cm metric anchors guide spatially-varying residual warping of Depth-Anything-V2-Base (zero GT depth).",
        "category": "rgb_hybrid",
        "uses_gt_depth": False,
        "points": pts_v,
        "colors": cols_v,
        "confidence": conf_v,
        "build_time_sec": build_time_sec,
        "peak_vram_mb": peak_vram_mb,
        "point_radius": 2,
    }
