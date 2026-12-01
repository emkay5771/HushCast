from __future__ import annotations

import logging
import os
import re
import threading
import time
import unicodedata
from typing import NamedTuple, Optional

import numpy as np

from .models import SegmentDto, WordDto

logger = logging.getLogger("hushpod_worker.forced_align")

_ALPHA_RE = re.compile(r"[^a-z]+")

# MMS_FA span scores are mean token probabilities in 0..1 (production: p10 0.45, p50 0.95).
# Below this a word was likely forced onto audio that doesn't contain it, so it keeps its old time.
MIN_WORD_SCORE = 0.30
MAX_WORD_SPAN_S = 1.5


def normalize_align_word(text: str) -> str:
    """Normalize a transcript word to lowercase ASCII a-z for MMS_FA (folding Latin diacritics)."""
    cleaned = text.lower().replace("'", "").replace("\u2019", "")
    # Fold Latin diacritics (e.g. café -> cafe) before stripping non-a-z (A8)
    nfkd = unicodedata.normalize("NFKD", cleaned)
    ascii_folded = "".join(ch for ch in nfkd if not unicodedata.combining(ch))
    return _ALPHA_RE.sub("", ascii_folded)


def count_alignable_words(words: list[WordDto]) -> int:
    """Words MMS_FA can align at all (some a-z letters after normalizing); numbers and symbols can't."""
    return sum(1 for w in words if normalize_align_word(w.text))


