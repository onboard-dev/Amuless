"""VAD proxy in front of an OpenAI-compatible Whisper server (e.g. mlx-audio).

Why: Whisper invents text ("ご視聴ありがとうございました", "ん", digit loops) on stretches with no speech,
and mlx-audio's endpoint has no VAD, no temperature fallback and fixed 30 s windows, so it can also lose
speech that shares a window with noise. This proxy runs Silero VAD (the ONNX model bundled with
faster-whisper) on the upload, sends only the speech to the real server in short pieces, puts the
timestamps back and answers in the same verbose_json shape. Point Amuless at this proxy instead of the
Whisper server.

    UPSTREAM=http://127.0.0.1:8000/v1 uvicorn vad_proxy:app --host 0.0.0.0 --port 8001

No address, token or user data lives in this file; the upstream comes from the environment.
"""
import io
import logging
import os
import time
import wave

import httpx
import numpy as np
from fastapi import FastAPI, File, Form, UploadFile
from fastapi.responses import JSONResponse, Response
from faster_whisper.audio import decode_audio
from faster_whisper.vad import VadOptions, get_speech_timestamps

UPSTREAM = os.environ.get("UPSTREAM", "http://127.0.0.1:8000/v1").rstrip("/")
SR = 16_000
MAX_PIECE_S = float(os.environ.get("MAX_PIECE_S", "28"))  # stay inside one 30 s Whisper window
JOIN_GAP_S = float(os.environ.get("JOIN_GAP_S", "6"))  # speech closer than this goes into the same piece
PAD_S = float(os.environ.get("PAD_S", "0.6"))  # context kept around each piece
VAD = VadOptions(
    threshold=float(os.environ.get("VAD_THRESHOLD", "0.5")),
    min_speech_duration_ms=250,
    max_speech_duration_s=MAX_PIECE_S - 2 * PAD_S,
    min_silence_duration_ms=int(os.environ.get("VAD_MIN_SILENCE_MS", "500")),
    speech_pad_ms=100,
)

log = logging.getLogger("vad_proxy")
logging.basicConfig(level=logging.INFO, format="%(asctime)s %(message)s")
app = FastAPI(title="Amuless VAD proxy")
_lock = None  # one transcription at a time: the upstream is a single GPU


def pieces_from(audio: np.ndarray) -> list[tuple[float, float]]:
    """Speech pieces as (start_s, end_s), each at most MAX_PIECE_S long."""
    spans = [(s["start"] / SR, s["end"] / SR) for s in get_speech_timestamps(audio, VAD, sampling_rate=SR)]
    total = len(audio) / SR
    pieces: list[tuple[float, float]] = []
    for start, end in spans:
        if pieces and start - pieces[-1][1] <= JOIN_GAP_S and (end + PAD_S) - (pieces[-1][0] - PAD_S) <= MAX_PIECE_S:
            pieces[-1] = (pieces[-1][0], end)
        else:
            pieces.append((start, end))
    return [(max(0.0, s - PAD_S), min(total, e + PAD_S)) for s, e in pieces]


def wav_bytes(samples: np.ndarray) -> bytes:
    buf = io.BytesIO()
    with wave.open(buf, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(SR)
        w.writeframes((np.clip(samples, -1, 1) * 32767).astype("<i2").tobytes())
    return buf.getvalue()


@app.get("/v1/models")
async def models():
    async with httpx.AsyncClient(timeout=10) as c:
        r = await c.get(f"{UPSTREAM}/models")
    return Response(r.content, status_code=r.status_code, media_type="application/json")


@app.post("/v1/audio/transcriptions")
async def transcriptions(
    file: UploadFile = File(...),
    model: str = Form(...),
    language: str | None = Form(None),
    response_format: str = Form("verbose_json"),
):
    global _lock
    import asyncio

    _lock = _lock or asyncio.Lock()
    t0 = time.time()
    data = await file.read()
    audio = decode_audio(io.BytesIO(data), sampling_rate=SR)
    pieces = pieces_from(audio)
    speech_s = sum(e - s for s, e in pieces)
    log.info("upload %.0fs audio -> %d pieces, %.0fs speech", len(audio) / SR, len(pieces), speech_s)

    segments: list[dict] = []
    async with _lock:
        async with httpx.AsyncClient(timeout=httpx.Timeout(900, connect=15)) as c:
            for start, end in pieces:
                chunk = audio[int(start * SR):int(end * SR)]
                form = {"model": model, "response_format": "verbose_json"}
                if language:
                    form["language"] = language
                r = await c.post(
                    f"{UPSTREAM}/audio/transcriptions",
                    data=form,
                    files={"file": ("piece.wav", wav_bytes(chunk), "audio/wav")},
                )
                if r.status_code != 200:
                    return JSONResponse({"error": f"upstream HTTP {r.status_code}: {r.text[:200]}"}, status_code=502)
                for s in r.json().get("segments", []):
                    seg = dict(s)
                    seg["start"] = round(start + float(s.get("start", 0.0)), 2)
                    seg["end"] = round(start + float(s.get("end", 0.0)), 2)
                    segments.append(seg)
    text = "".join(s.get("text", "") for s in segments)
    log.info("done in %.0fs: %d segments", time.time() - t0, len(segments))
    if response_format == "text":
        return Response(text, media_type="text/plain")
    return {"text": text, "segments": segments, "language": language or "ja"}
