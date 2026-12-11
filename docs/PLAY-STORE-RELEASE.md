# Google Play Store Release Guide

This guide covers every Google Play Console requirement, store listing field, policy declaration, and automated upload step for **RunLocal** (`app.pocket.local`).

---

## 1. End-to-End Release Pipeline

RunLocal uses a two-stage pipeline: **`code → GitHub → GitHub Release → Google Play → user download`**.

1. **Bump version & changelog:** Increment `versionCode` and update `versionName` in `app/build.gradle.kts`, and add a matching section to `CHANGELOG.md`.
   - Use `-rcN` (e.g. `1.0.0-rc17`) for Internal/Closed Testing candidates.
   - Drop `-rcN` (e.g. `1.0.0`) only after completing physical-device acceptance in `V1-READINESS.md`.
2. **Tag & build draft:** Push `main` and push an annotated tag `v<versionName>`.
   - `.github/workflows/release.yml` runs unit tests, lint, builds the signed Play `.aab` (`-Prunlocal.distribution=play`) with native `SYMBOL_TABLE` debug symbols, verifies 16 KB alignment, verifies zero self-update permissions/bytecode in the manifest & DEX, and creates a **draft GitHub Release** containing `runlocal-<version>-play.aab` and `PLAY-AAB-SHA256SUMS`.
3. **Publish GitHub Release → Automatic Play Upload:**
   - Review the draft on GitHub Releases and click **Publish release**.
   - `.github/workflows/play-release.yml` triggers automatically on `release: published`, downloads and SHA-256 verifies `runlocal-<version>-play.aab`, and uploads it to Google Play Console (`internal` track: `completed` for prereleases, `draft` for stable releases).
   - You can also run **Actions → Publish to Google Play → Run workflow** to push any published GitHub release tag to `internal`, `alpha` (Closed Testing), `beta`, or `production`.

### One-Time Play Console & GitHub Setup

1. **Create the app in Google Play Console:** Package name `app.pocket.local`, Free app, Personal or Organization developer account (see Underdog Woof note below).
2. **Play App Signing:**
   - Recommended: Let Google Play manage the **App Signing Key** and use your CI keystore as the **Upload Key**.
   - Existing direct-APK testers switching to Play Store uninstall once and restore all downloaded models offline in one tap via **Models → Saved model backups → Restore saved models** (`Downloads/RunLocalModels/`).
   - Upload the very first `.aab` (`runlocal-<version>-play.aab` from the GitHub Release) manually to the **Internal testing** track in Play Console (Google Play requires the first release to be created manually before API uploads work).
3. **Create a Google Play API Service Account:**
   - In Google Cloud Console, create a service account with a JSON key.
   - In Play Console → **Users and permissions → Invite new users**, grant that service account **Release to testing tracks** (and **Manage production releases** if you want workflow promotion to Production) for `app.pocket.local`.
4. **Configure the `play-store` GitHub environment:**
   - In GitHub → **Settings → Environments**, create a protected environment named `play-store`.
   - Add secret `GOOGLE_PLAY_SERVICE_ACCOUNT_JSON` containing the service account JSON key.
5. **Configure Telegram delivery for in-app AI output reports (Vercel):**
   - Message `@BotFather` on Telegram → `/newbot` → copy the bot token.
   - Start a chat with your new bot (or add it to a private Telegram group/channel) and get your numeric `chat_id` (e.g., via `https://api.telegram.org/bot<TOKEN>/getUpdates` after sending the bot one message).
   - In your Vercel project (`runlocal-android`) → **Settings → Environment Variables** (Production & Preview), add:
     - `TELEGRAM_BOT_TOKEN` = your BotFather token
     - `TELEGRAM_CHAT_ID` = your target numeric chat ID
   - Redeploy (or push `main`) so `https://runlocal-android.vercel.app/api/report` goes live and forwards in-app reports privately to Telegram.

---

## 2. Store Listing Copy (Ready to Paste)

- **App name (≤30 chars):** `RunLocal` *(Play’s 30-char limit rejects `RunLocal — Offline On-Device AI`)*
- **Short description (≤80 chars):**
  > Run private AI models offline on your phone: chat, images, OCR, voice & more.
  *(77 chars)*

