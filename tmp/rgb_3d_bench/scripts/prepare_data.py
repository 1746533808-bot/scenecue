"""Prepare SceneCue RGB-to-3D benchmark dataset (scene_01) from Microsoft 7-Scenes (heads / seq-01).

Key pipeline steps:
1. Scan raw 7-Scenes frames (color.png, depth.png, pose.txt) for valid poses & sharpness.
2. Calibrate/verify the Kinect v1 RGB camera intrinsics (K_rgb) and rigid depth-to-RGB
   extrinsic (T_d2rgb) via multi-view photometric consistency across sharp frames
   (fixing 7-Scenes' known raw RGB-vs-Depth uncalibrated offset).
3. Select 16 sharp, well-spaced parallax input frames and 5 strictly disjoint held-out
   eval frames inside the scene's spatial span.
4. Register each frame's raw depth map into its RGB optical frame (Z-buffered, uint16 mm)
   so rgb_path, gt_depth_path, pose_wc, and intrinsics share one exact camera frame.
5. Transform world poses to WORLD_RIGHT_HANDED_METERS_Y_UP (det=+1 pure rigid transform,
   level desk plane, centered near origin) while keeping camera axes CV_X_RIGHT_Y_DOWN_Z_FORWARD.
6. Fuse ONLY input GT RGB-D frames into gt_pointcloud.npz (~90k-110k points, edge-cleaned,
   voxel-downsampled, statistical-outlier-cleaned).
7. Run coordinate sanity verification by reprojecting gt_pointcloud.npz into every held-out
   eval frame and verifying RGB/depth alignment (plus flip/mirror negative checks).
"""

from __future__ import annotations

import argparse
import json
import math
import time
from pathlib import Path
from typing import Any

import cv2
import numpy as np
from PIL import Image
from scipy.optimize import least_squares
from scipy.spatial import cKDTree
from scipy.spatial.transform import Rotation


BENCH_ROOT = Path(__file__).resolve().parent.parent
RAW_SEQ_DIR = BENCH_ROOT / "data" / "raw" / "heads" / "heads" / "seq-01"
OUT_DIR = BENCH_ROOT / "data" / "scene_01"

# Official Kinect v1 depth camera intrinsics used by Microsoft 7-Scenes KinectFusion
K_DEPTH = np.array(
    [
        [585.0, 0.0, 320.0],
        [0.0, 585.0, 240.0],
        [0.0, 0.0, 1.0],
    ],
    dtype=np.float64,
)

IMG_W = 640
IMG_H = 480
DEPTH_MIN_M = 0.30
DEPTH_MAX_M = 4.00


def load_pose(pose_path: Path) -> np.ndarray | None:
    arr = np.loadtxt(pose_path, dtype=np.float64)
    if arr.shape != (4, 4) or not np.all(np.isfinite(arr)):
        return None
    det = np.linalg.det(arr[:3, :3])
    if abs(det - 1.0) > 1e-2:
        return None
    # Re-orthonormalize R slightly if numerical drift exists
    u, _, vt = np.linalg.svd(arr[:3, :3])
    r = u @ vt
    if np.linalg.det(r) < 0:
        r = -r
    pose = np.eye(4, dtype=np.float64)
    pose[:3, :3] = r
    pose[:3, 3] = arr[:3, 3]
    return pose


def load_raw_depth_m(depth_path: Path) -> np.ndarray:
    raw = np.array(Image.open(depth_path), dtype=np.uint16)
    valid = (raw > 0) & (raw < 65535)
    depth_m = np.where(valid, raw.astype(np.float32) * 1e-3, 0.0)
    depth_m[(depth_m < DEPTH_MIN_M) | (depth_m > DEPTH_MAX_M)] = 0.0
    return depth_m


def load_rgb(color_path: Path) -> np.ndarray:
    return np.array(Image.open(color_path).convert("RGB"), dtype=np.uint8)


def compute_sharpness(rgb: np.ndarray) -> float:
    gray = cv2.cvtColor(rgb, cv2.COLOR_RGB2GRAY)
    return float(cv2.Laplacian(gray, cv2.CV_64F).var())


def depth_discontinuity_mask(depth_m: np.ndarray, max_grad_m: float = 0.05) -> np.ndarray:
    """Return boolean mask of clean depth pixels away from flying-pixel depth edges."""
    valid = depth_m > 0
    if not np.any(valid):
        return valid
    # Replace invalid with local value via dilation/erosion trick using large sentinel
    d_hi = np.where(valid, depth_m, 0.0)
    d_lo = np.where(valid, depth_m, 1e6)
    kernel = np.ones((3, 3), dtype=np.uint8)
    max_nb = cv2.dilate(d_hi, kernel)
    min_nb = cv2.erode(d_lo, kernel)
    # Require all 3x3 neighbors valid or jump within threshold
    has_invalid_nb = cv2.erode(valid.astype(np.uint8), kernel) == 0
    jump = (max_nb - min_nb) > max_grad_m
    return valid & (~jump) & (~has_invalid_nb)


def make_transform(rotvec: np.ndarray, trans: np.ndarray) -> np.ndarray:
    T = np.eye(4, dtype=np.float64)
    T[:3, :3] = Rotation.from_rotvec(rotvec).as_matrix()
    T[:3, 3] = trans
    return T


def sample_bilinear(img: np.ndarray, u: np.ndarray, v: np.ndarray) -> tuple[np.ndarray, np.ndarray]:
    """Bilinearly sample HxWxC float image at coordinates (u, v)."""
    h, w = img.shape[:2]
    in_bounds = (u >= 1.0) & (u < w - 2.0) & (v >= 1.0) & (v < h - 2.0)
    u_c = np.clip(u, 0.0, w - 1.001)
    v_c = np.clip(v, 0.0, h - 1.001)
    u0 = np.floor(u_c).astype(np.int32)
    v0 = np.floor(v_c).astype(np.int32)
    du = (u_c - u0)[..., None]
    dv = (v_c - v0)[..., None]
    c00 = img[v0, u0]
    c10 = img[v0, u0 + 1]
    c01 = img[v0 + 1, u0]
    c11 = img[v0 + 1, u0 + 1]
    val = (
        c00 * (1.0 - du) * (1.0 - dv)
        + c10 * du * (1.0 - dv)
        + c01 * (1.0 - du) * dv
        + c11 * du * dv
    )
    return val, in_bounds


