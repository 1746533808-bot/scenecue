"""
SceneCue RGB-to-3D Benchmark — Multi-Scene FastAPI Server.

Supports standalone scene samples (e.g. scene_01 heads, scene_02 chess) with:
  - Offline-safe Three.js WebGL studio UI at `/`
  - `GET /api/scenes`: lists all available scene samples from `data/scenes.json` (or auto-discovered)
  - `GET /api/overview?scene_id=...`: scene metadata, input/eval frames + poses, leaderboard
  - `GET /api/pointcloud/{method_id}?scene_id=...&format=binary|json`: SC3D v1 binary or JSON buffers
  - `POST /api/evaluate_live`: real-time (<100ms) 3D GT evaluation via `models/live_eval.py`
  - `POST /api/render_virtual`: on-demand virtual-camera novel-view rendering
  - `GET /api/scene_asset/{scene_id}/{rel_path}`: serves scene RGB input/eval images
  - `GET /api/eval_renders/{scene_id}/{method_id}/{frame_id}/{kind}`: eval diagnostic images
"""

from __future__ import annotations

import argparse
import base64
import importlib
import inspect
import json
import struct
import sys
import time
from pathlib import Path
from typing import Any, Optional

import numpy as np
from fastapi import FastAPI, HTTPException, Query, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, JSONResponse, Response
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel, Field

BENCH_ROOT = Path(__file__).resolve().parent
DATA_ROOT = BENCH_ROOT / "data"
OUTPUTS_ROOT = BENCH_ROOT / "outputs"
WEB_DIR = BENCH_ROOT / "web"
VENDOR_DIR = WEB_DIR / "vendor"

if str(BENCH_ROOT) not in sys.path:
    sys.path.insert(0, str(BENCH_ROOT))


# ---------------------------------------------------------------------------
# Scene Resolution Helpers
# ---------------------------------------------------------------------------

def _validate_id(val: str, name: str = "id") -> str:
    if not val or "/" in val or "\\" in val or ".." in val:
        raise HTTPException(status_code=400, detail=f"Invalid {name}: {val!r}")
    return val


def _read_json(path: Path) -> Any:
    if not path.exists():
        return None
    with path.open("r", encoding="utf-8") as f:
        return json.load(f)


def _resolve_scene_dirs(scene_id: str) -> tuple[Path, Path]:
    """Resolve (data_dir, outputs_dir) for a scene, with legacy outputs/ fallback for scene_01."""
    _validate_id(scene_id, "scene_id")
    data_dir = DATA_ROOT / scene_id

    # Prefer outputs/<scene_id>/ when it has summary.json or method subdirs
    per_scene_out = OUTPUTS_ROOT / scene_id
    if per_scene_out.exists() and (
        (per_scene_out / "summary.json").exists()
        or any((p / "pointcloud.npz").exists() for p in per_scene_out.iterdir() if p.is_dir())
    ):
        return data_dir, per_scene_out

    # Backwards-compatible fallback for legacy flat outputs/ belonging to scene_01
    if scene_id == "scene_01" and (
        (OUTPUTS_ROOT / "summary.json").exists()
        or (OUTPUTS_ROOT / "gt_rgbd" / "pointcloud.npz").exists()
    ):
        return data_dir, OUTPUTS_ROOT

    return data_dir, per_scene_out


def _list_scenes() -> list[dict[str, Any]]:
    scenes_index = _read_json(DATA_ROOT / "scenes.json")
    raw_entries: list[dict[str, Any]] = []

    if isinstance(scenes_index, dict) and isinstance(scenes_index.get("scenes"), list):
        raw_entries = list(scenes_index["scenes"])
    elif isinstance(scenes_index, list):
        raw_entries = list(scenes_index)
    elif DATA_ROOT.exists():
        for sub in sorted(DATA_ROOT.iterdir()):
            if sub.is_dir() and (sub / "meta.json").exists():
                meta = _read_json(sub / "meta.json") or {}
                raw_entries.append(
                    {
                        "scene_id": sub.name,
                        "title": f"样本 · {sub.name}",
                        "subtitle": meta.get("source_dataset", sub.name),
                        "source_dataset": meta.get("source_dataset", sub.name),
                    }
                )

    result: list[dict[str, Any]] = []
    for idx, entry in enumerate(raw_entries):
        sid = str(entry.get("scene_id") or f"scene_{idx + 1:02d}")
        data_dir, out_dir = _resolve_scene_dirs(sid)
        meta = _read_json(data_dir / "meta.json") or {}
        input_frames = _read_json(data_dir / "input_frames.json") or []
        eval_frames = _read_json(data_dir / "eval_frames.json") or []
        summary = _read_json(out_dir / "summary.json") or {}
        methods = summary.get("methods") if isinstance(summary, dict) else []
        if not methods and out_dir.exists():
            methods = [
                p.name
                for p in sorted(out_dir.iterdir())
                if p.is_dir() and (p / "metrics.json").exists()
            ]

        first_rgb = input_frames[0].get("rgb_path") if input_frames else None
        preview_url = (
            f"/api/scene_asset/{sid}/{str(first_rgb).replace(chr(92), '/').lstrip('/')}"
            if first_rgb
            else None
        )

        default_title = entry.get("title")
        if not default_title:
            if sid == "scene_01":
                default_title = "样本 1 · 桌面人像雕塑 (heads)"
            elif sid == "scene_02":
                default_title = "样本 2 · 桌面前景遮挡 (chess)"
            else:
                default_title = f"样本 {idx + 1} · {meta.get('source_dataset', sid)}"

        result.append(
            {
                "scene_id": sid,
                "title": default_title,
                "subtitle": entry.get("subtitle") or meta.get("source_dataset", ""),
                "source_dataset": entry.get("source_dataset") or meta.get("source_dataset", sid),
                "num_input": int(entry.get("num_input") or len(input_frames)),
                "num_eval": int(entry.get("num_eval") or len(eval_frames)),
                "has_dense_gt_depth": bool(entry.get("has_dense_gt_depth", meta.get("has_dense_gt_depth", True))),
                "camera_travel_m": entry.get("camera_travel_m") or meta.get("camera_travel_m"),
                "scene_extent_m": entry.get("scene_extent_m") or meta.get("scene_extent_m"),
                "scene_ready": (data_dir / "meta.json").exists() and ((data_dir / "gt_pointcloud.npz").exists() or len(input_frames) > 0),
                "has_outputs": len(methods) > 0,
                "methods_count": len(methods),
                "preview_url": preview_url,
            }
        )

    return result


