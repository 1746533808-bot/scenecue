"""Master benchmark runner for SceneCue RGB-to-3D reconstruction methods.

Runs selected (or all) methods on `data/scene_01/`, evaluates each against
real Ground-Truth 3D geometry & held-out real eval photos, and writes
standardized outputs under `outputs/<method_id>/` and `outputs/summary.json`.
"""

from __future__ import annotations

import argparse
import datetime as dt
import json
import sys
from pathlib import Path
from typing import Any

import numpy as np
import torch
from scipy.spatial import cKDTree

BENCH_ROOT = Path(__file__).resolve().parent.parent
if str(BENCH_ROOT) not in sys.path:
    sys.path.insert(0, str(BENCH_ROOT))

from models.common import (  # noqa: E402
    evaluate_and_save_method,
    load_rgbd_frames,
    load_scene_meta,
)
from models.method_arcore_sim import run_arcore_sim_depth  # noqa: E402
from models.method_brush_cleaned import run_brush_cleaned  # noqa: E402
from models.method_clean_3dgs import (  # noqa: E402
    run_clean_3dgs_geo,
    run_clean_3dgs_mcmc,
    run_clean_3dgs_sh2_exposure,
)
from models.method_depth_anything import run_depth_anything_v2_aligned  # noqa: E402
from models.method_difix3d import run_difix3d_distilled, run_difix3d_post  # noqa: E402
from models.method_difix3d_topdown import run_difix3d_wide_topdown  # noqa: E402
from models.method_fast_3dgs import run_fast_3dgs  # noqa: E402
from models.method_gt_rgbd import run_gt_rgbd  # noqa: E402
from models.method_hybrid_mvs_da2 import run_hybrid_mvs_da2_fusion  # noqa: E402
from models.method_planesweep_mvs import run_gpu_planesweep_mvs  # noqa: E402
from models.method_production_engines import run_brush_3dgs, run_openmvs_mesh  # noqa: E402
from models.method_tsdf_mesh import run_tsdf_textured_mesh  # noqa: E402


METHOD_ORDER = [
    "brush_cleaned",
    "difix3d_wide_topdown",
    "tsdf_textured_mesh",
    "brush_3dgs",
    "openmvs_mesh",
    "difix3d_distilled",
    "difix3d_post",
    "clean_3dgs_mcmc",
    "clean_3dgs_sh2_exposure",
    "clean_3dgs_geo",
    "fast_3dgs",
    "hybrid_mvs_da2_fusion",
    "depth_anything_v2_aligned",
    "gpu_planesweep_mvs",
    "arcore_sim_depth",
    "gt_rgbd",
]


def _run_single(method_id: str, scene_dir: Path, intr: Any, meta: dict[str, Any], scene_id: str) -> dict[str, Any]:
    is_outdoor = (not bool(meta.get("has_dense_gt_depth", True))) or ("outdoor" in str(meta.get("scene_type", "")).lower())
    if method_id == "brush_cleaned":
        return run_brush_cleaned(BENCH_ROOT, scene_dir, intr, scene_id=scene_id, is_outdoor=is_outdoor)
    if method_id == "difix3d_wide_topdown":
        return run_difix3d_wide_topdown(BENCH_ROOT, scene_dir, intr, scene_id=scene_id, is_outdoor=is_outdoor)
    if method_id == "tsdf_textured_mesh":
        return run_tsdf_textured_mesh(BENCH_ROOT, scene_dir, intr, scene_id=scene_id, is_outdoor=is_outdoor)
    if method_id == "brush_3dgs":
        return run_brush_3dgs(BENCH_ROOT, scene_dir, intr, scene_id=scene_id)
    if method_id == "openmvs_mesh":
        return run_openmvs_mesh(BENCH_ROOT, scene_dir, intr, scene_id=scene_id)
    if method_id == "difix3d_distilled":
        return run_difix3d_distilled(BENCH_ROOT, scene_dir, intr, scene_id=scene_id, is_outdoor=is_outdoor)
    if method_id == "difix3d_post":
        return run_difix3d_post(BENCH_ROOT, scene_dir, intr, scene_id=scene_id)
    if method_id == "clean_3dgs_geo":
        return run_clean_3dgs_geo(scene_dir, intr, is_outdoor=is_outdoor)
    if method_id == "clean_3dgs_sh2_exposure":
        return run_clean_3dgs_sh2_exposure(scene_dir, intr, is_outdoor=is_outdoor)
    if method_id == "clean_3dgs_mcmc":
        return run_clean_3dgs_mcmc(scene_dir, intr, is_outdoor=is_outdoor)
    if method_id == "fast_3dgs":
        return run_fast_3dgs(scene_dir, intr, is_outdoor=is_outdoor)
    if method_id == "gt_rgbd":
        return run_gt_rgbd(scene_dir, intr)
    if method_id == "arcore_sim_depth":
        return run_arcore_sim_depth(scene_dir, intr)
    if method_id == "depth_anything_v2_aligned":
        return run_depth_anything_v2_aligned(scene_dir, intr)
    if method_id == "gpu_planesweep_mvs":
        return run_gpu_planesweep_mvs(scene_dir, intr)
    if method_id == "hybrid_mvs_da2_fusion":
        return run_hybrid_mvs_da2_fusion(scene_dir, intr)
    raise ValueError(f"Unknown method_id: {method_id}")


