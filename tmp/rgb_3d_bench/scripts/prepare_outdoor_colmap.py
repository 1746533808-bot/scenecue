"""Prepare SceneCue outdoor large-scale 3DGS benchmark scene (scene_04) from Mip-NeRF 360 (garden).

Reads official COLMAP binary reconstruction (cameras.bin, images.bin, points3D.bin)
and downsampled undistorted RGB photos (images_8, 648x420):
1. Parses COLMAP intrinsics & camera-to-world poses (CV_X_RIGHT_Y_DOWN_Z_FORWARD).
2. Normalizes scale to physical meters (median camera orbit radius = 2.5m around the garden table),
   aligns world frame to WORLD_RIGHT_HANDED_METERS_Y_UP (det=+1 pure rigid rotation), and centers scene.
3. Selects 56 well-spaced walk-around input frames and 8 strictly disjoint held-out eval frames.
4. Filters and stores the COLMAP sparse 3D point cloud as gt_pointcloud.npz (with has_dense_gt_depth=False
   and gt_depth_path=None so 3DGS initializes cleanly from RGB+Pose or sparse SfM and evaluates on real held-out photos).
5. Verifies coordinate sanity by reprojecting gt_pointcloud.npz into all 8 held-out eval frames
   and verifying RGB alignment + flipX/flipY negative checks.
"""

from __future__ import annotations

import argparse
import json
import math
import struct
import time
from pathlib import Path
from typing import Any

import cv2
import numpy as np
from PIL import Image
from scipy.spatial import cKDTree

from prepare_data import BENCH_ROOT, compute_sharpness, compute_yup_world_transform, write_scenes_index


RAW_GARDEN_DIR = BENCH_ROOT / "data" / "raw" / "garden"


def qvec2rotmat(qvec: np.ndarray) -> np.ndarray:
    """Convert COLMAP quaternion (qw, qx, qy, qz) to 3x3 rotation matrix."""
    qw, qx, qy, qz = qvec
    return np.array(
        [
            [1 - 2 * qy * qy - 2 * qz * qz, 2 * qx * qy - 2 * qz * qw, 2 * qx * qz + 2 * qy * qw],
            [2 * qx * qy + 2 * qz * qw, 1 - 2 * qx * qx - 2 * qz * qz, 2 * qy * qz - 2 * qx * qw],
            [2 * qx * qz - 2 * qy * qw, 2 * qy * qz + 2 * qx * qw, 1 - 2 * qx * qx - 2 * qy * qy],
        ],
        dtype=np.float64,
    )


def read_colmap_cameras_bin(path: Path) -> dict[int, dict[str, Any]]:
    model_num_params = {0: 3, 1: 4, 2: 4, 3: 5, 4: 8, 5: 8, 6: 12}
    cams = {}
    with open(path, "rb") as f:
        num_cams = struct.unpack("<Q", f.read(8))[0]
        for _ in range(num_cams):
            cid, mid, w, h = struct.unpack("<iiQQ", f.read(24))
            np_ = model_num_params[mid]
            params = struct.unpack("<" + "d" * np_, f.read(8 * np_))
            cams[cid] = {"camera_id": cid, "model_id": mid, "width": int(w), "height": int(h), "params": params}
    return cams


def read_colmap_images_bin(path: Path) -> list[dict[str, Any]]:
    images = []
    with open(path, "rb") as f:
        num_images = struct.unpack("<Q", f.read(8))[0]
        for _ in range(num_images):
            data = struct.unpack("<idddddddi", f.read(64))
            img_id = data[0]
            qvec = np.array(data[1:5], dtype=np.float64)
            tvec = np.array(data[5:8], dtype=np.float64)
            cam_id = data[8]
            name_bytes = bytearray()
            while True:
                ch = f.read(1)
                if ch == b"\x00":
                    break
                name_bytes.extend(ch)
            name = name_bytes.decode("utf-8")
            num_pts2d = struct.unpack("<Q", f.read(8))[0]
            # Skip 2D keypoints (each is 2*float64 + int64 = 24 bytes)
            f.seek(num_pts2d * 24, 1)

            R_cw = qvec2rotmat(qvec)
            R_wc = R_cw.T
            t_wc = -R_cw.T @ tvec
            pose_wc = np.eye(4, dtype=np.float64)
            pose_wc[:3, :3] = R_wc
            pose_wc[:3, 3] = t_wc
            images.append({"image_id": img_id, "name": name, "camera_id": cam_id, "pose_wc": pose_wc})
    return images


