# Industrial-Grade Generative 3DGS Refinement Research (RTX 4060 8 GB)

**Goal**: Evaluate practical, industrial-grade generative 3D cleanup and appearance enhancement (*"根据图片内容，直接生成更加真实的3D模型"*) runnable locally on an **RTX 4060 Laptop GPU (8 GB VRAM)** for `scene_03` (7-Scenes `office`, indoor) and `scene_04` (Mip-NeRF 360 `garden`, outdoor), with **strict zero-leakage** and **hallucination safety** for SceneCue.

---

## 1. Environment Readiness Check (`.venv`)

All required packages are **already installed** in `rgb_3d_bench/.venv` — zero extra `pip install` required:
- `torch 2.14.1+cu126`, `torchvision 0.29.1+cu126`
- `diffusers 0.44.0`, `accelerate 1.16.0`, `transformers 5.27.1`, `einops 0.8.2`, `safetensors 0.8.0`, `huggingface_hub 2.8.0`
- `lpips 0.1.4` (ready for perceptual **LPIPS ↓** evaluation!)
- `warp_lang 1.20.1`

---

## 2. Top Industrial Candidate: NVIDIA Difix3D+ (CVPR 2025 Oral / Best Paper Finalist)

### A. HuggingFace Repositories & Access
| Repo ID | Mode | Architecture | License / Gating | Best Use |
|---|---|---|---|---|
| **`nvidia/difix_ref`** *(Primary)* | Reference-conditioned 1-step diffusion (`image` + `ref_image`) | Fine-tuned **SD-Turbo** (~1.3 B params: UNet 865 M + CLIP-H 354 M + VAE 83 M) with cross-view reference attention (`pipeline_difix.py`, requires `einops`) | NVIDIA Open Model License (openly downloadable; if gated/401 on this machine, verify `HF_TOKEN` or fall back below) | **Both** iterative 3DGS distillation and live viewfinder refinement — reference conditioning dramatically suppresses hallucination! |
| **`nvidia/difix`** *(Fallback)* | Single-image 1-step diffusion (`image` only) | Same SD-Turbo backbone without ref-view cross-attention | NVIDIA Open Model License | Lower activation VRAM (~25% less) if `difix_ref` ever hits VRAM pressure or no close input view exists. |

### B. Exact FP16 / BF16 VRAM Footprint & 8 GB RTX 4060 Playbook
- **Weights size**: ~5.2 GB in FP32 (will **OOM** on 8 GB!) vs **~2.6 GB in BF16 / FP16**.
- **Peak inference VRAM (`640×480` or `648×424` pair `image + ref_image`)**: **~3.4–4.2 GB** in `bfloat16` (Ada Lovelace RTX 4060 natively supports `torch.bfloat16` — **strongly prefer `bfloat16` over `float16`** because SD-Turbo / SD2.1 VAEs can occasionally produce NaN/black pixels in `float16`; if using `float16`, keep `pipe.vae.to(torch.float32)`).
- **Mandatory 8 GB Memory Hygiene**:
  1. `pipe.enable_attention_slicing("auto")` + `pipe.enable_vae_slicing()`
  2. **Never hold Difix3D+ and 3DGS optimizer states on GPU simultaneously during distillation!** Use a **staged batch loop**:
     - Stage 1: Render `K = 24` novel poses from 3DGS (`~0.3 s`), keep PIL images on CPU.
     - Stage 2: Load/move Difix3D+ to CUDA (`pipe.to("cuda")` or `pipe.enable_model_cpu_offload()`), enhance all `K` views (`~0.3–0.5 s/img`, ~10 s total), then move `pipe.to("cpu")` + `gc.collect()` + `torch.cuda.empty_cache()`.
     - Stage 3: Fine-tune 3DGS on RTX 4060 (~0.8 GB VRAM).
  3. **Dimensions divisible by 8**: `scene_03` (`640×480`) is already divisible by 8; for `scene_04` (`648×420`), resize/pad to `648×424` before Difix and resize/crop back to `648×420` so pixel coordinates remain exact.
  4. **Live Viewfinder (`live_eval.py`)**: Keep `DifixPipeline` lazily loaded in `bfloat16` with `enable_model_cpu_offload()` (or offload immediately after inference if peak VRAM > 6.5 GB) so 3DGS rendering (~10 ms, <0.6 GB) and on-demand Difix3D+ (~350–600 ms) coexist safely on 8 GB.