def rebuild_summary(bench_root: Path, scene_id: str) -> dict[str, Any]:
    """Consolidate all existing outputs/<scene_id>/<method_id>/metrics.json into outputs/<scene_id>/summary.json."""
    out_root = bench_root / "outputs" / scene_id
    out_root.mkdir(parents=True, exist_ok=True)

    gpu_name = torch.cuda.get_device_name(0) if torch.cuda.is_available() else "CPU"
    methods_list: list[dict[str, Any]] = []

    seen: set[str] = set()
    # Keep canonical order first, then any bonus methods
    candidate_ids = list(METHOD_ORDER)
    for sub in sorted(out_root.iterdir()):
        if sub.is_dir() and (sub / "metrics.json").exists() and sub.name not in candidate_ids:
            candidate_ids.append(sub.name)

    for mid in candidate_ids:
        mpath = out_root / mid / "metrics.json"
        if mpath.exists() and mid not in seen:
            methods_list.append(json.loads(mpath.read_text(encoding="utf-8")))
            seen.add(mid)

    summary = {
        "scene_id": scene_id,
        "gpu_name": gpu_name,
        "gt_pointcloud_path": f"data/{scene_id}/gt_pointcloud.npz",
        "generated_at": dt.datetime.now(dt.timezone.utc).isoformat(),
        "methods": methods_list,
    }
    (out_root / "summary.json").write_text(json.dumps(summary, indent=2, ensure_ascii=False), encoding="utf-8")
    return summary


