from __future__ import annotations

import hashlib
from pathlib import Path

import numpy as np
import pytest

from hushpod_worker.asr_parakeet import (
    ParakeetTranscriber,
    find_speech_gaps,
    is_parakeet_language,
    merge_chunk_words,
    tokens_to_words,
)
from hushpod_worker.models import WordDto
from hushpod_worker.pipeline import LocalMlBackend


def test_parakeet_tokens_to_words_preserves_subwords_and_monotonicity() -> None:
    tokens = ["\u2581Hello,", "\u2581wel", "come", "\u2581back", "\u2581to", "\u2581the", "\u2581show."]
    timestamps = [0.10, 0.45, 0.62, 0.90, 1.15, 1.25, 1.40]
    words = tokens_to_words(tokens, timestamps, chunk_offset_s=10.0, chunk_duration_s=2.0)

    assert [w.text.strip() for w in words] == ["Hello,", "welcome", "back", "to", "the", "show."]
    assert words[0].start == pytest.approx(10.10)
    assert words[1].start == pytest.approx(10.45)
    for prev, nxt in zip(words, words[1:]):
        assert prev.end <= nxt.start + 1e-9
        assert prev.end > prev.start


def test_parakeet_merge_chunk_words_deduplicates_overlap_cleanly() -> None:
    all_words = [
        WordDto(start=294.0, end=294.5, text="before"),
        WordDto(start=296.0, end=296.4, text=" overlap1"),
        WordDto(start=298.0, end=298.5, text=" overlap2"),
    ]
    chunk2 = [
        WordDto(start=295.9, end=296.3, text="overlap1"),
        WordDto(start=298.1, end=298.6, text=" overlap2"),
        WordDto(start=300.5, end=301.0, text=" after"),
    ]
    merge_chunk_words(all_words, chunk2, chunk_start_s=295.0, overlap_s=5.0)

    texts = [w.text.strip() for w in all_words]
    assert texts == ["before", "overlap1", "overlap2", "after"]
    assert all_words[-1].start == pytest.approx(300.5)


def test_parakeet_language_routing_and_fallback(tmp_path: Path, monkeypatch) -> None:
    assert is_parakeet_language("en") is True
    assert is_parakeet_language("en-US") is True
    assert is_parakeet_language("fr") is True
    assert is_parakeet_language("es") is True
    assert is_parakeet_language("ja") is False
    assert is_parakeet_language("zh") is False
    assert is_parakeet_language("ar") is False

    backend = LocalMlBackend(tmp_path)
    monkeypatch.setattr(backend._parakeet, "is_available", lambda: True)
    monkeypatch.setenv("HUSHCAST_ASR_ENGINE", "parakeet")
    assert backend._should_use_parakeet("en") is True
    assert backend._should_use_parakeet("de") is True
    assert backend._should_use_parakeet("ja") is False

    monkeypatch.setenv("HUSHCAST_ASR_ENGINE", "faster-whisper")
    assert backend._should_use_parakeet("en") is False


def test_parakeet_transcriber_chunks_long_audio_cleanly() -> None:
    pk = ParakeetTranscriber()
    pk._model = object()
    pk._runtime = "onnx"
    seen_starts: list[float] = []

    def _fake_chunk(chunk: np.ndarray, chunk_start_s: float) -> list[WordDto]:
        seen_starts.append(chunk_start_s)
        return [
            WordDto(start=round(chunk_start_s + 1.0, 3), end=round(chunk_start_s + 1.5, 3), text="Hello"),
            WordDto(start=round(chunk_start_s + 12.0, 3), end=round(chunk_start_s + 12.5, 3), text=" world."),
        ]

    pk._transcribe_chunk_onnx = _fake_chunk  # type: ignore[method-assign]
    pcm = np.zeros(16000 * 35, dtype=np.float32)  # 35 s audio with 20 s chunks / 4 s overlap
    words, segments = pk.transcribe(pcm, chunk_sec=20.0, overlap_sec=4.0)

    assert seen_starts == [pytest.approx(0.0), pytest.approx(16.0)]
    assert len(words) >= 3
    assert len(segments) >= 1