### C. Exact Runnable Python Snippet (`nvidia/difix_ref`)
```python
import gc, importlib.util
from pathlib import Path
import torch
from PIL import Image
from diffusers import DiffusionPipeline
from huggingface_hub import hf_hub_download

def load_difix_ref(repo_id: str = "nvidia/difix_ref", dtype=torch.bfloat16, cpu_offload: bool = True):
    try:
        pipe = DiffusionPipeline.from_pretrained(
            repo_id, torch_dtype=dtype, trust_remote_code=True
        )
    except Exception:
        # Fallback if diffusers>=0.44 needs explicit custom pipeline import from HF repo
        p_file = hf_hub_download(repo_id, "pipeline_difix.py")
        spec = importlib.util.spec_from_file_location("pipeline_difix", p_file)
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)
        pipe = mod.DifixPipeline.from_pretrained(repo_id, torch_dtype=dtype)

    if hasattr(pipe, "enable_attention_slicing"):
        pipe.enable_attention_slicing("auto")
    if hasattr(pipe, "enable_vae_slicing"):
        pipe.enable_vae_slicing()
    if cpu_offload:
        pipe.enable_model_cpu_offload()
    else:
        pipe.to("cuda")
    return pipe

@torch.inference_mode()
def refine_with_difix(pipe, rendered_pil: Image.Image, ref_input_pil: Image.Image) -> Image.Image:
    """1-step Difix3D+ cleanup. ref_input_pil MUST come strictly from input_frames.json!"""
    w0, h0 = rendered_pil.size
    w8, h8 = (w0 + 7) // 8 * 8, (h0 + 7) // 8 * 8
    img_in = rendered_pil if (w0, h0) == (w8, h8) else rendered_pil.resize((w8, h8), Image.BICUBIC)
    ref_in = ref_input_pil if ref_input_pil.size == (w8, h8) else ref_input_pil.resize((w8, h8), Image.BICUBIC)
    out = pipe(
        prompt="remove degradation",
        image=img_in,
        ref_image=ref_in,
        num_inference_steps=1,
        timesteps=[199],
        guidance_scale=0.0,
    ).images[0]
    return out if out.size == (w0, h0) else out.resize((w0, h0), Image.BICUBIC)
```

### D. Recommended Progressive 3DGS Distillation Recipe (`difix3d_distilled`, ~60–90 s extra on RTX 4060)
Adapted from **Difix3D+ Algorithm 1** (progressive pose shift + iterative 3D update) on top of our Phase 4 winner **`clean_3dgs_mcmc`**:
1. **Warm-start** from `clean_3dgs_mcmc` checkpoint (`means`, `log_scales`, `quats`, `colors`, `opacity_logits`).
2. **Round 1 (Small Pose Shift — midpoint interpolation + small perturbation)**:
   - Sample `24` novel poses: `16` midpoints between neighboring `input` cameras + `8` small perturbations (`dt ~ 0.12 m` indoor / `0.35 m` outdoor, `dtheta ~ 5 deg`).
   - For each novel pose, pick the **nearest `input` camera** (`min_i [||t - t_i|| / scene_extent + 0.35 * angle_rad(R, R_i)]`) as `ref_image` (**NEVER `eval_frames.json`!**).
   - Render all 24 views -> batch-clean with `nvidia/difix_ref` -> offload Difix to CPU.
   - Fine-tune 3DGS for **`600` steps** (low position LR `lr_means * 0.25`): each step samples `75%` real `input` frames (weight `1.0`) / `25%` Difix pseudo-views (**weight `0.35`**, loss `0.65 * L1 + 0.20 * DSSIM + 0.15 * LPIPS_alex`), keeping **Depth Distortion (`0.01`/`0.005`) + Flat Surfel Reg + Opacity L1 (`0.005`)** active so geometry stays locked!
3. **Round 2 (Medium Pose Shift — wider off-trajectory coverage)**:
   - Sample `24` slightly wider novel poses (`dt ~ 0.25 m` indoor / `0.70 m` outdoor, `dtheta ~ 10 deg`, staying inside camera trajectory convex hull).
   - Re-render from Round-1 3DGS -> batch-clean with `nvidia/difix_ref` -> offload Difix to CPU.
   - Fine-tune **`600` steps** (`75%` real / `25%` Difix weight `0.30`), followed by final visibility + opacity (`>= 0.025`) pruning.

