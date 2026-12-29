# Solving Off-Trajectory & Top-Down Smooth-Surface Holes in 3DGS ("斜着看没问题，俯视就镂空")

**Symptom**: On `scene_03` (`office`) and `scene_04` (`garden`), renders near the original camera trajectory look clean and solid, but when moving **off-trajectory**—especially **looking straight down (top-down) onto a smooth, textureless table** that was only captured at grazing angles (~20°–35° elevation)—the tabletop breaks into **see-through slits / hollow holes**.

---

## 1. Exact Root Cause (Why Grazing-Angle Capture Causes Top-Down Holes)

1. **Tilted-Pancake Edge-On Disappearance**: Under grazing-angle training views alone, flat surfels (`s_min ~ 2–4 mm`) can tilt their normals partially toward the camera and still project as completely opaque ellipses. From 90° top-down, you view those tilted disks **edge-on**, revealing paper-thin slits between splats.
2. **Foreshortening Sparsity + Zero Photometric Gradient**: At 25° elevation, `10 cm` of tabletop depth foreshortens to `4.2 cm` on screen, so fewer splats are seeded along the depth axis. Because a smooth table has near-zero RGB gradient, standard densification never splits sparse tabletop splats—and sparsity pruning (`clean_3dgs_mcmc` / `difix3d_distilled` at ~50k splats) strips overlapping splats down to the minimum needed for grazing views only.
3. **Training Pose Coverage Gap**: Phase 5 `difix3d_distilled` only sampled mild perturbations (`dt ~ 0.12–0.25 m`, `dtheta ~ 5°–10°`), so **no steep/top-down pitch views** were ever rendered, cleaned, or supervised.

---

## 2. Survey of Mature Open-Source Methods (Windows + RTX 4060 8 GB Feasibility)

### Family A: Planar / Normal-Regularized 2DGS & 3DGS
| Method & Venue | Repo | How It Fixes Smooth-Table Holes | Windows + 8 GB Feasibility | Caveats |
|---|---|---|---|---|
| **DN-Splatter** (Nerfstudio / CVPR 2025) | `maturk/dn-splatter` | Supervises 3DGS with **DSINE / Omnidata** monocular normals + depth; enforces aligned planar normals on textureless tables/walls. | **Repo: Medium** (Nerfstudio/`gsplat` prefers WSL2). **DSINE normal loss in our Warp 3DGS: High!** (~300 MB pure PyTorch, ~15 ms/frame). | Normal alignment fixes tilted pancakes, but doesn't by itself fill completely unobserved shadows/gaps. |
| **PGSR** (IEEE TVCG 2024) | `zju3dv/PGSR` | Flattens 3DGS into planar disks + unbiased multi-view depth & normal consistency + single-view planar normal loss. | **Repo: Low native Windows** (custom CUDA ext). **Algorithm: High** (already partially in our Warp 3DGS; add explicit normal consistency). | Still relies on multi-view photometric support; sparse grazing regions need normal prior or reseeding. |
| **2DGS** (SIGGRAPH 2024) | `hbb1/2d-gaussian-splatting` | Replaces 3D ellipsoids with oriented 2D disks + depth distortion + depth-normal consistency + TSDF mesh extraction. | **Repo: Low native Windows** (custom CUDA `diff-surfel-rasterization`). | Same grazing-angle sparsity issue unless paired with TSDF mesh extraction or normal priors. |
| **GaussianPro** (ICML 2024) | `kcheng1021/GaussianPro` | Progressive multi-view patch-match propagation explicitly seeds new planar Gaussians across **textureless tables/walls** where SfM/densification fails. | **Repo: Low native Windows** (CUDA ext). **Planar depth-propagation seeding: High** (portable in pure PyTorch/CUDA). | Specifically designed for textureless smooth surfaces; huge win when paired with normal alignment. |
| **PlanarGS** / **GeoGaussian** (2024–2025) | `planargs.github.io` / `yanyan-li/GeoGaussian` | Enforces explicit piecewise-planar / co-planar surfel alignment & densification on walls/tables/floors. | **Repos: Low native Windows** (Linux CUDA exts + heavy VLM seg in PlanarGS). | Core RANSAC/local-plane co-planarity snap is easy to port in ~60 lines of Python. |

