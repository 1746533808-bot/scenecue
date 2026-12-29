"""Shared utilities for SceneCue RGB-to-3D benchmark.

Strictly separates RGB-only input loading (zero GT depth leakage) from
Ground-Truth loading (used ONLY by GT/ARCore baselines and offline evaluation).
"""

from __future__ import annotations

import json
import math
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Any

import cv2
import numpy as np
from scipy.spatial import cKDTree
from skimage.metrics import structural_similarity as skimage_ssim


@dataclass(frozen=True)
class CameraIntrinsics:
    fx: float
    fy: float
    cx: float
    cy: float
    width: int
    height: int

    def scaled(self, new_width: int, new_height: int) -> "CameraIntrinsics":
        sx = float(new_width) / float(self.width)
        sy = float(new_height) / float(self.height)
        return CameraIntrinsics(
            fx=self.fx * sx,
            fy=self.fy * sy,
            cx=self.cx * sx,
            cy=self.cy * sy,
            width=int(new_width),
            height=int(new_height),
        )

    def as_matrix(self) -> np.ndarray:
        return np.array(
            [
                [self.fx, 0.0, self.cx],
                [0.0, self.fy, self.cy],
                [0.0, 0.0, 1.0],
            ],
            dtype=np.float64,
        )

    def to_dict(self) -> dict[str, Any]:
        return {
            "fx": float(self.fx),
            "fy": float(self.fy),
            "cx": float(self.cx),
            "cy": float(self.cy),
            "width": int(self.width),
            "height": int(self.height),
        }

    @classmethod
    def from_dict(cls, d: dict[str, Any]) -> "CameraIntrinsics":
        return cls(
            fx=float(d["fx"]),
            fy=float(d["fy"]),
            cx=float(d["cx"]),
            cy=float(d["cy"]),
            width=int(d["width"]),
            height=int(d["height"]),
        )


@dataclass(frozen=True)
class RGBOnlyFrame:
    """Input frame representation with NO ground-truth depth path."""

    frame_id: str
    rgb_rel_path: str
    rgb_abs_path: Path
    pose_wc: np.ndarray  # (4, 4) float64 camera-to-world


@dataclass(frozen=True)
class RGBDFrame:
    """Input or eval frame WITH optional ground-truth depth path (GT baselines & eval ONLY)."""

    frame_id: str
    rgb_rel_path: str
    rgb_abs_path: Path
    gt_depth_rel_path: str | None
    gt_depth_abs_path: Path | None
    pose_wc: np.ndarray  # (4, 4) float64 camera-to-world


def load_scene_meta(scene_dir: Path) -> tuple[dict[str, Any], CameraIntrinsics]:
    meta_path = scene_dir / "meta.json"
    meta = json.loads(meta_path.read_text(encoding="utf-8"))
    intr = CameraIntrinsics.from_dict(meta["intrinsics"])
    return meta, intr


def _extract_frame_list(raw: Any) -> list[dict[str, Any]]:
    if isinstance(raw, list):
        return raw
    if isinstance(raw, dict) and "frames" in raw:
        return raw["frames"]
    raise ValueError("Unexpected frame JSON format")


def load_rgb_only_inputs(scene_dir: Path) -> list[RGBOnlyFrame]:
    """Load input_frames.json stripping gt_depth_path completely (zero GT leakage)."""
    raw = json.loads((scene_dir / "input_frames.json").read_text(encoding="utf-8"))
    entries = _extract_frame_list(raw)
    frames: list[RGBOnlyFrame] = []
    for item in entries:
        rgb_rel = item["rgb_path"]
        pose_wc = np.asarray(item["pose_wc"], dtype=np.float64).reshape(4, 4)
        frames.append(
            RGBOnlyFrame(
                frame_id=str(item["frame_id"]),
                rgb_rel_path=rgb_rel,
                rgb_abs_path=(scene_dir / rgb_rel).resolve(),
                pose_wc=pose_wc,
            )
        )
    return frames


def load_rgbd_frames(scene_dir: Path, split: str = "input") -> list[RGBDFrame]:
    """Load input_frames.json or eval_frames.json WITH GT depth (for GT baselines / eval)."""
    fname = "input_frames.json" if split == "input" else "eval_frames.json"
    raw = json.loads((scene_dir / fname).read_text(encoding="utf-8"))
    entries = _extract_frame_list(raw)
    frames: list[RGBDFrame] = []
    for item in entries:
        rgb_rel = item["rgb_path"]
        depth_rel = item.get("gt_depth_path")
        depth_abs = (scene_dir / depth_rel).resolve() if depth_rel else None
        if depth_abs is not None and not depth_abs.exists():
            depth_abs = None
        pose_wc = np.asarray(item["pose_wc"], dtype=np.float64).reshape(4, 4)
        frames.append(
            RGBDFrame(
                frame_id=str(item["frame_id"]),
                rgb_rel_path=rgb_rel,
                rgb_abs_path=(scene_dir / rgb_rel).resolve(),
                gt_depth_rel_path=depth_rel,
                gt_depth_abs_path=depth_abs,
                pose_wc=pose_wc,
            )
        )
    return frames


def read_rgb_image(path: Path) -> np.ndarray:
    """Read RGB uint8 image (H, W, 3)."""
    bgr = cv2.imread(str(path), cv2.IMREAD_COLOR)
    if bgr is None:
        raise FileNotFoundError(f"Failed to read RGB image: {path}")
    return cv2.cvtColor(bgr, cv2.COLOR_BGR2RGB)


def read_depth_meters(path: Path, max_depth_m: float = 10.0) -> np.ndarray:
    """Read uint16 millimeter PNG depth map into float32 meters (0 = invalid)."""
    raw = cv2.imread(str(path), cv2.IMREAD_UNCHANGED)
    if raw is None:
        raise FileNotFoundError(f"Failed to read depth image: {path}")
    depth_m = raw.astype(np.float32) / 1000.0
    invalid = (raw == 0) | (raw >= 65535) | (~np.isfinite(depth_m)) | (depth_m > max_depth_m) | (depth_m < 0.1)
    depth_m[invalid] = 0.0
    return depth_m