def calibrate_rgb_camera(samples: list[dict[str, Any]]) -> tuple[np.ndarray, np.ndarray, dict[str, Any]]:
    """Estimate/verify K_rgb and T_depth_to_rgb via multi-view photometric alignment."""
    print(f"[Calib] Loading {len(samples)} calibration frames...")
    frames = []
    for s in samples:
        seq_dir = Path(s["seq_dir"])
        stem = s["raw_stem"]
        pose = load_pose(seq_dir / f"{stem}.pose.txt")
        if pose is None:
            continue
        rgb = load_rgb(seq_dir / f"{stem}.color.png").astype(np.float32) / 255.0
        depth = load_raw_depth_m(seq_dir / f"{stem}.depth.png")
        clean = depth_discontinuity_mask(depth, max_grad_m=0.04)
        frames.append({"idx": s["idx"], "pose_d": pose, "rgb": rgb, "depth": depth, "clean": clean})

    # Precompute 3D world points sampled from clean depth regions for neighbor pairs
    pairs = []
    rng = np.random.default_rng(42)
    u_grid, v_grid = np.meshgrid(np.arange(IMG_W, dtype=np.float64), np.arange(IMG_H, dtype=np.float64))
    fx_d, fy_d, cx_d, cy_d = K_DEPTH[0, 0], K_DEPTH[1, 1], K_DEPTH[0, 2], K_DEPTH[1, 2]

    for i in range(len(frames) - 1):
        fa, fb = frames[i], frames[i + 1]
        # Only use points with moderate RGB gradient in fa? Better: uniform sample of clean depth
        ys, xs = np.where(fa["clean"])
        if len(xs) < 1000:
            continue
        sel = rng.choice(len(xs), size=min(2500, len(xs)), replace=False)
        xs, ys = xs[sel], ys[sel]
        z = fa["depth"][ys, xs].astype(np.float64)
        x_d = (xs - cx_d) * z / fx_d
        y_d = (ys - cy_d) * z / fy_d
        pts_d_a = np.stack([x_d, y_d, z], axis=1)  # (M, 3) in fa depth cam

        # Transform pts_d_a into fb depth cam
        T_b_from_a_d = np.linalg.inv(fb["pose_d"]) @ fa["pose_d"]
        pts_d_b = (pts_d_a @ T_b_from_a_d[:3, :3].T) + T_b_from_a_d[:3, 3]

        # Visibility check against fb depth map (avoid occluded points!)
        zb = pts_d_b[:, 2]
        valid_b = zb > DEPTH_MIN_M
        ub = np.round(pts_d_b[:, 0] * fx_d / np.maximum(zb, 1e-6) + cx_d).astype(np.int32)
        vb = np.round(pts_d_b[:, 1] * fy_d / np.maximum(zb, 1e-6) + cy_d).astype(np.int32)
        valid_b &= (ub >= 2) & (ub < IMG_W - 2) & (vb >= 2) & (vb < IMG_H - 2)
        if np.sum(valid_b) < 400:
            continue
        fb_z_obs = fb["depth"][vb[valid_b], ub[valid_b]]
        vis = (fb_z_obs > DEPTH_MIN_M) & (np.abs(fb_z_obs - zb[valid_b]) < 0.03)
        keep_idx = np.where(valid_b)[0][vis]
        if len(keep_idx) < 300:
            continue
        # Subsample to 1200 points per pair
        if len(keep_idx) > 1200:
            keep_idx = rng.choice(keep_idx, size=1200, replace=False)

        # Slightly blur RGB for smooth optimization basin
        rgb_a_blur = cv2.GaussianBlur(fa["rgb"], (3, 3), 0.7)
        rgb_b_blur = cv2.GaussianBlur(fb["rgb"], (3, 3), 0.7)
        pairs.append(
            {
                "pts_a": pts_d_a[keep_idx],
                "pts_b": pts_d_b[keep_idx],
                "rgb_a": rgb_a_blur,
                "rgb_b": rgb_b_blur,
                "rgb_a_sharp": fa["rgb"],
                "rgb_b_sharp": fb["rgb"],
            }
        )

    def eval_params(params: np.ndarray, sharp: bool = False) -> np.ndarray:
        fx, fy, cx, cy, rx, ry, rz, tx, ty, tz = params
        T_d2rgb = make_transform(np.array([rx, ry, rz]), np.array([tx, ty, tz]))
        R = T_d2rgb[:3, :3]
        t = T_d2rgb[:3, 3]
        res_list = []
        for p in pairs:
            pa = p["pts_a"] @ R.T + t
            pb = p["pts_b"] @ R.T + t
            ua = pa[:, 0] * fx / np.maximum(pa[:, 2], 1e-6) + cx
            va = pa[:, 1] * fy / np.maximum(pa[:, 2], 1e-6) + cy
            ub = pb[:, 0] * fx / np.maximum(pb[:, 2], 1e-6) + cx
            vb = pb[:, 1] * fy / np.maximum(pb[:, 2], 1e-6) + cy
            ra = p["rgb_a_sharp"] if sharp else p["rgb_a"]
            rb = p["rgb_b_sharp"] if sharp else p["rgb_b"]
            ca, m_a = sample_bilinear(ra, ua, va)
            cb, m_b = sample_bilinear(rb, ub, vb)
            mask = m_a & m_b & (pa[:, 2] > 0.2) & (pb[:, 2] > 0.2)
            diff = np.where(mask[:, None], ca - cb, 0.0)
            res_list.append(diff.reshape(-1))
        return np.concatenate(res_list)

    def params_psnr(params: np.ndarray) -> float:
        r = eval_params(params, sharp=True)
        nz = r[r != 0.0]
        mse = float(np.mean(nz * nz)) if len(nz) > 0 else 1.0
        return float(-10.0 * math.log10(max(mse, 1e-10)))

    p_uncal = np.array([585.0, 585.0, 320.0, 240.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0], dtype=np.float64)
    p_nom_neg = np.array([525.0, 525.0, 320.0, 240.0, 0.0, 0.0, 0.0, -0.025, 0.0, 0.0], dtype=np.float64)
    p_nom_pos = np.array([525.0, 525.0, 320.0, 240.0, 0.0, 0.0, 0.0, 0.025, 0.0, 0.0], dtype=np.float64)

    psnr_uncal = params_psnr(p_uncal)
    psnr_neg = params_psnr(p_nom_neg)
    psnr_pos = params_psnr(p_nom_pos)
    print(
        f"[Calib] Multi-view PSNR check -> uncalibrated(585,0): {psnr_uncal:.2f} dB | "
        f"nominal(525,-2.5cm): {psnr_neg:.2f} dB | nominal(525,+2.5cm): {psnr_pos:.2f} dB"
    )

    lb = np.array([505.0, 505.0, 300.0, 220.0, -0.04, -0.04, -0.04, -0.032, -0.015, -0.010])
    ub = np.array([550.0, 550.0, 340.0, 260.0, 0.04, 0.04, 0.04, -0.018, 0.015, 0.010])
    p0 = p_nom_neg.copy()
    sol = least_squares(
        eval_params,
        p0,
        bounds=(lb, ub),
        loss="soft_l1",
        f_scale=0.05,
        max_nfev=60,
        x_scale=np.array([10.0, 10.0, 5.0, 5.0, 0.005, 0.005, 0.005, 0.005, 0.005, 0.005]),
    )
    p_opt = sol.x
    psnr_opt = params_psnr(p_opt)
    print(
        f"[Calib] Refined -> fx={p_opt[0]:.2f}, fy={p_opt[1]:.2f}, cx={p_opt[2]:.2f}, cy={p_opt[3]:.2f}, "
        f"rotvec={np.round(p_opt[4:7], 4).tolist()}, t={np.round(p_opt[7:10], 4).tolist()} | PSNR={psnr_opt:.2f} dB"
    )

    # Sanity guard: if optimization didn't improve meaningfully over uncalibrated, check best
    if psnr_opt < max(psnr_uncal, psnr_neg, psnr_pos) - 0.1:
        p_opt = p0
        psnr_opt = params_psnr(p_opt)

    K_rgb = np.array(
        [
            [p_opt[0], 0.0, p_opt[2]],
            [0.0, p_opt[1], p_opt[3]],
            [0.0, 0.0, 1.0],
        ],
        dtype=np.float64,
    )
    T_d2rgb = make_transform(p_opt[4:7], p_opt[7:10])
    info = {
        "psnr_uncalibrated_585_db": round(psnr_uncal, 3),
        "psnr_nominal_525_neg25mm_db": round(psnr_neg, 3),
        "psnr_nominal_525_pos25mm_db": round(psnr_pos, 3),
        "psnr_refined_db": round(psnr_opt, 3),
        "t_depth_to_rgb_m": [round(float(x), 5) for x in p_opt[7:10]],
        "rotvec_depth_to_rgb_rad": [round(float(x), 5) for x in p_opt[4:7]],
    }
    return K_rgb, T_d2rgb, info


