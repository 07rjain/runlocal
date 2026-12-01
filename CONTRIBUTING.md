# Contributing

RunLocal application source is licensed under Apache-2.0 (see LICENSE and NOTICE). Contributions are made under that license. Dependency and model licenses remain separate.

You can help by reporting a reproducible bug, improving the docs or website, adding a compatible model to the catalog, or fixing the Android app. For bugs, [open an issue](https://github.com/07rjain/runlocal/issues) with the RunLocal version, phone model, Android version, and steps to reproduce.

Read [AGENTS.md](AGENTS.md) for architecture and implementation invariants. The [build guide](README.md#build-and-verify) lists the Android toolchain and pinned native dependencies. [RELEASING.md](RELEASING.md) covers APK publication.

## Open a pull request

1. Fork [07rjain/runlocal](https://github.com/07rjain/runlocal/fork) and clone your fork. Start a branch from the latest upstream `main`.

   ```sh
   git clone https://github.com/YOUR_USERNAME/runlocal.git
   cd runlocal
   git remote add upstream https://github.com/07rjain/runlocal.git
   git fetch upstream
   git switch -c my-change upstream/main
   ```

2. Make one focused change. Run the relevant checks and inspect `git diff` before staging the files you changed. Commit and push your branch to your fork with `git push -u origin my-change`.
3. On GitHub, open a pull request from your fork’s branch into `07rjain/runlocal:main`. Give it a clear title and describe the change, how you tested it, and any remaining limits. Link the related issue if there is one. Check the **Android checks** workflow and address review feedback by pushing to the same branch. [GitHub guide to opening a PR from a fork](https://docs.github.com/en/pull-requests/collaborating-with-pull-requests/proposing-changes-to-your-work-with-pull-requests/creating-a-pull-request-from-a-fork)

## Add a model with an existing adapter

1. Choose a public, ungated Hugging Face model export that meets a shipped adapter’s requirements. For chat, use a compatible generic `.litertlm` export or a complete single-file instruct GGUF with a chat template supported by llama.cpp. Qwen3 thinking has its own LiteRT-LM recipe. Check the exact file, license, documented CPU/GPU support, and minimum runtime requirements. See the [adapter inventory](docs/MODEL-CATALOG.md#adapter-inventory).
2. Generate the pinned entry with `scripts/catalog_entry.py`. Give it a unique lowercase ID. The script resolves the exact revision, file size, and SHA-256. Set `--experimental` until the exact export passes a phone test. Only use `--gpu` on a LiteRT-LM export with documented GPU support. This example generates an entry for the Qwen2.5 0.5B Q4_K_M variant:

   ```sh
   python3 scripts/catalog_entry.py Qwen/Qwen2.5-0.5B-Instruct-GGUF \
     qwen2.5-0.5b-instruct-q4_k_m.gguf --runtime llama-gguf-v1 \
     --revision 9217f5db79a29953eb74d5343926648285ec7e67 \
     --id qwen25-05b-q4-k-m --title "Qwen2.5 0.5B Q4_K_M" \
     --summary "Compact CPU chat model." --license "Apache 2.0" --experimental
   ```

3. Add the generated object to the `models` array in [model-catalog.json](app/src/main/assets/model-catalog.json). Keep `schemaVersion` at `1`. For speech, OCR, image recipes, or Qwen3 thinking, use the exact catalog fields and file roles from the [catalog guide](docs/MODEL-CATALOG.md#add-a-compatible-model).
4. After the [build setup](README.md#build-and-verify), run the catalog test:

   ```sh
   ./gradlew :app:testDebugUnitTest --tests app.pocket.local.ModelCatalogTest \
     -Prunlocal.abis=arm64-v8a --max-workers=2
   ```

   If you have a compatible Android device, build with `:app:assembleDebug` and `-Prunlocal.repository=` to test the edited catalog bundled in the APK. Download the exact model while online, then try it offline. For chat, send a prompt and a follow-up. Include the phone and Android version, processor used, and result in your PR. If you only ran CI or host tests, say so.
5. Open the PR with the model card and license links, adapter ID, exact file and revision, download size, and test results. A compatible new listing is a catalog change. Once it merges to `main`, users with the adapter can find it through **Models → Add model → Refresh catalog**. A new execution contract requires an app adapter and a new APK.

## Development checks

Use the pinned native dependencies and build commands in README.md. Keep the Chat/Models structure, run inference locally, and do not add analytics, accounts, prompt uploads, or network inference as a fallback. Model setup network requests must remain user initiated. Disclosed, disableable release checks may read public GitHub metadata only.

New runtime/model support needs explicit architecture checks, bounded file parsing, storage/RAM handling, and a clear unsupported-model error. Model discovery must preserve originals and Android storage boundaries. Retain immutable download revisions, publisher-hash verification, pause/resume, and cached-file reuse.

For app changes, run the relevant unit tests, `:app:assembleDebug`, and `:app:lintDebug`. Conversation changes need isolation, restart, and failure coverage. Record physical-device checks separately from host tests. Follow [V1-READINESS.md](V1-READINESS.md) for release acceptance. For website changes, run `python3 scripts/check_website.py website`.

Never commit signing keys, credentials, local.properties, model weights, private chats, generated images, or build outputs. Distribute APKs through release artifacts after running scripts/package_apk.py. Do not change the app ID or break persisted data without an explicit migration.
