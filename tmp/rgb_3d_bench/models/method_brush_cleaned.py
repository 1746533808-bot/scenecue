"""Phase 7: Surgical Floater-Cleaned Production Brush 3DGS (`brush_cleaned`).

Eliminates mid-air black floaters from raw `outputs/{scene_id}/brush_3dgs/splats.npz`
WITHOUT punching holes in Brush's crisp surface splats:
  1. Free-Space Depth Carving: projects every splat into all `input_frames` against Brush's
     own solid rendered surface depth; any splat floating strictly in empty air in front of
     the true surface (`z_splat < z_surface - margin`) in >= 2 input views is surgically excised!
  2. Near-camera lens culling (`<0.25m` indoor / `<0.42m` outdoor) + giant sky-blob & invisible
     wisp pruning (`opacity < 0.055`, oversized scales) + Brush-calibrated contributing-weight
     visibility (`weight_thresh=0.008`, `contrib_v >= 2`).
  3. Distance-adaptive 3D kNN statistical outlier & isolated dark-speck removal (`k=15`).
  4. 350-step SH2-preserving Warp CUDA polish with random neutral grayscale BG, 2DGS Depth
     Distortion, scale flatness, and gentle opacity sparsity, followed by a clean final sweep!

STRICT ZERO-LEAKAGE GUARANTEE:
  - Uses ONLY `load_rgb_only_inputs()` and pure-RGB `brush_3dgs/splats.npz`.
  - NEVER touches `eval_frames.json`, `gt_depth_path`, or `gt_pointcloud.npz`.
"""

from __future__ import annotations

import math
import time
from pathlib import Path
from typing import Any

import cv2
import numpy as np
from scipy.spatial import cKDTree
import torch
import torch.nn.functional as F

from .common import CameraIntrinsics, load_rgb_only_inputs, read_rgb_image
from .gsplat_warp import eval_sh_colors, project_and_rasterize_3dgs, render_splats_3dgs
from .method_clean_3dgs import _compute_contributing_views_gpu
from .method_fast_3dgs import _fast_dssim_loss, _make_gaussian_window


def _free_space_floater_carving(
    means_t: torch.Tensor,
    scales_t: torch.Tensor,
    quats_t: torch.Tensor,
    cols_t: torch.Tensor,
    opac_t: torch.Tensor,
    sh_rest_t: torch.Tensor | None,
    frames: list[Any],
    R_cw_gpu: list[torch.Tensor],
    t_cw_gpu: list[torch.Tensor],
    intr: CameraIntrinsics,
    is_outdoor: bool,
    device: torch.device,
) -> torch.Tensor:
    """Detect mid-air floaters sitting strictly in empty free space in front of solid surfaces."""
    n = len(means_t)
    dw, dh = 256, int(round(256 * intr.height / intr.width))
    intr_d = intr.scaled(dw, dh)
    front_violations = torch.zeros((n,), device=device, dtype=torch.int32)
    margin_m = 0.14 if not is_outdoor else 0.28

    with torch.inference_mode():
        for i, fr in enumerate(frames):
            _, depth_m, alpha_m, _ = render_splats_3dgs(
                means=means_t,
                scales=scales_t,
                quats_wxyz=quats_t,
                colors=cols_t,
                opacities=opac_t,
                pose_wc=fr.pose_wc,
                intr=intr_d,
                width=dw,
                height=dh,
                device=device,
                sh_rest=sh_rest_t,
            )
            # Smooth median-like depth check so thin edges aren't eroded
            d_med = cv2.medianBlur(depth_m.astype(np.float32), 5)
            d_t = torch.from_numpy(d_med).to(device=device)
            a_t = torch.from_numpy(alpha_m).to(device=device)

            vc = means_t @ R_cw_gpu[i].T + t_cw_gpu[i][None, :]
            zc = vc[:, 2]
            in_front = zc > 0.08
            u = intr_d.fx * vc[:, 0] / zc.clamp(min=1e-4) + intr_d.cx
            v = intr_d.fy * vc[:, 1] / zc.clamp(min=1e-4) + intr_d.cy
            in_img = in_front & (u >= 2.0) & (u <= dw - 3.0) & (v >= 2.0) & (v <= dh - 3.0)
            if not torch.any(in_img):
                continue
            idx = torch.nonzero(in_img, as_tuple=False).squeeze(-1)
            un = torch.round(u[idx]).long().clamp(0, dw - 1)
            vn = torch.round(v[idx]).long().clamp(0, dh - 1)
            z_surf = d_t[vn, un]
            a_surf = a_t[vn, un]
            # Splat lies strictly in free space in front of an opaque surface!
            is_floater_in_view = (a_surf > 0.80) & (z_surf > 0.35) & (zc[idx] < z_surf - margin_m)
            if torch.any(is_floater_in_view):
                front_violations[idx[is_floater_in_view]] += 1

    # Prune splats caught floating in empty air across >= 2 input views
    return front_violations < 2