def filter_depth_discontinuities(
    depth_m: np.ndarray,
    rel_grad_thresh: float = 0.06,
    min_depth_m: float = 0.2,
    max_depth_m: float = 8.0,
) -> np.ndarray:
    """Return boolean valid mask rejecting invalid depths and flying-pixel edges."""
    valid = np.isfinite(depth_m) & (depth_m >= min_depth_m) & (depth_m <= max_depth_m)
    if not np.any(valid):
        return valid

    # Compute neighbor differences in 4 directions
    gx = np.zeros_like(depth_m)
    gy = np.zeros_like(depth_m)
    gx[:, 1:-1] = np.maximum(
        np.abs(depth_m[:, 1:-1] - depth_m[:, :-2]),
        np.abs(depth_m[:, 1:-1] - depth_m[:, 2:]),
    )
    gy[1:-1, :] = np.maximum(
        np.abs(depth_m[1:-1, :] - depth_m[:-2, :]),
        np.abs(depth_m[1:-1, :] - depth_m[2:, :]),
    )
    grad = np.maximum(gx, gy)
    rel_grad = grad / np.maximum(depth_m, 1e-3)
    valid &= rel_grad < rel_grad_thresh

    # Also ensure 4-neighbors are valid to avoid boundary bleeding
    valid_u8 = valid.astype(np.uint8)
    eroded = cv2.erode(valid_u8, np.ones((3, 3), np.uint8), iterations=1)
    return eroded > 0


def unproject_depth_map(
    depth_m: np.ndarray,
    rgb: np.ndarray,
    intr: CameraIntrinsics,
    pose_wc: np.ndarray,
    valid_mask: np.ndarray | None = None,
    confidence_map: np.ndarray | None = None,
    stride: int = 1,
) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
    """Unproject valid pixels of a depth map into world coordinates."""
    h, w = depth_m.shape
    if intr.width != w or intr.height != h:
        intr = intr.scaled(w, h)
    if rgb.shape[0] != h or rgb.shape[1] != w:
        rgb = cv2.resize(rgb, (w, h), interpolation=cv2.INTER_AREA)

    ys = np.arange(0, h, stride, dtype=np.float32)
    xs = np.arange(0, w, stride, dtype=np.float32)
    uu, vv = np.meshgrid(xs, ys)

    z = depth_m[::stride, ::stride]
    col = rgb[::stride, ::stride]
    if valid_mask is None:
        mask = np.isfinite(z) & (z > 0.15) & (z < 10.0)
    else:
        mask = valid_mask[::stride, ::stride] & np.isfinite(z) & (z > 0.15)

    if confidence_map is None:
        conf = np.ones_like(z, dtype=np.float32)
    else:
        conf = confidence_map[::stride, ::stride].astype(np.float32)

    if not np.any(mask):
        return (
            np.zeros((0, 3), dtype=np.float32),
            np.zeros((0, 3), dtype=np.uint8),
            np.zeros((0,), dtype=np.float32),
        )

    u_m = uu[mask]
    v_m = vv[mask]
    z_m = z[mask]
    c_m = col[mask]
    w_m = np.clip(conf[mask], 0.0, 1.0)

    x_c = (u_m - intr.cx) * z_m / intr.fx
    y_c = (v_m - intr.cy) * z_m / intr.fy
    pts_c = np.stack([x_c, y_c, z_m], axis=1).astype(np.float64)

    R = pose_wc[:3, :3]
    t = pose_wc[:3, 3]
    pts_w = (pts_c @ R.T + t).astype(np.float32)
    return pts_w, c_m.astype(np.uint8), w_m.astype(np.float32)


def voxel_downsample_pointcloud(
    points: np.ndarray,
    colors: np.ndarray,
    confidence: np.ndarray,
    voxel_size: float = 0.008,
    max_points: int = 120_000,
    min_voxel_points: int = 1,
) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
    """Fast vectorized voxel averaging + capping to <= max_points."""
    if len(points) == 0:
        return points.astype(np.float32), colors.astype(np.uint8), confidence.astype(np.float32)

    pts = points.astype(np.float64, copy=False)
    cols = colors.astype(np.float64, copy=False)
    confs = np.clip(confidence.astype(np.float64, copy=False), 1e-4, 1.0)

    def _voxelize(vsize: float, min_cnt: int) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
        coords = np.floor(pts / vsize).astype(np.int64)
        # Shift to positive for fast 64-bit Morton/linear key
        cmin = coords.min(axis=0)
        shifted = coords - cmin
        dims = shifted.max(axis=0) + 1
        # Use structured void view if dimensions could overflow 64-bit
        if int(dims[0]) * int(dims[1]) * int(dims[2]) < (1 << 60):
            keys = shifted[:, 0] * (dims[1] * dims[2]) + shifted[:, 1] * dims[2] + shifted[:, 2]
            order = np.argsort(keys)
            sorted_keys = keys[order]
            _, idx_start, counts = np.unique(sorted_keys, return_index=True, return_counts=True)
        else:
            order = np.lexsort((shifted[:, 2], shifted[:, 1], shifted[:, 0]))
            s_coords = shifted[order]
            diff = np.any(s_coords[1:] != s_coords[:-1], axis=1)
            idx_start = np.concatenate([[0], np.nonzero(diff)[0] + 1])
            counts = np.diff(np.concatenate([idx_start, [len(s_coords)]]))

        w_ord = confs[order]
        p_ord = pts[order] * w_ord[:, None]
        c_ord = cols[order] * w_ord[:, None]

        w_sum = np.add.reduceat(w_ord, idx_start)
        p_sum = np.add.reduceat(p_ord, idx_start, axis=0)
        c_sum = np.add.reduceat(c_ord, idx_start, axis=0)
        # Mean confidence boosted slightly by multi-observation count
        c_mean = w_sum / counts
        obs_boost = np.clip(np.log2(counts + 1.0) / 3.0, 0.0, 0.25)
        conf_out = np.clip(c_mean * 0.85 + obs_boost, 0.0, 1.0)

        keep = counts >= min_cnt
        if np.any(keep):
            p_out = (p_sum[keep] / w_sum[keep, None]).astype(np.float32)
            col_out = np.clip(np.round(c_sum[keep] / w_sum[keep, None]), 0, 255).astype(np.uint8)
            conf_out = conf_out[keep].astype(np.float32)
        else:
            p_out = (p_sum / w_sum[:, None]).astype(np.float32)
            col_out = np.clip(np.round(c_sum / w_sum[:, None]), 0, 255).astype(np.uint8)
            conf_out = conf_out.astype(np.float32)
        return p_out, col_out, conf_out

    p_out, col_out, conf_out = _voxelize(voxel_size, min_voxel_points)

    # Adaptively increase voxel size if still above max_points
    v = voxel_size
    for _ in range(6):
        if len(p_out) <= max_points:
            break
        scale = (len(p_out) / float(max_points)) ** (1.0 / 2.2)
        v *= max(1.15, float(scale))
        p_out, col_out, conf_out = _voxelize(v, 1)

    if len(p_out) > max_points:
        rng = np.random.default_rng(42)
        sel = rng.choice(len(p_out), size=max_points, replace=False)
        sel.sort()
        p_out, col_out, conf_out = p_out[sel], col_out[sel], conf_out[sel]

    return p_out, col_out, conf_out