# ---------------------------------------------------------------------------
# Per-Scene LiveEvaluator Manager
# ---------------------------------------------------------------------------

class _FallbackEvaluator:
    """Minimal pure-NumPy/SciPy fallback used only if models/live_eval.py cannot be loaded."""

    def __init__(self, scene_dir: Path, outputs_dir: Path):
        self.scene_dir = Path(scene_dir)
        self.outputs_dir = Path(outputs_dir)
        self._pc_cache: dict[str, tuple[float, dict[str, np.ndarray]]] = {}
        self._gt_tree = None
        self._gt_points: Optional[np.ndarray] = None
        self._gt_mtime: float = -1.0

    def reload(self) -> None:
        self._pc_cache.clear()
        self._gt_tree = None
        self._gt_points = None
        self._gt_mtime = -1.0

    def _load_gt(self) -> tuple[np.ndarray, Any]:
        from scipy.spatial import cKDTree

        gt_path = self.scene_dir / "gt_pointcloud.npz"
        if not gt_path.exists():
            raise FileNotFoundError(f"Missing {gt_path}")
        mtime = gt_path.stat().st_mtime
        if self._gt_tree is None or mtime != self._gt_mtime:
            data = np.load(gt_path)
            pts = np.asarray(data["points"], dtype=np.float32)
            self._gt_points = pts
            self._gt_tree = cKDTree(pts)
            self._gt_mtime = mtime
        return self._gt_points, self._gt_tree

    def get_pointcloud(self, method_id: str) -> dict[str, np.ndarray]:
        if method_id in ("gt", "gt_pointcloud"):
            path = self.scene_dir / "gt_pointcloud.npz"
        else:
            path = self.outputs_dir / method_id / "pointcloud.npz"
        if not path.exists():
            raise FileNotFoundError(f"Point cloud not found: {path}")
        mtime = path.stat().st_mtime
        cached = self._pc_cache.get(method_id)
        if cached and cached[0] == mtime:
            return cached[1]
        raw = np.load(path)
        points = np.asarray(raw["points"], dtype=np.float32)
        n = len(points)
        colors = (
            np.asarray(raw["colors"], dtype=np.uint8)
            if "colors" in raw
            else np.full((n, 3), 200, dtype=np.uint8)
        )
        confidence = (
            np.asarray(raw["confidence"], dtype=np.float32)
            if "confidence" in raw
            else np.ones((n,), dtype=np.float32)
        )
        gt_error_m = (
            np.asarray(raw["gt_error_m"], dtype=np.float32)
            if "gt_error_m" in raw
            else np.zeros((n,), dtype=np.float32)
        )
        result = {
            "points": points,
            "colors": colors,
            "confidence": confidence,
            "gt_error_m": gt_error_m,
        }
        self._pc_cache[method_id] = (mtime, result)
        return result

    def evaluate_live(
        self,
        method_id: str,
        threshold_cm: float = 5.0,
        min_confidence: float = 0.0,
        max_error_filter_cm: Optional[float] = None,
        voxel_cm: float = 0.0,
    ) -> dict[str, Any]:
        from scipy.spatial import cKDTree

        t0 = time.perf_counter()
        pc = self.get_pointcloud(method_id)
        gt_pts, gt_tree = self._load_gt()

        pts = pc["points"]
        conf = pc["confidence"]
        err = pc["gt_error_m"]
        total_points = int(len(pts))

        mask = conf >= float(min_confidence)
        if max_error_filter_cm is not None and max_error_filter_cm > 0:
            mask &= err <= (float(max_error_filter_cm) / 100.0)

        kept_pts = pts[mask]
        kept_err = err[mask]
        if voxel_cm and voxel_cm > 0 and len(kept_pts) > 0:
            vox = float(voxel_cm) / 100.0
            keys = np.floor(kept_pts / vox).astype(np.int64)
            _, unique_idx = np.unique(keys, axis=0, return_index=True)
            kept_pts = kept_pts[unique_idx]
            kept_err = kept_err[unique_idx]

        kept_points = int(len(kept_pts))
        tau_m = float(threshold_cm) / 100.0
        if kept_points == 0:
            return {
                "method_id": method_id,
                "threshold_cm": float(threshold_cm),
                "accuracy_m": 0.0,
                "completeness_m": 0.0,
                "chamfer_dist_m": 0.0,
                "precision": 0.0,
                "recall": 0.0,
                "fscore": 0.0,
                "median_error_m": 0.0,
                "p90_error_m": 0.0,
                "kept_points": 0,
                "total_points": total_points,
                "kept_ratio": 0.0,
                "error_hist_edges_cm": [0.0, 1.0, 2.0, 3.0, 5.0, 7.5, 10.0, 15.0, 20.0, 30.0, 50.0],
                "error_hist_counts": [0] * 10,
                "compute_ms": round((time.perf_counter() - t0) * 1000.0, 2),
            }

        if method_id in ("gt", "gt_pointcloud") or np.all(kept_err == 0):
            d_p2g, _ = gt_tree.query(kept_pts, workers=-1)
            d_p2g = np.asarray(d_p2g, dtype=np.float32)
        else:
            d_p2g = kept_err

        pred_tree = cKDTree(kept_pts)
        d_g2p, _ = pred_tree.query(gt_pts, workers=-1)
        d_g2p = np.asarray(d_g2p, dtype=np.float32)

        acc = float(np.mean(d_p2g))
        comp = float(np.mean(d_g2p))
        chamfer = 0.5 * (acc + comp)
        precision = float(np.mean(d_p2g <= tau_m))
        recall = float(np.mean(d_g2p <= tau_m))
        fscore = float(2.0 * precision * recall / (precision + recall)) if (precision + recall) > 1e-12 else 0.0
        edges_cm = [0.0, 1.0, 2.0, 3.0, 5.0, 7.5, 10.0, 15.0, 20.0, 30.0, 50.0]
        hist_counts, _ = np.histogram(d_p2g * 100.0, bins=edges_cm)

        return {
            "method_id": method_id,
            "threshold_cm": float(threshold_cm),
            "accuracy_m": acc,
            "completeness_m": comp,
            "chamfer_dist_m": chamfer,
            "precision": precision,
            "recall": recall,
            "fscore": fscore,
            "median_error_m": float(np.median(d_p2g)),
            "p90_error_m": float(np.percentile(d_p2g, 90)),
            "kept_points": kept_points,
            "total_points": total_points,
            "kept_ratio": float(kept_points / max(total_points, 1)),
            "error_hist_edges_cm": edges_cm,
            "error_hist_counts": [int(x) for x in hist_counts],
            "compute_ms": round((time.perf_counter() - t0) * 1000.0, 2),
        }


