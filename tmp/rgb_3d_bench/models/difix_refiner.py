"""Self-contained, offline-safe NVIDIA Difix3D+ (`nvidia/difix_ref`, CVPR 2025) Refiner.

Loads the exact official NVIDIA `nvidia/difix_ref` weights locally from
`models/.hf_cache/difix_ref` natively under `diffusers 0.44+` + `peft` + `torch 2.14`
in `bfloat16` on RTX 4060 8GB (~2.7 GB weights, ~3.5 GB peak, ~350-550ms/image).

STRICT ZERO-LEAKAGE GUARANTEE:
  Reference photos (`ref_rgb_u8`) MUST come exclusively from `input_frames.json`
  (selected by `select_nearest_input_frame`), NEVER from `eval_frames.json`!
"""

from __future__ import annotations

import gc
import json
import math
import time
from pathlib import Path
from typing import Any

import cv2
import numpy as np
import torch
import torch.nn as nn
from diffusers import AutoencoderKL, DDPMScheduler, UNet2DConditionModel
from diffusers.models.attention import BasicTransformerBlock
from einops import rearrange
from peft import LoraConfig
from safetensors.torch import load_file as load_safetensors
from transformers import CLIPTextModel, CLIPTokenizer


DEFAULT_DIFIX_DIR = Path(__file__).resolve().parent / ".hf_cache" / "difix_ref"


def _difix_transformer_forward(
    self: BasicTransformerBlock,
    hidden_states: torch.FloatTensor,
    attention_mask: torch.FloatTensor | None = None,
    encoder_hidden_states: torch.FloatTensor | None = None,
    encoder_attention_mask: torch.FloatTensor | None = None,
    timestep: torch.LongTensor | None = None,
    cross_attention_kwargs: dict[str, Any] | None = None,
    class_labels: torch.LongTensor | None = None,
    added_cond_kwargs: dict[str, torch.Tensor] | None = None,
) -> torch.FloatTensor:
    """Exact NVIDIA Difix3D+ 2-view reference self-attention block forward."""
    num_views = 2 if (hidden_states.shape[0] % 2 == 0 and hidden_states.shape[0] >= 2) else 1
    if num_views == 2:
        hidden_states = rearrange(hidden_states, "(b v) n d -> b (v n) d", v=2)

    norm_hidden_states = self.norm1(hidden_states)
    if self.pos_embed is not None:
        norm_hidden_states = self.pos_embed(norm_hidden_states)

    ck = cross_attention_kwargs.copy() if cross_attention_kwargs is not None else {}
    attn_output = self.attn1(
        norm_hidden_states,
        encoder_hidden_states=encoder_hidden_states if self.only_cross_attention else None,
        attention_mask=attention_mask,
        **ck,
    )
    hidden_states = attn_output + hidden_states

    if num_views == 2:
        hidden_states = rearrange(hidden_states, "b (v n) d -> (b v) n d", v=2)

    if self.attn2 is not None:
        norm_hidden_states = self.norm2(hidden_states)
        if self.pos_embed is not None:
            norm_hidden_states = self.pos_embed(norm_hidden_states)
        attn_output = self.attn2(
            norm_hidden_states,
            encoder_hidden_states=encoder_hidden_states,
            attention_mask=encoder_attention_mask,
            **ck,
        )
        hidden_states = attn_output + hidden_states

    norm_hidden_states = self.norm3(hidden_states)
    ff_output = self.ff(norm_hidden_states)
    hidden_states = ff_output + hidden_states
    return hidden_states


def _difix_vae_encoder_fwd(self: Any, sample: torch.Tensor) -> torch.Tensor:
    sample = self.conv_in(sample)
    l_blocks = []
    for down_block in self.down_blocks:
        l_blocks.append(sample)
        sample = down_block(sample)
    sample = self.mid_block(sample)
    sample = self.conv_norm_out(sample)
    sample = self.conv_act(sample)
    sample = self.conv_out(sample)
    self.current_down_blocks = l_blocks
    return sample


