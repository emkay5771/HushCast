"""
Clean-up for faster-whisper's batched output (independent <=30 s windows).

- `build_initial_prompt`: a short, punctuated prompt applied to every window so the model keeps
  casing and punctuation.
- `strip_prompt_leak`: drops a window that just repeats the prompt (near-silent audio).
- `repair_hard_cuts`: re-decodes the audio around windows that were cut mid-speech, restoring the
  word lost on the cut and the false period Whisper adds at a window's end.

Pure Python: no ML imports, so tests can pass a fake decoder.
"""

from __future__ import annotations

import difflib
import logging
import re
import threading
import time
from typing import Callable, Optional, Sequence

from .ad_tagger import _ABBREVIATIONS
from .models import WordDto

logger = logging.getLogger("hushcast_worker.transcript_repair")

PROMPT_SENTENCE = "Hello, and welcome back to the show."
_MAX_PODCAST_TITLE_CHARS = 80
_MAX_EPISODE_TITLE_CHARS = 120

HARD_CUT_MAX_GAP_S = 0.12
MID_SENTENCE_CUT_MAX_GAP_S = 0.80
REPAIR_WINDOW_S = 10.0
REPAIR_RADIUS_S = 2.0
REPAIR_PROMPT_WORDS = 30
# Two decodes of the same word rarely disagree on its midpoint by more than this.
_SEAM_MATCH_S = 1.0

# decode_window_fn(window_start_s, window_end_s, prompt) -> words with times relative to window_start_s
DecodeWindowFn = Callable[[float, float, str], Sequence[WordDto]]

_CONTROL_RE = re.compile(r"[\x00-\x1f\x7f]")
_WS_RE = re.compile(r"\s+")
_NON_ALNUM_RE = re.compile(r"[\W_]+", re.UNICODE)


def _norm(text: str) -> str:
    return _NON_ALNUM_RE.sub("", text.lower())


def _mid(w: WordDto) -> float:
    return 0.5 * (float(w.start) + float(w.end))


def _clean_title(raw: Optional[str], max_chars: int) -> str:
    if not raw:
        return ""
    t = _WS_RE.sub(" ", _CONTROL_RE.sub(" ", str(raw))).strip()
    if len(t) > max_chars:
        cut = t[:max_chars]
        space = cut.rfind(" ")
        t = cut[:space] if space >= max_chars // 2 else cut
    return t.rstrip(" :;,-–—|/").strip()


def build_initial_prompt(
    podcast_title: Optional[str],
    episode_title: Optional[str],
    language: Optional[str] = "en",
) -> Optional[str]:
    """
    `"{podcast}: {episode}. Hello, and welcome back to the show."` with titles cleaned and
    truncated (well under Whisper's 224-token prompt limit). The English sentence is only added
    for English; other languages get the titles alone (or no prompt).
    """
    podcast = _clean_title(podcast_title, _MAX_PODCAST_TITLE_CHARS)
    episode = _clean_title(episode_title, _MAX_EPISODE_TITLE_CHARS)
    if podcast and episode and episode.lower().startswith(podcast.lower()):
        podcast = ""
    head = f"{podcast}: {episode}" if (podcast and episode) else (podcast or episode)
    if head and head[-1] not in ".?!":
        head += "."
    lang = (language or "en").strip().lower()
    if lang.startswith("en"):
        return f"{head} {PROMPT_SENTENCE}" if head else PROMPT_SENTENCE
    return head or None


def _leading_match_count(words: Sequence[WordDto], target: str) -> int:
    """Number of leading words whose letters/digits spell exactly `target` (0 if none)."""
    goal = _norm(target)
    if not goal:
        return 0
    acc = ""
    for i, w in enumerate(words):
        acc += _norm(w.text)
        if acc == goal:
            return i + 1
        if not goal.startswith(acc):
            return 0
    return 0


def strip_prompt_leak(words: Sequence[WordDto], prompt: Optional[str]) -> tuple[list[WordDto], int]:
    """
    Drops the leading words of one decoded window when they repeat the prompt (the whole prompt,
    or its closing sentence). Returns (kept words, number dropped).
    """
    if not prompt or not words:
        return list(words), 0
    candidates = [prompt]
    if PROMPT_SENTENCE in prompt and prompt.strip() != PROMPT_SENTENCE:
        candidates.append(PROMPT_SENTENCE)
    for cand in candidates:
        n = _leading_match_count(words, cand)
        if n:
            return list(words[n:]), n
    return list(words), 0