def statistical_outlier_removal(
    points: np.ndarray,
    colors: np.ndarray,
    confidence: np.ndarray,
    k: int = 16,
    std_ratio: float = 2.2,
    max_mean_dist: float = 0.12,
) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
    """Remove isolated floating outlier points via cKDTree k-NN distance."""
    n = len(points)
    if n <= k + 2:
        return points, colors, confidence
    tree = cKDTree(points)
    dists, _ = tree.query(points, k=k + 1, workers=-1)
    mean_d = dists[:, 1:].mean(axis=1)
    mu = float(np.mean(mean_d))
    sigma = float(np.std(mean_d))
    thresh = min(mu + std_ratio * sigma, max_mean_dist)
    keep = mean_d <= thresh
    if int(keep.sum()) < max(100, int(0.2 * n)):
        return points, colors, confidence
    return points[keep], colors[keep], confidence[keep]


def triangulate_sparse_rgb_points(
    frames: list[RGBOnlyFrame],
    intr: CameraIntrinsics,
    max_features: int = 4000,
    min_parallax_deg: float = 2.0,
    max_reproj_err_px: float = 2.0,
    min_depth_m: float = 0.25,
    max_depth_m: float = 8.0,
) -> dict[str, Any]:
    """Pure RGB + Pose SIFT triangulation (ZERO GT depth!).

    Returns:
      - `points_w`: (M, 3) triangulated metric 3D points
      - `per_frame_obs`: dict[frame_id -> dict(u, v, z, pt_idx, parallax_deg)]
      - `depth_percentiles`: (p02, p50, p98) estimated scene depth bounds
    """
    K = intr.as_matrix()
    sift = cv2.SIFT_create(nfeatures=max_features)

    kps_list: list[np.ndarray] = []
    descs_list: list[np.ndarray] = []
    centers: list[np.ndarray] = []
    forwards: list[np.ndarray] = []
    proj_mats: list[np.ndarray] = []
    poses_cw: list[np.ndarray] = []

    for fr in frames:
        rgb = read_rgb_image(fr.rgb_abs_path)
        if rgb.shape[1] != intr.width or rgb.shape[0] != intr.height:
            rgb = cv2.resize(rgb, (intr.width, intr.height), interpolation=cv2.INTER_AREA)
        gray = cv2.cvtColor(rgb, cv2.COLOR_RGB2GRAY)
        kps, desc = sift.detectAndCompute(gray, None)
        if kps and desc is not None and len(kps) > 0:
            pts2d = np.array([kp.pt for kp in kps], dtype=np.float64)
        else:
            pts2d = np.zeros((0, 2), dtype=np.float64)
            desc = np.zeros((0, 128), dtype=np.float32)
        kps_list.append(pts2d)
        descs_list.append(desc)

        pose_cw = np.linalg.inv(fr.pose_wc)
        poses_cw.append(pose_cw)
        proj_mats.append(K @ pose_cw[:3, :])
        centers.append(fr.pose_wc[:3, 3])
        forwards.append(fr.pose_wc[:3, 2])

    n_frames = len(frames)
    bf = cv2.BFMatcher(cv2.NORM_L2)

    all_pts_w: list[np.ndarray] = []
    per_frame_u: list[list[np.ndarray]] = [[] for _ in range(n_frames)]
    per_frame_v: list[list[np.ndarray]] = [[] for _ in range(n_frames)]
    per_frame_z: list[list[np.ndarray]] = [[] for _ in range(n_frames)]
    per_frame_par: list[list[np.ndarray]] = [[] for _ in range(n_frames)]

    # Auto-scale baseline bounds to handle both small tabletops and 30m outdoor orbits
    centers_arr = np.stack(centers, axis=0)
    cam_span = float(np.linalg.norm(centers_arr.max(axis=0) - centers_arr.min(axis=0)))
    min_bl = max(0.05, min(0.25, cam_span * 0.02))
    max_bl = max(2.5, cam_span * 0.45)
    target_bl = max(0.35, min(2.0, cam_span * 0.14))
    max_neighbors = 4 if n_frames >= 32 else 5

    # Build candidate pairs with good baseline & shared view direction
    pairs: list[tuple[int, int]] = []
    for i in range(n_frames):
        candidates: list[tuple[float, int]] = []
        for j in range(i + 1, n_frames):
            baseline = float(np.linalg.norm(centers[i] - centers[j]))
            cos_ang = float(np.dot(forwards[i], forwards[j]))
            if baseline < min_bl or baseline > max_bl or cos_ang < 0.55:
                continue
            score = cos_ang - 0.35 * abs(baseline - target_bl) / max(target_bl, 0.35)
            candidates.append((score, j))
        candidates.sort(reverse=True)
        for _, j in candidates[:max_neighbors]:
            pairs.append((i, j))

    min_cos_par = math.cos(math.radians(min_parallax_deg))

    for i, j in pairs:
        if len(descs_list[i]) < 15 or len(descs_list[j]) < 15:
            continue
        raw_matches = bf.knnMatch(descs_list[i], descs_list[j], k=2)
        good_i = []
        good_j = []
        for pair_m in raw_matches:
            if len(pair_m) < 2:
                continue
            m, n = pair_m
            if m.distance < 0.75 * n.distance:
                good_i.append(m.queryIdx)
                good_j.append(m.trainIdx)
        if len(good_i) < 12:
            continue

        pts_i = kps_list[i][good_i]  # (M, 2)
        pts_j = kps_list[j][good_j]  # (M, 2)

        # Triangulate in world coords using known camera matrices
        pts_4d = cv2.triangulatePoints(proj_mats[i], proj_mats[j], pts_i.T, pts_j.T)
        w_hom = pts_4d[3]
        valid = np.abs(w_hom) > 1e-8
        pts_w = np.zeros((len(good_i), 3), dtype=np.float64)
        pts_w[valid] = (pts_4d[:3, valid] / w_hom[valid]).T

        # Project back to both cameras
        pc_i = (pts_w @ poses_cw[i][:3, :3].T) + poses_cw[i][:3, 3]
        pc_j = (pts_w @ poses_cw[j][:3, :3].T) + poses_cw[j][:3, 3]
        zi = pc_i[:, 2]
        zj = pc_j[:, 2]

        valid &= (zi >= min_depth_m) & (zi <= max_depth_m) & (zj >= min_depth_m) & (zj <= max_depth_m)
        if not np.any(valid):
            continue

        uv_i = np.stack([intr.fx * pc_i[:, 0] / np.maximum(zi, 1e-6) + intr.cx,
                         intr.fy * pc_i[:, 1] / np.maximum(zi, 1e-6) + intr.cy], axis=1)
        uv_j = np.stack([intr.fx * pc_j[:, 0] / np.maximum(zj, 1e-6) + intr.cx,
                         intr.fy * pc_j[:, 1] / np.maximum(zj, 1e-6) + intr.cy], axis=1)

        err_i = np.linalg.norm(uv_i - pts_i, axis=1)
        err_j = np.linalg.norm(uv_j - pts_j, axis=1)
        valid &= (err_i <= max_reproj_err_px) & (err_j <= max_reproj_err_px)

        # Parallax angle check
        ray_i = pts_w - centers[i][None, :]
        ray_j = pts_w - centers[j][None, :]
        ray_i /= np.maximum(np.linalg.norm(ray_i, axis=1, keepdims=True), 1e-8)
        ray_j /= np.maximum(np.linalg.norm(ray_j, axis=1, keepdims=True), 1e-8)
        cos_par = np.clip(np.sum(ray_i * ray_j, axis=1), -1.0, 1.0)
        valid &= cos_par <= min_cos_par

        if not np.any(valid):
            continue

        par_deg = np.degrees(np.arccos(cos_par[valid]))
        all_pts_w.append(pts_w[valid].astype(np.float32))

        per_frame_u[i].append(pts_i[valid, 0].astype(np.float32))
        per_frame_v[i].append(pts_i[valid, 1].astype(np.float32))
        per_frame_z[i].append(zi[valid].astype(np.float32))
        per_frame_par[i].append(par_deg.astype(np.float32))

        per_frame_u[j].append(pts_j[valid, 0].astype(np.float32))
        per_frame_v[j].append(pts_j[valid, 1].astype(np.float32))
        per_frame_z[j].append(zj[valid].astype(np.float32))
        per_frame_par[j].append(par_deg.astype(np.float32))

    per_frame_obs: dict[str, dict[str, np.ndarray]] = {}
    all_depths: list[np.ndarray] = []
    for idx, fr in enumerate(frames):
        if per_frame_z[idx]:
            u_arr = np.concatenate(per_frame_u[idx])
            v_arr = np.concatenate(per_frame_v[idx])
            z_arr = np.concatenate(per_frame_z[idx])
            p_arr = np.concatenate(per_frame_par[idx])
            all_depths.append(z_arr)
        else:
            u_arr = np.zeros((0,), dtype=np.float32)
            v_arr = np.zeros((0,), dtype=np.float32)
            z_arr = np.zeros((0,), dtype=np.float32)
            p_arr = np.zeros((0,), dtype=np.float32)
        per_frame_obs[fr.frame_id] = {
            "u": u_arr,
            "v": v_arr,
            "z": z_arr,
            "parallax_deg": p_arr,
        }

    pts_w_all = np.concatenate(all_pts_w, axis=0) if all_pts_w else np.zeros((0, 3), dtype=np.float32)
    if all_depths:
        d_cat = np.concatenate(all_depths)
        p02, p50, p98 = [float(x) for x in np.percentile(d_cat, [2, 50, 98])]
    else:
        p02, p50, p98 = 0.5, 1.8, 4.0

    return {
        "points_w": pts_w_all,
        "per_frame_obs": per_frame_obs,
        "depth_percentiles": (p02, p50, p98),
        "num_pairs_matched": len(pairs),
    }