def _knn_floater_mask(
    means_np: np.ndarray,
    scales_np: np.ndarray,
    colors_rgb01: np.ndarray,
    is_outdoor: bool,
    k: int = 15,
) -> np.ndarray:
    """Scale-aware 3D kNN isolated floater filter: preserves large flat wall surfels while excising floating specks."""
    n = len(means_np)
    if n <= k + 5:
        return np.ones((n,), dtype=bool)

    tree = cKDTree(means_np)
    dists, _ = tree.query(means_np, k=k + 1, workers=-1)
    mean_d = dists[:, 1:].mean(axis=1).astype(np.float32)
    max_s = scales_np.max(axis=1).astype(np.float32)
    luma = 0.299 * colors_rgb01[:, 0] + 0.587 * colors_rgb01[:, 1] + 0.114 * colors_rgb01[:, 2]

    # A large flat wall surfel touching neighbors (`mean_d <= 2.6 * max_s`) is part of a continuous surface,
    # NEVER an isolated mid-air floater! Only excise genuinely disconnected floating specks.
    connected_by_scale = mean_d <= (2.6 * max_s)

    if is_outdoor:
        core = np.median(means_np, axis=0)
        rad = np.linalg.norm(means_np - core[None, :], axis=1).astype(np.float32)
        scale_r = np.maximum(1.0, rad / 2.6)
        norm_d = mean_d / scale_r
        med = float(np.median(norm_d))
        thr = med * 3.8
        dark_thr = med * 2.5
        keep = connected_by_scale | ((norm_d <= thr) & (~((luma < 0.18) & (norm_d > dark_thr))))
    else:
        med = float(np.median(mean_d))
        thr = med * 3.8
        dark_thr = med * 2.4
        keep = connected_by_scale | ((mean_d <= thr) & (~((luma < 0.18) & (mean_d > dark_thr))))
    return keep


