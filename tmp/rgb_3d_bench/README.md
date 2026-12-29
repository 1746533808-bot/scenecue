# SceneCue RGB-to-3D Reconstruction Benchmark, Clean-3DGS & NVIDIA Difix3D+ Viewer (`tmp/rgb_3d_bench`)

A self-contained local benchmark and interactive offline-safe Three.js / WebGL2 workbench comparing **pure-RGB (+ known 6DoF Pose & Intrinsics)** 3D reconstruction methods—featuring **Phase 5 industrial-grade NVIDIA Difix3D+ (`nvidia/difix_ref`, CVPR 2025)** (`difix3d_distilled`, `difix3d_post` + live 1-click viewfinder refinement), **Phase 4 research-backed Clean-3DGS** (`clean_3dgs_mcmc`, `clean_3dgs_sh2_exposure`, `clean_3dgs_geo`), baseline `fast_3dgs`, **Depth Anything V2 + multi-view metric alignment**, **GPU Plane-Sweep MVS**, and **Hybrid MVS+DA2 Fusion**—against **simulated mobile ARCore depth** and **real Ground-Truth RGB-D** across 4 real indoor & outdoor walk-around scenes.

> **Zero GT-Depth & Eval Leakage Guarantee**: All RGB-only methods (`difix3d_distilled`, `difix3d_post`, `clean_3dgs_mcmc`, `clean_3dgs_sh2_exposure`, `clean_3dgs_geo`, `fast_3dgs`, `depth_anything_v2_aligned`, `gpu_planesweep_mvs`, `hybrid_mvs_da2_fusion`) exclusively call `load_rgb_only_inputs()`—never reading `gt_depth_path` or `eval_frames.json` during training, distillation, or live Difix3D+ reference conditioning.

---

## Phase 4 + Phase 5 Benchmark Results (RTX 4060 Laptop GPU, 8 GB VRAM)

### Recommended Production Candidates
- **🏆 `difix3d_distilled` (Best Pure-3DGS Model — Zero Hallucinated Geometry, ~50 FPS)**: Iteratively distills NVIDIA `Difix3D+` single-step diffusion cleanups (conditioned strictly on nearest `input` frames) back into `clean_3dgs_mcmc`. Improves **both geometry and perceptual sharpness simultaneously** across indoor and outdoor scenes (`scene_03`: `4.86 cm` Chamfer, `72.0%` F@5cm, `4.72%` floaters **-63%**, `22.53 dB` PSNR, `0.787` SSIM, `0.272` LPIPS; `scene_04`: `25.22 cm` Chamfer **-65%**, `38.7%` F@5cm **2.8×**, `22.33 dB` PSNR, `0.552` SSIM, `0.502` LPIPS) while staying a lightweight `50k–68k` splat model (`~18–20 ms` GPU render).
- **✨ `difix3d_post` / Live Viewfinder Toggle (`~1.2 s` on RTX 4060)**: On-demand single-step NVIDIA `Difix3D+` diffusion refiner applied to any free-roam `difix3d_distilled` viewfinder shot for VLM/AI-Director inspection. Achieves near-DSLR perceptual quality (`scene_03` **0.193 LPIPS / 22.68 dB PSNR**; `scene_04` **0.280 LPIPS**). Flagged transparently in UI as *"生成式外观精修 · 仅作视觉参考"* since minor fine micro-texture synthesis can occur on distant foliage/text while macro geometry remains faithful.
- **⚡ `clean_3dgs_mcmc` & `clean_3dgs_sh2_exposure` (Zero-Diffusion Fast Clean-3DGS, `<750 MB` VRAM)**: Best ultra-low-VRAM pure-optimization candidates (`clean_3dgs_mcmc`: `-60%` floaters indoors / `-64%` Chamfer outdoors; `clean_3dgs_sh2_exposure`: cleanest flat-wall TV noise `0.622` with live WebGL2 SH2).

### Full A/B Comparison (`scene_03` Full Indoor Room & `scene_04` Open Outdoor 360°)