def find_hard_cuts(
    segments_words: Sequence[Sequence[WordDto]],
    max_gap_s: float = HARD_CUT_MAX_GAP_S,
    mid_sentence_max_gap_s: float = MID_SENTENCE_CUT_MAX_GAP_S,
) -> list[float]:
    """
    Times of window boundaries with (almost) no gap between the words on either side, or a
    short gap (< mid_sentence_max_gap_s) where the previous window ended mid-sentence.
    """
    groups = [g for g in segments_words if g]
    cuts: list[float] = []
    for prev, nxt in zip(groups, groups[1:]):
        a = float(prev[-1].end)
        b = float(nxt[0].start)
        gap = b - a
        if gap < max_gap_s:
            cuts.append(0.5 * (a + b))
        elif gap < mid_sentence_max_gap_s:
            last_txt = prev[-1].text.strip()
            ends_sentence = last_txt.endswith((".", "?", "!", "…"))
            if not ends_sentence or _strip_cut_period(prev[-1].text, nxt[0].text) is not None:
                cuts.append(0.5 * (a + b))
    return cuts


def _strip_cut_period(left_text: str, right_text: str) -> Optional[str]:
    """New text for the word before a cut when its period is Whisper's window-end artifact."""
    core = left_text.strip()
    if not core.endswith(".") or core.endswith(".."):
        return None
    body = core[:-1]
    if not body or "." in body or core.lower() in _ABBREVIATIONS:
        return None  # initialisms ("U.S."), abbreviations ("Dr.")
    nxt = right_text.strip()
    if not nxt or not nxt[0].islower():
        return None
    return left_text.rstrip()[:-1]


def _same_word(a: Optional[WordDto], b: Optional[WordDto]) -> bool:
    if a is None or b is None:
        return False
    na = _norm(a.text)
    return bool(na) and na == _norm(b.text) and abs(_mid(a) - _mid(b)) <= _SEAM_MATCH_S