def test_embed_segments_length_sorting_preserves_exact_order(tmp_path: Path) -> None:
    backend = LocalMlBackend(tmp_path)

    class _FakeEmbedLlm:
        def __init__(self) -> None:
            self.batches: list[list[str]] = []

        def embed(self, batch):
            assert isinstance(batch, list)
            self.batches.append(list(batch))
            # Encode each text's length into a deterministic 4-dim vector
            return [[float(len(t)), 1.0, 0.0, 0.0] for t in batch]

    fake = _FakeEmbedLlm()
    backend._embedding_llm = fake

    texts = [
        "This is a much longer sentence about a podcast sponsor.",
        "Hi.",
        "Medium length sentence here.",
        "A",
    ]
    mat = backend._embed_segments(texts)
    assert mat.shape == (4, 4)

    # Verify batches were sorted by character length
    assert fake.batches == [["A", "Hi.", "Medium length sentence here.", "This is a much longer sentence about a podcast sponsor."]]

    # Verify returned matrix matches original input order (index 0 has largest x/y ratio, index 3 has smallest)
    ratios = [float(mat[i, 0] / mat[i, 1]) for i in range(4)]
    assert ratios[0] == pytest.approx(float(len(texts[0])), rel=1e-5)
    assert ratios[1] == pytest.approx(float(len(texts[1])), rel=1e-5)
    assert ratios[2] == pytest.approx(float(len(texts[2])), rel=1e-5)
    assert ratios[3] == pytest.approx(float(len(texts[3])), rel=1e-5)


def test_modal_asr_model_label_parakeet(monkeypatch) -> None:
    from tests.test_modal_app import _import_modal_app_with_stub

    modal_app = _import_modal_app_with_stub()
    monkeypatch.setenv("HUSHCAST_ASR_ENGINE", "parakeet")
    monkeypatch.delenv("HUSHCAST_PARAKEET_MODEL", raising=False)
    assert modal_app._asr_model_label() == "parakeet nemo-parakeet-tdt-0.6b-v3"


def test_modal_staged_sha256_skips_gpu_download(tmp_path: Path, monkeypatch) -> None:
    from tests.test_modal_app import _import_modal_app_with_stub
    from hushpod_worker.models import DesktopAnalysisBundle, WordIndexBlobDto
    from hushpod_worker.storage import WorkerCache

    modal_app = _import_modal_app_with_stub()
    cache = WorkerCache(tmp_path / "cache")
    raw_audio = b"fake-mp3-bytes"
    sha = hashlib.sha256(raw_audio).hexdigest()
    tmp_audio = tmp_path / "staged.mp3"
    tmp_audio.write_bytes(raw_audio)
    cache.stage_audio(
        sha256=sha,
        audio_tmp_path=tmp_audio,
        content_type="audio/mpeg",
        audio_url="https://example.com/ep.mp3",
        title="Staged Episode",
        episode_id="ep-staged-1",
    )

    jobs: dict = {}
    monkeypatch.setattr(modal_app, "job_dict", jobs)

    # Ensure download_audio_streaming_sha256 would blow up if called!
    import hushpod_worker.audio as audio_mod

    async def _fail_download(*args, **kwargs):
        raise AssertionError("GPU should not download when staged_sha256 is already on Volume")

    monkeypatch.setattr(audio_mod, "download_audio_streaming_sha256", _fail_download)

    class _FakeBackend:
        def analyze_with_embeddings(self, *, audio_path, file_sha256, episode_id, **kwargs):
            assert audio_path.exists()
            assert file_sha256 == sha
            return (
                DesktopAnalysisBundle(
                    fileSha256=file_sha256,
                    episodeId=episode_id,
                    durationSec=10.0,
                    wordIndexBlob=WordIndexBlobDto(words=[], segments=[]),
                    adSegments=[],
                    whisperModel="parakeet",
                    analysisDurationMs=50,
                    workerAccelerator="cuda",
                ),
                None,
            )

    worker = modal_app.GpuWorker()
    worker.cache = cache
    worker.backend = _FakeBackend()
    worker._gpu_health_base = {"gpuName": "NVIDIA L4"}

    worker.run_job(
        "job-staged-1",
        {"episodeId": "ep-staged-1", "audioUrl": "https://example.com/ep.mp3", "title": "Staged Episode"},
        staged_sha256=sha,
        staged_content_type="audio/mpeg",
    )
    assert jobs["job-staged-1"]["state"] == "READY"
    assert jobs["job-staged-1"]["fileSha256"] == sha


def test_find_speech_gaps_detects_speech_and_ignores_silence() -> None:
    sr = 16000
    pcm = np.zeros(sr * 30, dtype=np.float32)
    # Put speech-level signal in 2.0-11.0 s, leave 12.0-22.0 s silent, speech again in 23.0-29.5 s
    t1 = np.arange(sr * 9, dtype=np.float32) / sr
    pcm[sr * 2 : sr * 11] = 0.12 * np.sin(2 * np.pi * 440.0 * t1)
    t2 = np.arange(int(sr * 6.5), dtype=np.float32) / sr
    pcm[sr * 23 : int(sr * 29.5)] = 0.12 * np.sin(2 * np.pi * 440.0 * t2)

    words = [
        WordDto(start=0.5, end=1.5, text="Intro"),
        WordDto(start=11.5, end=12.0, text="Middle"),
        WordDto(start=22.0, end=22.5, text="After"),
    ]
    gaps = find_speech_gaps(pcm, words, min_gap_sec=6.0)
    # 1.5-11.5 has speech (detected), 12.0-22.0 is silent (ignored), 22.5-30.0 has speech (detected)
    assert len(gaps) == 2
    assert gaps[0] == (pytest.approx(1.5), pytest.approx(11.5))
    assert gaps[1] == (pytest.approx(22.5), pytest.approx(30.0))