class ForcedAligner:
    """
    Optional CTC phoneme-level forced aligner using torchaudio's MMS_FA bundle.
    Refines Whisper word [start, end] timestamps to ~10-20ms acoustic boundaries.
    Gracefully no-ops when torch/torchaudio are not installed.
    """

    def __init__(self, models_dir: Optional[str] = None) -> None:
        self._lock = threading.Lock()
        self._loaded = False
        self._available: Optional[bool] = None
        self._model = None
        self._tokenizer = None
        self._aligner = None
        self._labels: tuple[str, ...] = ()
        self._device = "cpu"
        self._sample_rate = 16000
        self._batchable = False
        if models_dir:
            os.environ.setdefault("TORCH_HOME", str(models_dir))

    def is_available(self) -> bool:
        if self._available is not None:
            return self._available
        try:
            import torch  # noqa: F401
            import torchaudio  # noqa: F401
            from torchaudio.pipelines import MMS_FA  # noqa: F401

            self._available = True
        except Exception:
            self._available = False
        return self._available

    def _ensure_loaded(self) -> bool:
        if self._loaded:
            return self._model is not None
        with self._lock:
            if self._loaded:
                return self._model is not None
            self._loaded = True
            if not self.is_available():
                return False
            try:
                import torch
                from torchaudio.pipelines import MMS_FA as bundle

                if torch.cuda.is_available():
                    self._device = "cuda"
                elif getattr(torch.backends, "mps", None) is not None and torch.backends.mps.is_available():
                    self._device = "mps"
                else:
                    self._device = "cpu"
                self._sample_rate = int(getattr(bundle, "sample_rate", 16000))
                model = bundle.get_model(with_star=False).to(self._device)
                model.eval()
                if self._device == "cuda":
                    model = model.half()
                self._model = model
                self._tokenizer = bundle.get_tokenizer()
                self._aligner = bundle.get_aligner()
                try:
                    self._labels = tuple(bundle.get_labels(star=None))
                except TypeError:
                    self._labels = tuple(bundle.get_labels())
                self._batchable = _is_batchable(model)
                logger.info(
                    "Loaded MMS_FA forced aligner on %s (batch size %d)", self._device, self._batch_size()
                )
                return True
            except Exception as exc:
                logger.warning("Failed to load MMS_FA forced aligner: %s", exc)
                self._model = None
                return False

    def _batch_size(self) -> int:
        """How many alignment windows to run through MMS_FA at once (W5)."""
        if not self._batchable:
            return 1
        env = os.environ.get("HUSHCAST_FA_BATCH", "").strip()
        if env.isdigit() and int(env) >= 1:
            return int(env)
        # CUDA only. Measured on an M-series Mac (8 x <=20 s windows, MMS_FA architecture):
        # MPS 4.7 s one at a time vs 6.4 s batched, and the CPU is slower batched too.
        if self._device != "cuda":
            return 1
        try:
            import torch

            total_gb = torch.cuda.get_device_properties(0).total_memory / (1024**3)
            if total_gb >= 20.0:
                return 24
        except Exception:
            pass
        return 12

    def _emissions(self, chunks: list[np.ndarray]) -> list:
        """
        CTC emissions (log-probabilities, [frames, tokens] float32 on the CPU) for each window.
        Several windows are padded to one length and run as a single batch when that is safe
        (`_is_batchable`): each window is normalized on its own, exactly as the bundle's wrapper
        does, and `lengths` masks the padding, so every window gets the same emission as alone.
        """
        import contextlib

        import torch

        use_fp16 = self._device == "cuda"
        in_dtype = torch.float16 if use_fp16 else torch.float32

        def _amp():
            if use_fp16:
                return torch.amp.autocast("cuda", dtype=torch.float16)
            return contextlib.nullcontext()

        if len(chunks) == 1 or not self._batchable:
            out = []
            for chunk in chunks:
                wav = torch.from_numpy(chunk).unsqueeze(0).to(device=self._device, dtype=in_dtype)
                with torch.inference_mode(), _amp():
                    emission, _ = self._model(wav)
                out.append(emission[0].float().cpu())
            return out

        wrapper = self._model
        with torch.inference_mode():
            rows = []
            for chunk in chunks:
                w = torch.from_numpy(chunk).unsqueeze(0).to(device=self._device, dtype=torch.float32)
                if wrapper.normalize_waveform:
                    w = torch.nn.functional.layer_norm(w, w.shape)
                rows.append(w[0].to(dtype=in_dtype))
            lengths = torch.tensor([len(c) for c in chunks], device=self._device)
            batch = torch.nn.utils.rnn.pad_sequence(rows, batch_first=True)
            with _amp():
                emission, out_lens = wrapper.model(batch, lengths)
            emission = emission.float()
            if wrapper.apply_log_softmax:
                emission = torch.nn.functional.log_softmax(emission, dim=-1)
            emission = emission.cpu()
            out_lens = out_lens.cpu()
        return [emission[b, : int(out_lens[b])] for b in range(len(chunks))]

    def align_words(
        self,
        pcm_16k: np.ndarray,
        segments: list[SegmentDto],
        words: list[WordDto],
        *,
        max_window_sec: float = 20.0,
        pad_sec: float = 0.15,
        cancel_event: Optional[threading.Event] = None,
        min_score: float = MIN_WORD_SCORE,
        word_scores: Optional[list[float]] = None,
        early_abort_min_fraction: Optional[float] = None,
    ) -> int:
        """
        Refines `words` timestamps in-place using CTC forced alignment grouped into
        windows of up to `max_window_sec`. A word is moved only when its mean MMS_FA token
        score is at least `min_score`. Returns the number of words refined.
        """
        if len(pcm_16k) == 0 or not words or not segments:
            return 0

        # A8: Skip MMS_FA if majority of words have no Latin characters (e.g. CJK, Arabic, Cyrillic)
        sample_words = words[: min(40, len(words))]
        latin_count = sum(1 for w in sample_words if normalize_align_word(w.text))
        if sample_words and latin_count < len(sample_words) * 0.35:
            logger.info("Skipping MMS_FA forced alignment for non-Latin transcript")
            return 0

        if not self._ensure_loaded():
            return 0

        t_fa = time.monotonic()
        total_samples = len(pcm_16k)
        sr = self._sample_rate
        jobs: list[_Window] = []
        for idx_list in _group_windows(words, max_window_sec):
            norm_pairs: list[tuple[int, str]] = []
            for wi in idx_list:
                nw = normalize_align_word(words[wi].text)
                if nw:
                    norm_pairs.append((wi, nw))
            if not norm_pairs:
                continue

            raw_s = words[idx_list[0]].start
            raw_e = words[idx_list[-1]].end
            if raw_e <= raw_s:
                raw_e = raw_s + 0.5
            chunk_s = max(0.0, raw_s - pad_sec)
            chunk_e = min(total_samples / float(sr), raw_e + pad_sec)
            s_idx = int(chunk_s * sr)
            e_idx = int(chunk_e * sr)
            if e_idx - s_idx < int(0.1 * sr):
                continue
            jobs.append(_Window(chunk_s, s_idx, e_idx, norm_pairs))

        # Similar lengths share a batch so little of it is padding. Windows are independent,
        # so the order they run in doesn't change any result.
        jobs.sort(key=lambda j: j.e_idx - j.s_idx, reverse=True)

        refined = 0
        attempted = 0
        total_alignable_jobs = sum(len(j.norm_pairs) for j in jobs)
        max_misses: Optional[int] = None
        if early_abort_min_fraction is not None and 0.0 < early_abort_min_fraction <= 1.0 and total_alignable_jobs > 0:
            required = int(total_alignable_jobs * early_abort_min_fraction)
            max_misses = total_alignable_jobs - required
        scores_log: list[float] = []
        internal_scores = word_scores if word_scores is not None else [-1.0] * len(words)
        ctc_hits: list[WordDto] = []
        scan_ctc = (
            bool(self._labels)
            and os.environ.get("HUSHCAST_CTC_PROFANITY_RECOVER", "1").strip() != "0"
        )
        pos = 0
        while pos < len(jobs):
            if cancel_event is not None and cancel_event.is_set():
                logger.info("Forced alignment cancelled after %d words", refined)
                break
            batch = jobs[pos : pos + self._batch_size()]
            pos += len(batch)
            chunks = [pcm_16k[j.s_idx : j.e_idx] for j in batch]
            try:
                emissions = self._emissions(chunks)
            except Exception:
                if len(batch) == 1 or not self._batchable:
                    logger.debug("MMS_FA window alignment skipped", exc_info=True)
                    continue
                logger.warning("Batched MMS_FA failed; aligning one window at a time", exc_info=True)
                self._batchable = False
                _free_device_cache(self._device)
                pos -= len(batch)
                continue

            for job, em_cpu in zip(batch, emissions):
                try:
                    if em_cpu.size(0) == 0:
                        continue
                    tokens = self._tokenizer([nw for _, nw in job.norm_pairs])
                    spans_list = self._aligner(em_cpu, tokens)
                    if len(spans_list) != len(job.norm_pairs):
                        continue
                    ratio = (job.e_idx - job.s_idx) / float(em_cpu.size(0) * sr)
                    refined += _apply_spans(
                        words, job.norm_pairs, spans_list, job.chunk_s, ratio, min_score, scores_log, internal_scores
                    )
                    attempted += len(job.norm_pairs)
                    if scan_ctc:
                        ctc_hits.extend(
                            scan_ctc_profanity(em_cpu, self._labels, job.chunk_s, ratio)
                        )
                except Exception:
                    logger.debug("MMS_FA window alignment skipped", exc_info=True)
                    continue

            if max_misses is not None and (attempted - refined) > max_misses:
                logger.info(
                    "MMS_FA early-abort after %d/%d alignable words (%d aligned, %d missed > max %d) in %.2fs",
                    attempted,
                    total_alignable_jobs,
                    refined,
                    attempted - refined,
                    max_misses,
                    time.monotonic() - t_fa,
                )
                break

        if ctc_hits:
            n_ctc = _apply_ctc_profanity_hits(words, ctc_hits, internal_scores, segments=segments)
            if n_ctc > 0:
                logger.info(
                    "MMS_FA CTC acoustic scan recovered %d missed profanity word(s) (from %d raw hits)",
                    n_ctc,
                    len(ctc_hits),
                )

        if self._device != "cuda":
            _free_device_cache(self._device)

        if scores_log:
            arr_s = np.asarray(scores_log, dtype=np.float32)
            n_alignable = count_alignable_words(words)
            alignable_pct = (100.0 * refined / n_alignable) if n_alignable > 0 else 0.0
            logger.info(
                "MMS_FA aligned %d/%d words (%d alignable, %.1f%% alignable; score >= %.2f; p10=%.3f p50=%.3f p90=%.3f) in %.2fs",
                refined,
                len(words),
                n_alignable,
                alignable_pct,
                min_score,
                float(np.percentile(arr_s, 10)),
                float(np.percentile(arr_s, 50)),
                float(np.percentile(arr_s, 90)),
                time.monotonic() - t_fa,
            )

        return refined