def run_brush_cleaned(
    bench_root: Path,
    scene_dir: Path,
    intr: CameraIntrinsics,
    scene_id: str,
    is_outdoor: bool = False,
    polish_steps: int = 350,
) -> dict[str, Any]:
    """Run Surgical Floater Cleaning + 350-step SH2-preserving polish on Brush v0.3.0 splats."""
    device = torch.device("cuda:0" if torch.cuda.is_available() else "cpu")
    if device.type == "cuda":
        torch.cuda.empty_cache()
        torch.cuda.reset_peak_memory_stats()

    t0 = time.perf_counter()

    # STRICT ZERO-LEAKAGE INPUT LOADER
    frames = load_rgb_only_inputs(scene_dir)
    n_frames = len(frames)

    rgbs_np: list[np.ndarray] = []
    for fr in frames:
        rgb = read_rgb_image(fr.rgb_abs_path)
        if rgb.shape[1] != intr.width or rgb.shape[0] != intr.height:
            rgb = cv2.resize(rgb, (intr.width, intr.height), interpolation=cv2.INTER_AREA)
        rgbs_np.append(rgb)

    cam_centers = np.stack([fr.pose_wc[:3, 3] for fr in frames], axis=0).astype(np.float32)
    scene_extent = max(float(np.linalg.norm(cam_centers.max(axis=0) - cam_centers.min(axis=0))), 1.5)

    # Load raw Brush v0.3.0 splats.npz
    sp_path = bench_root / "outputs" / scene_id / "brush_3dgs" / "splats.npz"
    if not sp_path.exists():
        raise FileNotFoundError(f"Raw Brush splats not found for {scene_id}: {sp_path}")
    sp = np.load(sp_path)
    means_np = np.asarray(sp["means"], dtype=np.float32)
    scales_np = np.asarray(sp["scales"], dtype=np.float32)
    quats_np = np.asarray(sp["quats"], dtype=np.float32)
    cols_np = (np.asarray(sp["colors"], dtype=np.float32) / 255.0).clip(0.01, 0.99)
    opac_np = np.asarray(sp["opacities"], dtype=np.float32).clip(0.005, 0.995)
    sh_rest_np = np.asarray(sp["sh_rest"], dtype=np.float32) if "sh_rest" in sp else None
    n_raw = len(means_np)

    # Upload training cameras & RGB frames
    gt_full_gpu: list[torch.Tensor] = []
    R_cw_gpu: list[torch.Tensor] = []
    t_cw_gpu: list[torch.Tensor] = []
    cam_pos_gpu: list[torch.Tensor] = []
    for i, fr in enumerate(frames):
        gt_full_gpu.append(torch.from_numpy(rgbs_np[i]).to(device=device, dtype=torch.float32) / 255.0)
        pose_cw = np.linalg.inv(fr.pose_wc)
        R_cw_gpu.append(torch.from_numpy(pose_cw[:3, :3].astype(np.float32)).to(device=device))
        t_cw_gpu.append(torch.from_numpy(pose_cw[:3, 3].astype(np.float32)).to(device=device))
        cam_pos_gpu.append(torch.from_numpy(fr.pose_wc[:3, 3].astype(np.float32)).to(device=device))
    cam_centers_gpu = torch.from_numpy(cam_centers).to(device=device)

    min_cam_dist = 0.24 if not is_outdoor else 0.42
    # Do NOT clip large flat white-wall Gaussians (`max_scale_m = 0.65m` indoor);
    # instead prune thick round mid-air blobs (`min_scale > 0.055m`) + free-space floaters!
    max_scale_m = 0.65 if not is_outdoor else 1.20
    max_thick_m = 0.055 if not is_outdoor else 0.16
    min_scale_m = 0.0008
    log_min_s = math.log(min_scale_m)
    log_max_s = math.log(max_scale_m)

    # --- STAGE 1: Surgical Free-Space Carving + Visibility + Dark-Speck + kNN ---
    with torch.no_grad():
        m_t = torch.from_numpy(means_np).to(device=device)
        s_t = torch.from_numpy(scales_np).to(device=device)
        q_t = torch.from_numpy(quats_np).to(device=device)
        q_t = q_t / q_t.norm(dim=-1, keepdim=True).clamp(min=1e-8)
        c_t = torch.from_numpy(cols_np).to(device=device)
        o_t = torch.from_numpy(opac_np).to(device=device)
        sh_t = torch.from_numpy(sh_rest_np).to(device=device) if sh_rest_np is not None else None

        # 1a. Free-space depth carving: excise mid-air splats floating strictly in front of solid surfaces!
        fs_keep = _free_space_floater_carving(
            m_t, s_t, q_t, c_t, o_t, sh_t, frames, R_cw_gpu, t_cw_gpu, intr, is_outdoor=is_outdoor, device=device
        )

        # 1b. Physical bounds: invisible wisps & fat mid-air blobs (preserve thin flat wall surfels!)
        s_sorted, _ = torch.sort(s_t, dim=-1)
        phys_keep = (
            fs_keep
            & (o_t >= 0.045)
            & (s_sorted[:, 2] <= max_scale_m)
            & (s_sorted[:, 0] <= max_thick_m)
        )
        m_t, s_t, q_t, c_t, o_t = m_t[phys_keep], s_t[phys_keep], q_t[phys_keep], c_t[phys_keep], o_t[phys_keep]
        if sh_t is not None:
            sh_t = sh_t[phys_keep]

        # 1c. Brush-calibrated contributing-weight visibility (`weight_thresh=0.004` keeps dense 200k walls & surfaces!)
        contrib_v, max_w_g, min_c_d = _compute_contributing_views_gpu(
            m_t, s_t, q_t, c_t, o_t,
            R_cw_gpu, t_cw_gpu, cam_centers_gpu, intr,
            weight_thresh=0.004, min_cam_dist=min_cam_dist,
        )
        luma_t = 0.299 * c_t[:, 0] + 0.587 * c_t[:, 1] + 0.114 * c_t[:, 2]
        dark_bad = (luma_t < 0.16) & (contrib_v < 3) & (max_w_g < 0.12)
        vis_keep = (min_c_d >= min_cam_dist) & (contrib_v >= 2) & (~dark_bad)

        # 1d. Scale-aware 3D kNN isolated floating-blob removal (preserves large flat wall surfels!)
        m_np1 = m_t[vis_keep].cpu().numpy()
        s_np1 = s_t[vis_keep].cpu().numpy()
        c_np1 = c_t[vis_keep].cpu().numpy()
        knn_keep = _knn_floater_mask(m_np1, s_np1, c_np1, is_outdoor=is_outdoor, k=15)
        knn_keep_t = torch.from_numpy(knn_keep).to(device=device)

        m_t = m_t[vis_keep][knn_keep_t]
        s_t = s_t[vis_keep][knn_keep_t].clamp(min=min_scale_m, max=max_scale_m)
        q_t = q_t[vis_keep][knn_keep_t]
        c_t = c_t[vis_keep][knn_keep_t].clamp(0.01, 0.99)
        o_t = o_t[vis_keep][knn_keep_t].clamp(0.055, 0.988)
        if sh_t is not None:
            sh_t = sh_t[vis_keep][knn_keep_t]

    print(
        f"  [brush_cleaned] Stage-1 surgical carving: {n_raw:,} -> {len(m_t):,} splats "
        f"(pruned {100.0 * (1.0 - len(m_t) / max(n_raw, 1)):.1f}% mid-air floaters/wisps)",
        flush=True,
    )

    # --- STAGE 2: 350-Step SH2-Preserving Clean Polish (Random Grayscale BG + Depth Distortion) ---
    means = torch.nn.Parameter(m_t.clone())
    log_scales = torch.nn.Parameter(torch.log(s_t.clone()))
    quats = torch.nn.Parameter(q_t.clone())
    colors = torch.nn.Parameter(c_t.clone())
    opacity_logits = torch.nn.Parameter(torch.log(o_t / (1.0 - o_t)))
    sh_rest = torch.nn.Parameter(sh_t.clone()) if sh_t is not None else None

    param_groups = [
        {"params": [means], "lr": 0.000020 * scene_extent},
        {"params": [log_scales], "lr": 0.0022},
        {"params": [quats], "lr": 0.0008},
        {"params": [colors], "lr": 0.0035},
        {"params": [opacity_logits], "lr": 0.025},
    ]
    if sh_rest is not None:
        param_groups.append({"params": [sh_rest], "lr": 0.0008})

    optimizer = torch.optim.Adam(param_groups, eps=1e-8)
    ssim_win = _make_gaussian_window(11, 3, device=device)
    rng = np.random.default_rng(707)
    order: list[int] = []

    for step in range(polish_steps):
        if not order:
            order = rng.permutation(n_frames).tolist()
        fidx = order.pop()
        gt_img = gt_full_gpu[fidx]
        R_cw = R_cw_gpu[fidx]
        t_cw = t_cw_gpu[fidx]
        c_pos = cam_pos_gpu[fidx]

        bg_g = float(rng.uniform(0.15, 0.85))
        optimizer.zero_grad(set_to_none=True)

        scales_lin = torch.exp(log_scales.clamp(log_min_s, log_max_s))
        opac_lin = torch.sigmoid(opacity_logits)
        dc_lin = colors.clamp(0.0, 1.0)
        if sh_rest is not None:
            dirs = means - c_pos[None, :]
            dirs = dirs / dirs.norm(dim=-1, keepdim=True).clamp(min=1e-6)
            cols_view = eval_sh_colors(dc_lin, sh_rest, dirs, active_degree=2)
        else:
            cols_view = dc_lin

        out = project_and_rasterize_3dgs(
            means=means,
            scales=scales_lin,
            quats_wxyz=quats,
            colors_rgb01=cols_view,
            opacities=opac_lin,
            R_cw=R_cw,
            t_cw=t_cw,
            fx=intr.fx,
            fy=intr.fy,
            cx=intr.cx,
            cy=intr.cy,
            width=intr.width,
            height=intr.height,
            bg_color=(bg_g, bg_g, bg_g),
        )
        pred_rgb = out["rgb"]

        l1 = torch.abs(pred_rgb - gt_img).mean()
        dssim = _fast_dssim_loss(pred_rgb, gt_img, ssim_win)
        photo_loss = 0.80 * l1 + 0.20 * dssim

        dist_w = 0.012 if is_outdoor else 0.020
        s_sorted, _ = torch.sort(scales_lin, dim=-1)
        loss_flat = 0.025 * s_sorted[:, 0].mean() + 0.0006 * F.relu(s_sorted[:, 2] / s_sorted[:, 1].clamp(min=1e-5) - 10.0).mean()
        loss_opac = 0.0018 * opac_lin.mean()

        loss = photo_loss + dist_w * out["distortion"].mean() + loss_flat + loss_opac
        loss.backward()
        optimizer.step()

        with torch.no_grad():
            colors.clamp_(0.0, 1.0)
            log_scales.clamp_(log_min_s, log_max_s)

    # --- STAGE 3: Gentle Final Post-Polish Opacity + Visibility + kNN Sweep ---
    with torch.no_grad():
        opac_final = torch.sigmoid(opacity_logits)
        scales_final = torch.exp(log_scales.clamp(log_min_s, log_max_s))
        quats_final = quats / quats.norm(dim=-1, keepdim=True).clamp(min=1e-8)
        cols_final = colors.clamp(0.0, 1.0)

        contrib_v, _, min_c_d = _compute_contributing_views_gpu(
            means, scales_final, quats_final, cols_final, opac_final,
            R_cw_gpu, t_cw_gpu, cam_centers_gpu, intr,
            weight_thresh=0.004, min_cam_dist=min_cam_dist,
        )
        keep_f = (opac_final >= 0.05) & (contrib_v >= 2) & (min_c_d >= min_cam_dist)
        if int(keep_f.sum().item()) < 15000:
            keep_f = opac_final >= 0.05

        m_f = means[keep_f].cpu().numpy().astype(np.float32)
        s_f = scales_final[keep_f].cpu().numpy().astype(np.float32)
        c_f = cols_final[keep_f].cpu().numpy().astype(np.float32)
        knn_f = _knn_floater_mask(m_f, s_f, c_f, is_outdoor=is_outdoor, k=15)

        means_res = m_f[knn_f]
        scales_res = s_f[knn_f]
        quats_res = quats_final[keep_f].cpu().numpy().astype(np.float32)[knn_f]
        colors_u8 = np.clip(np.round(c_f[knn_f] * 255.0), 0, 255).astype(np.uint8)
        opac_res = opac_final[keep_f].cpu().numpy().astype(np.float32)[knn_f]
        sh_rest_res = (
            sh_rest[keep_f].detach().cpu().numpy().astype(np.float32)[knn_f]
            if sh_rest is not None
            else None
        )

    print(
        f"  [brush_cleaned] Final clean splats: {len(means_res):,} "
        f"(total pruned: {100.0 * (1.0 - len(means_res) / max(n_raw, 1)):.1f}%)",
        flush=True,
    )

    build_time_sec = time.perf_counter() - t0
    peak_vram_mb = (
        float(torch.cuda.max_memory_allocated()) / (1024.0 * 1024.0)
        if device.type == "cuda"
        else 0.0
    )

    splats_dict: dict[str, np.ndarray] = {
        "means": means_res,
        "scales": scales_res,
        "quats": quats_res,
        "colors": colors_u8,
        "opacities": opac_res,
    }
    if sh_rest_res is not None:
        splats_dict["sh_rest"] = sh_rest_res

    return {
        "method_id": "brush_cleaned",
        "display_name": "Brush v0.3 Floater-Cleaned 3DGS (SH2)",
        "display_name_zh": "✨ 净化版 · Brush去黑絮",
        "description": (
            f"Surgical floater removal on Brush v0.3.0 SH2 splats ({n_raw:,} -> {len(means_res):,}): "
            f"free-space depth carving + calibrated multi-view visibility + lens + dark-speck kNN pruning + "
            f"{polish_steps}-step random-BG & depth-distortion polish (zero eval/GT leakage)."
        ),
        "category": "production_3dgs",
        "license": "Apache-2.0",
        "uses_gt_depth": False,
        "has_splats": True,
        "points": means_res,
        "colors": colors_u8,
        "confidence": opac_res,
        "splats": splats_dict,
        "build_time_sec": build_time_sec,
        "peak_vram_mb": peak_vram_mb,
        "point_radius": 2,
    }
