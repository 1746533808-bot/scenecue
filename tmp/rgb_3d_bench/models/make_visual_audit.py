"""Generate Multi-Angle Visual Comparison Sheets (`outputs/{scene_id}/visual_audit_sheet.png`)
and compute quantitative `top_down_coverage_pct` across methods.

Renders 4 challenging camera angles side-by-side for direct human & VLM visual inspection:
  Row 1: Held-out Eval View (`eval_00`, alongside real GT photograph)
  Row 2: Steep Top-Down View (~78° pitch directly above smooth desk / garden table — exposes holes!)
  Row 3: Off-Trajectory Elevated Corner View (exposes mid-air black floaters & dirty walls!)
  Row 4: Close-Up / Low-Angle Detail View (exposes edge sharpness & texture artifacts!)
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path
from typing import Any

import cv2
import numpy as np

BENCH_ROOT = Path(__file__).resolve().parent.parent
if str(BENCH_ROOT) not in sys.path:
    sys.path.insert(0, str(BENCH_ROOT))

from models.common import load_rgbd_frames, load_scene_meta, read_rgb_image  # noqa: E402
from models.live_eval import LiveEvaluator  # noqa: E402
from models.run_benchmark import rebuild_summary  # noqa: E402


METHOD_LABELS = {
    "gt_photo": "Real GT Photo",
    "fast_3dgs": "fast_3dgs (Base)",
    "clean_3dgs_mcmc": "clean_3dgs_mcmc",
    "difix3d_distilled": "difix3d_distilled",
    "difix3d_wide_topdown": "difix3d_topdown",
    "difix3d_post": "difix3d_post (1-Step)",
    "brush_3dgs": "Brush v0.3 (Raw)",
    "brush_cleaned": "Brush Cleaned",
    "openmvs_mesh": "OpenMVS Mesh",
    "tsdf_textured_mesh": "TSDF Mesh (PureRGB)",
}


def _look_at_cv(eye: np.ndarray, target: np.ndarray, world_up: np.ndarray | None = None) -> np.ndarray:
    """Build right-handed camera-to-world 4x4 matrix in CV_X_RIGHT_Y_DOWN_Z_FORWARD axes."""
    eye = np.asarray(eye, dtype=np.float64)
    target = np.asarray(target, dtype=np.float64)
    z_cam = target - eye
    z_cam /= max(float(np.linalg.norm(z_cam)), 1e-8)

    up = np.array([0.0, 1.0, 0.0], dtype=np.float64) if world_up is None else np.asarray(world_up, dtype=np.float64)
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


def _build_audit_poses(scene_dir: Path, outputs_dir: Path, intr: Any, is_outdoor: bool) -> list[tuple[str, np.ndarray, str | None]]:
    """Construct 4 reproducible challenging camera poses for the scene."""
    eval_frames = load_rgbd_frames(scene_dir, split="eval")
    ef0 = eval_frames[0]
    ef2 = eval_frames[min(2, len(eval_frames) - 1)]

    # Estimate exact 3D desk / garden-table center from eval_00 center ray using difix3d_distilled depth
    # (or fallback to 1.8m indoor / 3.0m outdoor along eval_00 forward ray)
    p0 = ef0.pose_wc[:3, 3]
    fwd0 = ef0.pose_wc[:3, 2]
    fwd0 = fwd0 / max(float(np.linalg.norm(fwd0)), 1e-8)

    d_center = 2.6 if is_outdoor else 1.75
    sp_path = outputs_dir / "difix3d_distilled" / "splats.npz"
    if sp_path.exists():
        from models.gsplat_warp import render_splats_3dgs

        sp = np.load(sp_path)
        _, depth_m, alpha_m, _ = render_splats_3dgs(
            means=sp["means"],
            scales=sp["scales"],
            quats_wxyz=sp["quats"],
            colors=sp["colors"],
            opacities=sp["opacities"],
            pose_wc=ef0.pose_wc,
            intr=intr,
            width=320,
            height=240,
        )
        ch0, ch1 = 96, 156
        cw0, cw1 = 128, 192
        patch_d = depth_m[ch0:ch1, cw0:cw1]
        patch_a = alpha_m[ch0:ch1, cw0:cw1]
        ok = (patch_a > 0.5) & (patch_d > 0.4) & (patch_d < 8.0)
        if np.any(ok):
            d_center = float(np.median(patch_d[ok]))

    table_center = p0 + d_center * fwd0

    # Estimate exact world_up from camera Y-down axes (robust to scene tilt)
    downs = np.array([f.pose_wc[:3, 1] for f in eval_frames], dtype=np.float64)
    world_up = -downs.mean(axis=0)
    world_up /= max(float(np.linalg.norm(world_up)), 1e-8)

    # Horizontal approach direction (for natural steep top-down framing)
    horiz_to_cam = p0 - table_center
    horiz_to_cam = horiz_to_cam - float(np.dot(horiz_to_cam, world_up)) * world_up
    hn = float(np.linalg.norm(horiz_to_cam))
    horiz_dir = horiz_to_cam / hn if hn > 1e-4 else np.array([0.0, 0.0, 1.0])

    # Angle 2: Steep Top-Down (~76-80° pitch directly above smooth desk / garden table!)
    top_h = 2.15 if is_outdoor else 1.45
    top_back = 0.45 if is_outdoor else 0.32
    eye_top = table_center + world_up * top_h + horiz_dir * top_back
    pose_top = _look_at_cv(eye_top, table_center, world_up=world_up)

    # Angle 3: Off-Trajectory Elevated Corner View (exposes mid-air black floaters & dirty walls!)
    p2 = ef2.pose_wc[:3, 3]
    fwd2 = ef2.pose_wc[:3, 2]
    fwd2 = fwd2 / max(float(np.linalg.norm(fwd2)), 1e-8)
    target2 = p2 + (2.8 if is_outdoor else 1.8) * fwd2
    eye_roam = p2 - (1.4 if is_outdoor else 0.85) * fwd2 + world_up * (1.05 if is_outdoor else 0.55)
    pose_roam = _look_at_cv(eye_roam, target2, world_up=world_up)

    # Angle 4: Close-Up / Low-Angle Detail View (exposes edge sharpness & texture artifacts!)
    eye_close = table_center + (p0 - table_center) * 0.58 - world_up * (0.18 if is_outdoor else 0.10)
    pose_close = _look_at_cv(eye_close, table_center, world_up=world_up)

    return [
        ("1. Eval Held-Out (eval_00)", ef0.pose_wc, str(ef0.rgb_abs_path)),
        ("2. Steep Top-Down (Table Holes)", pose_top, None),
        ("3. Off-Traj Elevated (Floaters/Walls)", pose_roam, None),
        ("4. Close-Up / Low-Angle Detail", pose_close, None),
    ]


def build_visual_audit_sheet(
    scene_id: str,
    methods: list[str] | None = None,
    out_filename: str = "visual_audit_sheet.png",
) -> Path:
    scene_dir = BENCH_ROOT / "data" / scene_id
    outputs_dir = BENCH_ROOT / "outputs" / scene_id
    meta, intr = load_scene_meta(scene_dir)
    is_outdoor = (not bool(meta.get("has_dense_gt_depth", True))) or ("outdoor" in str(meta.get("scene_type", "")).lower())

    default_order = [
        "brush_3dgs",
        "brush_cleaned",
        "openmvs_mesh",
        "tsdf_textured_mesh",
        "difix3d_distilled",
        "difix3d_wide_topdown",
        "difix3d_post",
    ] if "v2" in out_filename else [
        "fast_3dgs",
        "clean_3dgs_mcmc",
        "difix3d_distilled",
        "difix3d_post",
        "brush_3dgs",
        "openmvs_mesh",
    ]
    cand_methods = methods if methods is not None else default_order
    active_methods = [m for m in cand_methods if (outputs_dir / m / "metrics.json").exists()]

    ev = LiveEvaluator(scene_dir=scene_dir, outputs_dir=outputs_dir)
    angles = _build_audit_poses(scene_dir, outputs_dir, intr, is_outdoor=is_outdoor)

    tile_w, tile_h = 384, 288
    pad = 8
    header_h = 36
    row_lbl_w = 210

    cols = ["gt_photo"] + active_methods
    n_cols = len(cols)
    n_rows = len(angles)

    sheet_w = row_lbl_w + n_cols * (tile_w + pad) + pad
    sheet_h = header_h + n_rows * (tile_h + pad) + pad
    canvas = np.full((sheet_h, sheet_w, 3), 18, dtype=np.uint8)

    # Column headers
    for c_idx, cid in enumerate(cols):
        x0 = row_lbl_w + pad + c_idx * (tile_w + pad)
        lbl = METHOD_LABELS.get(cid, cid)
        cv2.putText(canvas, lbl, (x0 + 6, 25), cv2.FONT_HERSHEY_SIMPLEX, 0.58, (230, 240, 255), 1, cv2.LINE_AA)

    top_down_covs: dict[str, float] = {}

    for r_idx, (row_title, pose_wc, gt_img_path) in enumerate(angles):
        y0 = header_h + pad + r_idx * (tile_h + pad)
        # Draw row title wrapped on 2 lines
        words = row_title.split(" ")
        mid = max(1, len(words) // 2)
        l1 = " ".join(words[:mid])
        l2 = " ".join(words[mid:])
        cv2.putText(canvas, l1, (10, y0 + tile_h // 2 - 8), cv2.FONT_HERSHEY_SIMPLEX, 0.48, (180, 215, 255), 1, cv2.LINE_AA)
        cv2.putText(canvas, l2, (10, y0 + tile_h // 2 + 16), cv2.FONT_HERSHEY_SIMPLEX, 0.45, (150, 175, 200), 1, cv2.LINE_AA)

        for c_idx, cid in enumerate(cols):
            x0 = row_lbl_w + pad + c_idx * (tile_w + pad)
            if cid == "gt_photo":
                if gt_img_path is not None and Path(gt_img_path).exists():
                    img = read_rgb_image(Path(gt_img_path))
                    tile = cv2.resize(img, (tile_w, tile_h), interpolation=cv2.INTER_AREA)
                else:
                    tile = np.full((tile_h, tile_w, 3), 26, dtype=np.uint8)
                    cv2.putText(
                        tile, "No Real Photo", (tile_w // 2 - 68, tile_h // 2 - 4),
                        cv2.FONT_HERSHEY_SIMPLEX, 0.58, (120, 135, 155), 1, cv2.LINE_AA,
                    )
                    cv2.putText(
                        tile, "(Off-Trajectory)", (tile_w // 2 - 70, tile_h // 2 + 22),
                        cv2.FONT_HERSHEY_SIMPLEX, 0.50, (95, 110, 130), 1, cv2.LINE_AA,
                    )
            else:
                use_difix = cid == "difix3d_post"
                render_mid = "difix3d_distilled" if use_difix else cid
                rv = ev.render_virtual_view(
                    render_mid,
                    pose_wc,
                    width=tile_w,
                    height=tile_h,
                    enhance_difix=use_difix,
                )
                bgr = cv2.imdecode(np.frombuffer(rv["rgb_jpeg_bytes"], dtype=np.uint8), cv2.IMREAD_COLOR)
                tile = cv2.cvtColor(bgr, cv2.COLOR_BGR2RGB)
                cov = float(rv["observed_coverage"])

                # On Row 2 (Steep Top-Down), compute center-60% table region coverage
                if r_idx == 1:
                    m_bgr = cv2.imdecode(np.frombuffer(rv["mask_png_bytes"], dtype=np.uint8), cv2.IMREAD_COLOR)
                    # Teal observed pixels have high G channel (>120) vs dark slate unknown (22)
                    obs = m_bgr[:, :, 1] > 100
                    y_a, y_b = int(tile_h * 0.2), int(tile_h * 0.8)
                    x_a, x_b = int(tile_w * 0.2), int(tile_w * 0.8)
                    center_cov = float(obs[y_a:y_b, x_a:x_b].mean())
                    top_down_covs[cid] = round(center_cov * 100.0, 2)
                    badge = f"Center Cov: {center_cov*100:.1f}%"
                    cv2.rectangle(tile, (6, tile_h - 28), (168, tile_h - 6), (12, 16, 24), -1)
                    col_txt = (80, 240, 180) if center_cov >= 0.95 else ((250, 200, 80) if center_cov >= 0.80 else (255, 100, 100))
                    cv2.putText(tile, badge, (12, tile_h - 11), cv2.FONT_HERSHEY_SIMPLEX, 0.46, col_txt, 1, cv2.LINE_AA)

            canvas[y0 : y0 + tile_h, x0 : x0 + tile_w] = tile

    out_path = outputs_dir / out_filename
    cv2.imwrite(str(out_path), cv2.cvtColor(canvas, cv2.COLOR_RGB2BGR))

    # Persist top_down_coverage_pct into each method's metrics.json and refresh summary.json
    for mid, pct in top_down_covs.items():
        mp = outputs_dir / mid / "metrics.json"
        if mp.exists():
            d = json.loads(mp.read_text(encoding="utf-8"))
            d["top_down_coverage_pct"] = pct
            mp.write_text(json.dumps(d, indent=2, ensure_ascii=False), encoding="utf-8")
    rebuild_summary(BENCH_ROOT, scene_id)

    print(f"[VisualAudit] Saved {out_path} ({sheet_w}x{sheet_h}) | top_down_coverage_pct={top_down_covs}")
    return out_path


def main() -> None:
    parser = argparse.ArgumentParser(description="Build 4-angle visual audit comparison sheet.")
    parser.add_argument("--scenes", nargs="+", default=["scene_03", "scene_04"])
    parser.add_argument("--out-name", default="visual_audit_sheet_v2.png")
    args = parser.parse_args()
    for sid in args.scenes:
        build_visual_audit_sheet(sid, out_filename=args.out_name)


if __name__ == "__main__":
    main()