def repair_hard_cuts(
    segments_words: Sequence[Sequence[WordDto]],
    decode_window_fn: DecodeWindowFn,
    *,
    max_gap_s: float = HARD_CUT_MAX_GAP_S,
    window_s: float = REPAIR_WINDOW_S,
    radius_s: float = REPAIR_RADIUS_S,
    prompt_words: int = REPAIR_PROMPT_WORDS,
    audio_duration_s: Optional[float] = None,
    cancel_event: Optional[threading.Event] = None,
) -> tuple[list[WordDto], int]:
    """
    Flattens per-window word lists and repairs every hard cut (consecutive windows with a gap
    under `max_gap_s`):

    1. Re-decode `window_s` of audio centred on the cut with `decode_window_fn`, prompted with the
       last `prompt_words` words before the window. Decoded times are relative to the window
       start and are shifted to episode time here.
    2. Replace the original words whose midpoints are within `radius_s` of the cut with the
       decoded words whose midpoints are in the same span (only when the decoder returned words
       there and the count is plausible). The span edges are reconciled so a word whose two
       timings straddle an edge is neither doubled nor lost.
    3. If the word before the cut ends with a plain "." and the word after starts lowercase,
       strip that period.

    Returns (flat word list, number of cuts whose words were replaced). The input is not mutated.
    """
    t_rep = time.monotonic()
    flat: list[WordDto] = [w.model_copy() for g in segments_words for w in g]
    cuts = find_hard_cuts(segments_words, max_gap_s=max_gap_s)
    n_replaced = 0
    n_text_changed = 0
    n_words_changed = 0
    n_periods = 0
    n_failed = 0
    half = 0.5 * window_s

    for t in cuts:
        if cancel_event is not None and cancel_event.is_set():
            raise RuntimeError("Job cancelled")
        win_start = max(0.0, t - half)
        win_end = t + half
        if audio_duration_s is not None and audio_duration_s > 0:
            win_end = min(win_end, float(audio_duration_s))
        lo, hi = t - radius_s, t + radius_s

        decoded: list[WordDto] = []
        if win_end - win_start >= 1.0:
            prior = [w.text.strip() for w in flat if float(w.end) <= win_start + 1e-6]
            prompt = " ".join(prior[-prompt_words:]) if prompt_words > 0 else ""
            try:
                raw = decode_window_fn(win_start, win_end, prompt) or []
                for d in raw:
                    if not str(d.text).strip():
                        continue
                    ds = round(win_start + float(d.start), 3)
                    de = round(win_start + max(float(d.end), float(d.start) + 0.01), 3)
                    decoded.append(WordDto(start=ds, end=de, text=str(d.text)))
            except Exception:
                if cancel_event is not None and cancel_event.is_set():
                    raise RuntimeError("Job cancelled")
                n_failed += 1
                logger.debug("Hard-cut re-decode at %.2fs failed", t, exc_info=True)
                decoded = []

        i0 = next((i for i, w in enumerate(flat) if _mid(w) >= lo), len(flat))
        i1 = next((i for i in range(i0, len(flat)) if _mid(flat[i]) > hi), len(flat))
        j0 = next((j for j, d in enumerate(decoded) if _mid(d) >= lo), len(decoded))
        j1 = next((j for j in range(j0, len(decoded)) if _mid(decoded[j]) > hi), len(decoded))
        removed = flat[i0:i1]
        insert = decoded[j0:j1]

        if insert:
            # Left edge: drop leading words already kept before i0, or pull in up to 4 words
            # that drifted just before lo in the re-decode.
            max_seam = 4
            if i0 > 0:
                dropped_left = False
                for k in range(min(max_seam, len(insert), i0), 0, -1):
                    if all(_same_word(insert[m], flat[i0 - k + m]) for m in range(k)):
                        insert = insert[k:]
                        dropped_left = True
                        break
                if not dropped_left and removed and j0 > 0 and not _same_word(insert[0], removed[0]):
                    for k in range(1, min(max_seam, j0) + 1):
                        cand = decoded[j0 - k]
                        if _same_word(cand, flat[i0 - 1]):
                            break
                        if _same_word(cand, removed[0]):
                            insert = decoded[j0 - k : j0] + insert
                            break

            # Right edge, mirrored.
            if insert and i1 < len(flat):
                dropped_right = False
                for k in range(min(max_seam, len(insert), len(flat) - i1), 0, -1):
                    if all(_same_word(insert[-k + m], flat[i1 + m]) for m in range(k)):
                        insert = insert[:-k]
                        dropped_right = True
                        break
                if not dropped_right and insert and removed and j1 < len(decoded) and not _same_word(insert[-1], removed[-1]):
                    for k in range(min(max_seam, len(decoded) - j1)):
                        cand = decoded[j1 + k]
                        if _same_word(cand, flat[i1]):
                            break
                        if _same_word(cand, removed[-1]):
                            insert = insert + decoded[j1 : j1 + k + 1]
                            break

        # Plausibility: a re-decode that dropped words or looped is worse than the original.
        if insert and len(insert) >= len(removed) and len(insert) <= 2 * len(removed) + 4:
            old_tokens = [_norm(w.text) for w in removed]
            new_tokens = [_norm(w.text) for w in insert]
            if old_tokens != new_tokens:
                n_text_changed += 1
                sm = difflib.SequenceMatcher(None, old_tokens, new_tokens)
                for tag, a0, a1, b0, b1 in sm.get_opcodes():
                    if tag != "equal":
                        n_words_changed += max(a1 - a0, b1 - b0)
            flat[i0:i1] = insert
            n_replaced += 1

        b = next((i for i, w in enumerate(flat) if _mid(w) >= t), len(flat))
        if 0 < b < len(flat):
            new_text = _strip_cut_period(flat[b - 1].text, flat[b].text)
            if new_text is not None:
                flat[b - 1] = WordDto(start=flat[b - 1].start, end=flat[b - 1].end, text=new_text)
                n_periods += 1

    logger.info(
        "Hard-cut repair: %d cut(s) found, %d replaced (%d with text changes, %d word(s) changed), %d boundary period(s) removed, %d decode failure(s) in %.2fs",
        len(cuts),
        n_replaced,
        n_text_changed,
        n_words_changed,
        n_periods,
        n_failed,
        time.monotonic() - t_rep,
    )
    return flat, n_replaced


