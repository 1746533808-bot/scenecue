"""Method 4: True GPU Plane-Sweep Multi-View Stereo (`gpu_planesweep_mvs`).

STRICT ZERO GT-DEPTH LEAKAGE:
  - Uses ONLY `load_rgb_only_inputs()` (RGB images + known camera poses & intrinsics).
  - Automatically estimates scene depth bounds from pure RGB SIFT triangulation.
  - Builds a PyTorch CUDA Plane-Sweep Cost Volume (ZNCC + RGB L1 + Sobel Grad L1)
    with occlusion-aware Best-K view selection, edge-aware bilateral cost filtering,
    sub-pixel parabolic inverse-depth extraction, and multi-view geometric depth
    consistency verification.
"""

from __future__ import annotations

import time
from pathlib import Path
from typing import Any

import cv2
import numpy as np
import torch
import torch.nn.functional as F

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


def _compute_sobel_gradients(gray_t: torch.Tensor) -> torch.Tensor:
    """Compute (N, 2, H, W) Sobel x/y gradients on GPU."""
    kx = torch.tensor(
        [[-1.0, 0.0, 1.0], [-2.0, 0.0, 2.0], [-1.0, 0.0, 1.0]],
        device=gray_t.device,
        dtype=gray_t.dtype,
    ).view(1, 1, 3, 3) / 4.0
    ky = torch.tensor(
        [[-1.0, -2.0, -1.0], [0.0, 0.0, 0.0], [1.0, 2.0, 1.0]],
        device=gray_t.device,
        dtype=gray_t.dtype,
    ).view(1, 1, 3, 3) / 4.0
    gx = F.conv2d(gray_t, kx, padding=1)
    gy = F.conv2d(gray_t, ky, padding=1)
    return torch.cat([gx, gy], dim=1)


def _select_mvs_sources(poses_wc: list[np.ndarray], max_sources: int = 6) -> list[list[int]]:
    """Select best source frames per reference frame based on baseline and viewing angle."""
    n = len(poses_wc)
    centers = [p[:3, 3] for p in poses_wc]
    forwards = [p[:3, 2] for p in poses_wc]
    out: list[list[int]] = []
    for i in range(n):
        cands: list[tuple[float, int]] = []
        for j in range(n):
            if i == j:
                continue
            baseline = float(np.linalg.norm(centers[i] - centers[j]))
            cos_ang = float(np.dot(forwards[i], forwards[j]))
            if baseline < 0.06 or baseline > 2.2 or cos_ang < 0.45:
                continue
            # Prefer moderate stereo baseline (~0.25-0.65m) and strong overlap
            score = cos_ang - 0.40 * abs(baseline - 0.38)
            cands.append((score, j))
        cands.sort(reverse=True)
        out.append([j for _, j in cands[:max_sources]])
    return out


def _bilateral_filter_cost_volume(
    cost_vol: torch.Tensor,
    ref_rgb: torch.Tensor,
    kernel_size: int = 5,
    sigma_color: float = 0.08,
    sigma_spatial: float = 2.0,
) -> torch.Tensor:
    """Fast GPU joint bilateral filtering of cost volume (D, H, W) guided by ref_rgb (3, H, W)."""
    D, H, W = cost_vol.shape
    pad = kernel_size // 2
    device = cost_vol.device

    # Spatial Gaussian weights (K*K,)
    yy, xx = torch.meshgrid(
        torch.arange(-pad, pad + 1, device=device, dtype=torch.float32),
        torch.arange(-pad, pad + 1, device=device, dtype=torch.float32),
        indexing="ij",
    )
    spatial_w = torch.exp(-(xx * xx + yy * yy) / (2.0 * sigma_spatial * sigma_spatial)).reshape(-1, 1, 1)

    # Color similarity weights from unfolded ref_rgb patches: (3, K*K, H*W)
    rgb_patches = F.unfold(ref_rgb.unsqueeze(0), kernel_size=kernel_size, padding=pad).view(3, kernel_size * kernel_size, H, W)
    color_diff2 = ((rgb_patches - ref_rgb.unsqueeze(1)) ** 2).sum(dim=0)  # (K*K, H, W)
    weights = spatial_w * torch.exp(-color_diff2 / (2.0 * sigma_color * sigma_color))
    weights = weights / weights.sum(dim=0, keepdim=True).clamp(min=1e-6)  # (K*K, H, W)

    # Filter depth slices in chunks to keep peak VRAM small
    filtered = torch.empty_like(cost_vol)
    chunk = 16
    for s in range(0, D, chunk):
        e = min(D, s + chunk)
        cv_chunk = cost_vol[s:e].unsqueeze(1)  # (C, 1, H, W)
        patches = F.unfold(cv_chunk, kernel_size=kernel_size, padding=pad).view(e - s, kernel_size * kernel_size, H, W)
        filtered[s:e] = (patches * weights.unsqueeze(0)).sum(dim=1)
    return filtered