def _estimate_surface_spacing(points: np.ndarray) -> float:
    """Estimate median local surface point spacing (meters) in <2ms."""
    n = len(points)
    if n < 32:
        return 0.012
    rng = np.random.default_rng(7)
    sample_n = min(1500, n)
    idx = rng.choice(n, size=sample_n, replace=False)
    tree = cKDTree(points)
    dists, _ = tree.query(points[idx], k=min(6, n), workers=-1)
    med = float(np.median(dists[:, -1]))
    return float(np.clip(med, 0.008, 0.022))


def render_pointcloud_to_view(
    points: np.ndarray,
    colors: np.ndarray,
    pose_wc: np.ndarray,
    intr: CameraIntrinsics,
    width: int | None = None,
    height: int | None = None,
    point_radius: int = 2,
    background_rgb: tuple[int, int, int] = (14, 18, 26),
    adaptive_splat: bool = True,
    surface_spacing_m: float | None = None,
) -> tuple[np.ndarray, np.ndarray, np.ndarray, float]:
    """Fast depth-aware z-buffered point splat renderer.

    Projects each point with an adaptive pixel disk radius proportional to
    (fx * surface_spacing_m / z), eliminating close-range halftone gaps and
    background bleed-through while keeping unobserved regions genuinely unknown.

    Returns (rgb_uint8 [H,W,3], depth_m [H,W] float32, observed_mask [H,W] bool, render_time_ms).
    """
    t0 = time.perf_counter()
    w = int(width) if width is not None else intr.width
    h = int(height) if height is not None else intr.height
    intr_use = intr if (w == intr.width and h == intr.height) else intr.scaled(w, h)

    rgb_out = np.empty((h, w, 3), dtype=np.uint8)
    rgb_out[:, :] = np.array(background_rgb, dtype=np.uint8)
    depth_out = np.full((h, w), np.inf, dtype=np.float32)
    obs_out = np.zeros((h, w), dtype=bool)

    if len(points) == 0:
        depth_out[:] = 0.0
        return rgb_out, depth_out, obs_out, (time.perf_counter() - t0) * 1000.0

    pose_cw = np.linalg.inv(np.asarray(pose_wc, dtype=np.float64))
    R = pose_cw[:3, :3].astype(np.float32)
    t = pose_cw[:3, 3].astype(np.float32)

    pts_c = points.astype(np.float32, copy=False) @ R.T + t
    z = pts_c[:, 2]
    in_front = z > 0.12
    if not np.any(in_front):
        depth_out[:] = 0.0
        return rgb_out, depth_out, obs_out, (time.perf_counter() - t0) * 1000.0

    pts_c = pts_c[in_front]
    z = z[in_front]
    cols = colors[in_front]

    u = np.rint(intr_use.fx * pts_c[:, 0] / z + intr_use.cx).astype(np.int32)
    v = np.rint(intr_use.fy * pts_c[:, 1] / z + intr_use.cy).astype(np.int32)

    if adaptive_splat:
        s_world = surface_spacing_m if surface_spacing_m is not None else _estimate_surface_spacing(points)
        r_cap = max(int(point_radius), min(7, int(round(7.0 * w / 640.0))))
        r_cap = max(1, min(7, r_cap))
        r_px = np.clip(np.ceil(0.78 * intr_use.fx * s_world / z).astype(np.int32), max(1, min(point_radius, r_cap)), r_cap)
        r_max = int(r_px.max())
    else:
        r_max = max(0, min(int(point_radius), 6))
        r_px = np.full(len(z), r_max, dtype=np.int32)

    in_bounds = (u >= -r_max) & (u < w + r_max) & (v >= -r_max) & (v < h + r_max)
    if not np.any(in_bounds):
        depth_out[:] = 0.0
        return rgb_out, depth_out, obs_out, (time.perf_counter() - t0) * 1000.0

    u = u[in_bounds]
    v = v[in_bounds]
    z = z[in_bounds]
    cols = cols[in_bounds]
    r_px = r_px[in_bounds]

    # Sort far-to-near so closer points overwrite farther points
    order = np.argsort(z)[::-1]
    u = u[order]
    v = v[order]
    z = z[order]
    cols = cols[order]
    r_px = r_px[order]

    rgb_flat = rgb_out.reshape(-1, 3)
    depth_flat = depth_out.reshape(-1)
    obs_flat = obs_out.reshape(-1)

    # Pass 0: exact pixel centers (highest geometric & texture fidelity)
    m0 = (u >= 0) & (u < w) & (v >= 0) & (v < h)
    idx0 = v[m0] * w + u[m0]
    rgb_flat[idx0] = cols[m0]
    depth_flat[idx0] = z[m0]
    obs_flat[idx0] = True

    # Concentric circular rings from inner to outer with depth-margin z-buffer:
    # - Foreground outer rings overwrite background exact hits (eliminating background bleed!)
    # - Same-surface outer rings do NOT blur exact center hits (preserving sharp texture!)
    for rad in range(1, r_max + 1):
        has_rad = r_px >= rad
        if not np.any(has_rad):
            continue
        u_r = u[has_rad]
        v_r = v[has_rad]
        z_r = z[has_rad]
        c_r = cols[has_rad]

        offsets: list[tuple[int, int]] = []
        r2_hi = rad * rad + (1 if rad >= 2 else 0)
        r2_lo = (rad - 1) * (rad - 1) + (1 if rad >= 3 else 0)
        for dy in range(-rad, rad + 1):
            for dx in range(-rad, rad + 1):
                d2 = dx * dx + dy * dy
                if r2_lo < d2 <= r2_hi:
                    offsets.append((dx, dy))

        # Use a physical surface-thickness threshold (2.5cm) so foreground cleanly blocks
        # background (>2.5cm behind) while neighboring voxels on the same tilted plane don't fight.
        z_bias = 0.025
        for dx, dy in offsets:
            uu = u_r + dx
            vv = v_r + dy
            m = (uu >= 0) & (uu < w) & (vv >= 0) & (vv < h)
            if not np.any(m):
                continue
            idx = vv[m] * w + uu[m]
            zm = z_r[m]
            better = (~obs_flat[idx]) | (zm < depth_flat[idx] - z_bias)
            if np.any(better):
                idx_b = idx[better]
                rgb_flat[idx_b] = c_r[m][better]
                depth_flat[idx_b] = zm[better]
                obs_flat[idx_b] = True

    depth_out[~obs_out] = 0.0
    elapsed_ms = (time.perf_counter() - t0) * 1000.0
    return rgb_out, depth_out, obs_out, elapsed_ms


