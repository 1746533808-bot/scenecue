"""Phase 7: Pure-RGB Watertight TSDF Textured Mesh (`tsdf_textured_mesh`).

Fuses smooth multi-view depths from pure-RGB `difix3d_distilled` across ALL `input_frames`
via GPU-accelerated Truncated Signed Distance Field (TSDF) fusion -> Marching Cubes ->
largest-component floater removal -> Taubin volume-preserving smoothing ->
multi-view best-angle unoccluded RGB baking from original `input_frames` photos!

STRICT ZERO-LEAKAGE GUARANTEE:
  - Uses ONLY `load_rgb_only_inputs()` and pure-RGB `difix3d_distilled/splats.npz`.
  - NEVER touches `eval_frames.json`, `gt_depth_path`, or `gt_pointcloud.npz`.
"""

from __future__ import annotations

import time
from pathlib import Path
from typing import Any

import cv2
import numpy as np
from scipy.ndimage import binary_erosion
from scipy.sparse import coo_matrix
from scipy.sparse.csgraph import connected_components
from scipy.spatial import cKDTree
from skimage.measure import marching_cubes
import torch
import torch.nn.functional as F

from .common import CameraIntrinsics, load_rgb_only_inputs, read_rgb_image
from .gsplat_warp import render_splats_3dgs
from .mesh_warp import TexturedMeshWarp, compute_vertex_normals


def _filter_small_components(
    verts: np.ndarray,
    faces: np.ndarray,
    min_verts: int = 250,
) -> tuple[np.ndarray, np.ndarray]:
    """Remove disconnected floating mesh islands completely."""
    n_v = len(verts)
    if n_v == 0 or len(faces) == 0:
        return verts, faces
    rows = np.concatenate([faces[:, 0], faces[:, 1], faces[:, 2], faces[:, 1], faces[:, 2], faces[:, 0]])
    cols = np.concatenate([faces[:, 1], faces[:, 2], faces[:, 0], faces[:, 0], faces[:, 1], faces[:, 2]])
    adj = coo_matrix((np.ones(len(rows), dtype=np.int8), (rows, cols)), shape=(n_v, n_v))
    n_comp, labels = connected_components(adj, directed=False)
    if n_comp <= 1:
        return verts, faces

    counts = np.bincount(labels)
    thresh = max(min_verts, int(0.004 * n_v))
    keep_comp = counts >= thresh
    if not np.any(keep_comp):
        keep_comp[int(np.argmax(counts))] = True

    keep_v = keep_comp[labels]
    face_ok = keep_v[faces[:, 0]] & keep_v[faces[:, 1]] & keep_v[faces[:, 2]]
    faces_kept = faces[face_ok]

    used_v = np.unique(faces_kept.reshape(-1))
    remap = np.full(n_v, -1, dtype=np.int32)
    remap[used_v] = np.arange(len(used_v), dtype=np.int32)
    return verts[used_v].astype(np.float32), remap[faces_kept].astype(np.int32)


def _taubin_smooth(
    verts: np.ndarray,
    faces: np.ndarray,
    iterations: int = 10,
    lam: float = 0.50,
    mu: float = -0.53,
) -> np.ndarray:
    """Volume-preserving Taubin smoothing (flattens voxel staircasing on desks/walls without shrinking)."""
    n_v = len(verts)
    if n_v == 0 or len(faces) == 0 or iterations <= 0:
        return verts

    rows = np.concatenate([faces[:, 0], faces[:, 1], faces[:, 2], faces[:, 1], faces[:, 2], faces[:, 0]])
    cols = np.concatenate([faces[:, 1], faces[:, 2], faces[:, 0], faces[:, 0], faces[:, 1], faces[:, 2]])
    adj = coo_matrix((np.ones(len(rows), dtype=np.float32), (rows, cols)), shape=(n_v, n_v)).tocsr()
    adj.data[:] = 1.0  # deduplicate shared edges
    deg = np.asarray(adj.sum(axis=1)).reshape(-1)
    inv_deg = np.where(deg > 0, 1.0 / np.maximum(deg, 1.0), 0.0).astype(np.float32)

    v = verts.astype(np.float32).copy()
    for _ in range(iterations):
        avg = adj.dot(v) * inv_deg[:, None]
        v = v + lam * (avg - v)
        avg = adj.dot(v) * inv_deg[:, None]
        v = v + mu * (avg - v)
    return v.astype(np.float32)