def register_depth_to_rgb(depth_m: np.ndarray, K_depth: np.ndarray, K_rgb: np.ndarray, T_d2rgb: np.ndarray) -> np.ndarray:
    """Warp raw depth map from depth camera into RGB camera pixel grid using Z-buffering."""
    ys, xs = np.where(depth_m > 0)
    if len(xs) == 0:
        return np.zeros((IMG_H, IMG_W), dtype=np.uint16)
    z = depth_m[ys, xs].astype(np.float64)
    x = (xs - K_depth[0, 2]) * z / K_depth[0, 0]
    y = (ys - K_depth[1, 2]) * z / K_depth[1, 1]
    pts_d = np.stack([x, y, z], axis=1)
    pts_rgb = pts_d @ T_d2rgb[:3, :3].T + T_d2rgb[:3, 3]
    z_rgb = pts_rgb[:, 2]
    valid = (z_rgb >= DEPTH_MIN_M) & (z_rgb <= DEPTH_MAX_M)
    pts_rgb = pts_rgb[valid]
    z_rgb = z_rgb[valid]

    u = pts_rgb[:, 0] * K_rgb[0, 0] / z_rgb + K_rgb[0, 2]
    v = pts_rgb[:, 1] * K_rgb[1, 1] / z_rgb + K_rgb[1, 2]

    # Splat into 2x2 neighborhood? Wait: if f_rgb < f_depth (525 vs 585), points land denser
    # than 1px in RGB so nearest-pixel Z-buffering is already dense, with occasional 1px cracks
    # on grazing surfaces. Use nearest-pixel Z-buffer first, then fill isolated 1px cracks safely.
    ui = np.round(u).astype(np.int32)
    vi = np.round(v).astype(np.int32)
    in_b = (ui >= 0) & (ui < IMG_W) & (vi >= 0) & (vi < IMG_H)
    ui, vi, z_rgb = ui[in_b], vi[in_b], z_rgb[in_b]

    # Sort descending by z so nearest overwrites farthest
    order = np.argsort(-z_rgb)
    ui, vi, z_rgb = ui[order], vi[order], z_rgb[order]

    z_buf = np.zeros((IMG_H, IMG_W), dtype=np.float32)
    z_buf[vi, ui] = z_rgb.astype(np.float32)

    # Safe 1-pixel crack fill: only fill zero pixels whose 4-neighbors have >=3 valid pixels
    # with max-min depth spread < 4cm (prevents bleeding across object silhouettes!)
    missing = z_buf == 0
    if np.any(missing):
        p = np.pad(z_buf, 1, mode="constant", constant_values=0.0)
        n1 = p[:-2, 1:-1]
        n2 = p[2:, 1:-1]
        n3 = p[1:-1, :-2]
        n4 = p[1:-1, 2:]
        stack = np.stack([n1, n2, n3, n4], axis=0)
        v_mask = stack > 0
        cnt = np.sum(v_mask, axis=0)
        s_min = np.min(np.where(v_mask, stack, 1e6), axis=0)
        s_max = np.max(np.where(v_mask, stack, 0.0), axis=0)
        fill_ok = missing & (cnt >= 3) & ((s_max - s_min) < 0.04)
        mean_val = np.sum(stack, axis=0) / np.maximum(cnt, 1)
        z_buf[fill_ok] = mean_val[fill_ok].astype(np.float32)

    depth_mm = np.clip(np.round(z_buf * 1000.0), 0, 65535).astype(np.uint16)
    return depth_mm