---

## 3. Alternative Industrial Routes (8 GB VRAM Comparison)

| Route | How It Works | 8 GB Feasibility | Visual Quality | Hallucination Risk | Role in Benchmark |
|---|---|---|---|---|---|
| **1. NVIDIA Difix3D+ (`nvidia/difix_ref`)** | 1-step reference-conditioned diffusion + progressive 3DGS distillation | **High** (~3.8 GB BF16, ~0.4 s/frame) | **Best overall** (removes residual floaters, blur, dirty walls while preserving scene identity) | **Low–Moderate** (anchored by real `ref_image` + 75% real training views) | **Primary Phase 5 target** (`difix3d_distilled` + live `enhance_difix`) |
| **2. Depth-Fused TSDF Mesh + Multi-View Texture Baking** | Fuse clean 3DGS rendered depths into TSDF mesh + project original crisp `input` RGB photos onto mesh triangles (angle-weighted blending) | **High** (<2 GB VRAM / CPU, ~15 s) | Crisp flat walls with real photo texture, zero wispy floaters; struggles on thin foliage/chair legs (`scene_04`) | **Zero** (purely photographic reprojection) | **Best non-generative fallback** if HF access/GPU blocks Difix3D+ |
| **3. Generic SD-Turbo Img2Img (`strength=0.15–0.25`) + ControlNet-Tile** | Generic single-step denoising without 3DGS-specific training or reference view | **High** (~3.5 GB FP16) | Sharper textures, but shifts colors/text/geometry across views | **High** (no `ref_image` grounding -> invents fake details) | **Not recommended** unless both `difix_ref` and `difix` are unavailable |

---

## 4. Recommended Phase 5 Experiment Matrix & Metrics

1. **`clean_3dgs_mcmc`** *(Phase 4 baseline — untouched)*: pure geometric/statistical 3DGS (~10 ms live render).
2. **`difix3d_distilled`** *(Pure 3D-distilled Difix3D+ 3DGS)*: 2-round progressive `nvidia/difix_ref` distillation back into 3DGS; **zero runtime latency** (~10 ms WebGL2 & GPU render, native `splats.npz`!).
3. **`difix3d_distilled` + live `enhance_difix=True`** *(On-demand Viewfinder Refiner)*: 1-step `nvidia/difix_ref` polish on top of `difix3d_distilled` render using nearest `input` camera as `ref_image` (~350–600 ms on RTX 4060).

**Metrics to report in `metrics.json`** (strictly on held-out `eval_frames.json`!):
- **Perceptual**: **`lpips`** (`lpips.LPIPS(net='alex')`, lower ↓ is better — Difix3D+ shines most strongly on LPIPS & visual realism!).
- **Pixel / Structural**: `psnr`, `ssim`.
- **Geometric & Cleanliness**: `chamfer_cm`, `fscore_5cm`, `floater_ratio`, `wall_noise_tv_ratio`, `build_time_sec`, `peak_vram_mb`, `render_ms` (raw vs `enhance_difix=True`).

---

## 5. Hallucination Safety & SceneCue Architectural Boundary

1. **Strict Zero-Leakage**: Reference images (`ref_image`) for BOTH offline distillation and live `/api/render_virtual` MUST be selected **strictly from `input_frames.json`** — NEVER touch `eval_frames.json` or `gt_depth_path`.
2. **Geometry vs. Generative Polish Separation**:
   - **Geometry / Occlusion / Framing Truth**: Always use `clean_3dgs_mcmc` / `difix3d_distilled` 3D splat depth & visibility (anchored by 75% real `input` views + depth-distortion + flatness so distillation cannot invent blocking walls or erase real furniture).
   - **Live `enhance_difix=True` Viewfinder**: Treat strictly as a **visual appearance refiner** (*"生成式外观精修 · 仅作视觉参考"*) for human/VLM aesthetic review — never feed single-frame generative outputs back into metric collision/visibility checks.
3. **Explicit Hallucination Audit Criteria** (for `@verifier`):
   - Flag if **LPIPS improves while PSNR drops significantly (>0.8 dB)** or **Chamfer worsens (>15%)** — classic signal of plausible-looking hallucinated texture drifting away from true geometry.
   - Inspect fine semantic content on `scene_03` (monitors, whiteboard text, desk clutter) and `scene_04` (table weave, garden foliage) for invented or melted details.
