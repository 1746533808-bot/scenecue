"""Phase 4 Research-Backed Clean 3DGS Suite (Zero GT-Depth Leakage).

Implements 3 distinct SOTA visual-quality 3DGS variants designed to eliminate
mid-air black floaters ("黑色絮絮") and dirty blotchy walls ("脏墙"):
  1. `clean_3dgs_geo`          — 2DGS Depth Distortion + Surfel Flatness + Pure-RGB
                                 Depth Prior + AbsGS + Opacity Reset + Multi-View Visibility Culling
  2. `clean_3dgs_sh2_exposure` — `clean_3dgs_geo` + Per-Image Exposure/AWB Affine Decoupling +
                                 SH Degree 2 + Edge-Aware Flat-Wall Smoothness
  3. `clean_3dgs_mcmc`         — 3DGS-MCMC [NeurIPS 2024] Opacity-Guided Dead-Gaussian Relocation
                                 + SGLD Langevin Exploration + Exposure + Depth Distortion + Flatness

STRICT ZERO GT-DEPTH LEAKAGE:
  All 3 methods exclusively use `load_rgb_only_inputs()` (RGB + pose + intrinsics).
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
from .method_fast_3dgs import _fast_dssim_loss, _make_gaussian_window


def _init_pure_rgb_with_depth_priors(
    frames: list[Any],
    rgbs: list[np.ndarray],
    intr: CameraIntrinsics,
    device: torch.device,
    target_init_points: int = 110_000,
    is_outdoor: bool = False,
) -> dict[str, Any]:
    """Pure RGB + Pose init returning initial Gaussians AND aligned pure-RGB depth prior maps.

    ZERO GT depth is ever read!
    """
    n_frames = len(frames)
    cam_centers = np.stack([fr.pose_wc[:3, 3] for fr in frames], axis=0)
    cam_span = float(np.linalg.norm(cam_centers.max(axis=0) - cam_centers.min(axis=0)))
    scene_extent = max(cam_span, 1.5)

    # 1. Pure-RGB SIFT triangulation
    max_feats = 2200 if n_frames >= 32 else 3500
    tri = triangulate_sparse_rgb_points(
        frames,
        intr,
        max_features=max_feats,
        min_parallax_deg=1.8,
        max_reproj_err_px=2.4,
        min_depth_m=0.25,
        max_depth_m=60.0 if is_outdoor else 15.0,
    )
    per_frame_obs = tri["per_frame_obs"]
    tri_pts = tri["points_w"]
    p02, p50, p98 = tri["depth_percentiles"]

    d_min = max(0.24, p02 * 0.68)
    d_max = max(p98 * 2.5, 45.0) if is_outdoor else min(max(p98 * 1.45, 3.5), 14.0)

    # 2. Pretrained Depth Anything V2 Base on GPU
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

    # 3. Robust scale+shift alignment strictly to RGB-triangulated 3D anchors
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
    stride = 2 if n_frames >= 24 else 1

    depth_priors: list[np.ndarray] = []
    depth_masks: list[np.ndarray] = []
    all_pts, all_cols, all_conf = [], [], []

    for i, fr in enumerate(frames):
        fx_i, fy_i, fw_i = frame_xyw[i]
        if len(fx_i) >= 12:
            ai, bi, _ = _fit_robust_affine_ransac(
                fx_i, fy_i, weights=fw_i, prior_ab=(a_glob, b_glob), prior_strength=0.20, n_iter=250, inlier_thresh=0.065
            )
        else:
            ai, bi = a_glob, b_glob

        inv_d = np.clip(ai * raw_disps[i] + bi, inv_min, inv_max)
        depth_m = (1.0 / inv_d).astype(np.float32)
        valid = filter_depth_discontinuities(
            depth_m,
            rel_grad_thresh=0.055 if is_outdoor else 0.045,
            min_depth_m=d_min,
            max_depth_m=d_max * 0.99,
        )
        depth_priors.append(depth_m)
        depth_masks.append(valid)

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

    # Note: Do NOT inject gray (128,128,128) uncolored triangulated points — keep colors pure RGB!
    pts_cat = np.concatenate(all_pts, axis=0)
    cols_cat = np.concatenate(all_cols, axis=0)
    conf_cat = np.concatenate(all_conf, axis=0)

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
        min_voxel_points=2 if n_frames >= 24 else 1,
    )

    # Pre-filter initial points using multi-view visibility (keep points visible in >=2 cams)
    vis_cnt = _count_multiview_visibility_np(pts_v, frames, intr, min_cam_dist=0.22 if not is_outdoor else 0.35)
    keep_init = vis_cnt >= 2
    if int(keep_init.sum()) >= max(10_000, int(0.35 * len(pts_v))):
        pts_v = pts_v[keep_init]
        cols_v = cols_v[keep_init]

    # Surfel-friendly initial scale: slightly flattened disk using k-NN spacing
    tree = cKDTree(pts_v)
    dists, _ = tree.query(pts_v, k=min(4, len(pts_v)), workers=-1)
    nn_dist = np.mean(dists[:, 1:], axis=1)
    min_s = max(0.0025, init_voxel * 0.25)
    max_s = max(0.16, scene_extent * 0.045)
    s_init = np.clip(nn_dist * 0.68, min_s, max_s).astype(np.float32)
    scales_init = np.stack([s_init, s_init, s_init * 0.5], axis=-1)
    colors_01 = (cols_v.astype(np.float32) / 255.0).clip(0.01, 0.99)

    return {
        "means": pts_v.astype(np.float32),
        "colors_01": colors_01,
        "scales": scales_init,
        "scene_extent": scene_extent,
        "depth_priors": depth_priors,
        "depth_masks": depth_masks,
        "d_min": d_min,
        "d_max": d_max,
    }


def _count_multiview_visibility_np(
    points: np.ndarray,
    frames: list[Any],
    intr: CameraIntrinsics,
    min_cam_dist: float = 0.22,
) -> np.ndarray:
    """Count how many input cameras observe each 3D point cleanly inside their frustum."""
    n = len(points)
    counts = np.zeros((n,), dtype=np.int32)
    pts = points.astype(np.float32, copy=False)
    for fr in frames:
        pose_cw = np.linalg.inv(fr.pose_wc)
        R = pose_cw[:3, :3].astype(np.float32)
        t = pose_cw[:3, 3].astype(np.float32)
        pc = pts @ R.T + t
        z = pc[:, 2]
        in_f = z > min_cam_dist
        if not np.any(in_f):
            continue
        u = intr.fx * pc[:, 0] / np.maximum(z, 1e-4) + intr.cx
        v = intr.fy * pc[:, 1] / np.maximum(z, 1e-4) + intr.cy
        vis = in_f & (u >= 0.0) & (u < intr.width) & (v >= 0.0) & (v < intr.height)
        counts += vis.astype(np.int32)
    return counts


@torch.no_grad()
def _compute_contributing_views_gpu(
    means: torch.Tensor,
    scales: torch.Tensor,
    quats: torch.Tensor,
    colors: torch.Tensor,
    opacities: torch.Tensor,
    R_cw_list: list[torch.Tensor],
    t_cw_list: list[torch.Tensor],
    cam_centers_gpu: torch.Tensor,
    intr: CameraIntrinsics,
    weight_thresh: float = 0.02,
    min_cam_dist: float = 0.22,
) -> tuple[torch.Tensor, torch.Tensor, torch.Tensor]:
    """Sweep all training views at half-res (~0.25s!) to count TRUE rendered weight contributions (`max_w > weight_thresh`).

    Kills hidden / occluded / corner-wisp floaters that pass naive frustum tests!
    """
    n = means.shape[0]
    hw, hh = max(160, intr.width // 2), max(120, intr.height // 2)
    intr_h = intr.scaled(hw, hh)
    contrib_views = torch.zeros((n,), device=means.device, dtype=torch.int32)
    max_w_global = torch.zeros((n,), device=means.device, dtype=torch.float32)
    min_dist = torch.full((n,), 1e6, device=means.device, dtype=torch.float32)

    for i in range(len(R_cw_list)):
        dist_i = torch.linalg.norm(means - cam_centers_gpu[i].unsqueeze(0), dim=-1)
        min_dist = torch.minimum(min_dist, dist_i)
        out = project_and_rasterize_3dgs(
            means=means,
            scales=scales,
            quats_wxyz=quats,
            colors_rgb01=colors,
            opacities=opacities,
            R_cw=R_cw_list[i],
            t_cw=t_cw_list[i],
            fx=intr_h.fx,
            fy=intr_h.fy,
            cx=intr_h.cx,
            cy=intr_h.cy,
            width=hw,
            height=hh,
            z_near=min_cam_dist,
            record_max_w=True,
        )
        if out["max_w_holder"] and out["vis_idx"].numel() > 0:
            mw = out["max_w_holder"][0]
            v_idx = out["vis_idx"]
            hit = mw >= weight_thresh
            if bool(hit.any().item()):
                contrib_views[v_idx[hit]] += 1
            max_w_global[v_idx] = torch.maximum(max_w_global[v_idx], mw)

    return contrib_views, max_w_global, min_dist


def _edge_aware_smoothness_loss(
    pred_img: torch.Tensor,
    gt_img: torch.Tensor,
    pred_depth: torch.Tensor | None = None,
    pred_alpha: torch.Tensor | None = None,
    edge_beta: float = 0.045,
) -> torch.Tensor:
    """Edge-aware flat-wall smoothness (suppresses dirty patches on flat walls while preserving sharp edges)."""
    gt_dx = torch.abs(gt_img[:, 1:, :] - gt_img[:, :-1, :]).mean(dim=-1)
    gt_dy = torch.abs(gt_img[1:, :, :] - gt_img[:-1, :, :]).mean(dim=-1)
    wx = torch.exp(-gt_dx / edge_beta)
    wy = torch.exp(-gt_dy / edge_beta)

    p_dx = torch.abs(pred_img[:, 1:, :] - pred_img[:, :-1, :]).mean(dim=-1)
    p_dy = torch.abs(pred_img[1:, :, :] - pred_img[:-1, :, :]).mean(dim=-1)
    loss = (wx * p_dx).mean() + (wy * p_dy).mean()

    if pred_depth is not None and pred_alpha is not None:
        log_d = torch.log1p(pred_depth.clamp(min=0.0))
        d_dx = torch.abs(log_d[:, 1:] - log_d[:, :-1])
        d_dy = torch.abs(log_d[1:, :] - log_d[:-1, :])
        ax = ((pred_alpha[:, 1:] > 0.6) & (pred_alpha[:, :-1] > 0.6)).float()
        ay = ((pred_alpha[1:, :] > 0.6) & (pred_alpha[:-1, :] > 0.6)).float()
        loss = loss + 0.5 * ((wx * ax * d_dx).mean() + (wy * ay * d_dy).mean())
    return loss


def _run_clean_3dgs_core(
    scene_dir: Path,
    intr: CameraIntrinsics,
    variant: str,
    is_outdoor: bool = False,
    num_iters: int | None = None,
    max_gaussians: int = 165_000,
) -> dict[str, Any]:
    """Unified Clean-3DGS trainer for `clean_3dgs_geo`, `clean_3dgs_sh2_exposure`, and `clean_3dgs_mcmc`."""
    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    if device.type == "cuda":
        torch.cuda.empty_cache()
        torch.cuda.reset_peak_memory_stats()

    t0 = time.perf_counter()

    # STRICT ZERO GT-DEPTH LEAKAGE
    frames = load_rgb_only_inputs(scene_dir)
    n_frames = len(frames)

    rgbs_np: list[np.ndarray] = []
    for fr in frames:
        rgb = read_rgb_image(fr.rgb_abs_path)
        if rgb.shape[1] != intr.width or rgb.shape[0] != intr.height:
            rgb = cv2.resize(rgb, (intr.width, intr.height), interpolation=cv2.INTER_AREA)
        rgbs_np.append(rgb)

    use_exposure = variant in ("clean_3dgs_sh2_exposure", "clean_3dgs_mcmc")
    use_sh2 = variant == "clean_3dgs_sh2_exposure"
    use_wall_smooth = variant in ("clean_3dgs_sh2_exposure", "clean_3dgs_mcmc")
    use_mcmc = variant == "clean_3dgs_mcmc"

    init_cap = 115_000 if use_mcmc else (110_000 if n_frames >= 28 else 90_000)
    init = _init_pure_rgb_with_depth_priors(
        frames, rgbs_np, intr, device=device, target_init_points=init_cap, is_outdoor=is_outdoor
    )
    means_np = init["means"]
    cols_np = init["colors_01"]
    scales_np = init["scales"]
    scene_extent = init["scene_extent"]
    depth_priors_np = init["depth_priors"]
    depth_masks_np = init["depth_masks"]

    # Pre-upload RGB + pure-RGB depth priors (full & half resolution) to GPU
    half_w, half_h = intr.width // 2, intr.height // 2
    intr_half = intr.scaled(half_w, half_h)

    gt_full_gpu: list[torch.Tensor] = []
    gt_half_gpu: list[torch.Tensor] = []
    dp_full_gpu: list[torch.Tensor] = []
    dp_half_gpu: list[torch.Tensor] = []
    dm_full_gpu: list[torch.Tensor] = []
    dm_half_gpu: list[torch.Tensor] = []
    R_cw_gpu: list[torch.Tensor] = []
    t_cw_gpu: list[torch.Tensor] = []
    cam_centers_list: list[np.ndarray] = []

    for i, fr in enumerate(frames):
        img_full = torch.from_numpy(rgbs_np[i]).to(device=device, dtype=torch.float32) / 255.0
        gt_full_gpu.append(img_full)
        img_half = F.interpolate(
            img_full.permute(2, 0, 1).unsqueeze(0), size=(half_h, half_w), mode="area"
        ).squeeze(0).permute(1, 2, 0).contiguous()
        gt_half_gpu.append(img_half)

        dp_f = torch.from_numpy(depth_priors_np[i]).to(device=device, dtype=torch.float32)
        dm_f = torch.from_numpy(depth_masks_np[i].astype(np.float32)).to(device=device, dtype=torch.float32)
        dp_full_gpu.append(dp_f)
        dm_full_gpu.append(dm_f)

        dp_h = F.interpolate(dp_f.unsqueeze(0).unsqueeze(0), size=(half_h, half_w), mode="nearest").squeeze(0).squeeze(0)
        dm_h = F.interpolate(dm_f.unsqueeze(0).unsqueeze(0), size=(half_h, half_w), mode="nearest").squeeze(0).squeeze(0)
        dp_half_gpu.append(dp_h)
        dm_half_gpu.append(dm_h)

        pose_cw = np.linalg.inv(fr.pose_wc)
        R_cw_gpu.append(torch.from_numpy(pose_cw[:3, :3]).to(device=device, dtype=torch.float32))
        t_cw_gpu.append(torch.from_numpy(pose_cw[:3, 3]).to(device=device, dtype=torch.float32))
        cam_centers_list.append(fr.pose_wc[:3, 3].astype(np.float32))

    cam_centers_gpu = torch.from_numpy(np.stack(cam_centers_list, axis=0)).to(device=device, dtype=torch.float32)

    # Learnable 3DGS parameters
    N0 = len(means_np)
    means = torch.nn.Parameter(torch.from_numpy(means_np).to(device=device, dtype=torch.float32))
    log_scales = torch.nn.Parameter(
        torch.log(torch.from_numpy(scales_np).to(device=device, dtype=torch.float32).clamp(min=1e-4))
    )
    quats_init = torch.zeros((N0, 4), device=device, dtype=torch.float32)
    quats_init[:, 0] = 1.0
    quats = torch.nn.Parameter(quats_init)
    colors = torch.nn.Parameter(torch.from_numpy(cols_np).to(device=device, dtype=torch.float32))
    # Start at lower initial opacity (~0.18, logit -1.5) so noisy DA-V2 edge points cannot lock in as floaters!
    opacity_logits = torch.nn.Parameter(torch.full((N0,), -1.50, device=device, dtype=torch.float32))
    sh_rest = (
        torch.nn.Parameter(torch.zeros((N0, 8, 3), device=device, dtype=torch.float32))
        if use_sh2
        else None
    )

    # Per-image learnable exposure & white-balance affine compensation (WildGaussians / Bilagrid style)
    exp_delta_A = (
        torch.nn.Parameter(torch.zeros((n_frames, 3, 3), device=device, dtype=torch.float32))
        if use_exposure
        else None
    )
    exp_bias = (
        torch.nn.Parameter(torch.zeros((n_frames, 3), device=device, dtype=torch.float32))
        if use_exposure
        else None
    )
    eye3 = torch.eye(3, device=device, dtype=torch.float32)

    min_scale_m = 0.0012
    max_scale_m = float(np.clip(scene_extent * 0.055, 0.09, 1.1))
    log_min_s = math.log(min_scale_m)
    log_max_s = math.log(max_scale_m)
    min_cam_dist = 0.22 if not is_outdoor else 0.35

    total_iters = num_iters if num_iters is not None else (2800 if n_frames >= 32 else 2000)
    coarse_iters = int(total_iters * 0.28)

    lr_means_init = 0.00016 * scene_extent
    lr_means_final = 0.000014 * scene_extent

    def _build_optimizer(cur_lr_m: float) -> torch.optim.Adam:
        groups: list[dict[str, Any]] = [
            {"params": [means], "lr": cur_lr_m, "name": "means"},
            {"params": [log_scales], "lr": 0.006, "name": "log_scales"},
            {"params": [quats], "lr": 0.0016, "name": "quats"},
            {"params": [colors], "lr": 0.0085, "name": "colors"},
            {"params": [opacity_logits], "lr": 0.045, "name": "opacity_logits"},
        ]
        if sh_rest is not None:
            groups.append({"params": [sh_rest], "lr": 0.0006, "name": "sh_rest"})
        if exp_delta_A is not None and exp_bias is not None:
            groups.append({"params": [exp_delta_A, exp_bias], "lr": 0.0015, "name": "exposure"})
        return torch.optim.Adam(groups, eps=1e-8)

    optimizer = _build_optimizer(lr_means_init)
    ssim_win = _make_gaussian_window(11, 3, device=device)

    # AbsGS per-pixel absolute gradient accumulator
    abs_grad_accum = torch.zeros((N0,), device=device, dtype=torch.float32)
    abs_grad_count = torch.zeros((N0,), device=device, dtype=torch.float32)

    rng = np.random.default_rng(202608)
    order: list[int] = []

    for step in range(total_iters):
        if not order:
            order = rng.permutation(n_frames).tolist()
        fidx = order.pop()

        progress = float(step) / float(max(total_iters - 1, 1))
        cur_lr_m = lr_means_init * ((lr_means_final / lr_means_init) ** progress)
        optimizer.param_groups[0]["lr"] = cur_lr_m

        is_coarse = step < coarse_iters
        use_intr = intr_half if is_coarse else intr
        gt_img = gt_half_gpu[fidx] if is_coarse else gt_full_gpu[fidx]
        dp_img = dp_half_gpu[fidx] if is_coarse else dp_full_gpu[fidx]
        dm_img = dm_half_gpu[fidx] if is_coarse else dm_full_gpu[fidx]

        # Random NEUTRAL GRAYSCALE background prevents black-bg floater collusion with ZERO neon tinting!
        bg_g = float(rng.uniform(0.15, 0.85))
        bg_rand = (bg_g, bg_g, bg_g)

        # Progressive SH degree ramp (0 -> 1 -> 2)
        if use_sh2:
            active_sh = 0 if step < 450 else (1 if step < 1050 else 2)
        else:
            active_sh = 0

        optimizer.zero_grad(set_to_none=True)

        scales_lin = torch.exp(log_scales.clamp(log_min_s, log_max_s))
        opac_lin = torch.sigmoid(opacity_logits)
        cols_lin = colors.clamp(0.0, 1.0)

        record_abs = (not use_mcmc) and (step >= 200) and (step <= int(total_iters * 0.72))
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
            bg_color=bg_rand,
            sh_rest=sh_rest,
            sh_degree=active_sh,
            cam_center_w=cam_centers_gpu[fidx],
            record_abs_grad=record_abs,
        )

        pred_rgb_raw = out["rgb"]

        # Optional Per-Image Exposure & White-Balance Compensation (training only!)
        if exp_delta_A is not None and exp_bias is not None:
            # Zero-mean centering across frames preserves true global exposure
            dA_centered = exp_delta_A[fidx] - exp_delta_A.mean(dim=0)
            db_centered = exp_bias[fidx] - exp_bias.mean(dim=0)
            A_k = eye3 + dA_centered.clamp(-0.18, 0.18)
            b_k = db_centered.clamp(-0.12, 0.12)
            pred_rgb = (torch.einsum("hwc,dc->hwd", pred_rgb_raw, A_k) + b_k).clamp(0.0, 1.0)
            loss_exp_reg = 0.002 * ((dA_centered ** 2).mean() + (db_centered ** 2).mean())
        else:
            pred_rgb = pred_rgb_raw
            loss_exp_reg = 0.0

        # 1. Photometric L1 + D-SSIM loss
        l1 = torch.abs(pred_rgb - gt_img).mean()
        dssim = _fast_dssim_loss(pred_rgb, gt_img, ssim_win)
        loss = 0.80 * l1 + 0.20 * dssim + loss_exp_reg

        # 2. Exact 2DGS Depth Distortion Loss (crushes mid-air floaters!)
        if step >= 200:
            dist_w = 0.018 if is_outdoor else 0.038
            loss = loss + dist_w * out["distortion"].mean()

        # 3. 2D Surfel Flatness + Scale/Anisotropy Regularization (lies flush on walls!)
        s_sorted, _ = torch.sort(scales_lin, dim=-1)
        s_min = s_sorted[:, 0]
        s_mid = s_sorted[:, 1].clamp(min=1e-5)
        s_max = s_sorted[:, 2]
        # Flatten smallest axis toward a thin surfel + prevent needle elongation
        loss_flat = 0.045 * s_min.mean() + 0.0008 * F.relu(s_max / s_mid - 6.0).mean()
        loss = loss + loss_flat

        # 4. Soft Pure-RGB Aligned Depth Prior (DNGaussian style, decays smoothly after coarse stage)
        if step < int(total_iters * 0.80):
            depth_w = (0.045 if not is_outdoor else 0.018) * (1.0 - 0.75 * progress)
            valid_d = (dm_img > 0.5) & (out["alpha"].detach() > 0.45)
            if bool(valid_d.any().item()):
                pred_log_d = torch.log1p(out["depth"][valid_d].clamp(min=0.0))
                prior_log_d = torch.log1p(dp_img[valid_d].clamp(min=0.0))
                loss = loss + depth_w * F.smooth_l1_loss(pred_log_d, prior_log_d, beta=0.05)

        # 5. Edge-Aware Flat-Wall Smoothness (cleans blotchy/dirty flat walls!)
        if use_wall_smooth and step >= 300:
            smooth_w = 0.012 if not is_outdoor else 0.006
            loss = loss + smooth_w * _edge_aware_smoothness_loss(
                pred_rgb_raw, gt_img, pred_depth=out["depth"], pred_alpha=out["alpha"]
            )

        # 6. Tight SH2 L2 regularization (keeps flat walls spotless & prevents off-trajectory SH blowup)
        if sh_rest is not None and active_sh >= 1:
            loss = loss + 0.008 * (sh_rest ** 2).mean()

        # 7. Opacity & Scale Sparsity Regularization (drives wispy mid-air floaters cleanly to 0!)
        if use_mcmc:
            loss = loss + 0.0065 * opac_lin.mean() + 0.006 * scales_lin.mean()
        else:
            loss = loss + 0.0022 * opac_lin.mean()

        loss.backward()

        # Record AbsGS per-pixel absolute gradient magnitudes
        if record_abs and out["abs_grad_holder"] and out["vis_idx"].numel() > 0:
            with torch.no_grad():
                g_abs = out["abs_grad_holder"][0] * (2.0 / float(max(use_intr.width, use_intr.height)))
                v_idx = out["vis_idx"]
                abs_grad_accum.index_add_(0, v_idx, g_abs)
                abs_grad_count.index_add_(0, v_idx, torch.ones_like(g_abs))

        optimizer.step()

        with torch.no_grad():
            colors.clamp_(0.0, 1.0)
            log_scales.clamp_(log_min_s, log_max_s)
            if sh_rest is not None:
                sh_rest.clamp_(-0.25, 0.25)

            # 3DGS-MCMC SGLD Anisotropic Exploration Noise (decays to 0 in final 25% polish!)
            if use_mcmc and step < int(total_iters * 0.78):
                noise_scale = 0.00018 * scene_extent * ((1.0 - progress) ** 1.5)
                # High-opacity locked surfaces barely move; low-opacity uncertain splats explore!
                opac_gate = torch.sigmoid(-10.0 * (torch.sigmoid(opacity_logits) - 0.35))
                means.add_(torch.randn_like(means) * (noise_scale * opac_gate).unsqueeze(-1))

        # --- MCMC Opacity-Guided Dead-Gaussian Relocation ---
        if use_mcmc and step in (450, 750, 1050, 1350, 1650, 1950) and step < total_iters - 350:
            with torch.no_grad():
                cur_opac = torch.sigmoid(opacity_logits)
                cur_scales = torch.exp(log_scales)
                max_s_cur = cur_scales.max(dim=-1).values
                contrib_v, max_w_g, min_c_d = _compute_contributing_views_gpu(
                    means, cur_scales, quats, colors.clamp(0.0, 1.0), cur_opac,
                    R_cw_gpu, t_cw_gpu, cam_centers_gpu, intr, weight_thresh=0.02, min_cam_dist=min_cam_dist,
                )
                # Dead = low opacity OR <2 true contributing views OR near-camera floater OR oversized blob
                dead_mask = (
                    (cur_opac < 0.03)
                    | (contrib_v < 2)
                    | (min_c_d < min_cam_dist)
                    | (max_s_cur > max_scale_m * 0.85)
                )
                alive_mask = ~dead_mask
                n_dead = int(dead_mask.sum().item())
                n_alive = int(alive_mask.sum().item())
                if n_dead > 0 and n_alive > 2000:
                    alive_idx = torch.nonzero(alive_mask, as_tuple=False).squeeze(-1)
                    dead_idx = torch.nonzero(dead_mask, as_tuple=False).squeeze(-1)
                    probs = cur_opac[alive_idx].clamp(min=1e-4)
                    probs = probs / probs.sum()
                    sampled_rel = torch.multinomial(probs, num_samples=n_dead, replacement=True)
                    src_idx = alive_idx[sampled_rel]

                    # Count replication multiplicity n_i (3DGS-MCMC Eq. 9 opacity & scale preservation!)
                    counts_src = torch.ones((means.shape[0],), device=device, dtype=torch.float32)
                    counts_src.index_add_(0, src_idx, torch.ones((n_dead,), device=device, dtype=torch.float32))
                    mult_src = counts_src[src_idx]

                    o_src = cur_opac[src_idx].clamp(0.02, 0.96)
                    o_new = (1.0 - torch.pow(1.0 - o_src, 1.0 / mult_src)).clamp(0.02, 0.95)
                    o_new_logit = torch.log(o_new / (1.0 - o_new))

                    s_new = (cur_scales[src_idx] / torch.sqrt(mult_src).unsqueeze(-1)).clamp(min=min_scale_m)
                    jitter = torch.randn((n_dead, 3), device=device) * s_new * 0.5

                    # Update dead slots in-place & adjust alive parents
                    means[dead_idx] = means[src_idx] + jitter
                    log_scales[dead_idx] = torch.log(s_new)
                    quats[dead_idx] = quats[src_idx]
                    colors[dead_idx] = colors[src_idx]
                    opacity_logits[dead_idx] = o_new_logit

                    # Also shrink replicated alive parents' opacity & scale cleanly
                    uniq_src = torch.unique(src_idx)
                    u_mult = counts_src[uniq_src]
                    u_o = (1.0 - torch.pow(1.0 - cur_opac[uniq_src].clamp(0.02, 0.96), 1.0 / u_mult)).clamp(0.02, 0.95)
                    opacity_logits[uniq_src] = torch.log(u_o / (1.0 - u_o))
                    log_scales[uniq_src] = torch.log(
                        (cur_scales[uniq_src] / torch.sqrt(u_mult).unsqueeze(-1)).clamp(min=min_scale_m)
                    )
                    optimizer = _build_optimizer(cur_lr_m)

        # --- Non-MCMC: AbsGS Clone + True Split Replacement + Visibility Pruning + Opacity Reset ---
        if (not use_mcmc) and step in (550, 1000, 1450) and step < total_iters - 350:
            with torch.no_grad():
                avg_abs_g = abs_grad_accum / abs_grad_count.clamp(min=1.0)
                cur_scales = torch.exp(log_scales)
                cur_opac = torch.sigmoid(opacity_logits)
                max_s_cur = cur_scales.max(dim=-1).values
                contrib_v, max_w_g, min_c_d = _compute_contributing_views_gpu(
                    means, cur_scales, quats, colors.clamp(0.0, 1.0), cur_opac,
                    R_cw_gpu, t_cw_gpu, cam_centers_gpu, intr, weight_thresh=0.015, min_cam_dist=min_cam_dist,
                )

                # True contributing-weight multi-view visibility + near-camera + low-opacity + oversized floater pruning!
                keep_mask = (
                    (cur_opac >= 0.03)
                    & ((contrib_v >= 2) | (is_outdoor & (max_w_g >= 0.15)))
                    & (min_c_d >= min_cam_dist)
                    & (max_s_cur <= max_scale_m * 0.85)
                )
                if int(keep_mask.sum().item()) < 5000:
                    keep_mask = cur_opac >= 0.015

                grad_thr = 0.00045 if is_outdoor else 0.00035
                split_scale_thr = scene_extent * 0.013
                high_g = keep_mask & (abs_grad_count >= 2.0) & (avg_abs_g > grad_thr)

                clone_mask = high_g & (max_s_cur <= split_scale_thr)
                split_mask = high_g & (max_s_cur > split_scale_thr)

                # TRUE SPLIT REPLACEMENT: split parents are REMOVED from base & replaced by 2 smaller children!
                stay_mask = keep_mask & (~split_mask)
                n_stay = int(stay_mask.sum().item())
                budget = max(0, max_gaussians - n_stay)

                clone_idx = torch.nonzero(clone_mask, as_tuple=False).squeeze(-1)
                split_idx = torch.nonzero(split_mask, as_tuple=False).squeeze(-1)

                # Prioritize highest-gradient split/clone candidates within budget
                needed = clone_idx.numel() + 2 * split_idx.numel()
                if needed > budget and budget > 0:
                    # Keep up to half budget for splits (2 children each)
                    max_splits = min(split_idx.numel(), budget // 3)
                    if split_idx.numel() > max_splits:
                        top_s = torch.topk(avg_abs_g[split_idx], k=max_splits).indices
                        # Unselected split parents stay in base rather than getting deleted!
                        selected_s = torch.zeros_like(split_mask)
                        selected_s[split_idx[top_s]] = True
                        stay_mask = keep_mask & (~selected_s)
                        split_idx = split_idx[top_s]
                    rem_budget = max(0, max_gaussians - int(stay_mask.sum().item()) - 2 * split_idx.numel())
                    if clone_idx.numel() > rem_budget:
                        if rem_budget > 0:
                            top_c = torch.topk(avg_abs_g[clone_idx], k=rem_budget).indices
                            clone_idx = clone_idx[top_c]
                        else:
                            clone_idx = clone_idx[:0]
                elif budget == 0:
                    stay_mask = keep_mask
                    clone_idx = clone_idx[:0]
                    split_idx = split_idx[:0]

                new_means = [means[stay_mask]]
                new_lscales = [log_scales[stay_mask]]
                new_quats = [quats[stay_mask]]
                new_cols = [colors[stay_mask]]
                new_opacs = [opacity_logits[stay_mask]]
                new_sh = [sh_rest[stay_mask]] if sh_rest is not None else []

                if clone_idx.numel() > 0:
                    jitter = torch.randn((clone_idx.numel(), 3), device=device) * cur_scales[clone_idx] * 0.30
                    new_means.append(means[clone_idx] + jitter)
                    new_lscales.append(log_scales[clone_idx])
                    new_quats.append(quats[clone_idx])
                    new_cols.append(colors[clone_idx])
                    new_opacs.append(opacity_logits[clone_idx])
                    if sh_rest is not None:
                        new_sh.append(sh_rest[clone_idx])

                if split_idx.numel() > 0:
                    s_child = (cur_scales[split_idx] / 1.6).clamp(min=min_scale_m)
                    l_child = torch.log(s_child)
                    off = torch.randn((split_idx.numel(), 3), device=device) * cur_scales[split_idx] * 0.55
                    # 2 symmetric children replacing parent cleanly!
                    for sign in (-1.0, 1.0):
                        new_means.append(means[split_idx] + sign * off)
                        new_lscales.append(l_child)
                        new_quats.append(quats[split_idx])
                        new_cols.append(colors[split_idx])
                        new_opacs.append(opacity_logits[split_idx])
                        if sh_rest is not None:
                            new_sh.append(sh_rest[split_idx])

                means = torch.nn.Parameter(torch.cat(new_means, dim=0).contiguous())
                log_scales = torch.nn.Parameter(torch.cat(new_lscales, dim=0).contiguous())
                quats = torch.nn.Parameter(torch.cat(new_quats, dim=0).contiguous())
                colors = torch.nn.Parameter(torch.cat(new_cols, dim=0).contiguous())
                opacity_logits = torch.nn.Parameter(torch.cat(new_opacs, dim=0).contiguous())
                if sh_rest is not None:
                    sh_rest = torch.nn.Parameter(torch.cat(new_sh, dim=0).contiguous())

                # Periodic Opacity Reset at step 1000 (forces floaters to re-earn multi-view support!)
                if step == 1000:
                    reset_val = math.log(0.06 / 0.94)
                    opacity_logits.data.clamp_(max=reset_val)

                optimizer = _build_optimizer(cur_lr_m)
                abs_grad_accum = torch.zeros((means.shape[0],), device=device, dtype=torch.float32)
                abs_grad_count = torch.zeros((means.shape[0],), device=device, dtype=torch.float32)

    if device.type == "cuda":
        torch.cuda.synchronize()

    # Final Anti-Floater Cleanup: TRUE multi-view weight contribution + wispy opacity + needle + k-NN outlier pruning!
    with torch.no_grad():
        opac_final = torch.sigmoid(opacity_logits)
        scales_final = torch.exp(log_scales.clamp(log_min_s, log_max_s))
        quats_final = quats / quats.norm(dim=-1, keepdim=True).clamp(min=1e-8)
        cols_final = colors.clamp(0.0, 1.0)

        contrib_v, max_w_g, min_c_d = _compute_contributing_views_gpu(
            means, scales_final, quats_final, cols_final, opac_final,
            R_cw_gpu, t_cw_gpu, cam_centers_gpu, intr, weight_thresh=0.025, min_cam_dist=min_cam_dist,
        )
        s_sorted, _ = torch.sort(scales_final, dim=-1)
        aniso_ratio = s_sorted[:, 2] / s_sorted[:, 1].clamp(min=1e-5)

        # Strict wispy-floater & hidden-cloud elimination (opac >= 0.10 & >=2 true contributing views!)
        keep = (
            (opac_final >= 0.10)
            & ((contrib_v >= 2) | (is_outdoor & (contrib_v >= 1) & (max_w_g >= 0.25)))
            & (min_c_d >= min_cam_dist)
            & (s_sorted[:, 2] <= max_scale_m * 0.80)
            & (aniso_ratio <= 12.0)
        )
        if int(keep.sum().item()) < 5000:
            keep = (opac_final >= 0.05) & (contrib_v >= 1)

        m_out = means[keep]
        s_out = scales_final[keep]
        q_out = quats_final[keep]
        c_out = cols_final[keep]
        o_out = opac_final[keep]
        sh_out = sh_rest[keep] if sh_rest is not None else None

        if m_out.shape[0] > max_gaussians:
            top_idx = torch.topk(o_out, k=max_gaussians).indices
            m_out = m_out[top_idx]
            s_out = s_out[top_idx]
            q_out = q_out[top_idx]
            c_out = c_out[top_idx]
            o_out = o_out[top_idx]
            if sh_out is not None:
                sh_out = sh_out[top_idx]

        means_res = m_out.cpu().numpy().astype(np.float32)
        scales_res = s_out.cpu().numpy().astype(np.float32)
        quats_res = q_out.cpu().numpy().astype(np.float32)
        colors_u8 = np.clip(np.round(c_out.cpu().numpy() * 255.0), 0, 255).astype(np.uint8)
        opac_res = o_out.cpu().numpy().astype(np.float32)
        sh_res = sh_out.cpu().numpy().astype(np.float32) if sh_out is not None else None

        # Fast 3D statistical outlier filter removes detached mid-air specks without touching surfaces
        if len(means_res) > 5000 and not is_outdoor:
            tree_sor = cKDTree(means_res)
            d_sor, _ = tree_sor.query(means_res, k=13, workers=-1)
            mean_d = d_sor[:, 1:].mean(axis=1)
            thr_sor = float(np.mean(mean_d) + 2.4 * np.std(mean_d))
            keep_sor = mean_d <= max(thr_sor, 0.08)
            if int(keep_sor.sum()) > 5000:
                means_res = means_res[keep_sor]
                scales_res = scales_res[keep_sor]
                quats_res = quats_res[keep_sor]
                colors_u8 = colors_u8[keep_sor]
                opac_res = opac_res[keep_sor]
                if sh_res is not None:
                    sh_res = sh_res[keep_sor]

    build_time_sec = time.perf_counter() - t0
    peak_vram_mb = (
        float(torch.cuda.max_memory_allocated()) / (1024.0 * 1024.0)
        if device.type == "cuda"
        else 0.0
    )

    meta_map = {
        "clean_3dgs_geo": (
            "Clean 3DGS (Geo-Reg + Anti-Floater)",
            "纯RGB · 去噪3DGS(几何正则)",
            f"Anti-floater 3DGS: random bg + 2DGS Depth Distortion + Surfel Flatness + Pure-RGB Depth Prior + AbsGS split-replace + Opacity Reset + Multi-View Visibility Culling ({total_iters} iters, zero GT depth).",
            "rgb_3dgs_clean",
        ),
        "clean_3dgs_sh2_exposure": (
            "Clean 3DGS (SH2 + Exposure Decoupled)",
            "纯RGB · 洁净墙面3DGS(SH2+曝光解耦)",
            f"Clean-wall 3DGS: Geo-Reg + Per-Image Exposure/AWB Affine Compensation + SH Degree 2 + Edge-Aware Flat-Wall Smoothness ({total_iters} iters, zero GT depth).",
            "rgb_3dgs_clean",
        ),
        "clean_3dgs_mcmc": (
            "Clean 3DGS (MCMC Relocation + Exposure)",
            "纯RGB · MCMC重分布3DGS",
            f"3DGS-MCMC [NeurIPS 2024]: Opacity-Guided Dead-Gaussian Relocation + SGLD Langevin Exploration + Exposure Compensation + Depth Distortion + Flatness ({total_iters} iters, zero GT depth).",
            "rgb_3dgs_clean",
        ),
    }
    disp_en, disp_zh, desc, cat = meta_map[variant]

    splats_dict: dict[str, np.ndarray] = {
        "means": means_res,
        "scales": scales_res,
        "quats": quats_res,
        "colors": colors_u8,
        "opacities": opac_res,
    }
    if sh_res is not None:
        splats_dict["sh_rest"] = sh_res

    return {
        "method_id": variant,
        "display_name": disp_en,
        "display_name_zh": disp_zh,
        "description": desc,
        "category": cat,
        "uses_gt_depth": False,
        "has_splats": True,
        "points": means_res,
        "colors": colors_u8,
        "confidence": opac_res,
        "splats": splats_dict,
        "sh_degree": 2 if sh_res is not None else 0,
        "build_time_sec": build_time_sec,
        "peak_vram_mb": peak_vram_mb,
        "point_radius": 2,
    }


def run_clean_3dgs_geo(scene_dir: Path, intr: CameraIntrinsics, is_outdoor: bool = False) -> dict[str, Any]:
    return _run_clean_3dgs_core(scene_dir, intr, variant="clean_3dgs_geo", is_outdoor=is_outdoor)


def run_clean_3dgs_sh2_exposure(scene_dir: Path, intr: CameraIntrinsics, is_outdoor: bool = False) -> dict[str, Any]:
    return _run_clean_3dgs_core(scene_dir, intr, variant="clean_3dgs_sh2_exposure", is_outdoor=is_outdoor)


def run_clean_3dgs_mcmc(scene_dir: Path, intr: CameraIntrinsics, is_outdoor: bool = False) -> dict[str, Any]:
    return _run_clean_3dgs_core(scene_dir, intr, variant="clean_3dgs_mcmc", is_outdoor=is_outdoor)
