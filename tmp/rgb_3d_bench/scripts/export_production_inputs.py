"""Export SceneCue scene input frames ONLY (strictly zero eval & zero GT depth) to
standard production engine formats:
  1. data/{scene_id}/export_colmap/     (COLMAP TXT: cameras.txt, images.txt, points3D.txt + images/)
  2. data/{scene_id}/export_nerfstudio/ (Nerfstudio transforms.json + init_points.ply + images/)

Pure-RGB Sparse 3D Initialization (Zero GT-Depth & Zero Eval Leakage):
- Reads ONLY meta.json and input_frames.json (NEVER eval_frames.json, NEVER gt_depth_path,
  NEVER gt_pointcloud.npz).
- Extracts SIFT keypoints on input RGB frames, matches spatially nearby camera pairs with
  known-pose epipolar Sampson verification, triangulates 3D points via cv2.triangulatePoints,
  filters by reprojection error (<2.0px) and parallax angle (>=3 deg), and records valid
  2D-3D tracks so both Brush and OpenMVS (InterfaceCOLMAP -> DensifyPointCloud -> ReconstructMesh
  -> TextureMesh) ingest the scene cleanly out-of-the-box.
"""

from __future__ import annotations

import argparse
import json
import math
import shutil
import struct
import time
from pathlib import Path
from typing import Any

import cv2
import numpy as np
from PIL import Image
from scipy.spatial.transform import Rotation


BENCH_ROOT = Path(__file__).resolve().parent.parent
CV_TO_GL = np.diag([1.0, -1.0, -1.0, 1.0])


def rotmat_to_colmap_qvec(R: np.ndarray) -> np.ndarray:
    """Convert 3x3 rotation matrix to COLMAP quaternion [qw, qx, qy, qz]."""
    q_xyzw = Rotation.from_matrix(R).as_quat()
    q_wxyz = np.array([q_xyzw[3], q_xyzw[0], q_xyzw[1], q_xyzw[2]], dtype=np.float64)
    if q_wxyz[0] < 0:
        q_wxyz = -q_wxyz
    return q_wxyz / np.linalg.norm(q_wxyz)


def colmap_qvec_to_rotmat(qvec: np.ndarray) -> np.ndarray:
    qw, qx, qy, qz = qvec
    return np.array(
        [
            [1 - 2 * qy * qy - 2 * qz * qz, 2 * qx * qy - 2 * qz * qw, 2 * qx * qz + 2 * qy * qw],
            [2 * qx * qy + 2 * qz * qw, 1 - 2 * qx * qx - 2 * qz * qz, 2 * qy * qz - 2 * qx * qw],
            [2 * qx * qz - 2 * qy * qw, 2 * qy * qz + 2 * qx * qw, 1 - 2 * qx * qx - 2 * qy * qy],
        ],
        dtype=np.float64,
    )


def skew(v: np.ndarray) -> np.ndarray:
    return np.array(
        [
            [0.0, -v[2], v[1]],
            [v[2], 0.0, -v[0]],
            [-v[1], v[0], 0.0],
        ],
        dtype=np.float64,
    )