class _MultiSceneEvaluatorManager:
    """Manages per-scene LiveEvaluator instances with hot reload when live_eval.py or outputs change."""

    def __init__(self, bench_root: Path):
        self.bench_root = bench_root
        self._instances: dict[str, tuple[Path, Path, float, Any]] = {}
        self._module_mtime: float = -1.0
        self._using_model_module: bool = False

    @property
    def using_model_module(self) -> bool:
        return self._using_model_module

    def _load_cls(self) -> tuple[Any, float]:
        live_eval_file = self.bench_root / "models" / "live_eval.py"
        if not live_eval_file.exists():
            self._using_model_module = False
            return None, -1.0
        mtime = live_eval_file.stat().st_mtime
        if "models.live_eval" in sys.modules:
            if mtime != self._module_mtime:
                mod = importlib.reload(sys.modules["models.live_eval"])
                self._module_mtime = mtime
                self._instances.clear()
            else:
                mod = sys.modules["models.live_eval"]
        else:
            mod = importlib.import_module("models.live_eval")
            self._module_mtime = mtime
        self._using_model_module = True
        return getattr(mod, "LiveEvaluator"), mtime

    def get(self, scene_id: str = "scene_01") -> Any:
        data_dir, out_dir = _resolve_scene_dirs(scene_id)
        try:
            cls, mtime = self._load_cls()
        except Exception as exc:
            print(f"[server] Warning: failed to load models.live_eval ({exc}); using fallback.")
            cls, mtime = None, -1.0

        cached = self._instances.get(scene_id)
        if cached is not None:
            c_data, c_out, c_mtime, c_inst = cached
            if c_data == data_dir and c_out == out_dir and c_mtime == mtime:
                return c_inst

        if cls is not None:
            try:
                sig = inspect.signature(cls.__init__)
                if "scene_id" in sig.parameters:
                    inst = cls(data_dir, out_dir)
                else:
                    inst = cls(data_dir, out_dir)
            except Exception:
                inst = cls(self.bench_root)
        else:
            inst = _FallbackEvaluator(data_dir, out_dir)

        self._instances[scene_id] = (data_dir, out_dir, mtime, inst)
        return inst

    def reload(self) -> None:
        self._instances.clear()
        self._module_mtime = -1.0
        self.get("scene_01")


evaluator_mgr = _MultiSceneEvaluatorManager(BENCH_ROOT)
_scene_bounds_cache: dict[str, tuple[float, dict[str, Any]]] = {}


# ---------------------------------------------------------------------------
# Data & Packing Helpers
# ---------------------------------------------------------------------------

def _compute_scene_bounds(scene_id: str, data_dir: Path) -> Optional[dict[str, Any]]:
    gt_path = data_dir / "gt_pointcloud.npz"
    if gt_path.exists():
        mtime = gt_path.stat().st_mtime
        cached = _scene_bounds_cache.get(scene_id)
        if cached and cached[0] == mtime:
            return cached[1]
        raw = np.load(gt_path)
        pts = np.asarray(raw["points"], dtype=np.float32)
        if len(pts) > 0:
            bmin = np.percentile(pts, 1, axis=0)
            bmax = np.percentile(pts, 99, axis=0)
            center = 0.5 * (bmin + bmax)
            radius = float(np.linalg.norm(bmax - bmin) * 0.5)
            bounds = {
                "min": [round(float(x), 4) for x in bmin],
                "max": [round(float(x), 4) for x in bmax],
                "center": [round(float(x), 4) for x in center],
                "radius": round(max(radius, 0.25), 4),
                "num_gt_points": int(len(pts)),
            }
            _scene_bounds_cache[scene_id] = (mtime, bounds)
            return bounds

    # Fallback to meta.json scene_bounds or camera centers for outdoor scenes without GT cloud
    meta = _read_json(data_dir / "meta.json") or {}
    sb = meta.get("scene_bounds")
    if isinstance(sb, dict) and "min" in sb and "max" in sb:
        bmin = np.asarray(sb["min"], dtype=np.float32)
        bmax = np.asarray(sb["max"], dtype=np.float32)
        center = np.asarray(sb.get("center", 0.5 * (bmin + bmax)), dtype=np.float32)
        radius = float(np.linalg.norm(bmax - bmin) * 0.5)
        return {
            "min": [round(float(x), 4) for x in bmin],
            "max": [round(float(x), 4) for x in bmax],
            "center": [round(float(x), 4) for x in center],
            "radius": round(max(radius, 0.5), 4),
            "num_gt_points": 0,
        }
    return None