def main() -> None:
    parser = argparse.ArgumentParser(description="Run SceneCue RGB-to-3D benchmark.")
    parser.add_argument(
        "--methods",
        nargs="+",
        default=METHOD_ORDER,
        help="Methods to execute.",
    )
    parser.add_argument(
        "--scene",
        default="scene_01",
        help="Scene directory name under data/.",
    )
    args = parser.parse_args()

    scene_dir = BENCH_ROOT / "data" / args.scene
    meta, intr = load_scene_meta(scene_dir)
    eval_frames = load_rgbd_frames(scene_dir, split="eval")

    gt_path = scene_dir / "gt_pointcloud.npz"
    if gt_path.exists():
        gt_npz = np.load(gt_path)
        gt_points = np.asarray(gt_npz["points"], dtype=np.float32)
        gt_tree = cKDTree(gt_points) if len(gt_points) > 0 else None
    else:
        gt_points = np.zeros((0, 3), dtype=np.float32)
        gt_tree = None

    has_dense_gt_depth = bool(meta.get("has_dense_gt_depth", True))
    if has_dense_gt_depth:
        inp_check = load_rgbd_frames(scene_dir, split="input")
        if not inp_check or inp_check[0].gt_depth_abs_path is None:
            has_dense_gt_depth = False

    print(
        f"[Benchmark] Scene={args.scene} ({meta.get('source_dataset', 'unknown')}) | "
        f"GT points={len(gt_points):,} | DenseGTDepth={has_dense_gt_depth} | Eval views={len(eval_frames)} | "
        f"CUDA={torch.cuda.is_available()} ({torch.cuda.get_device_name(0) if torch.cuda.is_available() else 'CPU'})"
    )

    for mid in args.methods:
        if not has_dense_gt_depth and mid in ("gt_rgbd", "arcore_sim_depth"):
            print(f"\n=== Skipping {mid} (no dense GT depth in {args.scene}) ===", flush=True)
            continue
        print(f"\n=== Running {mid} ===", flush=True)
        res = _run_single(mid, scene_dir, intr, meta, scene_id=args.scene)
        try:
            metrics = evaluate_and_save_method(
                bench_root=BENCH_ROOT,
                scene_dir=scene_dir,
                method_id=res["method_id"],
                display_name=res["display_name"],
                display_name_zh=res["display_name_zh"],
                description=res["description"],
                category=res["category"],
                uses_gt_depth=res["uses_gt_depth"],
                points=res["points"],
                colors=res["colors"],
                confidence=res["confidence"],
                build_time_sec=res["build_time_sec"],
                peak_vram_mb=res["peak_vram_mb"],
                gt_points=gt_points,
                gt_tree=gt_tree,
                eval_frames=eval_frames,
                intr=intr,
                point_radius=int(res.get("point_radius", 2)),
                scene_id=args.scene,
                splats=res.get("splats"),
                has_dense_gt_depth=has_dense_gt_depth,
                post_refine_fn=res.get("post_refine_fn"),
                custom_render_fn=res.get("custom_render_fn"),
                extra_meta={
                    "license": res.get("license"),
                    "has_mesh": res.get("has_mesh"),
                    "has_mesh_texture": res.get("has_mesh_texture"),
                    "num_vertices": res.get("num_vertices"),
                    "num_faces": res.get("num_faces"),
                },
            )
            # Export compact SCMS v1 binary mesh (+ optional texture) during post-modeling save step
            # (keeps modeling methods strictly zero-leakage from gt_points!)
            if res.get("mesh_arrays") is not None:
                from models.mesh_warp import write_mesh_scms

                ma = res["mesh_arrays"]
                scms_out = BENCH_ROOT / "outputs" / args.scene / res["method_id"] / "mesh.scms"
                write_mesh_scms(
                    scms_out,
                    verts=ma["verts"],
                    faces=ma["faces"],
                    vcols=ma.get("vcols"),
                    normals=ma.get("normals"),
                    gt_points=gt_points,
                    has_texture=False,
                )
            elif res.get("mesh_renderer") is not None:
                out_m_dir = BENCH_ROOT / "outputs" / args.scene / res["method_id"]
                res["mesh_renderer"].export_scms(out_m_dir, gt_points=gt_points)
        finally:
            cleanup_fn = res.get("post_refiner_cleanup")
            if cleanup_fn is not None:
                cleanup_fn()
        ch_str = f"{metrics['chamfer_dist_m']*100:.2f}cm" if metrics["chamfer_dist_m"] is not None else "N/A"
        f5_str = f"{metrics['fscore_5cm']*100:.1f}%" if metrics["fscore_5cm"] is not None else "N/A"
        d_str = f"{metrics['depth_abs_rel']:.3f}" if metrics["depth_abs_rel"] is not None else "N/A"
        lp_str = f"{metrics['eval_lpips']:.3f}" if metrics.get("eval_lpips") is not None else "N/A"
        print(
            f"[{mid}] pts={metrics['num_points']:,} | time={metrics['build_time_sec']:.2f}s | "
            f"vram={metrics['peak_vram_mb']:.0f}MB | chamfer={ch_str} | "
            f"F@5cm={f5_str} | DepthAbsRel={d_str} | "
            f"PSNR={metrics['eval_psnr']:.2f}dB | SSIM={metrics['eval_ssim']:.3f} | LPIPS={lp_str} | "
            f"Cov={metrics['observed_coverage']*100:.1f}% | render={metrics['render_time_ms_per_view']:.1f}ms",
            flush=True,
        )

    summary = rebuild_summary(BENCH_ROOT, args.scene)
    print(f"\n[Benchmark] Done! Saved {len(summary['methods'])} methods to outputs/{args.scene}/summary.json.")


if __name__ == "__main__":
    main()