def select_frames(seq_dir: Path, n_input: int = 16, n_eval: int = 5, seq_prefix: str = "") -> tuple[list[dict], list[dict]]:
    """Select well-spaced sharp parallax input frames and strictly disjoint eval frames from one sequence."""
    pose_files = sorted(seq_dir.glob("frame-*.pose.txt"))
    all_frames = []
    # Scan every 2nd frame for fast sharpness + trajectory profiling (500 candidates)
    for pf in pose_files[::2]:
        raw_stem = pf.name.replace(".pose.txt", "")
        stem = f"{seq_prefix}/{raw_stem}" if seq_prefix else raw_stem
        idx = int(raw_stem.split("-")[1])
        pose = load_pose(pf)
        if pose is None:
            continue
        rgb = load_rgb(seq_dir / f"{raw_stem}.color.png")
        depth = load_raw_depth_m(seq_dir / f"{raw_stem}.depth.png")
        valid_ratio = float(np.mean(depth > 0))
        if valid_ratio < 0.65:
            continue
        sharp = compute_sharpness(rgb)
        all_frames.append(
            {
                "idx": idx,
                "stem": stem,
                "raw_stem": raw_stem,
                "seq_dir": str(seq_dir),
                "pose_d": pose,
                "pos": pose[:3, 3].copy(),
                "sharpness": sharp,
                "valid_ratio": valid_ratio,
            }
        )

    print(f"[Select] {seq_dir.name}: scanned {len(all_frames)} valid candidates (from {len(pose_files)} total).")
    # Compute cumulative arc-length along camera trajectory (position + small rotation weight)
    arc = np.zeros(len(all_frames), dtype=np.float64)
    for i in range(1, len(all_frames)):
        dp = np.linalg.norm(all_frames[i]["pos"] - all_frames[i - 1]["pos"])
        R_rel = all_frames[i - 1]["pose_d"][:3, :3].T @ all_frames[i]["pose_d"][:3, :3]
        angle = np.arccos(np.clip((np.trace(R_rel) - 1.0) * 0.5, -1.0, 1.0))
        arc[i] = arc[i - 1] + dp + 0.25 * angle

    total_arc = arc[-1]
    print(f"[Select] {seq_dir.name}: trajectory arc metric: {total_arc:.2f} m-equiv")

    # Place n_input anchors evenly along [3%, 97%] of arc length, pick sharpest in local window
    input_targets = np.linspace(0.03 * total_arc, 0.97 * total_arc, n_input)
    step = (input_targets[1] - input_targets[0]) if n_input > 1 else total_arc
    used_indices: set[int] = set()
    input_selected = []

    for t in input_targets:
        window = [
            f
            for f, a in zip(all_frames, arc)
            if abs(a - t) <= 0.28 * step and f["idx"] not in used_indices
        ]
        if not window:
            nearest = min((f for f in all_frames if f["idx"] not in used_indices), key=lambda f: abs(arc[all_frames.index(f)] - t))
            window = [nearest]
        best = max(window, key=lambda f: f["sharpness"])
        used_indices.add(best["idx"])
        input_selected.append(best)

    # Place n_eval held-out eval frames evenly across interior intervals between input anchors
    n_intervals = max(1, n_input - 1)
    if n_eval >= n_intervals:
        eval_interval_indices = list(range(n_intervals))[:n_eval]
    else:
        eval_interval_indices = [
            int(round(x)) for x in np.linspace(1, max(1, n_intervals - 2), n_eval)
        ]
    min_gap = 8 if n_input <= 20 else 5
    eval_selected = []
    for k in eval_interval_indices:
        t_mid = 0.5 * (input_targets[k] + input_targets[min(k + 1, n_input - 1)])
        window = [
            f
            for f, a in zip(all_frames, arc)
            if abs(a - t_mid) <= 0.25 * step
            and all(abs(f["idx"] - inp["idx"]) >= min_gap for inp in input_selected)
            and f["idx"] not in used_indices
        ]
        if not window:
            window = [
                f
                for f in all_frames
                if f["idx"] not in used_indices
                and all(abs(f["idx"] - inp["idx"]) >= 3 for inp in input_selected)
            ]
            best = min(window, key=lambda f: abs(arc[all_frames.index(f)] - t_mid))
        else:
            best = max(window, key=lambda f: f["sharpness"])
        used_indices.add(best["idx"])
        eval_selected.append(best)

    assert set(f["stem"] for f in input_selected).isdisjoint(set(f["stem"] for f in eval_selected))
    return input_selected, eval_selected


def compute_yup_world_transform(poses_rgb_raw: list[np.ndarray]) -> np.ndarray:
    """Build pure rigid SO(3) rotation R_yup (det=+1) so average camera -Y points to +Y (world up)
    and average camera forward (+Z) points toward -Z (facing into the scene from +Z in Three.js)."""
    # Camera axes are CV (X right, Y down, Z forward), so world-up is average(-R[:, 1])
    up_vecs = np.array([-p[:3, 1] for p in poses_rgb_raw], dtype=np.float64)
    up_world = np.mean(up_vecs, axis=0)
    up_world /= np.linalg.norm(up_world)

    fwd_vecs = np.array([p[:3, 2] for p in poses_rgb_raw], dtype=np.float64)
    fwd_world = np.mean(fwd_vecs, axis=0)
    # Orthogonalize forward against up
    fwd_world = fwd_world - np.dot(fwd_world, up_world) * up_world
    fwd_world /= np.linalg.norm(fwd_world)

    # We want in new Y-up world:
    #   new +Y = up_world
    #   new -Z = fwd_world  =>  new +Z = -fwd_world
    #   new +X = cross(new +Y, new +Z)  (wait: right-handed: X x Y = Z => X = Y x Z)
    z_new = -fwd_world
    y_new = up_world
    x_new = np.cross(y_new, z_new)
    x_new /= np.linalg.norm(x_new)
    z_new = np.cross(x_new, y_new)
    z_new /= np.linalg.norm(z_new)

    # Rows of R_yup are [x_new, y_new, z_new] so R_yup @ v projects v onto (x_new, y_new, z_new)
    R_yup = np.stack([x_new, y_new, z_new], axis=0)
    det = np.linalg.det(R_yup)
    assert abs(det - 1.0) < 1e-6, f"Expected det=+1, got {det}"

    T = np.eye(4, dtype=np.float64)
    T[:3, :3] = R_yup
    return T