def _enrich_eval_frames_for_method(
    scene_id: str,
    out_dir: Path,
    method_obj: dict[str, Any],
    eval_frames: list[dict[str, Any]],
) -> dict[str, Any]:
    method_id = method_obj.get("method_id", "")
    enriched = dict(method_obj)

    if "per_eval_frame" not in enriched or not enriched["per_eval_frame"]:
        m_json = _read_json(out_dir / method_id / "metrics.json")
        if isinstance(m_json, dict) and m_json.get("per_eval_frame"):
            enriched["per_eval_frame"] = m_json["per_eval_frame"]

    eval_map = {str(f.get("frame_id")): f for f in eval_frames}
    per_eval = []
    for item in enriched.get("per_eval_frame") or []:
        row = dict(item)
        fid = str(row.get("frame_id", ""))
        row["pred_url"] = f"/api/eval_renders/{scene_id}/{method_id}/{fid}/pred"
        row["gt_url"] = f"/api/eval_renders/{scene_id}/{method_id}/{fid}/gt"
        row["mask_url"] = f"/api/eval_renders/{scene_id}/{method_id}/{fid}/mask"
        row["error_url"] = f"/api/eval_renders/{scene_id}/{method_id}/{fid}/error"
        if fid in eval_map and "rgb_path" in eval_map[fid]:
            rel = str(eval_map[fid]["rgb_path"]).replace("\\", "/").lstrip("/")
            row["source_gt_url"] = f"/api/scene_asset/{scene_id}/{rel}"
        per_eval.append(row)

    enriched["per_eval_frame"] = per_eval
    enriched["has_pointcloud"] = (out_dir / method_id / "pointcloud.npz").exists()
    enriched["has_splats"] = (out_dir / method_id / "splats.npz").exists()
    enriched["has_mesh"] = (out_dir / method_id / "mesh.scms").exists()
    enriched["has_mesh_texture"] = any(
        (out_dir / method_id / name).exists()
        for name in ("texture.jpg", "texture.png", "texture.jpeg")
    )
    return enriched


_splats_cache: dict[tuple[str, str], tuple[float, bytes, int]] = {}


def _pack_splats_binary(splat_path: Path, max_splats: int = 0) -> tuple[bytes, int]:
    """Pack splats.npz into compact SCGS v1 binary format (40B header + 48B/splat)."""
    raw = np.load(splat_path)
    means = np.ascontiguousarray(raw["means"], dtype=np.float32)
    scales = np.ascontiguousarray(raw["scales"], dtype=np.float32)
    quats = np.ascontiguousarray(raw["quats"], dtype=np.float32)
    colors = np.ascontiguousarray(raw["colors"], dtype=np.uint8)
    opacities = np.ascontiguousarray(raw["opacities"], dtype=np.float32)
    n = len(means)
    gt_err = (
        np.ascontiguousarray(raw["gt_error_m"], dtype=np.float32)
        if "gt_error_m" in raw
        else np.zeros((n,), dtype=np.float32)
    )
    sh_rest = (
        np.ascontiguousarray(raw["sh_rest"], dtype=np.float32)
        if "sh_rest" in raw and raw["sh_rest"].ndim == 3 and raw["sh_rest"].shape[0] == n and raw["sh_rest"].shape[1] >= 3
        else None
    )

    # Filter out NaN/Inf or nearly-invisible splats for clean WebGL rendering
    valid = (
        np.isfinite(means).all(axis=1)
        & np.isfinite(scales).all(axis=1)
        & np.isfinite(quats).all(axis=1)
        & np.isfinite(opacities)
        & (opacities > 0.01)
    )
    if not np.all(valid):
        means = means[valid]
        scales = scales[valid]
        quats = quats[valid]
        colors = colors[valid]
        opacities = opacities[valid]
        gt_err = gt_err[valid]
        if sh_rest is not None:
            sh_rest = sh_rest[valid]
        n = len(means)

    if max_splats > 0 and n > max_splats:
        # Keep highest-opacity splats when capping
        keep = np.argpartition(opacities, -max_splats)[-max_splats:]
        keep.sort()
        means = means[keep]
        scales = scales[keep]
        quats = quats[keep]
        colors = colors[keep]
        opacities = opacities[keep]
        gt_err = gt_err[keep]
        if sh_rest is not None:
            sh_rest = sh_rest[keep]
        n = len(means)

    # Normalize quaternions & clamp scales safely
    q_norm = np.linalg.norm(quats, axis=1, keepdims=True)
    quats = np.where(q_norm > 1e-8, quats / np.maximum(q_norm, 1e-8), np.array([1.0, 0.0, 0.0, 0.0], dtype=np.float32))
    scales = np.clip(scales, 1e-4, 5.0).astype(np.float32)
    alpha_u8 = np.clip(np.round(opacities * 255.0), 0, 255).astype(np.uint8)
    rgba = np.ascontiguousarray(np.concatenate([colors[:, :3], alpha_u8[:, None]], axis=1), dtype=np.uint8)

    if n > 0:
        bmin = means.min(axis=0)
        bmax = means.max(axis=0)
    else:
        bmin = np.zeros(3, dtype=np.float32)
        bmax = np.zeros(3, dtype=np.float32)

    flags = 1 | 2  # has_gt_error | quat_wxyz
    sh_tail = b""
    if sh_rest is not None and n > 0:
        sh_clean = np.nan_to_num(sh_rest, nan=0.0, posinf=0.0, neginf=0.0)
        # Pad or slice cleanly to 8 bands (SH degree 2)
        sh8 = np.zeros((n, 8, 3), dtype=np.float32)
        k_use = min(8, sh_clean.shape[1])
        sh8[:, :k_use, :] = sh_clean[:, :k_use, :3]
        sh_scale = float(np.percentile(np.abs(sh8), 99.8))
        if sh_scale > 1e-5:
            flags |= 4 | (8 if k_use >= 8 else 0)
            sh_q = np.clip(np.round((sh8 / sh_scale) * 127.0), -127, 127).astype(np.int16) + 128
            sh_u8 = np.ascontiguousarray(sh_q.astype(np.uint8))
            sh_tail = struct.pack("<f", sh_scale) + sh_u8.tobytes()

    header = struct.pack(
        "<4sIII6f",
        b"SCGS",
        1,
        n,
        flags,
        float(bmin[0]),
        float(bmin[1]),
        float(bmin[2]),
        float(bmax[0]),
        float(bmax[1]),
        float(bmax[2]),
    )
    payload = b"".join(
        (
            header,
            np.ascontiguousarray(means, dtype=np.float32).tobytes(),
            np.ascontiguousarray(scales, dtype=np.float32).tobytes(),
            np.ascontiguousarray(quats, dtype=np.float32).tobytes(),
            rgba.tobytes(),
            np.ascontiguousarray(gt_err, dtype=np.float32).tobytes(),
            sh_tail,
        )
    )
    return payload, n