def make_support_mask_visual(observed_mask: np.ndarray) -> np.ndarray:
    """Create crisp RGB visual mask (teal/cyan = observed, dark slate = unknown)."""
    h, w = observed_mask.shape
    vis = np.empty((h, w, 3), dtype=np.uint8)
    vis[:, :] = np.array([28, 22, 38], dtype=np.uint8)  # dark slate-violet unknown
    vis[observed_mask] = np.array([45, 212, 191], dtype=np.uint8)  # bright teal observed
    return vis


def make_rgb_error_heatmap(
    pred_rgb: np.ndarray,
    gt_rgb: np.ndarray,
    observed_mask: np.ndarray,
    max_err: float = 0.45,
) -> np.ndarray:
    """Create Turbo RGB error heatmap (0 -> max_err L1) on observed pixels."""
    diff = np.abs(pred_rgb.astype(np.float32) - gt_rgb.astype(np.float32)).mean(axis=2) / 255.0
    norm = np.clip(diff / max_err, 0.0, 1.0)
    u8 = np.round(norm * 255.0).astype(np.uint8)
    bgr_heat = cv2.applyColorMap(u8, cv2.COLORMAP_TURBO)
    rgb_heat = cv2.cvtColor(bgr_heat, cv2.COLOR_BGR2RGB)
    rgb_heat[~observed_mask] = np.array([24, 28, 36], dtype=np.uint8)
    return rgb_heat