def _difix_vae_decoder_fwd(self: Any, sample: torch.Tensor, latent_embeds: torch.Tensor | None = None) -> torch.Tensor:
    sample = self.conv_in(sample)
    upscale_dtype = next(iter(self.up_blocks.parameters())).dtype
    sample = self.mid_block(sample, latent_embeds)
    sample = sample.to(upscale_dtype)
    if not self.ignore_skip:
        skip_convs = [self.skip_conv_1, self.skip_conv_2, self.skip_conv_3, self.skip_conv_4]
        for idx, up_block in enumerate(self.up_blocks):
            skip_in = skip_convs[idx](self.incoming_skip_acts[::-1][idx] * self.gamma)
            sample = sample + skip_in
            sample = up_block(sample, latent_embeds)
    else:
        for up_block in self.up_blocks:
            sample = up_block(sample, latent_embeds)
    if latent_embeds is None:
        sample = self.conv_norm_out(sample)
    else:
        sample = self.conv_norm_out(sample, latent_embeds)
    sample = self.conv_act(sample)
    sample = self.conv_out(sample)
    return sample


def select_nearest_input_frame(
    pose_wc: np.ndarray,
    input_frames: list[Any],
    scene_extent: float = 4.0,
) -> tuple[int, Any]:
    """Select the nearest real input camera (position + viewing angle) strictly from input_frames."""
    pose_wc = np.asarray(pose_wc, dtype=np.float64).reshape(4, 4)
    pos = pose_wc[:3, 3]
    fwd = pose_wc[:3, 2]
    fwd = fwd / max(float(np.linalg.norm(fwd)), 1e-8)

    best_idx = 0
    best_score = float("inf")
    scale = max(float(scene_extent), 1.0)

    for idx, fr in enumerate(input_frames):
        p_i = fr.pose_wc[:3, 3]
        f_i = fr.pose_wc[:3, 2]
        f_i = f_i / max(float(np.linalg.norm(f_i)), 1e-8)
        dist_n = float(np.linalg.norm(pos - p_i)) / scale
        cos_a = float(np.clip(np.dot(fwd, f_i), -1.0, 1.0))
        ang_rad = math.acos(cos_a)
        score = dist_n + 0.40 * ang_rad
        if score < best_score:
            best_score = score
            best_idx = idx
    return best_idx, input_frames[best_idx]