def _pack_pointcloud_binary(pc: dict[str, np.ndarray], max_points: int = 0) -> bytes:
    pts = np.ascontiguousarray(pc["points"], dtype=np.float32)
    colors = np.ascontiguousarray(pc["colors"], dtype=np.uint8)
    gt_err = np.ascontiguousarray(pc["gt_error_m"], dtype=np.float32)
    conf = np.ascontiguousarray(pc["confidence"], dtype=np.float32)

    n = len(pts)
    if max_points > 0 and n > max_points:
        step = max(1, n // max_points)
        pts = np.ascontiguousarray(pts[::step][:max_points])
        colors = np.ascontiguousarray(colors[::step][:max_points])
        gt_err = np.ascontiguousarray(gt_err[::step][:max_points])
        conf = np.ascontiguousarray(conf[::step][:max_points])
        n = len(pts)

    if n > 0:
        bmin = pts.min(axis=0)
        bmax = pts.max(axis=0)
    else:
        bmin = np.zeros(3, dtype=np.float32)
        bmax = np.zeros(3, dtype=np.float32)

    flags = 1 | 2 | 4  # colors | gt_error_m | confidence
    header = struct.pack(
        "<4sIII6f",
        b"SC3D",
        1,
        n,
        flags,
        float(bmin[0]),
        float(bmin[1]),
        float(bmin[2]),
        float(bmax[0]),
        float(bmax[1]),
        float(bmax[2]),
    )
    pos_bytes = pts.tobytes()
    col_bytes = colors.tobytes()
    pad_len = (4 - (len(col_bytes) % 4)) % 4
    pad_bytes = b"\x00" * pad_len
    err_bytes = gt_err.tobytes()
    conf_bytes = conf.tobytes()
    return b"".join((header, pos_bytes, col_bytes, pad_bytes, err_bytes, conf_bytes))


# ---------------------------------------------------------------------------
# FastAPI App & Schemas
# ---------------------------------------------------------------------------

class LiveEvalRequest(BaseModel):
    scene_id: str = Field("scene_01", description="Scene sample ID")
    method_id: str = Field(..., description="Method ID")
    threshold_cm: float = Field(5.0, ge=0.5, le=100.0)
    min_confidence: float = Field(0.0, ge=0.0, le=1.0)
    max_error_filter_cm: Optional[float] = Field(None, ge=0.0, le=500.0)
    voxel_cm: float = Field(0.0, ge=0.0, le=50.0)


class RenderVirtualRequest(BaseModel):
    scene_id: str = Field("scene_01", description="Scene sample ID")
    method_id: str
    pose_wc: Optional[list[list[float]]] = None
    eval_frame_id: Optional[str] = None
    width: int = Field(480, ge=64, le=1280)
    height: int = Field(360, ge=64, le=960)
    point_radius: int = Field(2, ge=1, le=8)
    min_confidence: float = Field(0.0, ge=0.0, le=1.0)
    enhance_difix: bool = False
    return_raw_jpeg: bool = False


app = FastAPI(
    title="SceneCue 3D Benchmark — Multi-Scene Input/Output Workbench",
    version="2.0.0",
)

app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_methods=["*"],
    allow_headers=["*"],
)


@app.middleware("http")
async def _no_cache_dev_assets(request: Request, call_next):
    response = await call_next(request)
    path = request.url.path
    if path == "/" or path.startswith("/static/") or path.startswith("/api/"):
        response.headers["Cache-Control"] = "no-store"
    return response


@app.get("/", include_in_schema=False)
async def serve_index():
    index_path = WEB_DIR / "index.html"
    if not index_path.exists():
        raise HTTPException(status_code=404, detail="web/index.html not found")
    return FileResponse(index_path, media_type="text/html; charset=utf-8")