### Family B: Watertight Surface / Mesh + Hybrid 3DGS (Guaranteed 0% See-Through!)
| Method & Venue | Repo | How It Fixes Smooth-Table Holes | Windows + 8 GB Feasibility | Caveats |
|---|---|---|---|---|
| **SuGaR** (CVPR 2024) & **Gaussian Frosting** (ECCV 2024) | `Anttwo/SuGaR` (`TonyDua/SuGaR-Windows`), `Anttwo/frosting` | Extracts a **watertight Poisson mesh** from aligned Gaussians, then binds a dense surface layer of flat Gaussians directly onto every mesh triangle (Frosting adds volumetric thickness for foliage). | **Full repos: Medium-Low** (MSVC compile issues on `simple-knn`/PyTorch3D; tight on 8 GB). **Concept via Open3D/SciPy + Warp 3DGS: High!** | Binding surfels to a watertight mesh **mathematically eliminates top-down holes** on smooth tables! |
| **GOF** (Gaussian Opacity Fields, SIGGRAPH Asia 2024) | `autonomousvision/gaussian-opacity-fields` | Defines ray-traced 3D opacity field + **Marching Tetrahedra** for hole-free unbounded meshes. | **Low on native Windows + 8 GB** (custom CUDA ray-tracer + heavy Tetrahedra memory). | Overkill vs TSDF/Poisson on 8 GB laptop GPU. |
| **GSDF / NeuS2 / BakedSDF** | Various (`vcai/NeuS2`, etc.) | Joint neural SDF + 3DGS forces a single watertight zero-level set across smooth tables & walls. | **Low on native Windows** (`tiny-cuda-nn` MSVC compile friction; slower training). | Great geometry, heavier tooling than TSDF+3DGS hybrid. |
| **TSDF / Screened Poisson Mesh + Multi-View Texture Baking (or Mesh-Backed 3DGS)** | `open3d` (prebuilt Windows wheel!) + PyTorch | Fuse our clean `difix3d_distilled` rendered depths into a **watertight TSDF/Poisson mesh**, bake crisp photo textures or **seed dense face-aligned surfels onto every triangle**. | **Very High (100% native Windows, <1 GB VRAM, ~15 s!)** | Zero see-through holes on tables/walls; keep 3DGS splats on top for thin clutter/foliage/speculars. |

### Family C: Wide-Extrapolation Generative Completion
| Method & Venue | Repo | How It Fixes Smooth-Table Holes | Windows + 8 GB Feasibility | Caveats |
|---|---|---|---|---|
| **Progressive Out-of-Trajectory Difix3D+** (CVPR 2025) | `nvidia/difix_ref` (**already running in our repo!**) | Explicitly renders **elevated / steep-pitch / top-down views**, cleans holes/slits with 1-step `nvidia/difix_ref` (conditioned on nearest `input` frame), and distills back into 3DGS. | **Immediate / 100% Verified (~4.1 GB BF16 on our RTX 4060!)** | Must be paired with **alpha-hole reseeding** (otherwise empty pixels have 0 Gaussians to optimize!) and progressive pitch steps (+25° -> +55°). |
| **ViewCrafter** (2024–2025) | `Drexubery/ViewCrafter` | Video diffusion (DynamiCrafter) generates coherent multi-frame trajectories across large pose jumps. | **Low on 8 GB** (needs ~14–24 GB VRAM; 8 GB requires severe downscale `256–320px` + slow sequential offload). | High hallucination risk on unobserved geometry; much heavier than `difix_ref`. |
| **SEVA** (*Stable Virtual Camera*, CVPR 2025) | `Stability-AI/stable-virtual-camera` | 1.3 B multi-view diffusion generalist for extreme camera extrapolation (360° / top-down). | **Low-Medium on 8 GB** (heavy multi-view attention; requires sequential offload or 4-bit quant, slow). | Over-generates/drifts on exact metric indoor rooms compared to `difix_ref` + real 3DGS anchor. |
| **GenFusion** (CVPR 2025) / **WonderWorld** | `GenFusion` / `KovenYu/WonderWorld` | Closed-loop video diffusion / layered depth outpainting + 3DGS fusion for occluded regions. | **Low on 8 GB** (video diffusion + Marigold depth pipelines target 24–48 GB GPUs). | Not practical for fast local 8 GB iteration. |

---

## 3. Top 2 Highest-ROI Upgrades to Run Next on `scene_03` & `scene_04` (RTX 4060 8 GB)

