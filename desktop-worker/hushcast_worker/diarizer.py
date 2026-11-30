"""Neural speaker diarization using WeSpeaker ResNet34-LM ONNX + UPGMA clustering.

Extracts 80-bin Kaldi-compatible log-mel filterbanks in pure NumPy, runs batched
WeSpeaker ResNet34-LM inference via ONNX Runtime (CUDA on Modal GPU, CPU on desktop),
and clusters 256-dim L2-normalized speaker embeddings with average-linkage
agglomerative clustering (UPGMA) on cosine distance.

Unlike the legacy MFCC+F0 K-means fallback (capped at 4 speakers with a 6% minimum
cluster size that collapses most podcasts to 2 speakers), this discovers up to 10
distinct speakers including brief guests and ad voiceovers.
"""

from __future__ import annotations

import logging
import os
from pathlib import Path
from typing import Optional, Sequence

import numpy as np

from .models import SegmentDto

logger = logging.getLogger("hushcast_worker.diarizer")

SPEAKER_MODEL_FILENAME = "wespeaker_en_voxceleb_resnet34_LM.onnx"
SPEAKER_MODEL_URL = (
    "https://github.com/k2-fsa/sherpa-onnx/releases/download/"
    "speaker-recongition-models/wespeaker_en_voxceleb_resnet34_LM.onnx"
)
SPEAKER_MODEL_SHA256 = "e9848563da86f263117134dfd7ad63c92355b37de492b55e325400c9d9c39012"
SPEAKER_MODEL_SIZE = 26530550

# Kaldi 80-bin fbank parameters matching WeSpeaker VoxCeleb ResNet34-LM
_SR = 16000
_FRAME_LEN = 400   # 25 ms
_FRAME_SHIFT = 160  # 10 ms
_N_FFT = 512
_N_MELS = 80
_LOW_FREQ = 20.0
_HIGH_FREQ = 7600.0
_PREEMPH = 0.97

# Clustering defaults tuned for WeSpeaker ResNet34-LM AAM-Softmax cosine geometry:
# same-speaker pairs typically have cosine sim 0.55-0.85 (dist 0.15-0.45),
# different-speaker pairs typically have cosine sim -0.10-0.35 (dist 0.65-1.10).
DEFAULT_DIST_THRESHOLD = 0.55
DEFAULT_MAX_SPEAKERS = 10


def _hz_to_mel(hz: np.ndarray | float) -> np.ndarray | float:
    return 1127.0 * np.log(1.0 + np.asarray(hz, dtype=np.float64) / 700.0)


def _mel_to_hz(mel: np.ndarray | float) -> np.ndarray | float:
    return 700.0 * (np.exp(np.asarray(mel, dtype=np.float64) / 1127.0) - 1.0)


def _build_mel_filterbank() -> np.ndarray:
    """Kaldi-style triangular mel filterbank, shape (80, 257), float32."""
    n_bins = _N_FFT // 2 + 1
    fft_freqs = np.linspace(0.0, _SR / 2.0, n_bins, dtype=np.float64)
    mel_low = float(_hz_to_mel(_LOW_FREQ))
    mel_high = float(_hz_to_mel(_HIGH_FREQ))
    mel_pts = np.linspace(mel_low, mel_high, _N_MELS + 2, dtype=np.float64)
    hz_pts = _mel_to_hz(mel_pts)

    fb = np.zeros((_N_MELS, n_bins), dtype=np.float32)
    for m in range(_N_MELS):
        f_left, f_center, f_right = hz_pts[m], hz_pts[m + 1], hz_pts[m + 2]
        up = (fft_freqs - f_left) / max(f_center - f_left, 1e-12)
        down = (f_right - fft_freqs) / max(f_right - f_center, 1e-12)
        fb[m] = np.maximum(0.0, np.minimum(up, down)).astype(np.float32)
    return fb


_MEL_FB = _build_mel_filterbank()
_POVEY_WIN = np.power(np.hanning(_FRAME_LEN), 0.85).astype(np.float32)


