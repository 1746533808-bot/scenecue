"""Phase 6: Packaged Production-Grade 3D Engine Runners (`brush_3dgs`, `openmvs_mesh`).

Strictly ZERO GT-depth / eval-frame leakage:
  Both engines ingest ONLY `data/{scene_id}/export_colmap/` exported exclusively from
  `input_frames.json` with pure-RGB SIFT-triangulated sparse points.

Engines:
  1. `brush_3dgs`   — ArthurBrussee/brush v0.3.0 (Rust/WebGPU standalone Win64, Apache-2.0)
  2. `openmvs_mesh` — OpenMVS v2.4.0 (C++ MVS + Watertight Mesh + Texture Baking, AGPL-3.0)
"""

from __future__ import annotations

import shutil
import subprocess
import threading
import time
from pathlib import Path
from typing import Any

import numpy as np

from .common import CameraIntrinsics
from .gsplat_warp import C0
from .mesh_warp import TexturedMeshWarp


class _NvidiaSmiVramMonitor:
    """Poll real GPU VRAM usage via nvidia-smi while an external .exe runs."""

    def __init__(self, interval_sec: float = 0.4) -> None:
        self.interval_sec = interval_sec
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None
        self.baseline_mb: float = 0.0
        self.peak_total_mb: float = 0.0

    @staticmethod
    def _query_mb() -> float:
        try:
            out = subprocess.check_output(
                ["nvidia-smi", "--query-gpu=memory.used", "--format=csv,noheader,nounits"],
                stderr=subprocess.DEVNULL,
                text=True,
                timeout=2.0,
            ).strip()
            return float(out.splitlines()[0].strip())
        except Exception:
            return 0.0

    def start(self) -> None:
        self.baseline_mb = self._query_mb()
        self.peak_total_mb = self.baseline_mb

        def _loop() -> None:
            while not self._stop.is_set():
                cur = self._query_mb()
                if cur > self.peak_total_mb:
                    self.peak_total_mb = cur
                self._stop.wait(self.interval_sec)

        self._thread = threading.Thread(target=_loop, daemon=True)
        self._thread.start()

    def stop(self) -> float:
        self._stop.set()
        if self._thread is not None:
            self._thread.join(timeout=2.0)
        delta = max(0.0, self.peak_total_mb - self.baseline_mb)
        return delta if delta > 50.0 else self.peak_total_mb


