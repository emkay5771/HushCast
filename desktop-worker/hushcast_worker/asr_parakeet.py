"""
NVIDIA Parakeet TDT 0.6B v2/v3 ASR backend for HushCast Cloud & Desktop Workers.

Supports:
- CUDA / CPU via `onnx-asr` (`nemo-parakeet-tdt-0.6b-v3` with fp32/CUDA or int8/CPU)
- Apple Silicon via `parakeet-mlx` (`mlx-community/parakeet-tdt-0.6b-v3`)

Handles arbitrarily long episodes (including 3–4 hour podcasts) using 300 s windows
with 5 s overlap and midpoint word deduplication, avoiding 30 s hard-cut artifacts
while bounding VRAM/RAM. Outputs word-level timestamps and punctuated text compatible
with `split_sentences()` and `ForcedAligner` (MMS_FA).
"""

from __future__ import annotations

import logging
import os
import platform
import threading
import time
from typing import Callable, Optional, Sequence

import numpy as np

from .ad_tagger import split_sentences
from .models import SegmentDto, WordDto

logger = logging.getLogger("hushcast_worker.asr_parakeet")

# Official 25 European languages supported by nvidia/parakeet-tdt-0.6b-v3
PARAKEET_V3_LANGUAGES: frozenset[str] = frozenset({
    "bg", "cs", "da", "de", "el", "en", "es", "et", "fi", "fr",
    "hr", "hu", "it", "lt", "lv", "mt", "nl", "pl", "pt", "ro",
    "ru", "sk", "sl", "sv", "uk",
})

DEFAULT_ONNX_MODEL = "nemo-parakeet-tdt-0.6b-v3"
DEFAULT_MLX_MODEL = "mlx-community/parakeet-tdt-0.6b-v3"

DEFAULT_CHUNK_SEC = 300.0
DEFAULT_OVERLAP_SEC = 5.0


def is_parakeet_language(lang: str) -> bool:
    code = (lang or "en").strip().lower().replace("_", "-").split("-")[0]
    return code in PARAKEET_V3_LANGUAGES


def detect_parakeet_runtime() -> Optional[str]:
    """Returns 'mlx' on Apple Silicon if parakeet-mlx is installed, 'onnx' if onnx-asr is installed, else None."""
    if platform.system() == "Darwin" and platform.machine() == "arm64":
        try:
            import parakeet_mlx  # noqa: F401
            return "mlx"
        except ImportError:
            pass
    try:
        import onnx_asr  # noqa: F401
        return "onnx"
    except ImportError:
        return None


def tokens_to_words(
    tokens: Sequence[str],
    timestamps: Sequence[float],
    *,
    chunk_offset_s: float = 0.0,
    chunk_duration_s: Optional[float] = None,
) -> list[WordDto]:
    """
    Groups subword tokens (SentencePiece '▁' or leading-space word boundaries) and their
    start timestamps into `WordDto` items with leading space preserved for `split_sentences()`.
    """
    n = min(len(tokens), len(timestamps))
    if n == 0:
        return []

    raw_words: list[tuple[float, float, str]] = []
    cur_text = ""
    cur_start: Optional[float] = None
    cur_end: float = 0.0

    def _flush() -> None:
        nonlocal cur_text, cur_start, cur_end
        if cur_text.strip() and cur_start is not None:
            ws = round(chunk_offset_s + cur_start, 3)
            we = round(chunk_offset_s + max(cur_end, cur_start + 0.02), 3)
            raw_words.append((ws, we, cur_text))
        cur_text = ""
        cur_start = None
        cur_end = 0.0

    for i in range(n):
        raw_tok = str(tokens[i] or "")
        if not raw_tok:
            continue
        t_start = max(0.0, float(timestamps[i]))
        if i + 1 < n:
            next_t = max(t_start, float(timestamps[i + 1]))
            t_end = min(next_t, t_start + 0.60) if next_t > t_start else (t_start + 0.08)
        elif chunk_duration_s is not None and chunk_duration_s > t_start:
            t_end = min(chunk_duration_s, t_start + 0.35)
        else:
            t_end = t_start + 0.15

        starts_word = raw_tok.startswith("\u2581") or raw_tok[0].isspace()
        clean_tok = raw_tok.replace("\u2581", " ")
        if starts_word and cur_text.strip():
            _flush()
            cur_text = clean_tok
            cur_start = t_start
            cur_end = t_end
        else:
            if cur_start is None:
                cur_start = t_start
            cur_text += clean_tok
            cur_end = max(cur_end, t_end)

    _flush()

    words: list[WordDto] = []
    for ws, we, txt in raw_words:
        words.append(WordDto(start=ws, end=we, text=txt))
    for i in range(len(words) - 1):
        if words[i + 1].start > words[i].start and words[i].end > words[i + 1].start:
            words[i].end = words[i + 1].start
    return words