def extract_kaldi_fbank(pcm_16k: np.ndarray) -> Optional[np.ndarray]:
    """Extract 80-dim Kaldi-compatible log-mel filterbank with per-utterance CMN.

    Args:
        pcm_16k: 1D float32 mono audio at 16 kHz in [-1.0, 1.0].

    Returns:
        Array of shape (T, 80) float32, or None if audio is shorter than 1 frame.
    """
    n = len(pcm_16k)
    if n < _FRAME_LEN:
        return None
    # Scale to int16 range (matches WeSpeaker `normalize_samples: 0`)
    sig = np.asarray(pcm_16k, dtype=np.float32) * 32768.0
    frames = np.lib.stride_tricks.sliding_window_view(sig, _FRAME_LEN)[::_FRAME_SHIFT].copy()
    if frames.shape[0] == 0:
        return None
    # Remove DC offset per frame and apply pre-emphasis
    frames -= frames.mean(axis=1, keepdims=True)
    frames[:, 1:] -= _PREEMPH * frames[:, :-1]
    frames[:, 0] *= 1.0 - _PREEMPH
    frames *= _POVEY_WIN

    spec = np.fft.rfft(frames, n=_N_FFT, axis=1)
    power = (spec.real * spec.real + spec.imag * spec.imag).astype(np.float32)
    mel_e = power @ _MEL_FB.T
    log_mel = np.log(np.maximum(mel_e, 1e-6)).astype(np.float32)
    # Per-utterance cepstral mean normalization (CMN)
    log_mel -= log_mel.mean(axis=0, keepdims=True)
    return log_mel


def _upgma_cluster(
    embeddings: np.ndarray,
    *,
    dist_threshold: float = DEFAULT_DIST_THRESHOLD,
    max_speakers: int = DEFAULT_MAX_SPEAKERS,
) -> np.ndarray:
    """Average-linkage agglomerative clustering (UPGMA) on cosine distance.

    Uses SciPy's C NN-chain implementation (O(N^2), <50 ms for 4,000 segments)
    when available, with an O(N^2) row-min-cached NumPy fallback.
    """
    n = len(embeddings)
    if n == 0:
        return np.empty(0, dtype=np.int32)
    if n == 1:
        return np.zeros(1, dtype=np.int32)

    # Guard against any NaN/Inf embeddings before computing distances
    emb_clean = np.nan_to_num(embeddings, nan=0.0, posinf=0.0, neginf=0.0).astype(np.float32, copy=False)
    norms = np.linalg.norm(emb_clean, axis=1, keepdims=True)
    emb_clean = emb_clean / np.where(norms > 1e-12, norms, 1.0)

    try:
        from scipy.cluster.hierarchy import fcluster, linkage
        from scipy.spatial.distance import squareform

        dist_sq = np.clip(1.0 - (emb_clean @ emb_clean.T), 0.0, 2.0).astype(np.float64)
        np.fill_diagonal(dist_sq, 0.0)
        # Ensure exact symmetry for squareform
        dist_sq = 0.5 * (dist_sq + dist_sq.T)
        condensed = squareform(dist_sq, checks=False)
        Z = linkage(condensed, method="average")
        raw = fcluster(Z, t=dist_threshold, criterion="distance")
        if len(set(int(x) for x in raw)) > max_speakers:
            raw = fcluster(Z, t=max_speakers, criterion="maxclust")
        # Normalize to 0-based consecutive labels
        remap: dict[int, int] = {}
        out = np.empty(n, dtype=np.int32)
        for idx, cid in enumerate(raw):
            c_int = int(cid)
            if c_int not in remap:
                remap[c_int] = len(remap)
            out[idx] = remap[c_int]
        return out
    except ImportError:
        pass

    # Pure-NumPy O(N^2) row-min-cached fallback (for minimal CPU environments without scipy)
    dist = np.clip(1.0 - (emb_clean @ emb_clean.T), 0.0, 2.0).astype(np.float64)
    np.fill_diagonal(dist, np.inf)
    row_min_idx = np.argmin(dist, axis=1)
    row_min_val = dist[np.arange(n), row_min_idx]

    clusters: list[list[int]] = [[i] for i in range(n)]
    sizes = np.ones(n, dtype=np.float64)
    active = np.ones(n, dtype=bool)
    n_active = n

    while n_active > 1:
        i = int(np.argmin(row_min_val))
        j = int(row_min_idx[i])
        min_d = float(row_min_val[i])
        if not np.isfinite(min_d) or i == j:
            break
        if min_d > dist_threshold and n_active <= max_speakers:
            break

        ni, nj = sizes[i], sizes[j]
        new_size = ni + nj
        new_row = (ni * dist[i] + nj * dist[j]) / new_size
        dist[i] = new_row
        dist[:, i] = new_row
        dist[i, i] = np.inf

        dist[j, :] = np.inf
        dist[:, j] = np.inf
        active[j] = False
        sizes[i] = new_size
        sizes[j] = 0.0
        clusters[i].extend(clusters[j])
        clusters[j] = []
        n_active -= 1

        row_min_val[j] = np.inf
        row_min_idx[j] = j
        # Update row i's minimum and any active row whose previous best was i or j
        row_min_idx[i] = int(np.argmin(dist[i]))
        row_min_val[i] = dist[i, row_min_idx[i]]
        dirty = np.where(active & ((row_min_idx == i) | (row_min_idx == j)))[0]
        for r in dirty:
            if r == i:
                continue
            ri = int(np.argmin(dist[r]))
            row_min_idx[r] = ri
            row_min_val[r] = dist[r, ri]
        # Also check if the newly merged cluster i is closer than existing minimums
        closer = active & (dist[:, i] < row_min_val)
        row_min_idx[closer] = i
        row_min_val[closer] = dist[closer, i]

    labels = np.zeros(n, dtype=np.int32)
    cid = 0
    for idx in range(n):
        if active[idx]:
            for member in clusters[idx]:
                labels[member] = cid
            cid += 1
    return labels


