"""
NVIDIA Parakeet TDT 0.6B v2/v3 ASR backend for HushPod Cloud & Desktop Workers.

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

logger = logging.getLogger("hushpod_worker.asr_parakeet")

# Official 25 European languages supported by nvidia/parakeet-tdt-0.6b-v3
PARAKEET_V3_LANGUAGES: frozenset[str] = frozenset({
    "bg", "cs", "da", "de", "el", "en", "es", "et", "fi", "fr",
    "hr", "hu", "it", "lt", "lv", "mt", "nl", "pl", "pt", "ro",
    "ru", "sk", "sl", "sv", "uk",
})

DEFAULT_NEMO_MODEL = "nvidia/parakeet-tdt-0.6b-v3"
DEFAULT_ONNX_MODEL = "nemo-parakeet-tdt-0.6b-v3"
DEFAULT_MLX_MODEL = "mlx-community/parakeet-tdt-0.6b-v3"

DEFAULT_CHUNK_SEC = 300.0
DEFAULT_OVERLAP_SEC = 5.0
DEFAULT_NEMO_CHUNK_SEC = 30.0
DEFAULT_NEMO_OVERLAP_SEC = 3.0

GAP_RECOVERY_MIN_SEC = 6.0
GAP_RECOVERY_RMS_THRESHOLD = 0.015
GAP_RECOVERY_MIN_ACTIVE_FRAC = 0.25
GAP_RECOVERY_MIN_ACTIVE_SEC = 2.0
GAP_RECOVERY_SUBWIN_SEC = 20.0
GAP_RECOVERY_SUBWIN_OVERLAP_SEC = 2.0


def is_parakeet_language(lang: str) -> bool:
    code = (lang or "en").strip().lower().replace("_", "-").split("-")[0]
    return code in PARAKEET_V3_LANGUAGES


def detect_parakeet_runtime(accelerator: str = "auto") -> Optional[str]:
    """Returns 'mlx' on Apple Silicon, 'nemo' on CUDA if nemo_toolkit is installed, 'onnx' if onnx-asr is installed, else None."""
    override = os.environ.get("HUSHCAST_PARAKEET_RUNTIME", "").strip().lower()
    if override in ("mlx", "nemo", "onnx"):
        return override
    if platform.system() == "Darwin" and platform.machine() == "arm64":
        try:
            import parakeet_mlx  # noqa: F401
            return "mlx"
        except ImportError:
            pass
    use_cuda = accelerator == "cuda"
    if not use_cuda and accelerator == "auto":
        try:
            import torch
            use_cuda = bool(torch.cuda.is_available())
        except Exception:
            use_cuda = False
    if use_cuda:
        try:
            import nemo.collections.asr  # noqa: F401
            return "nemo"
        except ImportError:
            pass
    try:
        import onnx_asr  # noqa: F401
        return "onnx"
    except ImportError:
        pass
    try:
        import nemo.collections.asr  # noqa: F401
        return "nemo"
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


def _norm_word_token(text: str) -> str:
    return "".join(ch for ch in (text or "").lower() if ch.isalnum() or ch == "'")


def _ensure_leading_space(w: WordDto, has_prev: bool) -> WordDto:
    if has_prev and w.text and not w.text[0].isspace():
        return WordDto(start=w.start, end=w.end, text=" " + w.text)
    return w


def merge_chunk_words(
    all_words: list[WordDto],
    chunk_words: list[WordDto],
    *,
    chunk_start_s: float,
    overlap_s: float,
) -> None:
    """
    Merges `chunk_words` (already in absolute episode time) into `all_words`,
    using token-overlap alignment in the overlap window (falling back to the
    overlap midpoint) and preserving leading whitespace at chunk seams.
    """
    if not chunk_words:
        return
    if chunk_start_s <= 0.0 or not all_words:
        for w in chunk_words:
            all_words.append(_ensure_leading_space(w, bool(all_words)))
        return

    cutoff = chunk_start_s + 0.5 * overlap_s
    win_start = chunk_start_s - 0.5
    win_end = chunk_start_s + overlap_s + 0.5

    tail_start_idx = len(all_words)
    while tail_start_idx > 0 and all_words[tail_start_idx - 1].start >= win_start:
        tail_start_idx -= 1
    tail = all_words[tail_start_idx:]

    head_end_idx = 0
    while head_end_idx < len(chunk_words) and chunk_words[head_end_idx].start <= win_end:
        head_end_idx += 1
    head = chunk_words[:head_end_idx]

    tail_norm = [_norm_word_token(w.text) for w in tail]
    head_norm = [_norm_word_token(w.text) for w in head]

    best_match: Optional[tuple[int, int, int, float]] = None  # (match_len, -dist_to_cutoff, i, j)
    for i, tn in enumerate(tail_norm):
        if not tn:
            continue
        for j, hn in enumerate(head_norm):
            if tn != hn:
                continue
            if abs(tail[i].start - head[j].start) > 0.65:
                continue
            L = 1
            while (
                i + L < len(tail_norm)
                and j + L < len(head_norm)
                and tail_norm[i + L]
                and tail_norm[i + L] == head_norm[j + L]
                and abs(tail[i + L].start - head[j + L].start) <= 0.65
            ):
                L += 1
            mid_t = tail[i + L // 2].start
            dist = abs(mid_t - cutoff)
            # Require >=2 matching tokens, or 1 token with tight timestamp agreement near overlap
            if L >= 2 or (abs(tail[i].start - head[j].start) <= 0.35 and dist <= max(0.5, 0.5 * overlap_s)):
                cand = (L, -dist, i, j)
                if best_match is None or cand[:2] > best_match[:2]:
                    best_match = cand

    if best_match is not None:
        L, _, i, j = best_match
        split_offset = L // 2
        del all_words[tail_start_idx + i + split_offset :]
        for w in chunk_words[j + split_offset :]:
            all_words.append(_ensure_leading_space(w, bool(all_words)))
        return

    while all_words and all_words[-1].start >= cutoff:
        all_words.pop()
    for w in chunk_words:
        if w.start >= cutoff:
            all_words.append(_ensure_leading_space(w, bool(all_words)))



def find_speech_gaps(
    pcm_16k: np.ndarray,
    words: Sequence[WordDto],
    *,
    min_gap_sec: float = GAP_RECOVERY_MIN_SEC,
    rms_threshold: float = GAP_RECOVERY_RMS_THRESHOLD,
    min_active_frac: float = GAP_RECOVERY_MIN_ACTIVE_FRAC,
    min_active_sec: float = GAP_RECOVERY_MIN_ACTIVE_SEC,
    sr: int = 16000,
    window_start_s: float = 0.0,
    window_end_s: Optional[float] = None,
) -> list[tuple[float, float]]:
    """
    Finds time spans >= `min_gap_sec` with no transcribed words where the 16 kHz PCM
    contains speech-level energy (not silence). Used to detect Parakeet TDT blank-collapse
    dropouts so they can be re-transcribed cleanly.
    """
    total_dur = len(pcm_16k) / float(sr)
    win_s = max(0.0, float(window_start_s))
    win_e = min(total_dur, float(window_end_s) if window_end_s is not None else total_dur)
    if win_e - win_s < min_gap_sec:
        return []

    scoped = [w for w in words if w.end > win_s and w.start < win_e]
    candidates: list[tuple[float, float]] = []
    if not scoped:
        candidates.append((win_s, win_e))
    else:
        if scoped[0].start - win_s >= min_gap_sec:
            candidates.append((win_s, scoped[0].start))
        for i in range(1, len(scoped)):
            gs = scoped[i - 1].end
            ge = scoped[i].start
            if ge - gs >= min_gap_sec:
                candidates.append((gs, ge))
        if win_e - scoped[-1].end >= min_gap_sec:
            candidates.append((scoped[-1].end, win_e))

    frame_len = max(1, int(round(0.1 * sr)))  # 100 ms frames
    speech_gaps: list[tuple[float, float]] = []
    for gs, ge in candidates:
        s_idx = max(0, int(round(gs * sr)))
        e_idx = min(len(pcm_16k), int(round(ge * sr)))
        seg = pcm_16k[s_idx:e_idx]
        n_frames = len(seg) // frame_len
        if n_frames <= 0:
            continue
        frames = seg[: n_frames * frame_len].reshape(n_frames, frame_len)
        frame_rms = np.sqrt(np.mean(frames.astype(np.float32) ** 2, axis=1))
        active_frames = int(np.sum(frame_rms >= rms_threshold))
        active_sec = active_frames * 0.1
        active_frac = active_frames / float(n_frames)
        if active_frac >= min_active_frac and active_sec >= min_active_sec:
            speech_gaps.append((round(gs, 3), round(ge, 3)))
    return speech_gaps


class ParakeetTranscriber:
    """Lazy-loading wrapper around onnx-asr or parakeet-mlx for NVIDIA Parakeet TDT 0.6B."""

    def __init__(self, models_dir: Optional[str] = None, accelerator: str = "cpu") -> None:
        self._models_dir = models_dir
        self._accelerator = accelerator
        self._runtime: Optional[str] = None
        self._model = None
        self._nemo_dtype = None
        self._nemo_batch_size: int = 16
        self._model_name: str = DEFAULT_ONNX_MODEL
        self._lock = threading.Lock()

    @property
    def model_name(self) -> str:
        return self._model_name

    def is_available(self) -> bool:
        return detect_parakeet_runtime(self._accelerator) is not None

    def _ensure_loaded(self) -> None:
        if self._model is not None:
            return
        with self._lock:
            if self._model is not None:
                return
            runtime = detect_parakeet_runtime(self._accelerator)
            if runtime is None:
                raise RuntimeError("Neither nemo_toolkit, onnx-asr, nor parakeet-mlx is installed")
            self._runtime = runtime
            t0 = time.monotonic()
            if runtime == "mlx":
                import parakeet_mlx

                model_id = os.environ.get("HUSHCAST_PARAKEET_MODEL", "").strip() or DEFAULT_MLX_MODEL
                self._model = parakeet_mlx.from_pretrained(model_id)
                self._model_name = model_id
                logger.info("Loaded Parakeet MLX (%s) in %.2fs", model_id, time.monotonic() - t0)
            elif runtime == "nemo":
                import torch
                import nemo.collections.asr as nemo_asr

                raw_id = os.environ.get("HUSHCAST_PARAKEET_MODEL", "").strip()
                if not raw_id or raw_id == DEFAULT_ONNX_MODEL:
                    model_id = DEFAULT_NEMO_MODEL
                else:
                    model_id = raw_id
                # Silence noisy NeMo info logs during loading/transcribe
                logging.getLogger("nemo_logger").setLevel(logging.WARNING)
                asr_model = nemo_asr.models.ASRModel.from_pretrained(model_name=model_id)
                asr_model.eval()
                if torch.cuda.is_available():
                    cc = torch.cuda.get_device_capability(0)
                    vram_gb = torch.cuda.get_device_properties(0).total_memory / (1024 ** 3)
                    # Default to fp32 for Parakeet TDT stability (bf16 autocast + batched TDT can
                    # trigger blank-collapse dropouts on acoustic/loudness transitions). Set
                    # HUSHCAST_PARAKEET_DTYPE=bf16 to opt into bf16 on Ampere+.
                    env_dtype = os.environ.get("HUSHCAST_PARAKEET_DTYPE", "").strip().lower()
                    if env_dtype in ("bf16", "bfloat16") and cc[0] >= 8:
                        dtype = torch.bfloat16
                    else:
                        dtype = torch.float32
                    asr_model = asr_model.cuda()
                    self._nemo_dtype = dtype
                    env_bs = os.environ.get("HUSHCAST_PARAKEET_BATCH_SIZE", "").strip()
                    if env_bs.isdigit() and int(env_bs) > 0:
                        self._nemo_batch_size = int(env_bs)
                    else:
                        self._nemo_batch_size = 16 if vram_gb >= 20.0 else 8
                else:
                    self._nemo_dtype = torch.float32
                    self._nemo_batch_size = 4
                self._model = asr_model
                self._model_name = f"nemo {model_id}"
                logger.info(
                    "Loaded Parakeet NeMo (%s, dtype=%s, bs=%d) in %.2fs",
                    model_id,
                    self._nemo_dtype,
                    self._nemo_batch_size,
                    time.monotonic() - t0,
                )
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

    @staticmethod
    def _nemo_hyp_to_words(hyp: object, chunk_start_s: float, chunk_dur: float) -> list[WordDto]:
        ts = getattr(hyp, "timestamp", None)
        word_entries = ts.get("word") if isinstance(ts, dict) else None
        if word_entries:
            out: list[WordDto] = []
            for entry in word_entries:
                w_txt = str(entry.get("word") or "").strip()
                if not w_txt:
                    continue
                ws = round(chunk_start_s + max(0.0, float(entry.get("start", 0.0))), 3)
                raw_end = float(entry.get("end", ws - chunk_start_s + 0.02))
                we = round(chunk_start_s + max(raw_end, (ws - chunk_start_s) + 0.02), 3)
                out.append(WordDto(start=ws, end=we, text=(" " + w_txt) if out else w_txt))
            for i in range(len(out) - 1):
                if out[i + 1].start > out[i].start and out[i].end > out[i + 1].start:
                    out[i].end = out[i + 1].start
            return out
        text = str(getattr(hyp, "text", hyp) or "").strip()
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

    def _transcribe_nemo(
        self,
        pcm_16k: np.ndarray,
        *,
        chunk_sec: float,
        overlap_sec: float,
        cancel_event: Optional[threading.Event] = None,
        on_chunk_progress: Optional[Callable[[float], None]] = None,
    ) -> list[WordDto]:
        import contextlib
        import torch

        sr = 16000
        total_samples = len(pcm_16k)
        chunk_samples = max(sr * 10, int(round(chunk_sec * sr)))
        overlap_samples = max(0, min(chunk_samples // 4, int(round(overlap_sec * sr))))
        step_samples = max(sr, chunk_samples - overlap_samples)

        # Store only (pos, end) index ranges; slice contiguous float32 chunks lazily per batch
        # to avoid duplicating 1+ GB of PCM upfront on 3-4h episodes.
        chunk_ranges: list[tuple[int, int]] = []
        pos = 0
        while pos < total_samples:
            end = min(total_samples, pos + chunk_samples)
            chunk_ranges.append((pos, end))
            if end >= total_samples:
                break
            pos += step_samples

        flat_words: list[WordDto] = []
        bs = max(1, int(self._nemo_batch_size))
        use_amp = torch.cuda.is_available() and self._nemo_dtype in (torch.bfloat16, torch.float16)

        # On job 2+ in a warm GPU container, rebuild the TDT decoding strategy to drop any
        # CUDA graph captured before llama.cpp / onnxruntime-gpu ran, preventing illegal memory
        # access while preserving full CUDA-graph decoding speed (~400-500x RTF).
        n_calls = getattr(self, "_nemo_calls", 0)
        if n_calls > 0 and torch.cuda.is_available():
            try:
                self._model.change_decoding_strategy(self._model.cfg.decoding)
            except Exception:
                logger.debug("NeMo decoding strategy reset skipped", exc_info=True)
        self._nemo_calls = n_calls + 1

        try:
            b0 = 0
            while b0 < len(chunk_ranges):
                if cancel_event is not None and cancel_event.is_set():
                    raise RuntimeError("Job cancelled")
                batch_ranges = chunk_ranges[b0 : b0 + bs]
                arrays = [
                    np.ascontiguousarray(pcm_16k[s:e], dtype=np.float32)
                    for s, e in batch_ranges
                ]
                ctx = torch.amp.autocast("cuda", dtype=self._nemo_dtype) if use_amp else contextlib.nullcontext()
                try:
                    with torch.inference_mode(), ctx:
                        hyps = self._model.transcribe(
                            arrays,
                            batch_size=len(arrays),
                            timestamps=True,
                            verbose=False,
                        )
                except torch.cuda.OutOfMemoryError:
                    if bs > 1:
                        bs = max(1, bs // 2)
                        logger.warning("Parakeet NeMo CUDA OOM; halving batch size to %d and retrying", bs)
                        del arrays
                        torch.cuda.empty_cache()
                        continue
                    raise
                # NeMo may return (hyps, ...) tuple in some versions
                if isinstance(hyps, tuple):
                    hyps = hyps[0]
                for (start_sample, end_sample), hyp in zip(batch_ranges, hyps):
                    chunk_start_s = start_sample / float(sr)
                    chunk_dur = (end_sample - start_sample) / float(sr)
                    c_words = self._nemo_hyp_to_words(hyp, chunk_start_s, chunk_dur)
                    merge_chunk_words(flat_words, c_words, chunk_start_s=chunk_start_s, overlap_s=overlap_sec)
                if on_chunk_progress is not None:
                    on_chunk_progress(min(1.0, batch_ranges[-1][1] / float(total_samples)))
                b0 += len(batch_ranges)
        except Exception:
            if torch.cuda.is_available():
                torch.cuda.empty_cache()
            raise

        return flat_words

    def _transcribe_single_window(self, chunk: np.ndarray, chunk_start_s: float) -> list[WordDto]:
        """Re-transcribes a single audio slice (batch_size=1, fp32 for NeMo) for gap recovery."""
        if self._runtime == "nemo":
            import torch

            arr = np.ascontiguousarray(chunk, dtype=np.float32)
            with torch.inference_mode():
                hyps = self._model.transcribe(
                    [arr],
                    batch_size=1,
                    timestamps=True,
                    verbose=False,
                )
            if isinstance(hyps, tuple):
                hyps = hyps[0]
            if not hyps:
                return []
            return self._nemo_hyp_to_words(hyps[0], chunk_start_s, len(arr) / 16000.0)
        if self._runtime == "mlx":
            return self._transcribe_chunk_mlx(chunk, chunk_start_s)
        return self._transcribe_chunk_onnx(chunk, chunk_start_s)

    def _recover_speech_gaps(
        self,
        pcm_16k: np.ndarray,
        flat_words: list[WordDto],
        *,
        cancel_event: Optional[threading.Event] = None,
        gap_fallback: Optional[Callable[[float, float], list[WordDto]]] = None,
    ) -> list[WordDto]:
        """
        Detects multi-second spans where PCM has speech energy but Parakeet emitted no words
        (TDT blank-collapse) and recovers them via shifted single-window fp32 retries, with an
        optional fallback decoder (e.g. faster-whisper) if a stubborn gap remains.
        """
        sr = 16000
        total_dur = len(pcm_16k) / float(sr)
        gaps = find_speech_gaps(pcm_16k, flat_words, sr=sr)
        if not gaps:
            return flat_words

        recovered_all: list[WordDto] = []
        nemo_recovered = 0
        fallback_recovered = 0

        for gs, ge in gaps:
            if cancel_event is not None and cancel_event.is_set():
                raise RuntimeError("Job cancelled")

            win_s = max(0.0, gs - 1.0)
            win_e = min(total_dur, ge + 1.0)
            sub_words: list[WordDto] = []
            cur_s = win_s
            while cur_s < win_e - 0.25:
                if cancel_event is not None and cancel_event.is_set():
                    raise RuntimeError("Job cancelled")
                cur_e = min(win_e, cur_s + GAP_RECOVERY_SUBWIN_SEC)
                s_idx = max(0, int(round(cur_s * sr)))
                e_idx = min(len(pcm_16k), int(round(cur_e * sr)))
                if e_idx - s_idx >= sr // 2:
                    sub_pcm = np.ascontiguousarray(pcm_16k[s_idx:e_idx], dtype=np.float32)
                    c_words = self._transcribe_single_window(sub_pcm, cur_s)
                    if not sub_words:
                        for w in c_words:
                            sub_words.append(_ensure_leading_space(w, bool(sub_words)))
                    else:
                        merge_chunk_words(
                            sub_words,
                            c_words,
                            chunk_start_s=cur_s,
                            overlap_s=GAP_RECOVERY_SUBWIN_OVERLAP_SEC,
                        )
                if cur_e >= win_e:
                    break
                cur_s = max(cur_s + 1.0, cur_e - GAP_RECOVERY_SUBWIN_OVERLAP_SEC)

            kept = [
                w for w in sub_words
                if gs <= 0.5 * (w.start + w.end) <= ge and w.text.strip()
            ]
            nemo_recovered += len(kept)

            # If Parakeet's own shifted retry still left a speech gap inside [gs, ge],
            # invoke the optional fallback decoder (e.g. faster-whisper) on just the remainder.
            if gap_fallback is not None:
                rem_gaps = find_speech_gaps(
                    pcm_16k,
                    kept,
                    sr=sr,
                    window_start_s=gs,
                    window_end_s=ge,
                )
                for r_gs, r_ge in rem_gaps:
                    if cancel_event is not None and cancel_event.is_set():
                        raise RuntimeError("Job cancelled")
                    fb_s = max(0.0, r_gs - 0.5)
                    fb_e = min(total_dur, r_ge + 0.5)
                    try:
                        fb_words = gap_fallback(fb_s, fb_e) or []
                    except Exception:
                        logger.warning("Gap fallback decoder failed for %.1f-%.1fs", r_gs, r_ge, exc_info=True)
                        fb_words = []
                    fb_kept = [
                        w for w in fb_words
                        if r_gs <= 0.5 * (w.start + w.end) <= r_ge and w.text.strip()
                    ]
                    fallback_recovered += len(fb_kept)
                    kept.extend(fb_kept)

            recovered_all.extend(kept)

        # Deduplicate recovered words against nearby original words at gap boundaries
        # (a ±1s retry window can re-emit a boundary word with a slightly shifted midpoint).
        deduped_recovered: list[WordDto] = []
        for rw in recovered_all:
            r_tok = _norm_word_token(rw.text)
            if r_tok and any(
                (abs(ow.start - rw.start) <= 0.45 or abs(ow.end - rw.end) <= 0.45)
                and _norm_word_token(ow.text) == r_tok
                for ow in flat_words
            ):
                continue
            deduped_recovered.append(rw)

        if not deduped_recovered:
            return flat_words

        merged = list(flat_words) + deduped_recovered
        merged.sort(key=lambda w: (w.start, w.end))
        out: list[WordDto] = []
        for w in merged:
            txt = w.text.strip()
            if not txt:
                continue
            out.append(WordDto(start=w.start, end=w.end, text=(" " + txt) if out else txt))
        logger.info(
            "Recovered %d missing words across %d speech gap(s) (parakeet_retry=%d, fallback=%d)",
            len(deduped_recovered),
            len(gaps),
            nemo_recovered,
            fallback_recovered,
        )
        return out

    def transcribe(
        self,
        pcm_16k: np.ndarray,
        *,
        chunk_sec: float = DEFAULT_CHUNK_SEC,
        overlap_sec: float = DEFAULT_OVERLAP_SEC,
        cancel_event: Optional[threading.Event] = None,
        on_chunk_progress: Optional[Callable[[float], None]] = None,
        gap_fallback: Optional[Callable[[float, float], list[WordDto]]] = None,
    ) -> tuple[list[WordDto], list[SegmentDto]]:
        """
        Transcribes 16 kHz mono float32 PCM in overlapped chunks and returns
        `(words, segments)` with `words` stripped and `segments` built via `split_sentences()`.
        """
        if len(pcm_16k) == 0:
            return [], []
        self._ensure_loaded()

        if self._runtime == "nemo":
            n_chunk = DEFAULT_NEMO_CHUNK_SEC if chunk_sec == DEFAULT_CHUNK_SEC else chunk_sec
            n_overlap = DEFAULT_NEMO_OVERLAP_SEC if overlap_sec == DEFAULT_OVERLAP_SEC else overlap_sec
            flat_words = self._transcribe_nemo(
                pcm_16k,
                chunk_sec=n_chunk,
                overlap_sec=n_overlap,
                cancel_event=cancel_event,
                on_chunk_progress=on_chunk_progress,
            )
        else:
            sr = 16000
            total_samples = len(pcm_16k)
            chunk_samples = max(sr * 10, int(round(chunk_sec * sr)))
            overlap_samples = max(0, min(chunk_samples // 4, int(round(overlap_sec * sr))))
            step_samples = max(sr, chunk_samples - overlap_samples)

            flat_words = []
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

        gapfill_env = os.environ.get("HUSHCAST_PARAKEET_GAPFILL", "1").strip().lower()
        if gapfill_env not in ("0", "false", "no", "off"):
            flat_words = self._recover_speech_gaps(
                pcm_16k,
                flat_words,
                cancel_event=cancel_event,
                gap_fallback=gap_fallback,
            )

        for i in range(len(flat_words) - 1):
            if flat_words[i + 1].start > flat_words[i].start and flat_words[i].end > flat_words[i + 1].start:
                flat_words[i].end = flat_words[i + 1].start

        segments = split_sentences(flat_words)
        words = [WordDto(start=w.start, end=w.end, text=w.text.strip()) for w in flat_words if w.text.strip()]
        return words, segments