def load_3dgs_ply(ply_path: Path, max_sh_rest_bands: int = 8) -> dict[str, np.ndarray]:
    """Parse standard binary_little_endian or ASCII 3DGS .ply by EXACT property name.

    Handles Brush v0.3.0's alphabetical property ordering (`f_dc_0..2`, `f_rest_0, f_rest_1,
    f_rest_10..`, `opacity`, `rot_0..3`, `scale_0..2`, `x, y, z`) cleanly!
    """
    ply_type_map = {
        "float": "<f4",
        "float32": "<f4",
        "double": "<f8",
        "float64": "<f8",
        "uchar": "u1",
        "uint8": "u1",
        "char": "i1",
        "int8": "i1",
        "short": "<i2",
        "int16": "<i2",
        "ushort": "<u2",
        "uint16": "<u2",
        "int": "<i4",
        "int32": "<i4",
        "uint": "<u4",
        "uint32": "<u4",
    }

    with open(ply_path, "rb") as f:
        fmt = "binary_little_endian"
        n_verts = 0
        props: list[tuple[str, str]] = []
        in_vertex = False

        while True:
            raw = f.readline()
            if not raw:
                raise ValueError(f"Invalid PLY header in {ply_path}")
            line = raw.decode("ascii", errors="ignore").strip()
            if line == "end_header":
                break
            parts = line.split()
            if not parts:
                continue
            if parts[0] == "format" and len(parts) >= 2:
                fmt = parts[1]
            elif parts[0] == "element":
                in_vertex = (len(parts) >= 3 and parts[1] == "vertex")
                if in_vertex:
                    n_verts = int(parts[2])
            elif parts[0] == "property" and in_vertex and len(parts) >= 3:
                props.append((parts[2], ply_type_map[parts[1]]))

        if n_verts <= 0 or not props:
            raise ValueError(f"Empty vertex table in PLY: {ply_path}")

        if fmt == "binary_little_endian":
            dtype = np.dtype(props)
            arr = np.fromfile(f, dtype=dtype, count=n_verts)
        elif fmt == "ascii":
            txt = np.loadtxt(f, dtype=np.float32, max_rows=n_verts)
            if txt.ndim == 1:
                txt = txt[None, :]
            dtype = np.dtype([(name, "<f4") for name, _ in props])
            arr = np.empty(n_verts, dtype=dtype)
            for idx, (name, _) in enumerate(props):
                arr[name] = txt[:, idx]
        else:
            raise ValueError(f"Unsupported PLY format '{fmt}' in {ply_path}")

    names = set(arr.dtype.names or ())
    means = np.stack([arr["x"], arr["y"], arr["z"]], axis=-1).astype(np.float32)

    # Standard 3DGS PLY stores log-scales and logit-opacity
    log_scales = np.stack([arr["scale_0"], arr["scale_1"], arr["scale_2"]], axis=-1).astype(np.float32)
    scales = np.exp(np.clip(log_scales, -10.0, 3.0)).astype(np.float32)

    quats = np.stack([arr["rot_0"], arr["rot_1"], arr["rot_2"], arr["rot_3"]], axis=-1).astype(np.float32)
    q_norm = np.linalg.norm(quats, axis=-1, keepdims=True)
    quats = quats / np.maximum(q_norm, 1e-8)

    opac_logit = arr["opacity"].astype(np.float32)
    opacities = (1.0 / (1.0 + np.exp(-np.clip(opac_logit, -20.0, 20.0)))).astype(np.float32)

    # Base DC color: rgb = 0.5 + C0 * f_dc
    f_dc = np.stack([arr["f_dc_0"], arr["f_dc_1"], arr["f_dc_2"]], axis=-1).astype(np.float32)
    rgb01 = np.clip(0.5 + C0 * f_dc, 0.0, 1.0)
    colors_u8 = np.clip(np.round(rgb01 * 255.0), 0, 255).astype(np.uint8)

    # Parse SH rest coefficients numerically (`f_rest_0`, `f_rest_1`, ..., `f_rest_{3*K-1}`)
    # Standard 3DGS PLY stores f_rest channel-major: [R_0..R_{K-1}, G_0..G_{K-1}, B_0..B_{K-1}]
    rest_indices = sorted(
        int(k.split("_")[-1]) for k in names if k.startswith("f_rest_") and k.split("_")[-1].isdigit()
    )
    sh_rest: np.ndarray | None = None
    if rest_indices and len(rest_indices) % 3 == 0:
        k_total = len(rest_indices) // 3
        rest_flat = np.stack([arr[f"f_rest_{i}"] for i in rest_indices], axis=-1).astype(np.float32)
        # (N, 3, k_total) -> (N, k_total, 3)
        sh_full = rest_flat.reshape(len(means), 3, k_total).transpose(0, 2, 1)
        k_use = min(max_sh_rest_bands, k_total)
        sh_rest = sh_full[:, :k_use, :].astype(np.float32)

    out: dict[str, np.ndarray] = {
        "means": means,
        "scales": scales,
        "quats": quats,
        "colors": colors_u8,
        "opacities": opacities,
    }
    if sh_rest is not None:
        out["sh_rest"] = sh_rest
    return out