def read_colmap_points3d_bin(path: Path, max_error: float = 2.0, min_track: int = 3) -> tuple[np.ndarray, np.ndarray]:
    pts = []
    cols = []
    with open(path, "rb") as f:
        num_pts = struct.unpack("<Q", f.read(8))[0]
        for _ in range(num_pts):
            pid, x, y, z, r, g, b, err = struct.unpack("<QdddBBBd", f.read(43))
            track_len = struct.unpack("<Q", f.read(8))[0]
            f.seek(track_len * 8, 1)
            if err <= max_error and track_len >= min_track:
                pts.append((x, y, z))
                cols.append((r, g, b))
    return np.array(pts, dtype=np.float64), np.array(cols, dtype=np.uint8)


def verify_sparse_reprojection(
    pts: np.ndarray,
    cols: np.ndarray,
    eval_entries: list[dict[str, Any]],
    out_dir: Path,
    K: np.ndarray,
    width: int,
    height: int,
) -> dict[str, Any]:
    """Verify coordinate sanity by projecting sparse COLMAP 3D points into eval photos + flip checks."""
    fx, fy, cx, cy = float(K[0, 0]), float(K[1, 1]), float(K[0, 2]), float(K[1, 2])
    psnrs, flip_x_psnrs, flip_y_psnrs, counts = [], [], [], []

    for entry in eval_entries:
        gt_rgb = np.array(Image.open(out_dir / entry["rgb_path"]).convert("RGB"), dtype=np.float32) / 255.0
        pose_wc = np.array(entry["pose_wc"], dtype=np.float64)
        T_cw = np.linalg.inv(pose_wc)

        pts_c = pts @ T_cw[:3, :3].T + T_cw[:3, 3]
        z = pts_c[:, 2]
        valid = z > 0.2
        pts_c = pts_c[valid]
        c_v = cols[valid].astype(np.float32) / 255.0
        z = z[valid]

        u = np.round(pts_c[:, 0] * fx / z + cx).astype(np.int32)
        v = np.round(pts_c[:, 1] * fy / z + cy).astype(np.int32)
        in_b = (u >= 0) & (u < width) & (v >= 0) & (v < height)
        u, v, z, c_v = u[in_b], v[in_b], z[in_b], c_v[in_b]

        # Z-buffer closest point per pixel so occluded background points don't pollute color match
        z_buf = np.full((height, width), np.inf, dtype=np.float32)
        np.minimum.at(z_buf, (v, u), z.astype(np.float32))
        win = z <= (z_buf[v, u] + 1e-3)
        u_w, v_w, c_w = u[win], v[win], c_v[win]

        gt_sampled = gt_rgb[v_w, u_w]
        gt_fx = gt_rgb[v_w, (width - 1) - u_w]
        gt_fy = gt_rgb[(height - 1) - v_w, u_w]

        mse = float(np.mean((c_w - gt_sampled) ** 2))
        mse_fx = float(np.mean((c_w - gt_fx) ** 2))
        mse_fy = float(np.mean((c_w - gt_fy) ** 2))
        psnr = float(-10.0 * math.log10(max(mse, 1e-10)))
        psnr_fx = float(-10.0 * math.log10(max(mse_fx, 1e-10)))
        psnr_fy = float(-10.0 * math.log10(max(mse_fy, 1e-10)))

        psnrs.append(psnr)
        flip_x_psnrs.append(psnr_fx)
        flip_y_psnrs.append(psnr_fy)
        counts.append(len(u_w))
        print(
            f"[Verify] {entry['frame_id']} ({entry['source_frame']}): "
            f"Sparse-Pt PSNR={psnr:.2f} dB (flipX={psnr_fx:.2f}, flipY={psnr_fy:.2f}), n_vis={len(u_w):,}"
        )

    summary = {
        "mean_eval_sparse_reproj_psnr_db": round(float(np.mean(psnrs)), 3),
        "mean_eval_flip_x_psnr_db": round(float(np.mean(flip_x_psnrs)), 3),
        "mean_eval_flip_y_psnr_db": round(float(np.mean(flip_y_psnrs)), 3),
        "mean_eval_visible_sparse_pts": int(round(float(np.mean(counts)))),
    }
    assert summary["mean_eval_sparse_reproj_psnr_db"] > summary["mean_eval_flip_x_psnr_db"] + 3.0, "X-flip sanity failed!"
    assert summary["mean_eval_sparse_reproj_psnr_db"] > summary["mean_eval_flip_y_psnr_db"] + 3.0, "Y-flip sanity failed!"
    return summary