| Scene | Method | Pure RGB? | Gaussians / Pts | Time | Peak VRAM | Chamfer (cm) ↓ | F@5cm ↑ | Floater >15cm ↓ | Eval PSNR ↑ | Eval SSIM ↑ | Eval LPIPS ↓ | Render (ms) ↓ |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **scene_03** *(7-Scenes `office`, 52 in / 8 eval, 18.36 m travel, 5.1×3.3×3.9 m)* | **🏆 `difix3d_distilled`** *(Phase 5 3DGS)* | **Yes** | **49,699** | 129.6 s | 4323 MB | **4.86** | **72.0%** | **4.72%** *(-63%)* | 22.53 dB | **0.787** | 0.272 | 20.4 |
| | **✨ `difix3d_post`** *(Phase 5 + 1-step Difix)* | **Yes** | 49,699 | +9.2 s | 2004 MB | 4.86 | 72.0% | 4.72% | 22.68 dB | 0.757 | **0.193** | 1242.6 |
| | `clean_3dgs_mcmc` *(Phase 4)* | Yes | 53,168 | 136.1 s | 742 MB | 4.90 | 71.5% | 5.05% *(-60%)* | 21.97 dB | 0.776 | 0.326 | 16.0 |
| | `clean_3dgs_sh2_exposure` *(Phase 4 SH2)* | Yes | 47,629 | 137.8 s | 742 MB | 5.30 | 67.3% | 6.69% *(-47%)* | 22.06 dB | 0.777 | 0.355 | 14.1 |
| | `clean_3dgs_geo` *(Phase 4)* | Yes | 47,261 | 126.1 s | 736 MB | 5.32 | 66.7% | 7.84% *(-38%)* | 22.01 dB | 0.763 | 0.388 | 12.3 |
| | `fast_3dgs` *(Phase 3 baseline)* | Yes | 106,693 | 103.9 s | 736 MB | 5.39 | 62.0% | 12.65% | **22.73 dB** | 0.775 | 0.358 | **10.2** |
| | `hybrid_mvs_da2_fusion` *(pt-cloud)* | Yes | 114,292 | 52.7 s | 1043 MB | 4.43 | 71.1% | — | 16.40 dB | 0.481 | 0.628 | 190.9 |
| | `depth_anything_v2_aligned` *(pt-cloud)* | Yes | 114,087 | 37.9 s | 742 MB | 5.08 | 63.3% | — | 16.04 dB | 0.473 | 0.636 | 201.8 |
| | `gt_rgbd` *(GT Oracle pt-cloud)* | No | 114,292 | 4.9 s | 16 MB | 1.16 | 99.8% | — | 18.67 dB | 0.524 | 0.601 | 174.5 |
| **scene_04** *(Mip-NeRF 360 `garden`, 56 in / 8 eval, 90.98 m travel, 22.3×5.6×30.8 m, no dense GT depth)* | **🏆 `difix3d_distilled`** *(Phase 5 3DGS)* | **Yes** | **68,010** | 118.8 s | 4099 MB | **25.22** *(-65%)* | **38.7%** *(2.8×)* | **37.93%** *(-47%)* | **22.33 dB** | **0.552** | 0.502 | 18.6 |
| | **✨ `difix3d_post`** *(Phase 5 + 1-step Difix)* | **Yes** | 68,010 | +10.1 s | 2011 MB | 25.22 | 38.7% | 37.93% | 21.37 dB | 0.501 | **0.280** | 1166.5 |
| | `clean_3dgs_mcmc` *(Phase 4)* | Yes | 70,163 | 127.2 s | 568 MB | 26.34 *(-64%)* | 36.6% *(2.6×)* | 38.98% *(-46%)* | 21.83 dB | 0.539 | 0.543 | 11.8 |
| | `clean_3dgs_sh2_exposure` *(Phase 4 SH2)* | Yes | 51,963 | 129.5 s | 568 MB | 40.20 | 18.2% | 58.19% | 21.48 dB | 0.469 | 0.653 | 12.3 |
| | `clean_3dgs_geo` *(Phase 4)* | Yes | 51,231 | 110.2 s | 558 MB | 40.05 | 18.8% | 57.97% | 21.48 dB | 0.467 | 0.654 | 10.8 |
| | `fast_3dgs` *(Phase 3 baseline)* | Yes | 84,442 | 91.3 s | 558 MB | 72.54 | 14.0% | 71.93% | 21.94 dB | 0.493 | 0.624 | **8.3** |
| | `depth_anything_v2_aligned` *(pt-cloud)* | Yes | 93,343 | 46.4 s | 566 MB | 42.03 | 11.4% | — | 15.58 dB | 0.100 | 0.633 | 49.7 |