class _Window(NamedTuple):
    chunk_s: float
    s_idx: int
    e_idx: int
    norm_pairs: list[tuple[int, str]]


def _group_windows(words: list[WordDto], max_window_sec: float) -> list[list[int]]:
    """Groups word indices into contiguous time windows of at most `max_window_sec`."""
    windows: list[list[int]] = []
    cur_indices: list[int] = []
    win_start = words[0].start
    for idx, w in enumerate(words):
        if cur_indices and (w.end - win_start > max_window_sec or w.start - words[cur_indices[-1]].end > 2.5):
            windows.append(cur_indices)
            cur_indices = [idx]
            win_start = w.start
        else:
            cur_indices.append(idx)
    if cur_indices:
        windows.append(cur_indices)
    return windows


def _apply_spans(
    words: list[WordDto],
    norm_pairs: list[tuple[int, str]],
    spans_list,
    chunk_s: float,
    ratio: float,
    min_score: float,
    scores_log: list[float],
    word_scores: Optional[list[float]] = None,
) -> int:
    """Moves each word to its aligned span when the span is sane and confident. Returns the count."""
    refined = 0
    for (wi, _), spans in zip(norm_pairs, spans_list):
        if not spans:
            continue
        avg_score = sum(float(sp.score) for sp in spans) / len(spans)
        scores_log.append(avg_score)
        if word_scores is not None and 0 <= wi < len(word_scores):
            word_scores[wi] = avg_score
        ns = round(chunk_s + spans[0].start * ratio, 3)
        ne = round(chunk_s + spans[-1].end * ratio, 3)
        # Sane span (<= 1.5 s per word, V23) and a confident alignment. The scores are mean token
        # probabilities in 0..1; a word forced onto audio that doesn't contain it scores low.
        if ne > ns and (ne - ns) <= MAX_WORD_SPAN_S and avg_score >= min_score:
            words[wi].start = ns
            words[wi].end = ne
            refined += 1
    return refined


