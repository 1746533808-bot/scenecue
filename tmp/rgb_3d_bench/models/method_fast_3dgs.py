"""Method 6: Fast Pure-RGB 3D Gaussian Splatting (`fast_3dgs`).

STRICT ZERO GT-DEPTH LEAKAGE:
  - Uses ONLY `load_rgb_only_inputs()` (RGB images + known camera poses & intrinsics).
  - Initializes 3D Gaussians cleanly from pure-RGB SIFT triangulation + Depth Anything V2
    metric-aligned depth (skipping COLMAP completely!).
  - Optimizes anisotropic 3D Gaussians (means, scales, wxyz quats, RGB colors, opacities)
    on RTX 4060 CUDA via NVIDIA Warp tile-based differentiable rasterizer with
    L1 + D-SSIM loss, coarse-to-fine resolution schedule, and adaptive densification/pruning.
  - Produces smooth, continuous, game-like novel views in ~30-60 seconds on 8GB VRAM.
"""

from __future__ import annotations

import math
import time
from pathlib import Path
from typing import Any

import cv2
import numpy as np
import torch
import torch.nn.functional as F
from PIL import Image
from scipy.spatial import cKDTree
from transformers import AutoImageProcessor, AutoModelForDepthEstimation

from .common import (
    CameraIntrinsics,
    filter_depth_discontinuities,
    load_rgb_only_inputs,
    read_rgb_image,
    triangulate_sparse_rgb_points,
    unproject_depth_map,
    voxel_downsample_pointcloud,
)
from .gsplat_warp import project_and_rasterize_3dgs
from .method_depth_anything import _fit_robust_affine_ransac, _sample_bilinear


def _make_gaussian_window(window_size: int, channels: int, device: torch.device) -> torch.Tensor:
    sigma = 1.5
    coords = torch.arange(window_size, device=device, dtype=torch.float32) - window_size // 2
    g = torch.exp(-(coords ** 2) / (2.0 * sigma * sigma))
    g = g / g.sum()
    w2d = (g[:, None] * g[None, :]).unsqueeze(0).unsqueeze(0)
    return w2d.expand(channels, 1, window_size, window_size).contiguous()


def _fast_dssim_loss(pred_hwc: torch.Tensor, target_hwc: torch.Tensor, window: torch.Tensor) -> torch.Tensor:
    """Fast GPU 11x11 windowed D-SSIM loss = (1 - SSIM) / 2."""
    x = pred_hwc.permute(2, 0, 1).unsqueeze(0)
    y = target_hwc.permute(2, 0, 1).unsqueeze(0)
    pad = window.shape[-1] // 2
    mu_x = F.conv2d(x, window, padding=pad, groups=3)
    mu_y = F.conv2d(y, window, padding=pad, groups=3)
    mu_x2 = mu_x * mu_x
    mu_y2 = mu_y * mu_y
    mu_xy = mu_x * mu_y

    sig_x2 = F.conv2d(x * x, window, padding=pad, groups=3) - mu_x2
    sig_y2 = F.conv2d(y * y, window, padding=pad, groups=3) - mu_y2
    sig_xy = F.conv2d(x * y, window, padding=pad, groups=3) - mu_xy

    c1 = 0.01 ** 2
    c2 = 0.03 ** 2
    ssim_map = ((2.0 * mu_xy + c1) * (2.0 * sig_xy + c2)) / (
        (mu_x2 + mu_y2 + c1) * (sig_x2 + sig_y2 + c2).clamp(min=1e-6)
    )
    return (1.0 - ssim_map.mean()) * 0.5


