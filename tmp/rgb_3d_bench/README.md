# SceneCue RGB-to-3D Reconstruction Benchmark & 3DGS Live Viewer (`tmp/rgb_3d_bench`)

A self-contained local benchmark and interactive offline-safe Three.js / WebGL2 workbench comparing **pure-RGB (+ known 6DoF Pose & Intrinsics)** 3D reconstruction methods—including **NVIDIA Warp CUDA 3D Gaussian Splatting (`fast_3dgs`)**, **Depth Anything V2 + multi-view metric alignment**, **GPU Plane-Sweep MVS**, and **Hybrid MVS+DA2 Fusion**—against **simulated mobile ARCore depth** and **real Ground-Truth RGB-D** across 4 real indoor & outdoor walk-around scenes.

> **Zero GT-Depth Leakage Guarantee**: All RGB-only modeling methods (`fast_3dgs`, `depth_anything_v2_aligned`, `gpu_planesweep_mvs`, `hybrid_mvs_da2_fusion`) exclusively call `load_rgb_only_inputs()` and never read `gt_depth_path` during reconstruction. Held-out `eval_frames.json` viewpoints are strictly disjoint from `input_frames.json`.

---

## Verified RTX 4060 Laptop GPU (8 GB VRAM) Results

| Scene | Dataset / Scale | Method | Pure RGB? | Build Time | Peak VRAM | Chamfer (cm) | F@5cm | Eval PSNR (dB) | Eval SSIM | Render (ms/view) |
|---|---|---|---:|---:|---:|---:|---:|---:|---:|---:|
| **scene_01** | 7-Scenes `heads/seq-01` (16 in / 5 eval) | `hybrid_mvs_da2_fusion` | Yes | 20.9 s | 874 MB | 6.06 | 62.9% | **15.91** | **0.486** | 272.4 |
| | | `depth_anything_v2_aligned` | Yes | 16.7 s | 736 MB | **4.40** | **68.8%** | 15.05 | 0.427 | 269.2 |
| | | `gpu_planesweep_mvs` | Yes | 7.4 s | 915 MB | 11.22 | 53.7% | 15.17 | 0.362 | 99.2 |
| | | `arcore_sim_depth` (160×90 sim) | No | 1.4 s | 0 MB | 2.13 | 88.2% | 13.18 | 0.409 | 365.7 |
| | | `gt_rgbd` (Oracle) | No | 4.2 s | 0 MB | 0.38 | 99.9% | 17.04 | 0.489 | 197.1 |
| **scene_02** | 7-Scenes `chess/seq-01` (16 in / 5 eval) | **`fast_3dgs` (3DGS)** | **Yes** | 75.2 s | 736 MB | 8.99 | 51.7% | **21.46** | **0.714** | **8.8** |
| | | `hybrid_mvs_da2_fusion` | Yes | 23.1 s | 874 MB | **7.48** | **58.2%** | 15.90 | 0.430 | 402.2 |
| | | `depth_anything_v2_aligned` | Yes | 19.1 s | 736 MB | 7.84 | 54.8% | 15.73 | 0.414 | 237.0 |
| | | `gpu_planesweep_mvs` | Yes | 8.1 s | 915 MB | 10.73 | 54.2% | 16.00 | 0.365 | 301.2 |
| | | `arcore_sim_depth` (160×90 sim) | No | 1.8 s | 0 MB | 4.75 | 60.2% | 14.48 | 0.343 | 290.6 |
| | | `gt_rgbd` (Oracle) | No | 4.9 s | 0 MB | 0.85 | 99.3% | 16.24 | 0.406 | 250.6 |
| **scene_03** | 7-Scenes `office/seq-01+02` (52 in / 8 eval, **18.36 m** travel, 5.1×3.3×3.9 m) | **`fast_3dgs` (3DGS)** | **Yes** | 103.9 s | 736 MB | 5.39 | 62.0% | **22.73** | **0.774** | **10.2** |
| | | `hybrid_mvs_da2_fusion` | Yes | 52.7 s | 1043 MB | **4.43** | **71.1%** | 16.40 | 0.481 | 190.9 |
| | | `depth_anything_v2_aligned` | Yes | 37.9 s | 742 MB | 5.08 | 63.3% | 16.04 | 0.473 | 201.8 |
| | | `gt_rgbd` (Oracle) | No | 4.9 s | 16 MB | 1.16 | 99.8% | 18.67 | 0.524 | 174.5 |
| **scene_04** | Mip-NeRF 360 `garden` outdoor 360° (56 in / 8 eval, **90.98 m** travel, 22.3×5.6×30.8 m) | **`fast_3dgs` (3DGS)** | **Yes** | 91.3 s | 558 MB | — *(SfM ref)* | — | **21.94** | **0.493** | **8.3** |
| | | `depth_anything_v2_aligned` | Yes | 46.4 s | 566 MB | — *(SfM ref)* | — | 15.58 | 0.100 | 49.7 |