def triangulate_pure_rgb_sparse(
    scene_dir: Path,
    input_frames: list[dict[str, Any]],
    K: np.ndarray,
    max_points: int = 35000,
) -> tuple[np.ndarray, np.ndarray, list[list[tuple[int, int, float, float]]], np.ndarray]:
    """Triangulate clean sparse 3D points & 2D-3D tracks purely from input RGB frames + known poses.

    Returns:
      points3d: (M, 3) float64 world coords
      colors3d: (M, 3) uint8 RGB
      tracks:   list of length M, each a list of (frame_idx, kp_idx, u, v)
      errors:   (M,) float64 mean reprojection error (px)
    """
    n = len(input_frames)
    sift = cv2.SIFT_create(nfeatures=6000, contrastThreshold=0.02)
    kps_uv: list[np.ndarray] = []
    descs: list[np.ndarray | None] = []
    rgbs: list[np.ndarray] = []
    poses_wc: list[np.ndarray] = []
    poses_cw: list[np.ndarray] = []
    proj_mats: list[np.ndarray] = []

    print(f"[Triangulate] Extracting SIFT features on {n} input RGB frames (zero GT depth, zero eval)...")
    for f in input_frames:
        rgb = np.array(Image.open(scene_dir / f["rgb_path"]).convert("RGB"), dtype=np.uint8)
        gray = cv2.cvtColor(rgb, cv2.COLOR_RGB2GRAY)
        kps, desc = sift.detectAndCompute(gray, None)
        uv = np.array([kp.pt for kp in kps], dtype=np.float64) if kps else np.zeros((0, 2), dtype=np.float64)
        kps_uv.append(uv)
        descs.append(desc)
        rgbs.append(rgb)
        T_wc = np.array(f["pose_wc"], dtype=np.float64)
        T_cw = np.linalg.inv(T_wc)
        poses_wc.append(T_wc)
        poses_cw.append(T_cw)
        proj_mats.append(K @ T_cw[:3, :])

    cam_pos = np.array([p[:3, 3] for p in poses_wc], dtype=np.float64)
    cam_fwd = np.array([p[:3, 2] for p in poses_wc], dtype=np.float64)
    scene_scale = float(np.median(np.linalg.norm(cam_pos - np.median(cam_pos, axis=0), axis=1)))
    min_baseline = max(0.08, 0.04 * scene_scale)
    max_baseline = max(2.5, 2.2 * scene_scale)
    max_depth = max(8.0, 12.0 * scene_scale)
    print(
        f"[Triangulate] Scene cam radius={scene_scale:.2f}m -> baseline=[{min_baseline:.2f}, {max_baseline:.2f}]m, max_depth={max_depth:.1f}m"
    )

    # Select candidate camera pairs with good parallax and overlapping view frustums
    pairs: set[tuple[int, int]] = set()
    for i in range(n):
        dists = np.linalg.norm(cam_pos - cam_pos[i], axis=1)
        cos_ang = np.clip(cam_fwd @ cam_fwd[i], -1.0, 1.0)
        angles_deg = np.degrees(np.arccos(cos_ang))
        # Candidate neighbors: adequate baseline, <50 deg rotation difference
        cands = [
            j
            for j in range(n)
            if j != i and min_baseline <= dists[j] <= max_baseline and angles_deg[j] <= 50.0
        ]
        # Prefer close-to-medium baselines
        cands.sort(key=lambda j: dists[j])
        for j in cands[:8]:
            pairs.add((min(i, j), max(i, j)))
    pair_list = sorted(pairs)
    print(f"[Triangulate] Matching {len(pair_list)} camera pairs with known-pose epipolar verification...")

    K_inv = np.linalg.inv(K)
    bf = cv2.BFMatcher(cv2.NORM_L2)

    # Union-find or direct observation merging by (frame_idx, kp_idx) so tracks span >2 views!
    # Map (frame_idx, kp_idx) -> point_cluster_id
    kp_to_pid: dict[tuple[int, int], int] = {}
    pts_accum: list[list[np.ndarray]] = []
    cols_accum: list[list[np.ndarray]] = []
    errs_accum: list[list[float]] = []
    tracks_map: list[dict[int, tuple[int, float, float]]] = []

    H, W = rgbs[0].shape[:2]

    for i, j in pair_list:
        di, dj = descs[i], descs[j]
        if di is None or dj is None or len(di) < 15 or len(dj) < 15:
            continue
        knn = bf.knnMatch(di, dj, k=2)
        good = []
        for pair_m in knn:
            if len(pair_m) == 2 and pair_m[0].distance < 0.75 * pair_m[1].distance:
                good.append(pair_m[0])
        if len(good) < 12:
            continue

        idx_i = np.array([m.queryIdx for m in good], dtype=np.int32)
        idx_j = np.array([m.trainIdx for m in good], dtype=np.int32)
        uv_i = kps_uv[i][idx_i]
        uv_j = kps_uv[j][idx_j]

        # Exact fundamental matrix from known poses: T_ji = T_cw_j @ T_wc_i
        T_ji = poses_cw[j] @ poses_wc[i]
        E = skew(T_ji[:3, 3]) @ T_ji[:3, :3]
        F = K_inv.T @ E @ K_inv

        # Sampson epipolar distance check
        x1 = np.hstack([uv_i, np.ones((len(uv_i), 1))])
        x2 = np.hstack([uv_j, np.ones((len(uv_j), 1))])
        Fx1 = x1 @ F.T
        Ftx2 = x2 @ F
        x2Fx1 = np.sum(x2 * Fx1, axis=1)
        denom = Fx1[:, 0] ** 2 + Fx1[:, 1] ** 2 + Ftx2[:, 0] ** 2 + Ftx2[:, 1] ** 2 + 1e-12
        sampson_px = np.sqrt((x2Fx1 ** 2) / denom)
        epi_ok = sampson_px < 2.5
        if np.sum(epi_ok) < 8:
            continue

        idx_i = idx_i[epi_ok]
        idx_j = idx_j[epi_ok]
        uv_i = uv_i[epi_ok]
        uv_j = uv_j[epi_ok]

        # Triangulate in world coordinates
        pts4 = cv2.triangulatePoints(proj_mats[i], proj_mats[j], uv_i.T, uv_j.T)
        pts3 = (pts4[:3] / np.where(np.abs(pts4[3:]) > 1e-8, pts4[3:], 1e-8)).T

        # Check positive depth, max depth, parallax angle, and reprojection error in both views
        pc_i = pts3 @ poses_cw[i][:3, :3].T + poses_cw[i][:3, 3]
        pc_j = pts3 @ poses_cw[j][:3, :3].T + poses_cw[j][:3, 3]
        zi, zj = pc_i[:, 2], pc_j[:, 2]
        valid = (zi > 0.25) & (zj > 0.25) & (zi < max_depth) & (zj < max_depth) & np.all(np.isfinite(pts3), axis=1)
        if not np.any(valid):
            continue

        # Ray parallax angle >= 3.0 deg
        ray_i = pts3 - cam_pos[i][None, :]
        ray_j = pts3 - cam_pos[j][None, :]
        ray_i /= np.maximum(np.linalg.norm(ray_i, axis=1, keepdims=True), 1e-8)
        ray_j /= np.maximum(np.linalg.norm(ray_j, axis=1, keepdims=True), 1e-8)
        ang_deg = np.degrees(np.arccos(np.clip(np.sum(ray_i * ray_j, axis=1), -1.0, 1.0)))
        valid &= ang_deg >= 3.0

        # Reprojection error in both views
        ui_p = pc_i[:, 0] * K[0, 0] / np.maximum(zi, 1e-6) + K[0, 2]
        vi_p = pc_i[:, 1] * K[1, 1] / np.maximum(zi, 1e-6) + K[1, 2]
        uj_p = pc_j[:, 0] * K[0, 0] / np.maximum(zj, 1e-6) + K[0, 2]
        vj_p = pc_j[:, 1] * K[1, 1] / np.maximum(zj, 1e-6) + K[1, 2]
        err_i = np.hypot(ui_p - uv_i[:, 0], vi_p - uv_i[:, 1])
        err_j = np.hypot(uj_p - uv_j[:, 0], vj_p - uv_j[:, 1])
        valid &= (err_i < 2.0) & (err_j < 2.0)

        keep = np.where(valid)[0]
        for k in keep:
            ki, kj = int(idx_i[k]), int(idx_j[k])
            pt = pts3[k]
            err = 0.5 * float(err_i[k] + err_j[k])
            u1, v1 = float(uv_i[k, 0]), float(uv_i[k, 1])
            u2, v2 = float(uv_j[k, 0]), float(uv_j[k, 1])
            c1 = rgbs[i][int(np.clip(round(v1), 0, H - 1)), int(np.clip(round(u1), 0, W - 1))].astype(np.float64)
            c2 = rgbs[j][int(np.clip(round(v2), 0, H - 1)), int(np.clip(round(u2), 0, W - 1))].astype(np.float64)
            col = 0.5 * (c1 + c2)

            pid_i = kp_to_pid.get((i, ki))
            pid_j = kp_to_pid.get((j, kj))
            if pid_i is not None and pid_j is None:
                # Check 3D consistency before merging into existing track
                if np.linalg.norm(pt - pts_accum[pid_i][0]) < 0.08 * max(1.0, float(zi[k])):
                    pid = pid_i
                    kp_to_pid[(j, kj)] = pid
                    pts_accum[pid].append(pt)
                    cols_accum[pid].append(col)
                    errs_accum[pid].append(err)
                    tracks_map[pid][j] = (kj, u2, v2)
            elif pid_j is not None and pid_i is None:
                if np.linalg.norm(pt - pts_accum[pid_j][0]) < 0.08 * max(1.0, float(zj[k])):
                    pid = pid_j
                    kp_to_pid[(i, ki)] = pid
                    pts_accum[pid].append(pt)
                    cols_accum[pid].append(col)
                    errs_accum[pid].append(err)
                    tracks_map[pid][i] = (ki, u1, v1)
            elif pid_i is None and pid_j is None:
                pid = len(pts_accum)
                kp_to_pid[(i, ki)] = pid
                kp_to_pid[(j, kj)] = pid
                pts_accum.append([pt])
                cols_accum.append([col])
                errs_accum.append([err])
                tracks_map.append({i: (ki, u1, v1), j: (kj, u2, v2)})

    # Finalize points by median 3D coordinate & mean color
    points_out = []
    colors_out = []
    tracks_out = []
    errors_out = []
    for pts_c, cols_c, errs_c, tr_d in zip(pts_accum, cols_accum, errs_accum, tracks_map):
        if len(tr_d) < 2:
            continue
        p_med = np.median(np.array(pts_c, dtype=np.float64), axis=0)
        c_mean = np.clip(np.round(np.mean(np.array(cols_c, dtype=np.float64), axis=0)), 0, 255).astype(np.uint8)
        e_mean = float(np.mean(errs_c))
        points_out.append(p_med)
        colors_out.append(c_mean)
        errors_out.append(e_mean)
        tracks_out.append([(fi, kv[0], kv[1], kv[2]) for fi, kv in sorted(tr_d.items())])

    points_arr = np.array(points_out, dtype=np.float64)
    colors_arr = np.array(colors_out, dtype=np.uint8)
    errors_arr = np.array(errors_out, dtype=np.float64)

    # Cap to max_points prioritizing longer tracks and lower reprojection error
    if len(points_arr) > max_points:
        scores = np.array([len(t) * 2.0 - e for t, e in zip(tracks_out, errors_arr)], dtype=np.float64)
        top_idx = np.argsort(-scores)[:max_points]
        points_arr = points_arr[top_idx]
        colors_arr = colors_arr[top_idx]
        errors_arr = errors_arr[top_idx]
        tracks_out = [tracks_out[k] for k in top_idx]

    avg_track = float(np.mean([len(t) for t in tracks_out])) if tracks_out else 0.0
    print(
        f"[Triangulate] Produced {len(points_arr):,} pure-RGB 3D points "
        f"(avg track len={avg_track:.2f} views, median reproj err={np.median(errors_arr):.2f}px)."
    )
    return points_arr, colors_arr, tracks_out, errors_arr