def test_parakeet_recover_speech_gaps_uses_retry_and_fallback() -> None:
    sr = 16000
    t = np.arange(sr * 25, dtype=np.float32) / sr
    pcm = 0.10 * np.sin(2 * np.pi * 300.0 * t)

    pk = ParakeetTranscriber()
    pk._model = object()
    pk._runtime = "onnx"

    # Initial pass drops 2.0-12.0 s and 13.5-23.5 s
    def _fake_chunk(chunk: np.ndarray, chunk_start_s: float) -> list[WordDto]:
        return [
            WordDto(start=0.5, end=1.0, text="Start."),
            WordDto(start=12.5, end=13.0, text="Middle."),
            WordDto(start=24.0, end=24.5, text="End."),
        ]

    # Single-window retry recovers the first gap (1.0-12.5), but still returns blank for the second gap
    retry_calls: list[float] = []

    def _fake_single(chunk: np.ndarray, chunk_start_s: float) -> list[WordDto]:
        retry_calls.append(chunk_start_s)
        if chunk_start_s < 10.0:
            return [
                WordDto(start=4.0, end=4.5, text="Recovered"),
                WordDto(start=7.5, end=8.0, text=" by"),
                WordDto(start=10.5, end=11.0, text=" retry."),
            ]
        return []

    fallback_calls: list[tuple[float, float]] = []

    def _fake_fallback(start_s: float, end_s: float) -> list[WordDto]:
        fallback_calls.append((start_s, end_s))
        return [
            WordDto(start=16.0, end=16.5, text="Fallback"),
            WordDto(start=19.5, end=20.0, text=" words."),
        ]

    pk._transcribe_chunk_onnx = _fake_chunk  # type: ignore[method-assign]
    pk._transcribe_single_window = _fake_single  # type: ignore[method-assign]

    words, segments = pk.transcribe(pcm, chunk_sec=30.0, overlap_sec=3.0, gap_fallback=_fake_fallback)
    assert len(retry_calls) == 2
    assert len(fallback_calls) == 1
    assert [w.text for w in words] == ["Start.", "Recovered", "by", "retry.", "Middle.", "Fallback", "words.", "End."]
    assert len(segments) >= 3


def test_parakeet_recover_speech_gaps_dedups_boundary_and_respects_env(monkeypatch) -> None:
    sr = 16000
    t = np.arange(sr * 15, dtype=np.float32) / sr
    pcm = 0.10 * np.sin(2 * np.pi * 300.0 * t)

    pk = ParakeetTranscriber()
    pk._model = object()
    pk._runtime = "onnx"

    def _fake_chunk(chunk: np.ndarray, chunk_start_s: float) -> list[WordDto]:
        return [
            WordDto(start=0.5, end=1.0, text="Sponsor."),
            WordDto(start=12.0, end=12.5, text="Next."),
        ]

    # Retry re-emits "sponsor" at (0.7, 1.32) -> midpoint 1.01 >= 1.0, plus "Next" at (11.7, 12.28) -> midpoint 11.99 <= 12.0
    def _fake_single(chunk: np.ndarray, chunk_start_s: float) -> list[WordDto]:
        return [
            WordDto(start=0.7, end=1.32, text="sponsor"),
            WordDto(start=5.0, end=5.5, text=" Missing"),
            WordDto(start=11.7, end=12.28, text=" next"),
        ]

    pk._transcribe_chunk_onnx = _fake_chunk  # type: ignore[method-assign]
    pk._transcribe_single_window = _fake_single  # type: ignore[method-assign]

    words, _ = pk.transcribe(pcm, chunk_sec=30.0, overlap_sec=3.0)
    assert [w.text for w in words] == ["Sponsor.", "Missing", "Next."]

    monkeypatch.setenv("HUSHCAST_PARAKEET_GAPFILL", "0")
    words_off, _ = pk.transcribe(pcm, chunk_sec=30.0, overlap_sec=3.0)
    assert [w.text for w in words_off] == ["Sponsor.", "Next."]