def voxel_downsample_and_clean(
    points: np.ndarray,
    colors: np.ndarray,
    target_min: int = 95000,
    target_max: int = 119000,
) -> tuple[np.ndarray, np.ndarray, float]:
    """Voxel-downsample with averaged position/color, then remove statistical outliers."""
    best_pts, best_cols, best_voxel = points, colors, 0.009
    for voxel_size in [0.005, 0.006, 0.007, 0.0075, 0.008, 0.0085, 0.009, 0.0095, 0.010, 0.011, 0.012, 0.013, 0.014, 0.015, 0.016, 0.017, 0.018, 0.019, 0.020, 0.022, 0.025, 0.028, 0.030]:
        coords = np.floor(points / voxel_size).astype(np.int64)
        # Pack into unique keys via structured view
        mins = coords.min(axis=0)
        shifted = coords - mins
        spans = shifted.max(axis=0) + 1
        keys = (shifted[:, 0] * spans[1] + shifted[:, 1]) * spans[2] + shifted[:, 2]
        order = np.argsort(keys)
        keys_s = keys[order]
        pts_s = points[order]
        cols_s = colors[order].astype(np.float32)

        uniq_mask = np.empty(len(keys_s), dtype=bool)
        uniq_mask[0] = True
        uniq_mask[1:] = keys_s[1:] != keys_s[:-1]
        starts = np.where(uniq_mask)[0]
        counts = np.diff(np.append(starts, len(keys_s)))

        # Drop single-point noisy voxels if total stays plenty
        pts_sum = np.add.reduceat(pts_s, starts, axis=0)
        cols_sum = np.add.reduceat(cols_s, starts, axis=0)
        keep_vox = counts >= 2
        if np.sum(keep_vox) < target_min // 2:
            keep_vox = counts >= 1
        pts_v = (pts_sum[keep_vox] / counts[keep_vox, None]).astype(np.float32)
        cols_v = np.clip(np.round(cols_sum[keep_vox] / counts[keep_vox, None]), 0, 255).astype(np.uint8)
        best_pts, best_cols, best_voxel = pts_v, cols_v, voxel_size
        if target_min <= len(pts_v) <= target_max:
            break
        if len(pts_v) < target_min:
            break

    # Statistical outlier removal using cKDTree (k=16 nearest neighbors)
    tree = cKDTree(best_pts)
    dists, _ = tree.query(best_pts, k=17, workers=-1)
    mean_d = np.mean(dists[:, 1:], axis=1)
    med = float(np.median(mean_d))
    mad = float(np.median(np.abs(mean_d - med))) + 1e-6
    inliers = mean_d < (med + 4.0 * 1.4826 * mad)
    clean_pts = best_pts[inliers]
    clean_cols = best_cols[inliers]

    # If still > target_max, deterministically subsample to ~105k
    if len(clean_pts) > target_max:
        rng = np.random.default_rng(123)
        sel = rng.choice(len(clean_pts), size=105000, replace=False)
        clean_pts = clean_pts[sel]
        clean_cols = clean_cols[sel]

    return clean_pts, clean_cols, best_voxel


def render_pointcloud_zbuf(
    points: np.ndarray,
    colors: np.ndarray,
    pose_wc: np.ndarray,
    K: np.ndarray,
    width: int = IMG_W,
    height: int = IMG_H,
    voxel_size_m: float = 0.009,
) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
    """Exact per-pixel Z-buffered perspective-aware circular-disk point splatting renderer."""
    T_cw = np.linalg.inv(pose_wc)
    pts_c = points @ T_cw[:3, :3].T + T_cw[:3, 3]
    z = pts_c[:, 2]
    valid = z > 0.15
    pts_c = pts_c[valid]
    cols = colors[valid]
    z = z[valid].astype(np.float32)

    u = np.round(pts_c[:, 0] * K[0, 0] / z + K[0, 2]).astype(np.int32)
    v = np.round(pts_c[:, 1] * K[1, 1] / z + K[1, 2]).astype(np.int32)
    # Perspective-aware splat radius so voxel-downsampled foreground surfaces close cleanly
    rad = np.clip(np.ceil(0.80 * voxel_size_m * float(K[0, 0]) / np.maximum(z, 0.2)), 2, 7).astype(np.int32)
    in_b = (u >= -7) & (u < width + 7) & (v >= -7) & (v < height + 7)
    u, v, z, cols, rad = u[in_b], v[in_b], z[in_b], cols[in_b], rad[in_b]

    z_buf = np.full((height, width), np.inf, dtype=np.float32)
    rgb_out = np.zeros((height, width, 3), dtype=np.uint8)

    unique_rads = np.unique(rad)
    disk_cache = {
        int(r): [
            (dx, dy)
            for dy in range(-int(r), int(r) + 1)
            for dx in range(-int(r), int(r) + 1)
            if dx * dx + dy * dy <= int(r) * int(r)
        ]
        for r in unique_rads
    }

    # First pass: compute exact minimum depth per pixel across all perspective-sized splats
    for r in unique_rads:
        rm = rad == r
        ur, vr, zr = u[rm], v[rm], z[rm]
        for dx, dy in disk_cache[int(r)]:
            uu = ur + dx
            vv = vr + dy
            m = (uu >= 0) & (uu < width) & (vv >= 0) & (vv < height)
            np.minimum.at(z_buf, (vv[m], uu[m]), zr[m])

    # Second pass: write colors ONLY for splats winning the Z-buffer
    for r in unique_rads:
        rm = rad == r
        ur, vr, zr, cr = u[rm], v[rm], z[rm], cols[rm]
        for dx, dy in disk_cache[int(r)]:
            uu = ur + dx
            vv = vr + dy
            m = (uu >= 0) & (uu < width) & (vv >= 0) & (vv < height)
            u_m, v_m, z_m, c_m = uu[m], vv[m], zr[m], cr[m]
            win = z_m <= (z_buf[v_m, u_m] + 1e-4)
            rgb_out[v_m[win], u_m[win]] = c_m[win]

    mask_out = np.isfinite(z_buf)
    depth_out = np.where(mask_out, z_buf, 0.0).astype(np.float32)
    return rgb_out, depth_out, mask_out


