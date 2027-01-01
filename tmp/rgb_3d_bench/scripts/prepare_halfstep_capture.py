"""Convert a SceneCue CaptureActivity recording (`video.mp4` + `poses.jsonl`) into
a narrow-baseline `rgb_3d_bench/data/<scene_id>/` dataset with strict train/eval split.

Implements the P0 PC-side `BaselineKeyframeSelector` from
`docs/SceneCue_窄视角渐进式建模与决策方案.md`:
  1. Reads every tracked record from `poses.jsonl` (`scenecue-video-capture-1.0`).
  2. Decodes corresponding frames from `video.mp4` and measures Laplacian sharpness.
  3. Reserves `n_eval` well-spaced sharp frames strictly for held-out evaluation.
  4. Selects `n_input` frames (default 6, range 4..8) maximizing sharpness and horizontal
     baseline coverage via farthest-point sampling on camera translation.
  5. Writes `keyframes/`, `keyframes.jsonl`, `input/`, `eval/`, `meta.json`,
     `input_frames.json`, and `eval_frames.json`.

Usage:
    python scripts/prepare_halfstep_capture.py \
        --capture-dir path/to/capture_session \
        --scene-id scene_05 \
        --n-input 6 \
        --n-eval 3
"""

from __future__ import annotations

import argparse
import json
import math
from pathlib import Path
from typing import Any

import cv2
import numpy as np


def quat_to_rot(qx: float, qy: float, qz: float, qw: float) -> np.ndarray:
    n = math.sqrt(qx * qx + qy * qy + qz * qz + qw * qw)
    if n < 1e-8:
        return np.eye(3, dtype=np.float64)
    x, y, z, w = qx / n, qy / n, qz / n, qw / n
    return np.array(
        [
            [1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w)],
            [2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w)],
            [2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y)],
        ],
        dtype=np.float64,
    )


def pose_to_matrix(pose: dict[str, Any]) -> np.ndarray:
    if "rotation" in pose and "translation" in pose:
        mat = np.eye(4, dtype=np.float64)
        mat[:3, :3] = np.array(pose["rotation"], dtype=np.float64).reshape(3, 3)
        mat[:3, 3] = np.array(pose["translation"], dtype=np.float64).reshape(3)
        return mat
    mat = np.eye(4, dtype=np.float64)
    mat[:3, :3] = quat_to_rot(
        float(pose["qx"]),
        float(pose["qy"]),
        float(pose["qz"]),
        float(pose["qw"]),
    )
    mat[:3, 3] = [float(pose["tx"]), float(pose["ty"]), float(pose["tz"])]
    return mat


def arcore_gl_to_cv(t_wc_gl: np.ndarray) -> np.ndarray:
    flip = np.diag([1.0, -1.0, -1.0, 1.0])
    return t_wc_gl @ flip


def load_pose_records(poses_path: Path) -> list[dict[str, Any]]:
    records: list[dict[str, Any]] = []
    with poses_path.open("r", encoding="utf-8") as fh:
        for line in fh:
            line = line.strip()
            if not line:
                continue
            rec = json.loads(line)
            if rec.get("tracking") != "TRACKING":
                continue
            if rec.get("pose") is None and rec.get("arCorePose") is None:
                continue
            if rec.get("pose") is not None:
                t_wc = pose_to_matrix(rec["pose"])
            else:
                t_wc = arcore_gl_to_cv(pose_to_matrix(rec["arCorePose"]))
            records.append(
                {
                    "frameIndex": int(rec["frameIndex"]),
                    "timestampNs": int(rec.get("timestampNs", 0)),
                    "videoPtsUs": int(rec.get("videoPtsUs", 0)),
                    "tracking": rec["tracking"],
                    "intrinsics": rec.get("intrinsics"),
                    "pose_wc": t_wc,
                    "position": t_wc[:3, 3].copy(),
                }
            )
    return records


def laplacian_sharpness(bgr: np.ndarray) -> float:
    gray = cv2.cvtColor(bgr, cv2.COLOR_BGR2GRAY)
    return float(cv2.Laplacian(gray, cv2.CV_64F).var())


def compute_baseline_stats(positions: list[np.ndarray]) -> dict[str, float]:
    if len(positions) < 2:
        return {"max_baseline_m": 0.0, "total_travel_m": 0.0, "horizontal_span_m": 0.0}
    pts = np.stack(positions, axis=0)
    dists = np.linalg.norm(pts[:, None, :] - pts[None, :, :], axis=-1)
    xz_dists = np.linalg.norm(pts[:, None, [0, 2]] - pts[None, :, [0, 2]], axis=-1)
    steps = np.linalg.norm(np.diff(pts, axis=0), axis=-1)
    return {
        "max_baseline_m": round(float(dists.max()), 4),
        "horizontal_span_m": round(float(xz_dists.max()), 4),
        "total_travel_m": round(float(steps.sum()), 4),
    }


