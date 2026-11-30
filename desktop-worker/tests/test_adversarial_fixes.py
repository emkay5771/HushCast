from __future__ import annotations

import numpy as np

from hushcast_worker.ad_tagger import (
    apply_ad_circuit_breakers,
    bridge_adjacent_ads,
    refine_ad_boundaries,
)
from hushcast_worker.asr_parakeet import merge_chunk_words
from hushcast_worker.diarizer import _upgma_cluster
from hushcast_worker.forced_align import _CTC_PROFANITY_PATTERNS, _apply_ctc_profanity_hits
from hushcast_worker.models import AdSegmentDto, SegmentDto, WordDto


def _make_ad(start_ms: int, end_ms: int, conf: float = 0.95) -> AdSegmentDto:
    return AdSegmentDto(
        startMs=start_ms,
        endMs=end_ms,
        confidence=conf,
        isHighConfidence=conf >= 0.7,
        label="Sponsor / Ad",
        adClass="sponsor_ad",
    )


def test_ctc_profanity_regex_rejects_benign_words() -> None:
    benign = ["faking", "faked", "faker", "fact", "cant", "beach", "peach", "sheet", "shirt"]
    for word in benign:
        matched = [canon for pat, canon in _CTC_PROFANITY_PATTERNS if pat.search(word)]
        assert not matched, f"Benign word {word!r} matched CTC profanity patterns {matched}"

    profane = [
        ("fuck", "fuck"),
        ("fuuuck", "fuck"),
        ("fucking", "fucking"),
        ("fucked", "fucked"),
        ("fucker", "fucker"),
        ("shit", "shit"),
        ("shitting", "shitting"),
        ("bitch", "bitch"),
        ("cunt", "cunt"),
    ]
    for ctc_seq, expected in profane:
        matched = [canon for pat, canon in _CTC_PROFANITY_PATTERNS if pat.search(ctc_seq)]
        assert expected in matched, f"Expected {expected!r} to match {ctc_seq!r}, got {matched}"


def test_ctc_profanity_insertion_keeps_segments_and_scores_in_sync() -> None:
    words = [
        WordDto(start=1.0, end=1.3, text="what"),
        WordDto(start=1.35, end=1.6, text="the"),
        WordDto(start=2.1, end=2.4, text="man"),
    ]
    segments = [
        SegmentDto(start=1.0, end=2.4, text="what the man", nWords=3),
    ]
    word_scores = [0.9, 0.9, 0.9]

    # Insert a missed profanity in the gap [1.65, 1.95]
    hits = [WordDto(start=1.65, end=1.95, text="fuck")]
    n_applied = _apply_ctc_profanity_hits(
        words,
        hits,
        word_scores=word_scores,
        segments=segments,
    )
    assert n_applied == 1
    assert [w.text for w in words] == ["what", "the", "fuck", "man"]
    assert len(word_scores) == len(words)
    assert sum(s.nWords for s in segments) == len(words)
    assert segments[0].nWords == 4
    assert "fuck" in segments[0].text


def test_merge_chunk_words_dedups_overlap_and_preserves_spaces() -> None:
    chunk1 = [
        WordDto(start=56.0, end=56.4, text="we"),
        WordDto(start=56.5, end=57.0, text=" are"),
        WordDto(start=57.1, end=57.6, text=" talking"),
        WordDto(start=57.7, end=58.2, text=" about"),
        WordDto(start=58.3, end=58.9, text=" rockets"),
        WordDto(start=59.0, end=59.5, text=" today"),
    ]
    # Second chunk starts at 56.0 with 4.0s overlap; slightly shifted timestamps and no leading space on word 0
    chunk2 = [
        WordDto(start=56.05, end=56.45, text="we"),
        WordDto(start=56.55, end=57.05, text=" are"),
        WordDto(start=57.15, end=57.65, text=" talking"),
        WordDto(start=57.75, end=58.25, text=" about"),
        WordDto(start=58.35, end=58.95, text=" rockets"),
        WordDto(start=59.05, end=59.55, text=" today"),
        WordDto(start=59.65, end=60.2, text="and"),
        WordDto(start=60.25, end=60.8, text=" space"),
    ]
    all_words: list[WordDto] = []
    merge_chunk_words(all_words, chunk1, chunk_start_s=0.0, overlap_s=4.0)
    merge_chunk_words(all_words, chunk2, chunk_start_s=56.0, overlap_s=4.0)

    joined = "".join(w.text for w in all_words)
    assert joined == "we are talking about rockets today and space"


def test_ad_boundary_refinement_never_crosses_editorial_or_overlaps() -> None:
    words = [
        WordDto(start=9.0, end=9.6, text="editorial"),
        WordDto(start=10.0, end=11.0, text="sponsor"),
        WordDto(start=29.0, end=30.0, text="code"),
        WordDto(start=30.2, end=30.8, text="back"),
    ]
    ads = [
        _make_ad(10_000, 30_000),
        _make_ad(30_100, 50_000),
    ]
    refined = refine_ad_boundaries(ads, words=words, duration_s=100.0)
    # First ad must not expand left across editorial word ending at 9.6s
    assert refined[0].startMs >= 9600
    # Adjacent ads must never overlap
    assert refined[0].endMs <= refined[1].startMs


def test_bridge_adjacent_ads_merges_overlapping_or_close_spans() -> None:
    ads = [
        _make_ad(10_000, 30_500, conf=0.9),
        _make_ad(30_000, 60_000, conf=0.85),
    ]
    bridged = bridge_adjacent_ads(ads)
    assert len(bridged) == 1
    assert bridged[0].startMs == 10_000
    assert bridged[0].endMs == 60_000


def test_circuit_breakers_union_overlaps_and_scale_for_long_shows() -> None:
    # Two overlapping 100s ads on a 600s episode -> union is 120s (20% < 28% cap), NOT 200s (33%)
    ads = [
        _make_ad(100_000, 200_000),
        _make_ad(120_000, 220_000),
    ]
    out = apply_ad_circuit_breakers(ads, duration_s=600.0)
    assert all(a.isHighConfidence for a in out)

    # On a 14400s (4h) show, a 500s ad read is within 20% / 720s cap
    long_ad = [_make_ad(100_000, 600_000)]
    out_long = apply_ad_circuit_breakers(long_ad, duration_s=14400.0)
    assert out_long[0].isHighConfidence


def test_upgma_cluster_handles_clean_separation_and_nans() -> None:
    rng = np.random.default_rng(42)
    c1 = np.array([1.0, 0.0, 0.0, 0.0], dtype=np.float32)
    c2 = np.array([0.0, 1.0, 0.0, 0.0], dtype=np.float32)
    vecs = np.vstack([
        c1 + rng.normal(0, 0.05, size=(10, 4)),
        c2 + rng.normal(0, 0.05, size=(10, 4)),
    ]).astype(np.float32)
    vecs /= np.linalg.norm(vecs, axis=1, keepdims=True)
    vecs[0, 0] = np.nan  # verify nan_to_num guard doesn't crash
    labels = _upgma_cluster(vecs, dist_threshold=0.58)
    assert len(labels) == 20
    # Non-NaN cluster 1 points share a label, cluster 2 points share a different label
    assert len(set(labels[1:10])) == 1
    assert len(set(labels[10:20])) == 1
    assert labels[1] != labels[10]