### Upgrade 1 (Fastest Pure-3DGS Fix — Zero New Dependencies): **Normal-Aligned + Hole-Seeded Wide-Elevation `Difix3D+` (`solid_3dgs_planar`)**
1. **Planar Normal Alignment (`DN-Splatter` / `PGSR` style)**:
   - Align each flat Gaussian's shortest-axis normal $\mathbf{n}_i$ to the rendered depth-gradient normal $\mathbf{n}_{\text{depth}}$ (and optionally **DSINE** pure-PyTorch monocular normals, ~300 MB, zero CUDA build) via $\mathcal{L}_{\text{norm}} = 1 - |\mathbf{n}_i \cdot \mathbf{n}_{\text{target}}|$ ($\lambda_n = 0.05$).
   - Immediately stops tabletop surfels from tilting toward grazing cameras (eliminates edge-on slits!).
2. **Explicit Top-Down / Elevated View Coverage + Planar Alpha-Hole Reseeding**:
   - Synthesize **elevated pitch trajectories** (+25°–40° in Round 1, +45°–65° steep/top-down in Round 2) aimed at horizontal surfaces (tables/desks/floors detected via RANSAC or high-opacity surface clusters, staying inside room bounds).
   - **Critical Trick — Planar Hole Seeding before Distillation**: Wherever an elevated/top-down render has low opacity (`alpha < 0.85`) surrounded by valid surface pixels (`alpha > 0.90`), interpolate depth & normal across the local plane and **directly inject new face-aligned surfels** (`scale_xy` sized to cover gaps with `1.4x` overlap, `scale_z = 2 mm`, normal = plane normal) into the 3DGS cloud!
   - Clean those elevated renders with **`nvidia/difix_ref`** (nearest `input` frame as `ref_image`, zero eval leakage), then distill back with `75%` real `input` views + `25%` elevated Difix views + **top-down alpha coverage loss** $\lambda_{\text{cov}} \cdot \text{mean}(\text{ReLU}(0.98 - \alpha_{\text{elev}}))$!
   - *Cost*: `+60–80 s` on RTX 4060, ~4.1 GB VRAM, 100% compatible with existing `splats.npz` & WebGL2 viewer (~10–15 ms).

### Upgrade 2 (Guaranteed 0% See-Through Industrial Hybrid): **Watertight TSDF/Poisson Mesh-Backed Hybrid 3DGS (`mesh_backed_3dgs` — SuGaR/Frosting-Lite)**
1. **Extract Watertight Base Mesh (~10–15 s, zero CUDA build)**:
   - Fuse our clean `difix3d_distilled` rendered depth maps across all 52–56 `input` frames via **TSDF Volumetric Integration** (e.g., `open3d` Windows wheel or vectorized PyTorch/SciPy marching cubes) -> smooth, watertight triangle mesh of walls, floors, and tabletops.
2. **Bind Planar Base Surfels onto Mesh Triangles (SuGaR-style) OR Render as Opaque Underlay**:
   - **Option 2A (Pure `splats.npz` compatible!)**: For every triangle on smooth planar regions (tables/walls/floors), spawn 1–3 flat surfels locked to the triangle centroid/normal with in-plane radii covering `1.35×` the triangle circumradius and `s_min = 1.5 mm`, initialized from angle-weighted `input` photo colors, then jointly fine-tune colors/opacities for 400 steps (freezing or tightly anchoring normals & `min_scale`). **Result: physically watertight coverage from straight top-down while keeping 100% native `splats.npz`!**
   - **Option 2B (Three.js Hybrid Mesh + 3DGS Underlay)**: Export a lightweight `<2 MB` `.glb`/indexed mesh with baked vertex/photo colors rendered into the Three.js depth buffer *behind* the 3DGS splats — literally **0% see-through holes** from any camera angle in the universe!

### Recommended Execution Priority
- **First**: Implement **Upgrade 1** (Normal Alignment + Planar Alpha-Hole Reseeding + Steep/Top-Down Progressive `Difix3D+`) — zero new libraries, directly patches our existing `difix3d_distilled` pipeline and keeps pure 3DGS representation.
- **Second (if user wants 100% CAD-grade watertight tables/walls)**: Add **Upgrade 2A** (TSDF Mesh-Seeded Planar Base Surfels merged into `splats.npz`) — guarantees zero top-down holes even on completely textureless white desks while preserving photorealistic 3DGS details!