def compute_3d_metrics(
    pred_points: np.ndarray,
    gt_points: np.ndarray,
    gt_tree: cKDTree | None = None,
) -> dict[str, Any]:
    """Compute exact bidirectional 3D geometry metrics against GT point cloud."""
    if len(pred_points) == 0 or len(gt_points) == 0:
        return {
            "accuracy_m": float("nan"),
            "completeness_m": float("nan"),
            "chamfer_dist_m": float("nan"),
            "fscore_2cm": 0.0,
            "fscore_5cm": 0.0,
            "fscore_10cm": 0.0,
            "gt_error_m": np.zeros((len(pred_points),), dtype=np.float32),
        }

    if gt_tree is None:
        gt_tree = cKDTree(gt_points)
    pred_tree = cKDTree(pred_points)

    d_p2g, _ = gt_tree.query(pred_points, workers=-1)
    d_g2p, _ = pred_tree.query(gt_points, workers=-1)

    acc = float(np.mean(d_p2g))
    comp = float(np.mean(d_g2p))
    chamfer = 0.5 * (acc + comp)

    def _fscore(thr_m: float) -> float:
        prec = float(np.mean(d_p2g <= thr_m))
        rec = float(np.mean(d_g2p <= thr_m))
        if prec + rec <= 1e-12:
            return 0.0
        return float(2.0 * prec * rec / (prec + rec))

    return {
        "accuracy_m": acc,
        "completeness_m": comp,
        "chamfer_dist_m": chamfer,
        "fscore_2cm": _fscore(0.02),
        "fscore_5cm": _fscore(0.05),
        "fscore_10cm": _fscore(0.10),
        "gt_error_m": d_p2g.astype(np.float32),
    }