def _initialize_gaussians_pure_rgb(
    frames: list[Any],
    rgbs: list[np.ndarray],
    intr: CameraIntrinsics,
    device: torch.device,
    target_init_points: int = 110_000,
    is_outdoor: bool = False,
) -> tuple[np.ndarray, np.ndarray, np.ndarray, float]:
    """Pure RGB + Pose initialization using Depth Anything V2 aligned to RGB SIFT triangulation.

    ZERO GT depth used! Returns (means [N,3], colors_01 [N,3], scales [N,3], scene_extent_m).
    """
    n_frames = len(frames)

    # 1. Estimate camera trajectory extent
    cam_centers = np.stack([fr.pose_wc[:3, 3] for fr in frames], axis=0)
    cam_span = float(np.linalg.norm(cam_centers.max(axis=0) - cam_centers.min(axis=0)))
    scene_extent = max(cam_span, 1.5)

    # 2. Pure RGB SIFT triangulation for metric depth anchors
    max_feats = 2200 if n_frames >= 32 else 3500
    tri = triangulate_sparse_rgb_points(
        frames,
        intr,
        max_features=max_feats,
        min_parallax_deg=1.8,
        max_reproj_err_px=2.5,
        min_depth_m=0.25,
        max_depth_m=60.0 if is_outdoor else 15.0,
    )
    per_frame_obs = tri["per_frame_obs"]
    tri_pts = tri["points_w"]
    p02, p50, p98 = tri["depth_percentiles"]

    d_min = max(0.22, p02 * 0.65)
    if is_outdoor:
        d_max = max(p98 * 2.5, 45.0)
    else:
        d_max = min(max(p98 * 1.45, 3.5), 14.0)

    # 3. Depth Anything V2 Base inference on RTX 4060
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
    if device.type == "cuda":
        torch.cuda.empty_cache()

    # 4. Fit global + per-frame scale & shift purely from RGB SIFT triangulation
    glob_x, glob_y, glob_w = [], [], []
    frame_xyw: list[tuple[np.ndarray, np.ndarray, np.ndarray]] = []
    for i, fr in enumerate(frames):
        obs = per_frame_obs[fr.frame_id]
        if len(obs["z"]) > 0:
            disp_s = _sample_bilinear(raw_disps[i], obs["u"], obs["v"])
            inv_z = 1.0 / np.maximum(obs["z"], 1e-4)
            w_pts = np.clip(obs["parallax_deg"] / 8.0, 0.3, 2.0)
            glob_x.append(disp_s)
            glob_y.append(inv_z)
            glob_w.append(w_pts)
            frame_xyw.append((disp_s, inv_z, w_pts))
        else:
            frame_xyw.append((np.zeros((0,), np.float32), np.zeros((0,), np.float32), np.zeros((0,), np.float32)))

    if glob_x:
        a_glob, b_glob, _ = _fit_robust_affine_ransac(
            np.concatenate(glob_x), np.concatenate(glob_y), weights=np.concatenate(glob_w), n_iter=400, inlier_thresh=0.08
        )
    else:
        a_glob = 1.0 / max(float(np.median(raw_disps[0])) * max(p50, 1.5), 1e-3)
        b_glob = 0.0

    inv_min = 1.0 / d_max
    inv_max = 1.0 / d_min

    # Unproject every frame with adaptive stride to keep init fast and dense
    stride = 2 if n_frames >= 24 else 1
    all_pts, all_cols, all_conf = [], [], []
    for i, fr in enumerate(frames):
        fx_i, fy_i, fw_i = frame_xyw[i]
        if len(fx_i) >= 12:
            ai, bi, _ = _fit_robust_affine_ransac(
                fx_i, fy_i, weights=fw_i, prior_ab=(a_glob, b_glob), prior_strength=0.18, n_iter=250, inlier_thresh=0.07
            )
        else:
            ai, bi = a_glob, b_glob

        inv_d = np.clip(ai * raw_disps[i] + bi, inv_min, inv_max)
        depth_m = (1.0 / inv_d).astype(np.float32)

        # Keep even far sky/background on outdoor scenes while dropping stretched depth jumps
        valid = filter_depth_discontinuities(
            depth_m,
            rel_grad_thresh=0.065 if is_outdoor else 0.050,
            min_depth_m=d_min,
            max_depth_m=d_max * 1.01,
        )
        pts, cols, conf = unproject_depth_map(
            depth_m=depth_m,
            rgb=rgbs[i],
            intr=intr,
            pose_wc=fr.pose_wc,
            valid_mask=valid,
            stride=stride,
        )
        if len(pts) > 0:
            all_pts.append(pts)
            all_cols.append(cols)
            all_conf.append(conf)

    # Also include RGB-triangulated 3D points directly as high-precision anchors
    if len(tri_pts) > 0:
        # Sample approximate gray/mean color for triangulated points (quickly refined by 3DGS)
        tri_cols = np.full((len(tri_pts), 3), 128, dtype=np.uint8)
        tri_conf = np.ones((len(tri_pts),), dtype=np.float32)
        all_pts.append(tri_pts.astype(np.float32))
        all_cols.append(tri_cols)
        all_conf.append(tri_conf)

    pts_cat = np.concatenate(all_pts, axis=0)
    cols_cat = np.concatenate(all_cols, axis=0)
    conf_cat = np.concatenate(all_conf, axis=0)

    # Adaptive voxel size based on scene extent
    p05 = np.percentile(pts_cat, 5, axis=0)
    p95 = np.percentile(pts_cat, 95, axis=0)
    pts_extent = float(np.linalg.norm(p95 - p05))
    scene_extent = max(scene_extent, pts_extent * 0.5, 1.5)
    init_voxel = float(np.clip(pts_extent / 280.0, 0.008, 0.045))

    pts_v, cols_v, _ = voxel_downsample_pointcloud(
        pts_cat,
        cols_cat,
        conf_cat,
        voxel_size=init_voxel,
        max_points=target_init_points,
        min_voxel_points=1,
    )

    # Compute isotropic initial Gaussian scales from k-NN spacing (classic 3DGS init)
    tree = cKDTree(pts_v)
    dists, _ = tree.query(pts_v, k=min(4, len(pts_v)), workers=-1)
    nn_dist = np.mean(dists[:, 1:], axis=1)
    min_s = max(0.0025, init_voxel * 0.25)
    max_s = max(0.18, scene_extent * 0.05)
    s_init = np.clip(nn_dist * 0.72, min_s, max_s).astype(np.float32)
    scales_init = np.stack([s_init, s_init, s_init], axis=-1)
    colors_01 = (cols_v.astype(np.float32) / 255.0).clip(0.01, 0.99)

    return pts_v.astype(np.float32), colors_01, scales_init, scene_extent


