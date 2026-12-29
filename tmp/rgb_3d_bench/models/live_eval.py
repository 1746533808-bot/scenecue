"""Fast real-time 3D Ground-Truth Evaluator & On-Demand Virtual Camera Renderer.

Designed for sub-50ms interactive evaluation inside FastAPI (`server.py`) when
the user drags threshold, confidence, outlier-pruning, or voxel sliders in the UI.
"""

from __future__ import annotations

import threading
import time
from pathlib import Path
from typing import Any

import cv2
import numpy as np
from scipy.spatial import cKDTree

from .common import (
    CameraIntrinsics,
    _estimate_surface_spacing,
    load_rgb_only_inputs,
    load_scene_meta,
    make_support_mask_visual,
    read_rgb_image,
    render_pointcloud_to_view,
)

# Shared lazy Difix3D+ refiner across scenes so 8GB RTX 4060 never loads duplicate weights
_SHARED_DIFIX_LOCK = threading.RLock()
_SHARED_DIFIX_REFINER: Any | None = None


def _get_shared_difix_refiner() -> Any:
    global _SHARED_DIFIX_REFINER
    with _SHARED_DIFIX_LOCK:
        if _SHARED_DIFIX_REFINER is None:
            from .difix_refiner import Difix3DRefiner

            _SHARED_DIFIX_REFINER = Difix3DRefiner(device="cuda")
        return _SHARED_DIFIX_REFINER