- **Full description (≤4000 chars):**
  ```text
  RunLocal lets you run open-weight AI models directly on your Android phone — completely offline once downloaded, with no account, no cloud API, and no tracking.

  WHAT YOU CAN RUN LOCALLY
  • Private Chat: Run compact LiteRT-LM and GGUF language models (including Qwen3 0.6B, Qwen3 0.6B Thinking with expandable reasoning, LFM3 1.7B, and Qwen2.5 0.5B) right on your device.
  • Image Generation & Editing: Create images from text or transform an existing photo using Stable Diffusion 1.5 or SDXL Base checkpoints.
  • Document OCR: Extract text, tables, formulas, charts, and seals from photos with PaddleOCR-VL 1.6, Cactus Mirage, or Tesseract language packs.
  • Offline Voice & Transcription: Synthesize natural speech locally with Underdog Woof, Kitten TTS 2 Pico, BlueV3, or Kokoro, and transcribe short audio recordings with Whisper Tiny or Zipformer Small.
  • Interactive Local World Model: Explore experimental real-time 256×256 steerable worlds with TinyRealm-45M.

  BUILT FOR CONTROL & PRIVACY
  • 100% On-Device Inference: Your chats, prompts, photos, audio recordings, and generated outputs stay on your phone.
  • Per-Model CPU / GPU Selection: Choose CPU or GPU processing individually for each model, with explicit error reporting and no silent cloud fallback.
  • Verified Downloads & Offline Backups: Models download directly from Hugging Face with SHA-256 verification and optional local backups in Downloads/RunLocalModels/ so you never lose large downloads across reinstalls.
  • Open Source: Licensed under Apache-2.0 with full third-party notices included in-app.

  NOTES & ATTRIBUTION
  • No model weights are bundled inside the app; choose and download only the models you want under Models → Add model.
  • Performance and GPU compatibility depend on your phone’s RAM, SoC, and drivers (Android 12+ ARM64 required; 6–8 GB+ RAM recommended for larger models).
  • Outputs are generated locally by third-party open-weight models and may be inaccurate.
  • Optional speech synthesis supports Voice by Underdog Woof (https://underdog.ai), available for non-commercial use under the Underdog Non-Commercial License 1.0 when downloaded by the user.
  ```

- **Store Graphics (committed in `docs/play-store/`):**
  - App icon (`512×512` 32-bit RGBA PNG): [`docs/play-store/icon-512.png`](play-store/icon-512.png)
  - Feature graphic (`1024×500` PNG): [`docs/play-store/feature-graphic-1024x500.png`](play-store/feature-graphic-1024x500.png)
  - Phone screenshots: [`docs/play-store/screenshots/`](play-store/screenshots/) (`01-chat-reasoning.png` through `06-about-privacy.png`)
  - FGS demo videos: [`fgs-data-sync-demo.mp4`](play-store/fgs-data-sync-demo.mp4) and [`fgs-media-processing-demo.mp4`](play-store/fgs-media-processing-demo.mp4) (Svexl v4)

---

## 3. Policy Declarations (Copy-Paste Reference)

### Privacy Policy URL
- **URL:** `https://07rjain.github.io/runlocal/privacy.html`
- Published automatically from [`website/privacy.html`](../website/privacy.html) via GitHub Pages (`.github/workflows/pages.yml`) and linked inside the app under **Chat → ☰ → About & device → Privacy policy ↗**.

### Data Safety Form
- **Does your app collect or share any of the required user data types?** → **Yes (optional user-submitted reports only)** — *or disclose accurately:*
  - **User-generated content → Other user-generated content** (optional note typed by the user when submitting an in-app AI output report): **Collected = Yes (Optional)**, **Shared = No**, **Purpose = App functionality / Fraud prevention, security, and compliance**, **Encrypted in transit = Yes (HTTPS)**, **Processed ephemerally / not linked to user identity**.
  - Everything else (chats, prompts, photos, audio, generated images, model files) stays 100% on-device. No analytics, ads, crash-reporting SDKs, or user accounts.

### AI-Generated Content Declaration
- **Does your app include AI-generated content features?** → **Yes** (on-device text chat and image generation using user-downloaded third-party open-weight models).
- **In-app safeguards & reporting (complies with Google Play `answer/13985936`):**
  - Every completed AI-generated text reply and generated image includes an in-app **Report AI output** (flag) dialog that lets users select a reason (*Harmful or dangerous*, *Hate speech or harassment*, *Sexually explicit*, *Inaccurate or other issue*), optionally add a short note, optionally remove the output locally, and **submit the report directly to the developer without leaving the app** (HTTPS `POST` to `/api/report`, delivered privately to the developer via Telegram).
  - **About & device** and the Privacy Policy clearly disclose that outputs are generated locally by third-party open-weight models and may be inaccurate.
  - Keep all store listing text, screenshots, and demo prompts strictly safe-for-work.