### Earlier Tabletop Benchmarks (`scene_01` & `scene_02`)
- **`scene_01` (`7-Scenes heads/seq-01`, 16 in / 5 eval)**: `hybrid_mvs_da2_fusion` 15.91 dB / 0.486 SSIM, `depth_anything_v2_aligned` 4.40 cm Chamfer / 68.8% F@5cm, `gpu_planesweep_mvs` 15.17 dB, `arcore_sim_depth` 13.18 dB, `gt_rgbd` 0.38 cm / 17.04 dB.
- **`scene_02` (`7-Scenes chess/seq-01`, 16 in / 5 eval)**: `fast_3dgs` **21.46 dB / 0.714 SSIM / 8.8 ms** vs `hybrid_mvs_da2_fusion` 15.90 dB / 0.430 SSIM, `arcore_sim_depth` 14.48 dB, `gt_rgbd` 16.24 dB.

---

## Directory Layout

- `docs/3dgs_quality_research.md` — Root-cause audit of floaters & blotchy walls + SOTA 2024–2026 survey (2DGS, 3DGS-MCMC, AbsGS, Bilagrid/Exposure, Mip-Splatting, visibility culling).
- `docs/industrial_3d_refinement_research.md` — Industrial generative 3D refinement survey (NVIDIA Difix3D+, ReconX, GenFusion, Real2Sim & zero-shot VLN/PIVOT viewpoint selection on 8 GB GPUs).
- `scripts/prepare_data.py` — Kinect RGB-D photometric calibration, sharp parallax frame selection, Y-up alignment, and GT fusion for 7-Scenes (`scene_01`..`scene_03`).
- `scripts/prepare_outdoor_colmap.py` — COLMAP binary parser & Y-up metric normalizer for Mip-NeRF 360 outdoor `garden` (`scene_04`).
- `models/` — Modular reconstruction methods (`gsplat_warp.py`, `difix_refiner.py`, `method_difix3d.py`, `method_clean_3dgs.py`, `method_fast_3dgs.py`, `method_depth_anything.py`, `method_planesweep_mvs.py`, `method_hybrid_mvs_da2.py`, `method_arcore_sim.py`, `method_gt_rgbd.py`), `run_benchmark.py`, and sub-20ms `live_eval.py` (+ live `enhance_difix=True`).
- `server.py` & `start_ui.ps1` — FastAPI backend serving `SC3D` point clouds, `SCGS` v1 (+ quantized SH2) Gaussian splats, `/api/evaluate_live`, and `/api/render_virtual` (with `enhance_difix`) on `127.0.0.1:8765`.
- `web/` — 100% offline Three.js + WebGL2 premultiplied-alpha / Mip-Splatting / SH2 3DGS viewer (vendored `three.module.js` + `OrbitControls.js`), 2-column Input (RGB+Pose) → Output (WASD free-roam + AI-Director live Difix3D+ viewfinder) UI.
- `data/` & `outputs/` — Lightweight verified JSON metadata (`scenes.json`, `meta.json`, `input_frames.json`, `eval_frames.json`, `summary.json`, `metrics.json`) and held-out `eval_renders/` visual comparisons. Heavy raw datasets, `.venv/`, pretrained weights (`nvidia/difix_ref`, etc.), and `.npz` point clouds/splats are excluded via `.gitignore`.

