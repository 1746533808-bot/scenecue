"""Phase 7: Wide Steep Top-Down Difix3D+ Distilled 3DGS (`difix3d_wide_topdown`).

Specifically cures the ugly steep top-down smooth white desk (`scene_03`) and wooden table
(`scene_04`) in pure 3DGS via 3 progressive steep elevation distillation rounds:
  - Round 1: +25°..32° elevated orbit (10 views) -> Difix3D+ (nearest input ref) -> 350 steps + split
  - Round 2: +42°..52° steep orbit   (10 views) -> Difix3D+ (nearest input ref) -> 350 steps + split
  - Round 3: +60°..74° steep top-down (10 views) -> Difix3D+ (nearest input ref) -> 400 steps
Each distillation step mixes 55% real input frames + 45% Difix3D+ top-down views with
opacity-fill solidifying loss (alpha -> 1 on desk/table), 2DGS depth distortion,
edge-aware depth flatness, and final visibility + kNN floater cleanup.

STRICT ZERO-LEAKAGE GUARANTEE:
  - Uses ONLY `load_rgb_only_inputs()` and pure-RGB `difix3d_distilled/splats.npz`.
  - Focal table/desk center & world-up are estimated EXCLUSIVELY from `input_frames.json`.
  - NEVER touches `eval_frames.json`, `gt_depth_path`, or `gt_pointcloud.npz`.
"""

from __future__ import annotations

import gc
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
from .difix_refiner import Difix3DRefiner, select_nearest_input_frame
from .gsplat_warp import project_and_rasterize_3dgs, render_splats_3dgs
from .method_clean_3dgs import _compute_contributing_views_gpu, _edge_aware_smoothness_loss
from .method_difix3d import _load_lpips_alex
from .method_fast_3dgs import _fast_dssim_loss, _make_gaussian_window


def _look_at_cv(eye: np.ndarray, target: np.ndarray, world_up: np.ndarray) -> np.ndarray:
    """Right-handed camera-to-world 4x4 matrix in CV_X_RIGHT_Y_DOWN_Z_FORWARD."""
    eye = np.asarray(eye, dtype=np.float64)
    target = np.asarray(target, dtype=np.float64)
    z_cam = target - eye
    z_cam /= max(float(np.linalg.norm(z_cam)), 1e-8)

    up = np.asarray(world_up, dtype=np.float64)
    if abs(float(np.dot(z_cam, up))) > 0.96:
        up = np.array([0.0, 0.0, -1.0], dtype=np.float64)

    x_cam = np.cross(z_cam, up)
    x_cam /= max(float(np.linalg.norm(x_cam)), 1e-8)
    y_cam = np.cross(z_cam, x_cam)
    y_cam /= max(float(np.linalg.norm(y_cam)), 1e-8)

    pose = np.eye(4, dtype=np.float64)
    pose[:3, 0] = x_cam
    pose[:3, 1] = y_cam
    pose[:3, 2] = z_cam
    pose[:3, 3] = eye
    return pose


