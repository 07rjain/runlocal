# RunLocal agent guide

Read README.md, CHANGELOG.md and V1-READINESS.md before changing release behavior. This is a native Android app, not a web app. Keep exactly Chat and Models tabs; composer tools belong inside the single message bar. Do the requested work, keep changes scoped, and report what was actually tested.

## Stack and architecture

- Kotlin 2.3.20, R8 9.1.31 override (LiteRT dependency Kotlin 2.4 metadata), Android Gradle Plugin 8.13.2, Gradle wrapper 8.13; Java 21 build/test runtime, Java 17 bytecode target. Android 12/API 31 minimum, target/compile API 36. Native Android Views; no Compose/React Native migration is implied.
- LiteRT-LM Android 0.19.1 for text and multimodal vision OCR (`litert-ocr-v1`); CPU or GPU selected per model. JNI stable-diffusion.cpp + GGML for images, CPU or OpenCL GPU. Exact native revisions: native-deps.lock; run scripts/bootstrap-native.sh. NDK 28.2.13676358, CMake 3.22.1. Sherpa JNI uses host CMake 3.24+ (`SHERPA_CMAKE`) and Ninja.
- llama.cpp provides CPU GGUF chat with a separate pinned GGML build. Sherpa-ONNX provides downloaded voice and transcription. Tesseract and Mirage provide offline OCR. BlueV3's pronunciation frontend builds with Rust and the Android toolchain.
- MainActivity: view construction/lifecycle, chat coordination, offline Android speech. LocalEngine/LiteRtTextSession: serial native lifecycle and typed model conversations. ChatRepository: atomic per-chat files and idempotent reply completion. ModelStore/ImageStore: private model copies and persisted setup/job state. PhoneModelLibrary/Scanner: SAF grants, bounded discovery, preserved originals. Download/image foreground services run in separate processes.
- ReleaseFeed: strict same-repository GitHub release parsing, stable by default with explicit candidate opt-in. UpdateNotifications: optional daily JobScheduler checks and notification. Never send chats, prompts, images, model files or identifiers to an update endpoint.

## Rules learned during development

- Preserve app ID app.pocket.local, persisted enum names/JSON keys, source model files, history and signing continuity. Migrate data deliberately.
- Do not delete sound non-null types. Remove unnecessary `!!`; use local bindings, safe calls or explicit meaningful preconditions. Avoid blanket suppression, catch-and-ignore bugs and unrelated refactors.
- Run all text engine open/send/close operations on the same worker. Engine state belongs to one chat/model/backend; LFM3 convolution state can survive Conversation recreation. Never reuse the same Engine for another chat. Errors invalidate the session. No silent GPU-to-CPU or cloud fallback.
- File extensions/container validation do not establish model operator/device compatibility. A LoRA requires the matching base. Cactus private downloads are inaccessible through another app's grants; no storage sandbox bypass. Do not claim arbitrary Hugging Face models or video work.
- Model setup pins revisions and verifies publisher hashes. Read cross-process atomically replaced base files directly; AtomicFile.openRead can disturb another writer. Main process applies SharedPreferences selections; avoid cross-process prefs caching.
- No model weights, secrets, signing keys, build caches, private chats or generated images in source control. Put APKs in release assets, not git. Inspect staged files before any publication.
- Text speed/token counts must come from native benchmark data, never word/character/chunk estimates. Keep model load, runtime TTFT and first-text arrival distinct. Streaming callbacks update only their originating chat; native lifecycle remains serial.
- Preserve explicit processor choice and offline speech; no network recognition fallback. Automatic update checks are disclosed, can be disabled, and only read public release metadata.

## Model adapter policy

- GitHub's catalog at `app/src/main/assets/model-catalog.json` selects a bundled, versioned adapter and supplies pinned data files, language settings and voice IDs. The app verifies files before inference and keeps each installed recipe available independently of the live list.
- Use the adapter IDs, file roles and publishing steps in [the catalog guide](docs/MODEL-CATALOG.md). Confirm the exact model export, runtime contract, license and attribution. Container extensions alone cannot establish compatibility. Keep executable code and native libraries inside reviewed app builds.
- Add an adapter ID for a new inference contract. Include a pinned reference model, runtime and ABI limits, validation tests and offline inference checks. Use existing Chat and Models entry points, serial inference ownership, and the app's privacy guarantees. Preserve existing installed model identities and history.
- Run catalog validation before editing GitHub `main`. An Android compile or host inference pass supports an experimental listing. Record successful runs on the target phone before claiming phone acceptance.

### Adapter inventory (Stable 1.3.0)