def merge_chunk_words(
    all_words: list[WordDto],
    chunk_words: list[WordDto],
    *,
    chunk_start_s: float,
    overlap_s: float,
) -> None:
    """
    Merges `chunk_words` (already in absolute episode time) into `all_words`,
    deduplicating the overlap window cleanly at the overlap midpoint.
    """
    if not chunk_words:
        return
    if chunk_start_s <= 0.0 or not all_words:
        all_words.extend(chunk_words)
        return
    cutoff = chunk_start_s + 0.5 * overlap_s
    while all_words and all_words[-1].start >= cutoff:
        all_words.pop()
    for w in chunk_words:
        if w.start >= cutoff:
            all_words.append(w)


class ParakeetTranscriber:
    """Lazy-loading wrapper around onnx-asr or parakeet-mlx for NVIDIA Parakeet TDT 0.6B."""

    def __init__(self, models_dir: Optional[str] = None, accelerator: str = "cpu") -> None:
        self._models_dir = models_dir
        self._accelerator = accelerator
        self._runtime: Optional[str] = None
        self._model = None
        self._model_name: str = DEFAULT_ONNX_MODEL
        self._lock = threading.Lock()

    @property
    def model_name(self) -> str:
        return self._model_name

    def is_available(self) -> bool:
        return detect_parakeet_runtime() is not None

    def _ensure_loaded(self) -> None:
        if self._model is not None:
            return
        with self._lock:
            if self._model is not None:
                return
            runtime = detect_parakeet_runtime()
            if runtime is None:
                raise RuntimeError("Neither onnx-asr nor parakeet-mlx is installed")
            self._runtime = runtime
            t0 = time.monotonic()
            if runtime == "mlx":
                import parakeet_mlx

                model_id = os.environ.get("HUSHCAST_PARAKEET_MODEL", "").strip() or DEFAULT_MLX_MODEL
                self._model = parakeet_mlx.from_pretrained(model_id)
                self._model_name = model_id
                logger.info("Loaded Parakeet MLX (%s) in %.2fs", model_id, time.monotonic() - t0)
            else:
                import onnx_asr

                model_id = os.environ.get("HUSHCAST_PARAKEET_MODEL", "").strip() or DEFAULT_ONNX_MODEL
                use_cuda = self._accelerator == "cuda"
                providers = ["CUDAExecutionProvider", "CPUExecutionProvider"] if use_cuda else ["CPUExecutionProvider"]
                quant = os.environ.get("HUSHCAST_PARAKEET_QUANT", "").strip() or (None if use_cuda else "int8")
                kwargs: dict[str, object] = {"providers": providers}
                if quant:
                    kwargs["quantization"] = quant
                if self._models_dir:
                    kwargs["path"] = os.path.join(self._models_dir, "parakeet") if os.path.isdir(
                        os.path.join(self._models_dir, "parakeet")
                    ) else None
                    if kwargs["path"] is None:
                        kwargs.pop("path")
                try:
                    base_model = onnx_asr.load_model(model_id, **kwargs)
                except TypeError:
                    kwargs.pop("quantization", None)
                    base_model = onnx_asr.load_model(model_id, **kwargs)
                self._model = base_model.with_timestamps() if hasattr(base_model, "with_timestamps") else base_model
                self._model_name = f"onnx-asr {model_id}"
                logger.info(
                    "Loaded Parakeet ONNX (%s, providers=%s, quant=%s) in %.2fs",
                    model_id,
                    providers[0],
                    quant or "fp32",
                    time.monotonic() - t0,
                )

    def _transcribe_chunk_onnx(self, chunk: np.ndarray, chunk_start_s: float) -> list[WordDto]:
        res = self._model.recognize(chunk, sample_rate=16000)
        tokens = getattr(res, "tokens", None)
        timestamps = getattr(res, "timestamps", None)
        chunk_dur = len(chunk) / 16000.0
        if tokens and timestamps:
            return tokens_to_words(tokens, timestamps, chunk_offset_s=chunk_start_s, chunk_duration_s=chunk_dur)
        text = str(getattr(res, "text", res) or "").strip()
        if not text:
            return []
        toks = text.split()
        step = max(0.01, chunk_dur / len(toks))
        return [
            WordDto(
                start=round(chunk_start_s + i * step, 3),
                end=round(chunk_start_s + (i + 1) * step, 3),
                text=(" " + t) if i > 0 else t,
            )
            for i, t in enumerate(toks)
        ]

    def _transcribe_chunk_mlx(self, chunk: np.ndarray, chunk_start_s: float) -> list[WordDto]:
        import tempfile
        import wave

        # parakeet_mlx accepts a file path; write a tiny in-memory PCM WAV for this chunk
        pcm_i16 = np.clip(chunk * 32767.0, -32768, 32767).astype(np.int16)
        with tempfile.NamedTemporaryFile(suffix=".wav", delete=True) as tmp:
            with wave.open(tmp.name, "wb") as wf:
                wf.setnchannels(1)
                wf.setsampwidth(2)
                wf.setframerate(16000)
                wf.writeframes(pcm_i16.tobytes())
            res = self._model.transcribe(tmp.name)

        tokens: list[str] = []
        timestamps: list[float] = []
        for sent in getattr(res, "sentences", []) or []:
            for tok in getattr(sent, "tokens", []) or []:
                tokens.append(str(getattr(tok, "text", "")))
                timestamps.append(float(getattr(tok, "start", 0.0)))
        if tokens and timestamps:
            return tokens_to_words(
                tokens, timestamps, chunk_offset_s=chunk_start_s, chunk_duration_s=len(chunk) / 16000.0
            )
        text = str(getattr(res, "text", "") or "").strip()
        if not text:
            return []
        toks = text.split()
        step = max(0.01, (len(chunk) / 16000.0) / len(toks))
        return [
            WordDto(
                start=round(chunk_start_s + i * step, 3),
                end=round(chunk_start_s + (i + 1) * step, 3),
                text=(" " + t) if i > 0 else t,
            )
            for i, t in enumerate(toks)
        ]

    def transcribe(
        self,
        pcm_16k: np.ndarray,
        *,
        chunk_sec: float = DEFAULT_CHUNK_SEC,
        overlap_sec: float = DEFAULT_OVERLAP_SEC,
        cancel_event: Optional[threading.Event] = None,
        on_chunk_progress: Optional[Callable[[float], None]] = None,
    ) -> tuple[list[WordDto], list[SegmentDto]]:
        """
        Transcribes 16 kHz mono float32 PCM in overlapped chunks and returns
        `(words, segments)` with `words` stripped and `segments` built via `split_sentences()`.
        """
        if len(pcm_16k) == 0:
            return [], []
        self._ensure_loaded()

        sr = 16000
        total_samples = len(pcm_16k)
        chunk_samples = max(sr * 10, int(round(chunk_sec * sr)))
        overlap_samples = max(0, min(chunk_samples // 4, int(round(overlap_sec * sr))))
        step_samples = max(sr, chunk_samples - overlap_samples)

        flat_words: list[WordDto] = []
        pos = 0
        while pos < total_samples:
            if cancel_event is not None and cancel_event.is_set():
                raise RuntimeError("Job cancelled")
            end = min(total_samples, pos + chunk_samples)
            chunk = np.ascontiguousarray(pcm_16k[pos:end], dtype=np.float32)
            chunk_start_s = pos / float(sr)
            if self._runtime == "mlx":
                c_words = self._transcribe_chunk_mlx(chunk, chunk_start_s)
            else:
                c_words = self._transcribe_chunk_onnx(chunk, chunk_start_s)
            merge_chunk_words(flat_words, c_words, chunk_start_s=chunk_start_s, overlap_s=overlap_sec)
            if on_chunk_progress is not None:
                on_chunk_progress(min(1.0, end / float(total_samples)))
            if end >= total_samples:
                break
            pos += step_samples

        for i in range(len(flat_words) - 1):
            if flat_words[i + 1].start > flat_words[i].start and flat_words[i].end > flat_words[i + 1].start:
                flat_words[i].end = flat_words[i + 1].start

        segments = split_sentences(flat_words)
        words = [WordDto(start=w.start, end=w.end, text=w.text.strip()) for w in flat_words if w.text.strip()]
        return words, segments