def _estimate_input_focal_center(
    frames: list[Any],
    means: torch.Tensor,
    scales: torch.Tensor,
    quats: torch.Tensor,
    colors: torch.Tensor,
    opacities: torch.Tensor,
    intr: CameraIntrinsics,
    device: torch.device,
    is_outdoor: bool,
) -> tuple[np.ndarray, np.ndarray, float]:
    """Estimate focal desk/table 3D center, world_up, and orbit radius strictly from input_frames."""
    downs = np.array([fr.pose_wc[:3, 1] for fr in frames], dtype=np.float64)
    world_up = -downs.mean(axis=0)
    world_up /= max(float(np.linalg.norm(world_up)), 1e-8)

    hits: list[np.ndarray] = []
    step = max(1, len(frames) // 12)
    with torch.inference_mode():
        for fr in frames[::step]:
            _, depth_m, alpha_m, _ = render_splats_3dgs(
                means=means,
                scales=scales,
                quats_wxyz=quats,
                colors=colors,
                opacities=opacities,
                pose_wc=fr.pose_wc,
                intr=intr,
                width=240,
                height=180,
                device=device,
            )
            patch_d = depth_m[70:115, 95:145]
            patch_a = alpha_m[70:115, 95:145]
            ok = (patch_a > 0.55) & (patch_d > 0.5) & (patch_d < 8.0)
            if np.any(ok):
                d_med = float(np.median(patch_d[ok]))
                p_hit = fr.pose_wc[:3, 3] + d_med * fr.pose_wc[:3, 2]
                hits.append(p_hit)

    if hits:
        focal = np.median(np.stack(hits, axis=0), axis=0)
    else:
        cam_c = np.stack([fr.pose_wc[:3, 3] for fr in frames], axis=0)
        cam_f = np.stack([fr.pose_wc[:3, 2] for fr in frames], axis=0)
        focal = cam_c.mean(axis=0) + (2.5 if is_outdoor else 1.7) * cam_f.mean(axis=0)

    cam_c = np.stack([fr.pose_wc[:3, 3] for fr in frames], axis=0)
    dists = np.linalg.norm(cam_c - focal[None, :], axis=1)
    radius = float(np.clip(np.median(dists), 1.4 if not is_outdoor else 2.0, 2.4 if not is_outdoor else 3.2))
    return focal.astype(np.float64), world_up.astype(np.float64), radius


def _sample_elevated_orbit_poses(
    frames: list[Any],
    focal: np.ndarray,
    world_up: np.ndarray,
    radius: float,
    elev_deg_min: float,
    elev_deg_max: float,
    n_views: int,
    is_outdoor: bool,
    rng: np.random.Generator,
) -> list[np.ndarray]:
    """Generate progressive steep elevated/top-down views orbiting around the focal desk/table."""
    # Derive valid azimuth sector from input camera horizontal directions so indoor cameras stay inside the room!
    cam_c = np.stack([fr.pose_wc[:3, 3] for fr in frames], axis=0)
    vecs = cam_c - focal[None, :]
    # Project onto horizontal plane orthogonal to world_up
    horiz = vecs - (vecs @ world_up)[:, None] * world_up[None, :]
    h_norms = np.linalg.norm(horiz, axis=1, keepdims=True)
    horiz_u = horiz / np.maximum(h_norms, 1e-6)

    # Basis vectors on horizontal plane
    ref_h = horiz_u[0]
    ref_h = ref_h - float(np.dot(ref_h, world_up)) * world_up
    ref_h /= max(float(np.linalg.norm(ref_h)), 1e-8)
    ortho_h = np.cross(world_up, ref_h)
    ortho_h /= max(float(np.linalg.norm(ortho_h)), 1e-8)

    poses: list[np.ndarray] = []
    if is_outdoor:
        # Full 360° orbit around the garden table
        azs = np.linspace(0.0, 2.0 * math.pi, n_views, endpoint=False) + rng.uniform(-0.12, 0.12, size=n_views)
        dirs_h = [math.cos(a) * ref_h + math.sin(a) * ortho_h for a in azs]
    else:
        # Sample azimuths smoothly spanning the input camera sector (never goes behind the office wall!)
        sel_idx = np.linspace(0, len(horiz_u) - 1, n_views).round().astype(int)
        dirs_h = [horiz_u[int(k)] for k in sel_idx]

    for i, dh_dir in enumerate(dirs_h):
        elev_deg = float(elev_deg_min + (elev_deg_max - elev_deg_min) * (i / max(n_views - 1, 1)))
        elev_rad = math.radians(elev_deg)
        r_use = radius * float(rng.uniform(0.88, 1.04))
        # Subtle jitter on target so entire tabletop + surrounding edges get crisp coverage
        t_jit = rng.normal(0.0, 0.08 if not is_outdoor else 0.14, size=3)
        t_jit = t_jit - float(np.dot(t_jit, world_up)) * world_up
        target = focal + t_jit

        eye = target + r_use * (math.cos(elev_rad) * dh_dir + math.sin(elev_rad) * world_up)
        poses.append(_look_at_cv(eye, target, world_up=world_up))
    return poses


def run_difix3d_wide_topdown(
    bench_root: Path,
    scene_dir: Path,
    intr: CameraIntrinsics,
    scene_id: str,
    is_outdoor: bool = False,
    base_method: str = "difix3d_distilled",
) -> dict[str, Any]:
    """Run 3-round progressive steep top-down Difix3D+ 3DGS distillation on RTX 4060 8GB."""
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

    # Warm-start from pure-RGB difix3d_distilled (fallback to clean_3dgs_mcmc)
    base_path = bench_root / "outputs" / scene_id / base_method / "splats.npz"
    if not base_path.exists():
        base_path = bench_root / "outputs" / scene_id / "clean_3dgs_mcmc" / "splats.npz"
    if not base_path.exists():
        raise FileNotFoundError(f"Warm-start 3DGS splats not found for {scene_id}: {base_path}")

    sp = np.load(base_path)
    means_np = np.asarray(sp["means"], dtype=np.float32)
    scales_np = np.asarray(sp["scales"], dtype=np.float32)
    quats_np = np.asarray(sp["quats"], dtype=np.float32)
    cols_np = (np.asarray(sp["colors"], dtype=np.float32) / 255.0).clip(0.01, 0.99)
    opac_np = np.asarray(sp["opacities"], dtype=np.float32).clip(0.02, 0.98)

    # Upload real input frames & camera matrices
    gt_full_gpu: list[torch.Tensor] = []
    R_cw_gpu: list[torch.Tensor] = []
    t_cw_gpu: list[torch.Tensor] = []
    for i, fr in enumerate(frames):
        gt_full_gpu.append(torch.from_numpy(rgbs_np[i]).to(device=device, dtype=torch.float32) / 255.0)
        pose_cw = np.linalg.inv(fr.pose_wc)
        R_cw_gpu.append(torch.from_numpy(pose_cw[:3, :3].astype(np.float32)).to(device=device))
        t_cw_gpu.append(torch.from_numpy(pose_cw[:3, 3].astype(np.float32)).to(device=device))
    cam_centers_gpu = torch.from_numpy(cam_centers).to(device=device)

    means = torch.nn.Parameter(torch.from_numpy(means_np).to(device=device, dtype=torch.float32))
    log_scales = torch.nn.Parameter(torch.log(torch.from_numpy(scales_np).to(device=device, dtype=torch.float32).clamp(min=1e-4)))
    quats = torch.nn.Parameter(torch.from_numpy(quats_np).to(device=device, dtype=torch.float32))
    colors = torch.nn.Parameter(torch.from_numpy(cols_np).to(device=device, dtype=torch.float32))
    opacity_logits = torch.nn.Parameter(torch.log(torch.from_numpy(opac_np / (1.0 - opac_np)).to(device=device, dtype=torch.float32)))

    exp_delta_A = torch.nn.Parameter(torch.zeros((n_frames, 3, 3), device=device, dtype=torch.float32))
    exp_bias = torch.nn.Parameter(torch.zeros((n_frames, 3), device=device, dtype=torch.float32))
    eye3 = torch.eye(3, device=device, dtype=torch.float32)

    min_scale_m = 0.0012
    max_scale_m = float(np.clip(scene_extent * 0.050, 0.08, 0.95))
    log_min_s = math.log(min_scale_m)
    log_max_s = math.log(max_scale_m)
    min_cam_dist = 0.22 if not is_outdoor else 0.35
    max_splats_cap = 85_000

    # Estimate focal desk/table center & world-up strictly from input_frames
    focal_center, world_up, orbit_r = _estimate_input_focal_center(
        frames,
        means.detach(),
        torch.exp(log_scales.detach().clamp(log_min_s, log_max_s)),
        quats.detach() / quats.detach().norm(dim=-1, keepdim=True).clamp(min=1e-8),
        colors.detach().clamp(0.0, 1.0),
        torch.sigmoid(opacity_logits.detach()),
        intr,
        device=device,
        is_outdoor=is_outdoor,
    )

    ssim_win = _make_gaussian_window(11, 3, device=device)
    lpips_fn = _load_lpips_alex(device)
    refiner = Difix3DRefiner(device=device.type)
    rng = np.random.default_rng(7703)

    # 3 progressive elevation rounds: +25°..32° -> +42°..52° -> +60°..74° steep top-down!
    rounds = [
        {"elev_min": 25.0, "elev_max": 33.0, "n_views": 10, "steps": 350, "difix_w": 0.45, "lr_m": 0.000045 * scene_extent, "do_split": True},
        {"elev_min": 42.0, "elev_max": 52.0, "n_views": 10, "steps": 350, "difix_w": 0.50, "lr_m": 0.000035 * scene_extent, "do_split": True},
        {"elev_min": 60.0, "elev_max": 74.0, "n_views": 10, "steps": 400, "difix_w": 0.55, "lr_m": 0.000025 * scene_extent, "do_split": False},
    ]

    all_topdown_R: list[torch.Tensor] = []
    all_topdown_t: list[torch.Tensor] = []
    all_topdown_c: list[np.ndarray] = []

    for r_idx, cfg in enumerate(rounds):
        novel_poses = _sample_elevated_orbit_poses(
            frames=frames,
            focal=focal_center,
            world_up=world_up,
            radius=orbit_r,
            elev_deg_min=cfg["elev_min"],
            elev_deg_max=cfg["elev_max"],
            n_views=cfg["n_views"],
            is_outdoor=is_outdoor,
            rng=rng,
        )

        rendered_pairs: list[tuple[np.ndarray, np.ndarray, np.ndarray]] = []
        with torch.inference_mode():
            scales_cur = torch.exp(log_scales.clamp(log_min_s, log_max_s))
            opac_cur = torch.sigmoid(opacity_logits)
            quats_cur = quats / quats.norm(dim=-1, keepdim=True).clamp(min=1e-8)
            cols_cur = colors.clamp(0.0, 1.0)
            for pose_wc in novel_poses:
                rend_rgb, _, _, _ = render_splats_3dgs(
                    means=means,
                    scales=scales_cur,
                    quats_wxyz=quats_cur,
                    colors=cols_cur,
                    opacities=opac_cur,
                    pose_wc=pose_wc,
                    intr=intr,
                    width=intr.width,
                    height=intr.height,
                    device=device,
                )
                near_idx, _ = select_nearest_input_frame(pose_wc, frames, scene_extent=scene_extent)
                rendered_pairs.append((pose_wc, rend_rgb, rgbs_np[near_idx]))

        # Refine all steep elevated renders via Difix3D+ using ONLY nearest input photo!
        refiner.to_gpu()
        difix_imgs_gpu: list[torch.Tensor] = []
        difix_R_gpu: list[torch.Tensor] = []
        difix_t_gpu: list[torch.Tensor] = []

        for pose_wc, rend_rgb, ref_rgb in rendered_pairs:
            fixed_rgb, _ = refiner.refine_rgb(rend_rgb, ref_rgb, timestep=199)
            difix_imgs_gpu.append(torch.from_numpy(fixed_rgb).to(device=device, dtype=torch.float32) / 255.0)
            pcw = np.linalg.inv(pose_wc)
            R_t = torch.from_numpy(pcw[:3, :3].astype(np.float32)).to(device=device)
            t_t = torch.from_numpy(pcw[:3, 3].astype(np.float32)).to(device=device)
            difix_R_gpu.append(R_t)
            difix_t_gpu.append(t_t)
            all_topdown_R.append(R_t)
            all_topdown_t.append(t_t)
            all_topdown_c.append(pose_wc[:3, 3].astype(np.float32))

        refiner.to_cpu()

        def _make_opt() -> torch.optim.Adam:
            return torch.optim.Adam(
                [
                    {"params": [means], "lr": cfg["lr_m"]},
                    {"params": [log_scales], "lr": 0.0032},
                    {"params": [quats], "lr": 0.0012},
                    {"params": [colors], "lr": 0.0060},
                    {"params": [opacity_logits], "lr": 0.030},
                    {"params": [exp_delta_A, exp_bias], "lr": 0.0010},
                ],
                eps=1e-8,
            )

        optimizer = _make_opt()
        grad_acc = torch.zeros((len(means),), device=device, dtype=torch.float32)
        grad_cnt = torch.zeros((len(means),), device=device, dtype=torch.float32)

        n_difix = len(difix_imgs_gpu)
        order_in: list[int] = []
        order_df: list[int] = []

        # Center crop region for opacity-fill solidifying loss on steep top-down tabletop
        y_a, y_b = int(intr.height * 0.2), int(intr.height * 0.8)
        x_a, x_b = int(intr.width * 0.2), int(intr.width * 0.8)

        for step in range(cfg["steps"]):
            # Mix ~55% real input frames + ~45% Difix3D+ steep top-down views!
            use_difix_step = (step % 9 in (1, 3, 5, 7)) and (n_difix > 0)
            if use_difix_step:
                if not order_df:
                    order_df = rng.permutation(n_difix).tolist()
                didx = order_df.pop()
                gt_img = difix_imgs_gpu[didx]
                R_cw = difix_R_gpu[didx]
                t_cw = difix_t_gpu[didx]
                view_w = cfg["difix_w"]
            else:
                if not order_in:
                    order_in = rng.permutation(n_frames).tolist()
                fidx = order_in.pop()
                gt_img = gt_full_gpu[fidx]
                R_cw = R_cw_gpu[fidx]
                t_cw = t_cw_gpu[fidx]
                view_w = 1.0

            bg_g = float(rng.uniform(0.15, 0.85))
            optimizer.zero_grad(set_to_none=True)

            scales_lin = torch.exp(log_scales.clamp(log_min_s, log_max_s))
            opac_lin = torch.sigmoid(opacity_logits)
            cols_lin = colors.clamp(0.0, 1.0)

            out = project_and_rasterize_3dgs(
                means=means,
                scales=scales_lin,
                quats_wxyz=quats,
                colors_rgb01=cols_lin,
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
            pred_raw = out["rgb"]

            if not use_difix_step:
                dA_c = exp_delta_A[fidx] - exp_delta_A.mean(dim=0)
                db_c = exp_bias[fidx] - exp_bias.mean(dim=0)
                A_k = eye3 + dA_c.clamp(-0.16, 0.16)
                b_k = db_c.clamp(-0.10, 0.10)
                pred_rgb = (torch.einsum("hwc,dc->hwd", pred_raw, A_k) + b_k).clamp(0.0, 1.0)
                loss_exp = 0.002 * ((dA_c ** 2).mean() + (db_c ** 2).mean())
            else:
                pred_rgb = pred_raw
                loss_exp = 0.0

            l1 = torch.abs(pred_rgb - gt_img).mean()
            dssim = _fast_dssim_loss(pred_rgb, gt_img, ssim_win)
            photo_loss = 0.78 * l1 + 0.22 * dssim

            if use_difix_step or (step % 3 == 0):
                p_in = F.interpolate(pred_rgb.permute(2, 0, 1).unsqueeze(0) * 2.0 - 1.0, scale_factor=0.5, mode="bilinear", align_corners=False)
                g_in = F.interpolate(gt_img.permute(2, 0, 1).unsqueeze(0) * 2.0 - 1.0, scale_factor=0.5, mode="bilinear", align_corners=False)
                photo_loss = photo_loss + (0.14 if use_difix_step else 0.06) * lpips_fn(p_in, g_in).mean()

            # Opacity-fill solidifying loss on steep top-down center region (closes tabletop gaps!)
            loss_fill = 0.0
            if use_difix_step:
                alpha_center = out["alpha"][y_a:y_b, x_a:x_b]
                loss_fill = 0.06 * ((1.0 - alpha_center) ** 2).mean()

            dist_w = 0.016 if is_outdoor else 0.032
            s_sorted, _ = torch.sort(scales_lin, dim=-1)
            loss_flat = 0.042 * s_sorted[:, 0].mean() + 0.0008 * F.relu(s_sorted[:, 2] / s_sorted[:, 1].clamp(min=1e-5) - 6.0).mean()
            loss_opac = 0.0022 * opac_lin.mean()

            loss = view_w * photo_loss + loss_exp + loss_fill + dist_w * out["distortion"].mean() + loss_flat + loss_opac
            if not is_outdoor:
                loss = loss + 0.012 * _edge_aware_smoothness_loss(pred_raw, gt_img, out["depth"], out["alpha"])

            loss.backward()

            if cfg["do_split"] and step < 150 and means.grad is not None:
                with torch.no_grad():
                    gn = means.grad.norm(dim=-1)
                    grad_acc += gn
                    grad_cnt += (gn > 0).float()

            optimizer.step()

            with torch.no_grad():
                colors.clamp_(0.0, 1.0)
                log_scales.clamp_(log_min_s, log_max_s)

            # Targeted mid-round Gaussian splitting on high-grad top-down desk/table regions!
            if cfg["do_split"] and step == 150 and len(means) < max_splats_cap:
                with torch.no_grad():
                    avg_g = grad_acc / grad_cnt.clamp(min=1.0)
                    budget = min(10_000, max_splats_cap - len(means))
                    k_sel = min(budget, max(1000, int(0.14 * len(means))))
                    top_idx = torch.topk(avg_g, k=k_sel).indices
                    s_sel = torch.exp(log_scales[top_idx].clamp(log_min_s, log_max_s))
                    jitter = torch.randn_like(means[top_idx]) * (s_sel * 0.45)

                    new_means = torch.cat([means.data, means.data[top_idx] + jitter], dim=0)
                    new_log_s = torch.cat([log_scales.data, (log_scales.data[top_idx] - math.log(1.45)).clamp(log_min_s, log_max_s)], dim=0)
                    new_log_s[top_idx] = (new_log_s[top_idx] - math.log(1.45)).clamp(log_min_s, log_max_s)
                    new_quats = torch.cat([quats.data, quats.data[top_idx]], dim=0)
                    new_cols = torch.cat([colors.data, colors.data[top_idx]], dim=0)
                    new_opac = torch.cat([opacity_logits.data, opacity_logits.data[top_idx]], dim=0)

                    means = torch.nn.Parameter(new_means)
                    log_scales = torch.nn.Parameter(new_log_s)
                    quats = torch.nn.Parameter(new_quats)
                    colors = torch.nn.Parameter(new_cols)
                    opacity_logits = torch.nn.Parameter(new_opac)
                    optimizer = _make_opt()
                    grad_acc = torch.zeros((len(means),), device=device, dtype=torch.float32)
                    grad_cnt = torch.zeros((len(means),), device=device, dtype=torch.float32)

        del difix_imgs_gpu, difix_R_gpu, difix_t_gpu, optimizer
        if device.type == "cuda":
            torch.cuda.empty_cache()

    del lpips_fn
    if device.type == "cuda":
        torch.cuda.synchronize()

    # Final anti-floater visibility + kNN cleanup (counting visibility across input + steep top-down views)
    with torch.no_grad():
        opac_final = torch.sigmoid(opacity_logits)
        scales_final = torch.exp(log_scales.clamp(log_min_s, log_max_s))
        quats_final = quats / quats.norm(dim=-1, keepdim=True).clamp(min=1e-8)
        cols_final = colors.clamp(0.0, 1.0)

        eval_R = R_cw_gpu + all_topdown_R[::2]
        eval_t = t_cw_gpu + all_topdown_t[::2]
        eval_c_np = np.concatenate([cam_centers, np.stack(all_topdown_c[::2], axis=0)], axis=0) if all_topdown_c else cam_centers
        eval_c_gpu = torch.from_numpy(eval_c_np.astype(np.float32)).to(device=device)
        contrib_v, max_w_g, min_c_d = _compute_contributing_views_gpu(
            means, scales_final, quats_final, cols_final, opac_final,
            eval_R, eval_t, eval_c_gpu, intr,
            weight_thresh=0.025, min_cam_dist=min_cam_dist,
        )
        s_sorted, _ = torch.sort(scales_final, dim=-1)
        aniso_ratio = s_sorted[:, 2] / s_sorted[:, 1].clamp(min=1e-5)

        keep = (
            (opac_final >= 0.10)
            & ((contrib_v >= 2) | (is_outdoor & (contrib_v >= 1) & (max_w_g >= 0.22)))
            & (min_c_d >= min_cam_dist)
            & (s_sorted[:, 2] <= max_scale_m * 0.85)
            & (aniso_ratio <= 12.0)
        )
        if int(keep.sum().item()) < 5000:
            keep = opac_final >= 0.06

        m_np = means[keep].cpu().numpy().astype(np.float32)
        c_np = cols_final[keep].cpu().numpy().astype(np.float32)
        tree = cKDTree(m_np)
        d_knn = tree.query(m_np, k=11, workers=-1)[0][:, 1:].mean(axis=1)
        med_d = float(np.median(d_knn))
        knn_ok = d_knn <= (med_d * (3.2 if is_outdoor else 2.5))

        means_res = m_np[knn_ok]
        scales_res = scales_final[keep].cpu().numpy().astype(np.float32)[knn_ok]
        quats_res = quats_final[keep].cpu().numpy().astype(np.float32)[knn_ok]
        colors_u8 = np.clip(np.round(c_np[knn_ok] * 255.0), 0, 255).astype(np.uint8)
        opac_res = opac_final[keep].cpu().numpy().astype(np.float32)[knn_ok]

    build_time_sec = time.perf_counter() - t0
    peak_vram_mb = (
        float(torch.cuda.max_memory_allocated()) / (1024.0 * 1024.0)
        if device.type == "cuda"
        else 0.0
    )

    refiner.to_cpu()
    del refiner
    gc.collect()
    if device.type == "cuda":
        torch.cuda.empty_cache()

    return {
        "method_id": "difix3d_wide_topdown",
        "display_name": "Difix3D+ Wide Top-Down 3DGS (+25°->+74°)",
        "display_name_zh": "✨ 俯视增强 · Difix3D+大视角",
        "description": (
            f"3-round progressive steep elevated/top-down (+25°->+52°->+74°, 30 views) NVIDIA Difix3D+ "
            f"distillation with opacity-fill solidifying loss, targeted splitting, and kNN floater cleanup "
            f"({len(means_res):,} splats; strictly input-only refs, zero eval/GT leakage)."
        ),
        "category": "difix3d_3dgs",
        "license": "NVIDIA-Difix3D+",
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