| Task | Catalog contract | Shipped listing or limit |
| --- | --- | --- |
| Chat | `litert-lm` runtime | Compatible `.litertlm` exports. Qwen3 0.6B and LFM3 1.7B are listed. GPU use depends on the export and phone. |
| Chat | `litert-qwen3-thinking-v1` adapter | Qwen3 0.6B Thinking with thought channel stored separately from answer text. |
| Chat | `llama-gguf-v1` adapter | Complete single-file instruct GGUF with a supported chat template. Qwen2.5 0.5B is listed. CPU or OpenCL GPU. |
| Images | `sd15` runtime and `sdxl-v1` adapter | Stable Diffusion 1.5 and SDXL Base checkpoints for text-to-image and image-to-image. CPU or OpenCL GPU. |
| Text-to-speech | `woof-v1`, `kitten-pico-en-v1`, `bluev3-en-v1`, `sherpa-kokoro-v1` | Woof Juno/Mira, Kitten TTS 2 Pico English, BlueV3 Noa, and Kokoro INT8 are listed. |
| Text-to-speech | `sherpa-piper-v1` | Adapter bundled. Listing requires a pinned, compatible Piper model, tokens, and pronunciation lexicon. |
| Transcription | `sherpa-whisper-v1`, `sherpa-zipformer-v1` | Whisper Tiny English and Zipformer Small English are listed. Input is mono 16-bit PCM WAV up to two minutes. |
| Transcription | `sherpa-tinyasr-v1`, `sherpa-cohere-v2` | Experimental, CPU only. TinyASR English needs stateful transducer decoding. Cohere Transcribe 2 Nano uses automatic language detection and short segments. Build matching Sherpa JNI and Kotlin sources from the revision in native-deps.lock. |
| OCR | `tesseract-lstm-v1`, `litert-ocr-v1` | Tesseract LSTM language packs (English, Hindi) and experimental PaddleOCR-VL 1.6 (INT8) via LiteRT-LM 0.19.1 (text, table, formula, chart, seal modes). |
| World | `tinyrealm-v1` | Experimental TinyRealm-45M 256×256 action-conditioned local world model via native ONNX Runtime (CPU or NNAPI). |

Fixed built-in listings use `"runtime": "builtin"` and the IDs `mirage` (Cactus Mirage OCR on ARM64), `underdog-woof-v1`, `kitten-2-pico-en-int4`, and `android-dictation`. Keep those IDs for existing installations. Android offline read-aloud uses system voices. The experimental MOSS Image SFT pipeline has a separate setup flow for a matching base and LoRA.

Refresh compatible recipes in **Models → Add model → Refresh catalog**. Update this inventory and the changelog when a release adds or changes an adapter. Ordinary catalog listing edits can ship from GitHub independently.

The rc14 `litert-qwen3-thinking-v1` adapter uses LiteRT-LM with a Qwen3 ChatML template and the runtime's thought channel. Persist the installed adapter with its model. Store reasoning separately from answer text and replay only the answers. Keep the thinking export experimental until device acceptance.

## Validation and releases

`website/` is the static GitHub Pages landing page: plain HTML/CSS/JS, no build step, no analytics, no external scripts; keep its claims consistent with README.md and the current candidate status. `scripts/check_website.py` validates it.

Use `./gradlew :app:testDebugUnitTest :app:assembleDebug :app:lintDebug -Prunlocal.abis=arm64-v8a --max-workers=2` and `python3 -m unittest discover -s scripts -p 'test_*.py'`. Run tests meaningful to the change; no need to download multi-GB models for UI-only changes. Default tests skip optional live/native inference checks.

Never use `-Pandroid.injected.build.abi` for shared APKs: it can mark APKs testOnly and cause normal installation to fail. Package normal outputs with scripts/package_apk.py, supplying --previous for signer continuity. Verify standalone/non-test-only ARM64 and 16 KB alignment. A compile/unit-test pass does not verify phone UI or inference. Report missing emulator/KVM/device testing candidly.

For a version: increase versionCode, update versionName and CHANGELOG, build/check, and follow RELEASING.md. GitHub workflow builds signed minified release APKs and creates a draft, not an automatically published release. Review before publishing. Do not invent a repository, license, signature, test result or release. Do not commit a machine-specific debug key; distribution secrets belong in protected release settings. No stable v1 claims until device acceptance is recorded.

## Release channels: Stable & Nightly

- **Stable** is `main`, `app.pocket.local`, `X.Y.Z` names with counting codes, tagged `v*` → `.github/workflows/release.yml` → draft GitHub Release (review, then publish) → Play upload. Google Play distributes Stable only.
- **Nightly** is the `nightly` branch built with `-Prunlocal.channel=nightly`: a separate side-by-side app `app.pocket.local.nightly` with dated versions (name `YYYY.MM.DD`, code `YYMMDDNN`), the frost palette, NIGHTLY badge, snowfall update-settings backdrop, its own launcher icon, and the experimental adapters (Loyal 6GB `llama-gguf-loyal-v1` + Vulkan GPU). Tag `nightly-YYYY.MM.DD[.N]` → `.github/workflows/nightly.yml` → published signed prerelease APK (`runlocal-nightly-<version>-arm64.apk` via `package_apk.py --channel nightly`). Nightly ships on GitHub only, never Play.
- Update checks and model catalogs are strictly channel-scoped: stable reads `releases/latest` plus the `main` catalog branch; nightly reads `nightly-*` prereleases plus the `nightly` catalog branch. Stable's App updates settings links to the Nightly releases page instead of switching in place; both apps install side by side and keep separate chats and models.
- The two apps have independent `versionCode` spaces (stable counts up from 25; nightly uses `YYMMDDNN` date codes), so either updates freely without blocking the other. Keep `runlocal.channel=stable` as the default everywhere unless a nightly build is intended.