def cluster_speaker_embeddings(
    embeddings: np.ndarray,
    durations: np.ndarray,
    *,
    dist_threshold: float = DEFAULT_DIST_THRESHOLD,
    max_speakers: int = DEFAULT_MAX_SPEAKERS,
    min_train_dur: float = 0.8,
) -> tuple[np.ndarray, np.ndarray]:
    """Cluster L2-normalized speaker embeddings and return (labels, centroids).

    Clusters reliable segments (dur >= min_train_dur) via UPGMA, cleans up
    brief 1-segment outlier glitches without imposing a large percentage floor
    (so short guests and ad voiceovers keep their own speaker ID), and assigns
    every segment to its nearest cluster centroid.
    """
    n = len(embeddings)
    if n == 0:
        return np.empty(0, dtype=np.int32), np.empty((0, 0), dtype=np.float32)

    norms = np.linalg.norm(embeddings, axis=1, keepdims=True) + 1e-12
    emb_unit = (embeddings / norms).astype(np.float32)

    train_idx = np.where(durations >= min_train_dur)[0]
    if len(train_idx) < 4:
        train_idx = np.arange(n)

    train_emb = emb_unit[train_idx]
    train_dur = durations[train_idx]
    raw_labels = _upgma_cluster(
        train_emb,
        dist_threshold=dist_threshold,
        max_speakers=max_speakers,
    )

    # Compute cluster stats and centroids
    unique_cids = sorted(set(int(c) for c in raw_labels))
    centroids_list: list[np.ndarray] = []
    counts: list[int] = []
    tot_durs: list[float] = []
    for cid in unique_cids:
        mask = raw_labels == cid
        c = np.mean(train_emb[mask], axis=0)
        c = c / (float(np.linalg.norm(c)) + 1e-12)
        centroids_list.append(c.astype(np.float32))
        counts.append(int(np.sum(mask)))
        tot_durs.append(float(np.sum(train_dur[mask])))

    # Drop brief 1-segment outlier clusters (< 3.0s total) if another cluster is reasonably close
    if len(centroids_list) > 1:
        keep = [
            i for i in range(len(centroids_list))
            if counts[i] >= 2 or tot_durs[i] >= 3.0
        ]
        if keep:
            kept_centroids = np.stack([centroids_list[i] for i in keep], axis=0)
            final_keep = list(keep)
            for i in range(len(centroids_list)):
                if i in keep:
                    continue
                sims = kept_centroids @ centroids_list[i]
                # Keep a distinct brief voice only if it's clearly dissimilar to every kept cluster
                if float(np.max(sims)) < 0.30:
                    final_keep.append(i)
            centroids = np.stack([centroids_list[i] for i in sorted(final_keep)], axis=0)
        else:
            centroids = np.stack(centroids_list, axis=0)
    else:
        centroids = np.stack(centroids_list, axis=0)

    # Re-assign all segments to nearest centroid and refine centroids once
    sims = emb_unit @ centroids.T
    labels = np.argmax(sims, axis=1).astype(np.int32)

    # Refine centroids from reliable segments
    refined: list[np.ndarray] = []
    for cid in range(len(centroids)):
        mask = (labels == cid) & (durations >= min_train_dur)
        if not np.any(mask):
            mask = labels == cid
        if np.any(mask):
            c = np.mean(emb_unit[mask], axis=0)
            c = c / (float(np.linalg.norm(c)) + 1e-12)
            refined.append(c.astype(np.float32))
    if refined:
        centroids = np.stack(refined, axis=0)
        labels = np.argmax(emb_unit @ centroids.T, axis=1).astype(np.int32)

    return labels, centroids


