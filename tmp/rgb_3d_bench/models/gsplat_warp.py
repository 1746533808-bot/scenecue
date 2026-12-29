"""Differentiable Tile-Based 3D Gaussian Splatting Rasterizer (PyTorch + NVIDIA Warp CUDA).

Supports:
  - Exact 3D->2D EWA projection & Spherical Harmonics (degree 0, 1, 2) in PyTorch CUDA.
  - 16x16 tile-based NVIDIA Warp CUDA forward + exact analytical backward for:
      * RGB (`out_rgb`)
      * Accumulated Alpha (`out_alpha`)
      * Expected Depth (`out_expected_depth`, plus convenience `depth = out_expected_depth / alpha`)
      * 2DGS Depth Distortion Loss (`out_dist` = sum_{i,j} w_i w_j |log(1+z_i) - log(1+z_j)|)
      * AbsGS per-pixel absolute 2D screen-space gradient magnitude (`abs_xy_grad`)
"""

from __future__ import annotations

import math
import time
from pathlib import Path
from typing import Any

import numpy as np
import torch
import warp as wp

from .common import CameraIntrinsics

_WARP_CACHE = Path(__file__).resolve().parent / ".warp_cache"
_WARP_CACHE.mkdir(parents=True, exist_ok=True)
wp.config.kernel_cache_dir = str(_WARP_CACHE)
wp.config.quiet = True

_WARP_INITIALIZED = False


def _ensure_warp_init() -> None:
    global _WARP_INITIALIZED
    if not _WARP_INITIALIZED:
        wp.init()
        _WARP_INITIALIZED = True


# Real Spherical Harmonics constants (degree 0, 1, 2)
C0 = 0.28209479177387814
C1 = 0.4886025119029199
C2_0 = 1.0925484305920792
C2_1 = -1.0925484305920792
C2_2 = 0.31539156525252005
C2_3 = -1.0925484305920792
C2_4 = 0.5462742152960396


def eval_sh_colors(
    sh0: torch.Tensor,
    sh_rest: torch.Tensor | None,
    dirs: torch.Tensor,
    active_degree: int = 2,
) -> torch.Tensor:
    """Evaluate view-dependent RGB [0, 1] from DC (N, 3) + optional SH rest (N, K, 3).

    `sh0` is stored directly in linear base RGB space [0, 1] (i.e. 0.5 + C0*f_dc)
    so degree-0 evaluation is simply `sh0` and `sh_rest` adds smooth view-dependent
    residuals (degree 1 uses 3 bands, degree 2 uses 8 bands).
    """
    result = sh0
    if sh_rest is not None and active_degree >= 1 and sh_rest.shape[1] >= 3:
        x = dirs[:, 0:1]
        y = dirs[:, 1:2]
        z = dirs[:, 2:3]
        result = result + C1 * (-y * sh_rest[:, 0] + z * sh_rest[:, 1] - x * sh_rest[:, 2])
        if active_degree >= 2 and sh_rest.shape[1] >= 8:
            xx, yy, zz = x * x, y * y, z * z
            xy, yz, xz = x * y, y * z, x * z
            result = result + (
                C2_0 * xy * sh_rest[:, 3]
                + C2_1 * yz * sh_rest[:, 4]
                + C2_2 * (2.0 * zz - xx - yy) * sh_rest[:, 5]
                + C2_3 * xz * sh_rest[:, 6]
                + C2_4 * (xx - yy) * sh_rest[:, 7]
            )
    return result.clamp(0.0, 1.0)


@wp.kernel
def _expand_tile_keys_kernel(
    tx0: wp.array(dtype=wp.int32),
    tx1: wp.array(dtype=wp.int32),
    ty0: wp.array(dtype=wp.int32),
    ty1: wp.array(dtype=wp.int32),
    offsets: wp.array(dtype=wp.int32),
    depths: wp.array(dtype=wp.float32),
    tiles_x: int,
    out_keys: wp.array(dtype=wp.int64),
    out_gids: wp.array(dtype=wp.int32),
):
    g = wp.tid()
    x0 = tx0[g]
    x1 = tx1[g]
    y0 = ty0[g]
    y1 = ty1[g]
    if x1 < x0 or y1 < y0:
        return
    base = 0
    if g > 0:
        base = offsets[g - 1]
    d_q = wp.int64(wp.clamp(depths[g] * 100000.0, 0.0, 2147483000.0))
    idx = base
    for ty in range(y0, y1 + 1):
        row_base = ty * tiles_x
        for tx in range(x0, x1 + 1):
            tid = wp.int64(row_base + tx)
            out_keys[idx] = (tid << wp.int64(32)) | d_q
            out_gids[idx] = g
            idx = idx + 1