## Play Store & release decisions

- **Distribution flow:** Going forward, Google Play is the primary user channel via `code → GitHub → GitHub Release → Google Play → user download`. Tagging `v<versionName>` runs `.github/workflows/release.yml` to build & verify `runlocal-<version>-play.aab` (with `PLAY-AAB-SHA256SUMS`) and create a draft GitHub Release; publishing that release triggers `.github/workflows/play-release.yml` (protected `play-store` environment) to upload to Google Play.
- **Signing separation:** Legacy `RUNLOCAL_KEYSTORE_*` secrets stay untouched for direct GitHub APKs (`4dc9269b…`), while Play `.aab` bundles sign with a dedicated non-debug Play Upload Keystore (`PLAY_UPLOAD_KEYSTORE_BASE64`, `PLAY_UPLOAD_STORE_PASSWORD`, `PLAY_UPLOAD_KEY_ALIAS`, `PLAY_UPLOAD_KEY_PASSWORD`, `PLAY_UPLOAD_CERTIFICATE_SHA256` = `38671a9b…`). Google Play App Signing manages the delivery key. Both release workflows explicitly reject `CN=Android Debug` certificates.
- **Play build isolation (`-Prunlocal.distribution=play`):** Uses standalone `app/src/play/AndroidManifest.xml` (verified against `main` by `PlayManifestSyncTest` in `scripts/test_package_apk.py`) and no-op `app/src/play/java/app/pocket/local/SelfUpdater.kt` so Play `.aab` bundles contain zero `REQUEST_INSTALL_PACKAGES`, `UPDATE_PACKAGES_WITHOUT_USER_ACTION`, `RECEIVE_BOOT_COMPLETED`, `UpdateCheckService`, or `PackageInstaller` DEX bytecode. Release builds bundle native `SYMBOL_TABLE` debug symbols (`app/build.gradle.kts`).
- **AI-Generated Content policy (`answer/13985936`):** Every generated text reply and generated image has an in-app **Report AI output** dialog (`ContentReporter.kt`) that submits metadata-only reports (`reason`, `outputType`, `model`, `appVersion`, optional user note; never chats, prompts, images, or identifiers) over HTTPS to `https://runlocal-android.vercel.app/api/report` (`website/api/report.js` → private Telegram via Vercel `TELEGRAM_BOT_TOKEN` and `TELEGRAM_CHAT_ID`) without leaving the app. No extra client-side prompt blocklist wrapper is added; rely on model guardrails plus in-app report/remove.
- **Store listing & policy choices:** App name `RunLocal` (`app.pocket.local`, ≤30 chars), Free, Category `Tools`, EU DSA status `Trader`, Target audience `13+`, Privacy Policy at `https://07rjain.github.io/runlocal/privacy.html` (and Vercel `/privacy`), Underdog Woof credited in store description (`Voice by Underdog Woof`, optional user download only), 512×512 store icon must be 32-bit RGBA PNG (`docs/play-store/icon-512.png`), FGS demos in `docs/play-store/` (`fgs-data-sync-demo.mp4` and Svexl v4 `fgs-media-processing-demo.mp4`), and no NSFW example URLs in public repo docs.
- **Closed testing & Google Group (`runlocal-testers`):** Community beta access uses **Closed testing - Alpha** (`1.1.1 (24)` published across all 178 countries/regions, policy status clean) backed by a self-joinable **Google Group** (`runlocal-testers@googlegroups.com`, `https://groups.google.com/g/runlocal-testers` — anyone on the web can join; only owners/managers can post or view members/emails) instead of manually collecting tester emails. Opt-in links: Web `https://play.google.com/apps/testing/app.pocket.local`, Android `https://play.google.com/store/apps/details?id=app.pocket.local`. Satisfies Google Play's 12 opted-in testers × 14 continuous days requirement before Production.
- **All builds offloaded (mandatory):** Never run Android/Gradle build work on this machine — not `assemble*`, `bundle*`, `test*`, `lint*`, native/CMake compiles, or APK/AAB packaging, and not even "quick" debug builds. Always build on an 8-vCPU E2B sandbox (`runlocal-heavy-build`) or agent37 instead. The low-RAM local host is only for source edits and lightweight non-Gradle checks (e.g. `python3 -m unittest discover -s scripts`). Use Autosana cloud sandboxes (`autosana sandbox`) for end-to-end UI verification and post screenshots, videos, logs, and replay links as proof.