def write_ply_xyzrgb(path: Path, points: np.ndarray, colors: np.ndarray) -> None:
    """Write standard binary_little_endian PLY (x, y, z float32 + red, green, blue uint8)."""
    n = len(points)
    header = (
        "ply\n"
        "format binary_little_endian 1.0\n"
        f"element vertex {n}\n"
        "property float x\n"
        "property float y\n"
        "property float z\n"
        "property uchar red\n"
        "property uchar green\n"
        "property uchar blue\n"
        "end_header\n"
    ).encode("ascii")
    dtype = np.dtype(
        [("x", "<f4"), ("y", "<f4"), ("z", "<f4"), ("r", "u1"), ("g", "u1"), ("b", "u1")]
    )
    buf = np.empty(n, dtype=dtype)
    buf["x"] = points[:, 0].astype(np.float32)
    buf["y"] = points[:, 1].astype(np.float32)
    buf["z"] = points[:, 2].astype(np.float32)
    buf["r"] = colors[:, 0].astype(np.uint8)
    buf["g"] = colors[:, 1].astype(np.uint8)
    buf["b"] = colors[:, 2].astype(np.uint8)
    with open(path, "wb") as f:
        f.write(header)
        f.write(buf.tobytes())


def export_colmap(
    scene_dir: Path,
    meta: dict[str, Any],
    input_frames: list[dict[str, Any]],
    points3d: np.ndarray,
    colors3d: np.ndarray,
    tracks: list[list[tuple[int, int, float, float]]],
    errors: np.ndarray,
) -> Path:
    """Export input-only scene to COLMAP TXT format under scene_dir/export_colmap/."""
    out_dir = scene_dir / "export_colmap"
    img_dir = out_dir / "images"
    sparse_dir = out_dir / "sparse" / "0"
    if out_dir.exists():
        shutil.rmtree(out_dir)
    img_dir.mkdir(parents=True, exist_ok=True)
    sparse_dir.mkdir(parents=True, exist_ok=True)

    intr = meta["intrinsics"]
    W, H = int(intr["width"]), int(intr["height"])
    fx, fy, cx, cy = float(intr["fx"]), float(intr["fy"]), float(intr["cx"]), float(intr["cy"])

    # Copy input RGB images ONLY
    img_names: list[str] = []
    for f in input_frames:
        src_img = scene_dir / f["rgb_path"]
        dst_name = src_img.name
        shutil.copy2(src_img, img_dir / dst_name)
        img_names.append(dst_name)

    # cameras.txt
    cameras_txt = (
        "# Camera list with one line of data per camera:\n"
        "#   CAMERA_ID, MODEL, WIDTH, HEIGHT, PARAMS[]\n"
        "# Number of cameras: 1\n"
        f"1 PINHOLE {W} {H} {fx:.6f} {fy:.6f} {cx:.6f} {cy:.6f}\n"
    )
    (sparse_dir / "cameras.txt").write_text(cameras_txt, encoding="utf-8")

    # Build per-image 2D observation lists and exact POINT2D_IDX references for points3D.txt
    per_img_obs: list[list[tuple[float, float, int]]] = [[] for _ in input_frames]
    p3d_tracks_indexed: list[list[tuple[int, int]]] = []
    for p_idx, tr in enumerate(tracks):
        p3d_id = p_idx + 1
        indexed_tr = []
        for frame_idx, _kp_idx, u, v in tr:
            pt2d_idx = len(per_img_obs[frame_idx])
            per_img_obs[frame_idx].append((u, v, p3d_id))
            indexed_tr.append((frame_idx + 1, pt2d_idx))  # COLMAP IMAGE_ID is 1-based
        p3d_tracks_indexed.append(indexed_tr)

    # images.txt
    img_lines = [
        "# Image list with two lines of data per image:",
        "#   IMAGE_ID, QW, QX, QY, QZ, TX, TY, TZ, CAMERA_ID, NAME",
        "#   POINTS2D[] as (X, Y, POINT3D_ID)",
        f"# Number of images: {len(input_frames)}",
    ]
    for i, f in enumerate(input_frames):
        T_wc = np.array(f["pose_wc"], dtype=np.float64)
        T_cw = np.linalg.inv(T_wc)
        qvec = rotmat_to_colmap_qvec(T_cw[:3, :3])
        tvec = T_cw[:3, 3]
        # Verify quaternion round-trip
        R_check = colmap_qvec_to_rotmat(qvec)
        assert np.max(np.abs(R_check - T_cw[:3, :3])) < 1e-6
        img_lines.append(
            f"{i + 1} {qvec[0]:.9f} {qvec[1]:.9f} {qvec[2]:.9f} {qvec[3]:.9f} "
            f"{tvec[0]:.9f} {tvec[1]:.9f} {tvec[2]:.9f} 1 {img_names[i]}"
        )
        obs_str = " ".join(f"{u:.3f} {v:.3f} {pid}" for u, v, pid in per_img_obs[i])
        img_lines.append(obs_str)
    (sparse_dir / "images.txt").write_text("\n".join(img_lines) + "\n", encoding="utf-8")

    # points3D.txt
    p3d_lines = [
        "# 3D point list with one line of data per point:",
        "#   POINT3D_ID, X, Y, Z, R, G, B, ERROR, TRACK[] as (IMAGE_ID, POINT2D_IDX)",
        f"# Number of points: {len(points3d)}",
    ]
    for p_idx in range(len(points3d)):
        x, y, z = points3d[p_idx]
        r, g, b = colors3d[p_idx]
        err = errors[p_idx]
        tr_str = " ".join(f"{iid} {p2i}" for iid, p2i in p3d_tracks_indexed[p_idx])
        p3d_lines.append(f"{p_idx + 1} {x:.6f} {y:.6f} {z:.6f} {int(r)} {int(g)} {int(b)} {err:.4f} {tr_str}")
    (sparse_dir / "points3D.txt").write_text("\n".join(p3d_lines) + "\n", encoding="utf-8")

    # Also mirror the 3 small TXT files directly under sparse/ so OpenMVS InterfaceCOLMAP
    # works out-of-the-box without needing extra subfolder flags (while Brush uses sparse/0/)
    sparse_parent = out_dir / "sparse"
    for fname in ("cameras.txt", "images.txt", "points3D.txt"):
        shutil.copy2(sparse_dir / fname, sparse_parent / fname)
    return out_dir