def run_brush_3dgs(
    bench_root: Path,
    scene_dir: Path,
    intr: CameraIntrinsics,
    scene_id: str,
    total_steps: int = 15000,
    max_splats: int = 200000,
) -> dict[str, Any]:
    """Run packaged production Brush v0.3.0 (Rust/WebGPU, Apache-2.0) headless on export_colmap/."""
    brush_exe = bench_root / "tools_bin" / "brush" / "brush_app.exe"
    if not brush_exe.exists():
        raise FileNotFoundError(f"Brush binary not found: {brush_exe}")

    colmap_dir = scene_dir / "export_colmap"
    if not (colmap_dir / "sparse" / "0" / "images.txt").exists():
        raise FileNotFoundError(f"Input-only COLMAP export not found: {colmap_dir}")

    work_dir = bench_root / "outputs" / scene_id / "brush_3dgs" / "brush_work"
    work_dir.mkdir(parents=True, exist_ok=True)
    export_ply = work_dir / "export.ply"
    if export_ply.exists():
        export_ply.unlink()

    cmd = [
        str(brush_exe),
        "--total-steps", str(total_steps),
        "--max-splats", str(max_splats),
        "--sh-degree", "2",
        "--export-every", str(total_steps),
        "--export-path", str(work_dir),
        "--export-name", "export.ply",
        "--seed", "42",
        str(colmap_dir),
    ]

    vram_mon = _NvidiaSmiVramMonitor()
    vram_mon.start()
    t0 = time.perf_counter()
    proc = subprocess.run(cmd, cwd=str(work_dir), capture_output=True, text=True)
    build_time_sec = time.perf_counter() - t0
    peak_vram_mb = vram_mon.stop()

    if proc.returncode != 0 or not export_ply.exists():
        # Check if Brush appended step number to filename
        cands = sorted(work_dir.glob("*.ply"), key=lambda p: p.stat().st_mtime, reverse=True)
        if proc.returncode == 0 and cands:
            export_ply = cands[0]
        else:
            raise RuntimeError(
                f"Brush failed (rc={proc.returncode}):\nSTDOUT:\n{proc.stdout[-1500:]}\nSTDERR:\n{proc.stderr[-1500:]}"
            )

    sp = load_3dgs_ply(export_ply, max_sh_rest_bands=8)

    # Filter NaNs/infs and dead near-zero opacity splats cleanly
    valid = (
        np.all(np.isfinite(sp["means"]), axis=1)
        & np.all(np.isfinite(sp["scales"]), axis=1)
        & np.all(np.isfinite(sp["quats"]), axis=1)
        & (sp["opacities"] >= 0.01)
    )
    for k in list(sp.keys()):
        sp[k] = sp[k][valid]

    return {
        "method_id": "brush_3dgs",
        "display_name": "Brush v0.3.0 Production 3DGS (Rust/WebGPU)",
        "display_name_zh": "🏭 工业引擎 · Brush 3DGS",
        "description": f"Packaged production ArthurBrussee/brush v0.3.0 (Apache-2.0, Rust/WebGPU, {total_steps} steps, SH2, max {max_splats:,} splats) trained strictly on input-only export_colmap/ (zero eval/GT leakage).",
        "category": "production_3dgs",
        "license": "Apache-2.0",
        "uses_gt_depth": False,
        "has_splats": True,
        "points": sp["means"],
        "colors": sp["colors"],
        "confidence": sp["opacities"],
        "splats": sp,
        "build_time_sec": build_time_sec,
        "peak_vram_mb": peak_vram_mb,
        "point_radius": 2,
    }


