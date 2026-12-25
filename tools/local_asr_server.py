"""Minimal LAN ASR server reusing the existing faster-whisper model from meeting-assistant."""
from __future__ import annotations

import os
import tempfile
import time
from pathlib import Path

from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse
from faster_whisper import WhisperModel

app = FastAPI(title="SceneCue Local ASR")

_DEFAULT_MODEL = (
    Path.home()
    / "Desktop"
    / "程序设计作业"
    / "meeting-assistant"
    / "models"
    / "small"
)
MODEL_DIR = Path(os.environ.get("SCENECUE_ASR_MODEL", str(_DEFAULT_MODEL)))
DEVICE = os.environ.get("SCENECUE_ASR_DEVICE", "cpu")
COMPUTE = os.environ.get("SCENECUE_ASR_COMPUTE", "int8")

_model: WhisperModel | None = None


def get_model() -> WhisperModel:
    global _model
    if _model is None:
        if not (MODEL_DIR / "model.bin").is_file():
            raise RuntimeError(f"model.bin not found in {MODEL_DIR}")
        _model = WhisperModel(str(MODEL_DIR), device=DEVICE, compute_type=COMPUTE)
    return _model


@app.get("/health")
def health():
    return {
        "ok": True,
        "model": MODEL_DIR.name,
        "modelDir": str(MODEL_DIR),
        "device": DEVICE,
        "computeType": COMPUTE,
        "loaded": _model is not None,
    }


@app.post("/transcribe")
async def transcribe(request: Request):
    audio = await request.body()
    if not audio or len(audio) < 100:
        return JSONResponse({"error": "empty audio"}, status_code=400)
    tmp_path = None
    started = time.time()
    try:
        with tempfile.NamedTemporaryFile(suffix=".wav", delete=False) as tmp:
            tmp.write(audio)
            tmp_path = tmp.name
        model = get_model()
        segments, info = model.transcribe(
            tmp_path,
            language="zh",
            beam_size=5,
            vad_filter=False,
            condition_on_previous_text=False,
        )
        text = "".join(segment.text for segment in segments).strip()
        return {
            "text": text,
            "model": f"faster-whisper-{MODEL_DIR.name}",
            "language": getattr(info, "language", "zh"),
            "durationMs": int((time.time() - started) * 1000),
        }
    except Exception as exc:  # noqa: BLE001
        return JSONResponse({"error": f"{type(exc).__name__}: {exc}"}, status_code=500)
    finally:
        if tmp_path:
            try:
                os.unlink(tmp_path)
            except OSError:
                pass


if __name__ == "__main__":
    import uvicorn

    uvicorn.run(app, host="127.0.0.1", port=8010, log_level="info")
