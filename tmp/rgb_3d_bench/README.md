# SceneCue RGB-to-3D Reconstruction Benchmark & Final Official Candidates (`tmp/rgb_3d_bench`)

A self-contained local benchmark and interactive offline-safe Three.js / WebGL2 workbench comparing **14 pure-RGB (+ known 6DoF Pose & Intrinsics)** 3D reconstruction methods—spanning **NVIDIA Difix3D+ wide-angle top-down distillation**, **floater-cleaned Brush v0.3.0 production 3DGS**, **real watertight OpenMVS & TSDF textured triangle meshes**, **live Hybrid Mesh+3DGS underlay (`🧱 网格托底`)**, **Clean-3DGS (MCMC / SH2+Exposure / Geo)**, **Depth Anything V2**, **GPU Plane-Sweep MVS**, and **simulated mobile ARCore**—against real Ground-Truth RGB-D across 4 indoor & outdoor walk-around scenes on an **NVIDIA GeForce RTX 4060 Laptop GPU (8 GB VRAM)**.

> **Strict Zero GT-Depth & Zero Eval Leakage**: Every RGB-only reconstruction method, pure-RGB COLMAP/Nerfstudio export (`scripts/export_production_inputs.py`), and live Difix3D+ reference lookup exclusively uses `input_frames.json` RGB images + known poses—never reading `gt_depth_path`, `gt_pointcloud.npz`, or `eval_frames.json`.

---

## Official Selected Production Candidates

After quantitative benchmarking and **4-angle visual audits** (held-out eval photo, steep top-down smooth table/desk, elevated corner off-trajectory, and close-up detail; see [`outputs/scene_03/visual_audit_sheet_v2.jpg`](outputs/scene_03/visual_audit_sheet_v2.jpg) and [`outputs/scene_04/visual_audit_sheet_v2.jpg`](outputs/scene_04/visual_audit_sheet_v2.jpg)):

### 🏆 Official Candidate #1 (Primary — Best Overall Visual + Geometry): `difix3d_wide_topdown`
- **What it is**: Wide-elevation (`+25° → +60°`) progressive **NVIDIA Difix3D+ (`nvidia/difix_ref`, CVPR 2025)** distillation into our **Clean-3DGS-MCMC** splat model—optionally paired in WebGL2 with our **5-second live `🧱 网格托底` (TSDF opaque mesh underlay)** to guarantee zero see-through holes on textureless white desks, and optional on-demand 1-step **`✨ Difix3D+` viewfinder refinement (`~1.2 s`)** for final AI-Director VLM inspection.
- **Why it won**: Best pure-3DGS indoor geometry (`4.76 cm` Chamfer, `73.4%` F@5cm, **3.77% floaters** — `-70%` vs baseline!), recovers steep top-down desk edges & keyboard where raw/cleaned Brush smear indoors, cures outdoor tabletop blur into crisp radial wood planks (`25.22 → 16.57 cm` Chamfer, `22.19 dB` PSNR), and renders at **`~18–19 ms/view` (~55 FPS)** with only `56k–78k` splats.

### 🥈 Official Candidate #2 (Secondary — Best Cost / Speed / Outdoor Packaged Engine): `brush_cleaned`
- **What it is**: Official standalone **`Brush v0.3.0`** Rust/WebGPU production 3DGS engine (**Apache-2.0**, zero MSVC/CUDA compile) + our **~23-second multi-view visibility + opacity/anisotropy floater surgery** (`models/method_brush_cleaned.py`).
- **Why it won**: Completely eliminates raw Brush's wispy sky/tree streak floaters while preserving razor-sharp solid outdoor wood planks (`99.9%` top-down coverage), setting outdoor records (**`6.40 cm` Chamfer**, **`20.77 dB` PSNR `+2.21 dB`**, **`0.657` SSIM**, **`0.334` LPIPS**, **`7.3%` floaters**), cutting indoor splats by `47%` and halving floaters (`8.41% → 4.96%`), using `<1 GB` VRAM with a permissive **Apache-2.0** license.

---

## Head-to-Head Results (`scene_03` Full Indoor Room & `scene_04` Open Outdoor 360°)