@wp.kernel
def _find_tile_ranges_kernel(
    sorted_keys: wp.array(dtype=wp.int64),
    num_pairs: int,
    tile_starts: wp.array(dtype=wp.int32),
    tile_ends: wp.array(dtype=wp.int32),
):
    i = wp.tid()
    if i >= num_pairs:
        return
    cur_tile = wp.int32(sorted_keys[i] >> wp.int64(32))
    if i == 0:
        tile_starts[cur_tile] = 0
    else:
        prev_tile = wp.int32(sorted_keys[i - 1] >> wp.int64(32))
        if cur_tile != prev_tile:
            tile_ends[prev_tile] = i
            tile_starts[cur_tile] = i
    if i == num_pairs - 1:
        tile_ends[cur_tile] = num_pairs


@wp.kernel
def _rasterize_forward_kernel(
    width: int,
    height: int,
    tiles_x: int,
    tile_starts: wp.array(dtype=wp.int32),
    tile_ends: wp.array(dtype=wp.int32),
    sorted_gids: wp.array(dtype=wp.int32),
    xy: wp.array(dtype=wp.vec2),
    conic: wp.array(dtype=wp.vec3),
    colors: wp.array(dtype=wp.vec3),
    opacities: wp.array(dtype=wp.float32),
    depths: wp.array(dtype=wp.float32),
    bg_color: wp.vec3,
    out_rgb: wp.array(dtype=wp.vec3),
    out_alpha: wp.array(dtype=wp.float32),
    out_exp_depth: wp.array(dtype=wp.float32),
    out_dist: wp.array(dtype=wp.float32),
    out_final_T: wp.array(dtype=wp.float32),
    out_total_M0: wp.array(dtype=wp.float32),
    out_total_M1: wp.array(dtype=wp.float32),
    out_last_idx: wp.array(dtype=wp.int32),
    out_max_w: wp.array(dtype=wp.float32),
):
    pix = wp.tid()
    px = pix % width
    py = pix // width
    if py >= height:
        return

    tile_id = (py // 16) * tiles_x + (px // 16)
    start = tile_starts[tile_id]
    end = tile_ends[tile_id]

    px_f = float(px) + 0.5
    py_f = float(py) + 0.5

    T = float(1.0)
    acc = wp.vec3(0.0, 0.0, 0.0)
    acc_d = float(0.0)
    M0 = float(0.0)
    M1 = float(0.0)
    dist_acc = float(0.0)
    last_idx = start

    for k in range(start, end):
        g = sorted_gids[k]
        m = xy[g]
        dx = px_f - m[0]
        dy = py_f - m[1]
        co = conic[g]
        power = -0.5 * (co[0] * dx * dx + co[2] * dy * dy) - co[1] * dx * dy
        if power > 0.0:
            continue
        alpha = wp.min(0.99, opacities[g] * wp.exp(power))
        if alpha < 0.0039215686:  # 1/255
            continue
        T_next = T * (1.0 - alpha)
        if T_next < 0.0001:
            break
        w = alpha * T
        z = depths[g]
        u = wp.log(1.0 + wp.max(z, 0.0))

        wp.atomic_max(out_max_w, g, w)
        acc = acc + colors[g] * w
        acc_d = acc_d + z * w
        dist_acc = dist_acc + 2.0 * w * (u * M0 - M1)
        M0 = M0 + w
        M1 = M1 + w * u

        T = T_next
        last_idx = k + 1

    out_rgb[pix] = acc + bg_color * T
    out_alpha[pix] = 1.0 - T
    out_exp_depth[pix] = acc_d
    out_dist[pix] = dist_acc
    out_final_T[pix] = T
    out_total_M0[pix] = M0
    out_total_M1[pix] = M1
    out_last_idx[pix] = last_idx


@wp.kernel
def _rasterize_backward_kernel(
    width: int,
    height: int,
    tiles_x: int,
    tile_starts: wp.array(dtype=wp.int32),
    sorted_gids: wp.array(dtype=wp.int32),
    xy: wp.array(dtype=wp.vec2),
    conic: wp.array(dtype=wp.vec3),
    colors: wp.array(dtype=wp.vec3),
    opacities: wp.array(dtype=wp.float32),
    depths: wp.array(dtype=wp.float32),
    bg_color: wp.vec3,
    final_T_arr: wp.array(dtype=wp.float32),
    total_M0_arr: wp.array(dtype=wp.float32),
    total_M1_arr: wp.array(dtype=wp.float32),
    last_idx_arr: wp.array(dtype=wp.int32),
    grad_out_rgb: wp.array(dtype=wp.vec3),
    grad_out_alpha: wp.array(dtype=wp.float32),
    grad_out_exp_depth: wp.array(dtype=wp.float32),
    grad_out_dist: wp.array(dtype=wp.float32),
    grad_xy: wp.array(dtype=wp.vec2),
    grad_xy_abs: wp.array(dtype=wp.float32),
    grad_conic: wp.array(dtype=wp.vec3),
    grad_colors: wp.array(dtype=wp.vec3),
    grad_opacities: wp.array(dtype=wp.float32),
    grad_depths: wp.array(dtype=wp.float32),
):
    pix = wp.tid()
    px = pix % width
    py = pix // width
    if py >= height:
        return

    tile_id = (py // 16) * tiles_x + (px // 16)
    start = tile_starts[tile_id]
    last_idx = last_idx_arr[pix]
    if last_idx <= start:
        return

    px_f = float(px) + 0.5
    py_f = float(py) + 0.5

    dL_dC = grad_out_rgb[pix]
    dL_dA = grad_out_alpha[pix]
    dL_dD = grad_out_exp_depth[pix]
    dL_dDist = grad_out_dist[pix]

    final_T_val = final_T_arr[pix]
    total_M0 = total_M0_arr[pix]
    total_M1 = total_M1_arr[pix]

    T = final_T_val
    C_after = bg_color
    D_after = float(0.0)
    Dist_after = float(0.0)
    M0_after = float(0.0)
    M1_after = float(0.0)

    steps = last_idx - start
    for s in range(steps):
        k = last_idx - 1 - s
        g = sorted_gids[k]
        m = xy[g]
        dx = px_f - m[0]
        dy = py_f - m[1]
        co = conic[g]
        power = -0.5 * (co[0] * dx * dx + co[2] * dy * dy) - co[1] * dx * dy
        if power > 0.0:
            continue
        G = wp.exp(power)
        raw_alpha = opacities[g] * G
        alpha = wp.min(0.99, raw_alpha)
        if alpha < 0.0039215686:
            continue

        # Recover transmittance before splat k
        one_minus_a = 1.0 - alpha
        T = T / one_minus_a
        w_k = alpha * T
        c_g = colors[g]
        z_g = depths[g]
        z_pos = wp.max(z_g, 0.0)
        u_g = wp.log(1.0 + z_pos)

        # 1. RGB gradient
        wp.atomic_add(grad_colors, g, dL_dC * w_k)
        dL_dalpha = T * wp.dot(dL_dC, c_g - C_after)
        C_after = c_g * alpha + C_after * one_minus_a

        # 2. Alpha gradient: out_alpha = 1 - T_final => d(out_alpha)/dalpha_k = final_T / (1 - alpha_k)
        if dL_dA != 0.0:
            dL_dalpha = dL_dalpha + dL_dA * (final_T_val / one_minus_a)

        # 3. Expected depth gradient
        dL_dz = float(0.0)
        if dL_dD != 0.0:
            dL_dz = dL_dz + dL_dD * w_k
            dL_dalpha = dL_dalpha + T * dL_dD * (z_g - D_after)
            D_after = z_g * alpha + D_after * one_minus_a

        # 4. Exact 2DGS Depth Distortion gradient (in log(1+z) space)
        if dL_dDist != 0.0:
            M0_before = total_M0 - M0_after - w_k
            M1_before = total_M1 - M1_after - w_k * u_g
            d_dist_dw = 2.0 * (u_g * (M0_before - M0_after) + (M1_after - M1_before))
            dL_dw_dist = dL_dDist * d_dist_dw
            dL_dalpha = dL_dalpha + T * (dL_dw_dist - Dist_after)
            Dist_after = dL_dw_dist * alpha + Dist_after * one_minus_a
            # Gradient w.r.t. depth z_g through u_g = log(1 + z_g)
            dL_du = dL_dDist * 2.0 * w_k * (M0_before - M0_after)
            dL_dz = dL_dz + dL_du / (1.0 + z_pos)
            M0_after = M0_after + w_k
            M1_after = M1_after + w_k * u_g

        if dL_dz != 0.0:
            wp.atomic_add(grad_depths, g, dL_dz)

        if raw_alpha < 0.99:
            wp.atomic_add(grad_opacities, g, dL_dalpha * G)
            dL_dpower = dL_dalpha * raw_alpha
            dL_dmx = dL_dpower * (co[0] * dx + co[1] * dy)
            dL_dmy = dL_dpower * (co[1] * dx + co[2] * dy)
            wp.atomic_add(grad_xy, g, wp.vec2(dL_dmx, dL_dmy))
            # AbsGS: sum of per-pixel gradient norms (prevents sign cancellation on walls!)
            wp.atomic_add(grad_xy_abs, g, wp.sqrt(dL_dmx * dL_dmx + dL_dmy * dL_dmy))
            wp.atomic_add(
                grad_conic,
                g,
                wp.vec3(
                    dL_dpower * (-0.5 * dx * dx),
                    dL_dpower * (-dx * dy),
                    dL_dpower * (-0.5 * dy * dy),
                ),
            )


class _WarpRasterizeFn(torch.autograd.Function):
    @staticmethod
    def forward(
        ctx: Any,
        xy: torch.Tensor,
        conic: torch.Tensor,
        colors: torch.Tensor,
        opacities: torch.Tensor,
        depths: torch.Tensor,
        radii: torch.Tensor,
        width: int,
        height: int,
        bg_color: tuple[float, float, float],
        abs_grad_holder: list[torch.Tensor] | None,
        max_w_holder: list[torch.Tensor] | None,
    ) -> tuple[torch.Tensor, torch.Tensor, torch.Tensor, torch.Tensor]:
        _ensure_warp_init()
        device = xy.device
        wp_dev = wp.device_from_torch(device)
        M = xy.shape[0]
        tiles_x = (width + 15) // 16
        tiles_y = (height + 15) // 16
        num_tiles = tiles_x * tiles_y
        num_pix = width * height

        if M == 0:
            bg_t = torch.tensor(bg_color, device=device, dtype=torch.float32)
            out_rgb = bg_t.view(1, 1, 3).expand(height, width, 3).contiguous()
            out_alpha = torch.zeros((height, width), device=device, dtype=torch.float32)
            out_exp_depth = torch.zeros((height, width), device=device, dtype=torch.float32)
            out_dist = torch.zeros((height, width), device=device, dtype=torch.float32)
            ctx.empty = True
            return out_rgb, out_alpha, out_exp_depth, out_dist

        tx0 = torch.clamp(((xy[:, 0] - radii) * (1.0 / 16.0)).floor().to(torch.int32), 0, tiles_x - 1)
        tx1 = torch.clamp(((xy[:, 0] + radii) * (1.0 / 16.0)).floor().to(torch.int32), 0, tiles_x - 1)
        ty0 = torch.clamp(((xy[:, 1] - radii) * (1.0 / 16.0)).floor().to(torch.int32), 0, tiles_y - 1)
        ty1 = torch.clamp(((xy[:, 1] + radii) * (1.0 / 16.0)).floor().to(torch.int32), 0, tiles_y - 1)

        offscreen = (
            (xy[:, 0] + radii < 0.0)
            | (xy[:, 0] - radii >= float(width))
            | (xy[:, 1] + radii < 0.0)
            | (xy[:, 1] - radii >= float(height))
            | (radii <= 0.0)
        )
        tx1 = torch.where(offscreen, tx0 - 1, tx1)
        n_tiles = torch.clamp(tx1 - tx0 + 1, min=0) * torch.clamp(ty1 - ty0 + 1, min=0)
        offsets = torch.cumsum(n_tiles, dim=0, dtype=torch.int32)
        num_pairs = int(offsets[-1].item())

        if num_pairs <= 0:
            bg_t = torch.tensor(bg_color, device=device, dtype=torch.float32)
            out_rgb = bg_t.view(1, 1, 3).expand(height, width, 3).contiguous()
            out_alpha = torch.zeros((height, width), device=device, dtype=torch.float32)
            out_exp_depth = torch.zeros((height, width), device=device, dtype=torch.float32)
            out_dist = torch.zeros((height, width), device=device, dtype=torch.float32)
            ctx.empty = True
            return out_rgb, out_alpha, out_exp_depth, out_dist

        keys = torch.empty((num_pairs,), device=device, dtype=torch.int64)
        gids = torch.empty((num_pairs,), device=device, dtype=torch.int32)

        xy_c = xy.detach().contiguous()
        conic_c = conic.detach().contiguous()
        colors_c = colors.detach().contiguous()
        opac_c = opacities.detach().contiguous()
        depths_c = depths.detach().contiguous()

        wp.launch(
            _expand_tile_keys_kernel,
            dim=M,
            inputs=[
                wp.from_torch(tx0.detach().contiguous()),
                wp.from_torch(tx1.detach().contiguous()),
                wp.from_torch(ty0.detach().contiguous()),
                wp.from_torch(ty1.detach().contiguous()),
                wp.from_torch(offsets.detach().contiguous()),
                wp.from_torch(depths_c),
                tiles_x,
            ],
            outputs=[wp.from_torch(keys), wp.from_torch(gids)],
            device=wp_dev,
        )

        sorted_keys, sort_perm = torch.sort(keys)
        sorted_gids = gids[sort_perm].contiguous()

        tile_starts = torch.zeros((num_tiles,), device=device, dtype=torch.int32)
        tile_ends = torch.zeros((num_tiles,), device=device, dtype=torch.int32)
        wp.launch(
            _find_tile_ranges_kernel,
            dim=num_pairs,
            inputs=[wp.from_torch(sorted_keys.contiguous()), num_pairs],
            outputs=[wp.from_torch(tile_starts), wp.from_torch(tile_ends)],
            device=wp_dev,
        )

        out_rgb_flat = torch.empty((num_pix, 3), device=device, dtype=torch.float32)
        out_alpha_flat = torch.empty((num_pix,), device=device, dtype=torch.float32)
        out_exp_depth_flat = torch.empty((num_pix,), device=device, dtype=torch.float32)
        out_dist_flat = torch.empty((num_pix,), device=device, dtype=torch.float32)
        final_T = torch.empty((num_pix,), device=device, dtype=torch.float32)
        total_M0 = torch.empty((num_pix,), device=device, dtype=torch.float32)
        total_M1 = torch.empty((num_pix,), device=device, dtype=torch.float32)
        last_idx = torch.empty((num_pix,), device=device, dtype=torch.int32)
        max_w = torch.zeros((M,), device=device, dtype=torch.float32)

        wp.launch(
            _rasterize_forward_kernel,
            dim=num_pix,
            inputs=[
                width,
                height,
                tiles_x,
                wp.from_torch(tile_starts),
                wp.from_torch(tile_ends),
                wp.from_torch(sorted_gids),
                wp.from_torch(xy_c, dtype=wp.vec2),
                wp.from_torch(conic_c, dtype=wp.vec3),
                wp.from_torch(colors_c, dtype=wp.vec3),
                wp.from_torch(opac_c),
                wp.from_torch(depths_c),
                wp.vec3(float(bg_color[0]), float(bg_color[1]), float(bg_color[2])),
            ],
            outputs=[
                wp.from_torch(out_rgb_flat, dtype=wp.vec3),
                wp.from_torch(out_alpha_flat),
                wp.from_torch(out_exp_depth_flat),
                wp.from_torch(out_dist_flat),
                wp.from_torch(final_T),
                wp.from_torch(total_M0),
                wp.from_torch(total_M1),
                wp.from_torch(last_idx),
                wp.from_torch(max_w),
            ],
            device=wp_dev,
        )

        if max_w_holder is not None:
            max_w_holder.append(max_w)

        ctx.empty = False
        ctx.width = width
        ctx.height = height
        ctx.tiles_x = tiles_x
        ctx.bg_color = bg_color
        ctx.abs_grad_holder = abs_grad_holder
        ctx.save_for_backward(
            tile_starts, sorted_gids, xy_c, conic_c, colors_c, opac_c, depths_c,
            final_T, total_M0, total_M1, last_idx,
        )

        return (
            out_rgb_flat.view(height, width, 3),
            out_alpha_flat.view(height, width),
            out_exp_depth_flat.view(height, width),
            out_dist_flat.view(height, width),
        )

    @staticmethod
    def backward(
        ctx: Any,
        grad_out_rgb: torch.Tensor | None,
        grad_out_alpha: torch.Tensor | None,
        grad_out_exp_depth: torch.Tensor | None,
        grad_out_dist: torch.Tensor | None,
    ):
        if getattr(ctx, "empty", True):
            return None, None, None, None, None, None, None, None, None, None, None

        (
            tile_starts, sorted_gids, xy_c, conic_c, colors_c, opac_c, depths_c,
            final_T, total_M0, total_M1, last_idx,
        ) = ctx.saved_tensors
        device = xy_c.device
        wp_dev = wp.device_from_torch(device)
        M = xy_c.shape[0]
        width, height, tiles_x = ctx.width, ctx.height, ctx.tiles_x
        num_pix = width * height
        bg = ctx.bg_color

        grad_xy = torch.zeros((M, 2), device=device, dtype=torch.float32)
        grad_xy_abs = torch.zeros((M,), device=device, dtype=torch.float32)
        grad_conic = torch.zeros((M, 3), device=device, dtype=torch.float32)
        grad_colors = torch.zeros((M, 3), device=device, dtype=torch.float32)
        grad_opacities = torch.zeros((M,), device=device, dtype=torch.float32)
        grad_depths = torch.zeros((M,), device=device, dtype=torch.float32)

        g_rgb = (
            grad_out_rgb.detach().contiguous().view(-1, 3)
            if grad_out_rgb is not None
            else torch.zeros((num_pix, 3), device=device, dtype=torch.float32)
        )
        g_alpha = (
            grad_out_alpha.detach().contiguous().view(-1)
            if grad_out_alpha is not None
            else torch.zeros((num_pix,), device=device, dtype=torch.float32)
        )
        g_edepth = (
            grad_out_exp_depth.detach().contiguous().view(-1)
            if grad_out_exp_depth is not None
            else torch.zeros((num_pix,), device=device, dtype=torch.float32)
        )
        g_dist = (
            grad_out_dist.detach().contiguous().view(-1)
            if grad_out_dist is not None
            else torch.zeros((num_pix,), device=device, dtype=torch.float32)
        )

        wp.launch(
            _rasterize_backward_kernel,
            dim=num_pix,
            inputs=[
                width,
                height,
                tiles_x,
                wp.from_torch(tile_starts),
                wp.from_torch(sorted_gids),
                wp.from_torch(xy_c, dtype=wp.vec2),
                wp.from_torch(conic_c, dtype=wp.vec3),
                wp.from_torch(colors_c, dtype=wp.vec3),
                wp.from_torch(opac_c),
                wp.from_torch(depths_c),
                wp.vec3(float(bg[0]), float(bg[1]), float(bg[2])),
                wp.from_torch(final_T),
                wp.from_torch(total_M0),
                wp.from_torch(total_M1),
                wp.from_torch(last_idx),
                wp.from_torch(g_rgb, dtype=wp.vec3),
                wp.from_torch(g_alpha),
                wp.from_torch(g_edepth),
                wp.from_torch(g_dist),
            ],
            outputs=[
                wp.from_torch(grad_xy, dtype=wp.vec2),
                wp.from_torch(grad_xy_abs),
                wp.from_torch(grad_conic, dtype=wp.vec3),
                wp.from_torch(grad_colors, dtype=wp.vec3),
                wp.from_torch(grad_opacities),
                wp.from_torch(grad_depths),
            ],
            device=wp_dev,
        )

        if ctx.abs_grad_holder is not None:
            ctx.abs_grad_holder.append(grad_xy_abs)

        return grad_xy, grad_conic, grad_colors, grad_opacities, grad_depths, None, None, None, None, None, None


def quat_wxyz_to_rotmat(quats: torch.Tensor) -> torch.Tensor:
    """Convert unit quaternions (N, 4) in wxyz order to rotation matrices (N, 3, 3)."""
    q = quats / (quats.norm(dim=-1, keepdim=True).clamp(min=1e-8))
    w, x, y, z = q[:, 0], q[:, 1], q[:, 2], q[:, 3]
    r00 = 1.0 - 2.0 * (y * y + z * z)
    r01 = 2.0 * (x * y - w * z)
    r02 = 2.0 * (x * z + w * y)
    r10 = 2.0 * (x * y + w * z)
    r11 = 1.0 - 2.0 * (x * x + z * z)
    r12 = 2.0 * (y * z - w * x)
    r20 = 2.0 * (x * z - w * y)
    r21 = 2.0 * (y * z + w * x)
    r22 = 1.0 - 2.0 * (x * x + y * y)
    return torch.stack(
        [
            torch.stack([r00, r01, r02], dim=-1),
            torch.stack([r10, r11, r12], dim=-1),
            torch.stack([r20, r21, r22], dim=-1),
        ],
        dim=-2,
    )


def project_and_rasterize_3dgs(
    means: torch.Tensor,
    scales: torch.Tensor,
    quats_wxyz: torch.Tensor,
    colors_rgb01: torch.Tensor,
    opacities: torch.Tensor,
    R_cw: torch.Tensor,
    t_cw: torch.Tensor,
    fx: float,
    fy: float,
    cx: float,
    cy: float,
    width: int,
    height: int,
    bg_color: tuple[float, float, float] = (0.055, 0.071, 0.102),
    z_near: float = 0.12,
    max_radius_px: float = 96.0,
    retain_xy_grad: bool = False,
    sh_rest: torch.Tensor | None = None,
    sh_degree: int = 0,
    cam_center_w: torch.Tensor | None = None,
    record_abs_grad: bool = False,
    use_mip_filter: bool = True,
    record_max_w: bool = False,
) -> dict[str, Any]:
    """Differentiable EWA 3D->2D projection + Warp tile rasterization.

    Returns dict with:
      `rgb` (H,W,3), `alpha` (H,W), `expected_depth` (H,W), `depth` (H,W normalized),
      `distortion` (H,W), `vis_idx`, `xy`, `radii`, `abs_grad_holder`.
    """
    pts_c = means @ R_cw.T + t_cw
    tz = pts_c[:, 2]

    in_front = tz > z_near
    u_all = fx * pts_c[:, 0] / tz.clamp(min=z_near) + cx
    v_all = fy * pts_c[:, 1] / tz.clamp(min=z_near) + cy
    vis_mask = (
        in_front
        & (opacities > 0.004)
        & (u_all > -max_radius_px)
        & (u_all < float(width) + max_radius_px)
        & (v_all > -max_radius_px)
        & (v_all < float(height) + max_radius_px)
    )
    vis_idx = torch.nonzero(vis_mask, as_tuple=False).squeeze(-1)

    if vis_idx.numel() == 0:
        bg_t = torch.tensor(bg_color, device=means.device, dtype=torch.float32)
        z0 = torch.zeros((height, width), device=means.device, dtype=torch.float32)
        return {
            "rgb": bg_t.view(1, 1, 3).expand(height, width, 3).contiguous(),
            "alpha": z0,
            "expected_depth": z0,
            "depth": z0,
            "distortion": z0,
            "vis_idx": vis_idx,
            "xy": torch.zeros((0, 2), device=means.device, dtype=torch.float32),
            "radii": torch.zeros((0,), device=means.device, dtype=torch.float32),
            "abs_grad_holder": [],
            "max_w_holder": [],
        }

    pc = pts_c[vis_idx]
    tx, ty, z = pc[:, 0], pc[:, 1], pc[:, 2]
    inv_z = 1.0 / z
    xy = torch.stack([fx * tx * inv_z + cx, fy * ty * inv_z + cy], dim=-1)
    if retain_xy_grad and xy.requires_grad:
        xy.retain_grad()

    lim_x = 1.3 * max(cx, float(width) - cx) / max(fx, 1.0)
    lim_y = 1.3 * max(cy, float(height) - cy) / max(fy, 1.0)
    tx_c = torch.clamp(tx * inv_z, -lim_x, lim_x) * z
    ty_c = torch.clamp(ty * inv_z, -lim_y, lim_y) * z
    inv_z2 = inv_z * inv_z

    zeros = torch.zeros_like(z)
    J = torch.stack(
        [
            torch.stack([fx * inv_z, zeros, -fx * tx_c * inv_z2], dim=-1),
            torch.stack([zeros, fy * inv_z, -fy * ty_c * inv_z2], dim=-1),
        ],
        dim=-2,
    )

    R_g = quat_wxyz_to_rotmat(quats_wxyz[vis_idx])
    M_g = R_g * scales[vis_idx].unsqueeze(-2)
    W_cam = torch.matmul(J, R_cw.unsqueeze(0))
    T_mat = torch.matmul(W_cam, M_g)
    cov2d = torch.matmul(T_mat, T_mat.transpose(-1, -2))

    # Mip-Splatting [CVPR 2024]: 0.3 px^2 low-pass filter + 2D opacity attenuation factor
    a_raw = cov2d[:, 0, 0]
    b = cov2d[:, 0, 1]
    c_raw = cov2d[:, 1, 1]
    a = a_raw + 0.3
    c = c_raw + 0.3
    det = (a * c - b * b).clamp(min=1e-6)
    inv_det = 1.0 / det
    conic = torch.stack([c * inv_det, -b * inv_det, a * inv_det], dim=-1)

    vis_opac = opacities[vis_idx]
    if use_mip_filter:
        det_raw = (a_raw * c_raw - b * b).clamp(min=0.0)
        mip_comp = torch.sqrt((det_raw / det).clamp(min=1e-4, max=1.0))
        vis_opac = vis_opac * mip_comp

    with torch.no_grad():
        mid = 0.5 * (a + c)
        disc = torch.sqrt(torch.clamp(mid * mid - det, min=0.1))
        lam_max = mid + disc
        radii = torch.ceil(3.0 * torch.sqrt(lam_max)).clamp(min=1.0, max=max_radius_px)

    # View-dependent SH color evaluation if sh_rest is supplied
    vis_colors = colors_rgb01[vis_idx]
    if sh_rest is not None and sh_degree >= 1:
        if cam_center_w is None:
            cam_c = -(R_cw.T @ t_cw)
        else:
            cam_c = cam_center_w
        dirs = means[vis_idx] - cam_c.unsqueeze(0)
        dirs = dirs / dirs.norm(dim=-1, keepdim=True).clamp(min=1e-6)
        vis_colors = eval_sh_colors(vis_colors, sh_rest[vis_idx], dirs, active_degree=sh_degree)

    abs_holder: list[torch.Tensor] | None = [] if record_abs_grad else None
    max_w_holder: list[torch.Tensor] | None = [] if record_max_w else None
    rgb, alpha, exp_depth, dist = _WarpRasterizeFn.apply(
        xy,
        conic,
        vis_colors,
        vis_opac,
        z,
        radii,
        int(width),
        int(height),
        bg_color,
        abs_holder,
        max_w_holder,
    )
    norm_depth = torch.where(alpha > 1e-4, exp_depth / alpha.clamp(min=1e-4), torch.zeros_like(exp_depth))

    return {
        "rgb": rgb,
        "alpha": alpha,
        "expected_depth": exp_depth,
        "depth": norm_depth,
        "distortion": dist,
        "vis_idx": vis_idx,
        "xy": xy,
        "radii": radii,
        "abs_grad_holder": abs_holder if abs_holder is not None else [],
        "max_w_holder": max_w_holder if max_w_holder is not None else [],
    }


def render_splats_3dgs(
    means: torch.Tensor | np.ndarray,
    scales: torch.Tensor | np.ndarray,
    quats_wxyz: torch.Tensor | np.ndarray,
    colors: torch.Tensor | np.ndarray,
    opacities: torch.Tensor | np.ndarray,
    pose_wc: np.ndarray,
    intr: CameraIntrinsics,
    width: int | None = None,
    height: int | None = None,
    bg_color: tuple[float, float, float] = (0.055, 0.071, 0.102),
    device: torch.device | None = None,
    sh_rest: torch.Tensor | np.ndarray | None = None,
    sh_degree: int = 0,
) -> tuple[np.ndarray, np.ndarray, np.ndarray, float]:
    """Fast GPU inference render of 3DGS splats to (rgb_u8, depth_m, alpha_f32, render_ms)."""
    dev = device if device is not None else torch.device("cuda" if torch.cuda.is_available() else "cpu")
    w = int(width) if width is not None else intr.width
    h = int(height) if height is not None else intr.height
    intr_use = intr if (w == intr.width and h == intr.height) else intr.scaled(w, h)

    def _to_t(x: torch.Tensor | np.ndarray, scale_u8: bool = False) -> torch.Tensor:
        if isinstance(x, torch.Tensor):
            t = x.to(device=dev, dtype=torch.float32)
        else:
            t = torch.from_numpy(np.asarray(x)).to(device=dev, dtype=torch.float32)
        if scale_u8 and t.max() > 1.5:
            t = t / 255.0
        return t

    means_t = _to_t(means)
    scales_t = _to_t(scales)
    quats_t = _to_t(quats_wxyz)
    cols_t = _to_t(colors, scale_u8=True)
    opac_t = _to_t(opacities)
    sh_t = _to_t(sh_rest) if sh_rest is not None else None

    pose_wc_arr = np.asarray(pose_wc, dtype=np.float64).reshape(4, 4)
    pose_cw = np.linalg.inv(pose_wc_arr)
    R_cw = torch.from_numpy(pose_cw[:3, :3]).to(device=dev, dtype=torch.float32)
    t_cw = torch.from_numpy(pose_cw[:3, 3]).to(device=dev, dtype=torch.float32)
    cam_center_w = torch.from_numpy(pose_wc_arr[:3, 3]).to(device=dev, dtype=torch.float32)

    if dev.type == "cuda":
        torch.cuda.synchronize()
    t0 = time.perf_counter()
    with torch.inference_mode():
        out = project_and_rasterize_3dgs(
            means=means_t,
            scales=scales_t,
            quats_wxyz=quats_t,
            colors_rgb01=cols_t,
            opacities=opac_t,
            R_cw=R_cw,
            t_cw=t_cw,
            fx=intr_use.fx,
            fy=intr_use.fy,
            cx=intr_use.cx,
            cy=intr_use.cy,
            width=w,
            height=h,
            bg_color=bg_color,
            sh_rest=sh_t,
            sh_degree=sh_degree if sh_t is not None else 0,
            cam_center_w=cam_center_w,
        )
    if dev.type == "cuda":
        torch.cuda.synchronize()
    render_ms = (time.perf_counter() - t0) * 1000.0

    rgb_u8 = (out["rgb"].clamp(0.0, 1.0) * 255.0).round().to(torch.uint8).cpu().numpy()
    depth_m = out["depth"].cpu().numpy().astype(np.float32)
    alpha = out["alpha"].cpu().numpy().astype(np.float32)
    return rgb_u8, depth_m, alpha, render_ms