def export_nerfstudio(
    scene_dir: Path,
    meta: dict[str, Any],
    input_frames: list[dict[str, Any]],
    points3d: np.ndarray,
    colors3d: np.ndarray,
) -> Path:
    """Export input-only scene to Nerfstudio transforms.json (OpenGL axes) + init_points.ply."""
    out_dir = scene_dir / "export_nerfstudio"
    img_dir = out_dir / "images"
    if out_dir.exists():
        shutil.rmtree(out_dir)
    img_dir.mkdir(parents=True, exist_ok=True)

    intr = meta["intrinsics"]
    frames_out = []
    for f in input_frames:
        src_img = scene_dir / f["rgb_path"]
        dst_name = src_img.name
        shutil.copy2(src_img, img_dir / dst_name)
        T_wc_cv = np.array(f["pose_wc"], dtype=np.float64)
        # Convert camera axes from OpenCV (+X right, +Y down, +Z forward) to OpenGL (+X right, +Y up, -Z forward)
        T_wc_gl = T_wc_cv @ CV_TO_GL
        assert abs(np.linalg.det(T_wc_gl[:3, :3]) - 1.0) < 1e-5
        frames_out.append(
            {
                "file_path": f"images/{dst_name}",
                "transform_matrix": [[float(v) for v in row] for row in T_wc_gl],
            }
        )

    ply_path = out_dir / "init_points.ply"
    write_ply_xyzrgb(ply_path, points3d, colors3d)

    transforms = {
        "camera_model": "OPENCV",
        "fl_x": float(intr["fx"]),
        "fl_y": float(intr["fy"]),
        "cx": float(intr["cx"]),
        "cy": float(intr["cy"]),
        "w": int(intr["width"]),
        "h": int(intr["height"]),
        "k1": 0.0,
        "k2": 0.0,
        "p1": 0.0,
        "p2": 0.0,
        "ply_file_path": "init_points.ply",
        "frames": frames_out,
    }
    (out_dir / "transforms.json").write_text(json.dumps(transforms, indent=2), encoding="utf-8")
    return out_dir


