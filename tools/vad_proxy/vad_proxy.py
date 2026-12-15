"""OpenAI-compatible Whisper endpoint with VAD, for Amuless.

Two backends (BACKEND env):
  local     (default) faster-whisper runs inside this process (CPU int8 works fine on an M1: a 15 min
            recording is ~16 s with the turbo model because VAD leaves only the speech).
  upstream  forward the speech pieces to another OpenAI-compatible server (e.g. mlx-audio) as before.

Original motivation (upstream mode):

Why: Whisper invents text ("ご視聴ありがとうございました", "ん", digit loops) on stretches with no speech,
and mlx-audio's endpoint has no VAD, no temperature fallback and fixed 30 s windows, so it can also lose
speech that shares a window with noise. This proxy runs Silero VAD (the ONNX model bundled with
faster-whisper) on the upload, sends only the speech to the real server in short pieces, puts the
timestamps back and answers in the same verbose_json shape. Point Amuless at this proxy instead of the
Whisper server.

    uvicorn vad_proxy:app --host 0.0.0.0 --port 8001                       # local faster-whisper
    BACKEND=upstream UPSTREAM=http://127.0.0.1:8000/v1 uvicorn vad_proxy:app ...  # via mlx-audio

No address, token or user data lives in this file; the upstream comes from the environment.
"""
import io
import logging
import os
import re
import shutil
import time
import wave

import httpx
import numpy as np
from fastapi import FastAPI, File, Form, UploadFile
from fastapi.responses import JSONResponse, Response
from faster_whisper.audio import decode_audio
from faster_whisper.vad import VadOptions, get_speech_timestamps

BACKEND = os.environ.get("BACKEND", "local")  # "local" | "upstream"
UPSTREAM = os.environ.get("UPSTREAM", "http://127.0.0.1:8000/v1").rstrip("/")
WHISPER_MODEL = os.environ.get("WHISPER_MODEL", "deepdml/faster-whisper-large-v3-turbo-ct2")
WHISPER_DEVICE = os.environ.get("WHISPER_DEVICE", "cpu")
WHISPER_COMPUTE = os.environ.get("WHISPER_COMPUTE", "int8")
WHISPER_THREADS = int(os.environ.get("WHISPER_THREADS", "4"))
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


class RecvTimingMiddleware:
    """Logs how long the request body took to arrive, for POST /v1/audio/transcriptions.

    Starlette finishes reading the multipart body before the route handler runs, so a timer inside the
    handler cannot see the network time. This pure-ASGI middleware wraps `receive` instead: the clock
    starts at the first body chunk and stops at the last one (`more_body` false). One line per request:

        recv: 1.6 MB in 12.3s (0.13 MB/s) file=<filename>

    The filename comes from the first chunk's multipart headers (the app sends the file part first);
    `-` when it is not there. Messages pass through untouched.
    """

    PATH = "/v1/audio/transcriptions"
    _FILENAME = re.compile(rb'filename="([^"\r\n]*)"')

    def __init__(self, app):
        self.app = app

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http" or scope.get("method") != "POST" or scope.get("path") != self.PATH:
            return await self.app(scope, receive, send)

        state = {"start": None, "bytes": 0, "name": None, "logged": False}

        async def timed_receive():
            message = await receive()
            if message["type"] == "http.request" and not state["logged"]:
                body = message.get("body", b"")
                now = time.monotonic()
                if state["start"] is None:
                    state["start"] = now
                    m = self._FILENAME.search(body[:8192])
                    state["name"] = m.group(1).decode("utf-8", "replace") if m else None
                state["bytes"] += len(body)
                if not message.get("more_body", False):
                    state["logged"] = True
                    secs = now - state["start"]
                    mb = state["bytes"] / 1e6
                    rate = mb / max(secs, 0.1)  # tiny bodies arrive in one chunk (0.0s): do not print absurd rates
                    log.info("recv: %.1f MB in %.1fs (%.2f MB/s) file=%s", mb, secs, rate, state["name"] or "-")
            return message

        return await self.app(scope, timed_receive, send)


app.add_middleware(RecvTimingMiddleware)


MIN_FREE_MB = int(os.environ.get("MIN_FREE_MB", "300"))  # below this much free disk, uploads are refused up front


def free_disk_mb() -> int | None:
    """Free space on the disk the uploads are spooled to (the home volume). Does not create a file, so it works when the disk is full."""
    try:
        return shutil.disk_usage(os.path.expanduser("~")).free // 1_048_576
    except OSError:
        return None


class DiskGuardMiddleware:
    """Refuses a transcription upload with HTTP 507 when the disk is (nearly) full.

    Starlette spools a multipart upload to a temp file; with no space left that fails deep inside body parsing
    and the client only sees "400 There was an error parsing the body". This answers early with the actual
    reason, and the phone shows it. (2026-12-16: the Mac's disk was full overnight and every upload failed.)
    """

    def __init__(self, app):
        self.app = app

    async def __call__(self, scope, receive, send):
        if scope["type"] == "http" and scope.get("method") == "POST" and scope.get("path") == RecvTimingMiddleware.PATH:
            free_mb = free_disk_mb()
            if free_mb is not None and free_mb < MIN_FREE_MB:
                try:
                    log.error("refusing upload: only %d MB free on the disk (need %d MB)", free_mb, MIN_FREE_MB)
                except Exception:
                    pass  # logging to a full disk can fail too
                body = JSONResponse(
                    {"detail": f"Macのディスクの空きが足りません(残り{free_mb}MB)。空きを作ってください。"},
                    status_code=507,
                )
                return await body(scope, receive, send)
        return await self.app(scope, receive, send)