def _multiview_geometric_consistency_mvs(
    depths: list[np.ndarray],
    confs: list[np.ndarray],
    poses_wc: list[np.ndarray],
    sources_list: list[list[int]],
    intr: CameraIntrinsics,
) -> tuple[list[np.ndarray], list[np.ndarray]]:
    """MVSNet/COLMAP-style geometric forward-backward reprojection consistency filter."""
    poses_cw = [np.linalg.inv(p) for p in poses_wc]
    h, w = depths[0].shape
    ys, xs = np.mgrid[0:h, 0:w].astype(np.float32)
    rx = (xs - intr.cx) / intr.fx
    ry = (ys - intr.cy) / intr.fy

    valid_masks: list[np.ndarray] = []
    final_confs: list[np.ndarray] = []

    for i in range(len(depths)):
        di = depths[i]
        ci = confs[i]
        disc_ok = filter_depth_discontinuities(di, rel_grad_thresh=0.055, min_depth_m=0.25, max_depth_m=6.5)

        R_wi = poses_wc[i][:3, :3].astype(np.float32)
        t_wi = poses_wc[i][:3, 3].astype(np.float32)
        R_ci = poses_cw[i][:3, :3].astype(np.float32)
        t_ci = poses_cw[i][:3, 3].astype(np.float32)

        pc_i = np.stack([rx * di, ry * di, di], axis=-1).reshape(-1, 3)
        pw = pc_i @ R_wi.T + t_wi
        u_orig = xs.reshape(-1)
        v_orig = ys.reshape(-1)
        z_orig = di.reshape(-1)

        geo_votes = np.zeros((h * w,), dtype=np.float32)
        vis_votes = np.zeros((h * w,), dtype=np.float32)

        for j in sources_list[i]:
            R_cj = poses_cw[j][:3, :3].astype(np.float32)
            t_cj = poses_cw[j][:3, 3].astype(np.float32)
            R_wj = poses_wc[j][:3, :3].astype(np.float32)
            t_wj = poses_wc[j][:3, 3].astype(np.float32)

            pc_j = pw @ R_cj.T + t_cj
            zj = pc_j[:, 2]
            uj = intr.fx * pc_j[:, 0] / np.maximum(zj, 1e-5) + intr.cx
            vj = intr.fy * pc_j[:, 1] / np.maximum(zj, 1e-5) + intr.cy

            in_v = (zj > 0.25) & (uj >= 1.0) & (uj < w - 2.0) & (vj >= 1.0) & (vj < h - 2.0)
            idx = np.nonzero(in_v)[0]
            if len(idx) == 0:
                continue

            u_j_s = uj[idx]
            v_j_s = vj[idx]
            # Bilinear sample depth in source view j
            u0 = np.floor(u_j_s).astype(np.int32)
            v0 = np.floor(v_j_s).astype(np.int32)
            du = u_j_s - u0
            dv = v_j_s - v0
            dj = depths[j]
            z_j_map = (
                dj[v0, u0] * (1.0 - du) * (1.0 - dv)
                + dj[v0, u0 + 1] * du * (1.0 - dv)
                + dj[v0 + 1, u0] * (1.0 - du) * dv
                + dj[v0 + 1, u0 + 1] * du * dv
            )

            # Reproject source depth back to reference camera i
            pc_j_re = np.stack(
                [(u_j_s - intr.cx) * z_j_map / intr.fx, (v_j_s - intr.cy) * z_j_map / intr.fy, z_j_map],
                axis=1,
            )
            pw_j = pc_j_re @ R_wj.T + t_wj
            pc_i_re = pw_j @ R_ci.T + t_ci
            zi_re = pc_i_re[:, 2]
            ui_re = intr.fx * pc_i_re[:, 0] / np.maximum(zi_re, 1e-5) + intr.cx
            vi_re = intr.fy * pc_i_re[:, 1] / np.maximum(zi_re, 1e-5) + intr.cy

            reproj_err = np.hypot(ui_re - u_orig[idx], vi_re - v_orig[idx])
            rel_depth_err = np.abs(zi_re - z_orig[idx]) / np.maximum(z_orig[idx], 0.1)

            vis_votes[idx] += 1.0
            ok = (reproj_err < 1.35) & (rel_depth_err < 0.025)
            geo_votes[idx] += ok.astype(np.float32)

        geo_2d = geo_votes.reshape(h, w)
        vis_2d = vis_votes.reshape(h, w)

        # Require >=2 geometrically consistent views with solid photometric confidence
        keep = disc_ok & (
            ((geo_2d >= 2.0) & (ci >= 0.40))
            | ((geo_2d >= 3.0) & (ci >= 0.28))
            | ((geo_2d >= 1.0) & (ci >= 0.66))
        )
        geo_ratio = geo_2d / np.maximum(vis_2d, 1.0)
        out_conf = np.clip(0.55 * ci + 0.45 * np.clip(geo_ratio, 0.0, 1.0), 0.0, 1.0)
        out_conf[~keep] = 0.0

        valid_masks.append(keep)
        final_confs.append(out_conf.astype(np.float32))

    return valid_masks, final_confs