def verify_exports(scene_dir: Path, colmap_dir: Path, ns_dir: Path, input_frames: list[dict[str, Any]]) -> dict[str, Any]:
    """Reload BOTH exports from disk and verify exact pose round-trip & image reprojection on input_00."""
    # 1. Verify zero eval files leaked into images/
    expected_names = {Path(f["rgb_path"]).name for f in input_frames}
    colmap_names = {p.name for p in (colmap_dir / "images").iterdir() if p.is_file()}
    ns_names = {p.name for p in (ns_dir / "images").iterdir() if p.is_file()}
    assert colmap_names == expected_names, "COLMAP images mismatch input_frames!"
    assert ns_names == expected_names, "Nerfstudio images mismatch input_frames!"
    assert not any("eval" in n.lower() for n in colmap_names), "Eval image leaked!"

    # 2. Reload COLMAP cameras.txt, images.txt (image 1 = input_00), points3D.txt
    cam_line = [l for l in (colmap_dir / "sparse/0/cameras.txt").read_text().splitlines() if l and not l.startswith("#")][0]
    parts = cam_line.split()
    W, H = int(parts[2]), int(parts[3])
    fx, fy, cx, cy = map(float, parts[4:8])

    img_lines = [l for l in (colmap_dir / "sparse/0/images.txt").read_text().splitlines() if l and not l.startswith("#")]
    p0_parts = img_lines[0].split()
    qvec = np.array([float(x) for x in p0_parts[1:5]])
    tvec = np.array([float(x) for x in p0_parts[5:8]])
    R_cw_col = colmap_qvec_to_rotmat(qvec)
    T_cw_col = np.eye(4)
    T_cw_col[:3, :3] = R_cw_col
    T_cw_col[:3, 3] = tvec

    T_wc_orig = np.array(input_frames[0]["pose_wc"], dtype=np.float64)
    T_cw_orig = np.linalg.inv(T_wc_orig)
    col_pose_err = float(np.max(np.abs(T_cw_col - T_cw_orig)))
    assert col_pose_err < 1e-5, f"COLMAP pose mismatch: {col_pose_err}"

    # 3. Reload Nerfstudio transforms.json (frame 0 = input_00) and verify round-trip to OpenCV
    ns_tf = json.loads((ns_dir / "transforms.json").read_text())
    T_wc_gl = np.array(ns_tf["frames"][0]["transform_matrix"], dtype=np.float64)
    T_wc_back = T_wc_gl @ CV_TO_GL
    ns_pose_err = float(np.max(np.abs(T_wc_back - T_wc_orig)))
    assert ns_pose_err < 1e-5, f"Nerfstudio pose mismatch: {ns_pose_err}"

    # 4. Reload COLMAP points3D.txt and reproject into input_00 RGB to verify alignment & non-flip
    pts, cols = [], []
    for line in (colmap_dir / "sparse/0/points3D.txt").read_text().splitlines():
        if not line or line.startswith("#"):
            continue
        sp = line.split()
        pts.append([float(sp[1]), float(sp[2]), float(sp[3])])
        cols.append([int(sp[4]), int(sp[5]), int(sp[6])])
    pts_arr = np.array(pts, dtype=np.float64)
    cols_arr = np.array(cols, dtype=np.float32) / 255.0

    rgb0 = np.array(Image.open(colmap_dir / "images" / p0_parts[9]).convert("RGB"), dtype=np.float32) / 255.0
    pc = pts_arr @ R_cw_col.T + tvec
    z = pc[:, 2]
    m = z > 0.25
    pc, z, c_v = pc[m], z[m], cols_arr[m]
    u = np.round(pc[:, 0] * fx / z + cx).astype(np.int32)
    v = np.round(pc[:, 1] * fy / z + cy).astype(np.int32)
    in_b = (u >= 0) & (u < W) & (v >= 0) & (v < H)
    u, v, z, c_v = u[in_b], v[in_b], z[in_b], c_v[in_b]

    # Z-buffer closest point per pixel
    z_buf = np.full((H, W), np.inf, dtype=np.float32)
    np.minimum.at(z_buf, (v, u), z.astype(np.float32))
    win = z <= (z_buf[v, u] + 1e-3)
    uw, vw, cw = u[win], v[win], c_v[win]

    mse = float(np.mean((cw - rgb0[vw, uw]) ** 2))
    mse_fx = float(np.mean((cw - rgb0[vw, (W - 1) - uw]) ** 2))
    mse_fy = float(np.mean((cw - rgb0[(H - 1) - vw, uw]) ** 2))
    psnr = float(-10.0 * math.log10(max(mse, 1e-10)))
    psnr_fx = float(-10.0 * math.log10(max(mse_fx, 1e-10)))
    psnr_fy = float(-10.0 * math.log10(max(mse_fy, 1e-10)))
    assert psnr > psnr_fx + 3.0 and psnr > psnr_fy + 3.0, f"Flip sanity failed: {psnr} vs {psnr_fx}/{psnr_fy}"

    return {
        "n_images": len(input_frames),
        "n_sparse_points": len(pts_arr),
        "colmap_pose_max_err": round(col_pose_err, 9),
        "nerfstudio_pose_max_err": round(ns_pose_err, 9),
        "input00_visible_pts": int(len(uw)),
        "input00_reproj_psnr_db": round(psnr, 2),
        "input00_flip_x_psnr_db": round(psnr_fx, 2),
        "input00_flip_y_psnr_db": round(psnr_fy, 2),
    }