class SpeakerEmbedder:
    """Lazy-loaded ONNX Runtime wrapper for WeSpeaker ResNet34-LM."""

    def __init__(self, model_path: Path, *, device: str = "auto") -> None:
        import threading

        self.model_path = Path(model_path)
        self.device = device
        self._session = None
        self._lock = threading.Lock()
        self._input_name = "feats"
        self._output_name = "embs"
        self.using_cuda = False

    def _ensure_loaded(self) -> None:
        if self._session is not None:
            return
        with self._lock:
            if self._session is not None:
                return
            import onnxruntime as ort

            avail = ort.get_available_providers()
            req = (self.device or "auto").strip().lower()
            if req == "cpu":
                providers: list[object] = ["CPUExecutionProvider"]
            elif "CUDAExecutionProvider" in avail:
                # Ensure ORT finds cuDNN/cuBLAS shipped by PyTorch's nvidia-* wheels
                if hasattr(ort, "preload_dlls"):
                    try:
                        ort.preload_dlls()
                    except Exception:
                        pass
                else:
                    try:
                        import ctypes
                        import sysconfig

                        nv_root = Path(sysconfig.get_paths()["purelib"]) / "nvidia"
                        for sub in ("cublas/lib", "cudnn/lib", "cufft/lib"):
                            d = nv_root / sub
                            if d.is_dir():
                                for so in sorted(d.glob("*.so*")):
                                    if so.is_file():
                                        try:
                                            ctypes.CDLL(str(so), mode=ctypes.RTLD_GLOBAL)
                                        except OSError:
                                            pass
                    except Exception:
                        pass
                providers = ["CUDAExecutionProvider", "CPUExecutionProvider"]
            else:
                providers = ["CPUExecutionProvider"]

            opts = ort.SessionOptions()
            opts.log_severity_level = 3
            self._session = ort.InferenceSession(
                str(self.model_path),
                sess_options=opts,
                providers=providers,
            )
            active_providers = self._session.get_providers()
            self.using_cuda = "CUDAExecutionProvider" in active_providers
            self._input_name = self._session.get_inputs()[0].name
            self._output_name = self._session.get_outputs()[0].name
            logger.info(
                "Loaded speaker embedder %s (providers=%s)",
                self.model_path.name,
                active_providers,
            )

    def embed_fbanks(
        self,
        fbanks: Sequence[np.ndarray],
        *,
        batch_size: int = 32,
    ) -> np.ndarray:
        """Compute L2-normalized 256-dim embeddings with length-bucketed batching."""
        self._ensure_loaded()
        assert self._session is not None
        n = len(fbanks)
        if n == 0:
            return np.empty((0, 256), dtype=np.float32)

        order = sorted(range(n), key=lambda i: fbanks[i].shape[0])
        out: Optional[np.ndarray] = None

        pos = 0
        while pos < n:
            min_t = fbanks[order[pos]].shape[0]
            end = pos + 1
            while (
                end < n
                and (end - pos) < batch_size
                and fbanks[order[end]].shape[0] <= int(min_t * 1.25) + 10
            ):
                end += 1
            batch_indices = order[pos:end]
            max_t = max(fbanks[i].shape[0] for i in batch_indices)
            batch = np.zeros((len(batch_indices), max_t, _N_MELS), dtype=np.float32)
            for b_i, orig_i in enumerate(batch_indices):
                fb = fbanks[orig_i]
                batch[b_i, : fb.shape[0], :] = fb

            embs = self._session.run([self._output_name], {self._input_name: batch})[0]
            embs = np.asarray(embs, dtype=np.float32)
            norms = np.linalg.norm(embs, axis=1, keepdims=True) + 1e-12
            embs = embs / norms

            if out is None:
                out = np.empty((n, embs.shape[1]), dtype=np.float32)
            for b_i, orig_i in enumerate(batch_indices):
                out[orig_i] = embs[b_i]
            pos = end

        assert out is not None
        return out