class LiveEvaluator:
    """Cached real-time 3D evaluator & virtual view renderer."""

    def __init__(
        self,
        scene_dir: str | Path,
        outputs_dir: str | Path | None = None,
        live_gt_subsample: int = 18_000,
        scene_id: str | None = None,
    ) -> None:
        p = Path(scene_dir)
        if outputs_dir is None:
            sid = scene_id or "scene_01"
            if (p / "data" / sid).exists():
                self.scene_id = sid
                self.scene_dir = p / "data" / sid
                per_scene_out = p / "outputs" / sid
                if per_scene_out.exists() or sid != "scene_01":
                    self.outputs_dir = per_scene_out
                else:
                    self.outputs_dir = p / "outputs"
            else:
                self.scene_id = scene_id or p.name
                self.scene_dir = p
                per_scene_out = p.parent.parent / "outputs" / self.scene_id
                self.outputs_dir = per_scene_out if per_scene_out.exists() else (p.parent.parent / "outputs")
        else:
            self.scene_dir = p
            self.outputs_dir = Path(outputs_dir)
            self.scene_id = scene_id or self.scene_dir.name

        self.live_gt_subsample = int(live_gt_subsample)
        self._lock = threading.RLock()
        self._meta: dict[str, Any] = {}
        self._intrinsics: CameraIntrinsics | None = None
        self._gt_points: np.ndarray = np.zeros((0, 3), dtype=np.float32)
        self._gt_colors: np.ndarray = np.zeros((0, 3), dtype=np.uint8)
        self._gt_eval_points: np.ndarray = np.zeros((0, 3), dtype=np.float32)
        self._gt_tree: cKDTree | None = None
        self._cache: dict[str, dict[str, Any]] = {}
        self._splats_cache: dict[str, dict[str, Any]] = {}
        self._mesh_cache: dict[str, Any] = {}
        self._input_frames: list[Any] = []
        self._input_scene_extent: float = 4.0
        self.reload()

    def reload(self) -> None:
        """Reload GT point cloud, metadata, and clear cached method buffers."""
        with self._lock:
            self._cache.clear()
            self._splats_cache.clear()
            self._mesh_cache.clear()
            meta_path = self.scene_dir / "meta.json"
            if meta_path.exists():
                self._meta, self._intrinsics = load_scene_meta(self.scene_dir)
            if (self.scene_dir / "input_frames.json").exists():
                self._input_frames = load_rgb_only_inputs(self.scene_dir)
                if self._input_frames:
                    cs = np.stack([fr.pose_wc[:3, 3] for fr in self._input_frames], axis=0)
                    self._input_scene_extent = max(float(np.linalg.norm(cs.max(axis=0) - cs.min(axis=0))), 1.5)

            gt_path = self.scene_dir / "gt_pointcloud.npz"
            if gt_path.exists():
                gt = np.load(gt_path)
                self._gt_points = np.asarray(gt["points"], dtype=np.float32)
                self._gt_colors = np.asarray(gt["colors"], dtype=np.uint8)
                self._gt_tree = cKDTree(self._gt_points) if len(self._gt_points) > 0 else None

                # Deterministic subsample of GT for <30ms Completeness recomputation
                n_gt = len(self._gt_points)
                if n_gt > self.live_gt_subsample:
                    rng = np.random.default_rng(12345)
                    idx = rng.choice(n_gt, size=self.live_gt_subsample, replace=False)
                    idx.sort()
                    self._gt_eval_points = self._gt_points[idx]
                else:
                    self._gt_eval_points = self._gt_points

    def _load_method(self, method_id: str) -> dict[str, Any]:
        with self._lock:
            if method_id in self._cache:
                return self._cache[method_id]

            if method_id == "gt":
                n = len(self._gt_points)
                entry = {
                    "points": self._gt_points,
                    "colors": self._gt_colors,
                    "confidence": np.ones((n,), dtype=np.float32),
                    "gt_error_m": np.zeros((n,), dtype=np.float32),
                    "base_gt_to_pred": np.zeros((len(self._gt_eval_points),), dtype=np.float32),
                    "surface_spacing_m": _estimate_surface_spacing(self._gt_points),
                }
                self._cache[method_id] = entry
                return entry

            pc_path = self.outputs_dir / method_id / "pointcloud.npz"
            if not pc_path.exists():
                raise FileNotFoundError(f"Point cloud not found for method '{method_id}': {pc_path}")

            data = np.load(pc_path)
            points = np.asarray(data["points"], dtype=np.float32)
            colors = np.asarray(data["colors"], dtype=np.uint8)
            confidence = (
                np.asarray(data["confidence"], dtype=np.float32)
                if "confidence" in data
                else np.ones((len(points),), dtype=np.float32)
            )
            if "gt_error_m" in data:
                gt_error_m = np.asarray(data["gt_error_m"], dtype=np.float32)
            elif self._gt_tree is not None and len(points) > 0:
                gt_error_m = self._gt_tree.query(points, workers=-1)[0].astype(np.float32)
            else:
                gt_error_m = np.zeros((len(points),), dtype=np.float32)

            # Precompute unfiltered GT->Pred distance so threshold-only changes take <2ms
            if len(points) > 0 and len(self._gt_eval_points) > 0:
                base_tree = cKDTree(points)
                base_g2p = base_tree.query(self._gt_eval_points, workers=-1)[0].astype(np.float32)
            else:
                base_g2p = np.full((len(self._gt_eval_points),), np.inf, dtype=np.float32)

            entry = {
                "points": points,
                "colors": colors,
                "confidence": confidence,
                "gt_error_m": gt_error_m,
                "base_gt_to_pred": base_g2p,
                "surface_spacing_m": _estimate_surface_spacing(points),
            }
            self._cache[method_id] = entry
            return entry

    def get_pointcloud(self, method_id: str) -> dict[str, np.ndarray]:
        """Return dict with points (N,3 f32), colors (N,3 u8), confidence (N f32), gt_error_m (N f32)."""
        entry = self._load_method(method_id)
        return {
            "points": entry["points"],
            "colors": entry["colors"],
            "confidence": entry["confidence"],
            "gt_error_m": entry["gt_error_m"],
        }

    def has_mesh(self, method_id: str) -> bool:
        """Return True if a textured watertight `.scms` or `.obj` mesh exists for method_id."""
        if method_id == "gt":
            return False
        if (self.outputs_dir / method_id / "mesh.scms").exists():
            return True
        mesh_dir = self.outputs_dir / method_id / "mesh"
        if not mesh_dir.exists():
            return False
        return (mesh_dir / "scene_textured.obj").exists() or any(mesh_dir.glob("*.obj"))

    def _get_mesh_renderer(self, method_id: str) -> Any:
        with self._lock:
            if method_id in self._mesh_cache:
                return self._mesh_cache[method_id]
            from .mesh_warp import TexturedMeshWarp

            scms_path = self.outputs_dir / method_id / "mesh.scms"
            if scms_path.exists():
                renderer = TexturedMeshWarp.from_scms(scms_path)
            else:
                mesh_dir = self.outputs_dir / method_id / "mesh"
                obj_path = mesh_dir / "scene_textured.obj"
                if not obj_path.exists():
                    cands = sorted(mesh_dir.glob("*.obj"))
                    if not cands:
                        raise FileNotFoundError(f"No .scms or .obj mesh found for {method_id}")
                    obj_path = cands[0]
                renderer = TexturedMeshWarp(obj_path)
            self._mesh_cache[method_id] = renderer
            return renderer

    def has_splats(self, method_id: str) -> bool:
        """Return True if a true 3DGS `splats.npz` artifact exists for method_id."""
        if method_id == "gt":
            return False
        return (self.outputs_dir / method_id / "splats.npz").exists()

    def get_splats(self, method_id: str) -> dict[str, np.ndarray]:
        """Return dict with means, scales, quats (wxyz), colors (u8), opacities, gt_error_m."""
        with self._lock:
            if method_id in self._splats_cache:
                entry = self._splats_cache[method_id]
                out = {
                    "means": entry["means"],
                    "scales": entry["scales"],
                    "quats": entry["quats"],
                    "colors": entry["colors"],
                    "opacities": entry["opacities"],
                    "gt_error_m": entry["gt_error_m"],
                }
                if entry.get("sh_rest") is not None:
                    out["sh_rest"] = entry["sh_rest"]
                return out

            sp_path = self.outputs_dir / method_id / "splats.npz"
            if not sp_path.exists():
                raise FileNotFoundError(f"3DGS splats not found for method '{method_id}': {sp_path}")
            data = np.load(sp_path)
            means = np.asarray(data["means"], dtype=np.float32)
            scales = np.asarray(data["scales"], dtype=np.float32)
            quats = np.asarray(data["quats"], dtype=np.float32)
            colors = np.asarray(data["colors"], dtype=np.uint8)
            opacities = np.asarray(data["opacities"], dtype=np.float32)
            gt_error_m = (
                np.asarray(data["gt_error_m"], dtype=np.float32)
                if "gt_error_m" in data
                else np.zeros((len(means),), dtype=np.float32)
            )
            sh_rest = np.asarray(data["sh_rest"], dtype=np.float32) if "sh_rest" in data else None
            entry = {
                "means": means,
                "scales": scales,
                "quats": quats,
                "colors": colors,
                "opacities": opacities,
                "gt_error_m": gt_error_m,
                "sh_rest": sh_rest,
                "gpu_tensors": None,
            }
            self._splats_cache[method_id] = entry
            out = {
                "means": means,
                "scales": scales,
                "quats": quats,
                "colors": colors,
                "opacities": opacities,
                "gt_error_m": gt_error_m,
            }
            if sh_rest is not None:
                out["sh_rest"] = sh_rest
            return out

    def evaluate(
        self,
        method_id: str,
        threshold_cm: float = 5.0,
        min_confidence: float = 0.0,
        max_error_filter_cm: float | None = None,
        voxel_cm: float = 0.0,
    ) -> dict[str, Any]:
        """Recompute 3D Accuracy, Completeness, Chamfer, Precision, Recall, F-Score live (<50ms)."""
        entry = self._load_method(method_id)
        t0 = time.perf_counter()
        pts = entry["points"]
        conf = entry["confidence"]
        err_m = entry["gt_error_m"]
        total_points = int(len(pts))

        thr_m = max(1e-4, float(threshold_cm) / 100.0)
        min_c = float(min_confidence)
        max_err_m = (
            float(max_error_filter_cm) / 100.0
            if (max_error_filter_cm is not None and float(max_error_filter_cm) > 0.0)
            else None
        )
        vox_m = float(voxel_cm) / 100.0 if voxel_cm and float(voxel_cm) > 0.0 else 0.0

        # Filter mask
        unfiltered = (min_c <= 0.0) and (max_err_m is None) and (vox_m <= 0.0)
        if unfiltered:
            kept_pts = pts
            kept_err = err_m
        else:
            mask = conf >= min_c
            if max_err_m is not None:
                mask &= err_m <= max_err_m
            kept_pts = pts[mask]
            kept_err = err_m[mask]

            if vox_m > 0.0 and len(kept_pts) > 0:
                coords = np.floor(kept_pts / vox_m).astype(np.int64)
                cmin = coords.min(axis=0)
                shifted = coords - cmin
                dims = shifted.max(axis=0) + 1
                keys = shifted[:, 0] * (dims[1] * dims[2]) + shifted[:, 1] * dims[2] + shifted[:, 2]
                _, first_idx = np.unique(keys, return_index=True)
                kept_pts = kept_pts[first_idx]
                kept_err = kept_err[first_idx]

        kept_points = int(len(kept_pts))
        kept_ratio = float(kept_points / total_points) if total_points > 0 else 0.0

        hist_edges_cm = [0.0, 1.0, 2.0, 3.0, 5.0, 7.5, 10.0, 15.0, 20.0, 30.0, 50.0]

        if kept_points == 0 or len(self._gt_eval_points) == 0:
            compute_ms = (time.perf_counter() - t0) * 1000.0
            return {
                "method_id": method_id,
                "threshold_cm": float(threshold_cm),
                "min_confidence": min_c,
                "max_error_filter_cm": max_error_filter_cm,
                "voxel_cm": float(voxel_cm),
                "total_points": total_points,
                "kept_points": 0,
                "kept_ratio": 0.0,
                "accuracy_m": 0.0,
                "completeness_m": 0.0,
                "chamfer_dist_m": 0.0,
                "precision": 0.0,
                "recall": 0.0,
                "fscore": 0.0,
                "median_error_m": 0.0,
                "p90_error_m": 0.0,
                "error_hist_edges_cm": hist_edges_cm,
                "error_hist_counts": [0] * (len(hist_edges_cm) - 1),
                "compute_ms": round(compute_ms, 2),
            }

        # Accuracy & Precision from cached per-point gt_error_m (O(N) vectorized)
        acc = float(np.mean(kept_err))
        prec = float(np.mean(kept_err <= thr_m))
        med_err = float(np.median(kept_err))
        p90_err = float(np.percentile(kept_err, 90))

        # Completeness & Recall from cKDTree (instant when unfiltered, ~15-35ms when filtered)
        if unfiltered or kept_points == total_points:
            d_g2p = entry["base_gt_to_pred"]
        else:
            tree = cKDTree(kept_pts)
            d_g2p = tree.query(self._gt_eval_points, workers=-1)[0]

        comp = float(np.mean(d_g2p))
        rec = float(np.mean(d_g2p <= thr_m))
        chamfer = 0.5 * (acc + comp)
        fscore = float(2.0 * prec * rec / (prec + rec)) if (prec + rec) > 1e-12 else 0.0

        counts, _ = np.histogram(kept_err * 100.0, bins=hist_edges_cm)
        compute_ms = (time.perf_counter() - t0) * 1000.0

        return {
            "scene_id": self.scene_id,
            "method_id": method_id,
            "threshold_cm": float(threshold_cm),
            "min_confidence": min_c,
            "max_error_filter_cm": max_error_filter_cm,
            "voxel_cm": float(voxel_cm),
            "total_points": total_points,
            "kept_points": kept_points,
            "kept_ratio": round(kept_ratio, 4),
            "accuracy_m": round(acc, 5),
            "completeness_m": round(comp, 5),
            "chamfer_dist_m": round(chamfer, 5),
            "precision": round(prec, 4),
            "recall": round(rec, 4),
            "fscore": round(fscore, 4),
            "median_error_m": round(med_err, 5),
            "p90_error_m": round(p90_err, 5),
            "error_hist_edges_cm": hist_edges_cm,
            "error_hist_counts": [int(x) for x in counts.tolist()],
            "compute_ms": round(compute_ms, 2),
        }

    # Alias matching schema #7
    evaluate_live = evaluate

    def render_virtual_view(
        self,
        method_id: str,
        pose_wc: np.ndarray | list[list[float]],
        intrinsics: dict[str, Any] | CameraIntrinsics | None = None,
        width: int = 640,
        height: int = 480,
        min_confidence: float = 0.0,
        point_radius: int = 2,
        enhance_difix: bool = False,
    ) -> dict[str, Any]:
        """Render a novel virtual camera view on demand and return JPEG + mask bytes & stats.

        Automatically uses the RTX 4060 GPU 3DGS rasterizer (<20ms!) when `splats.npz` exists.
        """
        if intrinsics is None:
            intr = self._intrinsics
            if intr is None:
                intr = CameraIntrinsics(fx=525.0, fy=525.0, cx=320.0, cy=240.0, width=640, height=480)
        elif isinstance(intrinsics, dict):
            intr = CameraIntrinsics.from_dict(intrinsics)
        else:
            intr = intrinsics

        if self.has_mesh(method_id):
            mesh_renderer = self._get_mesh_renderer(method_id)
            rgb, _, obs_mask, render_ms = mesh_renderer.render(
                pose_wc=np.asarray(pose_wc, dtype=np.float64).reshape(4, 4),
                intr=intr,
                width=int(width),
                height=int(height),
            )
        elif self.has_splats(method_id):
            import torch
            from .gsplat_warp import render_splats_3dgs

            self.get_splats(method_id)
            sp_entry = self._splats_cache[method_id]
            dev = torch.device("cuda" if torch.cuda.is_available() else "cpu")
            with self._lock:
                if sp_entry["gpu_tensors"] is None:
                    sh_np = sp_entry.get("sh_rest")
                    sh_t_gpu = torch.from_numpy(sh_np).to(dev) if sh_np is not None else None
                    sh_deg = 2 if (sh_t_gpu is not None and sh_t_gpu.shape[1] >= 8) else (1 if sh_t_gpu is not None else 0)
                    sp_entry["gpu_tensors"] = (
                        torch.from_numpy(sp_entry["means"]).to(dev),
                        torch.from_numpy(sp_entry["scales"]).to(dev),
                        torch.from_numpy(sp_entry["quats"]).to(dev),
                        torch.from_numpy(sp_entry["colors"].astype(np.float32) / 255.0).to(dev),
                        torch.from_numpy(sp_entry["opacities"]).to(dev),
                        sh_t_gpu,
                        sh_deg,
                    )
                m_t, s_t, q_t, c_t, o_t, sh_t, sh_deg = sp_entry["gpu_tensors"]

            if min_confidence > 0.0:
                keep = o_t >= float(min_confidence)
                m_t, s_t, q_t, c_t, o_t = m_t[keep], s_t[keep], q_t[keep], c_t[keep], o_t[keep]
                if sh_t is not None:
                    sh_t = sh_t[keep]

            rgb, _, alpha_map, render_ms = render_splats_3dgs(
                means=m_t,
                scales=s_t,
                quats_wxyz=q_t,
                colors=c_t,
                opacities=o_t,
                pose_wc=np.asarray(pose_wc, dtype=np.float64).reshape(4, 4),
                intr=intr,
                width=int(width),
                height=int(height),
                device=dev,
                sh_rest=sh_t,
                sh_degree=sh_deg,
            )
            obs_mask = alpha_map >= 0.30
        else:
            entry = self._load_method(method_id)
            pts = entry["points"]
            cols = entry["colors"]
            conf = entry["confidence"]
            if min_confidence > 0.0:
                m = conf >= float(min_confidence)
                pts = pts[m]
                cols = cols[m]

            rgb, _, obs_mask, render_ms = render_pointcloud_to_view(
                points=pts,
                colors=cols,
                pose_wc=np.asarray(pose_wc, dtype=np.float64).reshape(4, 4),
                intr=intr,
                width=int(width),
                height=int(height),
                point_radius=int(point_radius),
                adaptive_splat=True,
                surface_spacing_m=entry.get("surface_spacing_m"),
            )

        enhance_difix_applied = False
        difix_ref_frame_id: str | None = None
        difix_time_ms = 0.0

        if enhance_difix and self._input_frames:
            try:
                from .difix_refiner import select_nearest_input_frame

                pose_arr = np.asarray(pose_wc, dtype=np.float64).reshape(4, 4)
                _, near_fr = select_nearest_input_frame(
                    pose_arr, self._input_frames, scene_extent=self._input_scene_extent
                )
                ref_rgb = read_rgb_image(near_fr.rgb_abs_path)
                with _SHARED_DIFIX_LOCK:
                    refiner = _get_shared_difix_refiner()
                    rgb, difix_time_ms = refiner.refine_rgb(rgb, ref_rgb, timestep=199)
                enhance_difix_applied = True
                difix_ref_frame_id = near_fr.frame_id
            except Exception as exc:
                print(f"[LiveEvaluator] Difix3D+ refinement fallback (raw render returned): {exc}")

        ok_rgb, enc_rgb = cv2.imencode(
            ".jpg",
            cv2.cvtColor(rgb, cv2.COLOR_RGB2BGR),
            [int(cv2.IMWRITE_JPEG_QUALITY), 92],
        )
        mask_vis = make_support_mask_visual(obs_mask)
        ok_mask, enc_mask = cv2.imencode(".png", cv2.cvtColor(mask_vis, cv2.COLOR_RGB2BGR))
        cov = float(obs_mask.mean())
        return {
            "rgb_jpeg_bytes": enc_rgb.tobytes() if ok_rgb else b"",
            "mask_png_bytes": enc_mask.tobytes() if ok_mask else b"",
            "observed_coverage": round(cov, 4),
            "unknown_ratio": round(1.0 - cov, 4),
            "render_time_ms": round(float(render_ms) + float(difix_time_ms), 2),
            "base_render_time_ms": round(float(render_ms), 2),
            "enhance_difix_applied": enhance_difix_applied,
            "difix_ref_frame_id": difix_ref_frame_id,
            "difix_time_ms": round(float(difix_time_ms), 2),
        }

    def render_virtual(
        self,
        method_id: str,
        pose_wc: np.ndarray | list[list[float]],
        width: int = 320,
        height: int = 240,
        point_radius: int = 2,
        min_confidence: float = 0.0,
    ) -> bytes:
        """Convenience wrapper returning JPEG bytes directly."""
        res = self.render_virtual_view(
            method_id=method_id,
            pose_wc=pose_wc,
            width=width,
            height=height,
            min_confidence=min_confidence,
            point_radius=point_radius,
        )
        return res["rgb_jpeg_bytes"]
