from __future__ import annotations

import numpy as np

from hushcast_worker.ad_tagger import (
    AudioFrames,
    apply_ad_circuit_breakers,
    bridge_adjacent_ads,
    postprocess_ad_segments,
    refine_ad_boundaries,
)
from hushcast_worker.models import AdSegmentDto, WordDto


def _make_ad(start_s: float, end_s: float, *, conf: float = 0.95, cls: str = "sponsor_ad", high: bool = True, label: str = "Sponsor / Ad") -> AdSegmentDto:
    return AdSegmentDto(
        startMs=int(round(start_s * 1000)),
        endMs=int(round(end_s * 1000)),
        confidence=conf,
        isHighConfidence=high,
        label=label,
        adClass=cls,
    )


def test_refine_ad_boundaries_snaps_to_silence_and_avoids_clipping_outward() -> None:
    # Editorial speech ends at 9.8s, clean 0.6s pause (9.8 -> 10.4), ad speech 10.4 -> 40.0, pause 40.0 -> 40.6
    words = [
        WordDto(start=9.2, end=9.8, text="editorial"),
        WordDto(start=10.4, end=10.9, text="sponsor"),
        WordDto(start=11.0, end=11.5, text="message"),
        WordDto(start=38.8, end=39.4, text="visit"),
        WordDto(start=39.5, end=40.0, text="dotcom"),
        WordDto(start=40.6, end=41.2, text="welcome"),
    ]
    # Boundary slightly off inside/near the pause (10.3 -> 40.1)
    ads = [_make_ad(10.3, 40.1)]
    refined = refine_ad_boundaries(ads, words, duration_s=100.0)
    assert len(refined) == 1
    # Should land right in the midpoint of the pauses (~10.1s and ~40.3s) without clipping editorial words
    assert 9.8 <= refined[0].startMs / 1000.0 <= 10.4
    assert 40.0 <= refined[0].endMs / 1000.0 <= 40.6


def test_bridge_adjacent_ads_merges_short_gap_and_silent_bumper() -> None:
    # Two back-to-back sponsor ads separated by 1.2s (should bridge unconditionally)
    # and a third separated by 3.5s of silence (should bridge using frames.rms)
    ads = [
        _make_ad(10.0, 40.0, conf=0.95, label="Sponsor: Acme"),
        _make_ad(41.2, 70.0, conf=0.90, label="Sponsor / Ad"),
        _make_ad(73.5, 100.0, conf=0.92, label="Sponsor / Ad"),
        # Fourth ad is 10s away -> must NOT merge
        _make_ad(110.0, 140.0, conf=0.94, label="Sponsor: Beta"),
    ]
    n = 1500  # 150s at 10 Hz
    rms = np.full(n, -20.0, dtype=np.float64)
    rms[700:735] = -65.0  # 3.5s silent bumper between ad 2 and ad 3
    zeros = np.zeros(n, dtype=np.float64)
    frames = AudioFrames(
        n=n, stereo=False, lk=zeros, rms=rms, rms10max=zeros, rms10min=zeros,
        flatness=zeros, side=zeros, zcr=zeros, cpp=zeros, f0=zeros,
        centroid=zeros, flux=zeros, bands=np.zeros((n, 18), dtype=np.float64),
    )

    bridged = bridge_adjacent_ads(ads, frames=frames)
    assert len(bridged) == 2
    assert bridged[0].startMs == 10000
    assert bridged[0].endMs == 100000
    assert bridged[0].label == "Sponsor: Acme"
    assert bridged[1].startMs == 110000
    assert bridged[1].endMs == 140000


def test_circuit_breakers_demote_runaway_auto_skips_but_preserve_normal_ads() -> None:
    # Normal 1-hour episode with two 60s ads (3.3%) -> untouched
    normal = [_make_ad(10.0, 70.0, conf=0.96), _make_ad(1800.0, 1860.0, conf=0.92)]
    out_normal = apply_ad_circuit_breakers(normal, duration_s=3600.0)
    assert all(a.isHighConfidence for a in out_normal)

    # Runaway single 15-minute ad in a 1-hour episode -> demoted to mark-only
    runaway = [_make_ad(100.0, 1000.0, conf=0.91)]
    out_runaway = apply_ad_circuit_breakers(runaway, duration_s=3600.0)
    assert out_runaway[0].isHighConfidence is False

    # Total auto-skip > 35% of a 1000s episode -> lowest-confidence spans demoted until <= 35%
    heavy = [
        _make_ad(0.0, 200.0, conf=0.98),
        _make_ad(300.0, 500.0, conf=0.82),
        _make_ad(600.0, 700.0, conf=0.95),
    ]
    out_heavy = apply_ad_circuit_breakers(heavy, duration_s=1000.0)
    auto_s = sum((a.endMs - a.startMs) / 1000.0 for a in out_heavy if a.isHighConfidence)
    assert auto_s <= 350.0
    assert out_heavy[0].isHighConfidence is True
    assert out_heavy[1].isHighConfidence is False
    assert out_heavy[2].isHighConfidence is True


def test_postprocess_ad_segments_end_to_end() -> None:
    words = [
        WordDto(start=0.5, end=1.0, text="ad"),
        WordDto(start=29.0, end=29.6, text="end"),
        WordDto(start=30.4, end=31.0, text="show"),
    ]
    ads = [_make_ad(0.5, 29.8)]
    res = postprocess_ad_segments(ads, words=words, duration_s=600.0)
    assert len(res) == 1
    assert res[0].isHighConfidence is True
    assert 29.6 <= res[0].endMs / 1000.0 <= 30.4