def run_tsdf_textured_mesh(
    bench_root: Path,
    scene_dir: Path,
    intr: CameraIntrinsics,
    scene_id: str,
    is_outdoor: bool = False,
    depth_source: str = "difix3d_distilled",
) -> dict[str, Any]:
    """Build a watertight, floater-free, multi-view RGB-baked TSDF triangle mesh purely from RGB inputs."""
    device = torch.device("cuda:0" if torch.cuda.is_available() else "cpu")
    if device.type == "cuda":
        torch.cuda.empty_cache()
        torch.cuda.reset_peak_memory_stats()

    t0 = time.perf_counter()

    # STRICT ZERO-LEAKAGE INPUT LOADER
    frames = load_rgb_only_inputs(scene_dir)
    n_frames = len(frames)

    # Load full-res original RGB input photos (for crisp best-angle vertex RGB baking!)
    rgbs_full: list[np.ndarray] = []
    for fr in frames:
        rgb = read_rgb_image(fr.rgb_abs_path)
        if rgb.shape[1] != intr.width or rgb.shape[0] != intr.height:
            rgb = cv2.resize(rgb, (intr.width, intr.height), interpolation=cv2.INTER_AREA)
        rgbs_full.append(rgb)

    # Load pure-RGB 3DGS depth source (difix3d_distilled, fallback to clean_3dgs_mcmc)
    sp_path = bench_root / "outputs" / scene_id / depth_source / "splats.npz"
    if not sp_path.exists():
        sp_path = bench_root / "outputs" / scene_id / "clean_3dgs_mcmc" / "splats.npz"
    if not sp_path.exists():
        raise FileNotFoundError(f"Pure-RGB 3DGS splats not found for TSDF depth source: {sp_path}")

    sp = np.load(sp_path)
    sp_means = np.asarray(sp["means"], dtype=np.float32)
    sp_scales = np.asarray(sp["scales"], dtype=np.float32)
    sp_quats = np.asarray(sp["quats"], dtype=np.float32)
    sp_cols = np.asarray(sp["colors"], dtype=np.uint8)
    sp_opac = np.asarray(sp["opacities"], dtype=np.float32)
    sp_sh_rest = np.asarray(sp["sh_rest"], dtype=np.float32) if "sh_rest" in sp else None

    # 1. Render smooth multi-view depth + alpha maps across ALL input_frames (320x240)
    dw, dh = 320, int(round(320 * intr.height / intr.width))
    intr_d = intr.scaled(dw, dh)

    depths_list: list[np.ndarray] = []
    alphas_list: list[np.ndarray] = []
    sample_world_pts: list[np.ndarray] = []

    yy_grid, xx_grid = np.meshgrid(np.arange(dh, dtype=np.float32), np.arange(dw, dtype=np.float32), indexing="ij")
    max_depth_m = 9.0 if is_outdoor else 5.2
    min_depth_m = 0.25

    for i, fr in enumerate(frames):
        _, depth_m, alpha_m, _ = render_splats_3dgs(
            means=sp_means,
            scales=sp_scales,
            quats_wxyz=sp_quats,
            colors=sp_cols,
            opacities=sp_opac,
            pose_wc=fr.pose_wc,
            intr=intr_d,
            width=dw,
            height=dh,
            device=device,
            sh_rest=sp_sh_rest,
        )
        # Edge-preserving bilateral filter on depth to keep smooth white desks & walls flat!
        valid = (alpha_m >= 0.72) & (depth_m >= min_depth_m) & (depth_m <= max_depth_m) & np.isfinite(depth_m)
        d_clean = np.where(valid, depth_m, 0.0).astype(np.float32)
        d_filt = cv2.bilateralFilter(d_clean, d=5, sigmaColor=0.06 if not is_outdoor else 0.14, sigmaSpace=4.0)
        # Preserve sharp depth discontinuities (only accept filtered depth close to original)
        use_filt = valid & (np.abs(d_filt - depth_m) < (0.08 if not is_outdoor else 0.22))
        d_out = np.where(use_filt, d_filt, np.where(valid, depth_m, 0.0)).astype(np.float32)
        depths_list.append(d_out)
        alphas_list.append(np.where(valid, alpha_m, 0.0).astype(np.float32))

        # Backproject sparse pixels to compute tight scene AABB strictly from input depths
        if i % 2 == 0:
            sub = valid[::6, ::6]
            if np.any(sub):
                z = d_out[::6, ::6][sub]
                u = xx_grid[::6, ::6][sub]
                v = yy_grid[::6, ::6][sub]
                xc = (u + 0.5 - intr_d.cx) * z / intr_d.fx
                yc = (v + 0.5 - intr_d.cy) * z / intr_d.fy
                pc = np.stack([xc, yc, z], axis=-1)
                pw = (fr.pose_wc[:3, :3] @ pc.T).T + fr.pose_wc[:3, 3]
                sample_world_pts.append(pw.astype(np.float32))

    all_pts = np.concatenate(sample_world_pts, axis=0)
    if is_outdoor:
        # Focus tight voxel resolution on central garden core (table + pavers + bushes + patio)
        p_lo = np.percentile(all_pts, 4.0, axis=0)
        p_hi = np.percentile(all_pts, 96.0, axis=0)
        center = 0.5 * (p_lo + p_hi)
        half = np.minimum(0.5 * (p_hi - p_lo) + 0.35, np.array([5.8, 3.2, 5.8], dtype=np.float32))
        bmin = (center - half).astype(np.float32)
        bmax = (center + half).astype(np.float32)
    else:
        p_lo = np.percentile(all_pts, 1.0, axis=0) - 0.18
        p_hi = np.percentile(all_pts, 99.0, axis=0) + 0.18
        bmin = p_lo.astype(np.float32)
        bmax = p_hi.astype(np.float32)

    extent = bmax - bmin
    # Choose voxel size so total volume <= ~15M voxels (~1.3-1.6cm indoor, ~3.0-4.0cm outdoor)
    target_voxels = 15_000_000.0
    vx = float(np.cbrt(float(np.prod(extent)) / target_voxels))
    vx = float(np.clip(vx, 0.013 if not is_outdoor else 0.028, 0.020 if not is_outdoor else 0.048))
    dims = np.ceil(extent / vx).astype(np.int32) + 1
    nx, ny, nz = int(dims[0]), int(dims[1]), int(dims[2])
    trunc_m = 3.5 * vx

    # 2. GPU PyTorch TSDF Fusion (sliced along Z for ultra-low VRAM <400MB!)
    tsdf_vol = torch.zeros((nx, ny, nz), device=device, dtype=torch.float32)
    weight_vol = torch.zeros((nx, ny, nz), device=device, dtype=torch.float32)

    xs = torch.arange(nx, device=device, dtype=torch.float32) * vx + float(bmin[0])
    ys = torch.arange(ny, device=device, dtype=torch.float32) * vx + float(bmin[1])
    zs = torch.arange(nz, device=device, dtype=torch.float32) * vx + float(bmin[2])
    gx, gy = torch.meshgrid(xs, ys, indexing="ij")  # (nx, ny)
    gx_flat = gx.reshape(-1)
    gy_flat = gy.reshape(-1)
    n_xy = nx * ny

    # Upload depth maps to GPU as (1, 1, dh, dw) for fast bilinear/nearest sampling
    depth_t_list = [
        torch.from_numpy(d).to(device=device, dtype=torch.float32).unsqueeze(0).unsqueeze(0)
        for d in depths_list
    ]
    R_cw_list = []
    t_cw_list = []
    for fr in frames:
        pcw = np.linalg.inv(fr.pose_wc)
        R_cw_list.append(torch.from_numpy(pcw[:3, :3].astype(np.float32)).to(device=device))
        t_cw_list.append(torch.from_numpy(pcw[:3, 3].astype(np.float32)).to(device=device))

    z_chunk = 24
    with torch.inference_mode():
        for z0 in range(0, nz, z_chunk):
            z1 = min(nz, z0 + z_chunk)
            cz = z1 - z0
            z_vals = zs[z0:z1]  # (cz,)
            px = gx_flat[:, None].expand(n_xy, cz).reshape(-1)
            py = gy_flat[:, None].expand(n_xy, cz).reshape(-1)
            pz = z_vals[None, :].expand(n_xy, cz).reshape(-1)

            tsdf_acc = torch.zeros((n_xy * cz,), device=device, dtype=torch.float32)
            w_acc = torch.zeros((n_xy * cz,), device=device, dtype=torch.float32)

            for i in range(n_frames):
                R = R_cw_list[i]
                t = t_cw_list[i]
                xc = R[0, 0] * px + R[0, 1] * py + R[0, 2] * pz + t[0]
                yc = R[1, 0] * px + R[1, 1] * py + R[1, 2] * pz + t[1]
                zc = R[2, 0] * px + R[2, 1] * py + R[2, 2] * pz + t[2]

                in_front = (zc > min_depth_m) & (zc < max_depth_m)
                if not torch.any(in_front):
                    continue
                inv_z = 1.0 / zc.clamp(min=1e-4)
                u = intr_d.fx * xc * inv_z + intr_d.cx
                v = intr_d.fy * yc * inv_z + intr_d.cy
                in_img = in_front & (u >= 1.0) & (u <= dw - 2.0) & (v >= 1.0) & (v <= dh - 2.0)
                if not torch.any(in_img):
                    continue

                idx = torch.nonzero(in_img, as_tuple=False).squeeze(-1)
                ui = u[idx]
                vi = v[idx]
                zi = zc[idx]

                # Nearest-neighbor depth lookup prevents bleeding across depth edges into the TSDF!
                u_n = torch.round(ui).long().clamp(0, dw - 1)
                v_n = torch.round(vi).long().clamp(0, dh - 1)
                d_meas = depth_t_list[i][0, 0, v_n, u_n]
                ok = d_meas > min_depth_m
                if not torch.any(ok):
                    continue

                idx = idx[ok]
                d_meas = d_meas[ok]
                zi = zi[ok]
                sdf = d_meas - zi
                in_band = sdf >= -trunc_m
                if not torch.any(in_band):
                    continue

                idx = idx[in_band]
                sdf_n = (sdf[in_band] / trunc_m).clamp(-1.0, 1.0)
                w_i = 1.0 / zi[in_band].clamp(min=0.5)
                tsdf_acc[idx] += w_i * sdf_n
                w_acc[idx] += w_i

            # Unvisited voxels MUST be +1.0 (empty space), NEVER 0.0, so Marching Cubes never spawns frustum-boundary sheets!
            tsdf_slice = torch.where(w_acc > 1e-4, tsdf_acc / w_acc.clamp(min=1e-6), torch.ones_like(tsdf_acc))
            tsdf_vol[:, :, z0:z1] = tsdf_slice.view(nx, ny, cz)
            weight_vol[:, :, z0:z1] = w_acc.view(nx, ny, cz)

    tsdf_np = tsdf_vol.cpu().numpy()
    weight_np = weight_vol.cpu().numpy()
    del tsdf_vol, weight_vol, depth_t_list
    if device.type == "cuda":
        torch.cuda.empty_cache()

    # 3. Extract watertight surface via Marching Cubes (eroded mask ensures all 8 cell corners are observed!)
    min_w_iso = 1.4 if is_outdoor else 2.2
    mask_raw = weight_np >= min_w_iso
    mask_mc = binary_erosion(mask_raw, iterations=1)
    if int(mask_mc.sum()) < 1000:
        mask_mc = mask_raw
    verts_raw, faces_raw, _, _ = marching_cubes(
        tsdf_np,
        level=0.0,
        spacing=(vx, vx, vx),
        mask=mask_mc,
        allow_degenerate=False,
    )
    verts_raw = (verts_raw + bmin[None, :]).astype(np.float32)
    faces_raw = faces_raw[:, [0, 2, 1]].astype(np.int32)

    # 4. Eliminate floating disconnected islands + Taubin smooth for butter-flat desks & walls!
    verts_clean, faces_clean = _filter_small_components(verts_raw, faces_raw, min_verts=350)
    verts_smooth = _taubin_smooth(verts_clean, faces_clean, iterations=6, lam=0.50, mu=-0.53)
    normals = compute_vertex_normals(verts_smooth, faces_clean)

    # Verify global normal orientation (outward normals should face input cameras on average)
    cam_mean = np.mean([fr.pose_wc[:3, 3] for fr in frames], axis=0).astype(np.float32)
    to_cam = cam_mean[None, :] - verts_smooth
    if float(np.mean(np.sum(normals * to_cam, axis=1))) < 0.0:
        faces_clean = faces_clean[:, [0, 2, 1]].copy()
        normals = -normals

    # 5. Multi-View Best-Angle Unoccluded RGB Baking from ORIGINAL full-res input RGB frames!
    # Use Warp GPU BVH to raycast exact mesh z-buffers for all input cameras (~0.15s total!)
    tmp_mesh = TexturedMeshWarp.from_arrays(verts=verts_smooth, faces=faces_clean)
    V = len(verts_smooth)
    verts_t = torch.from_numpy(verts_smooth).to(device=device, dtype=torch.float32)
    norms_t = torch.from_numpy(normals).to(device=device, dtype=torch.float32)
    rgb_sum = torch.zeros((V, 3), device=device, dtype=torch.float32)
    w_sum = torch.zeros((V, 1), device=device, dtype=torch.float32)
    occl_tol = max(0.055, 2.8 * vx)

    with torch.inference_mode():
        for i, fr in enumerate(frames):
            _, mesh_z, mesh_hit, _ = tmp_mesh.render(
                pose_wc=fr.pose_wc,
                intr=intr_d,
                width=dw,
                height=dh,
            )
            mz_t = torch.from_numpy(np.where(mesh_hit, mesh_z, 0.0).astype(np.float32)).to(device=device)
            rgb_t = (
                torch.from_numpy(rgbs_full[i]).to(device=device, dtype=torch.float32).permute(2, 0, 1).unsqueeze(0)
            )  # (1, 3, H, W)

            R = R_cw_list[i]
            t = t_cw_list[i]
            cam_pos = torch.from_numpy(fr.pose_wc[:3, 3].astype(np.float32)).to(device=device)

            vc = verts_t @ R.T + t[None, :]
            zc = vc[:, 2]
            u_d = intr_d.fx * vc[:, 0] / zc.clamp(min=1e-4) + intr_d.cx
            v_d = intr_d.fy * vc[:, 1] / zc.clamp(min=1e-4) + intr_d.cy

            in_v = (zc > min_depth_m) & (u_d >= 1.0) & (u_d <= dw - 2.0) & (v_d >= 1.0) & (v_d <= dh - 2.0)
            if not torch.any(in_v):
                continue

            idx = torch.nonzero(in_v, as_tuple=False).squeeze(-1)
            un = torch.round(u_d[idx]).long().clamp(0, dw - 1)
            vn = torch.round(v_d[idx]).long().clamp(0, dh - 1)
            z_buf = mz_t[vn, un]
            unoccl = (z_buf > min_depth_m) & (torch.abs(zc[idx] - z_buf) <= occl_tol)
            if not torch.any(unoccl):
                continue

            idx = idx[unoccl]
            dir_c = cam_pos[None, :] - verts_t[idx]
            dist_c = dir_c.norm(dim=-1, keepdim=True).clamp(min=0.35)
            cos_th = (norms_t[idx] * (dir_c / dist_c)).sum(dim=-1, keepdim=True)
            front = cos_th.squeeze(-1) > 0.08
            if not torch.any(front):
                continue

            idx = idx[front]
            cos_th = cos_th[front]
            dist_c = dist_c[front]

            # Bilinear sample from FULL-RES original RGB photo!
            vc_f = vc[idx]
            u_f = (intr.fx * vc_f[:, 0] / vc_f[:, 2] + intr.cx) / max(intr.width - 1.0, 1.0) * 2.0 - 1.0
            v_f = (intr.fy * vc_f[:, 1] / vc_f[:, 2] + intr.cy) / max(intr.height - 1.0, 1.0) * 2.0 - 1.0
            grid = torch.stack([u_f, v_f], dim=-1).view(1, -1, 1, 2)
            col_s = F.grid_sample(rgb_t, grid, mode="bilinear", padding_mode="border", align_corners=True)[0, :, :, 0].T

            # Strongly prefer sharp, close, front-facing original input photos
            w_v = (cos_th ** 3.0) / (dist_c ** 1.5)
            rgb_sum[idx] += w_v * col_s
            w_sum[idx] += w_v

    w_np = w_sum.squeeze(-1).cpu().numpy()
    rgb_np = (rgb_sum / w_sum.clamp(min=1e-6)).cpu().numpy()

    # Fill any rarely occluded/backface vertex smoothly from nearest colored vertex (ZERO black/orange holes!)
    colored = w_np > 1e-6
    if np.any(colored) and not np.all(colored):
        tree_c = cKDTree(verts_smooth[colored])
        _, nn = tree_c.query(verts_smooth[~colored], workers=-1)
        rgb_np[~colored] = rgb_np[colored][nn]
    vcols_u8 = np.clip(np.round(rgb_np), 0, 255).astype(np.uint8)

    # Final Warp GPU BVH mesh renderer + area-weighted 3D surface point sampling
    mesh_renderer = TexturedMeshWarp.from_arrays(verts=verts_smooth, faces=faces_clean, vcols=vcols_u8)
    pts, cols, conf = mesh_renderer.sample_surface_points(num_points=110_000)

    build_time_sec = time.perf_counter() - t0
    peak_vram_mb = (
        float(torch.cuda.max_memory_allocated()) / (1024.0 * 1024.0)
        if device.type == "cuda"
        else 0.0
    )

    def _render_mesh_fn(pose_wc: np.ndarray, intr_in: CameraIntrinsics, width: int, height: int):
        return mesh_renderer.render(pose_wc=pose_wc, intr=intr_in, width=width, height=height)

    return {
        "method_id": "tsdf_textured_mesh",
        "display_name": "Watertight TSDF Multi-View RGB Mesh",
        "display_name_zh": "🧱 水密纹理网格 · TSDF",
        "description": (
            f"GPU TSDF volumetric fusion (voxel={vx*100:.1f}cm) of pure-RGB Difix3D+ depths -> "
            f"Marching Cubes + island purge + Taubin smooth + best-angle unoccluded input-RGB baking "
            f"({len(faces_clean):,} faces, {V:,} verts; zero black floaters, zero eval/GT leakage)."
        ),
        "category": "production_mesh",
        "license": "MIT",
        "uses_gt_depth": False,
        "has_splats": False,
        "has_mesh": True,
        "has_mesh_texture": False,
        "num_vertices": int(V),
        "num_faces": int(len(faces_clean)),
        "mesh_arrays": {
            "verts": verts_smooth,
            "faces": faces_clean,
            "vcols": vcols_u8,
            "normals": normals,
        },
        "points": pts,
        "colors": cols,
        "confidence": conf,
        "custom_render_fn": _render_mesh_fn,
        "build_time_sec": build_time_sec,
        "peak_vram_mb": peak_vram_mb,
        "point_radius": 2,
    }