def run_openmvs_mesh(
    bench_root: Path,
    scene_dir: Path,
    intr: CameraIntrinsics,
    scene_id: str,
) -> dict[str, Any]:
    """Run packaged production OpenMVS v2.4.0 watertight textured mesh pipeline on export_colmap/."""
    bin_dir = bench_root / "tools_bin" / "openmvs" / "vc17" / "x64" / "Release"
    iface_exe = bin_dir / "InterfaceCOLMAP.exe"
    densify_exe = bin_dir / "DensifyPointCloud.exe"
    reconstruct_exe = bin_dir / "ReconstructMesh.exe"
    texture_exe = bin_dir / "TextureMesh.exe"
    for exe in (iface_exe, densify_exe, reconstruct_exe, texture_exe):
        if not exe.exists():
            raise FileNotFoundError(f"OpenMVS binary not found: {exe}")

    colmap_dir = scene_dir / "export_colmap"
    mesh_dir = bench_root / "outputs" / scene_id / "openmvs_mesh" / "mesh"
    if mesh_dir.exists():
        shutil.rmtree(mesh_dir)
    mesh_dir.mkdir(parents=True, exist_ok=True)

    vram_mon = _NvidiaSmiVramMonitor()
    vram_mon.start()
    t0 = time.perf_counter()

    # Note: In OpenMVS v2.4.0 Win64 binary, global/local seam leveling produces black/underflowed
    # texture atlases on sparse indoor/outdoor COLMAP subsets; disabling seam leveling + outlier
    # culling gives clean, fast (~10s), faithful UV-mapped textures directly from input RGB views.
    steps = [
        (
            "InterfaceCOLMAP",
            [
                str(iface_exe),
                "-w", str(mesh_dir),
                "-i", str(colmap_dir),
                "--image-folder", str(colmap_dir / "images"),
                "-o", "scene.mvs",
            ],
        ),
        (
            "DensifyPointCloud",
            [
                str(densify_exe),
                "-w", str(mesh_dir),
                "scene.mvs",
                "--resolution-level", "1",
                "--max-resolution", "640",
                "--number-views", "4",
                "--number-views-fuse", "2",
                "-o", "scene_dense.mvs",
            ],
        ),
        (
            "ReconstructMesh",
            [
                str(reconstruct_exe),
                "-w", str(mesh_dir),
                "scene_dense.mvs",
                "--smooth", "2",
                "-o", "scene_mesh.ply",
            ],
        ),
        (
            "TextureMesh",
            [
                str(texture_exe),
                "-w", str(mesh_dir),
                "scene_dense.mvs",
                "--mesh-file", "scene_mesh.ply",
                "--export-type", "obj",
                "--decimate", "0.6",
                "--resolution-level", "0",
                "--global-seam-leveling", "0",
                "--local-seam-leveling", "0",
                "--outlier-threshold", "0",
                "-o", "scene_textured.obj",
            ],
        ),
    ]

    for stage_name, cmd in steps:
        print(f"  [OpenMVS] Running {stage_name}...", flush=True)
        proc = subprocess.run(cmd, cwd=str(mesh_dir), capture_output=True, text=True)
        if proc.returncode != 0:
            vram_mon.stop()
            raise RuntimeError(
                f"OpenMVS {stage_name} failed (rc={proc.returncode}):\nSTDOUT:\n{proc.stdout[-1500:]}\nSTDERR:\n{proc.stderr[-1500:]}"
            )

    build_time_sec = time.perf_counter() - t0
    peak_vram_mb = vram_mon.stop()

    for tmp_f in mesh_dir.glob("depth*.dmap"):
        try:
            tmp_f.unlink()
        except Exception:
            pass

    obj_path = mesh_dir / "scene_textured.obj"
    if not obj_path.exists():
        cands = sorted(mesh_dir.glob("*.obj"))
        if not cands:
            raise FileNotFoundError(f"OpenMVS TextureMesh produced no .obj in {mesh_dir}")
        obj_path = cands[0]

    # Load watertight textured mesh into NVIDIA Warp GPU BVH for ~5ms ray-traced rendering + 3D sampling
    mesh_renderer = TexturedMeshWarp(obj_path)
    pts, cols, conf = mesh_renderer.sample_surface_points(num_points=110_000)
    num_faces = int(len(mesh_renderer.faces_np))

    def _render_mesh_fn(pose_wc: np.ndarray, intr_in: CameraIntrinsics, width: int, height: int):
        return mesh_renderer.render(pose_wc=pose_wc, intr=intr_in, width=width, height=height)

    return {
        "method_id": "openmvs_mesh",
        "display_name": "OpenMVS v2.4.0 Watertight Textured Mesh",
        "display_name_zh": "🏭 工业网格 · OpenMVS",
        "description": f"Packaged production OpenMVS v2.4.0 (AGPL-3.0, Densify->ReconstructMesh->TextureMesh, {num_faces:,} faces) built strictly from input-only export_colmap/ (zero eval/GT depth).",
        "category": "production_mesh",
        "license": "AGPL-3.0",
        "uses_gt_depth": False,
        "has_splats": False,
        "has_mesh": True,
        "has_mesh_texture": bool(mesh_renderer.has_uv),
        "num_faces": num_faces,
        "mesh_renderer": mesh_renderer,
        "points": pts,
        "colors": cols,
        "confidence": conf,
        "custom_render_fn": _render_mesh_fn,
        "build_time_sec": build_time_sec,
        "peak_vram_mb": peak_vram_mb,
        "point_radius": 2,
    }