_FAVICON_SVG = (
    "<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 32 32'>"
    "<defs><linearGradient id='g' x1='0' y1='0' x2='1' y2='1'>"
    "<stop offset='0%' stop-color='#06b6d4'/><stop offset='100%' stop-color='#3b82f6'/>"
    "</linearGradient></defs>"
    "<rect width='32' height='32' rx='8' fill='url(#g)'/>"
    "<text x='16' y='21' text-anchor='middle' font-family='Segoe UI,Arial,sans-serif' "
    "font-weight='800' font-size='14' fill='#061018'>SC</text></svg>"
)


@app.get("/favicon.ico", include_in_schema=False)
async def serve_favicon():
    return Response(content=_FAVICON_SVG, media_type="image/svg+xml")


@app.get("/api/health")
async def api_health():
    scenes = _list_scenes()
    default_sid = scenes[0]["scene_id"] if scenes else "scene_01"
    ev = evaluator_mgr.get(default_sid)
    return {
        "status": "ok",
        "scenes_count": len(scenes),
        "scene_ids": [s["scene_id"] for s in scenes],
        "scene_ready": any(s["scene_ready"] for s in scenes),
        "outputs_ready": any(s["has_outputs"] for s in scenes),
        "methods_count": scenes[0]["methods_count"] if scenes else 0,
        "live_eval_module_loaded": evaluator_mgr.using_model_module,
        "evaluator_class": type(ev).__name__,
    }


@app.post("/api/reload")
async def api_reload():
    evaluator_mgr.reload()
    _scene_bounds_cache.clear()
    _splats_cache.clear()
    return {
        "status": "reloaded",
        "scenes": _list_scenes(),
        "live_eval_module_loaded": evaluator_mgr.using_model_module,
    }


@app.get("/api/scenes")
async def api_scenes():
    scenes = _list_scenes()
    return {
        "scenes": scenes,
        "default_scene_id": scenes[0]["scene_id"] if scenes else "scene_01",
    }


@app.get("/api/overview")
async def api_overview(scene_id: str = Query("scene_01")):
    _validate_id(scene_id, "scene_id")
    data_dir, out_dir = _resolve_scene_dirs(scene_id)
    meta = _read_json(data_dir / "meta.json")
    input_frames_raw = _read_json(data_dir / "input_frames.json") or []
    eval_frames_raw = _read_json(data_dir / "eval_frames.json") or []

    input_frames = []
    for idx, f in enumerate(input_frames_raw):
        item = dict(f)
        item["index"] = idx
        item["split"] = "input"
        rel = str(f.get("rgb_path", "")).replace("\\", "/").lstrip("/")
        item["rgb_url"] = f"/api/scene_asset/{scene_id}/{rel}" if rel else None
        input_frames.append(item)

    eval_frames = []
    for idx, f in enumerate(eval_frames_raw):
        item = dict(f)
        item["index"] = idx
        item["split"] = "eval"
        rel = str(f.get("rgb_path", "")).replace("\\", "/").lstrip("/")
        item["rgb_url"] = f"/api/scene_asset/{scene_id}/{rel}" if rel else None
        eval_frames.append(item)

    summary = _read_json(out_dir / "summary.json")
    methods_raw: list[dict[str, Any]] = []
    gpu_name = None
    generated_at = None

    if isinstance(summary, dict):
        gpu_name = summary.get("gpu_name")
        generated_at = summary.get("generated_at")
        methods_raw = summary.get("methods") or []
    elif out_dir.exists():
        for sub in sorted(out_dir.iterdir()):
            if sub.is_dir() and (sub / "metrics.json").exists():
                m = _read_json(sub / "metrics.json")
                if isinstance(m, dict):
                    methods_raw.append(m)

    methods = [_enrich_eval_frames_for_method(scene_id, out_dir, m, eval_frames) for m in methods_raw]

    underlay_mesh_id = None
    for cand in ("tsdf_textured_mesh", "openmvs_mesh"):
        if (out_dir / cand / "mesh.scms").exists():
            underlay_mesh_id = cand
            break

    return {
        "scene_id": scene_id,
        "scene_ready": meta is not None and ((data_dir / "gt_pointcloud.npz").exists() or len(input_frames) > 0),
        "has_gt_pointcloud": (data_dir / "gt_pointcloud.npz").exists(),
        "has_dense_gt_depth": bool((meta or {}).get("has_dense_gt_depth", True)),
        "underlay_mesh_method_id": underlay_mesh_id,
        "meta": meta,
        "scene_bounds": _compute_scene_bounds(scene_id, data_dir),
        "input_frames": input_frames,
        "eval_frames": eval_frames,
        "gpu_name": gpu_name,
        "generated_at": generated_at,
        "methods": methods,
        "live_eval_module_loaded": evaluator_mgr.using_model_module,
    }


@app.get("/api/mesh/{method_id}")
async def api_mesh(
    method_id: str,
    scene_id: str = Query("scene_01"),
):
    _validate_id(method_id, "method_id")
    _validate_id(scene_id, "scene_id")
    _, out_dir = _resolve_scene_dirs(scene_id)
    mesh_path = out_dir / method_id / "mesh.scms"
    if not mesh_path.exists():
        raise HTTPException(status_code=404, detail=f"Mesh not found: {mesh_path}")
    return FileResponse(
        mesh_path,
        media_type="application/octet-stream",
        headers={"X-SCMS-Version": "1"},
    )