def select_keyframes(
    candidates: list[dict[str, Any]],
    n_input: int,
    n_eval: int,
) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
    if not candidates:
        raise ValueError("No valid tracked frames found.")
    total_needed = min(len(candidates), n_input + n_eval)
    if total_needed < 2:
        raise ValueError(f"Need at least 2 valid frames, got {len(candidates)}.")

    # Normalize sharpness so farthest-point sampling favors sharp views on wide baselines.
    sharp_vals = np.array([c["sharpness"] for c in candidates], dtype=np.float64)
    p25 = float(np.percentile(sharp_vals, 25))
    pool = [c for c in candidates if c["sharpness"] >= p25] or candidates
    if len(pool) < total_needed:
        pool = candidates

    # First pick the sharpest frame as anchor.
    selected_idx = [int(np.argmax([c["sharpness"] for c in pool]))]
    positions = np.stack([c["position"] for c in pool], axis=0)
    max_s = max(float(max(c["sharpness"] for c in pool)), 1e-6)

    while len(selected_idx) < total_needed:
        sel_pos = positions[selected_idx]
        min_dists = np.linalg.norm(positions[:, None, :] - sel_pos[None, :, :], axis=-1).min(axis=1)
        scores = np.array(
            [
                min_dists[i] * (0.65 + 0.35 * (pool[i]["sharpness"] / max_s))
                if i not in selected_idx
                else -1.0
                for i in range(len(pool))
            ]
        )
        best = int(np.argmax(scores))
        if scores[best] < 0:
            break
        selected_idx.append(best)

    selected = sorted((pool[i] for i in selected_idx), key=lambda c: c["frameIndex"])
    # Pick eval frames evenly across the interior (strictly disjoint from input frames).
    n_eval_actual = min(n_eval, max(0, len(selected) - 2))
    eval_positions = set()
    if n_eval_actual > 0:
        linspace_idx = np.linspace(1, len(selected) - 2, num=n_eval_actual, dtype=int)
        eval_positions = set(int(i) for i in linspace_idx)

    eval_frames = [f for i, f in enumerate(selected) if i in eval_positions]
    input_frames = [f for i, f in enumerate(selected) if i not in eval_positions]
    return input_frames, eval_frames