app.add_middleware(DiskGuardMiddleware)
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


def decode_opus_bin(data: bytes) -> np.ndarray:
    """Amuless's raw recordings: [uint32 LE length][Opus packet] repeated, 16 kHz mono, 20 ms frames.

    libopus always decodes at 48 kHz, so the result is resampled to 16 kHz. A truncated tail or a corrupt
    length ends the audio at the last good packet, as the phone-side decoder does. Returns float32 in [-1, 1].
    """
    import av
    import struct

    dec = av.CodecContext.create("libopus", "r")
    dec.sample_rate = SR
    dec.layout = "mono"
    dec.extradata = b"OpusHead" + bytes([1, 1]) + struct.pack("<H", 0) + struct.pack("<I", SR) + struct.pack("<h", 0) + bytes([0])
    dec.open()
    rs = av.AudioResampler(format="s16", layout="mono", rate=SR)
    out: list[np.ndarray] = []
    pos = 0
    while pos + 4 <= len(data):
        (n,) = struct.unpack_from("<I", data, pos)
        pos += 4
        if n == 0:
            continue
        if n > 4000 or pos + n > len(data):
            break
        for frame in dec.decode(av.Packet(data[pos:pos + n])):
            out.extend(r.to_ndarray().reshape(-1) for r in rs.resample(frame))
        pos += n
    out.extend(r.to_ndarray().reshape(-1) for r in rs.resample(None))
    if not out:
        return np.zeros(0, dtype=np.float32)
    return np.concatenate(out).astype(np.float32) / 32768.0


def wav_bytes(samples: np.ndarray) -> bytes:
    buf = io.BytesIO()
    with wave.open(buf, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(SR)
        w.writeframes((np.clip(samples, -1, 1) * 32767).astype("<i2").tobytes())
    return buf.getvalue()


_model = None
HOTWORDS_FILE = os.environ.get("HOTWORDS_FILE", os.path.join(os.path.dirname(os.path.abspath(__file__)), "hotwords.txt"))
_hot = {"mtime": None, "text": None}


def current_hotwords() -> str | None:
    """Hotwords for faster-whisper (local backend only), reloaded when the file's mtime changes.

    One word per line, lines starting with # are comments. Missing or empty file -> None (no bias).
    """
    try:
        mtime = os.stat(HOTWORDS_FILE).st_mtime
    except OSError:
        if _hot["mtime"] is not None:
            _hot.update(mtime=None, text=None)
            log.info("hotwords: 0 words (file gone)")
        return None
    if mtime != _hot["mtime"]:
        try:
            with open(HOTWORDS_FILE, encoding="utf-8") as f:
                words = [w.strip() for w in f if w.strip() and not w.lstrip().startswith("#")]
        except (OSError, UnicodeDecodeError):
            words = []
        _hot.update(mtime=mtime, text=", ".join(words) or None)
        log.info("hotwords: %d words", len(words))
    return _hot["text"]


def local_transcribe(audio: np.ndarray, language: str | None, hotwords: str | None = None) -> list[dict]:
    """faster-whisper with its own Silero VAD, temperature fallback and no carry-over between windows."""
    global _model
    from faster_whisper import WhisperModel

    if _model is None:
        t = time.time()
        _model = WhisperModel(WHISPER_MODEL, device=WHISPER_DEVICE, compute_type=WHISPER_COMPUTE, cpu_threads=WHISPER_THREADS)
        log.info("loaded %s (%s/%s) in %.0fs", WHISPER_MODEL, WHISPER_DEVICE, WHISPER_COMPUTE, time.time() - t)
    segs, _info = _model.transcribe(
        audio, language=language or None, condition_on_previous_text=False, vad_filter=True,
        vad_parameters=dict(threshold=VAD.threshold, min_silence_duration_ms=VAD.min_silence_duration_ms),
        hotwords=hotwords,
    )
    return [
        {
            "id": i, "start": round(s.start, 2), "end": round(s.end, 2), "text": s.text.strip(),
            "avg_logprob": round(s.avg_logprob, 3), "no_speech_prob": round(s.no_speech_prob, 3),
            "compression_ratio": round(s.compression_ratio, 3), "temperature": s.temperature,
        }
        for i, s in enumerate(segs)
    ]


@app.get("/v1/amuless")
async def amuless_info():
    """Capability probe for the Amuless app: this server accepts its raw .bin recordings directly."""
    return {"opus_bin": True, "version": 1, "free_mb": free_disk_mb()}


@app.get("/v1/models")
async def models():
    if BACKEND == "local":
        return {"object": "list", "data": [{"id": WHISPER_MODEL, "object": "model", "owned_by": "local"}]}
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
    if (file.filename or "").lower().endswith(".bin"):
        audio = decode_opus_bin(data)
        log.info("raw opus .bin %.1f MB -> %.0fs audio", len(data) / 1e6, len(audio) / SR)
    else:
        audio = decode_audio(io.BytesIO(data), sampling_rate=SR)
    if BACKEND == "local":
        import asyncio

        async with _lock:
            segments = await asyncio.to_thread(local_transcribe, audio, language, current_hotwords())
        text = "".join(s["text"] for s in segments)
        log.info("done in %.0fs: %d segments (local %s)", time.time() - t0, len(segments), WHISPER_MODEL)
        if response_format == "text":
            return Response(text, media_type="text/plain")
        return {"text": text, "segments": segments, "language": language or "ja"}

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