class Difix3DRefiner:
    """Offline RTX 4060 BF16 wrapper for NVIDIA Difix3D+ (`nvidia/difix_ref`)."""

    def __init__(
        self,
        model_dir: str | Path = DEFAULT_DIFIX_DIR,
        dtype: torch.dtype = torch.bfloat16,
        device: str = "cuda",
    ) -> None:
        self.model_dir = Path(model_dir)
        if not self.model_dir.exists():
            raise FileNotFoundError(f"Local Difix3D+ weights not found at {self.model_dir}")
        self.dtype = dtype if (device == "cuda" and torch.cuda.is_available()) else torch.float32
        self.device = torch.device(device if torch.cuda.is_available() else "cpu")
        self._on_gpu = False

        # 1. Load Tokenizer + CLIP Text Encoder & precompute single prompt embedding ("remove degradation")
        tokenizer = CLIPTokenizer.from_pretrained(str(self.model_dir / "tokenizer"), local_files_only=True)
        text_encoder = CLIPTextModel.from_pretrained(
            str(self.model_dir / "text_encoder"), local_files_only=True, torch_dtype=self.dtype
        )
        tokens = tokenizer(
            "remove degradation",
            padding="max_length",
            max_length=tokenizer.model_max_length,
            truncation=True,
            return_tensors="pt",
        )
        with torch.inference_mode():
            prompt_emb = text_encoder(tokens.input_ids)[0].to(dtype=self.dtype)
        # Keep 2-view duplicated prompt embedding [rendered, ref] on CPU; drop 1.36GB text_encoder from memory!
        self._prompt_embeds_2v = torch.cat([prompt_emb, prompt_emb], dim=0).contiguous()
        del text_encoder, tokenizer

        # 2. Load DDPMScheduler
        self.scheduler = DDPMScheduler.from_pretrained(str(self.model_dir / "scheduler"), local_files_only=True)
        self.scheduler.set_timesteps(timesteps=[199])

        # 3. Load UNet2DConditionModel + patch exact 2-view reference self-attention
        self.unet = UNet2DConditionModel.from_pretrained(
            str(self.model_dir / "unet"), local_files_only=True, torch_dtype=self.dtype
        ).eval()
        for mod in self.unet.modules():
            if isinstance(mod, BasicTransformerBlock):
                mod.forward = _difix_transformer_forward.__get__(mod, BasicTransformerBlock)

        # 4. Load AutoencoderKL + exact Difix skip convs + peft vae_skip LoRA adapter
        vae_cfg = json.loads((self.model_dir / "vae" / "config.json").read_text(encoding="utf-8"))
        lora_rank = int(vae_cfg.get("lora_rank", 4))
        gamma = float(vae_cfg.get("gamma", 1.0))
        ignore_skip = bool(vae_cfg.get("ignore_skip", False))

        std_vae_keys = {
            "in_channels", "out_channels", "down_block_types", "up_block_types",
            "block_out_channels", "layers_per_block", "act_fn", "latent_channels",
            "norm_num_groups", "sample_size", "scaling_factor", "force_upcast",
        }
        vae_init_cfg = {k: v for k, v in vae_cfg.items() if k in std_vae_keys}
        self.vae = AutoencoderKL(**vae_init_cfg)
        self.vae.encoder.forward = _difix_vae_encoder_fwd.__get__(self.vae.encoder, self.vae.encoder.__class__)
        self.vae.decoder.forward = _difix_vae_decoder_fwd.__get__(self.vae.decoder, self.vae.decoder.__class__)
        self.vae.decoder.skip_conv_1 = nn.Conv2d(512, 512, kernel_size=1, stride=1, bias=False)
        self.vae.decoder.skip_conv_2 = nn.Conv2d(256, 512, kernel_size=1, stride=1, bias=False)
        self.vae.decoder.skip_conv_3 = nn.Conv2d(128, 512, kernel_size=1, stride=1, bias=False)
        self.vae.decoder.skip_conv_4 = nn.Conv2d(128, 256, kernel_size=1, stride=1, bias=False)
        self.vae.decoder.ignore_skip = ignore_skip
        self.vae.decoder.gamma = gamma

        target_suffixes = [
            "conv1", "conv2", "conv_in", "conv_shortcut", "conv", "conv_out",
            "skip_conv_1", "skip_conv_2", "skip_conv_3", "skip_conv_4",
            "to_k", "to_q", "to_v", "to_out.0",
        ]
        target_modules = [
            name for name, _ in self.vae.named_modules()
            if "decoder" in name and any(name.endswith(x) for x in target_suffixes)
        ]
        vae_lora_cfg = LoraConfig(r=lora_rank, init_lora_weights="gaussian", target_modules=target_modules)
        self.vae.add_adapter(vae_lora_cfg, adapter_name="vae_skip")

        vae_sd = load_safetensors(str(self.model_dir / "vae" / "diffusion_pytorch_model.safetensors"))
        missing, unexpected = self.vae.load_state_dict(vae_sd, strict=False)
        if missing or unexpected:
            raise RuntimeError(f"Difix VAE state_dict mismatch! missing={missing[:5]}, unexpected={unexpected[:5]}")
        # Keep VAE in float32 (eliminates BF16 edge sparkles, adds only ~160 MB VRAM) while UNet stays bfloat16
        self.vae = self.vae.to(dtype=torch.float32).eval()

        # Enable memory-efficient attention slicing for 8GB RTX 4060 safety
        if hasattr(self.unet, "set_attention_slice"):
            self.unet.set_attention_slice("auto")

    def to_gpu(self) -> None:
        if not self._on_gpu and self.device.type == "cuda":
            self.vae.to(self.device)
            self.unet.to(self.device)
            self._on_gpu = True

    def to_cpu(self) -> None:
        if self._on_gpu:
            self.unet.to("cpu")
            self.vae.to("cpu")
            self._on_gpu = False
            gc.collect()
            if torch.cuda.is_available():
                torch.cuda.empty_cache()

    @torch.inference_mode()
    def refine_rgb(
        self,
        rendered_rgb_u8: np.ndarray,
        ref_rgb_u8: np.ndarray,
        timestep: int = 199,
    ) -> tuple[np.ndarray, float]:
        """Run 1-step NVIDIA Difix3D+ refinement using rendered view + nearest real input ref.

        Returns `(refined_rgb_u8 [H,W,3], elapsed_ms)`.
        """
        self.to_gpu()
        orig_h, orig_w = rendered_rgb_u8.shape[:2]

        # Ensure dimensions are divisible by 8 (e.g., 648x420 -> 648x424)
        pad_w = ((orig_w + 7) // 8) * 8
        pad_h = ((orig_h + 7) // 8) * 8

        img_in = rendered_rgb_u8
        ref_in = ref_rgb_u8
        if img_in.shape[:2] != (pad_h, pad_w):
            img_in = cv2.resize(img_in, (pad_w, pad_h), interpolation=cv2.INTER_LINEAR)
        if ref_in.shape[:2] != (pad_h, pad_w):
            ref_in = cv2.resize(ref_in, (pad_w, pad_h), interpolation=cv2.INTER_LINEAR)

        # Normalize to [-1, 1] in float32 for VAE encode/decode (zero BF16 edge artifacts)
        t_img = torch.from_numpy(img_in).to(device=self.device, dtype=torch.float32).permute(2, 0, 1) / 127.5 - 1.0
        t_ref = torch.from_numpy(ref_in).to(device=self.device, dtype=torch.float32).permute(2, 0, 1) / 127.5 - 1.0
        pair = torch.stack([t_img, t_ref], dim=0)  # (2, 3, pad_h, pad_w)

        if self.device.type == "cuda":
            torch.cuda.synchronize()
        t0 = time.perf_counter()

        # 1. Encode both images in float32 (capturing encoder down-block skip activations for rendered view!)
        latents_f32 = self.vae.encode(pair).latent_dist.sample() * self.vae.config.scaling_factor
        skip_acts_v0 = [blk[0:1] for blk in self.vae.encoder.current_down_blocks]

        # 2. Single-step 2-view cross-attention UNet denoising in bfloat16 at t=199
        latents = latents_f32.to(dtype=self.dtype)
        self.scheduler.set_timesteps(timesteps=[int(timestep)], device=self.device)
        t_step = self.scheduler.timesteps[0]
        prompt_emb = self._prompt_embeds_2v.to(device=self.device, dtype=self.dtype)

        noise_pred = self.unet(
            latents,
            t_step,
            encoder_hidden_states=prompt_emb,
            return_dict=False,
        )[0]

        latents_denoised = self.scheduler.step(noise_pred, t_step, latents, return_dict=False)[0]

        # 3. Decode rendered view (index 0) in float32 with skip connections
        self.vae.decoder.incoming_skip_acts = skip_acts_v0
        decoded = self.vae.decode(latents_denoised[0:1].float() / self.vae.config.scaling_factor, return_dict=False)[0]

        if self.device.type == "cuda":
            torch.cuda.synchronize()
        elapsed_ms = (time.perf_counter() - t0) * 1000.0

        out_np = ((decoded[0].float().clamp(-1.0, 1.0) + 1.0) * 127.5).round().to(torch.uint8).permute(1, 2, 0).cpu().numpy()
        if (pad_h, pad_w) != (orig_h, orig_w):
            out_np = cv2.resize(out_np, (orig_w, orig_h), interpolation=cv2.INTER_AREA)

        return out_np, elapsed_ms