def main() -> None:
    parser = argparse.ArgumentParser(description="Convert SceneCue half-step video+poses to rgb_3d_bench scene.")
    parser.add_argument("--capture-dir", type=Path, required=True, help="Directory with video.mp4 and poses.jsonl")
    parser.add_argument("--scene-id", type=str, default="scene_05")
    parser.add_argument("--out-root", type=Path, default=Path(__file__).resolve().parents[1] / "data")
    parser.add_argument("--n-input", type=int, default=6, help="Number of narrow-baseline input keyframes")
    parser.add_argument("--n-eval", type=int, default=3, help="Number of strictly disjoint held-out eval frames")
    parser.add_argument("--max-candidates", type=int, default=90, help="Uniformly subsample video decoding budget")
    args = parser.parse_args()

    video_path = args.capture_dir / "video.mp4"
    poses_path = args.capture_dir / "poses.jsonl"
    if not video_path.exists() or not poses_path.exists():
        raise FileNotFoundError(f"Expected video.mp4 and poses.jsonl under {args.capture_dir}")

    records = load_pose_records(poses_path)
    if len(records) < 2:
        raise ValueError(f"Not enough TRACKING pose records in {poses_path}: {len(records)}")

    if len(records) > args.max_candidates:
        pick = np.linspace(0, len(records) - 1, num=args.max_candidates, dtype=int)
        records = [records[int(i)] for i in sorted(set(int(x) for x in pick))]

    cap = cv2.VideoCapture(str(video_path))
    if not cap.isOpened():
        raise RuntimeError(f"Failed to open {video_path}")

    decoded: list[dict[str, Any]] = []
    try:
        for rec in records:
            cap.set(cv2.CAP_PROP_POS_FRAMES, rec["frameIndex"])
            ok, frame = cap.read()
            if not ok or frame is None:
                continue
            item = dict(rec)
            item["sharpness"] = round(laplacian_sharpness(frame), 2)
            item["image"] = frame
            decoded.append(item)
    finally:
        cap.release()

    input_frames, eval_frames = select_keyframes(decoded, args.n_input, args.n_eval)
    stats = compute_baseline_stats([f["position"] for f in input_frames])

    scene_dir = args.out_root / args.scene_id
    input_dir = scene_dir / "input"
    eval_dir = scene_dir / "eval"
    kf_dir = scene_dir / "keyframes"
    input_dir.mkdir(parents=True, exist_ok=True)
    eval_dir.mkdir(parents=True, exist_ok=True)
    kf_dir.mkdir(parents=True, exist_ok=True)

    input_json: list[dict[str, Any]] = []
    eval_json: list[dict[str, Any]] = []
    kf_jsonl_lines: list[str] = []

    for idx, f in enumerate(input_frames):
        name = f"input_{idx:02d}_rgb.png"
        rel = f"input/{name}"
        cv2.imwrite(str(input_dir / name), f["image"])
        cv2.imwrite(str(kf_dir / f"kf_{idx:02d}.jpg"), f["image"], [int(cv2.IMWRITE_JPEG_QUALITY), 95])
        input_json.append(
            {
                "frame_id": f"input_{idx:02d}",
                "source_frame": f"video/frame-{f['frameIndex']:06d}",
                "rgb_path": rel,
                "gt_depth_path": None,
                "pose_wc": f["pose_wc"].tolist(),
                "sharpness": f["sharpness"],
            }
        )
        kf_jsonl_lines.append(
            json.dumps(
                {
                    "frameIndex": f["frameIndex"],
                    "videoPtsUs": f["videoPtsUs"],
                    "timestampNs": f["timestampNs"],
                    "tracking": f["tracking"],
                    "sharpness": f["sharpness"],
                    "baselineM": stats["horizontal_span_m"],
                    "role": "input",
                    "pose_wc": f["pose_wc"].tolist(),
                }
            )
        )

    for idx, f in enumerate(eval_frames):
        name = f"eval_{idx:02d}_rgb.png"
        rel = f"eval/{name}"
        cv2.imwrite(str(eval_dir / name), f["image"])
        eval_json.append(
            {
                "frame_id": f"eval_{idx:02d}",
                "source_frame": f"video/frame-{f['frameIndex']:06d}",
                "rgb_path": rel,
                "gt_depth_path": None,
                "pose_wc": f["pose_wc"].tolist(),
                "sharpness": f["sharpness"],
            }
        )
        kf_jsonl_lines.append(
            json.dumps(
                {
                    "frameIndex": f["frameIndex"],
                    "videoPtsUs": f["videoPtsUs"],
                    "timestampNs": f["timestampNs"],
                    "tracking": f["tracking"],
                    "sharpness": f["sharpness"],
                    "baselineM": stats["horizontal_span_m"],
                    "role": "eval",
                    "pose_wc": f["pose_wc"].tolist(),
                }
            )
        )

    ref_intr = input_frames[0].get("intrinsics") or {}
    h, w = input_frames[0]["image"].shape[:2]
    meta = {
        "scene_id": args.scene_id,
        "source_dataset": f"SceneCue CaptureActivity ({args.capture_dir.name})",
        "coordinate_system": "WORLD_RIGHT_HANDED_METERS_Y_UP",
        "camera_axes": "CV_X_RIGHT_Y_DOWN_Z_FORWARD",
        "has_dense_gt_depth": False,
        "narrow_view": {
            "mode": "half_step",
            "observed_baseline_m": stats["max_baseline_m"],
            "horizontal_span_m": stats["horizontal_span_m"],
            "recommended_cone_lateral_m": round(min(0.60, max(0.25, stats["horizontal_span_m"] * 0.7)), 3),
            "recommended_cone_depth_m": 0.20,
            "recommended_cone_yaw_deg": 22.0,
        },
        "intrinsics": {
            "fx": ref_intr.get("fx", float(max(w, h))),
            "fy": ref_intr.get("fy", float(max(w, h))),
            "cx": ref_intr.get("cx", w * 0.5),
            "cy": ref_intr.get("cy", h * 0.5),
            "width": w,
            "height": h,
        },
        "num_input_frames": len(input_json),
        "num_eval_frames": len(eval_json),
        "camera_travel_m": stats["total_travel_m"],
    }

    (scene_dir / "meta.json").write_text(json.dumps(meta, indent=2, ensure_ascii=False), encoding="utf-8")
    (scene_dir / "input_frames.json").write_text(json.dumps(input_json, indent=2, ensure_ascii=False), encoding="utf-8")
    (scene_dir / "eval_frames.json").write_text(json.dumps(eval_json, indent=2, ensure_ascii=False), encoding="utf-8")
    (scene_dir / "keyframes.jsonl").write_text("\n".join(kf_jsonl_lines) + "\n", encoding="utf-8")

    print(
        f"[OK] {args.scene_id}: input={len(input_json)}, eval={len(eval_json)}, "
        f"max_baseline={stats['max_baseline_m']}m, horizontal_span={stats['horizontal_span_m']}m, "
        f"travel={stats['total_travel_m']}m -> {scene_dir}"
    )


if __name__ == "__main__":
    main()
