# VozLocal 🎙️⚡

**100% On-Device Local Speech Dictation & Audio Transcription for Android**

[![Platform](https://img.shields.io/badge/Platform-Android-green.svg?style=flat&logo=android)](https://developer.android.com)
[![Language](https://img.shields.io/badge/Language-Kotlin-purple.svg?style=flat&logo=kotlin)](https://kotlinlang.org)
[![UI](https://img.shields.io/badge/UI-Jetpack%20Compose-blue.svg?style=flat&logo=jetpackcompose)](https://developer.android.com/jetpack/compose)
[![Engine](https://img.shields.io/badge/Engine-whisper.cpp-orange.svg?style=flat)](https://github.com/ggerganov/whisper.cpp)
[![Cleanup](https://img.shields.io/badge/Text%20Cleanup-Local%20Rule--Based-red.svg?style=flat)](#architecture--tech-stack)
[![Privacy](https://img.shields.io/badge/Privacy-100%25%20Offline-brightgreen.svg?style=flat)](#privacy--security)
[![Privacy Policy](https://img.shields.io/badge/Privacy%20Policy-Read%20Policy-blue.svg?style=flat)](PRIVACY_POLICY.md)

**VozLocal** is a privacy-first Android application for on-device speech-to-text dictation and audio file transcription. It runs using quantized OpenAI Whisper GGUF/bin models via `whisper.cpp` and local rule-based text cleanup — **no cloud APIs, no telemetry, no third-party SDKs that phone home**. Network access is used only to download model files. A global floating accessibility overlay lets you dictate into any app on the device.

---

## Optional CPU calibration

In **Settings → Advanced engine**, choose **Choose audio and calibrate CPU**.
Use a 3–30 second speech file representative of your dictation, keep the app open,
disable battery saver, and let the phone cool first. Audio stays on-device and is
not added to transcription history. Calibration tests up to six thread counts,
three times each, with a 10-minute calibration budget. You can cancel it; starting
in-app dictation or file transcription also cancels calibration.

A profile is saved only after a complete run, using the fastest median among
candidates whose transcript matches the initial result. The app reuses it only
for matching device/OS, native build/backend, model checksum, decoder settings,
and clip-length range (under 25 seconds or longer). Other requests retain the
safe default policy. This is experimental: one matching clip does not prove
accuracy across languages or guarantee a speedup. No calibration runs at startup.

See [Performance.md](Performance.md) and [GitHub Issues](https://github.com/lander16/voz-local/issues)
for measurement methodology, promotion gates, and remaining device experiments.
Benchmark infrastructure and passing unit tests must not be confused with measured
Pixel performance improvements.
The [Pixel validation guide](Pixel-Validation.md) includes reproducible isolated
tests, measured cancellation latency, thread-count results, and their limitations.

## 📱 Application Screenshots

| Live Dictate | Speech Models | Shared Audio File |
| :---: | :---: | :---: |
| <img src="docs/images/screen_dictate.png" width="280"/> | <img src="docs/images/screen_models.png" width="280"/> | <img src="docs/images/screen_shared.png" width="280"/> |

| Transcription History | Navigation Drawer | Settings Sheet |
| :---: | :---: | :---: |
| <img src="docs/images/screen_history.png" width="280"/> | <img src="docs/images/screen_drawer.png" width="280"/> | <img src="docs/images/screen_settings.png" width="280"/> |

---

## ✨ Key Features

- 🎙️ **On-Device Speech Recognition** — Quantized OpenAI Whisper models run locally on Android hardware via JNI C++ bindings (`whisper.cpp`) with OpenMP disabled (`GGML_OPENMP=OFF`) in favor of a persistent, fast-core-pinned `ggml_threadpool` (`#25`, using `cpu_capacity` topology intersected with the process's allowed cpuset). ARM64 defaults to `Automatic` (`#24`, selecting capability-checked `i8mm` / `fp16` / `dotprod` modules with automatic crash-quarantine fallback to `Compatibility`). Zero cloud APIs or external servers.
- ⚡ **Focus Warmup & Adaptive Context Decoding** — Input-focused background pre-warming keeps locally stored models hot in RAM. Live dictation uses duration-binned `audio_ctx` with fresh per-decode `whisper_state` isolation (`#23`), tightened greedy decoding caps and `no_timestamps=true` for live clips `<= 30 s` (`#22`) while keeping full-context timestamp-guided decoding for `> 30 s` clips and shared audio files, single-step bilingual `es,en` SOT language detection (`#26`), and native prompt-hallucination retry (`#28`).
- 🎈 **Global Floating Dictation Button** — Accessibility Service + `WindowManager` overlay places an elegant floating microphone button right alongside your traditional keyboard (Gboard, Samsung, SwiftKey) without replacing it. Features persistent screen positioning across reboots, smooth edge-docking animation, cursor-aware mid-sentence capitalization (`#30`), overlay attach/detach only while visible (`#32`), and tactile haptic feedback.
- 🛡️ **Protected Floating Dictation** — The optional accessibility service is not declared as an accessibility tool (`android:isAccessibilityTool="false"`, `android:notificationTimeout="100"`). A user-managed protected-app list hides the floating button in banks, password managers, and authenticators, and a one-tap **`VozLocal Bar` Quick Settings tile** plus **Settings Pause/Enable button** (`disableSelf()`, `#33`) lets you toggle the service cleanly before opening sensitive apps. Includes an in-app privacy policy and offline guarantee dialog.
- 📁 **Shared Audio File & History Export** — Receives shared voice notes/recordings via Android `SEND` intents, and provides one-tap export of your recent transcription archive to Markdown/Text via the Android Sharesheet (full-archive export without the 200-row cap is tracked in GitHub Issues).
- 🗣️ **Intelligent Spoken Punctuation** — Converts vocalized punctuation commands in Spanish and English (e.g., *"punto", "coma", "abrir/cerrar interrogación", "nueva línea", "nuevo párrafo"*) with clean forward/backward symbol attachment.
- 🧹 **Local Text Cleanup & Adaptive VAD** — Pure-Kotlin rule-based engine strips safe filler vocalizations ("um", "uh", "euh", "ähm"…), removes explicit self-correction restarts (`SelfCorrectionCleaner`, `#30`), collapses repeated tokens, and applies capitalization/punctuation across Minimal, Balanced (default), and Aggressive modes. Optional Silero VAD uses **Adaptive VAD (`Auto` / `Always` / `Off`)** (`#31`): `Auto` skips VAD on clean live clips `< 15 s` and enables it for `>= 15 s`, shared files, or noisy audio (`ambientNoiseRms >= 0.012`).
- 🎨 **Adaptive Material 3 UI & Semantic Contrast** — Full Light and Dark theme support adhering to WCAG AAA contrast guidelines, `AnimatedContent` tab transitions, dynamic audio waveform visualizer, spring-scale micro-interactions, and live transcription canvas.

---

## 🛠️ Architecture & Tech Stack

```
VozLocal System Architecture (v2)
┌──────────────────────────────────────────────────────────────────────────┐
│                  Jetpack Compose UI (MVVM, Material 3)                    │
│ ┌──────────────┐ ┌──────────────┐ ┌──────────────┐ ┌──────────────────┐  │
│ │  DictateTab  │ │  ModelsTab   │ │ SharedTab    │ │ HistoryTab /     │  │
│ │  (filters)   │ │  (paged)     │ │ (decode UI)  │ │ Dictionary/Stats │  │
│ └──────────────┘ └──────────────┘ └──────────────┘ └──────────────────┘  │
│  ↑                                                                       │
│  │  StateFlow / collectAsStateWithLifecycle                              │
│  │                                                                       │
│ ┌─────────────────────▼────────────────────────────────────────────────┐ │
│ │                       MainViewModel                                    │ │
│ │  - StateFlow<Model/History/Dictionary/Stats>                           │ │
│ │  - In-memory ring buffer for live waveform                             │ │
│ │  - downloadProgressFor(modelId): StateFlow<Float>                      │ │
│ │  - onCleared() stops only a ViewModel-owned recording session           │ │
│ └───────┬──────────────────────────────┬──────────────────────┬─────────┘ │
└─────────┼──────────────────────────────┼──────────────────────┼───────────┘
          │                              │                      │
┌─────────▼──────────┐  ┌────────────────▼──────────┐  ┌───────▼──────────────────┐
│  AudioRecorder     │  │  DictationRepository      │  │  DictationAccessibility   │
│  (process-wide     │  │  - WhisperEngine (load)   │  │  Service                  │
│   singleton,       │  │  - AudioDecoder (decode)  │  │  - Floating overlay       │
│  synchronized(this)│  │  - TextPolishEngine       │  │  - Text injection         │
│  - Room (DAO) + Prefs     │  │  - Same singleton         │
└─────────┬──────────┘  │  - postProcessText()      │  │    recorder               │
          │             └────────────┬─────────────┘  └────────────┬──────────────┘
          │                          │                              │
┌─────────▼──────────────────────────▼──────────────────────────────▼─────────┐
│                   WhisperEngine (com.whispercpp.whisper.WhisperContext)      │
│                  - Single-thread executor (JNI constraint)                   │
│                  - WhisperLib.fullTranscribeWithParams() — duration-binned   │
│                    audio_ctx, per-decode whisper_state, single-step es,en    │
│                    SOT language choice, and prompt-hallucination retry       │
│                  - Persistent fast-core-pinned ggml_threadpool (OpenMP off)  │
│                  - Explicit release() teardown on dedicated dispatcher       │
└──────────────────────────────────┬──────────────────────────────────────────┘
                                   │
┌──────────────────────────────────▼──────────────────────────────────────────┐
│                    On-Device Local Models                                    │
│   ggml-tiny / base / small / medium / large-v3-turbo.bin (q8_0 / q5_0)      │
└─────────────────────────────────────────────────────────────────────────────┘
```

### Application / Process Lifecycle

`VozLocalApp : Application` is the single source of truth for shared singletons:

| Field | Type | Notes |
|---|---|---|
| `repository` | `DictationRepository` | Lazy-initialized; owns the `WhisperEngine`, `ModelDownloader`, `AudioDecoder`, `TextPolishEngine`, and Room database. |
| `audioRecorder` | `AudioRecorder` | Process-wide singleton. Both `MainViewModel` and `DictationAccessibilityService` read this same instance; state transitions are guarded by `synchronized(this)` and the IO reader thread reads `@Volatile` fields, so the two can never open `AudioRecord` on the same mic. |
| `applicationScope` | `CoroutineScope` | `SupervisorJob() + Dispatchers.IO`. Owns the long-lived `repository.initializeModels()` call (seed default model rows, prune stale ones, refresh download state). |

`MainViewModel.onCleared()` stops only a recording session that the ViewModel actually owns. The process-wide recorder is not released by Activity destruction, so it cannot interrupt a simultaneous accessibility-overlay dictation. The repository still exposes `shutdown()` for app-level teardown of the native `WhisperContext`.

### Layered View → Service → Repository → Engine

```
Compose Screen
  └─ collectAsStateWithLifecycle() over ViewModel StateFlow
       └─ MainViewModel exposes state, mutators, and in-memory caches
            └─ DictationRepository (single orchestration layer)
                 ├─ WhisperEngine     (JNI bridge to whisper.cpp)
                 ├─ AudioDecoder      (MediaCodec + PCM resample)
                 ├─ ModelDownloader   (OkHttp + SHA-256 verify)
                 ├─ TextPolishEngine  (rule-based cleanup & Spanish accent normalization)
                 └─ Room DAOs         (model / history / dictionary / stats)
```

### Service ↔ ViewModel Coordination

`DictationAccessibilityService` does **not** re-implement recording or transcription. It:
1. Borrows the same `AudioRecorder` singleton from `VozLocalApp`.
2. Uses its own `serviceScope` for floating-overlay-only work.
3. Queries `repository.allModels.first()` and `repository.postProcessText(...)` with the persisted cleanup settings to share the canonical post-processing pipeline with the in-app ViewModel.

Floating dictation requires visible input-method UI and an eligible focused text
field. Window/focus changes re-evaluate this requirement, and protected-app
preference changes take effect immediately. The former always-visible option is
removed; its saved value cannot bypass the requirement.

---

| Layer | Technology |
|---|---|
| **Language** | Kotlin 2.2.10 & C++ (JNI, vendored whisper.cpp) |
| **UI Framework** | Jetpack Compose (Material 3, BOM 2024.09.00) |
| **Architecture** | MVVM, Kotlin Coroutines, `StateFlow`, process-scoped singletons |
| **STT Engine** | `whisper.cpp` (q8_0 / q5_1 / q5_0 GGML quantization, `Automatic` default ARM CPU backend, `GGML_OPENMP=OFF`, cpuset-pinned `ggml_threadpool`), `Moonshine` (int8), `FastConformer Spanish` (`sherpa-onnx` int8 CTC) |
| **Text Cleanup** | Pure-Kotlin cleanup (`TextPolishEngine`, `SelfCorrectionCleaner` — Minimal / Balanced / Aggressive), Adaptive Silero VAD (`Auto` / `Always` / `Off`), and FastConformer Spanish `SentenceEndRestorer` + `SpanishSpokenNumbers` ITN |
| **Persistence** | Room 2.7.0 (version 2, with stub `MIGRATION_1_2`, no destructive fallback) |
| **Audio Capture** | `AudioRecord` API (16 kHz mono PCM, `VOICE_RECOGNITION` source) |
| **Audio Decoding** | `MediaCodec` + `MediaExtractor`; drains output EOS, handles decoder PCM format changes, downmixes channels, and resamples to 16 kHz |
| **Networking** | OkHttp 4.x (model downloads only; offline thereafter) |
| **Global Overlay** | Android `AccessibilityService` + `WindowManager` (edge docking, position persistence, haptic feedback, display-cutout aware) |
| **Build** | AGP 9.3.1, R8 minify + resource shrink **enabled** for release |

---

## 📦 Supported Local Speech Models

Whisper models are downloaded on-demand from Hugging Face to app-private storage and run offline.

Moonshine options: **Moonshine Tiny Spanish** (~32.3 MB) and **Moonshine Small
Spanish** (~121.8 MB) can be downloaded and selected in Models. Their
eight-file bundles come from the official Moonshine CDN; every file is checked
against pinned size and SHA-256 before activation and loading. A selected Moonshine
instance is reused across sequential requests and released on model switch or memory
pressure. Whisper remains the default and is never automatically replaced by an
experimental model download.

**FastConformer Spanish (Experimental)** (~174 MB) is an explicit Spanish-only
option based on NVIDIA's `stt_es_fastconformer_hybrid_large_pc`, exported to ONNX by
OpenVoiceOS and distributed as an int8 CTC derivative by krut42. The model option
shows attribution and the [CC BY 4.0 license](https://creativecommons.org/licenses/by/4.0/).
It runs locally through the pinned sherpa-onnx runtime, paired with pause-RMS
sentence-end punctuation restoration (`SentenceEndRestorer`), deterministic
Spanish spoken-number inverse text normalization (`SpanishSpokenNumbers`,
respecting custom dictionary `protectedTerms`), and Smart Punctuation `¿` /
trailing-period repair (`#27`, `#20`, `#21`). Quality and sustained real-corpus
accuracy remain experimental, and it is never selected automatically.

Choose Spanish explicitly (not automatic language detection). This integration
supports complete-clip live dictation without incremental
previews, shared-file transcription or Whisper calibration. Cancelling discards the result; because the SDK has no native
abort, another request may need to wait for the background computation to finish.
No extra accessibility permissions are added.
With Smart Punctuation enabled, Moonshine and FastConformer dictation adds a final
period when output ends in a word or number while preserving any punctuation the
model already supplied, and pairs an explicit Spanish closing question mark with a
missing opening `¿`. FastConformer additionally uses token timestamps and 20 ms
inter-word frame RMS (`< 0.004`) to restore missing interior periods (`>= 100 ms`
before capitalized non-acronym words, `>= 550 ms` before lowercase non-function words)
and normalizes spoken Spanish numbers, times, dates, currencies, percentages, and
digit runs before delivery. Spoken punctuation commands remain a separate opt-in setting.

Initial [Pixel screening](docs/validation/2026-09-21-moonshine/README.md) found lower
complete-clip inference latency, but representative accuracy, sustained performance
and real-time streaming remain unverified. See
[Pixel integration checks](docs/validation/2026-09-22-moonshine-integration/README.md),
[findings](Performance.md) and [issue #11](https://github.com/lander16/voz-local/issues/11).

| Model ID | Weight File | Approx. Download | Language | Quantization | Selection Notes |
|---|---|---:|---|---|---|
| `whisper_base` *(default)* | `ggml-base-q8_0.bin` | ~78 MB | Multilingual | q8_0 | Default starting point; compare against Tiny and Small on representative audio. |
| `whisper_tiny` | `ggml-tiny-q8_0.bin` | ~42 MB | Multilingual | q8_0 | Smallest download; useful when storage or memory is constrained. |
| `whisper_base_en` | `ggml-base.en-q8_0.bin` | ~78 MB | English only | q8_0 | Not intended for Spanish or multilingual dictation. |
| `whisper_small` | `ggml-small-q8_0.bin` | ~252 MB | Multilingual | q8_0 | Larger Small checkpoint; compare with the compressed Small variant. |
| `whisper_small_q5_1` | `ggml-small-q5_1.bin` | ~175 MB | Multilingual | q5_1 | Smaller download than Small q8_0; quantization can affect output and device performance. |
| `whisper_large_v3_turbo` | `ggml-large-v3-turbo-q5_0.bin` | ~547 MB | Multilingual | q5_0 | Turbo checkpoint with substantial storage and memory demand; benchmark locally. |
| `whisper_medium` | `ggml-medium-q8_0.bin` | ~823 MB | Multilingual | q8_0 | Largest download in the catalog; benchmark sustained performance before selecting. |
| `moonshine_tiny_es` | 8-file bundle | ~32.3 MB | Spanish only | int8 | Fast and memory-efficient offline Spanish dictation. |
| `moonshine_small_es` | 8-file bundle | ~121.8 MB | Spanish only | int8 | Higher-accuracy offline Spanish dictation checkpoint. |
| `fastconformer_es_experimental` | ONNX + tokens | ~174 MB | Spanish only | int8 | Explicit experimental CTC option; quality and performance are not yet established on representative speech. |


The sizes above are approximate download sizes, not RAM estimates. VozLocal does not publish universal accuracy percentages or speed multipliers: meaningful results require a named corpus, device, native backend, thread count, thermal state, and decoding configuration.

> **Model integrity**: downloads use unique `.part` files, transport-length and model-size checks, atomic replacement, pinned SHA-256 digests, and immutable Hugging Face commit revisions (`5359861c739e955e79d9a303bcbc70fb988958b1` for Whisper models and `9ffd54a1e1ee413ddf265af9913beaf518d1639b` for Silero VAD; `#30`).

---

## ⚖️ Accuracy & Performance

For the complete measurement record, observed constraints, and prioritized
acceleration roadmap, see [Performance.md](Performance.md).

VozLocal optimizes for complete, accurate local transcription before micro-latency:

- **Multi-core CPU threading optimization** — `WhisperCpuConfig` dynamically discovers core capacities via `/sys/devices/system/cpu/cpu*/cpu_capacity` (with `/proc/cpuinfo` and `cpufreq` fallback) to classify performance/prime cores cleanly (`4E+4P+1X`, `fast_mask=0x1f0` on Tensor G3). Native execution disables OpenMP (`GGML_OPENMP=OFF`) and attaches a persistent, paused-between-decodes `ggml_threadpool` pinned via `sched_setaffinity` intersected with the process's allowed cpuset (`#25`), with unpinned `CPU_COUNT` clamping as a fallback and JVM thread override support (`-Dvozlocal.whisper.threads=N`).
- **Capability-checked ARM modules** — ARM64 defaults to `Automatic` (`#24`), using native HWCAP checks to load I8MM, FP16/dot-product, dot-product, or baseline ARMv8-A modules. A synchronous startup sentinel quarantines interrupted optimized probes back to `Compatibility` across process restarts.
- **Input-focus model warmup & GGML graph pre-warming** — `DictationAccessibilityService` warms the active model after an allowed text input gains focus. `WhisperEngine` also performs a bounded dry run to allocate graph memory and touch model/kernel pages. The improvement and thermal cost are device-dependent and must be measured rather than described as zero latency.
- **Smart `onTrimMemory` keep-alive & eviction policy** — `VozLocalApp` monitors Android system memory pressure (`ComponentCallbacks2.onTrimMemory`). Under moderate pressure, the native model remains permanently pinned in RAM; under critical system memory emergencies (`TRIM_MEMORY_COMPLETE`), idle models are gracefully unloaded to protect the accessibility service from being killed, automatically reloading and pre-warming as soon as an input field is focused.
- **Adaptive context, decoding caps & prompt guard** — Live Whisper dictation allocates a fresh per-decode `whisper_state` with duration-binned `audio_ctx` (`<= 8 s` capped at `<= 512`, `> 8 s` up to `1500` for non-`tiny` models; `#23`), `greedy.best_of = 1`, `suppress_nst = true`, capped temperature fallback (`-0.8` with `+1.0` step, `#22`), `no_timestamps = true` for `<= 30 s`, single-step `es,en` SOT candidate language choice (`#26`), and native prompt-hallucination detection with clean promptless retry (`#28`). Live clips `> 30 s` and shared audio keep full-context timestamp-guided decoding.
- **Hallucination & loop collapse post-filtering** — `HallucinationFilter` automatically detects and collapses pathological word loops ("no no no...") and multi-word phrase loops ("ustedes como ven...") before text is committed.
- **Long-file coherence** — Shared audio uses timestamps, multi-window decoding, and previous decoder context rather than treating every Whisper window as unrelated speech.
- **Measurable comparisons** — The `benchmark` package provides deterministic Unicode-aware WER/CER scoring and records model, quantization, threads, VAD, timing, real-time factor, optional memory, and thermal status. Catalog labels expose factual model attributes; measured rankings require explicit benchmark provenance.

### Pixel 8 Pro measurements

These earlier measurements are local engineering observations, not universal model rankings. They used a Pixel 8 Pro (Tensor G3), the app's Automatic ARM backend, five threads for Small, Spanish decoding, full-context live parameters, and a fixed 10-second excerpt from `app/src/test/resources/test_audio_2min.ogg`. Battery Saver was off and Android reported thermal status `NONE`.

| Model / quantization | Runs | Inference time | Real-time factor | Observed output |
|---|---:|---:|---:|---|
| Small q5_1 | 2 | 8.45 s, 8.64 s | 0.85–0.86 | Stable across both runs; omitted a short word relative to q8_0 on this excerpt. |
| Small q8_0 | 2 | 4.47 s, 4.92 s | 0.45–0.49 | Minor whitespace variation; retained the more grammatically complete phrase on this excerpt. |
| Large v3 Turbo q5_0 | 1 per thread count | 37.38 s at 6 threads | 3.74 | Much slower than either Small variant on this CPU; 5 and 4 threads were slower still. |

On this narrow workload, Small q8_0 reduced median inference latency by about **45%** relative to Small q5_1 despite its larger file. This is plausible because quantization formats exercise different ARM kernels and memory/compute tradeoffs; a smaller model file does not guarantee faster inference. The excerpt has no hand-verified reference transcript, so its output difference is evidence to expand accuracy testing, not a WER claim. The phone was at low charge during the compact paired experiment, and a preceding compatibility-backend pass showed q8_0 can trigger a slow decoder-fallback outlier. Promotion therefore requires the longer validation matrix below.

#### Pixel 8 Pro optimization validation (December 2026)

Isolated validation runs (`dev.sebastian.vozlocal.validation`, Android 17, `AUTOMATIC` -> `tier=i8mm`, `pool_mask=0xf0` / 4 pinned threads in `0-7` foreground cpuset, `thermalStatus=0`, Battery Saver off) verified [#22](https://github.com/lander16/voz-local/issues/22), [#23](https://github.com/lander16/voz-local/issues/23), [#24](https://github.com/lander16/voz-local/issues/24), [#25](https://github.com/lander16/voz-local/issues/25), [#26](https://github.com/lander16/voz-local/issues/26), and [#28](https://github.com/lander16/voz-local/issues/28) on public-domain `jfk.wav` slices (`4s`, `11s`, `35s`) using alternating BASE (`audio_ctx=0`) / OPT (dynamic `audio_ctx` + live caps) passes:

| Model / quantization | Clip (`audio_ctx`) | Optimized median | Baseline median | Speedup | Notes |
|---|---|---:|---:|---:|---|
| Small q5_1 (`ae85e4a9...`) | `jfk_4s` (`448`) | 1,906.0 ms | 6,805.4 ms | **3.57×** | Accurate output (`ok=true`); cold 4s `1,851.3 ms` after warmup |
| Small q5_1 | `jfk_11s` (`1216`) | 5,939.5 ms | 7,674.2 ms | **1.29×** | Bilingual `es,en` SOT detection took `15.8 ms` (`en`) and `13.1 ms` on 10s Spanish `speech.f32` (`es`, `5,795.2 ms` total) |
| Small q5_1 | `jfk_35s` (`0`) | 21,235.0 ms | — | — | Full multi-window `> 30s` path (`no_timestamps=false`, `ok=true`) |
| Small q8_0 (`49c8fb02...`) | `jfk_4s` (`448`) | 2,049.3 ms | 2,698.1 ms | **1.32×** | Round 2 warm `1,033.8 ms`; `i8mm` accelerates `q8_0` above `q5_1` |
| Small q8_0 | `jfk_11s` (`1216`) | 2,108.7 ms | 2,691.1 ms | **1.28×** | Stable across alternating rounds (`ok=true`) |
| Small q8_0 | `jfk_35s` (`0`) | 6,163.0 ms | — | — | ~5.7× real-time multi-window decode (`ok=true`) |

For the next controlled evaluation, use multiple clean/noisy Spanish clips and a hand-verified reference; alternate model order; record native encode/decode timing, transcript hashes, WER/CER, memory, battery temperature, and thermal state; then repeat the full ~100.65-second fixture and a 10–20-minute sustained workload. Small q8_0 is the leading Pixel candidate, while Small q5_1 remains valuable where storage/RAM are tighter or until broader accuracy and fallback-tail latency are measured (`#2`, `#29`).

---

## 🚀 Getting Started

### Prerequisites

- **Android Studio**: Ladybug (2024.2.1+) or newer
- **JDK**: Version 17+
- **Android SDK**: Minimum SDK 26 (Android 8.0 Oreo), Target SDK 36
- **NDK**: Android NDK r25c or higher for compiling the vendored `whisper.cpp` C++ JNI

### Installation & Build

```bash
git clone https://github.com/lander16/voz-local.git
cd voz-local
cp .env.example .env          # optional, only if you override build config
bash scripts/fetch_fastconformer_runtime.sh
./gradlew assembleDebug
./gradlew installDebug
```

The app's Sherpa runtime AAR is intentionally not committed. Before any Gradle
build, fetch its pinned official release artifact; the script verifies size and
SHA-256 and caches it under the ignored `fastconformer-validation/libs/` directory.

The signed-release installer runs this verification/fetch step automatically.

Release builds enable R8 minification + resource shrinking. The `proguard-rules.pro` keeps the JNI bridge, Room entities/DAOs, the `AccessibilityService`, and the Compose runtime intact. Release credentials are never stored in the repository: provide `KEYSTORE_PATH`, `STORE_PASSWORD`, `KEY_ALIAS` (optional; defaults to `upload`), and `KEY_PASSWORD` through CI or your local environment. Without them, Gradle builds an unsigned release for validation only.

### Secure signed installation on a Pixel

The macOS helper below builds and installs the production package without opening
Android Studio or placing passwords in a file, command argument, shell history, or
Git. It stores the two passwords in macOS Keychain through hidden prompts:

```bash
scripts/install-signed-release.sh --setup-keychain
```

After one-time setup, connect the Pixel through USB or wireless debugging and run:

```bash
scripts/install-signed-release.sh
```

The script runs unit tests, builds with Gradle's daemon and configuration cache
disabled, verifies the APK signature, and compares its signer SHA-256 with the
currently installed `dev.sebastian.vozlocal` package. Installation is refused if the
certificates differ, protecting the signing identity already validated with protected
apps. When no production package is installed, review the printed certificate and use
`--allow-first-install` explicitly. Use `ANDROID_SERIAL` when multiple devices are
connected; `KEYSTORE_PATH`, `KEY_ALIAS`, `ANDROID_SDK_ROOT`, and `JAVA_HOME` can be
overridden locally.

The canonical generated APK is
`app/build/outputs/apk/release/app-release.apk`. Android Studio's optional
`app/release/` export and all keystore formats are ignored. Generated artifacts are
disposable, but keep an encrypted backup of the keystore: losing it means losing the
ability to reproduce the trusted signing identity.

---

## 📱 How to Use

The primary Dictate, Shared Audio, History, and protected-app flows are localized in English and Spanish. Settings and less-frequent dialogs continue to be localized incrementally; untranslated text must not be presented as a complete localization.

### 1. Initial Permissions Setup
On first launch you'll see a 2-step setup wizard:
1. **Microphone Permission** — required for live dictation
2. **Accessibility Service** — required for the global floating overlay

A "Skip Setup & Explore App" option is provided; if you skip, a persistent banner offers to grant the missing permission later.

### 2. Live Voice Dictation
1. Open the **Dictate** tab.
2. (Optional) Pick a language (Spanish, English, **Spanish / English** (`es,en`) bilingual mode, etc.) — explicit language skips full auto-detect overhead while `es,en` uses single-step SOT candidate selection (`#26`).
3. Tap the large circular microphone to start. The pulse aura, live waveform, and timer will all light up.
4. Tap the mic (or the stop icon) to finish. The transcript is auto-saved locally and can be copied or shared from the app.

### 3. Using the Global Floating Assistant
1. Enable **VozLocal Floating Dictation** in Android's *Accessibility Settings* (you can also add the **`VozLocal Bar`** Quick Settings tile or use **Settings → Pause/Enable** for one-tap disabling via `disableSelf()`, `#33`).
2. In **Settings → Floating assistant**, add banks, password managers, authenticators, and payment apps to **Protect sensitive apps**.
3. Open a permitted app (WhatsApp, Gmail, Chrome, Notes).
4. Tap an allowed text field and open the on-screen keyboard — the floating mic attaches cleanly and detaches when hidden (`#32`).
5. Tap the floating mic to dictate; text is inserted through `ACTION_SET_TEXT` only into the original eligible field, with cursor-aware mid-sentence capitalization (`#30`). Leaving the target or dismissing the keyboard cancels the overlay session and discards ongoing capture. Use in-app dictation when no on-screen keyboard is available.

### 4. Transcribing Shared Audio Files
1. In WhatsApp, Voice Memos, or Files, tap **Share** on any audio file (`.wav`, `.mp3`, `.m4a`, `.ogg`).
2. Pick **VozLocal** — the **Shared** tab opens with the file loaded.
3. Tap **Start offline transcription**. Progress is reported through decode → model-load → inference → post-process stages.

### 5. Managing Models & Custom Dictionary
- **Models** tab — download or activate Whisper models. Download progress is now driven by an in-memory flow (not a per-1% Room write) so the list doesn't recompose 100 times during an 800 MB download.
- **Dictionary** tab — add custom brand names or technical terms. Compiled regexes are cached and invalidated on insert/delete.

### 6. Settings
- **Appearance** — Light, Dark, or System. ("System" follows the OS setting via `isSystemInDarkTheme()` inside `MyApplicationTheme`.)
- **Language** — the same set as in the Dictate tab (including `es,en`).
- **Post-processing** — Smart pause correction, auto-capitalization, dictionary, local cleanup mode (Minimal / Balanced / Aggressive) with self-correction cleanup (`#30`), spoken punctuation commands, and **Adaptive Silero VAD (`Auto` / `Always` / `Off`)** (`#31`). The VAD model downloads only when you explicitly request it.
- **Overlay** — One-tap Pause/Enable (`disableSelf()`, `#33`), show the floating button only on active text fields, and select sensitive apps where it must never appear.
- **Advanced engine** — `Automatic` (default) vs. `Compatibility` ARM CPU backend (`#24`) and optional per-device CPU thread calibration.
- **History & Data Management** — opt-out of saving transcripts, cap history limit, or one-tap export your entire transcription history to Markdown/Text via the Android sharesheet.
- **Privacy & Security** — view the in-app "Privacy Policy & Offline Guarantee" modal dialog confirming zero cloud telemetry and local model execution.
- **Done** — closes the sheet (settings are saved instantly on toggle).

---

## 🎈 Floating Microphone Gestures

The floating accessibility overlay provides fluid, non-intrusive dictation alongside any Android keyboard:

- **Tap to start / stop** — Tap the microphone to immediately begin dictation with instant tactile haptic feedback. A second tap stops recording and inserts your transcription into the active text field.
- **Drag anywhere on screen to reposition** — Freely drag the floating button to any location on your screen with real-time responsive touch tracking.
- **Automatic edge-docking** — When released, a smooth spring deceleration animation snaps the button flush against the left or right screen bezel (whichever is closest), ensuring underlying reading material and keyboard layouts stay unobscured while respecting display cutouts and navigation bars.
- **Persistent positioning** — Remembers your customized placement across app restarts and system reboots via `FloatingButtonDockPolicy` and device-local preferences.

---

## 🗣️ Spoken Punctuation Commands Cheat Sheet

VozLocal features phrase-isolated spoken punctuation replacement. When **Spoken punctuation commands** is enabled in Settings, vocalized punctuation commands are converted into natural punctuation marks and line breaks. Because the replacement rules isolate punctuation commands, ordinary phrases (such as *"el paciente entró en coma"* or *"the word period is a noun"*) are preserved without unwanted substitution.

### 🇪🇸 Spanish Commands

| Spoken Command | Output Symbol | Behavior / Meaning |
|---|:---:|---|
| `punto` / `punto final` / `punto y seguido` / `punto y aparte` | `.` | Period followed by a space and automatic sentence capitalization |
| `coma` | `,` | Comma followed by a space |
| `punto y coma` | `;` | Semicolon followed by a space |
| `dos puntos` | `:` | Colon followed by a space |
| `puntos suspensivos` | `...` | Ellipsis |
| `abrir interrogación` / `abrir signo de interrogación` | `¿` | Inverted Spanish question mark attaching to following text |
| `cerrar interrogación` / `cerrar signo de interrogación` / `signo de interrogación` | `?` | Closing question mark with trailing space |
| `abrir exclamación` / `abrir signo de admiración` | `¡` | Inverted Spanish exclamation mark attaching to following text |
| `cerrar exclamación` / `cerrar signo de admiración` / `signo de exclamación` | `!` | Closing exclamation point with trailing space |
| `abrir comillas` | `"` | Opening quotation mark |
| `cerrar comillas` | `"` | Closing quotation mark |
| `abrir paréntesis` | `(` | Opening parenthesis attaching to following word |
| `cerrar paréntesis` | `)` | Closing parenthesis |
| `nueva línea` | `\n` | Single line break |
| `nuevo párrafo` | `\n\n` | Double line break starting a new paragraph |
| `guión` | `-` | Dash / hyphen |

### 🇬🇧 English Commands

| Spoken Command | Output Symbol | Behavior / Meaning |
|---|:---:|---|
| `period` / `full stop` | `.` | Period followed by space and capitalizes next word |
| `comma` | `,` | Comma followed by space |
| `semicolon` | `;` | Semicolon followed by space |
| `colon` | `:` | Colon followed by space |
| `ellipsis` / `dot dot dot` | `...` | Ellipsis |
| `question mark` | `?` | Question mark with trailing space |
| `exclamation mark` / `exclamation point` | `!` | Exclamation point with trailing space |
| `open quote` / `open quotation mark` | `"` | Opening quotation mark |
| `close quote` / `close quotation mark` | `"` | Closing quotation mark |
| `open parenthesis` / `open paren` | `(` | Opening parenthesis |
| `close parenthesis` / `close paren` | `)` | Closing parenthesis |
| `new line` | `\n` | Single line break |
| `new paragraph` | `\n\n` | Double line break starting a new paragraph |
| `hyphen` / `dash` | `-` | Dash / hyphen |

---

## 🔒 Privacy, Security & Google Play Compliance

> 📄 **Official Public Privacy Policy:** The complete legal privacy document complying with Google Play's User Data policy is published at [**PRIVACY_POLICY.md**](PRIVACY_POLICY.md) (provided in English and Spanish). You can submit this URL directly in Google Play Console: `https://github.com/lander16/voz-local/blob/main/PRIVACY_POLICY.md`

VozLocal is architected from inception for complete local sovereignty, zero cloud tracking, and strict adherence to Google Play Store policies:

### 1. 100% On-Device Offline Guarantee
- **Zero telemetry or external analytics**: No Firebase, telemetry trackers, crash-loggers, or third-party SDKs are embedded.
- **Air-gapped voice transcription**: All Whisper speech recognition models run purely on-device using local CPU inference (`whisper.cpp`). No audio recordings, audio samples, or generated transcripts are ever transmitted to remote servers.
- **Air-gapped operation**: Turn on Airplane Mode after downloading a speech model and VozLocal will operate indefinitely at 100% functionality. Network access is utilized exclusively for user-initiated model weight downloads.

### 2. Optional Accessibility Service
- **Purpose**: VozLocal offers user-triggered voice typing through an optional floating microphone. It is declared with `android:isAccessibilityTool="false"` and `android:notificationTimeout="100"` (`#32`), attaches its `TYPE_ACCESSIBILITY_OVERLAY` window only while shown, and exposes one-tap pausing via Quick Settings (**VozLocal Bar**) or **Settings → Pause** (`disableSelf()`, `#33`); do not represent this app as an accessibility aid unless its purpose and Play Console declarations genuinely meet that policy category.
- **Banking-app limitation**: A protected-app list prevents overlay display, recording, field-content reads, and insertion in selected apps. Android and bank security software can still detect an enabled accessibility service, so users must disable the service entirely if their bank requires it. Hiding the button does not remove accessibility capabilities or guarantee that bank or Play Protect warnings disappear.
- **Pixel 8 Pro / Nu validation (September 8, 2026)**: Nu rejected a locally packaged build that used Android's debug certificate. Nu accepted the optimized build signed with the VozLocal upload certificate with the accessibility service both disabled and enabled. A temporary same-certificate build with the service removed also worked, so the controlled result identified the certificate—not the service declaration or enabled state—as the differentiator in this environment. This is one device/app-version observation, not a guarantee for other banks, devices, certificates, or future Nu releases.
- **Strict Scope of Operation**:
  - The accessibility service observes focus, window-state, window-list, and window-content changes to recheck keyboard and editor eligibility. It does not subscribe to text-change or text-selection events.
  - `flagRetrieveInteractiveWindows` allows inspection of interactive-window metadata to detect input-method UI and foreground window ownership. This expands the platform's permitted window access; the implementation does not traverse other windows' content trees, log keystrokes, capture screenshots, or persist screen contents. It checks focused-node identity and eligibility before reading field text for insertion.
  - Text insertion occurs solely via Android's `ACTION_SET_TEXT` API when the user explicitly triggers dictation.

See [overlay research, behavior contract, and device checks](docs/floating-overlay-safety.md)
and [issue #15](https://github.com/lander16/voz-local/issues/15). Android's accessibility
permission notice and a Play Protect finding are different signals; identifying the
latter requires the exact warning. Hardware-keyboard-only use without visible
input-method UI does not show the floating microphone.

### 3. Sensitive & Banking Application Protection
- **Protected-app Shielding**: VozLocal includes a local sensitive-application exclusion manager in **Settings → Floating assistant**.
- **Password & Financial Safety**: The floating button is hidden and all text operations are rejected in apps selected by the user, and for secure password/PIN fields.
- **Private Local Storage**: Transcripts and custom dictionaries reside exclusively in the device's private Room database (`vozlocal_database`), explicitly excluded from cloud backups and device migration (`backup_rules.xml`).

### 4. Android Permission Justifications

| Permission | Justification & Usage Scope |
|---|---|
| `android.permission.RECORD_AUDIO` | **Dictation capture**: Used exclusively while an active speech recording session is initiated by the user. The microphone is never accessed in the background or when dictation is stopped. Audio is processed directly in-memory into 16 kHz PCM frames without leaving device RAM. |
| `android.permission.BIND_ACCESSIBILITY_SERVICE` | **Floating dictation & text entry**: Allows the optional service to inspect window metadata and the focused editor, show the mic only with eligible input and visible input-method UI, and insert user-requested transcription through `ACTION_SET_TEXT`. |
| `android.permission.VIBRATE` | **Haptic feedback**: Used only for optional tactile feedback from the floating microphone button. |
| `android.permission.INTERNET` | **Model downloads only**: Utilized exclusively for user-directed downloads of quantized Whisper model weights from Hugging Face. Never invoked during recording or transcription. |

---

## 🛣️ Roadmap

Only unfinished work belongs here. Implemented behavior is documented in the
feature, architecture, privacy, and performance sections above.

### Performance and accuracy

1. **Reproducible device benchmark mode & full telemetry** (`#1`, `#8`) — Disable normal startup preload during measurement; export structured load, warmup, encode, decode, fallback, memory, energy, and thermal results locally without storing transcript text in release diagnostics.
2. **Representative transcription corpus & Small q8_0 promotion** (`#2`, `#29`) — Add hand-verified clean/noisy Spanish clips, names and numbers, code-switched speech, 30-second boundary cases, and sustained workloads; alternate `q8_0`/`q5_1` order with WER/CER gates before promoting `whisper_small` (`q8_0`) to default.
3. **FastConformer Spanish real-corpus validation** (`#20`, `#21`) — Measure sustained latency, WER/CER, and pause-RMS + ITN precision on representative Spanish speech (and evaluate Parakeet TDT-CTC 110M English separately if desired, `#27`).
4. **Non-Pixel SoC threadpool verification** (`#25`) — Verify `cpu_capacity` classification and cpuset-intersected `ggml_threadpool` pinning on Snapdragon Oryon / HyperOS devices.
5. **Opt-in local calibration & sustained-load tuning** (`#3`, `#5`) — Separate load, warmup, and inference costs; avoid warming a model that will be replaced; and tune burst vs. long-file thread policies under controlled thermal conditions.
6. **Audio pipeline & larger-model experiments** (`#4`, `#7`, `#9`, `#10`, `#11`) — Measure end-to-end resampling/trimming/VAD impact and bounded audio memory, replace linear audio downsampling with windowed-sinc resampling, prototype Vulkan GPU compute (`#10`), and explore opt-in bounded incremental previews (`#9`).

### Platform and project quality

- Resolve recurring banking-app compatibility findings (`#19`, Play Protect / distribution channel investigation) alongside scoped field checks (`#13`, `#15`).
- Add a foreground service for user-initiated recording with the screen off.
- Add window-size-class layouts for tablets and foldables.
- Add Detekt, ktlint, and continuous-integration checks.

---

## 📄 License & Acknowledgments

- **whisper.cpp** — Georgi Gerganov's [`whisper.cpp`](https://github.com/ggerganov/whisper.cpp) C++ library (MIT).
- **OpenAI Whisper** — the original Whisper model weights (MIT).
- **License** — MIT. See [LICENSE](LICENSE).