def verify_reprojection(
    gt_points: np.ndarray,
    gt_colors: np.ndarray,
    eval_entries: list[dict],
    out_dir: Path,
    K_rgb: np.ndarray,
    voxel_size_m: float = 0.009,
) -> dict[str, Any]:
    """Verify coordinate sanity by reprojecting gt_pointcloud into eval frames + flip tests."""
    psnrs = []
    depth_maes_mm = []
    depth_medians_mm = []
    coverages = []
    flip_x_psnrs = []
    flip_y_psnrs = []

    for entry in eval_entries:
        gt_rgb = load_rgb(out_dir / entry["rgb_path"]).astype(np.float32) / 255.0
        gt_depth = np.array(Image.open(out_dir / entry["gt_depth_path"]), dtype=np.uint16).astype(np.float32) * 1e-3
        pose_wc = np.array(entry["pose_wc"], dtype=np.float64)

        pred_rgb_u8, pred_depth, mask = render_pointcloud_zbuf(
            gt_points, gt_colors, pose_wc, K_rgb, voxel_size_m=voxel_size_m
        )
        # Also measure unbiased geometric depth error at tight splat radius (no slanted-plane dilation bias)
        _, tight_depth, tight_mask = render_pointcloud_zbuf(
            gt_points, gt_colors, pose_wc, K_rgb, voxel_size_m=min(voxel_size_m, 0.006)
        )
        pred_rgb = pred_rgb_u8.astype(np.float32) / 255.0

        cov = float(np.mean(mask))
        mse = float(np.mean((pred_rgb[mask] - gt_rgb[mask]) ** 2))
        psnr = float(-10.0 * math.log10(max(mse, 1e-10)))

        d_valid = tight_mask & (gt_depth > DEPTH_MIN_M)
        d_abs = np.abs(tight_depth[d_valid] - gt_depth[d_valid]) * 1000.0
        d_mae_mm = float(np.mean(d_abs)) if len(d_abs) > 0 else -1.0
        d_med_mm = float(np.median(d_abs)) if len(d_abs) > 0 else -1.0

        # Negative checks: flip X and flip Y of rendered image to prove not mirrored/flipped
        mse_fx = float(np.mean((pred_rgb[:, ::-1][mask[:, ::-1]] - gt_rgb[mask[:, ::-1]]) ** 2))
        mse_fy = float(np.mean((pred_rgb[::-1, :][mask[::-1, :]] - gt_rgb[mask[::-1, :]]) ** 2))
        psnr_fx = float(-10.0 * math.log10(max(mse_fx, 1e-10)))
        psnr_fy = float(-10.0 * math.log10(max(mse_fy, 1e-10)))

        psnrs.append(psnr)
        depth_maes_mm.append(d_mae_mm)
        depth_medians_mm.append(d_med_mm)
        coverages.append(cov)
        flip_x_psnrs.append(psnr_fx)
        flip_y_psnrs.append(psnr_fy)
        print(
            f"[Verify] {entry['frame_id']} ({entry['source_frame']}): "
            f"PSNR={psnr:.2f} dB (flipX={psnr_fx:.2f}, flipY={psnr_fy:.2f}), "
            f"Depth Med={d_med_mm:.1f} mm (MAE={d_mae_mm:.1f} mm), Cov={cov*100:.1f}%"
        )

    summary = {
        "mean_eval_reproj_psnr_db": round(float(np.mean(psnrs)), 3),
        "mean_eval_flip_x_psnr_db": round(float(np.mean(flip_x_psnrs)), 3),
        "mean_eval_flip_y_psnr_db": round(float(np.mean(flip_y_psnrs)), 3),
        "mean_eval_depth_mae_mm": round(float(np.mean(depth_maes_mm)), 2),
        "mean_eval_depth_median_mm": round(float(np.mean(depth_medians_mm)), 2),
        "mean_eval_coverage": round(float(np.mean(coverages)), 4),
    }
    assert summary["mean_eval_reproj_psnr_db"] > summary["mean_eval_flip_x_psnr_db"] + 4.5, "X-flip sanity failed!"
    assert summary["mean_eval_reproj_psnr_db"] > summary["mean_eval_flip_y_psnr_db"] + 4.5, "Y-flip sanity failed!"
    assert summary["mean_eval_depth_median_mm"] < 25.0, f"Median depth error too high: {summary['mean_eval_depth_median_mm']}mm"
    return summary


def write_scenes_index(bench_root: Path) -> None:
    """Write rgb_3d_bench/data/scenes.json indexing all prepared scenes."""
    data_root = bench_root / "data"
    catalog_meta = {
        "scene_01": {
            "title": "样本 1 · 桌面人像雕塑 (7-Scenes heads)",
            "subtitle": "桌面双人像模型与双屏显示器 · 近景环拍视差",
        },
        "scene_02": {
            "title": "样本 2 · 桌面前景遮挡 (7-Scenes chess)",
            "subtitle": "国际象棋桌面与多物体前景遮挡 · 丰富层次视差",
        },
        "scene_03": {
            "title": "样本 3 · 完整室内环绕漫游 (7-Scenes office)",
            "subtitle": "多米大范围办公室环拍漫游 · 52帧3DGS大空间测试",
        },
        "scene_04": {
            "title": "样本 4 · 开阔室外大场景 (Mip-NeRF 360 garden)",
            "subtitle": "庭院木桌、草坪、建筑与远景树木天空 · 360°室外大范围环拍",
        },
    }
    scenes = []
    for scene_dir in sorted(data_root.glob("scene_*")):
        meta_path = scene_dir / "meta.json"
        if not meta_path.exists():
            continue
        meta = json.loads(meta_path.read_text(encoding="utf-8"))
        sid = meta["scene_id"]
        cm = catalog_meta.get(sid, {})
        entry = {
            "scene_id": sid,
            "title": cm.get("title", f"{sid} ({meta.get('source_dataset', '')})"),
            "subtitle": cm.get("subtitle", meta.get("source_dataset", "")),
            "data_dir": f"data/{sid}",
            "source_dataset": meta.get("source_dataset", ""),
            "num_input": int(meta.get("num_input_frames", 16)),
            "num_eval": int(meta.get("num_eval_frames", 5)),
            "gt_num_points": int(meta.get("gt_num_points", 0)),
            "has_dense_gt_depth": bool(meta.get("has_dense_gt_depth", True)),
        }
        if "camera_travel_m" in meta:
            entry["camera_travel_m"] = meta["camera_travel_m"]
        if "scene_extent_m" in meta:
            entry["scene_extent_m"] = meta["scene_extent_m"]
        scenes.append(entry)
    out_path = data_root / "scenes.json"
    out_path.write_text(json.dumps({"scenes": scenes}, indent=2, ensure_ascii=False), encoding="utf-8")
    print(f"[Index] Wrote {out_path} with {len(scenes)} scene(s): {[s['scene_id'] for s in scenes]}")