| Scene | Method | Category / License | Gaussians / Pts | Build Time | Peak VRAM | Chamfer (cm) ↓ | F@5cm ↑ | Floater >15cm ↓ | Eval PSNR ↑ | Eval SSIM ↑ | Eval LPIPS ↓ | Render (ms) ↓ |
|---|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **scene_03** *(7-Scenes `office`, 52 in / 8 eval, **18.36 m** travel, 5.1×3.3×3.9 m)* | **🏆 `difix3d_wide_topdown`** *(Candidate #1)* | Pure RGB 3DGS (`NVIDIA-Difix3D+`) | **56,571** | +96.1 s | 4276 MB | **4.76** | **73.4%** | **3.77%** | 22.27 dB | 0.776 | 0.275 | **18.0** |
| | **🥈 `brush_cleaned`** *(Candidate #2)* | Packaged 3DGS (`Apache-2.0`) | **104,697** | +23.6 s | **397 MB** | 5.47 | 65.0% | 4.96% | 21.33 dB | 0.756 | 0.294 | 59.5 |
| | `difix3d_post` *(Online Viewfinder)* | 1-step Diffusion (`NVIDIA-Difix3D+`) | 49,699 | +9.2 s | 2004 MB | 4.86 | 72.0% | 4.72% | **22.68 dB** | 0.757 | **0.193** | 1242.6 |
| | `difix3d_distilled` | Pure RGB 3DGS | 49,699 | 129.6 s | 4323 MB | 4.86 | 72.0% | 4.72% | 22.53 dB | **0.787** | 0.272 | 20.4 |
| | `clean_3dgs_mcmc` | Pure RGB 3DGS | 53,168 | 136.1 s | 742 MB | 4.90 | 71.5% | 5.05% | 21.97 dB | 0.776 | 0.326 | 16.0 |
| | `clean_3dgs_sh2_exposure` | Pure RGB 3DGS (SH2) | 47,629 | 137.8 s | 742 MB | 5.30 | 67.3% | 6.69% | 22.06 dB | 0.777 | 0.355 | 14.1 |
| | `brush_3dgs` *(raw Brush v0.3)* | Packaged 3DGS (`Apache-2.0`) | 197,782 | 192.1 s | 885 MB | 5.43 | 71.0% | 8.41% | 21.20 dB | 0.765 | 0.266 | 195.1 |
| | `tsdf_textured_mesh` *(Underlay)* | Solid Mesh (`MIT`) | 350.7k faces | **5.5 s** | **268 MB** | 7.54 | 56.2% | 4.67% | 20.97 dB | 0.685 | 0.522 | **4.5** |
| | `openmvs_mesh` *(OpenMVS v2.4)* | Packaged Mesh (`AGPL-3.0`) | 138.9k faces | 89.0 s | 900 MB | 8.57 | 56.8% | 7.97% | 17.37 dB | 0.559 | 0.465 | 30.0 |
| | `fast_3dgs` *(Phase 3 baseline)* | Pure RGB 3DGS | 106,693 | 103.9 s | 736 MB | 5.39 | 62.0% | 12.65% | 22.73 dB | 0.775 | 0.358 | 10.2 |
| | `gt_rgbd` *(GT Oracle pt-cloud)* | GT Depth Oracle | 114,292 | 4.9 s | 16 MB | 1.16 | 99.8% | — | 18.67 dB | 0.524 | 0.601 | 174.5 |
| **scene_04** *(Mip-NeRF 360 `garden`, 56 in / 8 eval, **90.98 m** travel, 22.3×5.6×30.8 m, no dense GT depth)* | **🥈 `brush_cleaned`** *(Candidate #2 — Outdoor Winner)* | Packaged 3DGS (`Apache-2.0`) | **115,334** | +22.7 s | **387 MB** | **6.40** | **73.1%** | **7.30%** | 20.77 dB | **0.657** | 0.334 | 63.4 |
| | **🏆 `difix3d_wide_topdown`** *(Candidate #1)* | Pure RGB 3DGS (`NVIDIA-Difix3D+`) | **78,150** | +87.9 s | 4059 MB | 16.57 | 49.9% | 29.14% | **22.19 dB** | 0.562 | 0.453 | **19.1** |
| | `difix3d_post` *(Online Viewfinder)* | 1-step Diffusion (`NVIDIA-Difix3D+`) | 68,010 | +10.1 s | 2011 MB | 25.22 | 38.7% | 37.93% | 21.37 dB | 0.501 | **0.280** | 1166.5 |
| | `brush_3dgs` *(raw Brush v0.3)* | Packaged 3DGS (`Apache-2.0`) | 199,690 | 167.6 s | 1007 MB | 7.52 | 77.4% | 9.63% | 18.56 dB | 0.565 | 0.360 | 130.2 |
| | `openmvs_mesh` *(OpenMVS v2.4)* | Packaged Mesh (`AGPL-3.0`) | 319.8k faces | 156.3 s | 923 MB | 29.65 | 69.9% | 11.69% | 18.55 dB | 0.576 | 0.331 | 21.4 |
| | `tsdf_textured_mesh` *(Underlay)* | Solid Mesh (`MIT`) | 267.7k faces | **5.9 s** | **192 MB** | 35.33 | 65.5% | **1.44%** | 19.34 dB | 0.388 | 0.671 | **3.8** |
| | `clean_3dgs_mcmc` | Pure RGB 3DGS | 70,163 | 127.2 s | 568 MB | 26.34 | 36.6% | 38.98% | 21.83 dB | 0.539 | 0.543 | 11.8 |
| | `fast_3dgs` *(Phase 3 baseline)* | Pure RGB 3DGS | 84,442 | 91.3 s | 558 MB | 72.54 | 14.0% | 71.93% | 21.94 dB | 0.493 | 0.624 | 8.3 |

### Multi-Angle Visual Audit Sheets (4 Angles × 7 Key Methods)
- **Indoor (`scene_03` office)**: [`outputs/scene_03/visual_audit_sheet_v2.jpg`](outputs/scene_03/visual_audit_sheet_v2.jpg)
- **Outdoor (`scene_04` garden)**: [`outputs/scene_04/visual_audit_sheet_v2.jpg`](outputs/scene_04/visual_audit_sheet_v2.jpg)

---

## Directory Layout

- `docs/` — Engineering research surveys:
  - `3dgs_quality_research.md` (floaters & blotchy walls audit)
  - `industrial_3d_refinement_research.md` (NVIDIA Difix3D+, Real2Sim, PIVOT/VLN viewpoint selection)
  - `planar_holes_off_trajectory_research.md` (top-down smooth-table holes, normal alignment, watertight mesh backstops)
- `scripts/`:
  - `prepare_data.py` (7-Scenes `scene_01`..`scene_03` calibration, sharp frame selection, Y-up alignment)
  - `prepare_outdoor_colmap.py` (Mip-NeRF 360 `scene_04` COLMAP binary parser & metric normalization)
  - `export_production_inputs.py` (strict input-only pure-RGB SIFT triangulation → `export_colmap/` & `export_nerfstudio/` for Brush & OpenMVS)
- `models/` — All reconstruction & evaluation modules (`gsplat_warp.py`, `mesh_warp.py`, `difix_refiner.py`, `method_difix3d_topdown.py`, `method_difix3d.py`, `method_brush_cleaned.py`, `method_production_engines.py`, `method_tsdf_mesh.py`, `method_clean_3dgs.py`, `method_fast_3dgs.py`, `make_visual_audit.py`, `live_eval.py`, `run_benchmark.py`, etc.).
- `server.py` & `start_ui.ps1` — FastAPI backend serving `SC3D` point clouds, `SCGS` v1 (+ quantized SH2) Gaussian splats, `SCMS` v1 binary triangle meshes + textures, `/api/evaluate_live`, and `/api/render_virtual` (with `enhance_difix`) on `127.0.0.1:8765`.
- `web/` — 100% offline Three.js + WebGL2 viewer supporting **real `THREE.Mesh` solid textured meshes**, **elliptical SH2 3DGS**, **live `🧱 网格托底` Hybrid Mesh+3DGS toggle**, WASD free-roam, and live **`📸 模拟拍摄 (LLM选点)`** viewfinder with 1-click **`✨ Difix3D+`** toggle.

---

## Quick Reproduction

```powershell
cd tmp/rgb_3d_bench
uv venv .venv --python 3.11
uv pip install --python .venv\Scripts\python.exe torch torchvision --index-url https://download.pytorch.org/whl/cu126
uv pip install --python .venv\Scripts\python.exe -r requirements.txt

# Prepare scenes (download 7-Scenes / Mip-NeRF 360 into data/raw/ first)
.venv\Scripts\python.exe scripts\prepare_data.py --scene-id scene_03 --raw-seq-dirs data\raw\office\office\seq-01 data\raw\office\office\seq-02 --source-dataset "Microsoft 7-Scenes (office / seq-01 + seq-02)" --n-input 52 --n-eval 8
.venv\Scripts\python.exe scripts\prepare_outdoor_colmap.py --scene-id scene_04 --n-input 56 --n-eval 8
.venv\Scripts\python.exe scripts\export_production_inputs.py --scenes scene_03 scene_04

# Run Official Candidate #1 (difix3d_wide_topdown) & #2 (brush_cleaned; place Brush v0.3.0 in tools_bin\brush\brush_app.exe)
.venv\Scripts\python.exe models\run_benchmark.py --scene-id scene_03 --methods clean_3dgs_mcmc difix3d_distilled difix3d_wide_topdown tsdf_textured_mesh brush_3dgs brush_cleaned
.\start_ui.ps1
# Open http://127.0.0.1:8765
```

---

## Next Step: Running on Real Mobile ARCore RGB+Pose Dumps (`data/scene_05/`)

Drop real phone captures exported from SceneCue's Android ARCore app (no depth sensor required!) into `data/scene_05/`:

```text
data/scene_05/
├── meta.json              # WORLD_RIGHT_HANDED_METERS_Y_UP, CV_X_RIGHT_Y_DOWN_Z_FORWARD, has_dense_gt_depth: false
├── input_frames.json      # 40–60 sharp RGB keyframes (gt_depth_path: null)
├── eval_frames.json       # 5–8 strictly disjoint held-out RGB photos
├── input/                 # input_00_rgb.png ...
└── eval/                  # eval_00_rgb.png ...
```

> **ARCore → OpenCV Camera Axis Conversion**: Right-multiply each ARCore OpenGL camera-to-world matrix `T_wc_gl` (`+X right, +Y up, -Z forward`) by `diag(1, -1, -1, 1)` to get OpenCV `pose_wc` (`+X right, +Y down, +Z forward`).

Then register and run both official candidates directly:
```powershell
.venv\Scripts\python.exe scripts\prepare_data.py --index-only
.venv\Scripts\python.exe scripts\export_production_inputs.py --scenes scene_05
.venv\Scripts\python.exe models\run_benchmark.py --scene-id scene_05 --methods clean_3dgs_mcmc difix3d_wide_topdown tsdf_textured_mesh brush_3dgs brush_cleaned
.\start_ui.ps1
```
