"""Fast NVIDIA Warp CUDA Textured Triangle-Mesh Ray-Tracer & Area-Weighted Surface Sampler.

Renders OpenMVS watertight textured `.obj` + `.mtl` + texture maps at ~4-8ms per 640x480
view on RTX 4060 with exact ray-triangle hit depth and bilinear UV texture lookup,
and samples dense area-weighted colored 3D surface points for 3D GT evaluation.
"""

from __future__ import annotations

import shutil
import struct
import time
from pathlib import Path
from typing import Any

import cv2
import numpy as np
from scipy.spatial import cKDTree
import torch
import warp as wp

from .common import CameraIntrinsics
from .gsplat_warp import _ensure_warp_init


@wp.kernel
def _raycast_mesh_kernel(
    mesh_id: wp.uint64,
    width: int,
    height: int,
    fx: float,
    fy: float,
    cx: float,
    cy: float,
    R_wc: wp.mat33,
    t_wc: wp.vec3,
    face_uv_idx: wp.array(dtype=wp.vec3i),
    uvs: wp.array(dtype=wp.vec2),
    face_mat: wp.array(dtype=wp.int32),
    vert_colors: wp.array(dtype=wp.vec3),
    faces: wp.array(dtype=wp.vec3i),
    has_uv: int,
    out_hit: wp.array(dtype=wp.int32),
    out_depth: wp.array(dtype=wp.float32),
    out_u: wp.array(dtype=wp.float32),
    out_v: wp.array(dtype=wp.float32),
    out_mat: wp.array(dtype=wp.int32),
    out_vcol: wp.array(dtype=wp.vec3),
):
    pix = wp.tid()
    px = pix % width
    py = pix // width
    if py >= height:
        return

    # Camera ray in camera coords (CV: X right, Y down, Z forward)
    dx_c = (float(px) + 0.5 - cx) / fx
    dy_c = (float(py) + 0.5 - cy) / fy
    d_c = wp.vec3(dx_c, dy_c, 1.0)
    d_len = wp.length(d_c)
    d_c_unit = d_c / d_len

    d_w = R_wc * d_c_unit
    ro = t_wc

    t_hit = float(0.0)
    bary_u = float(0.0)
    bary_v = float(0.0)
    sign = float(0.0)
    nrm = wp.vec3(0.0, 0.0, 0.0)
    f_idx = int(0)

    if wp.mesh_query_ray(mesh_id, ro, d_w, 100.0, t_hit, bary_u, bary_v, sign, nrm, f_idx):
        if t_hit > 0.08:
            bary_w = 1.0 - bary_u - bary_v
            # Convert ray distance to camera Z depth: z = t_hit * d_c_unit.z
            z_cam = t_hit * d_c_unit[2]
            out_hit[pix] = 1
            out_depth[pix] = z_cam
            out_mat[pix] = face_mat[f_idx]
            if has_uv != 0:
                fuv = face_uv_idx[f_idx]
                uv0 = uvs[fuv[0]]
                uv1 = uvs[fuv[1]]
                uv2 = uvs[fuv[2]]
                uv_interp = uv0 * bary_u + uv1 * bary_v + uv2 * bary_w
                out_u[pix] = uv_interp[0]
                out_v[pix] = uv_interp[1]
            else:
                fv = faces[f_idx]
                c_interp = vert_colors[fv[0]] * bary_u + vert_colors[fv[1]] * bary_v + vert_colors[fv[2]] * bary_w
                out_vcol[pix] = c_interp
            return

    out_hit[pix] = 0
    out_depth[pix] = 0.0
    out_mat[pix] = -1


