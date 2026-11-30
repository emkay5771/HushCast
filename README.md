# HushPod

[![Website](https://img.shields.io/badge/website-hushpod.app-0f6b63?style=for-the-badge)](https://hushpod.app) ![License](https://img.shields.io/github/license/emkay5771/HushCast?style=for-the-badge) ![GitHub release (latest by date)](https://img.shields.io/github/v/release/emkay5771/HushCast?style=for-the-badge)

**HushPod** is a privacy-first, open-source podcast app for **Android** that automatically mutes or removes unwanted words and skips sponsor reads—using AI that runs **right on your phone**, on your **home Mac/PC**, or on your own **free-tier cloud GPU**.

> [!NOTE]
> **First-time setup on your phone:** On first launch, HushPod's built-in setup wizard guides you through choosing On-Device AI (with a one-time ~455 MB Wi-Fi download) or pairing a Desktop/Cloud Companion Worker, picking content filter presets, and adding starter shows.

---

## 🌟 Why HushPod?

### 🔇 Mute, Duck, Bleep, or Snip Out Any Word
- **Five ways to handle matched words**:
  - **Hard Silence**: Cleanly mutes the word with smooth fade ramps.
  - **Volume Duck**: Lowers volume to 10% during the word.
  - **Micro-Skip**: Seamlessly splices the word out so you never hear a pause.
  - **Bleep**: Plays a classic censor tone.
  - **Custom Sound Effect**: Pick any audio file on your phone to play instead.
- **Built-in filters & custom rules**: **Profanity** (**Light** / **Standard** / **Strict** levels, with per-podcast overrides), **Explicit Content**, and **Religious Exclamations** filters, plus your own custom words and regex rules. Smart matching catches compounds, words inside longer words, plurals, hyphenated forms, and asterisk-masked words (`f***`, `s**t`) while leaving similar everyday words and names alone.

### 📑 Auto-Generated Chapters, Transcripts & Summaries
- **Jump straight to the topics you care about**: HushPod automatically breaks episodes into timestamped **Chapters**—even for podcasts that don't include chapters in their feed—right on your phone (using embedding topic-shift boundaries + TF-IDF titles) or with natural LLM-written titles when paired with a Desktop or Cloud Worker.
- **Speaker-labeled transcripts & summaries**: Follow along with live-highlighted transcripts, and when paired with a Desktop or Cloud Worker, unlock speaker labels (`Speaker 1`, `Speaker 2`, …), AI-generated episode summaries, and search across analyzed episodes by meaning.

### ⏭️ Skip Sponsor Reads Automatically—With a Safety Net
- **Hands-free ad skipping**: HushPod detects host-read ads and sponsor segments and jumps right past them.
- **One-tap Undo & indicator chime**: Optionally play a subtle chime when a sponsor is skipped, and tap **Undo** in the player if you ever want to hear a segment back.
- **See what's coming**: Detected sponsor spans and muted words appear directly on the player scrubber and miniplayer progress bar, and collapse into neat pills in the transcript view.

### 🎧 A Fast, Tactile Podcast Player
- **Pocket Casts-style controls**: Compact floating miniplayer with queue count and blocked-content markers, plus a full-screen player with **Player**, **Transcript**, **Chapters**, and **Notes** tabs.
- **Effortless queue & episode management**: Swipe up for **Up Next** (with swipe-to-remove **Undo**), half-swipe episodes for quick actions, full-swipe for your primary action, or long-press to bulk-manage episodes.
- **Playback polish**: Speed stepper & presets (`0.5x`–`3.0x`) with live speed shown in Android's media notification, **Trim Silence**, **Volume Boost**, **speed- & skip-adjusted remaining time** (e.g., `-24:10 (-16:07)`), and a **10-second fade-out Sleep Timer**.
- **Podcasting 2.0 support**: Trailers (`podcast:trailer`), standalone soundbite previews (`podcast:soundbite`), seasons & serial show ordering, hosts/guests (`podcast:person`), funding links, RSS chapters/transcripts, and `podcast:socialInteract` comments.
- **Adaptive Material 3 Expressive UI**: Artwork-adaptive **Material You** colors, smooth progressive-blurred podcast headers, predictive back gestures, customizable player action buttons, and **Android 16 promoted Live Activity** progress notifications with a 4-phase color-coded bar and live ETA.
- **Bring your library with you**: Search via **Podcast Index** and **Apple Podcasts**, import `.opml` files (including folders) from Pocket Casts or other apps, start streaming immediately while downloading (with a seamless local-file swap that preserves sleep timers and DAI sync), sync via **gpodder.net** / **Nextcloud**, and listen in the car with **Android Auto**.

---

## ⚡ Choosing a Processing Method (Practical Comparison)

HushPod can analyze episodes in three ways. Switch anytime in **Settings → HushPod** (under **Automatic downloads**, pick **Auto** to prefer your paired worker and fall back to your phone, **On-device** to always use your phone, or **Skip** to download audio without analyzing).

| What matters to you | 📱 On-Device (Phone Only) | 🖥️ Desktop Worker (Your Mac / PC) | ☁️ Cloud Worker (Modal) |
| :--- | :--- | :--- | :--- |
| **Setup** | **Easiest.** Tap once in Settings to download ~455 MB of models. No computer or account needed. | **Moderate.** Run a small background app on your Mac or PC and scan a QR code. | **Most setup.** Requires a free Modal account and a one-time terminal deploy, then scan a QR code. |
| **Speed** | **Slowest** (~several minutes per hour of audio on phone CPU, accelerated with ARMv8.2 `i8mm` + Flash Attention). | **Fast** (usually under a minute per episode on Apple Silicon or a desktop GPU). | **Fastest** (`~75–96×` real-time — ~50–73s for a 70–95m episode on a warm L4/A10G GPU; ~30–40s cold start if idle). |
| **Phone battery & heat** | **Uses noticeable battery** and warms the phone during analysis (best left for overnight charging). | **Zero battery impact** on your phone—your computer does all the work. | **Zero battery impact** on your phone—the cloud GPU does all the work. |
| **Word & ad accuracy** | **Good** for everyday English podcasts and sponsor skipping. | **Better / Best** (supports larger speech models, forced word alignment, and fewer missed words or cutoffs). | **Best** (multilingual `Parakeet TDT 0.6B v3` + `MMS_FA` word alignment & CTC profanity recovery + neural speaker diarization). |
| **Extra AI perks** | Word muting, ad skipping, searchable transcript, and **auto-generated chapters** (topic-shift boundaries + TF-IDF titles). | Adds **LLM-titled chapters**, **multi-speaker labels**, **episode summaries**, and **search by meaning**. | Adds **LLM-titled chapters**, **neural multi-speaker labels** (up to 10 speakers), **episode summaries**, and **search by meaning**. |
| **Offline & privacy** | **100% private & offline.** Audio never leaves your phone. | **100% private on your home network.** Works over Wi-Fi without external cloud servers. | **Private to your own Modal account**, but requires internet and sends episode URLs to your Modal server. |
| **Cost** | **Free.** | **Free** (uses your own computer). | **Free tier friendly** (`~$0.012–$0.016`/episode warm on L4; scales to zero after 30s idle — ~1,000–2,500 episodes/month within Modal's ~$30/month free credit). |

---

## 🧠 How the AI Engine Works (Technical Overview)

Under the hood, HushPod runs a staged pipeline so even mid-range phones stay within safe memory limits while cloud/desktop workers maximize GPU overlap:

1. **Speech-to-Text & Word Alignment**
   - **Fast-path transcripts**: If a podcast provides Podcasting 2.0 JSON, SRT, or VTT transcripts, HushPod runs a 30-second audio spot-check to verify timing before skipping full transcription.
   - **On-device fallback**: Otherwise, `whisper.cpp` (with ARMv8.2 `i8mm` acceleration, DTW word-level timestamps) and Silero VAD transcribe the audio into exact word start/end milliseconds.
   - **Real-time audio DSP**: During playback, a custom Media3 `AudioProcessor` applies 8ms cosine fade ramps (for Hard Silence / Duck / Bleep) or 12ms cosine crossfades (for Sample-Drop Micro-Skip) directly to the PCM audio stream.

2. **Ad & Sponsor Detection + On-Device Chapters**
   - Once transcription finishes, Whisper is unloaded from RAM before loading `Qwen3-Embedding-0.6B` (`llama.cpp` with Flash Attention) + `ad_tagger.onnx` sequentially. This detects host-read sponsor boundaries without spiking peak memory.
   - Reusing those same sentence embeddings in memory (with zero extra model downloads), HushPod detects topic-shift chapter boundaries on non-ad segments and generates TF-IDF chapter titles in ~65–110 ms.

3. **Desktop / Cloud Companion Worker (`desktop-worker`)**
   - **Zero-Drift DAI Sync**: Dynamic Ad Insertion (DAI) shifts timestamps between downloads. To prevent drift, the worker downloads the episode first, runs the full ML pipeline, and serves **both the exact audio bytes and the analysis bundle** keyed by `fileSha256` to your phone (with parallel early audio pull while ML runs).
   - **High-Speed Multilingual ASR & Word Alignment**: On Modal CUDA (`L4` / `A10G`, 24 GB `bf16`), the worker runs native NVIDIA NeMo **`parakeet-tdt-0.6b-v3`** (25 languages, catching non-English geo-served DAI ads) with token-overlap chunk stitching, followed by **`MMS_FA` (`fp16`)** full-episode forced word alignment (so custom on-device bleep words stay exact) and zero-cost **CTC acoustic profanity recovery** (`~99.4%` parity with Whisper on crosstalk, zero benign false positives). Desktop/CPU/Metal workers support `parakeet-mlx`, `onnx-asr`, `faster-whisper`, and `whisper.cpp`.
   - **Neural Multi-Speaker Diarization**: **`WeSpeaker ResNet34-LM`** (CUDA ONNX) + $O(N^2)$ `scipy` UPGMA clustering separates up to 10 speakers (hosts, guests, and ad voiceovers) in the synced transcript, with CPU Kaldi fbank extraction overlapped against GPU segment embedding.
   - **Hardened Ad Detection & Grounded Chapters/Summaries**: Overlapped 24 kHz audio frame extraction + `Qwen3-Embedding-0.6B` + `ad_tagger.onnx` + cross-episode audio fingerprinting feed editorial-safe word-gap boundary snapping, back-to-back sponsor bridging, and post-fingerprint runaway-skip circuit breakers. Embedding topic-shift boundaries lock chapters to exact timestamps, titled and summarized by **`Qwen2.5-3B-Instruct-Q4_K_M.gguf`** (or TF-IDF fallback).
   - **Discovery & Search**: Advertises `_hushcast._tcp.local.` over Bonjour/mDNS, prints a scannable `hushcast://pair?...` QR code, supports **Refresh on Desktop / Cloud** (`force=true`), cache cleanup (`--clear-cache` / `--clear-audio-cache` / `DELETE /v1/cache`), and semantic transcript search via `POST /v1/search`.

---

## 📦 Installation

### Android App
1. Go to the [**Releases**](https://github.com/emkay5771/HushCast/releases) page on GitHub.
2. Download the latest `HushPod-*.apk` on your Android phone (`arm64-v8a`, **Android 14+ / API 34+**).
3. Open the downloaded file and allow **Install unknown apps** if prompted.
4. Open **HushPod → Settings → HushPod** to download the on-device AI models or pair your Desktop/Cloud Companion Worker.

#### Android Auto
Android Auto only shows media apps installed from the Play Store, unless you allow others. Because HushPod is installed from GitHub (or Obtainium), turn this on once:
1. On your phone, open **Android Auto settings** (Settings → Connected devices → Connection preferences → Android Auto).
2. Scroll to **Version** and tap it 10 times, then confirm to turn on **developer mode**.
3. Open the **⋮** menu → **Developer settings** and turn on **Unknown sources**.
4. Reconnect to your car. HushPod appears in the car's app launcher.

### Desktop / Cloud Companion Worker (Optional)
See [`desktop-worker/README.md`](desktop-worker/README.md) for macOS Apple Silicon Metal setup, cache CLI flags, and Modal serverless GPU deployment.

---

## 🛠️ Building from Source

Requires **JDK 17+** and **Android SDK 37** (`platforms;android-37.0`, `build-tools;37.0.0`, `ndk;27.2.12479018`, `cmake;3.22.1`).

1. Clone the repository:
   ```bash
   git clone https://github.com/emkay5771/HushPod.git
   cd HushPod
   ```
2. Create a `local.properties` file in the project root (already gitignored) with your Android SDK path and optional [Podcast Index](https://api.podcastindex.org/) API credentials:
   ```properties
   sdk.dir=/path/to/Android/Sdk
   PODCAST_INDEX_API_KEY=your_key_here
   PODCAST_INDEX_API_SECRET=your_secret_here
   ```
3. Run unit tests and build the debug APK:
   ```bash
   ./gradlew :core:automute-engine:testDebugUnitTest :app:testFossDebugUnitTest :app:assembleFossDebug
   ```
   The APK will be generated at `app/build/outputs/apk/foss/debug/app-foss-debug.apk` (or use `:app:assemblePlayDebug` for the Google Play flavor).

---

## 🙏 Attribution & License

- Incorporates ideas and capabilities from [**podium**](https://github.com/aimok04/podium), [**AntennaPod**](https://github.com/AntennaPod/AntennaPod), [**podcast-ad-tagger**](https://github.com/Q726kbXuN/podcast-ad-tagger), [**NVIDIA NeMo / Parakeet TDT**](https://github.com/NVIDIA/NeMo), [**WeSpeaker**](https://github.com/wenet-e2e/wespeaker), [**whisper.cpp**](https://github.com/ggml-org/whisper.cpp), and [**llama.cpp**](https://github.com/ggml-org/llama.cpp)

Licensed under the [**GNU General Public License v3.0 or later**](/LICENSE).

---

## 📸 Screenshots

<p align="center">
  <img src="images/screenshots/01.png" width="210" alt="Home & Miniplayer" />
  <img src="images/screenshots/02.png" width="210" alt="Full-Screen Player" />
  <img src="images/screenshots/06.png" width="210" alt="HushPod Controls" />
  <br />
  <img src="images/screenshots/03.png" width="210" alt="Transcript with Collapsed Sponsor Pill" />
  <img src="images/screenshots/04.png" width="210" alt="Transcript with Muted Words" />
  <img src="images/screenshots/05.png" width="210" alt="Auto-Generated Chapters" />
</p>