### Foreground Service (`FGS`) Declarations & Demo Videos
Play Console requires a written justification and a short (~15–30 s) screen-recording video for each declared FGS type:

1. **`FOREGROUND_SERVICE_DATA_SYNC`** (`ModelDownloadService`)
   - **Justification:** Used solely when the user explicitly initiates downloading large (100 MB – 3.9 GB) open-weight AI model files from Hugging Face and verifying their SHA-256 digests so downloads survive brief app switching and show live progress with an explicit **Pause** notification action. Implements `Service.onTimeout()` cleanly.
   - **Demo video steps:** Open **Models → Add model → Qwen3 0.6B → Install** → pull down the Android notification shade showing `RunLocal · model setup` with live progress and the **Pause** button → tap **Pause** to show the service stopping cleanly.

2. **`FOREGROUND_SERVICE_MEDIA_PROCESSING`** (`ImageGenerationService`)
   - **Justification:** Used solely when the user explicitly starts on-device Stable Diffusion image generation or image-to-image transformation in an isolated native process (`:image`), which can take 30 seconds to several minutes on mobile CPU/GPU. Displays live step progress with an explicit **Cancel** notification action and implements `Service.onTimeout()` cleanly.
   - **Demo video steps:** Select **Stable Diffusion 1.5** in Chat → send a short prompt (e.g., *"A calm mountain lake at sunrise"*) → pull down the notification shade showing `RunLocal · local image generation · step X of 20` with the **Cancel** button → return to Chat to show the generated image.

### Content Rating (IARC), Target Audience & App Access
- **Target audience:** Select **13–15, 16–17, and 18+** (or **18+** only). **Do not** select any age group under 13.
- **Content Rating (IARC):** Complete the questionnaire accurately as a utility/AI tool with local generative AI (unfiltered third-party open-weight models downloaded by the user); expect **Teen / 12+ / 16+** depending on region.
- **App Access (Reviewer instructions):**
  > No account or login is required. All features run offline once a model is downloaded. To test quickly: open the **Models** tab → **Add model** → download **Tesseract · English** (~4 MB, instant OCR test) or **Qwen3 0.6B** (~347 MB, offline text chat), then select it at the top of the **Chat** tab.

---

## 4. License & Attribution Checklist

- **Underdog Woof ([`UNDERDOG-WOOF-LICENSE`](../app/src/main/assets/licenses/UNDERDOG-WOOF-LICENSE)):** Non-Commercial License 1.0. Because RunLocal is a free, non-monetized open-source app and does not bundle Woof weights (users optionally download them), keep the `"Voice by Underdog Woof"` attribution in both the Play Store description and in-app. If you ever publish under a for-profit company account or monetize RunLocal, either obtain a commercial license from `license@conway.tech` or exclude Woof from the Play build.
- **In-app open-source notices:** All bundled licenses under `app/src/main/assets/licenses/` are viewable offline via **Chat → ☰ → About & device → Open-source licenses**.

---

## 5. Pre-Production Rollout Checklist

- [x] Verify `https://07rjain.github.io/runlocal/privacy.html` loads over HTTPS after pushing `main`.
- [x] Capture 4–6 clean phone screenshots and the 2 short FGS demo videos.
- [x] Upload the first signed `runlocal-1.1.1-play.aab` (`versionCode = 24`) to Play Console, complete all 12 App content & store setup declarations, and publish **Closed testing - Alpha** (`Policy status: No issues found`).
- [x] Configure self-joinable **Google Group** tester access for **Closed testing - Alpha** so community testers can join without manual email entry:
  - **Google Group:** `runlocal-testers@googlegroups.com` (`https://groups.google.com/g/runlocal-testers` — anyone on the web can join; only managers can post or view members/emails)
  - **Opt-in (Web):** `https://play.google.com/apps/testing/app.pocket.local`
  - **Install (Android):** `https://play.google.com/store/apps/details?id=app.pocket.local`
- [ ] Complete physical ARM64 phone acceptance in [`V1-READINESS.md`](../V1-READINESS.md) (CPU/GPU chat, image generation, OCR, speech/transcription, world model, low-RAM & thermal checks) and inspect Play's automated **Pre-Launch Report**.
- [ ] Configure the `play-store` GitHub environment + `GOOGLE_PLAY_SERVICE_ACCOUNT_JSON` secret so subsequent published GitHub Releases upload automatically.
- [ ] Run **Closed testing - Alpha** with at least **12 opted-in testers for 14 continuous days**, then click **Apply for production** in Play Console.