def main() -> None:
    parser = argparse.ArgumentParser(description="Prepare a SceneCue 3D benchmark scene from Microsoft 7-Scenes.")
    parser.add_argument("--scene-id", default="scene_01", help="Target scene id under data/ (e.g. scene_01, scene_02, scene_03)")
    parser.add_argument(
        "--raw-seq-dir",
        type=Path,
        default=None,
        help="Path to single extracted 7-Scenes seq directory",
    )
    parser.add_argument(
        "--raw-seq-dirs",
        type=Path,
        nargs="+",
        default=None,
        help="One or more extracted 7-Scenes seq directories in the same world frame (e.g. office/seq-01 office/seq-02)",
    )
    parser.add_argument(
        "--source-dataset",
        default="Microsoft 7-Scenes (heads / seq-01)",
        help="Human-readable source dataset label for meta.json",
    )
    parser.add_argument("--n-input", type=int, default=16)
    parser.add_argument("--n-eval", type=int, default=5)
    parser.add_argument("--index-only", action="store_true", help="Only regenerate data/scenes.json without re-running data prep")
    args = parser.parse_args()

    if args.index_only:
        write_scenes_index(BENCH_ROOT)
        return

    if args.raw_seq_dirs:
        raw_seq_dirs = list(args.raw_seq_dirs)
    elif args.raw_seq_dir:
        raw_seq_dirs = [args.raw_seq_dir]
    else:
        raw_seq_dirs = [RAW_SEQ_DIR]

    out_dir = BENCH_ROOT / "data" / args.scene_id

    t0 = time.perf_counter()
    for d in raw_seq_dirs:
        if not d.exists():
            raise FileNotFoundError(f"Raw 7-Scenes directory not found: {d}")

    (out_dir / "input").mkdir(parents=True, exist_ok=True)
    (out_dir / "eval").mkdir(parents=True, exist_ok=True)

    # 1. Select sharp & well-spaced input frames and strictly disjoint eval frames across sequence(s)
    input_sel: list[dict] = []
    eval_sel: list[dict] = []
    n_seqs = len(raw_seq_dirs)
    for si, seq_dir in enumerate(raw_seq_dirs):
        ni = args.n_input // n_seqs + (1 if si < (args.n_input % n_seqs) else 0)
        ne = args.n_eval // n_seqs + (1 if si < (args.n_eval % n_seqs) else 0)
        prefix = seq_dir.name if n_seqs > 1 else ""
        inp_s, ev_s = select_frames(seq_dir, n_input=ni, n_eval=ne, seq_prefix=prefix)
        input_sel.extend(inp_s)
        eval_sel.extend(ev_s)

    # 2. Calibrate Kinect v1 RGB camera intrinsics & depth-to-RGB extrinsic using up to 16 sharp input frames
    calib_stride = max(1, len(input_sel) // 16)
    calib_samples = input_sel[::calib_stride][:16]
    K_rgb, T_d2rgb, calib_info = calibrate_rgb_camera(calib_samples)
    T_rgb2d = np.linalg.inv(T_d2rgb)

    # Compute raw RGB camera-to-world poses: pose_wc_rgb = pose_wc_d @ T_rgb2d
    input_poses_raw = [f["pose_d"] @ T_rgb2d for f in input_sel]
    eval_poses_raw = [f["pose_d"] @ T_rgb2d for f in eval_sel]

    # 3. Compute Y-up world rotation (pure SO(3), det=+1)
    T_yup = compute_yup_world_transform(input_poses_raw)

    # First pass: register depth for all selected frames and fuse input point cloud in Y-up frame
    print(f"[Fuse] Registering depth maps and fusing {len(input_sel)} input GT RGB-D frames...")
    input_rgbs = []
    input_depths_mm = []
    pts_list = []
    cols_list = []

    fx, fy, cx, cy = K_rgb[0, 0], K_rgb[1, 1], K_rgb[0, 2], K_rgb[1, 2]
    u_grid, v_grid = np.meshgrid(np.arange(IMG_W, dtype=np.float32), np.arange(IMG_H, dtype=np.float32))

    # Subsample per-frame pixels slightly when fusing >=40 frames to keep peak RAM crisp & fast
    pixel_stride = 2 if len(input_sel) >= 36 else 1

    for f, pose_raw in zip(input_sel, input_poses_raw):
        seq_dir = Path(f["seq_dir"])
        raw_stem = f["raw_stem"]
        rgb = load_rgb(seq_dir / f"{raw_stem}.color.png")
        depth_raw_m = load_raw_depth_m(seq_dir / f"{raw_stem}.depth.png")
        depth_reg_mm = register_depth_to_rgb(depth_raw_m, K_DEPTH, K_rgb, T_d2rgb)
        input_rgbs.append(rgb)
        input_depths_mm.append(depth_reg_mm)

        depth_reg_m = depth_reg_mm.astype(np.float32) * 1e-3
        clean = depth_discontinuity_mask(depth_reg_m, max_grad_m=0.05)
        if pixel_stride > 1:
            sub = np.zeros_like(clean)
            sub[::pixel_stride, ::pixel_stride] = True
            clean = clean & sub
        ys, xs = np.where(clean)
        z = depth_reg_m[ys, xs]
        x = (u_grid[ys, xs] - cx) * z / fx
        y = (v_grid[ys, xs] - cy) * z / fy
        pts_c = np.stack([x, y, z], axis=1).astype(np.float64)

        pose_yup = T_yup @ pose_raw
        pts_w = (pts_c @ pose_yup[:3, :3].T + pose_yup[:3, 3]).astype(np.float32)
        pts_list.append(pts_w)
        cols_list.append(rgb[ys, xs])

    all_pts = np.concatenate(pts_list, axis=0)
    all_cols = np.concatenate(cols_list, axis=0)

    # Center scene nicely around origin: X, Z centered at median; Y shifted so 10th percentile is 0.0
    scene_shift = np.array(
        [
            float(np.median(all_pts[:, 0])),
            float(np.percentile(all_pts[:, 1], 10)),
            float(np.median(all_pts[:, 2])),
        ],
        dtype=np.float64,
    )
    T_world = T_yup.copy()
    T_world[:3, 3] -= scene_shift

    all_pts = (all_pts.astype(np.float64) - scene_shift[None, :]).astype(np.float32)
    gt_points, gt_colors, used_voxel = voxel_downsample_and_clean(all_pts, all_cols)
    print(
        f"[Fuse] Fused {len(all_pts):,} raw points -> {len(gt_points):,} cleaned GT points "
        f"(voxel={used_voxel*1000:.1f}mm)."
    )

    # 4. Save input_frames.json, eval_frames.json, RGB PNGs, and uint16 mm Depth PNGs
    input_entries = []
    cam_positions = []
    for i, (f, pose_raw, rgb, depth_mm) in enumerate(zip(input_sel, input_poses_raw, input_rgbs, input_depths_mm)):
        fid = f"input_{i:02d}"
        rgb_rel = f"input/{fid}_rgb.png"
        depth_rel = f"input/{fid}_depth_mm.png"
        Image.fromarray(rgb).save(out_dir / rgb_rel)
        Image.fromarray(depth_mm).save(out_dir / depth_rel)
        pose_wc = T_world @ pose_raw
        cam_positions.append(pose_wc[:3, 3])
        input_entries.append(
            {
                "frame_id": fid,
                "source_frame": f["stem"],
                "rgb_path": rgb_rel,
                "gt_depth_path": depth_rel,
                "pose_wc": [[float(v) for v in row] for row in pose_wc],
                "sharpness": round(float(f["sharpness"]), 2),
            }
        )

    eval_entries = []
    for i, (f, pose_raw) in enumerate(zip(eval_sel, eval_poses_raw)):
        fid = f"eval_{i:02d}"
        rgb_rel = f"eval/{fid}_rgb.png"
        depth_rel = f"eval/{fid}_depth_mm.png"
        seq_dir = Path(f["seq_dir"])
        raw_stem = f["raw_stem"]
        rgb = load_rgb(seq_dir / f"{raw_stem}.color.png")
        depth_raw_m = load_raw_depth_m(seq_dir / f"{raw_stem}.depth.png")
        depth_mm = register_depth_to_rgb(depth_raw_m, K_DEPTH, K_rgb, T_d2rgb)
        Image.fromarray(rgb).save(out_dir / rgb_rel)
        Image.fromarray(depth_mm).save(out_dir / depth_rel)
        pose_wc = T_world @ pose_raw
        eval_entries.append(
            {
                "frame_id": fid,
                "source_frame": f["stem"],
                "rgb_path": rgb_rel,
                "gt_depth_path": depth_rel,
                "pose_wc": [[float(v) for v in row] for row in pose_wc],
                "sharpness": round(float(f["sharpness"]), 2),
            }
        )

    # Save gt_pointcloud.npz
    np.savez_compressed(out_dir / "gt_pointcloud.npz", points=gt_points, colors=gt_colors)

    # 5. Coordinate sanity verification
    verify_summary = verify_reprojection(gt_points, gt_colors, eval_entries, out_dir, K_rgb, voxel_size_m=used_voxel)
    print(f"[Verify] Summary: {json.dumps(verify_summary)}")

    cam_pos_arr = np.array(cam_positions, dtype=np.float64)
    cam_travel_m = float(np.sum(np.linalg.norm(np.diff(cam_pos_arr, axis=0), axis=1)))
    b_min = gt_points.min(axis=0)
    b_max = gt_points.max(axis=0)
    scene_extent = (b_max - b_min).tolist()

    # 6. Write JSON files
    meta = {
        "scene_id": args.scene_id,
        "source_dataset": args.source_dataset,
        "coordinate_system": "WORLD_RIGHT_HANDED_METERS_Y_UP",
        "camera_axes": "CV_X_RIGHT_Y_DOWN_Z_FORWARD",
        "has_dense_gt_depth": True,
        "intrinsics": {
            "fx": round(float(K_rgb[0, 0]), 4),
            "fy": round(float(K_rgb[1, 1]), 4),
            "cx": round(float(K_rgb[0, 2]), 4),
            "cy": round(float(K_rgb[1, 2]), 4),
            "width": IMG_W,
            "height": IMG_H,
        },
        "num_input_frames": len(input_entries),
        "num_eval_frames": len(eval_entries),
        "camera_travel_m": round(cam_travel_m, 2),
        "scene_extent_m": [round(float(x), 2) for x in scene_extent],
        "gt_pointcloud_path": "gt_pointcloud.npz",
        "gt_num_points": int(len(gt_points)),
        "gt_voxel_size_m": float(used_voxel),
        "scene_bounds": {
            "min": [round(float(x), 4) for x in b_min],
            "max": [round(float(x), 4) for x in b_max],
            "center": [round(float(x), 4) for x in gt_points.mean(axis=0)],
        },
        "calibration": calib_info,
        "sanity_verification": verify_summary,
    }

    (out_dir / "meta.json").write_text(json.dumps(meta, indent=2), encoding="utf-8")
    (out_dir / "input_frames.json").write_text(json.dumps(input_entries, indent=2), encoding="utf-8")
    (out_dir / "eval_frames.json").write_text(json.dumps(eval_entries, indent=2), encoding="utf-8")

    write_scenes_index(BENCH_ROOT)

    elapsed = time.perf_counter() - t0
    print(f"[Done] Prepared {args.scene_id} at {out_dir} in {elapsed:.1f}s (travel={cam_travel_m:.2f}m, extent={meta['scene_extent_m']}).")


if __name__ == "__main__":
    main()