---

## Quick Reproduction

### 1. Create Python 3.11 Environment (CUDA)

```powershell
cd tmp/rgb_3d_bench
uv venv .venv --python 3.11
uv pip install --python .venv\Scripts\python.exe torch torchvision --index-url https://download.pytorch.org/whl/cu126
uv pip install --python .venv\Scripts\python.exe -r requirements.txt
```

### 2. Prepare Public Datasets & Run Benchmark

```powershell
.venv\Scripts\python.exe scripts\prepare_data.py --scene-id scene_03 --raw-seq-dirs data\raw\office\office\seq-01 data\raw\office\office\seq-02 --source-dataset "Microsoft 7-Scenes (office / seq-01 + seq-02)" --n-input 52 --n-eval 8
.venv\Scripts\python.exe scripts\prepare_outdoor_colmap.py --scene-id scene_04 --n-input 56 --n-eval 8
.venv\Scripts\python.exe models\run_benchmark.py --scene-id scene_03 --methods clean_3dgs_mcmc difix3d_distilled difix3d_post
.\start_ui.ps1
# Open http://127.0.0.1:8765
```

---

## Next Step: Running on Real Mobile ARCore RGB+Pose Dumps (`data/scene_05/`)

To run our Clean-3DGS + Difix3D+ candidates directly on a real phone capture exported from SceneCue's Android ARCore app (zero depth sensor required!), drop the exported keyframes into `data/scene_05/` with this exact schema:

```text
data/scene_05/
├── meta.json
├── input_frames.json      # 40–60 sharp RGB keyframes used for reconstruction
├── eval_frames.json       # 5–8 strictly disjoint held-out RGB photos for real-photo PSNR/SSIM/LPIPS eval
├── input/
│   ├── input_00_rgb.png
│   └── ...
└── eval/
    ├── eval_00_rgb.png
    └── ...
```

### Required JSON Schema

1. **`meta.json`** (`WORLD_RIGHT_HANDED_METERS_Y_UP` — matches ARCore's native Y-up world coordinates directly!):
   ```json
   {
     "scene_id": "scene_05",
     "source_dataset": "Mobile ARCore RGB+Pose Capture",
     "coordinate_system": "WORLD_RIGHT_HANDED_METERS_Y_UP",
     "camera_axes": "CV_X_RIGHT_Y_DOWN_Z_FORWARD",
     "has_dense_gt_depth": false,
     "intrinsics": { "fx": 510.0, "fy": 510.0, "cx": 320.0, "cy": 240.0, "width": 640, "height": 480 },
     "num_input_frames": 48,
     "num_eval_frames": 6
   }
   ```
   > **ARCore → OpenCV Camera Axis Conversion**: ARCore camera poses use OpenGL axes (`+X right, +Y up, -Z forward`). Convert each ARCore `T_wc_gl` (4×4 camera-to-world) to OpenCV camera axes (`+X right, +Y down, +Z forward`) via right-multiplication: `pose_wc = T_wc_gl @ diag(1, -1, -1, 1)`.

2. **`input_frames.json` & `eval_frames.json`**:
   ```json
   [
     {
       "frame_id": "input_00",
       "source_frame": "arcore_000120",
       "rgb_path": "input/input_00_rgb.png",
       "gt_depth_path": null,
       "pose_wc": [[1, 0, 0, 0], [0, 1, 0, 1.4], [0, 0, 1, 0], [0, 0, 0, 1]]
     }
   ]
   ```

3. **Register & Run Clean-3DGS + Difix3D+**:
   Add `scene_05` to `data/scenes.json` (or run `scripts/prepare_data.py --index-only`), then run:
   ```powershell
   .venv\Scripts\python.exe models\run_benchmark.py --scene-id scene_05 --methods clean_3dgs_mcmc difix3d_distilled difix3d_post
   .\start_ui.ps1
   ```