# ---------------------------------------------------------------------------------------------
# Targeted second-pass profanity recovery for fast ASR models (e.g. Parakeet TDT):
# Detects active-speech gaps where a crosstalk word was dropped AND low-MMS_FA-score words
# that are phonetic confusables of profanity (e.g. "fuck" -> "fox"), then runs a tiny 2-3s
# second-pass decode (e.g. faster-whisper) on ONLY those suspect windows and splices in any
# recovered profanity words.
# ---------------------------------------------------------------------------------------------

_PROFANITY_RE = re.compile(
    r"^(?:fuck\w*|motherfuck\w*|shit\w*|bullshit\w*|bitch\w*|asshole\w*|bastard\w*|"
    r"cunt\w*|dick\w*|piss\w*|damn\w*|goddamn\w*|hell|crap\w*)$",
    re.IGNORECASE,
)

_CENSORED_RE = re.compile(r"^[a-z]{1,2}\*{2,}[a-z]*$", re.IGNORECASE)

_PROFANITY_LEADINS: frozenset[str] = frozenset({
    "the", "a", "oh", "holy", "full", "piece", "of", "so", "no", "what",
    "this", "that", "my", "your", "some", "bull", "dumb", "jack", "bat",
    "horse", "dip", "cluster", "dog", "give", "dont", "don't", "no",
})

_CONFUSABLE_WORDS: frozenset[str] = frozenset({
    "fox", "fork", "fudge", "funk", "duck", "ducking", "tucking", "trucking",
    "sucking", "buck", "bucking", "pluck", "plucking", "freaking", "fricking",
    "ship", "sheet", "shoot", "shut", "shuck", "shed", "sit", "sitting",
    "beach", "pitch", "stitch", "witch", "rich", "ditch", "bass", "ash",
    "dam", "dame", "heck", "hail", "heal", "held", "cram", "crab", "scrap",
    "peace", "peas", "deck", "dig", "digs", "dick's",
})


def _is_profanity_token(text: str) -> bool:
    norm = re.sub(r"[^a-z']", "", text.lower())
    if not norm or norm == "he'll":
        return False
    return bool(_PROFANITY_RE.match(norm))


def find_profanity_suspect_windows(
    pcm_16k,
    words: Sequence[WordDto],
    *,
    word_scores: Optional[Sequence[float]] = None,
    max_windows: int = 24,
    pad_s: float = 0.65,
    sr: int = 16000,
) -> list[tuple[float, float, str]]:
    """Finds up to `max_windows` (start_s, end_s, reason) windows likely to contain a missed swear word."""
    import numpy as np

    if len(words) < 2 or len(pcm_16k) < sr // 2:
        return []
    dur_s = len(pcm_16k) / float(sr)
    candidates: list[tuple[float, float, float, str]] = []  # (priority, center_start, center_end, kind)

    # Type A: active-speech gaps between consecutive words where a word may have been dropped
    for i in range(len(words) - 1):
        g0 = float(words[i].end)
        g1 = float(words[i + 1].start)
        gap = g1 - g0
        if gap < 0.25 or gap > 2.5:
            continue
        i0 = max(0, int((g0 + 0.04) * sr))
        i1 = min(len(pcm_16k), int((g1 - 0.04) * sr))
        if i1 - i0 < sr // 10:
            continue
        seg = pcm_16k[i0:i1]
        rms = float(np.sqrt(np.mean(seg * seg)))
        if rms < 0.022:
            continue
        prev_tok = re.sub(r"[^a-z']", "", words[i].text.lower())
        boost = 2.0 if prev_tok in _PROFANITY_LEADINS else 1.0
        # Only take non-leadin gaps if they are clear speech (>= 0.35s, strong RMS)
        if boost == 1.0 and (gap < 0.35 or rms < 0.035):
            continue
        candidates.append((rms * boost, g0, g1, "gap"))

    # Type B: low-MMS_FA-score phonetic confusables or censored/starred tokens
    for i, w in enumerate(words):
        raw = w.text.strip()
        if _CENSORED_RE.match(raw):
            candidates.append((10.0, float(w.start), float(w.end), "censored"))
            continue
        if word_scores is not None and i < len(word_scores):
            sc = float(word_scores[i])
            if 0.0 <= sc < 0.45:
                norm = re.sub(r"[^a-z']", "", raw.lower())
                if norm in _CONFUSABLE_WORDS:
                    candidates.append((5.0 * (1.0 - sc), float(w.start), float(w.end), "low_score"))

    if not candidates:
        return []

    # Sort by priority descending, merge nearby windows, and cap at max_windows
    candidates.sort(key=lambda x: x[0], reverse=True)
    selected: list[tuple[float, float, str]] = []
    for _, c0, c1, kind in candidates:
        w0 = max(0.0, c0 - pad_s)
        w1 = min(dur_s, c1 + pad_s)
        if any(not (w1 < s0 or w0 > s1) for s0, s1, _ in selected):
            continue
        selected.append((round(w0, 3), round(w1, 3), kind))
        if len(selected) >= max_windows:
            break

    selected.sort(key=lambda x: x[0])
    return selected