def run_gpu_planesweep_mvs(
    scene_dir: Path,
    intr: CameraIntrinsics,
    work_width: int = 320,
    work_height: int = 240,
    num_planes: int = 112,
    max_points: int = 120_000,
) -> dict[str, Any]:
    """Run true PyTorch CUDA Plane-Sweep Cost Volume MVS using ONLY RGB + Pose."""
    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    if torch.cuda.is_available():
        torch.cuda.empty_cache()
        torch.cuda.reset_peak_memory_stats()

    t0 = time.perf_counter()

    # STRICT RGB-ONLY INPUT LOADER (gt_depth_path is never loaded!)
    frames = load_rgb_only_inputs(scene_dir)
    n_frames = len(frames)

    # 1. Estimate depth range purely from RGB SIFT triangulation (ZERO GT depth!)
    tri = triangulate_sparse_rgb_points(frames, intr, max_features=3000)
    p02, _, p98 = tri["depth_percentiles"]
    d_min = max(0.30, p02 * 0.78)
    d_max = min(4.8, max(p98 * 1.18, 2.2))

    intr_w = intr.scaled(work_width, work_height)
    H, W = work_height, work_width

    # Inverse-depth planes uniformly spaced (equal disparity steps!)
    inv_depths = torch.linspace(1.0 / d_max, 1.0 / d_min, num_planes, device=device, dtype=torch.float32)
    depths_planes = 1.0 / inv_depths  # (D,) descending from d_max to d_min

    # Load RGB frames onto GPU
    rgbs_u8: list[np.ndarray] = []
    rgb_list: list[torch.Tensor] = []
    for fr in frames:
        rgb_full = read_rgb_image(fr.rgb_abs_path)
        rgb_w = cv2.resize(rgb_full, (W, H), interpolation=cv2.INTER_AREA)
        rgbs_u8.append(rgb_w)
        t_rgb = torch.from_numpy(rgb_w).to(device=device, dtype=torch.float32).permute(2, 0, 1) / 255.0
        rgb_list.append(t_rgb)

    rgb_stack = torch.stack(rgb_list, dim=0)  # (N, 3, H, W)
    gray_stack = (
        0.299 * rgb_stack[:, 0:1] + 0.587 * rgb_stack[:, 1:2] + 0.114 * rgb_stack[:, 2:3]
    )  # (N, 1, H, W)
    grad_stack = _compute_sobel_gradients(gray_stack)  # (N, 2, H, W)
    feat_stack = torch.cat([rgb_stack, gray_stack, grad_stack], dim=1)  # (N, 6, H, W)

    # Precompute pixel rays in camera coords: (3, H, W)
    ys, xs = torch.meshgrid(
        torch.arange(H, device=device, dtype=torch.float32),
        torch.arange(W, device=device, dtype=torch.float32),
        indexing="ij",
    )
    rays = torch.stack(
        [(xs - intr_w.cx) / intr_w.fx, (ys - intr_w.cy) / intr_w.fy, torch.ones_like(xs)],
        dim=0,
    )  # (3, H, W)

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

            ref_rgb = rgb_stack[i : i + 1]  # (1, 3, H, W)
            ref_gray = gray_stack[i : i + 1]  # (1, 1, H, W)
            ref_grad = grad_stack[i : i + 1]  # (1, 2, H, W)

            mu_r = F.avg_pool2d(ref_gray, win, stride=1, padding=pad)
            var_r = (F.avg_pool2d(ref_gray * ref_gray, win, stride=1, padding=pad) - mu_r * mu_r).clamp(min=1e-5)
            std_r = torch.sqrt(var_r)

            K_src = len(srcs)
            per_src_costs = torch.ones((K_src, num_planes, H, W), device=device, dtype=torch.float16)

            for s_idx, j in enumerate(srcs):
                T_ji = poses_cw[j] @ poses_wc[i]
                R_ji = torch.from_numpy(T_ji[:3, :3]).to(device=device, dtype=torch.float32)
                t_ji = torch.from_numpy(T_ji[:3, 3]).to(device=device, dtype=torch.float32)

                # Rotate reference rays into source camera j once: (3, H, W)
                r_rot = torch.einsum("ab,bhw->ahw", R_ji, rays)
                src_feat = feat_stack[j : j + 1]  # (1, 6, H, W)

                for p_s in range(0, num_planes, chunk_planes):
                    p_e = min(num_planes, p_s + chunk_planes)
                    C = p_e - p_s
                    d_c = depths_planes[p_s:p_e].view(C, 1, 1, 1)

                    pts_j = d_c * r_rot.unsqueeze(0) + t_ji.view(1, 3, 1, 1)  # (C, 3, H, W)
                    zj = pts_j[:, 2, :, :]
                    inv_zj = 1.0 / zj.clamp(min=1e-4)
                    uj = intr_w.fx * pts_j[:, 0, :, :] * inv_zj + intr_w.cx
                    vj = intr_w.fy * pts_j[:, 1, :, :] * inv_zj + intr_w.cy

                    valid = (zj > 0.15) & (uj >= 0.0) & (uj <= W - 1.0) & (vj >= 0.0) & (vj <= H - 1.0)

                    grid_x = 2.0 * uj / (W - 1.0) - 1.0
                    grid_y = 2.0 * vj / (H - 1.0) - 1.0
                    grid = torch.stack([grid_x, grid_y], dim=-1)  # (C, H, W, 2)

                    warped = F.grid_sample(
                        src_feat.expand(C, -1, -1, -1),
                        grid,
                        mode="bilinear",
                        padding_mode="border",
                        align_corners=True,
                    )  # (C, 6, H, W)

                    w_rgb = warped[:, 0:3]
                    w_gray = warped[:, 3:4]
                    w_grad = warped[:, 4:6]

                    # 5x5 ZNCC cost
                    mu_s = F.avg_pool2d(w_gray, win, stride=1, padding=pad)
                    var_s = (F.avg_pool2d(w_gray * w_gray, win, stride=1, padding=pad) - mu_s * mu_s).clamp(min=1e-5)
                    std_s = torch.sqrt(var_s)
                    cov = F.avg_pool2d(ref_gray * w_gray, win, stride=1, padding=pad) - mu_r * mu_s
                    zncc = (cov / (std_r * std_s)).clamp(-1.0, 1.0)
                    zncc_cost = 0.5 * (1.0 - zncc)

                    # 5x5 RGB L1 + Gradient L1
                    rgb_l1 = F.avg_pool2d((ref_rgb - w_rgb).abs().mean(dim=1, keepdim=True), win, stride=1, padding=pad)
                    grad_l1 = F.avg_pool2d((ref_grad - w_grad).abs().mean(dim=1, keepdim=True), win, stride=1, padding=pad)

                    cost = (0.45 * zncc_cost + 0.35 * rgb_l1.clamp(0.0, 1.0) + 0.20 * grad_l1.clamp(0.0, 1.0)).squeeze(1)
                    cost = torch.where(valid, cost, torch.ones_like(cost))
                    per_src_costs[s_idx, p_s:p_e] = cost.to(torch.float16)

            # Occlusion-aware Best-K view selection (average of best 3 source views)
            k_best = min(3, K_src)
            agg_cost = torch.topk(per_src_costs.float(), k=k_best, dim=0, largest=False).values.mean(dim=0)  # (D, H, W)

            # Edge-aware joint bilateral filtering of cost volume (2 passes to propagate across smooth indoor surfaces)
            agg_cost = _bilateral_filter_cost_volume(agg_cost, rgb_stack[i], kernel_size=7, sigma_color=0.075, sigma_spatial=2.5)
            agg_cost = _bilateral_filter_cost_volume(agg_cost, rgb_stack[i], kernel_size=5, sigma_color=0.065, sigma_spatial=1.8)

            # Argmin + parabolic sub-pixel interpolation in inverse-depth space
            best_cost, best_idx = torch.min(agg_cost, dim=0)  # (H, W)
            idx_m = (best_idx - 1).clamp(0, num_planes - 1)
            idx_p = (best_idx + 1).clamp(0, num_planes - 1)

            c_m = agg_cost.gather(0, idx_m.unsqueeze(0)).squeeze(0)
            c_0 = best_cost
            c_p = agg_cost.gather(0, idx_p.unsqueeze(0)).squeeze(0)

            denom = (c_m - 2.0 * c_0 + c_p).clamp(min=1e-6)
            delta = 0.5 * (c_m - c_p) / denom
            # Only apply parabolic offset on interior indices
            interior = (best_idx > 0) & (best_idx < num_planes - 1)
            delta = torch.where(interior, delta.clamp(-0.5, 0.5), torch.zeros_like(delta))

            sub_idx = best_idx.float() + delta
            inv_d_step = (1.0 / d_min - 1.0 / d_max) / float(num_planes - 1)
            inv_d_est = (1.0 / d_max) + sub_idx * inv_d_step
            depth_est = (1.0 / inv_d_est.clamp(min=1.0 / d_max, max=1.0 / d_min))

            # Confidence: low cost + distinct global minimum (uniqueness margin)
            plane_ids = torch.arange(num_planes, device=device).view(num_planes, 1, 1)
            far_from_best = (plane_ids - best_idx.unsqueeze(0)).abs() >= 4
            second_best = torch.where(far_from_best, agg_cost, torch.full_like(agg_cost, 2.0)).min(dim=0).values
            margin = (second_best - best_cost).clamp(min=0.0)
            cost_conf = torch.exp(-best_cost / 0.22)
            uniq_conf = (margin / 0.08).clamp(0.0, 1.0)
            tex_conf = (std_r.squeeze(0).squeeze(0) / 0.025).clamp(0.15, 1.0)
            conf_est = (0.50 * cost_conf + 0.35 * uniq_conf + 0.15 * tex_conf).clamp(0.0, 1.0)

            depth_maps.append(depth_est.cpu().numpy().astype(np.float32))
            conf_maps.append(conf_est.cpu().numpy().astype(np.float32))

            del per_src_costs, agg_cost

    if torch.cuda.is_available():
        torch.cuda.synchronize()

    # 2. Multi-view geometric forward-backward consistency check
    valid_masks, final_confs = _multiview_geometric_consistency_mvs(
        depth_maps, conf_maps, poses_wc, sources_list, intr_w
    )

    # 3. Unproject & fuse verified 3D points
    all_pts: list[np.ndarray] = []
    all_cols: list[np.ndarray] = []
    all_conf: list[np.ndarray] = []
    for i, fr in enumerate(frames):
        pts, cols, conf = unproject_depth_map(
            depth_m=depth_maps[i],
            rgb=rgbs_u8[i],
            intr=intr_w,
            pose_wc=fr.pose_wc,
            valid_mask=valid_masks[i],
            confidence_map=final_confs[i],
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
        voxel_size=0.008,
        max_points=max_points,
        min_voxel_points=1,
    )
    pts_v, cols_v, conf_v = statistical_outlier_removal(
        pts_v,
        cols_v,
        conf_v,
        k=20,
        std_ratio=1.6,
        max_mean_dist=0.065,
    )

    build_time_sec = time.perf_counter() - t0
    peak_vram_mb = (
        float(torch.cuda.max_memory_allocated()) / (1024.0 * 1024.0)
        if torch.cuda.is_available()
        else 0.0
    )

    return {
        "method_id": "gpu_planesweep_mvs",
        "display_name": "GPU Plane-Sweep MVS (CUDA)",
        "display_name_zh": "GPU 平面扫描多视图立体（纯RGB MVS）",
        "description": f"PyTorch CUDA {num_planes}-plane inverse-depth cost-volume MVS (ZNCC+RGB+Grad, bilateral cost aggregation, geometric multi-view consistency; zero GT depth).",
        "category": "rgb_mvs",
        "uses_gt_depth": False,
        "points": pts_v,
        "colors": cols_v,
        "confidence": conf_v,
        "build_time_sec": build_time_sec,
        "peak_vram_mb": peak_vram_mb,
        "point_radius": 2,
    }
