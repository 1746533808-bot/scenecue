# 3DGS Visual Quality Research & Code Audit: Eliminating Black Floaters and Dirty Walls

**Scope**: Pure-RGB 3DGS pipeline (`rgb_3d_bench/models/gsplat_warp.py` + `method_fast_3dgs.py`, RTX 4060 8 GB, NVIDIA Warp CUDA) evaluated on `scene_03` (7-Scenes `office`, 18.36 m indoor) and `scene_04` (Mip-NeRF 360 `garden`, 90.98 m outdoor).  
**Target Defects**:
1. **Black floaters / dark wispy blobs in mid-air** (*"空间中飘着黑色絮絮"*) visible during free-roam.
2. **Dirty / blotchy / noisy flat walls & surfaces** (*"墙面很脏"*).

---

## 1. Exact Root-Cause Audit of Current Implementation

Line-by-line inspection of [method_fast_3dgs.py](file:///d:/Projects/Projects2026/SceneCue/rgb_3d_bench/models/method_fast_3dgs.py) and [gsplat_warp.py](file:///d:/Projects/Projects2026/SceneCue/rgb_3d_bench/models/gsplat_warp.py) reveals **8 concrete causes** directly responsible for both defects:

| # | Defect | Exact Location | Root Cause | Direct Impact |
|---|---|---|---|---|
| 1 | Black floaters | `method_fast_3dgs.py:239,369` | **Fixed dark training background** `bg_color=(0.055, 0.071, 0.102)` | Semi-transparent near-black splats in empty space or holes match the dark background with near-zero L1 penalty and survive forever as floating black wisps. |
| 2 | Black floaters | `method_fast_3dgs.py:293,404` | **High initial opacity (`0.48`, logit `-0.08`) + zero opacity resets** | DA-V2 unprojection (`min_voxel_points=1`, L183) spawns monocular depth-edge flying pixels; starting them at `0.48` lets them immediately occlude true walls and lock in as floaters. Vanilla 3DGS starts at `0.10` (logit `-2.20`) and resets opacity periodically. |
| 3 | Black floaters + muddy walls | `gsplat_warp.py:397,556` | **Zero depth / distortion backpropagation** (`depths.detach()`, `backward` ignores `grad_out_depth` and `grad_out_alpha`) | No geometric constraint forces multi-layer splats along a ray onto one thin surface; translucent splats stack at 0.5 m / 1.5 m / 2.5 m to average training pixel color and dissolve into wisps off-trajectory. |
| 4 | Black floaters + blurry blotches | `method_fast_3dgs.py:437-462` | **Split bug + no multi-view visibility culling + no near-camera pruning** | (a) `base_means = means[keep_mask]` **keeps split parents unshrunk** while appending only 1 child, leaving huge blurry parent clouds forever; (b) no check for Gaussians seen by `< 2` cameras (`z_near=0.12` allows single-view near-lens blobs); (c) no `L1` opacity sparsity penalty. |
| 5 | Dirty walls | `method_fast_3dgs.py:287-386` | **No per-image exposure / AWB / bilateral grid compensation** | Handheld auto-exposure & AWB drift across frames (especially Kinect `office` and outdoor `garden`) forces the optimizer to paint mottled dark/bright patches onto uniform walls and spawn dark "exposure-fixer" floaters in front of bright cameras. |
| 6 | Dirty walls | `method_fast_3dgs.py:291` | **SH Degree 0 only (pure diffuse RGB)** | View-dependent wall sheen, ceiling lamps, monitors, and glossy desks cannot be modeled by SH0; 3DGS fakes view-dependence by stacking dark & light semi-transparent blobs at staggered depths. |
| 7 | Dirty walls | `method_fast_3dgs.py:382-383` | **Wrong anisotropy regularizer** `ReLU(s_max / s_min - 8.0)` | Penalizing `s_max / s_min` **forbids flat surfel pancakes** ($s_{\min} \ll s_{\text{mid}} \approx s_{\max}$) and keeps Gaussians as fat volumetric potatoes poking unevenly out of walls. Only **in-plane needle ratio** $s_{\max}/s_{\text{mid}}$ should be bounded while $s_{\min}$ is driven toward `0`. |
| 8 | Dirty walls + speckle | `gsplat_warp.py:217,542-544` | **Signed gradient cancellation (no AbsGS) + uncompensated 2D low-pass filter (`+0.3 px²`)** | (a) Signed `grad_xy` cancels on large splats spanning edges/trim, preventing splits; (b) adding `+0.3` to 2D covariance without Mip-Splatting's $\sqrt{\det(\Sigma)/\det(\Sigma+0.3I)}$ opacity compensation dilates distant/grazing splats at full opacity, creating dark speckle/halos. (Also `method_fast_3dgs.py:199` initializes `tri_pts` with hardcoded gray `128`.) |

---

## 2. 2024–2026 SOTA Literature Survey (Actionable Synthesis)

1. **2DGS** (Huang et al., *SIGGRAPH 2024*): Introduced **Depth Distortion Loss** ($\mathcal{L}_d$) and **Depth-Normal Consistency** ($\mathcal{L}_n$) to collapse dispersed volumetric floaters onto crisp surfaces. Crucially, exact $\mathcal{L}_d$ (and its smooth $L_2$ depth-variance sibling) runs in **$O(K)$ single pass** inside a tile rasterizer.
2. **PGSR** (Chen et al., *IEEE TVCG / arXiv 2024*): Achieves 2DGS-level planar walls **inside standard 3DGS** (100% compatible with our WebGL2 3DGS viewer!) by flattening the minimum axis $\min(s_x, s_y, s_z) \to 0$, treating the shortest eigenvector of $R_i$ as the surfel normal $\mathbf{n}_i$, and enforcing unbiased depth-normal consistency.
3. **3DGS-MCMC** (Kheradmand et al., *NeurIPS 2024*): Replaces brittle clone/split/opacity-reset heuristics with **Stochastic Gradient Langevin Dynamics (SGLD)** position noise gated by opacity, **$L_1$ opacity + scale sparsity** (continuously starves mid-air floaters to zero), and **opacity/scale-preserving relocation** that teleports dead floaters onto high-opacity live surfaces under a strict fixed `cap_max` budget.
4. **AbsGS** (Ye et al., *ACM MM 2024*): Fixes **gradient collision** on large splats by accumulating homodirectional absolute gradients $\sum_p |\partial \mathcal{L}_p / \partial \mu_x|, \sum_p |\partial \mathcal{L}_p / \partial \mu_y|$ in the backward rasterizer kernel — 2 lines of Warp code, ~0% overhead.
5. **Mip-Splatting** (Yu et al., *CVPR 2024 Best Student Paper*): Multiplies rendered alpha by the **2D Mip opacity compensation factor** $\sqrt{\det(\Sigma_{2D}) / \det(\Sigma_{2D} + s I)}$ ($s = 0.3\text{ px}^2$) to eliminate sub-pixel dilation speckle and zoom-out darkening.
6. **Bilateral Guided Radiance Field Processing ("Bilagrid")** (Wang et al., *SIGGRAPH Asia 2024* / *Nerfstudio* / *gsplat*) & **PPISP** (NVIDIA, *2025*): Per-image **Bilateral Grid** (3×4 locally-affine color transform indexed by `(x, y, luma)` with 3D TV regularization) or lightweight **Per-Image 3×4 Affine Exposure/AWB** disentangles handheld auto-exposure, white balance, and local tone-mapping from 3D geometry — the #1 proven fix for **dirty/blotchy walls** in real captures.
7. **DNGaussian** (Li et al., *CVPR 2024*) & **Depth-Regularized 3DGS**: Soft global-local normalized monocular depth loss (using our **pure-RGB** DA-V2 depth aligned to SIFT triangulation — zero GT depth!) stabilizes depth on textureless walls where photometric gradients vanish.
8. **Multi-View Visibility Culling & Opacity Reset** (*3DGS / Mini-Splatting / RF-GS 2024–2025*): Pruning Gaussians with `< 2` contributing training views or max blending weight `max_w < 0.02` (plus periodic opacity clamp to `0.01–0.02`) reliably strips single-view near-camera black clouds.
9. **Difix3D+** (Wu et al., *NVIDIA CVPR 2025*): Single-step diffusion enhancer (fine-tuned SD-Turbo) to clean residual artifacts in novel views. High quality, but requires a multi-GB diffusion backbone and adds ~100–300 ms/frame latency — **not** recommended as the core real-time 3D representation for Phase 4 (keep as an optional Phase 5 post-filter for static AI Director viewfinder snapshots).

---

## 3. Exact Equations & Hyperparameters for NVIDIA Warp (`gsplat_warp.py` + `method_fast_3dgs.py`)

### A. Rasterizer Kernel Upgrades (`gsplat_warp.py` — ~45 lines total, <8% overhead)

1. **$O(K)$ Depth Distortion Loss (Exact Forward + Backward in Warp)**  
   Use contracted/log depth $s_k = \log(1 + z_k)$ (works cleanly for both 3 m indoor rooms and 90 m outdoor gardens without far-depth gradient explosion). Let $w_k = \alpha_k T_k$, $A = 1 - T_{\text{final}} = \sum w_k$, $M_1 = \sum w_k s_k$, $M_2 = \sum w_k s_k^2$.
   - **Smooth $L_2$ Depth Distortion (Variance)** per pixel (recommended for stability & 1 extra float in forward):
     $$\mathcal{L}_{\text{dist}}(p) = \frac{1}{2} \sum_{i,j} w_i w_j (s_i - s_j)^2 = A M_2 - M_1^2$$
     Exact weight derivative (always $\ge 0$ — strictly penalizes off-surface splats!):
     $$g_k^{\text{dist}} = \frac{\partial \mathcal{L}_{\text{dist}}}{\partial w_k} = M_2 + A s_k^2 - 2 M_1 s_k = \sum_j w_j (s_k - s_j)^2$$
   - **Exact 2DGS $L_1$ Depth Distortion** (alternative, same $O(K)$ pass using running suffix sums $W_{\text{after}}, S_{\text{after}}$):
     $$\mathcal{L}_{d,L1}(p) = 2 \sum_{i < j} w_i w_j (s_j - s_i), \quad g_k^{L1} = 2\big[(s_k A_{\text{before}} - B_{\text{before}}) + (S_{\text{after}} - s_k W_{\text{after}})\big]$$
   - **Exact $O(K)$ Depth Supervision Backprop** (for pure-RGB DA-V2 depth prior $\hat{d} = M_1^{\text{lin}} / A$):
     $$g_k^{\text{depth}} = \frac{\partial \mathcal{L}}{\partial \hat{d}} \cdot \frac{z_k - \hat{d}}{\max(A, 10^{-4})}, \qquad \frac{\partial \mathcal{L}}{\partial z_k} = w_k \cdot \frac{\partial \mathcal{L}}{\partial \hat{d}} \cdot \frac{1}{\max(A, 10^{-4})}$$
   - **Unified Back-to-Front Alpha Gradient** inside `_rasterize_backward_kernel` (mirrors `C_after` with one scalar `G_after = 0.0`):
     ```python
     # Given combined g_k = lambda_dist * g_k_dist + g_k_depth (per pixel)
     dL_dalpha = T * (wp.dot(dL_dC, c_g - C_after) + (g_k - G_after))
     G_after = g_k * alpha + G_after * (1.0 - alpha)
     ```
     *Hyperparameter*: $\lambda_{\text{dist}} = 0.01$ (indoor `scene_03`) / $0.005$ (outdoor `scene_04`), ramped linearly from `0` after `step = 400` so coarse geometry forms first.

2. **AbsGS Homodirectional Gradient Accumulation** (2 lines in `_rasterize_backward_kernel`):
   ```python
   wp.atomic_add(grad_xy_abs, g, wp.vec2(wp.abs(dL_dmx), wp.abs(dL_dmy)))
   ```
   Use `grad_xy_abs` (normalized by `2/W, 2/H`) exclusively for densification scoring; keep signed `grad_xy` for Adam updates. Threshold: `grad_abs_thr = 0.00045` (indoor) / `0.00055` (outdoor).

3. **Mip-Splatting 2D Opacity Attenuation** (3 lines in `project_and_rasterize_3dgs`):
   ```python
   det_raw = (cov2d[:, 0, 0] * cov2d[:, 1, 1] - b * b).clamp(min=0.0)
   mip_comp = torch.sqrt((det_raw / det).clamp(min=1e-4, max=1.0))
   opac_eff = opacities[vis_idx] * mip_comp
   ```
   (Apply `mip_comp` during both training and inference — and in `web/app.js` WebGL2 vertex shader too!)

4. **Per-Gaussian Contribution Tracking** (for Multi-View Visibility Culling):
   In `_rasterize_forward_kernel`, track `wp.atomic_max(out_max_w, g, w)` (or accumulate `w > 0.02` hit counter). Every `500` steps (and before final export), sweep all training cameras in `no_grad` (~0.4 s for 56 views!) and count `n_views_seen[g]` where `max_w[g] > 0.02` (or `sum_w[g] > 0.25`). **Prune any Gaussian with `n_views_seen < 2`** (except optionally far background `z > 15 m` on outdoor `scene_04`).

---

### B. Training Losses & Regularizers (Pure-RGB, Zero GT-Depth Leakage)

| Term | Formula | Recommended Weight / Setting | Solves |
|---|---|---|---|
| **Random Background** | `bg = Uniform(0,1)^3` per step (or random from `{black, white, random}` with prob `{0.25, 0.25, 0.50}`) | Always ON during training | **#1 black floater killer** |
| **Flat Surfel Scale Reg** (PGSR / 2DGS) | $\mathcal{L}_{\text{flat}} = \text{mean}(\min(s_x, s_y, s_z))$ | $\lambda_{\text{flat}} = 0.05$ (`scene_03`), $0.02$ (`scene_04`) | Eliminates lumpy/dirty walls |
| **In-Plane Needle Reg** | $\mathcal{L}_{\text{needle}} = \text{mean}(\text{ReLU}(s_{\max}/s_{\text{mid}} - 6.0))$ | $\lambda_{\text{needle}} = 10^{-3}$ | Kills thin floating threads while allowing flat disks |
| **Opacity Sparsity** (MCMC / RF-GS) | $\mathcal{L}_{\text{opac}} = \text{mean}(\alpha_i)$ | $\lambda_o = 0.005$ (reg) / $0.01$ (MCMC) | Starves unused mid-air splats |
| **Depth Distortion** (2DGS) | $\mathcal{L}_{\text{dist}} = \text{mean}_p (A M_2 - M_1^2)$ on $s = \log(1+z)$ | $\lambda_{\text{dist}} = 0.01$ (indoor) / $0.005$ (outdoor), start `step >= 400` | Collapses multi-layer wisps onto single surface |
| **Pure-RGB Depth Prior** (DNGaussian) | Smooth-L1 on **log-depth** `|log(d_pred) - log(d_da2_aligned)|` masked by DA-V2 valid edge mask | $\lambda_{\text{depth}} = 0.05 \to 0.01$ cosine decay | Anchors textureless walls & blocks near-lens clouds |
| **Edge-Aware Depth/Normal Smoothness** | $\text{mean}\big(e^{-\gamma \|\nabla I_{\text{gt}}\|_1} (\|\nabla \log \hat{d}\|_1 + (1 - \mathbf{n}_{\text{splat}} \cdot \mathbf{n}_{\text{depth}}))\big)$, $\gamma = 10$ | $\lambda_{\text{smooth}} = 0.02$ (indoor) / $0.008$ (outdoor), `step >= 600` | Makes flat walls razor-clean without blurring edges |
| **Per-Image Exposure / Bilagrid** | Either 3×4 affine `A_i @ C + b_i` ($\lambda_{\text{id}} = 10^{-3}$) **or** Bilagrid `(3, 4, 8, 16, 16)` with 3D TV ($\lambda_{\text{tv}} = 5.0$) + identity anchor ($\lambda_{\text{id}} = 10^{-3}$), start `step >= 250`, mean-centered across views | Apply to `pred_rgb` before L1/SSIM; drop at inference (`I`) | **#1 dirty-wall / AE-blotch killer** |
| **SH Degree 2 (or 1)** | Evaluate `sh_dc + SH_1..2(dir)` in PyTorch before passing `colors_rgb01` to Warp (zero Warp kernel change!). Progressive SH: `deg=0` for `0..400`, `deg=1` for `400..900`, `deg=2` for `900+`; `lr_sh_rest = lr_sh_dc / 20`. | `max_sh_degree = 2` (9 coeffs/ch) | Removes view-dependent multi-layer wall hacks |
| **Clean Initialization** | `min_voxel_points = 2` (drops 1-frame DA-V2 flying outliers!), sample true RGB for `tri_pts`, init opacity **`0.15`** (logit `-1.73`), **fix split bug** (remove parent, insert 2 children with `scale / 1.6`), opacity reset `clamp_max(0.02)` once at `step = 800` (indoor) / `1000` (outdoor). | Plus final multi-view visibility + statistical outlier (kNN) + near-camera prune | Prevents floaters from ever forming |

---

## 4. Recommended 3-Method Benchmark Matrix (RTX 4060 8 GB, ~2–3 min/scene)

Keep baseline `fast_3dgs` untouched for direct A/B comparison, and evaluate **3 distinct research-backed methods**:

1. **`clean_3dgs_geo`** *(Anti-Floater Geometry-Regularized 3DGS — 2DGS + PGSR + AbsGS + DNGaussian)*
   - Fixes all baseline bugs (random BG, init opacity `0.15`, `min_voxel_points=2`, true split replacing parent, opacity reset, multi-view visibility culling `< 2` views, Mip-Splatting 2D opacity compensation).
   - Adds **O(K) Depth Distortion Loss**, **Flat Surfel Reg** ($s_{\min}$) + **In-Plane Needle Reg** ($s_{\max}/s_{\text{mid}}$), **Pure-RGB DA-V2 Log-Depth Prior**, **Edge-Aware Depth Smoothness**, and **AbsGS** densification.
   - *Expected win*: Dramatic drop in mid-air black floaters & depth error; ~100–130 s on RTX 4060.

2. **`clean_3dgs_sh2_exposure`** *(Appearance-Decoupled Clean-Wall 3DGS — Bilagrid/Exposure + SH2 + Clean Geo)*
   - Builds on `clean_3dgs_geo` and adds **Per-Image Bilateral Grid (8×16×16) with 3D TV regularization** (or 3×4 Affine Exposure + local 2D vignetting), **Progressive Spherical Harmonics Degree 2** (computed cleanly in PyTorch before Warp rasterization; export DC or SH1/SH2 to `splats.npz` — keep `colors` as view-averaged/DC RGB for backwards-compatible WebGL2 fallback and optional `sh_rest` for view-dependent GPU viewfinder), and **Depth-Normal Consistency** ($\mathbf{n}_{\text{splat}} =$ min-scale eigenvector of $R_i$).
   - *Expected win*: Cleanest flat walls ("墙面很脏" eliminated), highest PSNR/SSIM on both `scene_03` and `scene_04`; ~120–160 s on RTX 4060.

3. **`clean_3dgs_mcmc`** *(RECOMMENDED 3rd Distinct Algorithm: **3DGS-MCMC [NeurIPS 2024]** + Exposure + Flatness)*
   - **Why MCMC is the #1 highest-ROI 3rd paradigm** (vs. true ray-splat 2DGS which breaks WebGL2 EWA splat compatibility, or Difix3D+ which needs multi-GB diffusion weights and kills 10 ms real-time rendering):
     - Completely replaces heuristic clone/split/opacity-reset with **SGLD exploration noise** ($\mu_i \leftarrow \mu_i + \lambda_{\text{noise}} \cdot \text{lr}_\mu \cdot \sigma(-100(\alpha_i - 0.005)) \cdot R_i S_i \epsilon_i$, $\lambda_{\text{noise}} = 5\times 10^4$ scaled conservatively for 3,000 iters) + **$L_1$ opacity/scale sparsity** ($\lambda_o = 0.01, \lambda_s = 0.005$) + **exact probability-preserving MCMC relocation** every 100 steps (steps `300..2200`) under a fixed `cap_max = 150,000` budget:
       $$\alpha^{\text{new}} = 1 - (1 - \alpha^{\text{old}})^{1/N}, \quad s^{\text{new}} = s^{\text{old}} \cdot \frac{\alpha^{\text{old}}}{\sum_{k=1}^{N} \binom{N}{k} \frac{(-1)^{k-1}}{\sqrt{k}} (\alpha^{\text{new}})^k}$$
     - **Why it shines on our exact problem**: Instead of leaving noisy DA-V2 initialization points stranded in empty air, $\lambda_o$ continuously drives unsupported mid-air points below `0.005` opacity, SGLD shakes low-opacity wisps out of local minima, and relocation **recycles 100% of dead floaters onto real walls and fine furniture** — all in pure PyTorch (~1 ms per relocation), < 1 GB VRAM on RTX 4060, 100% compatible with our WebGL2 viewer!
     - Pair with Random BG + Per-Image 3×4 Affine Exposure + Flatness + Depth Distortion for a super clean, distinct SOTA contender.

---

## 5. Renderer-Side Check Note (for `@web-ui`)

Even with clean splats, check `web/app.js` WebGL2 3DGS shaders for two classic renderer-side "black fringe / dirty wall" traps:
1. **Mip-Splatting 2D opacity compensation** ($\sqrt{\det(\Sigma_{2D}) / \det(\Sigma_{2D} + 0.3 I)}$): without it, distant splats look artificially dark/speckled during free-roam.
2. **Premultiplied alpha blending** (`gl.blendFuncSeparate(gl.ONE, gl.ONE_MINUS_SRC_ALPHA, gl.ONE, gl.ONE_MINUS_SRC_ALPHA)` with `gl_FragColor = vec4(color * alpha, alpha)`) and clean cutoff (`if (alpha < 1.0/255.0) discard;` — avoid harsh high cutoffs that cause dark rings or dark background color bleeding into low-alpha edges).

---

## 6. Recommended Visual Cleanliness Metrics (`metrics.json`)

In addition to PSNR / SSIM / Chamfer, track:
- **`floater_ratio_15cm`** (indoor `scene_03` with GT mesh/PC): % of exported Gaussians $> 15\text{ cm}$ from GT surface (strictly eval-only!).
- **`single_view_floater_ratio`** (both indoor & outdoor): % of exported Gaussians observed with weight $> 0.02$ by `< 2` input cameras.
- **`wall_hf_noise`** (both scenes): high-frequency residual `mean(|Laplacian(pred) - Laplacian(gt)|)` inside low-gradient GT regions (`|grad(gt)| < 0.03`) — directly quantifies *"墙面很脏"*!
- **`mean_min_scale_mm`**: average shortest Gaussian axis (mm) — verifies surfel flattening onto walls.