@app.get("/api/mesh_texture/{method_id}")
async def api_mesh_texture(
    method_id: str,
    scene_id: str = Query("scene_01"),
):
    _validate_id(method_id, "method_id")
    _validate_id(scene_id, "scene_id")
    _, out_dir = _resolve_scene_dirs(scene_id)
    method_dir = out_dir / method_id
    for name, media in (
        ("texture.jpg", "image/jpeg"),
        ("texture.png", "image/png"),
        ("texture.jpeg", "image/jpeg"),
    ):
        cand = method_dir / name
        if cand.exists():
            return FileResponse(cand, media_type=media)
    raise HTTPException(status_code=404, detail=f"Mesh texture not found for {scene_id}/{method_id}")


@app.get("/api/splats/{method_id}")
async def api_splats(
    method_id: str,
    scene_id: str = Query("scene_01"),
    max_splats: int = Query(0, ge=0, le=500000),
):
    _validate_id(method_id, "method_id")
    _validate_id(scene_id, "scene_id")
    _, out_dir = _resolve_scene_dirs(scene_id)
    splat_path = out_dir / method_id / "splats.npz"
    if not splat_path.exists():
        raise HTTPException(status_code=404, detail=f"Splats not found: {splat_path}")

    mtime = splat_path.stat().st_mtime
    cache_key = (f"{scene_id}:{max_splats}", method_id)
    cached = _splats_cache.get(cache_key)
    if cached and cached[0] == mtime:
        payload, n = cached[1], cached[2]
    else:
        try:
            payload, n = _pack_splats_binary(splat_path, max_splats=max_splats)
        except Exception as exc:
            raise HTTPException(status_code=500, detail=f"Failed to pack splats: {exc}")
        _splats_cache[cache_key] = (mtime, payload, n)

    return Response(
        content=payload,
        media_type="application/octet-stream",
        headers={
            "X-Splat-Count": str(n),
            "X-SCGS-Version": "1",
        },
    )