def run_fast_3dgs(
    scene_dir: Path,
    intr: CameraIntrinsics,
    is_outdoor: bool = False,
    num_iters: int | None = None,
    max_gaussians: int = 180_000,
    bg_color: tuple[float, float, float] = (0.055, 0.071, 0.102),
) -> dict[str, Any]:
    """Train fast anisotropic 3D Gaussian Splatting purely from RGB + Pose on RTX 4060."""
    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    if device.type == "cuda":
        torch.cuda.empty_cache()
        torch.cuda.reset_peak_memory_stats()

    t0 = time.perf_counter()

    # STRICT RGB-ONLY INPUT LOADER (gt_depth_path is never loaded!)
    frames = load_rgb_only_inputs(scene_dir)
    n_frames = len(frames)

    rgbs_np: list[np.ndarray] = []
    for fr in frames:
        rgb = read_rgb_image(fr.rgb_abs_path)
        if rgb.shape[1] != intr.width or rgb.shape[0] != intr.height:
            rgb = cv2.resize(rgb, (intr.width, intr.height), interpolation=cv2.INTER_AREA)
        rgbs_np.append(rgb)

    # 1. Pure-RGB initialization (DA-V2 + RGB SIFT triangulation)
    init_cap = 115_000 if n_frames >= 28 else 95_000
    means_np, cols_np, scales_np, scene_extent = _initialize_gaussians_pure_rgb(
        frames, rgbs_np, intr, device=device, target_init_points=init_cap, is_outdoor=is_outdoor
    )

    # Pre-upload training images & camera matrices to GPU (full-res + half-res for coarse-to-fine)
    half_w, half_h = intr.width // 2, intr.height // 2
    intr_half = intr.scaled(half_w, half_h)

    gt_full_gpu: list[torch.Tensor] = []
    gt_half_gpu: list[torch.Tensor] = []
    R_cw_gpu: list[torch.Tensor] = []
    t_cw_gpu: list[torch.Tensor] = []

    for i, fr in enumerate(frames):
        img_full = torch.from_numpy(rgbs_np[i]).to(device=device, dtype=torch.float32) / 255.0
        gt_full_gpu.append(img_full)
        img_half = F.interpolate(
            img_full.permute(2, 0, 1).unsqueeze(0),
            size=(half_h, half_w),
            mode="area",
        ).squeeze(0).permute(1, 2, 0).contiguous()
        gt_half_gpu.append(img_half)

        pose_cw = np.linalg.inv(fr.pose_wc)
        R_cw_gpu.append(torch.from_numpy(pose_cw[:3, :3]).to(device=device, dtype=torch.float32))
        t_cw_gpu.append(torch.from_numpy(pose_cw[:3, 3]).to(device=device, dtype=torch.float32))

    # 2. Create learnable 3DGS parameters on GPU
    N0 = len(means_np)
    means = torch.nn.Parameter(torch.from_numpy(means_np).to(device=device, dtype=torch.float32))
    log_scales = torch.nn.Parameter(torch.log(torch.from_numpy(scales_np).to(device=device, dtype=torch.float32).clamp(min=1e-4)))
    quats_init = torch.zeros((N0, 4), device=device, dtype=torch.float32)
    quats_init[:, 0] = 1.0  # identity quaternion in wxyz order
    quats = torch.nn.Parameter(quats_init)
    colors = torch.nn.Parameter(torch.from_numpy(cols_np).to(device=device, dtype=torch.float32))
    # Initial opacity ~0.48 (logit ~ -0.08)
    opacity_logits = torch.nn.Parameter(torch.full((N0,), -0.08, device=device, dtype=torch.float32))

    min_scale_m = 0.0015
    max_scale_m = float(np.clip(scene_extent * 0.075, 0.12, 1.5))
    log_min_s = math.log(min_scale_m)
    log_max_s = math.log(max_scale_m)

    total_iters = num_iters if num_iters is not None else (2800 if n_frames >= 32 else 1800)
    coarse_iters = int(total_iters * 0.30)

    lr_means_init = 0.00018 * scene_extent
    lr_means_final = 0.000018 * scene_extent

    def _build_optimizer(p_means, p_lscales, p_quats, p_cols, p_opacs, cur_lr_means: float) -> torch.optim.Adam:
        return torch.optim.Adam(
            [
                {"params": [p_means], "lr": cur_lr_means, "name": "means"},
                {"params": [p_lscales], "lr": 0.0065, "name": "log_scales"},
                {"params": [p_quats], "lr": 0.0018, "name": "quats"},
                {"params": [p_cols], "lr": 0.0095, "name": "colors"},
                {"params": [p_opacs], "lr": 0.045, "name": "opacity_logits"},
            ],
            eps=1e-8,
        )

    optimizer = _build_optimizer(means, log_scales, quats, colors, opacity_logits, lr_means_init)
    ssim_win = _make_gaussian_window(11, 3, device=device)

    # Track 2D positional gradient norms for adaptive densification (clone & split)
    grad_accum = torch.zeros((N0,), device=device, dtype=torch.float32)
    grad_count = torch.zeros((N0,), device=device, dtype=torch.float32)

    rng = np.random.default_rng(2026)
    order: list[int] = []

    for step in range(total_iters):
        if not order:
            order = rng.permutation(n_frames).tolist()
        fidx = order.pop()

        # Exponential LR decay on Gaussian positions
        progress = float(step) / float(max(total_iters - 1, 1))
        cur_lr_m = lr_means_init * ((lr_means_final / lr_means_init) ** progress)
        optimizer.param_groups[0]["lr"] = cur_lr_m

        is_coarse = step < coarse_iters
        use_intr = intr_half if is_coarse else intr
        gt_img = gt_half_gpu[fidx] if is_coarse else gt_full_gpu[fidx]

        optimizer.zero_grad(set_to_none=True)

        scales_lin = torch.exp(log_scales.clamp(log_min_s, log_max_s))
        opac_lin = torch.sigmoid(opacity_logits)
        cols_lin = colors.clamp(0.0, 1.0)

        need_densify_stats = (step >= 250) and (step <= int(total_iters * 0.72))
        out = project_and_rasterize_3dgs(
            means=means,
            scales=scales_lin,
            quats_wxyz=quats,
            colors_rgb01=cols_lin,
            opacities=opac_lin,
            R_cw=R_cw_gpu[fidx],
            t_cw=t_cw_gpu[fidx],
            fx=use_intr.fx,
            fy=use_intr.fy,
            cx=use_intr.cx,
            cy=use_intr.cy,
            width=use_intr.width,
            height=use_intr.height,
            bg_color=bg_color,
            retain_xy_grad=need_densify_stats,
        )

        pred_rgb = out["rgb"]
        l1 = torch.abs(pred_rgb - gt_img).mean()
        dssim = _fast_dssim_loss(pred_rgb, gt_img, ssim_win)

        # Mild anisotropy & oversized-splat regularization prevents needle floaters
        s_max = scales_lin.max(dim=-1).values
        s_min = scales_lin.min(dim=-1).values.clamp(min=1e-5)
        reg_aniso = F.relu(s_max / s_min - 8.0).mean() * 1e-4
        reg_scale = s_max.mean() * 2e-4

        loss = 0.80 * l1 + 0.20 * dssim + reg_aniso + reg_scale
        loss.backward()

        # Accumulate normalized screen-space gradient norms for densification
        if need_densify_stats and out["xy"].grad is not None and out["vis_idx"].numel() > 0:
            with torch.no_grad():
                g_xy = out["xy"].grad
                # Normalize pixel grad to NDC-like units so coarse & full res match
                g_norm = torch.hypot(g_xy[:, 0] * (2.0 / use_intr.width), g_xy[:, 1] * (2.0 / use_intr.height))
                v_idx = out["vis_idx"]
                grad_accum.index_add_(0, v_idx, g_norm)
                grad_count.index_add_(0, v_idx, torch.ones_like(g_norm))

        optimizer.step()

        with torch.no_grad():
            colors.clamp_(0.0, 1.0)
            log_scales.clamp_(log_min_s, log_max_s)

        # Adaptive Densification (Clone + Split) & Opacity Pruning
        if step in (550, 950, 1350) and step < total_iters - 350:
            with torch.no_grad():
                avg_grad = grad_accum / grad_count.clamp(min=1.0)
                cur_scales = torch.exp(log_scales)
                cur_opac = torch.sigmoid(opacity_logits)
                max_s_cur = cur_scales.max(dim=-1).values

                # Prune near-invisible or huge degenerate floaters
                keep_mask = (cur_opac >= 0.02) & (max_s_cur <= max_scale_m * 0.98)
                if int(keep_mask.sum().item()) < 5000:
                    keep_mask = torch.ones_like(keep_mask, dtype=torch.bool)

                # Candidate densification points
                grad_thr = 0.00035 if is_outdoor else 0.00028
                split_scale_thr = scene_extent * 0.014
                high_g = keep_mask & (grad_count >= 2.0) & (avg_grad > grad_thr)

                clone_mask = high_g & (max_s_cur <= split_scale_thr)
                split_mask = high_g & (max_s_cur > split_scale_thr)

                budget = max(0, max_gaussians - int(keep_mask.sum().item()))
                clone_idx = torch.nonzero(clone_mask, as_tuple=False).squeeze(-1)
                split_idx = torch.nonzero(split_mask, as_tuple=False).squeeze(-1)

                # Cap additions to stay cleanly under max_gaussians budget
                if clone_idx.numel() + split_idx.numel() > budget and budget > 0:
                    all_cand = torch.cat([clone_idx, split_idx], dim=0)
                    cand_scores = avg_grad[all_cand]
                    top_k = torch.topk(cand_scores, k=min(budget, all_cand.numel())).indices
                    sel = all_cand[top_k]
                    sel_is_split = max_s_cur[sel] > split_scale_thr
                    split_idx = sel[sel_is_split]
                    clone_idx = sel[~sel_is_split]
                elif budget == 0:
                    clone_idx = clone_idx[:0]
                    split_idx = split_idx[:0]

                # Shrink originals that are split, and append clones + split children
                base_means = means[keep_mask]
                base_lscales = log_scales[keep_mask]
                base_quats = quats[keep_mask]
                base_cols = colors[keep_mask]
                base_opacs = opacity_logits[keep_mask]

                new_means_list = [base_means]
                new_lscales_list = [base_lscales]
                new_quats_list = [base_quats]
                new_cols_list = [base_cols]
                new_opacs_list = [base_opacs]

                if clone_idx.numel() > 0:
                    jitter = torch.randn((clone_idx.numel(), 3), device=device) * cur_scales[clone_idx] * 0.35
                    new_means_list.append(means[clone_idx] + jitter)
                    new_lscales_list.append(log_scales[clone_idx])
                    new_quats_list.append(quats[clone_idx])
                    new_cols_list.append(colors[clone_idx])
                    new_opacs_list.append(opacity_logits[clone_idx])

                if split_idx.numel() > 0:
                    s_child = (cur_scales[split_idx] / 1.6).clamp(min=min_scale_m)
                    offset = torch.randn((split_idx.numel(), 3), device=device) * cur_scales[split_idx] * 0.65
                    new_means_list.append(means[split_idx] + offset)
                    new_lscales_list.append(torch.log(s_child))
                    new_quats_list.append(quats[split_idx])
                    new_cols_list.append(colors[split_idx])
                    new_opacs_list.append(opacity_logits[split_idx])

                means = torch.nn.Parameter(torch.cat(new_means_list, dim=0).contiguous())
                log_scales = torch.nn.Parameter(torch.cat(new_lscales_list, dim=0).contiguous())
                quats = torch.nn.Parameter(torch.cat(new_quats_list, dim=0).contiguous())
                colors = torch.nn.Parameter(torch.cat(new_cols_list, dim=0).contiguous())
                opacity_logits = torch.nn.Parameter(torch.cat(new_opacs_list, dim=0).contiguous())

                optimizer = _build_optimizer(means, log_scales, quats, colors, opacity_logits, cur_lr_m)
                grad_accum = torch.zeros((means.shape[0],), device=device, dtype=torch.float32)
                grad_count = torch.zeros((means.shape[0],), device=device, dtype=torch.float32)

    if device.type == "cuda":
        torch.cuda.synchronize()

    # 3. Final pruning & clean export tensors
    with torch.no_grad():
        opac_final = torch.sigmoid(opacity_logits)
        scales_final = torch.exp(log_scales.clamp(log_min_s, log_max_s))
        quats_final = quats / quats.norm(dim=-1, keepdim=True).clamp(min=1e-8)
        cols_final = colors.clamp(0.0, 1.0)

        keep = opac_final >= 0.025
        if int(keep.sum().item()) < 2000:
            keep = torch.ones_like(keep, dtype=torch.bool)

        m_out = means[keep]
        s_out = scales_final[keep]
        q_out = quats_final[keep]
        c_out = cols_final[keep]
        o_out = opac_final[keep]

        # Cap to max_gaussians keeping highest-opacity Gaussians
        if m_out.shape[0] > max_gaussians:
            top_idx = torch.topk(o_out, k=max_gaussians).indices
            m_out = m_out[top_idx]
            s_out = s_out[top_idx]
            q_out = q_out[top_idx]
            c_out = c_out[top_idx]
            o_out = o_out[top_idx]

        means_res = m_out.cpu().numpy().astype(np.float32)
        scales_res = s_out.cpu().numpy().astype(np.float32)
        quats_res = q_out.cpu().numpy().astype(np.float32)
        colors_u8 = np.clip(np.round(c_out.cpu().numpy() * 255.0), 0, 255).astype(np.uint8)
        opac_res = o_out.cpu().numpy().astype(np.float32)

    build_time_sec = time.perf_counter() - t0
    peak_vram_mb = (
        float(torch.cuda.max_memory_allocated()) / (1024.0 * 1024.0)
        if device.type == "cuda"
        else 0.0
    )

    return {
        "method_id": "fast_3dgs",
        "display_name": "Fast 3D Gaussian Splatting (RGB)",
        "display_name_zh": "纯RGB · 快速3DGS（游戏级渲染）",
        "description": f"Anisotropic 3D Gaussian Splatting trained on RTX 4060 CUDA (NVIDIA Warp tile rasterizer, L1+D-SSIM, {total_iters} iters) initialized purely from RGB+Pose (zero GT depth).",
        "category": "rgb_3dgs",
        "uses_gt_depth": False,
        "has_splats": True,
        "points": means_res,
        "colors": colors_u8,
        "confidence": opac_res,
        "splats": {
            "means": means_res,
            "scales": scales_res,
            "quats": quats_res,
            "colors": colors_u8,
            "opacities": opac_res,
        },
        "build_time_sec": build_time_sec,
        "peak_vram_mb": peak_vram_mb,
        "point_radius": 2,
    }