def main() -> None:
    parser = argparse.ArgumentParser(description="Prepare Mip-NeRF 360 outdoor COLMAP scene.")
    parser.add_argument("--scene-id", default="scene_04")
    parser.add_argument("--raw-dir", type=Path, default=RAW_GARDEN_DIR)
    parser.add_argument("--images-subdir", default="images_8")
    parser.add_argument("--source-dataset", default="Mip-NeRF 360 (garden / outdoor 360)")
    parser.add_argument("--n-input", type=int, default=56)
    parser.add_argument("--n-eval", type=int, default=8)
    parser.add_argument("--orbit-radius-m", type=float, default=2.5, help="Target physical orbit radius in meters")
    args = parser.parse_args()

    t0 = time.perf_counter()
    sparse_dir = args.raw_dir / "sparse" / "0"
    img_dir = args.raw_dir / args.images_subdir
    out_dir = BENCH_ROOT / "data" / args.scene_id
    (out_dir / "input").mkdir(parents=True, exist_ok=True)
    (out_dir / "eval").mkdir(parents=True, exist_ok=True)

    cams = read_colmap_cameras_bin(sparse_dir / "cameras.bin")
    images = read_colmap_images_bin(sparse_dir / "images.bin")
    pts3d_raw, cols3d_raw = read_colmap_points3d_bin(sparse_dir / "points3D.bin", max_error=2.0, min_track=3)
    print(f"[COLMAP] Loaded {len(cams)} camera(s), {len(images)} images, {len(pts3d_raw):,} filtered 3D points.")

    # Filter images that exist in images_8 and sort chronologically by filename
    valid_imgs = [im for im in images if (img_dir / im["name"]).exists()]
    valid_imgs.sort(key=lambda x: x["name"])
    assert len(valid_imgs) >= args.n_input + args.n_eval

    # Determine scaled pinhole intrinsics for images_8
    sample_im = Image.open(img_dir / valid_imgs[0]["name"]).convert("RGB")
    img_w, img_h = sample_im.size
    cam = cams[valid_imgs[0]["camera_id"]]
    assert cam["model_id"] == 1, f"Expected PINHOLE (1), got {cam['model_id']}"
    sx = img_w / cam["width"]
    sy = img_h / cam["height"]
    fx = cam["params"][0] * sx
    fy = cam["params"][1] * sy
    cx = cam["params"][2] * sx
    cy = cam["params"][3] * sy
    K_rgb = np.array([[fx, 0.0, cx], [0.0, fy, cy], [0.0, 0.0, 1.0]], dtype=np.float64)
    print(f"[COLMAP] Scaled intrinsics ({img_w}x{img_h}): fx={fx:.2f}, fy={fy:.2f}, cx={cx:.2f}, cy={cy:.2f}")

    # Normalize scale + Y-up alignment + center
    raw_poses = [im["pose_wc"] for im in valid_imgs]
    raw_cam_pos = np.array([p[:3, 3] for p in raw_poses], dtype=np.float64)
    cam_center = np.median(raw_cam_pos, axis=0)
    raw_radius = float(np.median(np.linalg.norm(raw_cam_pos - cam_center, axis=1)))
    scale = args.orbit_radius_m / max(raw_radius, 1e-6)
    print(f"[Scale] Raw orbit radius={raw_radius:.3f} -> scale={scale:.4f} (target {args.orbit_radius_m}m)")

    T_yup = compute_yup_world_transform(raw_poses)
    R_yup = T_yup[:3, :3]

    # Transform 3D points & cameras: p_new = R_yup @ ((p_raw - cam_center) * scale)
    pts_yup = ((pts3d_raw - cam_center[None, :]) * scale) @ R_yup.T
    cam_pos_yup = ((raw_cam_pos - cam_center[None, :]) * scale) @ R_yup.T

    # Shift Y so ground level (5th percentile of inner points within 8m) is near 0.0
    inner_mask = np.linalg.norm(pts_yup[:, [0, 2]], axis=1) < 8.0
    y_ground = float(np.percentile(pts_yup[inner_mask, 1], 5)) if np.any(inner_mask) else 0.0
    pts_yup[:, 1] -= y_ground
    cam_pos_yup[:, 1] -= y_ground

    # Remove extreme far-away COLMAP triangulation outliers (> 25m from origin) for clean 3D viewer bounds
    dist_origin = np.linalg.norm(pts_yup, axis=1)
    keep_rad = dist_origin < 22.0
    pts_clean = pts_yup[keep_rad].astype(np.float32)
    cols_clean = cols3d_raw[keep_rad]

    # Statistical outlier clean (keep crisp sparse SfM cloud <= 115k pts)
    if len(pts_clean) > 1000:
        tree = cKDTree(pts_clean)
        dists, _ = tree.query(pts_clean, k=9, workers=-1)
        mean_d = np.mean(dists[:, 1:], axis=1)
        p98 = float(np.percentile(mean_d, 98))
        inliers = mean_d <= p98
        pts_clean = pts_clean[inliers]
        cols_clean = cols_clean[inliers]

    if len(pts_clean) > 115000:
        rng = np.random.default_rng(42)
        sel = rng.choice(len(pts_clean), size=110000, replace=False)
        pts_clean = pts_clean[sel]
        cols_clean = cols_clean[sel]

    print(f"[Points] Cleaned COLMAP 3D point cloud: {len(pts_clean):,} pts.")

    # Transform all poses cleanly
    transformed_poses = []
    for p_raw, c_pos in zip(raw_poses, cam_pos_yup):
        pose_wc = np.eye(4, dtype=np.float64)
        pose_wc[:3, :3] = R_yup @ p_raw[:3, :3]
        pose_wc[:3, 3] = c_pos
        transformed_poses.append(pose_wc)

    # Select 56 input frames + 8 strictly disjoint eval frames evenly spanning all 185 images
    total_n = len(valid_imgs)
    # Pick 8 eval indices evenly spaced through interior [12 .. total_n-12]
    eval_idx_set = set(int(round(x)) for x in np.linspace(12, total_n - 13, args.n_eval))
    eval_indices = sorted(eval_idx_set)
    # Remaining pool (at least 1 index away from evals) -> pick 56 evenly spaced input frames
    avail_for_input = [i for i in range(total_n) if i not in eval_idx_set]
    pick_pos = np.linspace(0, len(avail_for_input) - 1, args.n_input)
    input_indices = sorted(set(avail_for_input[int(round(p))] for p in pick_pos))
    assert set(input_indices).isdisjoint(set(eval_indices))
    assert len(input_indices) == args.n_input and len(eval_indices) == args.n_eval

    # Save input & eval RGB frames + JSONs
    input_entries = []
    cam_positions = []
    for k, idx in enumerate(input_indices):
        im_meta = valid_imgs[idx]
        fid = f"input_{k:02d}"
        rgb_rel = f"input/{fid}_rgb.png"
        rgb = np.array(Image.open(img_dir / im_meta["name"]).convert("RGB"), dtype=np.uint8)
        Image.fromarray(rgb).save(out_dir / rgb_rel)
        pose_wc = transformed_poses[idx]
        cam_positions.append(pose_wc[:3, 3])
        input_entries.append(
            {
                "frame_id": fid,
                "source_frame": im_meta["name"],
                "rgb_path": rgb_rel,
                "gt_depth_path": None,
                "pose_wc": [[float(v) for v in row] for row in pose_wc],
                "sharpness": round(compute_sharpness(rgb), 2),
            }
        )

    eval_entries = []
    for k, idx in enumerate(eval_indices):
        im_meta = valid_imgs[idx]
        fid = f"eval_{k:02d}"
        rgb_rel = f"eval/{fid}_rgb.png"
        rgb = np.array(Image.open(img_dir / im_meta["name"]).convert("RGB"), dtype=np.uint8)
        Image.fromarray(rgb).save(out_dir / rgb_rel)
        pose_wc = transformed_poses[idx]
        eval_entries.append(
            {
                "frame_id": fid,
                "source_frame": im_meta["name"],
                "rgb_path": rgb_rel,
                "gt_depth_path": None,
                "pose_wc": [[float(v) for v in row] for row in pose_wc],
                "sharpness": round(compute_sharpness(rgb), 2),
            }
        )

    np.savez_compressed(out_dir / "gt_pointcloud.npz", points=pts_clean, colors=cols_clean)

    # Coordinate sanity verification
    verify_summary = verify_sparse_reprojection(pts_clean, cols_clean, eval_entries, out_dir, K_rgb, img_w, img_h)
    print(f"[Verify] Summary: {json.dumps(verify_summary)}")

    cam_pos_arr = np.array(cam_positions, dtype=np.float64)
    cam_travel_m = float(np.sum(np.linalg.norm(np.diff(cam_pos_arr, axis=0), axis=1)))
    b_min = pts_clean.min(axis=0)
    b_max = pts_clean.max(axis=0)
    scene_extent = (b_max - b_min).tolist()

    meta = {
        "scene_id": args.scene_id,
        "source_dataset": args.source_dataset,
        "coordinate_system": "WORLD_RIGHT_HANDED_METERS_Y_UP",
        "camera_axes": "CV_X_RIGHT_Y_DOWN_Z_FORWARD",
        "has_dense_gt_depth": False,
        "intrinsics": {
            "fx": round(float(fx), 4),
            "fy": round(float(fy), 4),
            "cx": round(float(cx), 4),
            "cy": round(float(cy), 4),
            "width": img_w,
            "height": img_h,
        },
        "num_input_frames": len(input_entries),
        "num_eval_frames": len(eval_entries),
        "camera_travel_m": round(cam_travel_m, 2),
        "scene_extent_m": [round(float(x), 2) for x in scene_extent],
        "gt_pointcloud_path": "gt_pointcloud.npz",
        "gt_pointcloud_type": "colmap_sparse_sfm",
        "gt_num_points": int(len(pts_clean)),
        "scene_bounds": {
            "min": [round(float(x), 4) for x in b_min],
            "max": [round(float(x), 4) for x in b_max],
            "center": [round(float(x), 4) for x in pts_clean.mean(axis=0)],
        },
        "sanity_verification": verify_summary,
    }

    (out_dir / "meta.json").write_text(json.dumps(meta, indent=2), encoding="utf-8")
    (out_dir / "input_frames.json").write_text(json.dumps(input_entries, indent=2), encoding="utf-8")
    (out_dir / "eval_frames.json").write_text(json.dumps(eval_entries, indent=2), encoding="utf-8")

    write_scenes_index(BENCH_ROOT)
    print(
        f"[Done] Prepared {args.scene_id} at {out_dir} in {time.perf_counter()-t0:.1f}s "
        f"(travel={cam_travel_m:.2f}m, extent={meta['scene_extent_m']})."
    )


if __name__ == "__main__":
    main()