*Key takeaway*: `fast_3dgs` achieves **+5.5 to +6.3 dB PSNR** and **~20–40× faster novel-view rendering (8–10 ms / ~100–120 FPS)** over point clouds—even beating GT RGB-D point-cloud novel-view PSNR by **+4.1 to +5.2 dB**—making free-roam AI-Director camera scouting smooth and game-like on a single 8 GB laptop GPU.

---

## Directory Layout

- `scripts/prepare_data.py` — Kinect RGB-D photometric calibration, sharp parallax frame selection, Y-up alignment, and GT fusion for 7-Scenes (`scene_01`..`scene_03`).
- `scripts/prepare_outdoor_colmap.py` — COLMAP binary parser & Y-up metric normalizer for Mip-NeRF 360 outdoor `garden` (`scene_04`).
- `models/` — Modular reconstruction methods (`gsplat_warp.py`, `method_fast_3dgs.py`, `method_depth_anything.py`, `method_planesweep_mvs.py`, `method_hybrid_mvs_da2.py`, `method_arcore_sim.py`, `method_gt_rgbd.py`), benchmark runner (`run_benchmark.py`), and sub-10ms live evaluator/viewfinder (`live_eval.py`).
- `server.py` & `start_ui.ps1` — FastAPI backend serving `SC3D` point clouds, `SCGS` Gaussian splats, `/api/evaluate_live`, and `/api/render_virtual` on `127.0.0.1:8765`.
- `web/` — 100% offline Three.js + WebGL2 elliptical 3DGS viewer (vendored `three.module.js` + `OrbitControls.js`), 2-column Input (RGB+Pose) → Output (3D free-roam + WASD + AI-Director live viewfinder) UI.
- `data/` & `outputs/` — Included in this repo are lightweight verified JSON metadata (`scenes.json`, `meta.json`, `input_frames.json`, `eval_frames.json`, `summary.json`, `metrics.json`) and held-out `eval_renders/` visual comparisons. Heavy raw datasets, `.venv/`, model weights, and `.npz` point clouds/splats are excluded via `.gitignore`.

---

## Quick Reproduction

### 1. Create Python 3.11 Environment (CUDA)

```powershell
cd tmp/rgb_3d_bench
uv venv .venv --python 3.11
uv pip install --python .venv\Scripts\python.exe torch torchvision --index-url https://download.pytorch.org/whl/cu126
uv pip install --python .venv\Scripts\python.exe -r requirements.txt
```

### 2. Download & Prepare Datasets

Download Microsoft 7-Scenes (`heads`, `chess`, `office`) into `data/raw/<scene>/<scene>/seq-01` (and `seq-02` for `office`) and Mip-NeRF 360 `garden` (`sparse/0` + `images_8`) into `data/raw/garden/`, then run:

```powershell
.venv\Scripts\python.exe scripts\prepare_data.py --scene-id scene_01 --raw-seq-dir data\raw\heads\heads\seq-01 --source-dataset "Microsoft 7-Scenes (heads / seq-01)"
.venv\Scripts\python.exe scripts\prepare_data.py --scene-id scene_02 --raw-seq-dir data\raw\chess\chess\seq-01 --source-dataset "Microsoft 7-Scenes (chess / seq-01)"
.venv\Scripts\python.exe scripts\prepare_data.py --scene-id scene_03 --raw-seq-dirs data\raw\office\office\seq-01 data\raw\office\office\seq-02 --source-dataset "Microsoft 7-Scenes (office / seq-01 + seq-02)" --n-input 52 --n-eval 8
.venv\Scripts\python.exe scripts\prepare_outdoor_colmap.py --scene-id scene_04 --n-input 56 --n-eval 8
```

### 3. Run Benchmark & Launch 3D Workbench

```powershell
.venv\Scripts\python.exe models\run_benchmark.py --scene-id scene_03
.\start_ui.ps1
# Open http://127.0.0.1:8765
```