def recover_missed_profanity(
    pcm_16k,
    words: list[WordDto],
    clip_transcriber: Callable[[float, float], list[WordDto]],
    *,
    word_scores: Optional[Sequence[float]] = None,
    max_windows: int = 24,
) -> int:
    """Runs `clip_transcriber` on suspect windows and splices in any missed profanity words in place.

    Only inserts or replaces profanity tokens; normal editorial words are left untouched.
    Returns the number of profanity words recovered.
    """
    t0 = time.monotonic()
    windows = find_profanity_suspect_windows(
        pcm_16k,
        words,
        word_scores=word_scores,
        max_windows=max_windows,
    )
    if not windows:
        return 0

    recovered = 0
    additions: list[WordDto] = []
    replaced_indices: dict[int, WordDto] = {}

    for w0, w1, kind in windows:
        try:
            clip_words = clip_transcriber(w0, w1)
        except Exception:
            logger.debug("Profanity verify clip %.2f-%.2f failed", w0, w1, exc_info=True)
            continue
        for cw in clip_words:
            if not _is_profanity_token(cw.text):
                continue
            mid = 0.5 * (float(cw.start) + float(cw.end))
            # Skip if a profanity word is already present nearby
            if any(
                _is_profanity_token(ew.text) and abs(0.5 * (ew.start + ew.end) - mid) <= 0.45
                for ew in words
            ):
                continue
            # Check if this overlaps a low-score confusable/censored word to replace in place
            match_idx: Optional[int] = None
            for idx, ew in enumerate(words):
                ew_mid = 0.5 * (float(ew.start) + float(ew.end))
                if abs(ew_mid - mid) <= 0.35:
                    raw = ew.text.strip()
                    norm = re.sub(r"[^a-z']", "", raw.lower())
                    is_low = (
                        word_scores is not None
                        and idx < len(word_scores)
                        and 0.0 <= float(word_scores[idx]) < 0.45
                    )
                    if _CENSORED_RE.match(raw) or (is_low and norm in _CONFUSABLE_WORDS):
                        match_idx = idx
                        break
            if match_idx is not None:
                replaced_indices[match_idx] = WordDto(
                    start=round(float(cw.start), 3),
                    end=round(max(float(cw.end), float(cw.start) + 0.05), 3),
                    text=cw.text.strip(),
                )
                recovered += 1
            elif kind == "gap":
                # Only insert into an actual gap (don't collide with existing confident words)
                overlaps_existing = any(
                    float(ew.start) < mid < float(ew.end)
                    for ew in words
                )
                if not overlaps_existing:
                    additions.append(
                        WordDto(
                            start=round(float(cw.start), 3),
                            end=round(max(float(cw.end), float(cw.start) + 0.05), 3),
                            text=cw.text.strip(),
                        )
                    )
                    recovered += 1

    if replaced_indices:
        for idx, new_w in replaced_indices.items():
            words[idx] = new_w
    if additions:
        words.extend(additions)
        words.sort(key=lambda w: (w.start, w.end))
        for i in range(len(words) - 1):
            if words[i + 1].start > words[i].start and words[i].end > words[i + 1].start:
                words[i].end = words[i + 1].start

    logger.info(
        "Targeted profanity verify: checked %d suspect window(s), recovered %d word(s) in %.2fs",
        len(windows),
        recovered,
        time.monotonic() - t0,
    )
    return recovered

