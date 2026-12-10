# Version 1 readiness

The current release is **1.1.1** (`versionCode = 24`), prepared for Google Play Internal/Closed Testing with a dedicated non-debug Play Upload Keystore, stripped Play self-update bytecode/permissions, native in-app AI output reporting, adaptive & monochrome icons, full `systemBars` + `displayCutout` insets, native `SYMBOL_TABLE` debug symbols, LiteRT-LM 0.19.1 + experimental PaddleOCR-VL 1.6 (INT8) vision OCR (`litert-ocr-v1`), experimental TinyRealm-45M world model support (`tinyrealm-v1`), persistent model backups in `Downloads/RunLocalModels/`, ThinLTO/compressed-vocab size reductions, and per-model CPU/GPU selection. Full physical-device acceptance across all models remains ongoing.

## Implemented for this candidate

- [x] Exactly Chat and Models in bottom navigation, with a unified installed-model library and a shared picker for text, voice, image, OCR and transcription.
- [x] Model selector, history drawer, new/switch/delete conversations.
- [x] Continuous text chat, persisted drafts/history, migration of previous chat history.
- [x] Text/image replies associated with their originating conversation.
- [x] Image output/export and voice synthesis/replay within Chat; model setup/management only in Models.
- [x] Automatic supported Hugging Face text/image setup from one link, with pause/resume and integrity/storage/RAM checks.
- [x] Existing app models, automatic saved-folder scans, persisted-grant adoption, automatic compatible-model choice, and imported-copy reuse.
- [x] Clear limitations for private Cactus storage and unsupported formats.

- [x] LiteRT-LM 0.19.1 API/compiler upgrade and per-model CPU/GPU selection; separate native engine ownership for each chat/backend.

- [x] Changelog, agent guide, signed-release/draft workflow, release metadata and update checks; consolidated composer and null-assertion cleanup.

- [x] Extensible speech model setup/selection/playback and the first Woof adapter, with required license credit; Android inference still needs device acceptance.

## Physical-device acceptance before declaring v1 stable

- [ ] Install/update this standalone APK over 0.3.1 on the Motorola Edge 60 Pro; verify models and old history survive.
- [ ] With a small CPU LiteRT-LM model, send several turns in airplane mode, switch chats during generation, restart, and verify reply/draft/history isolation.
- [ ] Run the exact LFM3 mixed-int4/2048 export on CPU and GPU; restart the app to confirm processor selection, verify a GPU failure remains an explicit failure, and check separate chats do not share LFM3 state.
- [ ] Connect a folder once, restart, and verify automatic discovery/selection without another picker. Check moved files and revoked permissions.
- [ ] Add a supported public text model link, pause/restart/resume, verify reuse, and run it in airplane mode. Reject unsupported/gated/device-specific links clearly.
- [ ] With a small SD 1.x checkpoint, generate/export an image in Chat and run image-to-image. Switch chats during generation and verify routing, then cancel/restart a job.
- [ ] Verify model file removal fails clearly in an older chat; no silent LoRA/base substitutions.
- [ ] Validate the new library/filter/add/menu flows on the phone, update from rc6 without uninstalling, and confirm existing models/history survive.
- [ ] Select Woof Juno/Mira in Chat, send text, replay it, switch chats during synthesis and stop/background before playback; verify the correct chat/voice survives restart.
- [ ] Download Woof in Models; test Juno and Mira in airplane mode, selection after restart, Read aloud on replies/drafts, cancellation/backgrounding, failed-download resume, removal and memory/process-death behavior. Record measured speech load/generation durations.
- [ ] Test offline microphone/read-aloud, denied permissions, keyboard/rotation, long chats, and accessibility on the phone.
- [ ] Select an OCR model and a transcription model from Chat on an ARM64 phone. Check each composer action, missing-model setup, camera and microphone cancellation, offline recognition, and copyable results in the originating conversation. Also verify the text composer’s media tools still insert into the draft.
- [ ] Verify live streaming, loading states, measured TTFT/token rates, saved metrics and chat switching during generation on CPU/GPU.
- [ ] Download Qwen3 0.6B Thinking, ask short questions offline, expand and collapse **Show reasoning** during streaming, and reopen the chat to verify the reasoning and final answer are preserved separately.
- [ ] Verify the single composer on a phone, notification permission/disable behavior, stable-only and opt-in candidate release detection, and channel changes.
- [ ] From rc13 or later, download a newer signed APK inside RunLocal on an ARM64 phone. Exercise denied source permission, cancellation, the Android confirmation when required, and successful replacement with chats and models intact.
- [ ] Measure memory, speed, thermal behavior, and battery use. Keep MOSS experimental until full matching base+adapter generation succeeds on target hardware.

## Before public open-source release

- [x] Apache-2.0 selected; LICENSE and contributor attribution NOTICE added to source and APK assets.
- [ ] Review redistributed direct/transitive dependency notices against the packaged APK; retain their license terms.
- [ ] Choose a production signing/distribution policy. Preserve existing development signer continuity for local upgrades; never publish private keys.
- [x] Initial source contents reviewed for secrets, personal data, caches, weights, runtime dumps and unwanted binaries. Repeat this review for each release.
- [x] Repository selected: 07rjain/runlocal.
- [x] Publish the reviewed candidate source under Apache-2.0.
- [ ] Configure signing and review APK release contents before publication.
- [ ] Record physical-device acceptance results and resolve blockers, then promote the candidate to a stable v1 version/tag.

Video generation, arbitrary speech-model import, general Cactus model execution, authenticated downloads, and unrestricted model conversion remain future work. Mirage OCR uses a single reviewed Cactus recipe and still needs the [Android phone acceptance test](docs/MIRAGE-OCR.md).