def prepare_diarization_fbanks(
    pcm_16k: np.ndarray,
    segments: Sequence[SegmentDto],
) -> tuple[list[int], list[np.ndarray], list[float]]:
    """CPU-only Kaldi fbank extraction for all diarizable segments (safe to run in a background thread)."""
    valid_indices: list[int] = []
    fbanks: list[np.ndarray] = []
    durs: list[float] = []

    if not segments or len(pcm_16k) < _FRAME_LEN:
        return valid_indices, fbanks, durs

    for idx, seg in enumerate(segments):
        dur = max(0.0, float(seg.end) - float(seg.start))
        if dur < 0.35:
            continue
        i0 = max(0, int(seg.start * _SR))
        i1 = min(len(pcm_16k), int(seg.end * _SR))
        chunk = pcm_16k[i0:i1]
        if len(chunk) < _FRAME_LEN:
            continue
        # Center-crop long segments to 4s (398 frames) for consistent pooling & speed
        if len(chunk) > 4 * _SR:
            mid = len(chunk) // 2
            chunk = chunk[mid - 2 * _SR : mid + 2 * _SR]
        rms = float(np.sqrt(np.mean(chunk * chunk)))
        if rms < 1e-4:
            continue
        fb = extract_kaldi_fbank(chunk)
        if fb is None:
            continue
        valid_indices.append(idx)
        fbanks.append(fb)
        durs.append(dur)

    return valid_indices, fbanks, durs


def finish_diarization(
    segments: list[SegmentDto],
    prepared: tuple[list[int], list[np.ndarray], list[float]],
    embedder: SpeakerEmbedder,
    *,
    dist_threshold: Optional[float] = None,
    max_speakers: int = DEFAULT_MAX_SPEAKERS,
) -> int:
    """Runs WeSpeaker embedding + UPGMA clustering on pre-extracted fbanks and mutates `segment.speaker`."""
    n_segs = len(segments)
    if n_segs == 0:
        return 0

    if dist_threshold is None:
        raw_thresh = os.environ.get("HUSHCAST_DIARIZER_THRESHOLD", "").strip()
        try:
            dist_threshold = float(raw_thresh) if raw_thresh else DEFAULT_DIST_THRESHOLD
        except ValueError:
            dist_threshold = DEFAULT_DIST_THRESHOLD

    valid_indices, fbanks, durs = prepared
    if not valid_indices:
        for s in segments:
            s.speaker = 0
        return 1

    embs = embedder.embed_fbanks(fbanks)
    labels, centroids = cluster_speaker_embeddings(
        embs,
        np.asarray(durs, dtype=np.float32),
        dist_threshold=dist_threshold,
        max_speakers=max_speakers,
    )

    emb_by_seg: dict[int, np.ndarray] = {}
    for row_i, seg_i in enumerate(valid_indices):
        segments[seg_i].speaker = int(labels[row_i])
        emb_by_seg[seg_i] = embs[row_i]

    # Fill skipped (< 0.35s or silent) segments from preceding speaker
    last_spk = int(labels[0])
    for s in segments:
        if s.speaker is None:
            s.speaker = last_spk
        else:
            last_spk = s.speaker

    # Gentle smoothing: absorb < 1.0s glitches sandwiched between identical speakers
    # only if the segment's embedding isn't strongly confident in a different speaker.
    for i in range(1, n_segs - 1):
        dur = float(segments[i].end) - float(segments[i].start)
        prev_spk = segments[i - 1].speaker
        cur_spk = segments[i].speaker
        if (
            dur < 1.0
            and prev_spk is not None
            and cur_spk is not None
            and prev_spk == segments[i + 1].speaker
            and cur_spk != prev_spk
        ):
            vec = emb_by_seg.get(i)
            if vec is None:
                segments[i].speaker = prev_spk
            else:
                cur_sim = float(vec @ centroids[cur_spk])
                prev_sim = float(vec @ centroids[prev_spk])
                if (cur_sim - prev_sim) < 0.12:
                    segments[i].speaker = prev_spk

    # Deterministic 0-based numbering by first appearance
    remap: dict[int, int] = {}
    for s in segments:
        if s.speaker is not None:
            if s.speaker not in remap:
                remap[s.speaker] = len(remap)
            s.speaker = remap[s.speaker]
    return len(remap)


def diarize_segments(
    pcm_16k: np.ndarray,
    segments: list[SegmentDto],
    embedder: SpeakerEmbedder,
    *,
    dist_threshold: Optional[float] = None,
    max_speakers: int = DEFAULT_MAX_SPEAKERS,
) -> int:
    """Assign speaker IDs to segments using neural embeddings + UPGMA clustering.

    Mutates `segment.speaker` in place (0-based, ordered by first appearance).
    Returns the number of distinct speakers identified.
    """
    if not segments or len(pcm_16k) < _FRAME_LEN:
        return 0
    prepared = prepare_diarization_fbanks(pcm_16k, segments)
    return finish_diarization(
        segments,
        prepared,
        embedder,
        dist_threshold=dist_threshold,
        max_speakers=max_speakers,
    )