def _free_device_cache(device: str) -> None:
    if device != "cuda":
        return
    try:
        import torch

        torch.cuda.empty_cache()
    except Exception:
        pass


def _is_batchable(model) -> bool:
    """
    True when windows can be padded into one batch without changing any window's emission:
    the bundle wrapper exposes its inner model and flags, and no feature-extractor layer uses
    GroupNorm (which normalizes over time, so padding would change it). MMS_FA uses per-frame
    LayerNorm ("layer_norm" extractor mode), and the encoder masks padded frames via `lengths`.
    """
    try:
        import torch

        if getattr(model, "append_star", True):
            return False
        if not hasattr(model, "normalize_waveform") or not hasattr(model, "apply_log_softmax"):
            return False
        inner = getattr(model, "model", None)
        conv_layers = inner.feature_extractor.conv_layers
        for layer in conv_layers:
            if isinstance(getattr(layer, "layer_norm", None), torch.nn.GroupNorm):
                return False
        return True
    except Exception:
        return False


# ---------------------------------------------------------------------------------------------
# Zero-cost MMS_FA CTC acoustic profanity recovery:
# Reuses the per-frame character log-probs (`em_cpu`) already computed during forced alignment
# to catch dropped or language-model-substituted high-severity profanity (e.g. "What the [fuck]",
# "William Fox" -> "William fuck") with 0.0s extra GPU time and ~20ms CPU overhead.
# ---------------------------------------------------------------------------------------------