def evaluate_and_save_method(
    bench_root: Path,
    scene_dir: Path,
    method_id: str,
    display_name: str,
    display_name_zh: str,
    description: str,
    category: str,
    uses_gt_depth: bool,
    points: np.ndarray,
    colors: np.ndarray,
    confidence: np.ndarray,
    build_time_sec: float,
    peak_vram_mb: float,
    gt_points: np.ndarray,
    gt_tree: cKDTree | None,
    eval_frames: list[RGBDFrame],
    intr: CameraIntrinsics,
    point_radius: int = 2,
    scene_id: str | None = None,
    splats: dict[str, np.ndarray] | None = None,
    has_dense_gt_depth: bool = True,
    post_refine_fn: Any | None = None,
    custom_render_fn: Any | None = None,
    extra_meta: dict[str, Any] | None = None,
) -> dict[str, Any]:
    """Compute all 3D + 2D novel-view metrics, save pointcloud.npz (+ splats.npz if 3DGS), eval_renders/, and metrics.json."""
    sid = scene_id if scene_id is not None else scene_dir.name
    out_dir = bench_root / "outputs" / sid / method_id
    renders_dir = out_dir / "eval_renders"
    renders_dir.mkdir(parents=True, exist_ok=True)

    # 1. Exact 3D metrics vs GT point cloud (if GT points exist)
    has_gt_3d = gt_points is not None and len(gt_points) > 0
    if has_gt_3d:
        m3d = compute_3d_metrics(points, gt_points, gt_tree=gt_tree)
        gt_error_m = m3d["gt_error_m"]
    else:
        m3d = {
            "accuracy_m": None,
            "completeness_m": None,
            "chamfer_dist_m": None,
            "fscore_2cm": None,
            "fscore_5cm": None,
            "fscore_10cm": None,
        }
        gt_error_m = np.zeros((len(points),), dtype=np.float32)

    # 2. Save standardized pointcloud.npz (cap to <= 120k for point-cloud methods; keep full means for 3DGS)
    np.savez_compressed(
        out_dir / "pointcloud.npz",
        points=points.astype(np.float32),
        colors=colors.astype(np.uint8),
        confidence=np.clip(confidence.astype(np.float32), 0.0, 1.0),
        gt_error_m=gt_error_m.astype(np.float32),
    )

    has_splats = splats is not None
    sh_rest_arr = splats.get("sh_rest") if has_splats else None
    if has_splats:
        save_kwargs: dict[str, Any] = dict(
            means=splats["means"].astype(np.float32),
            scales=splats["scales"].astype(np.float32),
            quats=splats["quats"].astype(np.float32),
            colors=splats["colors"].astype(np.uint8),
            opacities=np.clip(splats["opacities"].astype(np.float32), 0.0, 1.0),
            gt_error_m=gt_error_m.astype(np.float32),
        )
        if sh_rest_arr is not None:
            save_kwargs["sh_rest"] = sh_rest_arr.astype(np.float32)
        np.savez_compressed(out_dir / "splats.npz", **save_kwargs)

    # Compute objective 3D visual cleanliness indicators (floater_ratio, single_view_ratio, opacity_low_ratio)
    floater_ratio: float | None = float(np.mean(gt_error_m > 0.15)) if (has_gt_3d and len(gt_error_m) > 0) else None
    opacity_low_ratio: float | None = (
        float(np.mean(splats["opacities"] < 0.15)) if has_splats and len(splats["opacities"]) > 0 else None
    )
    input_frames_vis = load_rgb_only_inputs(scene_dir)
    if len(points) > 0 and input_frames_vis:
        vis_cnt = np.zeros((len(points),), dtype=np.int32)
        pts_f = points.astype(np.float32, copy=False)
        for ifr in input_frames_vis:
            pcw = np.linalg.inv(ifr.pose_wc)
            pc_i = pts_f @ pcw[:3, :3].astype(np.float32).T + pcw[:3, 3].astype(np.float32)
            zi = pc_i[:, 2]
            in_f = zi > 0.20
            if np.any(in_f):
                ui = intr.fx * pc_i[:, 0] / np.maximum(zi, 1e-4) + intr.cx
                vi = intr.fy * pc_i[:, 1] / np.maximum(zi, 1e-4) + intr.cy
                vis_cnt += (in_f & (ui >= 0) & (ui < intr.width) & (vi >= 0) & (vi < intr.height)).astype(np.int32)
        single_view_ratio: float | None = float(np.mean(vis_cnt < 2))
    else:
        single_view_ratio = None

    # 3. Render & evaluate held-out real eval frames
    surf_spacing = None if has_splats else _estimate_surface_spacing(points)
    render_splats_fn = None
    splat_gpu_tensors = None
    if has_splats:
        import torch
        from .gsplat_warp import render_splats_3dgs

        render_splats_fn = render_splats_3dgs
        dev = torch.device("cuda" if torch.cuda.is_available() else "cpu")
        sh_t_gpu = torch.from_numpy(sh_rest_arr.astype(np.float32)).to(dev) if sh_rest_arr is not None else None
        sh_deg = 2 if (sh_t_gpu is not None and sh_t_gpu.shape[1] >= 8) else (1 if sh_t_gpu is not None else 0)
        splat_gpu_tensors = (
            torch.from_numpy(splats["means"].astype(np.float32)).to(dev),
            torch.from_numpy(splats["scales"].astype(np.float32)).to(dev),
            torch.from_numpy(splats["quats"].astype(np.float32)).to(dev),
            torch.from_numpy(splats["colors"].astype(np.float32) / 255.0).to(dev),
            torch.from_numpy(splats["opacities"].astype(np.float32)).to(dev),
            sh_t_gpu,
            sh_deg,
            dev,
        )

    per_eval: list[dict[str, Any]] = []
    psnrs, ssims, maes, covs, unks = [], [], [], [], []
    d_abs_rels, d_rmses, d_d125s, r_times = [], [], [], []
    wall_tv_ratios: list[float] = []
    lpips_vals: list[float] = []

    # Lazy offline LPIPS AlexNet scorer (cached under models/.torch_cache)
    lpips_scorer = None
    lpips_dev = None
    try:
        import os as _os
        import torch as _torch
        _os.environ.setdefault("TORCH_HOME", str(Path(__file__).resolve().parent / ".torch_cache"))
        import lpips as _lpips
        lpips_dev = _torch.device("cuda" if _torch.cuda.is_available() else "cpu")
        lpips_scorer = _lpips.LPIPS(net="alex", verbose=False).to(lpips_dev).eval()
    except Exception:
        lpips_scorer = None

    for ef in eval_frames:
        gt_rgb = read_rgb_image(ef.rgb_abs_path)
        has_ef_depth = has_dense_gt_depth and (ef.gt_depth_abs_path is not None) and ef.gt_depth_abs_path.exists()
        gt_depth = read_depth_meters(ef.gt_depth_abs_path) if has_ef_depth else None
        h, w = gt_rgb.shape[:2]

        if custom_render_fn is not None:
            pred_rgb, pred_depth, obs_mask, render_ms = custom_render_fn(ef.pose_wc, intr, w, h)
        elif has_splats and render_splats_fn is not None and splat_gpu_tensors is not None:
            m_t, s_t, q_t, c_t, o_t, sh_t, sh_deg, dev = splat_gpu_tensors
            pred_rgb, pred_depth, alpha_map, render_ms = render_splats_fn(
                means=m_t,
                scales=s_t,
                quats_wxyz=q_t,
                colors=c_t,
                opacities=o_t,
                pose_wc=ef.pose_wc,
                intr=intr,
                width=w,
                height=h,
                device=dev,
                sh_rest=sh_t,
                sh_degree=sh_deg,
            )
            obs_mask = alpha_map >= 0.30
        else:
            pred_rgb, pred_depth, obs_mask, render_ms = render_pointcloud_to_view(
                points=points,
                colors=colors,
                pose_wc=ef.pose_wc,
                intr=intr,
                width=w,
                height=h,
                point_radius=point_radius,
                adaptive_splat=True,
                surface_spacing_m=surf_spacing,
            )

        difix_ref_id: str | None = None
        if post_refine_fn is not None:
            pred_rgb, refine_ms, difix_ref_id = post_refine_fn(pred_rgb, ef.pose_wc)
            render_ms = float(render_ms) + float(refine_ms)
            obs_mask = np.ones((h, w), dtype=bool)

        # Save visual artifacts
        pred_file = renders_dir / f"{ef.frame_id}_pred.jpg"
        gt_file = renders_dir / f"{ef.frame_id}_gt.jpg"
        mask_file = renders_dir / f"{ef.frame_id}_mask.png"
        err_file = renders_dir / f"{ef.frame_id}_error.png"

        cv2.imwrite(str(pred_file), cv2.cvtColor(pred_rgb, cv2.COLOR_RGB2BGR), [int(cv2.IMWRITE_JPEG_QUALITY), 92])
        cv2.imwrite(str(gt_file), cv2.cvtColor(gt_rgb, cv2.COLOR_RGB2BGR), [int(cv2.IMWRITE_JPEG_QUALITY), 92])
        cv2.imwrite(str(mask_file), cv2.cvtColor(make_support_mask_visual(obs_mask), cv2.COLOR_RGB2BGR))
        cv2.imwrite(str(err_file), cv2.cvtColor(make_rgb_error_heatmap(pred_rgb, gt_rgb, obs_mask), cv2.COLOR_RGB2BGR))

        cov = float(obs_mask.mean())
        unk = 1.0 - cov

        # 2D RGB metrics on observed pixels
        if np.any(obs_mask):
            pred_f = pred_rgb.astype(np.float32) / 255.0
            gt_f = gt_rgb.astype(np.float32) / 255.0
            diff_obs = pred_f[obs_mask] - gt_f[obs_mask]
            mse = float(np.mean(diff_obs ** 2))
            psnr = float(10.0 * math.log10(1.0 / max(mse, 1e-10)))
            mae = float(np.mean(np.abs(diff_obs)))
            _, ssim_map = skimage_ssim(gt_f, pred_f, channel_axis=2, data_range=1.0, full=True)
            ssim_val = float(np.mean(ssim_map[obs_mask]))
            # Flat-wall smoothness / dirtiness ratio: pred TV vs GT TV on smooth regions (GT grad < 0.03)
            gt_grad = np.abs(gt_f[:, 1:, :] - gt_f[:, :-1, :]).mean(axis=2)
            pr_grad = np.abs(pred_f[:, 1:, :] - pred_f[:, :-1, :]).mean(axis=2)
            flat_m = obs_mask[:, 1:] & obs_mask[:, :-1] & (gt_grad < 0.03)
            if int(flat_m.sum()) > 100:
                wall_tv_ratios.append(float(pr_grad[flat_m].mean() / max(float(gt_grad[flat_m].mean()), 1e-4)))
            if lpips_scorer is not None and lpips_dev is not None:
                import torch as _torch
                with _torch.inference_mode():
                    t_p = _torch.from_numpy(pred_f).to(lpips_dev).permute(2, 0, 1).unsqueeze(0) * 2.0 - 1.0
                    t_g = _torch.from_numpy(gt_f).to(lpips_dev).permute(2, 0, 1).unsqueeze(0) * 2.0 - 1.0
                    lp_v: float | None = float(lpips_scorer(t_p, t_g).item())
                    lpips_vals.append(lp_v)
            else:
                lp_v = None
        else:
            psnr, ssim_val, mae, lp_v = 0.0, 0.0, 1.0, None

        # Rendered depth accuracy vs eval GT depth (evaluation ONLY, when dense GT depth exists)
        if gt_depth is not None:
            valid_d = obs_mask & (pred_depth > 0.1) & (gt_depth > 0.1) & (gt_depth < 10.0)
            if np.any(valid_d):
                pd = pred_depth[valid_d]
                gd = gt_depth[valid_d]
                abs_rel: float | None = float(np.mean(np.abs(pd - gd) / np.maximum(gd, 1e-4)))
                rmse: float | None = float(math.sqrt(float(np.mean((pd - gd) ** 2))))
                ratio = np.maximum(pd / np.maximum(gd, 1e-4), gd / np.maximum(pd, 1e-4))
                d125: float | None = float(np.mean(ratio < 1.25))
            else:
                abs_rel, rmse, d125 = None, None, None
        else:
            abs_rel, rmse, d125 = None, None, None

        psnrs.append(psnr)
        ssims.append(ssim_val)
        maes.append(mae)
        covs.append(cov)
        unks.append(unk)
        if abs_rel is not None:
            d_abs_rels.append(abs_rel)
            d_rmses.append(rmse)
            d_d125s.append(d125)
        r_times.append(render_ms)

        per_eval_item: dict[str, Any] = {
            "frame_id": ef.frame_id,
            "psnr": round(psnr, 3),
            "ssim": round(ssim_val, 4),
            "lpips": round(lp_v, 4) if lp_v is not None else None,
            "mae": round(mae, 4),
            "observed_coverage": round(cov, 4),
            "unknown_ratio": round(unk, 4),
            "depth_abs_rel": round(abs_rel, 4) if abs_rel is not None else None,
            "depth_rmse_m": round(rmse, 4) if rmse is not None else None,
            "depth_delta_125": round(d125, 4) if d125 is not None else None,
            "render_time_ms": round(render_ms, 2),
            "pred_image": f"outputs/{sid}/{method_id}/eval_renders/{ef.frame_id}_pred.jpg",
            "gt_image": f"outputs/{sid}/{method_id}/eval_renders/{ef.frame_id}_gt.jpg",
            "mask_image": f"outputs/{sid}/{method_id}/eval_renders/{ef.frame_id}_mask.png",
            "error_image": f"outputs/{sid}/{method_id}/eval_renders/{ef.frame_id}_error.png",
        }
        if difix_ref_id is not None:
            per_eval_item["difix_ref_frame_id"] = difix_ref_id
        per_eval.append(per_eval_item)

    if lpips_scorer is not None:
        del lpips_scorer
        try:
            import torch as _torch
            if _torch.cuda.is_available():
                _torch.cuda.empty_cache()
        except Exception:
            pass

    mean_lpips = round(float(np.mean(lpips_vals)), 4) if lpips_vals else None

    metrics: dict[str, Any] = {
        "method_id": method_id,
        "display_name": display_name,
        "display_name_zh": display_name_zh,
        "description": description,
        "category": category,
        "uses_gt_depth": bool(uses_gt_depth),
        "has_splats": bool(has_splats),
        "num_gaussians": int(len(splats["means"])) if has_splats else 0,
        "splats_path": f"outputs/{sid}/{method_id}/splats.npz" if has_splats else None,
        "build_time_sec": round(float(build_time_sec), 3),
        "render_time_ms_per_view": round(float(np.mean(r_times)) if r_times else 0.0, 2),
        "peak_vram_mb": round(float(peak_vram_mb), 1),
        "num_points": int(len(points)),
        "chamfer_dist_m": round(float(m3d["chamfer_dist_m"]), 5) if m3d["chamfer_dist_m"] is not None else None,
        "accuracy_m": round(float(m3d["accuracy_m"]), 5) if m3d["accuracy_m"] is not None else None,
        "completeness_m": round(float(m3d["completeness_m"]), 5) if m3d["completeness_m"] is not None else None,
        "fscore_2cm": round(float(m3d["fscore_2cm"]), 4) if m3d["fscore_2cm"] is not None else None,
        "fscore_5cm": round(float(m3d["fscore_5cm"]), 4) if m3d["fscore_5cm"] is not None else None,
        "fscore_10cm": round(float(m3d["fscore_10cm"]), 4) if m3d["fscore_10cm"] is not None else None,
        "depth_abs_rel": round(float(np.mean(d_abs_rels)), 4) if d_abs_rels else None,
        "depth_rmse_m": round(float(np.mean(d_rmses)), 4) if d_rmses else None,
        "depth_delta_125": round(float(np.mean(d_d125s)), 4) if d_d125s else None,
        "eval_psnr": round(float(np.mean(psnrs)) if psnrs else 0.0, 3),
        "eval_ssim": round(float(np.mean(ssims)) if ssims else 0.0, 4),
        "eval_lpips": mean_lpips,
        "lpips": mean_lpips,
        "eval_mae": round(float(np.mean(maes)) if maes else 1.0, 4),
        "observed_coverage": round(float(np.mean(covs)) if covs else 0.0, 4),
        "unknown_ratio": round(float(np.mean(unks)) if unks else 1.0, 4),
        "floater_ratio": round(floater_ratio, 4) if floater_ratio is not None else None,
        "single_view_ratio": round(single_view_ratio, 4) if single_view_ratio is not None else None,
        "wall_noise_tv_ratio": round(float(np.mean(wall_tv_ratios)), 3) if wall_tv_ratios else None,
        "opacity_low_ratio": round(opacity_low_ratio, 4) if opacity_low_ratio is not None else None,
        "eval_frames_count": len(per_eval),
        "per_eval_frame": per_eval,
    }

    if extra_meta:
        for ek, ev in extra_meta.items():
            if ev is not None:
                metrics[ek] = ev

    (out_dir / "metrics.json").write_text(json.dumps(metrics, indent=2, ensure_ascii=False), encoding="utf-8")
    return metrics
