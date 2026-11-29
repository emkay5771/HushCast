from __future__ import annotations

from pathlib import Path
import numpy as np
import pytest

from hushcast_worker.diarizer import (
    SpeakerEmbedder,
    cluster_speaker_embeddings,
    diarize_segments,
    extract_kaldi_fbank,
)
from hushcast_worker.models import SegmentDto


def test_extract_kaldi_fbank_shape_and_cmn() -> None:
    rng = np.random.default_rng(42)
    pcm = (rng.standard_normal(16000 * 2) * 0.1).astype(np.float32)
    fb = extract_kaldi_fbank(pcm)
    assert fb is not None
    assert fb.ndim == 2
    assert fb.shape[1] == 80
    assert 195 <= fb.shape[0] <= 200
    assert np.all(np.isfinite(fb))
    # Per-utterance CMN: each mel bin has ~0 mean
    assert np.max(np.abs(fb.mean(axis=0))) < 1e-4

    # Too short (< 25 ms) returns None
    assert extract_kaldi_fbank(np.zeros(200, dtype=np.float32)) is None


def test_cluster_discovers_five_speakers_including_brief_ad_voice() -> None:
    rng = np.random.default_rng(7)
    # 5 orthogonal unit speaker directions in 256-dim space
    basis, _ = np.linalg.qr(rng.standard_normal((256, 5)))
    basis = basis.T.astype(np.float32)

    # 40 segs each for Host 1 & Host 2, 12 for Guest 1, 8 for Guest 2, and ONLY 2 for Ad Voiceover (~2%!)
    counts = [40, 40, 12, 8, 2]
    embs = []
    durs = []
    truth = []
    for spk_id, n in enumerate(counts):
        for _ in range(n):
            # In 256 dims, 0.04 * N(0, I) has L2 norm ~0.64 -> intra-speaker cosine sim ~0.71
            vec = basis[spk_id] + 0.04 * rng.standard_normal(256).astype(np.float32)
            vec /= float(np.linalg.norm(vec))
            embs.append(vec)
            durs.append(3.0)
            truth.append(spk_id)

    labels, centroids = cluster_speaker_embeddings(
        np.stack(embs, axis=0),
        np.asarray(durs, dtype=np.float32),
    )
    assert len(centroids) == 5
    # Every ground-truth speaker maps to a distinct, pure cluster
    clusters_by_truth = {t: set(labels[i] for i, gt in enumerate(truth) if gt == t) for t in range(5)}
    assert all(len(s) == 1 for s in clusters_by_truth.values())
    assert len({next(iter(s)) for s in clusters_by_truth.values()}) == 5


def test_cluster_single_speaker_does_not_split() -> None:
    rng = np.random.default_rng(11)
    base = rng.standard_normal(256).astype(np.float32)
    base /= float(np.linalg.norm(base))
    embs = np.stack([
        (base + 0.04 * rng.standard_normal(256).astype(np.float32))
        for _ in range(30)
    ])
    embs /= np.linalg.norm(embs, axis=1, keepdims=True)
    durs = np.full(30, 2.5, dtype=np.float32)

    labels, centroids = cluster_speaker_embeddings(embs, durs)
    assert len(centroids) == 1
    assert set(int(x) for x in labels) == {0}


def test_diarize_segments_first_appearance_and_short_fill() -> None:
    rng = np.random.default_rng(19)
    basis, _ = np.linalg.qr(rng.standard_normal((256, 3)))
    basis = basis.T.astype(np.float32)

    # 6 segments: spk A, spk B, tiny 0.2s (should inherit B), spk C, spk C, spk A
    segs = [
        SegmentDto(start=0.0, end=2.0, text="host one"),
        SegmentDto(start=2.0, end=4.0, text="host two"),
        SegmentDto(start=4.0, end=4.2, text="uh"),
        SegmentDto(start=4.5, end=7.0, text="guest one"),
        SegmentDto(start=7.0, end=9.5, text="guest again"),
        SegmentDto(start=9.5, end=11.5, text="host one back"),
    ]
    pcm = (rng.standard_normal(16000 * 12) * 0.1).astype(np.float32)

    # Stub embedder returning deterministic basis vectors for the 5 valid segments
    expected_vecs = np.stack([basis[0], basis[1], basis[2], basis[2], basis[0]], axis=0)

    class _StubEmbedder:
        def embed_fbanks(self, fbanks, *, batch_size=32):
            assert len(fbanks) == 5
            return expected_vecs

    n_spk = diarize_segments(pcm, segs, _StubEmbedder())  # type: ignore[arg-type]
    assert n_spk == 3
    assert [s.speaker for s in segs] == [0, 1, 1, 2, 2, 0]


@pytest.mark.skipif(
    not Path("/tmp/wespeaker_en_voxceleb_resnet34_LM.onnx").is_file(),
    reason="WeSpeaker ONNX model not downloaded locally",
)
def test_real_wespeaker_onnx_smoke() -> None:
    embedder = SpeakerEmbedder(Path("/tmp/wespeaker_en_voxceleb_resnet34_LM.onnx"), device="cpu")
    rng = np.random.default_rng(0)
    fbanks = [
        extract_kaldi_fbank((rng.standard_normal(16000 * 1) * 0.1).astype(np.float32)),
        extract_kaldi_fbank((rng.standard_normal(16000 * 2) * 0.1).astype(np.float32)),
        extract_kaldi_fbank((rng.standard_normal(16000 * 3) * 0.1).astype(np.float32)),
    ]
    assert all(f is not None for f in fbanks)
    embs = embedder.embed_fbanks([f for f in fbanks if f is not None], batch_size=2)
    assert embs.shape == (3, 256)
    assert np.all(np.isfinite(embs))
    norms = np.linalg.norm(embs, axis=1)
    assert np.allclose(norms, 1.0, atol=1e-4)