def _parse_mtl_textures(mtl_path: Path) -> dict[str, np.ndarray]:
    """Parse Wavefront .mtl file and load diffuse map_Kd RGB images."""
    mats: dict[str, np.ndarray] = {}
    if not mtl_path.exists():
        return mats
    cur_mat: str | None = None
    for raw_line in mtl_path.read_text(encoding="utf-8", errors="ignore").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        parts = line.split()
        if parts[0] == "newmtl" and len(parts) >= 2:
            cur_mat = parts[1]
        elif parts[0] == "map_Kd" and cur_mat is not None and len(parts) >= 2:
            tex_rel = " ".join(parts[1:])
            tex_path = (mtl_path.parent / tex_rel).resolve()
            if tex_path.exists():
                bgr = cv2.imread(str(tex_path), cv2.IMREAD_COLOR)
                if bgr is not None:
                    mats[cur_mat] = cv2.cvtColor(bgr, cv2.COLOR_BGR2RGB)
    return mats


class TexturedMeshWarp:
    """GPU BVH ray-traced Wavefront OBJ mesh with UV texture atlases."""

    def __init__(self, obj_path: str | Path) -> None:
        _ensure_warp_init()
        self.obj_path = Path(obj_path)
        if not self.obj_path.exists():
            raise FileNotFoundError(f"OBJ mesh not found: {self.obj_path}")

        verts: list[tuple[float, float, float]] = []
        vcols: list[tuple[float, float, float]] = []
        uvs_list: list[tuple[float, float]] = []
        faces: list[tuple[int, int, int]] = []
        face_uvs: list[tuple[int, int, int]] = []
        face_mats: list[int] = []

        mat_name_to_id: dict[str, int] = {}
        textures_by_id: list[np.ndarray] = []
        mtl_textures: dict[str, np.ndarray] = {}
        cur_mat_id = -1

        for raw_line in self.obj_path.read_text(encoding="utf-8", errors="ignore").splitlines():
            line = raw_line.strip()
            if not line or line.startswith("#"):
                continue
            if line.startswith("mtllib "):
                mtl_name = line[7:].strip()
                mtl_textures.update(_parse_mtl_textures(self.obj_path.parent / mtl_name))
            elif line.startswith("usemtl "):
                mname = line[7:].strip()
                if mname not in mat_name_to_id:
                    if mname in mtl_textures:
                        mat_name_to_id[mname] = len(textures_by_id)
                        textures_by_id.append(mtl_textures[mname])
                    else:
                        mat_name_to_id[mname] = -1
                cur_mat_id = mat_name_to_id[mname]
            elif line.startswith("v "):
                p = line.split()
                verts.append((float(p[1]), float(p[2]), float(p[3])))
                if len(p) >= 7:
                    c0, c1, c2 = float(p[4]), float(p[5]), float(p[6])
                    if max(c0, c1, c2) > 1.5:
                        c0, c1, c2 = c0 / 255.0, c1 / 255.0, c2 / 255.0
                    vcols.append((c0, c1, c2))
                else:
                    vcols.append((0.7, 0.7, 0.7))
            elif line.startswith("vt "):
                p = line.split()
                uvs_list.append((float(p[1]), float(p[2])))
            elif line.startswith("f "):
                toks = line.split()[1:]
                if len(toks) < 3:
                    continue
                v_idx = []
                vt_idx = []
                for tok in toks:
                    sp = tok.split("/")
                    vi = int(sp[0])
                    vi = vi - 1 if vi > 0 else len(verts) + vi
                    v_idx.append(vi)
                    if len(sp) >= 2 and sp[1]:
                        ti = int(sp[1])
                        ti = ti - 1 if ti > 0 else len(uvs_list) + ti
                        vt_idx.append(ti)
                    else:
                        vt_idx.append(0)
                # Fan triangulate polygons
                for k in range(1, len(v_idx) - 1):
                    faces.append((v_idx[0], v_idx[k], v_idx[k + 1]))
                    face_uvs.append((vt_idx[0], vt_idx[k], vt_idx[k + 1]))
                    face_mats.append(cur_mat_id)

        self.verts_np = np.asarray(verts, dtype=np.float32)
        self.vcols_np = np.asarray(vcols, dtype=np.float32)
        self.faces_np = np.asarray(faces, dtype=np.int32)
        self.uvs_np = np.asarray(uvs_list, dtype=np.float32) if uvs_list else np.zeros((1, 2), dtype=np.float32)
        self.face_uvs_np = np.asarray(face_uvs, dtype=np.int32)
        self.face_mats_np = np.asarray(face_mats, dtype=np.int32)
        self.textures = textures_by_id
        self.has_uv = bool(len(uvs_list) > 0 and len(textures_by_id) > 0)

        self.device = torch.device("cuda:0" if torch.cuda.is_available() else "cpu")
        self.wp_dev = wp.device_from_torch(self.device)

        # Upload UV texture atlases once to GPU as (1, 3, H, W) float32 for ~1ms hardware bilinear sampling
        self._gpu_textures: list[torch.Tensor] = [
            torch.from_numpy(tex).to(device=self.device, dtype=torch.float32).permute(2, 0, 1).unsqueeze(0).contiguous()
            for tex in self.textures
        ]

        # Build GPU BVH mesh once
        self._wp_verts = wp.array(self.verts_np, dtype=wp.vec3, device=self.wp_dev)
        self._wp_indices = wp.array(self.faces_np.reshape(-1), dtype=wp.int32, device=self.wp_dev)
        self._wp_mesh = wp.Mesh(points=self._wp_verts, indices=self._wp_indices)
        self._wp_faces = wp.array(self.faces_np, dtype=wp.vec3i, device=self.wp_dev)
        self._wp_fuv = wp.array(self.face_uvs_np, dtype=wp.vec3i, device=self.wp_dev)
        self._wp_uvs = wp.array(self.uvs_np, dtype=wp.vec2, device=self.wp_dev)
        self._wp_fmat = wp.array(self.face_mats_np, dtype=wp.int32, device=self.wp_dev)
        self._wp_vcols = wp.array(self.vcols_np, dtype=wp.vec3, device=self.wp_dev)

    def render(
        self,
        pose_wc: np.ndarray,
        intr: CameraIntrinsics,
        width: int | None = None,
        height: int | None = None,
        background_rgb: tuple[int, int, int] = (14, 18, 26),
    ) -> tuple[np.ndarray, np.ndarray, np.ndarray, float]:
        """Ray-trace the textured mesh from `pose_wc` -> (rgb_u8, depth_m, obs_mask, render_ms)."""
        w = int(width) if width is not None else intr.width
        h = int(height) if height is not None else intr.height
        intr_use = intr if (w == intr.width and h == intr.height) else intr.scaled(w, h)
        num_pix = w * h

        pose_wc_f = np.asarray(pose_wc, dtype=np.float32).reshape(4, 4)
        R_mat = wp.mat33(*pose_wc_f[:3, :3].reshape(-1).tolist())
        t_vec = wp.vec3(float(pose_wc_f[0, 3]), float(pose_wc_f[1, 3]), float(pose_wc_f[2, 3]))

        out_hit = torch.empty((num_pix,), device=self.device, dtype=torch.int32)
        out_depth = torch.empty((num_pix,), device=self.device, dtype=torch.float32)
        out_u = torch.zeros((num_pix,), device=self.device, dtype=torch.float32)
        out_v = torch.zeros((num_pix,), device=self.device, dtype=torch.float32)
        out_mat = torch.empty((num_pix,), device=self.device, dtype=torch.int32)
        out_vcol = torch.zeros((num_pix, 3), device=self.device, dtype=torch.float32)

        if self.device.type == "cuda":
            torch.cuda.synchronize()
        t0 = time.perf_counter()

        wp.launch(
            _raycast_mesh_kernel,
            dim=num_pix,
            inputs=[
                self._wp_mesh.id,
                w,
                h,
                float(intr_use.fx),
                float(intr_use.fy),
                float(intr_use.cx),
                float(intr_use.cy),
                R_mat,
                t_vec,
                self._wp_fuv,
                self._wp_uvs,
                self._wp_fmat,
                self._wp_vcols,
                self._wp_faces,
                1 if self.has_uv else 0,
            ],
            outputs=[
                wp.from_torch(out_hit),
                wp.from_torch(out_depth),
                wp.from_torch(out_u),
                wp.from_torch(out_v),
                wp.from_torch(out_mat),
                wp.from_torch(out_vcol, dtype=wp.vec3),
            ],
            device=self.wp_dev,
        )
        hit_t = (out_hit > 0).view(h, w)
        depth_t = out_depth.view(h, w)
        rgb_t = torch.empty((h, w, 3), device=self.device, dtype=torch.float32)
        rgb_t[:, :, 0] = float(background_rgb[0])
        rgb_t[:, :, 1] = float(background_rgb[1])
        rgb_t[:, :, 2] = float(background_rgb[2])

        if self.has_uv:
            u_t = out_u.view(h, w).clamp(0.0, 1.0)
            v_t = (1.0 - out_v.view(h, w).clamp(0.0, 1.0))
            mat_t = out_mat.view(h, w)
            # grid_sample expects coords in [-1, 1]: x = 2*u - 1, y = 2*(1-v) - 1
            grid = torch.stack([u_t * 2.0 - 1.0, v_t * 2.0 - 1.0], dim=-1).unsqueeze(0)  # (1, H, W, 2)
            for mid, tex_gpu in enumerate(self._gpu_textures):
                m = hit_t & (mat_t == mid)
                if not torch.any(m):
                    continue
                sampled = torch.nn.functional.grid_sample(
                    tex_gpu, grid, mode="bilinear", padding_mode="border", align_corners=True
                )[0].permute(1, 2, 0)  # (H, W, 3)
                rgb_t[m] = sampled[m]
        else:
            vcol_t = (out_vcol.view(h, w, 3) * 255.0).clamp(0.0, 255.0)
            rgb_t[hit_t] = vcol_t[hit_t]

        if self.device.type == "cuda":
            torch.cuda.synchronize()
        render_ms = (time.perf_counter() - t0) * 1000.0

        hit_np = hit_t.cpu().numpy()
        depth_np = depth_t.cpu().numpy().astype(np.float32)
        rgb_out = rgb_t.clamp(0.0, 255.0).round().to(torch.uint8).cpu().numpy()
        return rgb_out, depth_np, hit_np, render_ms

    def sample_surface_points(self, num_points: int = 110_000) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
        """Sample dense area-weighted colored 3D points on mesh faces for 3D GT evaluation."""
        v0 = self.verts_np[self.faces_np[:, 0]]
        v1 = self.verts_np[self.faces_np[:, 1]]
        v2 = self.verts_np[self.faces_np[:, 2]]
        areas = 0.5 * np.linalg.norm(np.cross(v1 - v0, v2 - v0), axis=1)
        total_area = float(np.sum(areas))
        if total_area <= 1e-10 or len(self.faces_np) == 0:
            return (
                np.zeros((0, 3), dtype=np.float32),
                np.zeros((0, 3), dtype=np.uint8),
                np.zeros((0,), dtype=np.float32),
            )

        probs = areas / total_area
        rng = np.random.default_rng(42)
        f_sel = rng.choice(len(self.faces_np), size=num_points, p=probs)
        r1 = np.sqrt(rng.random(num_points, dtype=np.float32))
        r2 = rng.random(num_points, dtype=np.float32)
        b0 = 1.0 - r1
        b1 = r1 * (1.0 - r2)
        b2 = r1 * r2

        pts = b0[:, None] * v0[f_sel] + b1[:, None] * v1[f_sel] + b2[:, None] * v2[f_sel]
        cols = np.full((num_points, 3), 180, dtype=np.uint8)

        if self.has_uv:
            fuv = self.face_uvs_np[f_sel]
            uv_s = (
                b0[:, None] * self.uvs_np[fuv[:, 0]]
                + b1[:, None] * self.uvs_np[fuv[:, 1]]
                + b2[:, None] * self.uvs_np[fuv[:, 2]]
            )
            fmats = self.face_mats_np[f_sel]
            for mid, tex in enumerate(self.textures):
                m = fmats == mid
                if not np.any(m):
                    continue
                th, tw = tex.shape[:2]
                ui = np.clip(np.round(uv_s[m, 0] * (tw - 1)).astype(np.int32), 0, tw - 1)
                vi = np.clip(np.round((1.0 - uv_s[m, 1]) * (th - 1)).astype(np.int32), 0, th - 1)
                cols[m] = tex[vi, ui]
        else:
            c0 = self.vcols_np[self.faces_np[f_sel, 0]]
            c1 = self.vcols_np[self.faces_np[f_sel, 1]]
            c2 = self.vcols_np[self.faces_np[f_sel, 2]]
            cols = np.clip(np.round((b0[:, None] * c0 + b1[:, None] * c1 + b2[:, None] * c2) * 255.0), 0, 255).astype(np.uint8)

        conf = np.ones((num_points,), dtype=np.float32)
        return pts.astype(np.float32), cols, conf

    @classmethod
    def from_arrays(
        cls,
        verts: np.ndarray,
        faces: np.ndarray,
        vcols: np.ndarray | None = None,
        uvs: np.ndarray | None = None,
        face_uvs: np.ndarray | None = None,
        textures: list[np.ndarray] | None = None,
    ) -> "TexturedMeshWarp":
        """Construct GPU BVH mesh renderer directly from NumPy vertex/face arrays."""
        _ensure_warp_init()
        obj = cls.__new__(cls)
        obj.obj_path = Path("<memory>")
        obj.verts_np = np.ascontiguousarray(verts, dtype=np.float32)
        obj.faces_np = np.ascontiguousarray(faces, dtype=np.int32)
        if vcols is not None:
            vc = np.asarray(vcols, dtype=np.float32)
            if vc.max() > 1.5:
                vc = vc / 255.0
            obj.vcols_np = np.ascontiguousarray(vc, dtype=np.float32)
        else:
            obj.vcols_np = np.full((len(obj.verts_np), 3), 0.75, dtype=np.float32)

        obj.textures = list(textures) if textures else []
        if uvs is not None and len(uvs) > 0 and len(obj.textures) > 0:
            obj.uvs_np = np.ascontiguousarray(uvs, dtype=np.float32)
            obj.face_uvs_np = np.ascontiguousarray(face_uvs if face_uvs is not None else obj.faces_np, dtype=np.int32)
            obj.face_mats_np = np.zeros((len(obj.faces_np),), dtype=np.int32)
            obj.has_uv = True
        else:
            obj.uvs_np = np.zeros((1, 2), dtype=np.float32)
            obj.face_uvs_np = np.zeros((len(obj.faces_np), 3), dtype=np.int32)
            obj.face_mats_np = np.full((len(obj.faces_np),), -1, dtype=np.int32)
            obj.has_uv = False

        obj.device = torch.device("cuda:0" if torch.cuda.is_available() else "cpu")
        obj.wp_dev = wp.device_from_torch(obj.device)
        obj._gpu_textures = [
            torch.from_numpy(tex).to(device=obj.device, dtype=torch.float32).permute(2, 0, 1).unsqueeze(0).contiguous()
            for tex in obj.textures
        ]
        obj._wp_verts = wp.array(obj.verts_np, dtype=wp.vec3, device=obj.wp_dev)
        obj._wp_indices = wp.array(obj.faces_np.reshape(-1), dtype=wp.int32, device=obj.wp_dev)
        obj._wp_mesh = wp.Mesh(points=obj._wp_verts, indices=obj._wp_indices)
        obj._wp_faces = wp.array(obj.faces_np, dtype=wp.vec3i, device=obj.wp_dev)
        obj._wp_fuv = wp.array(obj.face_uvs_np, dtype=wp.vec3i, device=obj.wp_dev)
        obj._wp_uvs = wp.array(obj.uvs_np, dtype=wp.vec2, device=obj.wp_dev)
        obj._wp_fmat = wp.array(obj.face_mats_np, dtype=wp.int32, device=obj.wp_dev)
        obj._wp_vcols = wp.array(obj.vcols_np, dtype=wp.vec3, device=obj.wp_dev)
        return obj

    @classmethod
    def from_scms(cls, scms_path: str | Path) -> "TexturedMeshWarp":
        """Load compact binary `mesh.scms` (SCMS v1) + optional sibling `texture.jpg` into GPU BVH."""
        p = Path(scms_path)
        data = p.read_bytes()
        magic, version, num_verts, num_faces, flags, bx0, by0, bz0, bx1, by1, bz1 = struct.unpack_from("<4sIIII6f", data, 0)
        if magic != b"SCMS" or version != 1:
            raise ValueError(f"Unsupported SCMS mesh header: {magic!r} v{version}")
        off = 44
        verts = np.frombuffer(data, dtype="<f4", count=num_verts * 3, offset=off).reshape(num_verts, 3).copy()
        off += num_verts * 12
        faces = np.frombuffer(data, dtype="<u4", count=num_faces * 3, offset=off).reshape(num_faces, 3).astype(np.int32)
        off += num_faces * 12
        uvs = None
        if flags & 1:
            uvs = np.frombuffer(data, dtype="<f4", count=num_verts * 2, offset=off).reshape(num_verts, 2).copy()
            off += num_verts * 8
        vcols = None
        if flags & 2:
            vcols = np.frombuffer(data, dtype=np.uint8, count=num_verts * 3, offset=off).reshape(num_verts, 3).copy()
            off += num_verts * 3
            off += (4 - (num_verts * 3) % 4) % 4
        textures: list[np.ndarray] = []
        if flags & 16:
            for name in ("texture.jpg", "texture.png"):
                tp = p.parent / name
                if tp.exists():
                    bgr = cv2.imread(str(tp), cv2.IMREAD_COLOR)
                    if bgr is not None:
                        textures.append(cv2.cvtColor(bgr, cv2.COLOR_BGR2RGB))
                        break
        return cls.from_arrays(verts=verts, faces=faces, vcols=vcols, uvs=uvs, face_uvs=faces if uvs is not None else None, textures=textures)

    def export_scms(
        self,
        out_dir: str | Path,
        gt_points: np.ndarray | None = None,
    ) -> dict[str, Any]:
        """Unweld OBJ (v, vt) corners if needed and export `mesh.scms` + `texture.jpg` (SCMS v1)."""
        out_dir = Path(out_dir)
        out_dir.mkdir(parents=True, exist_ok=True)

        if self.has_uv and len(self.textures) > 0:
            # Deduplicate (v_idx, vt_idx) pairs so positions and UVs are strictly 1-to-1 for WebGL BufferGeometry
            v_flat = self.faces_np.reshape(-1)
            vt_flat = self.face_uvs_np.reshape(-1)
            keys = (v_flat.astype(np.int64) << 32) | (vt_flat.astype(np.int64) & 0xFFFFFFFF)
            uniq_keys, inv = np.unique(keys, return_inverse=True)
            uniq_v = (uniq_keys >> 32).astype(np.int32)
            uniq_vt = (uniq_keys & 0xFFFFFFFF).astype(np.int32)

            verts = self.verts_np[uniq_v]
            uvs = self.uvs_np[uniq_vt]
            faces = inv.reshape(-1, 3).astype(np.uint32)
            tex_rgb = self.textures[0]
            tex_path = out_dir / "texture.jpg"
            cv2.imwrite(str(tex_path), cv2.cvtColor(tex_rgb, cv2.COLOR_RGB2BGR), [int(cv2.IMWRITE_JPEG_QUALITY), 92])
            return write_mesh_scms(
                out_dir / "mesh.scms",
                verts=verts,
                faces=faces,
                uvs=uvs,
                vcols=None,
                gt_points=gt_points,
                has_texture=True,
            )
        else:
            vcols_u8 = np.clip(np.round(self.vcols_np * 255.0), 0, 255).astype(np.uint8)
            return write_mesh_scms(
                out_dir / "mesh.scms",
                verts=self.verts_np,
                faces=self.faces_np.astype(np.uint32),
                uvs=None,
                vcols=vcols_u8,
                gt_points=gt_points,
                has_texture=False,
            )


