from __future__ import annotations

import numpy as np

from hushcast_worker.models import WordDto
from hushcast_worker.transcript_repair import (
    find_profanity_suspect_windows,
    recover_missed_profanity,
)


def test_recover_dropped_profanity_in_active_speech_gap() -> None:
    sr = 16000
    pcm = np.zeros(sr * 10, dtype=np.float32)
    # Active speech energy inside the 0.6s gap [2.0, 2.6] after "the"
    rng = np.random.default_rng(1)
    pcm[int(2.0 * sr) : int(2.6 * sr)] = (rng.standard_normal(int(0.6 * sr)) * 0.08).astype(np.float32)

    words = [
        WordDto(start=1.0, end=1.4, text="What"),
        WordDto(start=1.5, end=1.9, text="the"),
        WordDto(start=2.7, end=3.1, text="on"),
        WordDto(start=3.2, end=3.7, text="purpose?"),
    ]
    wins = find_profanity_suspect_windows(pcm, words)
    assert len(wins) == 1
    assert wins[0][2] == "gap"

    def _stub_clip(s0: float, s1: float) -> list[WordDto]:
        return [
            WordDto(start=1.5, end=1.9, text="the"),
            WordDto(start=2.05, end=2.45, text="fuck"),
            WordDto(start=2.7, end=3.1, text="on"),
        ]

    n = recover_missed_profanity(pcm, words, _stub_clip)
    assert n == 1
    assert [w.text for w in words] == ["What", "the", "fuck", "on", "purpose?"]


def test_recover_low_score_confusable_preserves_confident_word() -> None:
    sr = 16000
    pcm = np.zeros(sr * 10, dtype=np.float32)
    words = [
        WordDto(start=1.0, end=1.4, text="William"),
        WordDto(start=1.45, end=1.8, text="Fox"),   # low MMS_FA score -> suspect
        WordDto(start=5.0, end=5.4, text="a"),
        WordDto(start=5.45, end=5.8, text="fox"),   # high MMS_FA score -> must NOT be touched
    ]
    scores = [0.95, 0.22, 0.90, 0.94]
    wins = find_profanity_suspect_windows(pcm, words, word_scores=scores)
    assert len(wins) == 1
    assert wins[0][2] == "low_score"
    assert wins[0][0] < 1.5 < wins[0][1]

    def _stub_clip(s0: float, s1: float) -> list[WordDto]:
        return [
            WordDto(start=1.0, end=1.4, text="William"),
            WordDto(start=1.45, end=1.78, text="fuck"),
        ]

    n = recover_missed_profanity(pcm, words, _stub_clip, word_scores=scores)
    assert n == 1
    assert [w.text for w in words] == ["William", "fuck", "a", "fox"]


def test_silent_gap_and_hell_contraction_ignored() -> None:
    sr = 16000
    pcm = np.zeros(sr * 10, dtype=np.float32)  # pure silence
    words = [
        WordDto(start=1.0, end=1.4, text="the"),
        WordDto(start=2.4, end=2.8, text="end"),
    ]
    assert find_profanity_suspect_windows(pcm, words) == []

    # Even if a clip returns "he'll", it must not be treated as profanity
    pcm[int(1.4 * sr) : int(2.4 * sr)] = 0.08
    n = recover_missed_profanity(
        pcm,
        words,
        lambda s0, s1: [WordDto(start=1.6, end=1.9, text="he'll")],
    )
    assert n == 0
    assert [w.text for w in words] == ["the", "end"]


def test_scan_ctc_profanity_and_corroborated_splice() -> None:
    from hushcast_worker.forced_align import _apply_ctc_profanity_hits, scan_ctc_profanity

    labels = ("-", "a", "i", "e", "n", "o", "u", "t", "s", "r", "m", "k", "l", "d", "g", "h", "y", "b", "p", "w", "c", "v", "j", "z", "f")
    idx = {ch: i for i, ch in enumerate(labels)}

    # Build a synthetic CTC log-prob sequence: "what - - the - - f u k - - on" (20ms per frame)
    seq = ["-", "-"] + ["w", "h", "a", "t"] + ["-", "-"] + ["t", "h", "e"] + ["-", "-"] + ["f", "f", "u", "u", "k", "k"] + ["-", "-"] + ["o", "n"]
    em = np.full((len(seq), len(labels)), -10.0, dtype=np.float32)
    for t, ch in enumerate(seq):
        em[t, idx[ch]] = -0.05  # prob ~0.95

    hits = scan_ctc_profanity(em, labels, chunk_s=10.0, ratio=0.02)
    assert len(hits) == 1
    assert hits[0].text == "fuck"
    assert 10.20 <= hits[0].start <= 10.35

    # Case 1: gap insertion ("What the [fuck] on")
    words = [
        WordDto(start=10.04, end=10.12, text="What"),
        WordDto(start=10.16, end=10.22, text="the"),
        WordDto(start=10.42, end=10.46, text="on"),
    ]
    n1 = _apply_ctc_profanity_hits(words, hits, [0.95, 0.92, 0.94])
    assert n1 == 1
    assert [w.text for w in words] == ["What", "the", "fuck", "on"]

    # Case 2: low-score "Fox" replaced, high-score "Fox" untouched
    words_low = [WordDto(start=10.26, end=10.38, text="Fox")]
    assert _apply_ctc_profanity_hits(words_low, hits, [0.30]) == 1
    assert words_low[0].text == "fuck"

    words_high = [WordDto(start=10.26, end=10.38, text="Fox")]
    assert _apply_ctc_profanity_hits(words_high, hits, [0.92]) == 0
    assert words_high[0].text == "Fox"