_CTC_PROFANITY_PATTERNS: tuple[tuple[re.Pattern[str], str], ...] = (
    # Unmistakable multi-syllable swear sequences (strict 'u' prevents 'faking'/'faked'/'faker'/'fact').
    (re.compile(r"bul+sh[ie]t"), "bullshit"),
    (re.compile(r"fu+c*k+in+g?"), "fucking"),
    (re.compile(r"fu+c*k+er+s?"), "fucker"),
    (re.compile(r"fu+c*k+(?:ed|t)"), "fucked"),
    # Shorter roots require word boundaries (40ms blank_gap_frames=2) and strict vowel/consonant patterns
    # so 'cant', 'beach', 'sheet', 'push it' cannot false-positive.
    (re.compile(r"\bfu+c*k+\b"), "fuck"),
    (re.compile(r"\bsh[ie]t+y\b"), "shitty"),
    (re.compile(r"\bsh[ie]t+in+g?\b"), "shitting"),
    (re.compile(r"\bsh[ie]t+\b"), "shit"),
    (re.compile(r"\bbit+ch(?:es|in+g?)?\b"), "bitch"),
    (re.compile(r"\bcu+nt+s?\b"), "cunt"),
)

_CTC_CONFUSABLE_WORDS: frozenset[str] = frozenset({
    "buck", "bucking", "fox", "fork", "fudge", "funk", "duck", "ducking",
    "tucking", "trucking", "sucking", "pluck", "plucking", "freaking", "fricking",
    "ship", "sheet", "shoot", "shut", "shed", "chanel", "beach", "pitch", "stitch",
})

_EXISTING_PROFANITY_RE = re.compile(
    r"^(?:fuck\w*|motherfuck\w*|shit\w*|bullshit\w*|bitch\w*|asshole\w*|bastard\w*|"
    r"cunt\w*|dick\w*|piss\w*|damn\w*|goddamn\w*|hell|crap\w*)$",
    re.IGNORECASE,
)


def scan_ctc_profanity(
    em_cpu,
    labels: tuple[str, ...],
    chunk_s: float,
    ratio: float,
    *,
    min_mean_prob: float = 0.52,
    blank_gap_frames: int = 2,
) -> list[WordDto]:
    """Greedy-decodes an MMS_FA CTC emission matrix `[T, V]` and returns high-confidence profanity hits."""
    if em_cpu is None or not labels:
        return []
    arr = em_cpu.numpy() if hasattr(em_cpu, "numpy") else np.asarray(em_cpu)
    if arr.ndim != 2 or arr.shape[0] == 0:
        return []

    top_ids = np.argmax(arr, axis=-1)
    top_logp = arr[np.arange(arr.shape[0]), top_ids]
    top_probs = np.exp(np.clip(top_logp, -20.0, 0.0))

    # Build collapsed character stream with space separators on >= blank_gap_frames consecutive blanks.
    # Track sum_prob & frame_count per character so we gate on true frame-mean probability, not peak.
    chars: list[str] = []
    char_frames: list[tuple[int, int, float, int]] = []  # (start_f, end_f, sum_prob, count)
    prev_id = 0
    blank_run = 0

    for f_idx in range(len(top_ids)):
        tid = int(top_ids[f_idx])
        if tid == 0:
            blank_run += 1
            prev_id = 0
            continue
        if blank_run >= blank_gap_frames and chars and chars[-1] != " ":
            chars.append(" ")
            char_frames.append((f_idx, f_idx, 0.0, 0))
        blank_run = 0
        p = float(top_probs[f_idx])
        if tid == prev_id and char_frames:
            sf, _, sp, cnt = char_frames[-1]
            char_frames[-1] = (sf, f_idx + 1, sp + p, cnt + 1)
        else:
            ch = labels[tid] if tid < len(labels) else ""
            if ch and ch != "-" and ch != "*":
                chars.append(ch)
                char_frames.append((f_idx, f_idx + 1, p, 1))
        prev_id = tid

    if not chars:
        return []
    decoded = "".join(chars)

    hits: list[WordDto] = []
    seen_spans: list[tuple[float, float]] = []
    for pat, canonical in _CTC_PROFANITY_PATTERNS:
        for m in pat.finditer(decoded):
            c0, c1 = m.start(), m.end()
            seg_frames = [cf for cf in char_frames[c0:c1] if cf[3] > 0]
            if not seg_frames:
                continue
            tot_p = sum(sp for _, _, sp, _ in seg_frames)
            tot_cnt = sum(cnt for _, _, _, cnt in seg_frames)
            mean_p = tot_p / max(1, tot_cnt)
            if mean_p < min_mean_prob:
                continue
            ws = round(chunk_s + seg_frames[0][0] * ratio, 3)
            we = round(chunk_s + seg_frames[-1][1] * ratio, 3)
            dur = we - ws
            if dur < 0.07 or dur > 0.90:
                continue
            if any(not (we < s0 or ws > s1) for s0, s1 in seen_spans):
                continue
            seen_spans.append((ws, we))
            hits.append(WordDto(start=ws, end=we, text=canonical))
    return hits


