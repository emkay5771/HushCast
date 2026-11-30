from __future__ import annotations

import math
import re
from dataclasses import dataclass
from decimal import Decimal, ROUND_HALF_EVEN
from typing import Optional, Sequence

import numpy as np

from .models import AdSegmentDto, SegmentDto, WordDto

CLASSES = ("content", "sponsor_ad", "house_promo", "membership_pitch", "boilerplate")
MIN_SEGMENTS = 2
MAX_GAP = 2
CAND_MIN_P = 0.25
CAND_MIN_SEGMENTS = 2
HIGH_CONFIDENCE_THRESHOLD = 0.80

FEATURE_COUNT = 28
_WIN = 50
_VALID = -190.0
_BASS_BANDS = 4

# Exact constants from core/automute-engine/.../FrameExtractor.kt
SR = 24000
HOP = 2400
SUB = 240
NFFT = 2048
SHOP = 1200
PAD_LEFT = NFFT // 2
PAD_RIGHT = NFFT
DB_FLOOR = -200.0
BAND_EDGES = (
    0, 60, 120, 250, 400, 630, 800, 1000, 1250, 1600,
    2000, 2500, 3150, 4000, 5000, 6300, 8000, 10000, 12000,
)
_N_BANDS = len(BAND_EDGES) - 1  # 18
_N_BINS = NFFT // 2 + 1  # 1025
_Q_LO = max(1, int(SR / 400.0))  # 60
_Q_HI = min(NFFT // 2, int(SR / 60.0) + 1)  # 401

_ABBREVIATIONS = frozenset({
    "mr.", "mrs.", "ms.", "dr.", "st.", "jr.", "sr.", "vs.", "etc.", "inc.",
    "co.", "no.", "u.s.", "u.k.", "e.g.", "i.e.", "a.m.", "p.m.", "mt.", "ft.", "approx.",
})
_SENTENCE_END_RE = re.compile(r"[.?!][\"')\]]*$")
MAX_SENTENCE_SEGMENT_S = 15.0
# Fallback split (a stretch with no sentence end that runs past max_len); keep in parity
# with SentenceSplitter.kt: split at the largest gap if it is >= FALLBACK_MIN_GAP_S, else at
# the last word boundary at or before max_len. A fallback piece is never shorter than
# FALLBACK_MIN_PIECE_S or FALLBACK_MIN_PIECE_WORDS words.
FALLBACK_MIN_GAP_S = 0.15
FALLBACK_MIN_PIECE_S = 3.0
FALLBACK_MIN_PIECE_WORDS = 6
_SPLIT_EPS = 1e-6


def is_sentence_end(word: str) -> bool:
    w = word.strip().lower()
    return bool(_SENTENCE_END_RE.search(w)) and w not in _ABBREVIATIONS


def _fallback_split_count(cur: Sequence[WordDto], max_len: float) -> Optional[int]:
    """
    How many leading words of `cur` to flush when it runs past `max_len` without a sentence end,
    or None to keep waiting (no piece would meet the minimum size yet). At least one word is
    always kept back.
    """
    t0 = float(cur[0].start)
    valid = [
        n
        for n in range(FALLBACK_MIN_PIECE_WORDS, len(cur))
        if float(cur[n - 1].end) - t0 >= FALLBACK_MIN_PIECE_S - _SPLIT_EPS
    ]
    if not valid:
        return None
    best_n = valid[0]
    best_gap = float(cur[best_n].start) - float(cur[best_n - 1].end)
    for n in valid[1:]:
        gap = float(cur[n].start) - float(cur[n - 1].end)
        if gap > best_gap:
            best_n, best_gap = n, gap
    if best_gap >= FALLBACK_MIN_GAP_S - _SPLIT_EPS:
        return best_n
    within = [n for n in valid if float(cur[n - 1].end) - t0 <= max_len + _SPLIT_EPS]
    # No usable pause (e.g. faster-whisper's contiguous word times): cut at the last word that
    # keeps the piece within max_len, or as close above it as the minimums allow.
    return within[-1] if within else valid[0]


def split_sentences(words: Sequence[WordDto], max_len: float = MAX_SENTENCE_SEGMENT_S) -> list[SegmentDto]:
    """
    Port of `SentenceSplitter.split` in core/automute-engine.
    Splits at sentence-ending punctuation; a stretch longer than `max_len` without one is cut by
    `_fallback_split_count`. Word texts keep their leading space. Safe to run over a whole
    episode's word list so sentences can span recognizer windows.
    """
    out: list[SegmentDto] = []
    cur: list[WordDto] = []

    def _flush(upto: Optional[int] = None) -> None:
        nonlocal cur
        n = len(cur) if upto is None else upto
        take = cur[:n]
        cur = cur[n:]
        if take:
            text = "".join(w.text for w in take).strip()
            out.append(
                SegmentDto(
                    start=round(float(take[0].start), 3),
                    end=round(float(take[-1].end), 3),
                    text=text,
                    nWords=len(take),
                )
            )

    for w in words:
        cur.append(w)
        if is_sentence_end(w.text):
            _flush()
        elif (cur[-1].end - cur[0].start) > max_len and len(cur) > 2:
            n_take = _fallback_split_count(cur, max_len)
            if n_take is not None:
                _flush(n_take)
    _flush()
    return out


@dataclass
class AudioFrames:
    """100 ms acoustic frames matching Kotlin FrameExtractor output."""

    n: int
    stereo: bool
    lk: np.ndarray
    rms: np.ndarray
    rms10max: np.ndarray
    rms10min: np.ndarray
    flatness: np.ndarray
    side: np.ndarray
    zcr: np.ndarray
    cpp: np.ndarray
    f0: np.ndarray
    centroid: np.ndarray
    flux: np.ndarray
    bands: np.ndarray  # shape (n, 18)


def _k_weighting_sos(sr: float = float(SR)) -> list[list[float]]:
    """ITU-R BS.1770 K-weighting as two biquads [b0, b1, b2, a1, a2], rounded through float32."""
    f0 = 1681.974450955533
    gain_db = 3.999843853973347
    q = 0.7071752369554196
    k = math.tan(math.pi * f0 / sr)
    vh = math.pow(10.0, gain_db / 20.0)
    vb = math.pow(vh, 0.4996667741545416)
    a0 = 1.0 + k / q + k * k
    shelf = [
        (vh + vb * k / q + k * k) / a0,
        2.0 * (k * k - vh) / a0,
        (vh - vb * k / q + k * k) / a0,
        2.0 * (k * k - 1.0) / a0,
        (1.0 - k / q + k * k) / a0,
    ]
    f0b = 38.13547087602444
    qb = 0.5003270373238773
    kb = math.tan(math.pi * f0b / sr)
    a0b = 1.0 + kb / qb + kb * kb
    hpf = [
        1.0,
        -2.0,
        1.0,
        2.0 * (kb * kb - 1.0) / a0b,
        (1.0 - kb / qb + kb * kb) / a0b,
    ]
    return [[float(np.float32(v)) for v in c] for c in (shelf, hpf)]


def _k_weighting_impulse(length: int = 4096) -> np.ndarray:
    """Computes the exact impulse response of the cascaded K-weighting biquads."""
    sos = _k_weighting_sos(float(SR))
    z = [0.0, 0.0, 0.0, 0.0]
    h = np.empty(length, dtype=np.float64)
    for i in range(length):
        v = 1.0 if i == 0 else 0.0
        for s in range(2):
            c = sos[s]
            y = c[0] * v + z[2 * s]
            z[2 * s] = c[1] * v - c[3] * y + z[2 * s + 1]
            z[2 * s + 1] = c[2] * v - c[4] * y
            v = y
        h[i] = v
    return h


_K_WEIGHT_IR = _k_weighting_impulse(4096)
_WIN_HANN = np.array(
    [float(np.float32(0.5 - 0.5 * math.cos(2.0 * math.pi * i / (NFFT - 1)))) for i in range(NFFT)],
    dtype=np.float64,
)
_FREQS = np.array([float(np.float32(i * float(SR) / NFFT)) for i in range(_N_BINS)], dtype=np.float64)
_SCALE = 1.0 / (float(NFFT) * NFFT * float(np.sum(_WIN_HANN * _WIN_HANN)) / NFFT)
_BIN_NORM = np.full(_N_BINS, 2.0 * _SCALE, dtype=np.float64)
_BIN_NORM[0] = _SCALE
_BIN_NORM[-1] = _SCALE
_BAND_MASKS = [
    (_FREQS >= BAND_EDGES[b]) & (_FREQS < BAND_EDGES[b + 1])
    for b in range(_N_BANDS)
]


def _db10(p: np.ndarray | float) -> np.ndarray | float:
    if isinstance(p, np.ndarray):
        out = np.full(p.shape, DB_FLOOR, dtype=np.float64)
        pos = p > 0.0
        out[pos] = np.maximum(10.0 * np.log10(p[pos]), DB_FLOOR)
        return out
    return max(10.0 * math.log10(p), DB_FLOOR) if p > 0.0 else DB_FLOOR


_KW_BLOCK = 16384
_KW_H_SPEC = np.fft.rfft(_K_WEIGHT_IR, n=_KW_BLOCK)


class _KWeightStream:
    """
    Overlap-add FFT convolution with the 4096-tap K-weighting impulse response, produced in order
    and on demand (V18). `take(n)` returns the next n filtered samples as float64. The blocks are the
    same as `_apply_k_weight_fft` uses, so the output is bit-identical to it, but only one chunk is
    held at a time instead of a full-length float64 copy (2 GB for a 3-hour episode).
    """

    def __init__(self, signal: np.ndarray) -> None:
        self._signal = signal
        self._n = len(signal)
        self._ir_len = len(_K_WEIGHT_IR)
        self._step = _KW_BLOCK - self._ir_len + 1
        self._next_block = 0  # input position of the next block to convolve
        self._tail = np.zeros(self._ir_len - 1, dtype=np.float64)
        self._ready: list[np.ndarray] = []  # finished output not yet taken, in order
        self._ready_len = 0

    def _run_block(self) -> None:
        pos = self._next_block
        seg = self._signal[pos : pos + self._step].astype(np.float64)
        conv = np.fft.irfft(np.fft.rfft(seg, n=_KW_BLOCK) * _KW_H_SPEC, n=_KW_BLOCK)
        valid_len = len(seg)
        conv[: len(self._tail)] += self._tail
        self._ready.append(conv[:valid_len].copy())
        self._ready_len += valid_len
        if valid_len + self._ir_len - 1 <= _KW_BLOCK:
            self._tail = conv[valid_len : valid_len + self._ir_len - 1].copy()
        else:
            self._tail = np.zeros(self._ir_len - 1, dtype=np.float64)
        self._next_block = pos + self._step

    def take(self, n: int) -> np.ndarray:
        while self._ready_len < n and self._next_block < self._n:
            self._run_block()
        n = min(n, self._ready_len)
        joined = self._ready[0] if len(self._ready) == 1 else np.concatenate(self._ready)
        out = joined[:n]
        rest = joined[n:].copy()  # less than one block; lets `joined` be freed with `out`
        self._ready = [rest] if len(rest) else []
        self._ready_len = len(rest)
        return out


def _apply_k_weight_fft(signal: np.ndarray) -> np.ndarray:
    """Fast FFT convolution with the 4096-tap K-weighting impulse response (whole signal at once)."""
    n = len(signal)
    if n == 0:
        return np.zeros(0, dtype=np.float64)
    return _KWeightStream(signal).take(n)


def extract_audio_frames(
    pcm_mid: np.ndarray,
    sr: int = SR,
    side_pcm: Optional[np.ndarray] = None,
    *,
    chunk_minutes: float = 10.0,
) -> AudioFrames:
    """
    Extracts 100 ms acoustic frames in exact parity with `FrameExtractor.kt`.
    Accepts 24 kHz mid = (L+R)/2 and optional 24 kHz side = (L-R)/2.
    Processes in 10-minute chunks (V18) to bound peak memory on long episodes.
    """
    if len(pcm_mid) == 0:
        empty = np.zeros(0, dtype=np.float32)
        return AudioFrames(
            n=0,
            stereo=side_pcm is not None,
            lk=empty,
            rms=empty,
            rms10max=empty,
            rms10min=empty,
            flatness=empty,
            side=empty,
            zcr=empty,
            cpp=empty,
            f0=empty,
            centroid=empty,
            flux=empty,
            bands=np.zeros((0, _N_BANDS), dtype=np.float32),
        )

    mid = pcm_mid.astype(np.float32, copy=False)
    have_side = side_pcm is not None and len(side_pcm) == len(mid)
    side_arr = side_pcm.astype(np.float32, copy=False) if have_side else None

    if sr != SR:
        new_len = max(1, int(round(len(mid) * (float(SR) / float(sr)))))
        x_old = np.linspace(0.0, 1.0, len(mid), endpoint=False)
        x_new = np.linspace(0.0, 1.0, new_len, endpoint=False)
        mid = np.interp(x_new, x_old, mid).astype(np.float32)
        if side_arr is not None:
            side_arr = np.interp(x_new, x_old, side_arr).astype(np.float32)

    # Pad left by PAD_LEFT and right by PAD_RIGHT + HOP (matching FrameExtractor.kt)
    pad_r = PAD_RIGHT + HOP
    padded_mid = np.concatenate([
        np.zeros(PAD_LEFT, dtype=np.float32),
        mid,
        np.zeros(pad_r, dtype=np.float32),
    ])
    padded_side = (
        np.concatenate([
            np.zeros(PAD_LEFT, dtype=np.float32),
            side_arr,
            np.zeros(pad_r, dtype=np.float32),
        ])
        if side_arr is not None
        else None
    )

    # K-weight the padded mid signal chunk by chunk, in step with the frame loop below (V18).
    kw_stream = _KWeightStream(padded_mid)
    kw_stream.take(PAD_LEFT)  # the frame loop starts at PAD_LEFT

    total_frames = (len(padded_mid) - PAD_LEFT - PAD_RIGHT) // HOP
    if total_frames <= 0:
        empty = np.zeros(0, dtype=np.float32)
        return AudioFrames(
            n=0,
            stereo=have_side,
            lk=empty,
            rms=empty,
            rms10max=empty,
            rms10min=empty,
            flatness=empty,
            side=empty,
            zcr=empty,
            cpp=empty,
            f0=empty,
            centroid=empty,
            flux=empty,
            bands=np.zeros((0, _N_BANDS), dtype=np.float32),
        )

    lk_out = np.empty(total_frames, dtype=np.float32)
    rms_out = np.empty(total_frames, dtype=np.float32)
    rms10max_out = np.empty(total_frames, dtype=np.float32)
    rms10min_out = np.empty(total_frames, dtype=np.float32)
    zcr_out = np.empty(total_frames, dtype=np.float32)
    centroid_out = np.empty(total_frames, dtype=np.float32)
    flatness_out = np.empty(total_frames, dtype=np.float32)
    flux_out = np.empty(total_frames, dtype=np.float32)
    f0_out = np.empty(total_frames, dtype=np.float32)
    cpp_out = np.empty(total_frames, dtype=np.float32)
    side_out = np.full(total_frames, DB_FLOOR, dtype=np.float32)
    bands_out = np.empty((total_frames, _N_BANDS), dtype=np.float32)

    # Process frames in 10-minute chunks (6000 frames) to bound peak FFT matrix memory (V18)
    chunk_frames = max(1, int(chunk_minutes * 600))
    n_sub = HOP // SUB  # 10
    sub_per_frame = HOP // SHOP  # 2
    prev_mag: Optional[np.ndarray] = None

    for f0_idx in range(0, total_frames, chunk_frames):
        f1_idx = min(total_frames, f0_idx + chunk_frames)
        nf = f1_idx - f0_idx

        s_start = PAD_LEFT + f0_idx * HOP
        s_end = PAD_LEFT + f1_idx * HOP
        mid_2d = padded_mid[s_start:s_end].astype(np.float64).reshape(nf, HOP)
        kw_2d = kw_stream.take(s_end - s_start).reshape(nf, HOP)

        # Loudness & RMS
        lk_ms = np.sum(kw_2d * kw_2d, axis=1) / float(HOP)
        lk_out[f0_idx:f1_idx] = _db10(lk_ms).astype(np.float32)

        sub_2d = mid_2d.reshape(nf, n_sub, SUB)
        sub_ms = np.mean(sub_2d * sub_2d, axis=2)
        rms_ms = np.mean(sub_ms, axis=1)
        rms_out[f0_idx:f1_idx] = _db10(rms_ms).astype(np.float32)
        rms10max_out[f0_idx:f1_idx] = _db10(np.max(sub_ms, axis=1)).astype(np.float32)
        rms10min_out[f0_idx:f1_idx] = _db10(np.min(sub_ms, axis=1)).astype(np.float32)

        # ZCR (matching Kotlin FrameExtractor: sign-bit comparison across t=1..HOP-1)
        neg = mid_2d < 0.0
        crossings = np.sum(neg[:, 1:] != neg[:, :-1], axis=1)
        zcr_out[f0_idx:f1_idx] = (crossings / float(HOP - 1)).astype(np.float32)

        # Side channel energy
        if padded_side is not None:
            side_2d = padded_side[s_start:s_end].astype(np.float64).reshape(nf, HOP)
            side_ms = np.mean(side_2d * side_2d, axis=1)
            side_out[f0_idx:f1_idx] = _db10(side_ms).astype(np.float32)

        # Spectral features: 2 sub-windows per 100ms frame
        # Window k starts at (f * 2 + k) * SHOP + SHOP // 2
        n_win = nf * sub_per_frame
        w_starts = (np.arange(f0_idx * sub_per_frame, f1_idx * sub_per_frame) * SHOP) + (SHOP // 2)
        idx_mat = w_starts[:, None] + np.arange(NFFT)[None, :]
        win_frames = padded_mid[idx_mat].astype(np.float64) * _WIN_HANN[None, :]

        spec = np.fft.rfft(win_frames, n=NFFT, axis=1)
        power = (spec.real * spec.real + spec.imag * spec.imag) * _BIN_NORM[None, :] + 1e-20
        total_p = np.sum(power, axis=1)
        weighted_p = np.sum(power * _FREQS[None, :], axis=1)
        log_p = np.log(power)
        log_sum = np.sum(log_p, axis=1)

        win_centroid = weighted_p / total_p
        win_flatness = np.exp(log_sum / float(_N_BINS)) / (total_p / float(_N_BINS))

        mag = np.sqrt(power)
        win_flux = np.zeros(n_win, dtype=np.float64)
        if prev_mag is not None:
            win_flux[0] = float(np.sum(np.maximum(mag[0] - prev_mag, 0.0)))
        if n_win > 1:
            win_flux[1:] = np.sum(np.maximum(mag[1:] - mag[:-1], 0.0), axis=1)
        prev_mag = mag[-1].copy()

        # Real cepstrum: irfft of real symmetric log_p
        ceps = np.fft.irfft(log_p, n=NFFT, axis=1)
        cep_win = ceps[:, _Q_LO:_Q_HI]
        peak_rel = np.argmax(cep_win, axis=1)
        peak_val = cep_win[np.arange(n_win), peak_rel]
        med_val = np.median(cep_win, axis=1)
        win_cpp = (peak_val - med_val) * (10.0 / math.log(10.0))
        win_f0 = float(SR) / (peak_rel + _Q_LO).astype(np.float64)

        # Average over the 2 sub-windows per frame
        centroid_out[f0_idx:f1_idx] = np.mean(win_centroid.reshape(nf, sub_per_frame), axis=1).astype(np.float32)
        flatness_out[f0_idx:f1_idx] = _db10(np.mean(win_flatness.reshape(nf, sub_per_frame), axis=1)).astype(np.float32)
        flux_mean = np.mean(win_flux.reshape(nf, sub_per_frame), axis=1)
        flux_out[f0_idx:f1_idx] = _db10(flux_mean * flux_mean).astype(np.float32)

        cpp_2 = win_cpp.reshape(nf, sub_per_frame)
        f0_2 = win_f0.reshape(nf, sub_per_frame)
        best_k = np.argmax(cpp_2, axis=1)
        cpp_out[f0_idx:f1_idx] = cpp_2[np.arange(nf), best_k].astype(np.float32)
        f0_out[f0_idx:f1_idx] = f0_2[np.arange(nf), best_k].astype(np.float32)

        # 18 fixed frequency bands
        for b, mask in enumerate(_BAND_MASKS):
            if np.any(mask):
                b_sum = np.sum(power[:, mask], axis=1)
                b_mean = np.mean(b_sum.reshape(nf, sub_per_frame), axis=1)
                bands_out[f0_idx:f1_idx, b] = _db10(b_mean).astype(np.float32)
            else:
                bands_out[f0_idx:f1_idx, b] = DB_FLOOR

    return AudioFrames(
        n=total_frames,
        stereo=have_side,
        lk=lk_out,
        rms=rms_out,
        rms10max=rms10max_out,
        rms10min=rms10min_out,
        flatness=flatness_out,
        side=side_out,
        zcr=zcr_out,
        cpp=cpp_out,
        f0=f0_out,
        centroid=centroid_out,
        flux=flux_out,
        bands=bands_out,
    )


def _round_half_even(x: float, digits: int) -> float:
    """
    Exact port of `Decoder.round` (E/engine/Decoder.kt):
    `BigDecimal(x).setScale(digits, RoundingMode.HALF_EVEN).toDouble()`.
    `Decimal(x)` is the exact binary value of the double, like `BigDecimal(double)`, so only true
    binary ties round to even. (`Decimal(str(x))` treated the shortest repr as exact, which made
    e.g. 0.015 a tie and rounded it to 0.02 where Kotlin gives 0.01: a 10 ms span-edge difference.)
    """
    return float(Decimal(float(x)).quantize(Decimal(10) ** -digits, rounding=ROUND_HALF_EVEN))


def _kotlin_mean(values: np.ndarray) -> float:
    """Mean as `Decoder.findSpans` computes it: float probabilities summed in order into a double."""
    s = 0.0
    for v in values:
        s += float(v)
    return s / len(values)


def _valid(arr: np.ndarray, start: int, stop: int) -> np.ndarray:
    sub = arr[start:stop].astype(np.float64)
    return sub[sub > _VALID]


def _edge(lk: np.ndarray, idx: int) -> float:
    n = len(lk)
    pre = _valid(lk, min(max(0, idx - 10), n), min(idx, n))
    post = _valid(lk, min(idx, n), min(idx + 10, n))
    if len(pre) >= 3 and len(post) >= 3:
        return abs(float(np.mean(post)) - float(np.mean(pre)))
    return 0.0


def compute_segment_features(
    frames: Optional[AudioFrames],
    segments: Sequence[SegmentDto],
    duration_sec: float = 0.0,
) -> np.ndarray:
    """
    Computes the 28 per-segment features in exact parity with
    `SegmentFeatures.compute` in core/automute-engine.
    Returns float32 array of shape (len(segments), 28).
    """
    n = len(segments)
    out = np.zeros((n, FEATURE_COUNT), dtype=np.float32)
    if n == 0:
        return out

    have = frames is not None and frames.n > 0
    nfr = frames.n if frames is not None else 0
    dur = segments[-1].end if segments[-1].end > 0 else max(duration_sec, 1.0)

    if have:
        assert frames is not None
        bands_2d = frames.bands.reshape(nfr, _N_BANDS).astype(np.float64)
        lk_valid = _valid(frames.lk, 0, nfr)
        lk_med = float(np.median(lk_valid)) if len(lk_valid) > 0 else -70.0
        if len(lk_valid) > 10:
            lra = float(np.percentile(lk_valid, 95.0) - np.percentile(lk_valid, 10.0))
        else:
            lra = 0.0
        act = frames.rms[:nfr] > -80.0
        n_act = int(np.count_nonzero(act))
        side_c = np.maximum(frames.side[:nfr].astype(np.float64), -120.0)
        side_med = float(np.median(side_c[act])) if (frames.stereo and n_act > 10) else None

        clamped_bands = np.maximum(bands_2d, -120.0)
        band_means = np.mean(clamped_bands, axis=1, keepdims=True)
        prof = clamped_bands - band_means
        lin_bands = np.power(10.0, np.minimum(clamped_bands, 0.0) / 10.0)
        bass = np.sum(lin_bands[:, :_BASS_BANDS], axis=1) / (np.sum(lin_bands, axis=1) + 1e-12)

        if n_act > 10:
            prof_med = np.median(prof[act], axis=0)
            bass_med = float(np.median(bass[act]))
        else:
            prof_med = np.zeros(_N_BANDS, dtype=np.float64)
            bass_med = 0.0
    else:
        lk_med = -70.0
        lra = 0.0
        act = None
        side_c = None
        side_med = None
        prof = None
        prof_med = None
        bass = None
        bass_med = 0.0

    prev_lk: Optional[float] = None
    for i, s in enumerate(segments):
        row = np.zeros(FEATURE_COUNT, dtype=np.float64)
        a = float(s.start)
        e = float(s.end)

        if have:
            assert frames is not None
            f0i = max(0, int(a * 10.0))
            f1i = max(int(a * 10.0) + 1, int(e * 10.0))
            stop = min(f1i, nfr)
            has_range = stop > f0i

            lk = _valid(frames.lk, f0i, stop) if has_range else np.empty(0, dtype=np.float64)
            lk_mean = float(np.mean(lk)) if len(lk) > 0 else -100.0
            row[0] = lk_mean
            row[1] = float(np.std(lk)) if len(lk) > 0 else 0.0
            row[2] = float(np.max(frames.rms10max[f0i:stop])) if has_range else -100.0
            row[3] = float(np.min(frames.rms10min[f0i:stop])) if has_range else -100.0

            for col_idx, arr in (
                (4, frames.flatness),
                (5, frames.side),
                (6, frames.zcr),
                (7, frames.cpp),
                (9, frames.centroid),
            ):
                vals = _valid(arr, f0i, stop) if has_range else np.empty(0, dtype=np.float64)
                row[col_idx] = float(np.mean(vals)) if len(vals) > 0 else 0.0

            if has_range:
                f0_mask = frames.cpp[f0i:stop] > 1.0
                f0v = frames.f0[f0i:stop][f0_mask].astype(np.float64)
                row[8] = float(np.std(f0v)) if len(f0v) > 3 else 0.0

            gb_start = min(max(0, f0i - 30), nfr)
            gb_end = min(f0i, nfr)
            row[10] = float(np.count_nonzero(frames.rms[gb_start:gb_end] < -60.0)) / 10.0

            ga_end = min(stop + 30, nfr)
            row[11] = float(np.count_nonzero(frames.rms[stop:ga_end] < -60.0)) / 10.0

            row[12] = (lk_mean - prev_lk) if prev_lk is not None else 0.0
            prev_lk = lk_mean

            if len(lk) > 0:
                row[18] = lk_mean - lk_med

            c0 = (f0i + min(f1i, nfr)) // 2
            w0 = max(0, c0 - _WIN)
            w1 = min(nfr, c0 + _WIN)
            wlk = _valid(frames.lk, w0, w1) if w1 > w0 else np.empty(0, dtype=np.float64)
            if len(wlk) > 10:
                row[19] = float(np.median(wlk)) - lk_med
                row[20] = float(np.percentile(wlk, 95.0) - np.percentile(wlk, 10.0)) - lra

            if side_med is not None and side_c is not None and w1 > w0:
                row[21] = float(np.median(side_c[w0:w1])) - side_med

            fx = _valid(frames.flux, f0i, stop) if has_range else np.empty(0, dtype=np.float64)
            row[22] = float(np.mean(fx)) if len(fx) > 0 else -90.0

            if has_range:
                row[23] = float(np.count_nonzero(frames.cpp[f0i:stop] > 1.0)) / float(stop - f0i)
                assert act is not None and prof is not None and prof_med is not None and bass is not None
                active_slice = act[f0i:stop]
                if int(np.count_nonzero(active_slice)) >= 3:
                    band_meds = np.median(prof[f0i:stop][active_slice], axis=0)
                    row[24] = float(np.mean(np.abs(band_meds - prof_med)))
                    row[25] = float(np.median(bass[f0i:stop][active_slice])) - bass_med

            row[26] = _edge(frames.lk, f0i)
            row[27] = _edge(frames.lk, min(stop, nfr))

        row[14] = a / max(dur, 1.0)
        row[15] = e - a
        row[16] = float(s.nWords)
        # A3: spk_change is filled from the worker's k-means speakers (`audio.assign_speakers`); the
        # phone has no diarization and always leaves it 0. Kept on purpose: ad_tagger.onnx (v1.1)
        # normalizes this input with mu=0.189, sd=0.392, i.e. a 0/1 flag that was 1 on ~19% of the
        # training segments, so the training data had real speaker changes. The phone's constant 0
        # says "no change" for every segment, a pattern unlike the training data.
        prev_spk = segments[i - 1].speaker if i > 0 else s.speaker
        row[17] = 1.0 if (s.speaker is not None and prev_spk is not None and s.speaker != prev_spk) else 0.0

        out[i] = row.astype(np.float32)

    return out


def decoder_labels(probs: np.ndarray) -> list[int]:
    return [int(np.argmax(probs[i])) for i in range(len(probs))]


def decoder_runs(labels: Sequence[int]) -> list[tuple[int, int, int]]:
    out: list[tuple[int, int, int]] = []
    n = len(labels)
    i = 0
    while i < n:
        c = labels[i]
        if c == 0:
            i += 1
            continue
        j = i
        while j + 1 < n and (
            labels[j + 1] == c
            or (
                j + 1 + MAX_GAP < n
                and labels[j + 1] == 0
                and any(labels[j + 1 + step] == c for step in range(1, MAX_GAP + 1))
            )
        ):
            j += 1
        if j - i + 1 >= MIN_SEGMENTS:
            out.append((i, j, c))
        i = j + 1
    return out


def find_ad_candidates(
    probs: np.ndarray,
    segments: Sequence[SegmentDto],
) -> list[AdSegmentDto]:
    """
    Exact port of `Decoder.findCandidates` (A3):
    finds suggested sponsor-ad candidates outside confirmed spans where
    sponsor_ad probability >= CAND_MIN_P for >= CAND_MIN_SEGMENTS.
    """
    n = len(probs)
    if n == 0 or len(segments) == 0:
        return []
    runs = decoder_runs(decoder_labels(probs))
    inside = [False] * n
    for i, j, _ in runs:
        for r in range(i, j + 1):
            inside[r] = True

    hot = [not inside[i] and float(probs[i, 1]) >= CAND_MIN_P for i in range(n)]
    out: list[AdSegmentDto] = []
    i = 0
    while i < n:
        if not hot[i]:
            i += 1
            continue
        j = i
        while j + 1 < n and (hot[j + 1] or (j + 2 < n and hot[j + 2] and not inside[j + 1])):
            j += 1
        if j - i + 1 >= CAND_MIN_SEGMENTS:
            avg_p = _round_half_even(_kotlin_mean(probs[i : j + 1, 1]), 3)
            start_s = _round_half_even(float(segments[i].start), 2)
            end_s = _round_half_even(float(segments[j].end), 2)
            out.append(
                AdSegmentDto(
                    startMs=int(round(start_s * 1000)),
                    endMs=int(round(end_s * 1000)),
                    confidence=avg_p,
                    isHighConfidence=False,
                    label="Suggested Ad",
                    adClass="sponsor_ad",
                )
            )
        i = j + 1
    return out


def extract_sponsor_name(text: str) -> Optional[str]:
    patterns = [
        r"(?:support for (?:the|this) show comes from|sponsored by|brought to you by|thanks to|this episode is brought to you by)\s+([A-Z][A-Za-z0-9&'-]+(?:\s+[A-Z][A-Za-z0-9&'-]+){0,2})",
        r"(?:learn more at|visit|head to|go to|check out)\s+([A-Za-z0-9-]+)\.(?:com|io|co|org|net|ai)\b",
    ]
    for pat in patterns:
        m = re.search(pat, text, flags=re.IGNORECASE)
        if m:
            candidate = m.group(1).strip(" .,:;!?\"'")
            if 2 <= len(candidate) <= 28:
                if candidate.islower():
                    candidate = candidate.capitalize()
                return candidate
    return None


_CLASS_LABELS = {
    "sponsor_ad": "Sponsor / Ad",
    "house_promo": "House Promo",
    "membership_pitch": "Membership Pitch",
    "boilerplate": "Intro / Outro",
}


def decode_ad_segments(probs: np.ndarray, segments: Sequence[SegmentDto]) -> list[AdSegmentDto]:
    """
    Exact port of `Decoder.findSpans` + F6 filtering (only `sponsor_ad` can be
    high-confidence / auto-skipped; other non-content classes are marked only).
    """
    if len(segments) == 0 or len(probs) == 0:
        return []

    labels = decoder_labels(probs)
    runs = decoder_runs(labels)

    out: list[AdSegmentDto] = []
    for i, j, cls_idx in runs:
        cls_name = CLASSES[cls_idx]
        avg_p = _round_half_even(_kotlin_mean(probs[i : j + 1, cls_idx]), 3)
        start_s = _round_half_even(float(segments[i].start), 2)
        end_s = _round_half_even(float(segments[j].end), 2)

        is_sponsor = cls_name == "sponsor_ad"
        is_high = bool(is_sponsor and avg_p >= HIGH_CONFIDENCE_THRESHOLD)

        combined_text = " ".join(s.text for s in segments[i : j + 1])
        sponsor = extract_sponsor_name(combined_text) if is_sponsor else None
        base_label = _CLASS_LABELS.get(cls_name, "Sponsor / Ad")
        label = f"Sponsor: {sponsor}" if sponsor else base_label

        out.append(
            AdSegmentDto(
                startMs=int(round(start_s * 1000)),
                endMs=int(round(end_s * 1000)),
                confidence=avg_p,
                isHighConfidence=is_high,
                label=label,
                adClass=cls_name,
            )
        )
    out.extend(find_ad_candidates(probs, segments))
    out.sort(key=lambda a: a.startMs)
    return out


# ---------------------------------------------------------------------------------------------
# Post-processing refinements (adapted from msitt/hushcast):
# 1. Asymmetric word-gap boundary refinement (snaps ad edges to natural pauses, penalizing
#    outward expansion 2x steeper than inward trimming so editorial speech is never clipped).
# 2. Silence/bumper bridging between consecutive high-confidence sponsor ads.
# 3. Safety circuit breakers that demote runaway auto-skips to mark-only rather than
#    silently skipping a huge chunk of an episode.
# ---------------------------------------------------------------------------------------------


def _word_gaps(words: Sequence[WordDto], duration_s: Optional[float] = None) -> list[tuple[float, float]]:
    if not words:
        return []
    gaps: list[tuple[float, float]] = []
    if words[0].start > 0.0:
        gaps.append((0.0, float(words[0].start)))
    for prev, nxt in zip(words, words[1:]):
        if nxt.start > prev.end:
            gaps.append((float(prev.end), float(nxt.start)))
    if duration_s is not None and duration_s > words[-1].end:
        gaps.append((float(words[-1].end), float(duration_s)))
    return gaps


def _best_gap(
    gaps: Sequence[tuple[float, float]],
    boundary: float,
    window_s: float,
    min_gap_s: float,
    *,
    outward: float,
) -> Optional[float]:
    if window_s <= 0.0:
        return None
    tau = window_s / 2.0
    best: Optional[float] = None
    best_score = 0.0
    best_dist = 0.0
    for g_start, g_end in gaps:
        width = g_end - g_start
        if width < min_gap_s:
            continue
        if boundary < g_start:
            d = g_start - boundary
        elif boundary > g_end:
            d = boundary - g_end
        else:
            d = 0.0
        if d > window_s:
            continue
        mid = 0.5 * (g_start + g_end)
        target = min(max(mid, boundary - window_s), boundary + window_s)
        t = (tau / 2.0) if (target - boundary) * outward > 0.0 else tau
        eff_width = min(width, 2.0)
        score = eff_width * math.exp(-d / t)
        if best is None or score > best_score or (score == best_score and d < best_dist):
            best, best_score, best_dist = target, score, d
    return best


def refine_ad_boundaries(
    ads: Sequence[AdSegmentDto],
    words: Sequence[WordDto],
    *,
    duration_s: Optional[float] = None,
    window_s: float = 1.5,
    min_gap_s: float = 0.12,
) -> list[AdSegmentDto]:
    """Snaps ad start/end boundaries to nearby inter-word silence pauses without clipping editorial words or overlapping neighbors."""
    if not ads or not words:
        return list(ads)
    gaps = _word_gaps(words, duration_s=duration_s)
    if not gaps:
        return list(ads)

    ordered = sorted(ads, key=lambda a: (a.startMs, a.endMs))
    out: list[AdSegmentDto] = []
    for ad in ordered:
        start_s = ad.startMs / 1000.0
        end_s = ad.endMs / 1000.0
        # Never expand outward across an editorial word: cap outward search to the nearest editorial word edge
        prev_word_end = max((float(w.end) for w in words if float(w.end) <= start_s + 0.02), default=0.0)
        next_word_start = min((float(w.start) for w in words if float(w.start) >= end_s - 0.02), default=duration_s or (end_s + window_s))

        new_start = _best_gap(gaps, start_s, window_s, min_gap_s, outward=-1.0)
        new_end = _best_gap(gaps, end_s, window_s, min_gap_s, outward=+1.0)
        s_final = max(prev_word_end, new_start) if new_start is not None else start_s
        e_final = min(next_word_start, new_end) if new_end is not None else end_s

        # Prevent overlapping with the previous refined ad
        if out and s_final < out[-1].endMs / 1000.0:
            mid_s = 0.5 * (out[-1].endMs / 1000.0 + s_final)
            if mid_s > out[-1].startMs / 1000.0 + 0.25 and e_final > mid_s + 0.25:
                out[-1] = out[-1].model_copy(update={"endMs": int(round(mid_s * 1000.0))})
                s_final = mid_s
            else:
                s_final = out[-1].endMs / 1000.0

        if e_final > s_final + 0.25:
            out.append(
                ad.model_copy(
                    update={
                        "startMs": int(round(s_final * 1000.0)),
                        "endMs": int(round(e_final * 1000.0)),
                    }
                )
            )
        else:
            out.append(ad)
    return out


def bridge_adjacent_ads(
    ads: Sequence[AdSegmentDto],
    *,
    frames: Optional[AudioFrames] = None,
    max_gap_s: float = 2.0,
    max_silence_gap_s: float = 4.5,
) -> list[AdSegmentDto]:
    """Merges back-to-back (or overlapping) high-confidence sponsor ads separated by a tiny pause or silent bumper."""
    if len(ads) < 2:
        return list(ads)

    ordered = sorted(ads, key=lambda a: (a.startMs, a.endMs))
    merged: list[AdSegmentDto] = [ordered[0]]

    for nxt in ordered[1:]:
        prev = merged[-1]
        gap_s = (nxt.startMs - prev.endMs) / 1000.0
        same_high_sponsor = (
            prev.adClass == "sponsor_ad"
            and nxt.adClass == "sponsor_ad"
            and prev.isHighConfidence
            and nxt.isHighConfidence
        )
        should_bridge = False
        if same_high_sponsor and gap_s <= max_gap_s:
            should_bridge = True
        elif same_high_sponsor and max_gap_s < gap_s <= max_silence_gap_s and frames is not None and frames.n > 0:
            f0 = max(0, int((prev.endMs / 1000.0) * 10.0))
            f1 = min(frames.n, int((nxt.startMs / 1000.0) * 10.0))
            if f1 > f0:
                quiet_ratio = float(np.mean(frames.rms[f0:f1] < -42.0))
                if quiet_ratio >= 0.65:
                    should_bridge = True

        if should_bridge:
            dur_prev = max(1, prev.endMs - prev.startMs)
            dur_nxt = max(1, nxt.endMs - nxt.startMs)
            avg_conf = round((prev.confidence * dur_prev + nxt.confidence * dur_nxt) / (dur_prev + dur_nxt), 3)
            label = prev.label if prev.label != "Sponsor / Ad" else nxt.label
            merged[-1] = prev.model_copy(
                update={
                    "endMs": max(prev.endMs, nxt.endMs),
                    "confidence": avg_conf,
                    "label": label,
                }
            )
        else:
            merged.append(nxt)

    return merged


def apply_ad_circuit_breakers(
    ads: Sequence[AdSegmentDto],
    *,
    duration_s: float,
    max_auto_skip_frac: float = 0.35,
    min_episode_s: float = 180.0,
) -> list[AdSegmentDto]:
    """Demotes anomalous auto-skip spans to mark-only (`isHighConfidence=False`) so a misfire never skips half an episode."""
    if not ads or duration_s < min_episode_s:
        return list(ads)

    # Scale single-ad cap proportionally on shorter shows (2 min floor, 20% of show, 12 min max for 3h+ shows like WAN Show).
    max_single_ad_s = min(720.0, max(120.0, duration_s * 0.20))

    out: list[AdSegmentDto] = []
    for ad in ads:
        span_s = (ad.endMs - ad.startMs) / 1000.0
        if ad.isHighConfidence and span_s > max_single_ad_s:
            out.append(ad.model_copy(update={"isHighConfidence": False}))
        else:
            out.append(ad)

    # Compute unioned auto-skip seconds (avoids double-counting any overlapping spans)
    def _auto_skip_s(items: Sequence[AdSegmentDto]) -> float:
        spans = sorted((a.startMs, a.endMs) for a in items if a.isHighConfidence and a.endMs > a.startMs)
        if not spans:
            return 0.0
        total_ms = 0
        cur_s, cur_e = spans[0]
        for s, e in spans[1:]:
            if s <= cur_e:
                cur_e = max(cur_e, e)
            else:
                total_ms += cur_e - cur_s
                cur_s, cur_e = s, e
        total_ms += cur_e - cur_s
        return total_ms / 1000.0

    if _auto_skip_s(out) > duration_s * max_auto_skip_frac:
        high_indices = sorted(
            (i for i, a in enumerate(out) if a.isHighConfidence),
            key=lambda i: (out[i].confidence, -(out[i].endMs - out[i].startMs)),
        )
        for idx in high_indices:
            if _auto_skip_s(out) <= duration_s * max_auto_skip_frac:
                break
            out[idx] = out[idx].model_copy(update={"isHighConfidence": False})

    return out


def postprocess_ad_segments(
    ads: Sequence[AdSegmentDto],
    *,
    words: Sequence[WordDto],
    duration_s: float,
    frames: Optional[AudioFrames] = None,
) -> list[AdSegmentDto]:
    """Applies boundary refinement, back-to-back sponsor bridging, and safety circuit breakers."""
    if not ads:
        return []
    eff_dur = duration_s if duration_s > 0 else (float(words[-1].end) if words else 0.0)
    refined = refine_ad_boundaries(ads, words, duration_s=eff_dur)
    bridged = bridge_adjacent_ads(refined, frames=frames)
    return apply_ad_circuit_breakers(bridged, duration_s=eff_dur)