def process_scene(scene_id: str, max_points: int = 35000) -> dict[str, Any]:
    t0 = time.perf_counter()
    scene_dir = BENCH_ROOT / "data" / scene_id
    meta = json.loads((scene_dir / "meta.json").read_text(encoding="utf-8"))
    # STRICT ZERO LEAKAGE: read ONLY input_frames.json (never eval_frames.json, never gt_depth_path!)
    input_frames = json.loads((scene_dir / "input_frames.json").read_text(encoding="utf-8"))
    intr = meta["intrinsics"]
    K = np.array(
        [[intr["fx"], 0.0, intr["cx"]], [0.0, intr["fy"], intr["cy"]], [0.0, 0.0, 1.0]],
        dtype=np.float64,
    )

    print(f"\n=== Exporting {scene_id} ({len(input_frames)} input frames ONLY) ===")
    pts3d, cols3d, tracks, errs = triangulate_pure_rgb_sparse(scene_dir, input_frames, K, max_points=max_points)
    colmap_dir = export_colmap(scene_dir, meta, input_frames, pts3d, cols3d, tracks, errs)
    ns_dir = export_nerfstudio(scene_dir, meta, input_frames, pts3d, cols3d)
    sanity = verify_exports(scene_dir, colmap_dir, ns_dir, input_frames)
    sanity["elapsed_sec"] = round(time.perf_counter() - t0, 2)
    print(f"[Verified {scene_id}] {json.dumps(sanity)}")
    return sanity


def main() -> None:
    parser = argparse.ArgumentParser(description="Export input-only COLMAP & Nerfstudio datasets for production 3D engines.")
    parser.add_argument("--scenes", nargs="+", default=["scene_03", "scene_04"])
    parser.add_argument("--max-points", type=int, default=35000)
    args = parser.parse_args()
    results = {}
    for sid in args.scenes:
        results[sid] = process_scene(sid, max_points=args.max_points)
    print("\n=== ALL EXPORTS COMPLETE ===")
    print(json.dumps(results, indent=2))


if __name__ == "__main__":
    main()