def _apply_ctc_profanity_hits(
    words: list[WordDto],
    ctc_hits: list[WordDto],
    word_scores: list[float],
    *,
    segments: Optional[list[SegmentDto]] = None,
    low_score_threshold: float = 0.48,
    confusable_score_threshold: float = 0.58,
) -> int:
    """Splices corroborated CTC profanity hits into `words` and keeps `segments` & `word_scores` in sync."""
    if not ctc_hits:
        return 0

    def _is_prof(txt: str) -> bool:
        norm = re.sub(r"[^a-z']", "", txt.lower())
        return bool(norm and norm != "he'll" and _EXISTING_PROFANITY_RE.match(norm))

    recovered = 0
    additions: list[WordDto] = []
    replaced: dict[int, WordDto] = {}

    for hit in sorted(ctc_hits, key=lambda w: w.start):
        mid = 0.5 * (hit.start + hit.end)
        # Skip if the same/nearby profanity word is already present within 0.25s
        if any(_is_prof(w.text) and abs(0.5 * (w.start + w.end) - mid) <= 0.25 for w in words):
            continue
        if any(abs(0.5 * (w.start + w.end) - mid) <= 0.25 for w in additions):
            continue

        overlapping = [
            i for i, w in enumerate(words)
            if not (hit.end <= w.start + 0.02 or hit.start >= w.end - 0.02)
        ]
        if not overlapping:
            additions.append(hit)
            recovered += 1
        elif len(overlapping) == 1:
            idx = overlapping[0]
            sc = word_scores[idx] if idx < len(word_scores) else -1.0
            norm_existing = re.sub(r"[^a-z']", "", words[idx].text.lower())
            thresh = confusable_score_threshold if norm_existing in _CTC_CONFUSABLE_WORDS else low_score_threshold
            if 0.0 <= sc < thresh and idx not in replaced:
                replaced[idx] = hit
                recovered += 1

    if not replaced and not additions:
        return 0

    # Pair words with their scores so sorting keeps word_scores aligned with words
    paired: list[tuple[WordDto, float]] = [
        (replaced.get(i, words[i]), 0.85 if i in replaced else (word_scores[i] if i < len(word_scores) else -1.0))
        for i in range(len(words))
    ]
    for add_w in additions:
        paired.append((add_w, 0.85))

    paired.sort(key=lambda item: (item[0].start, item[0].end))
    words[:] = [item[0] for item in paired]
    if len(word_scores) == len(paired) - len(additions):
        word_scores[:] = [item[1] for item in paired]
    for i in range(len(words) - 1):
        if words[i + 1].start > words[i].start and words[i].end > words[i + 1].start:
            words[i].end = words[i + 1].start

    # Keep segments (nWords, text, start, end) synchronized with updated words
    if segments:
        seg_buckets: list[list[WordDto]] = [[] for _ in segments]
        seg_idx = 0
        n_segs = len(segments)
        for w in words:
            w_mid = 0.5 * (w.start + w.end)
            while seg_idx + 1 < n_segs and w_mid >= 0.5 * (segments[seg_idx].end + segments[seg_idx + 1].start):
                seg_idx += 1
            seg_buckets[seg_idx].append(w)
        for seg, bucket in zip(segments, seg_buckets):
            seg.nWords = len(bucket)
            if bucket:
                seg.start = bucket[0].start
                seg.end = bucket[-1].end
                seg.text = " ".join(bw.text.strip() for bw in bucket if bw.text.strip())

    return recovered