def compute_vertex_normals(verts: np.ndarray, faces: np.ndarray) -> np.ndarray:
    """Compute smooth area-weighted unit vertex normals (V, 3) float32."""
    v = np.asarray(verts, dtype=np.float32)
    f = np.asarray(faces, dtype=np.int32)
    v0 = v[f[:, 0]]
    v1 = v[f[:, 1]]
    v2 = v[f[:, 2]]
    fn = np.cross(v1 - v0, v2 - v0)
    vn = np.zeros_like(v, dtype=np.float32)
    np.add.at(vn, f[:, 0], fn)
    np.add.at(vn, f[:, 1], fn)
    np.add.at(vn, f[:, 2], fn)
    norms = np.linalg.norm(vn, axis=1, keepdims=True)
    vn = np.where(norms > 1e-8, vn / np.maximum(norms, 1e-8), np.array([0.0, 1.0, 0.0], dtype=np.float32))
    return vn.astype(np.float32)


def write_mesh_scms(
    scms_path: str | Path,
    verts: np.ndarray,
    faces: np.ndarray,
    uvs: np.ndarray | None = None,
    vcols: np.ndarray | None = None,
    normals: np.ndarray | None = None,
    gt_points: np.ndarray | None = None,
    has_texture: bool = False,
) -> dict[str, Any]:
    """Write compact 4-byte-aligned SCMS v1 binary mesh (44-byte `<4sIIII6f` header)."""
    verts_f = np.ascontiguousarray(verts, dtype="<f4")
    faces_u = np.ascontiguousarray(faces, dtype="<u4")
    V = int(len(verts_f))
    F = int(len(faces_u))
    if V == 0 or F == 0:
        raise ValueError("Cannot export empty mesh to SCMS")

    if normals is None:
        normals_f = np.ascontiguousarray(compute_vertex_normals(verts_f, faces_u), dtype="<f4")
    else:
        normals_f = np.ascontiguousarray(normals, dtype="<f4")

    flags = 4  # has_normals
    uvs_f = None
    if uvs is not None:
        uvs_f = np.ascontiguousarray(uvs, dtype="<f4")
        flags |= 1
    if has_texture:
        flags |= 16

    vcols_u8 = None
    if vcols is not None:
        vcols_u8 = np.ascontiguousarray(vcols, dtype=np.uint8)
        flags |= 2

    gt_err_f = None
    if gt_points is not None and len(gt_points) > 0:
        tree = cKDTree(np.asarray(gt_points, dtype=np.float32))
        gt_err_f = np.ascontiguousarray(tree.query(verts_f, workers=-1)[0], dtype="<f4")
        flags |= 8

    bmin = verts_f.min(axis=0)
    bmax = verts_f.max(axis=0)
    header = struct.pack(
        "<4sIIII6f",
        b"SCMS",
        1,
        V,
        F,
        flags,
        float(bmin[0]), float(bmin[1]), float(bmin[2]),
        float(bmax[0]), float(bmax[1]), float(bmax[2]),
    )
    chunks = [header, verts_f.tobytes(), faces_u.tobytes()]
    if uvs_f is not None:
        chunks.append(uvs_f.tobytes())
    if vcols_u8 is not None:
        raw_c = vcols_u8.tobytes()
        pad = (4 - (len(raw_c) % 4)) % 4
        chunks.append(raw_c)
        if pad:
            chunks.append(b"\x00" * pad)
    chunks.append(normals_f.tobytes())
    if gt_err_f is not None:
        chunks.append(gt_err_f.tobytes())

    scms_path = Path(scms_path)
    scms_path.parent.mkdir(parents=True, exist_ok=True)
    scms_path.write_bytes(b"".join(chunks))
    return {
        "scms_path": str(scms_path),
        "num_vertices": V,
        "num_faces": F,
        "flags": flags,
        "has_mesh_texture": bool(has_texture),
        "size_mb": round(scms_path.stat().st_size / (1024 * 1024), 2),
    }