@app.get("/api/pointcloud/{method_id}")
async def api_pointcloud(
    method_id: str,
    scene_id: str = Query("scene_01"),
    format: str = Query("binary", pattern="^(binary|json)$"),
    max_points: int = Query(0, ge=0, le=500000),
):
    _validate_id(method_id, "method_id")
    _validate_id(scene_id, "scene_id")
    ev = evaluator_mgr.get(scene_id)
    try:
        pc = ev.get_pointcloud(method_id)
    except FileNotFoundError as exc:
        raise HTTPException(status_code=404, detail=str(exc))
    except Exception as exc:
        raise HTTPException(status_code=500, detail=f"Failed to load pointcloud: {exc}")

    if format == "binary":
        payload = _pack_pointcloud_binary(pc, max_points=max_points)
        return Response(
            content=payload,
            media_type="application/octet-stream",
            headers={
                "X-Point-Count": str(len(pc["points"]) if max_points == 0 else min(len(pc["points"]), max_points)),
                "X-SC3D-Version": "1",
            },
        )

    pts = np.asarray(pc["points"], dtype=np.float32)
    cols = np.asarray(pc["colors"], dtype=np.uint8)
    errs = np.asarray(pc["gt_error_m"], dtype=np.float32)
    confs = np.asarray(pc["confidence"], dtype=np.float32)

    cap = max_points if max_points > 0 else len(pts)
    if len(pts) > cap:
        step = max(1, len(pts) // cap)
        pts = pts[::step][:cap]
        cols = cols[::step][:cap]
        errs = errs[::step][:cap]
        confs = confs[::step][:cap]

    bmin = pts.min(axis=0).tolist() if len(pts) else [0.0, 0.0, 0.0]
    bmax = pts.max(axis=0).tolist() if len(pts) else [0.0, 0.0, 0.0]
    return JSONResponse(
        {
            "scene_id": scene_id,
            "method_id": method_id,
            "num_points": int(len(pts)),
            "bbox_min": bmin,
            "bbox_max": bmax,
            "positions": np.round(pts, 4).reshape(-1).tolist(),
            "colors": cols.reshape(-1).tolist(),
            "gt_error_m": np.round(errs, 4).tolist(),
            "confidence": np.round(confs, 4).tolist(),
        }
    )


@app.post("/api/evaluate_live")
async def api_evaluate_live(req: LiveEvalRequest):
    _validate_id(req.scene_id, "scene_id")
    _validate_id(req.method_id, "method_id")
    ev = evaluator_mgr.get(req.scene_id)
    fn = getattr(ev, "evaluate_live", None) or getattr(ev, "evaluate", None)
    if fn is None:
        raise HTTPException(status_code=500, detail="LiveEvaluator has no evaluate_live method")
    try:
        res = fn(
            method_id=req.method_id,
            threshold_cm=req.threshold_cm,
            min_confidence=req.min_confidence,
            max_error_filter_cm=req.max_error_filter_cm,
            voxel_cm=req.voxel_cm,
        )
        res = dict(res)
        res["scene_id"] = req.scene_id
        return JSONResponse(res)
    except FileNotFoundError as exc:
        raise HTTPException(status_code=404, detail=str(exc))
    except Exception as exc:
        raise HTTPException(status_code=500, detail=f"Live evaluation failed: {exc}")


@app.post("/api/render_virtual")
async def api_render_virtual(req: RenderVirtualRequest):
    _validate_id(req.scene_id, "scene_id")
    _validate_id(req.method_id, "method_id")
    data_dir, _ = _resolve_scene_dirs(req.scene_id)

    pose_wc = req.pose_wc
    if pose_wc is None and req.eval_frame_id:
        eval_frames = _read_json(data_dir / "eval_frames.json") or []
        for f in eval_frames:
            if str(f.get("frame_id")) == str(req.eval_frame_id):
                pose_wc = f.get("pose_wc")
                break
    if pose_wc is None:
        raise HTTPException(status_code=400, detail="Provide pose_wc (4x4 matrix) or valid eval_frame_id")

    ev = evaluator_mgr.get(req.scene_id)
    if hasattr(ev, "render_virtual_view"):
        try:
            kwargs: dict[str, Any] = {
                "method_id": req.method_id,
                "pose_wc": pose_wc,
                "width": req.width,
                "height": req.height,
                "min_confidence": req.min_confidence,
                "point_radius": req.point_radius,
            }
            sig = inspect.signature(ev.render_virtual_view)
            if "enhance_difix" in sig.parameters:
                kwargs["enhance_difix"] = req.enhance_difix
            res = ev.render_virtual_view(**kwargs)
        except FileNotFoundError as exc:
            raise HTTPException(status_code=404, detail=str(exc))
        except Exception as exc:
            raise HTTPException(status_code=500, detail=f"Virtual render failed: {exc}")

        rgb_bytes = res["rgb_jpeg_bytes"]
        if req.return_raw_jpeg:
            return Response(content=rgb_bytes, media_type="image/jpeg")

        mask_bytes = res.get("mask_png_bytes")
        return JSONResponse(
            {
                "scene_id": req.scene_id,
                "method_id": req.method_id,
                "width": req.width,
                "height": req.height,
                "observed_coverage": res.get("observed_coverage", 0.0),
                "unknown_ratio": res.get("unknown_ratio", 1.0),
                "render_time_ms": res.get("render_time_ms", 0.0),
                "enhance_difix_applied": bool(res.get("enhance_difix_applied", False)),
                "difix_ref_frame_id": res.get("difix_ref_frame_id"),
                "difix_time_ms": res.get("difix_time_ms"),
                "image_data_url": "data:image/jpeg;base64," + base64.b64encode(rgb_bytes).decode("ascii"),
                "mask_data_url": (
                    "data:image/png;base64," + base64.b64encode(mask_bytes).decode("ascii")
                    if mask_bytes
                    else None
                ),
            }
        )

    raise HTTPException(status_code=501, detail="Virtual rendering requires models/live_eval.py")


@app.get("/api/scene_asset/{scene_id}/{rel_path:path}")
async def api_scene_asset(scene_id: str, rel_path: str):
    _validate_id(scene_id, "scene_id")
    if ".." in rel_path or rel_path.startswith("/") or "\\" in rel_path:
        raise HTTPException(status_code=400, detail="Invalid asset path")
    data_dir, _ = _resolve_scene_dirs(scene_id)
    target = (data_dir / rel_path).resolve()
    try:
        target.relative_to(data_dir.resolve())
    except ValueError:
        raise HTTPException(status_code=403, detail="Path outside scene directory")
    if not target.exists() or not target.is_file():
        raise HTTPException(status_code=404, detail=f"Asset not found: {scene_id}/{rel_path}")
    ext = target.suffix.lower()
    media = "image/png" if ext == ".png" else ("image/jpeg" if ext in (".jpg", ".jpeg") else "application/octet-stream")
    return FileResponse(target, media_type=media)


def _serve_eval_render(scene_id: str, method_id: str, frame_id: str, kind: str) -> FileResponse:
    _validate_id(scene_id, "scene_id")
    _validate_id(method_id, "method_id")
    _validate_id(frame_id, "frame_id")
    if kind not in ("pred", "gt", "mask", "error"):
        raise HTTPException(status_code=400, detail="kind must be pred, gt, mask, or error")

    data_dir, out_dir = _resolve_scene_dirs(scene_id)
    render_dir = out_dir / method_id / "eval_renders"
    for ext in (".jpg", ".png", ".jpeg"):
        cand = render_dir / f"{frame_id}_{kind}{ext}"
        if cand.exists():
            media = "image/png" if ext == ".png" else "image/jpeg"
            return FileResponse(cand, media_type=media)

    if kind == "gt":
        eval_frames = _read_json(data_dir / "eval_frames.json") or []
        for f in eval_frames:
            if str(f.get("frame_id")) == frame_id and f.get("rgb_path"):
                gt_img = data_dir / f["rgb_path"]
                if gt_img.exists():
                    media = "image/png" if gt_img.suffix.lower() == ".png" else "image/jpeg"
                    return FileResponse(gt_img, media_type=media)

    raise HTTPException(status_code=404, detail=f"Eval render not found: {scene_id}/{method_id}/{frame_id}/{kind}")


@app.get("/api/eval_renders/{scene_id}/{method_id}/{frame_id}/{kind}")
async def api_eval_render_scene(scene_id: str, method_id: str, frame_id: str, kind: str):
    return _serve_eval_render(scene_id, method_id, frame_id, kind)


@app.get("/api/eval_renders/{method_id}/{frame_id}/{kind}")
async def api_eval_render_legacy(method_id: str, frame_id: str, kind: str):
    return _serve_eval_render("scene_01", method_id, frame_id, kind)


# Static mounts
VENDOR_DIR.mkdir(parents=True, exist_ok=True)
WEB_DIR.mkdir(parents=True, exist_ok=True)
app.mount("/vendor", StaticFiles(directory=str(VENDOR_DIR)), name="vendor")
app.mount("/static", StaticFiles(directory=str(WEB_DIR)), name="static")


def main() -> None:
    import uvicorn

    parser = argparse.ArgumentParser(description="SceneCue 3D Benchmark UI Server")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8765)
    parser.add_argument("--reload", action="store_true")
    args = parser.parse_args()

    print(f"[SceneCue 3D Bench] Starting UI server at http://{args.host}:{args.port}")
    uvicorn.run(
        "server:app" if args.reload else app,
        host=args.host,
        port=args.port,
        reload=args.reload,
        log_level="info",
    )


if __name__ == "__main__":
    main()
