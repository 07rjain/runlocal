#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
scratch="$(mktemp -d "$root/third_party/.adapters-XXXXXX")"
trap 'rm -rf "$scratch"' EXIT

download() {
    local url="$1" digest="$2" output="$3"
    if [[ -f "$output" ]] && printf '%s  %s\n' "$digest" "$output" | sha256sum --check --status; then
        return
    fi
    curl --fail --location --silent --show-error --retry 2 "$url" -o "$scratch/download"
    printf '%s  %s\n' "$digest" "$scratch/download" | sha256sum --check --status
    mv "$scratch/download" "$output"
}

mkdir -p "$root/third_party/android-adapters"
download 'https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.3/sherpa-onnx-2.0.3.aar' \
    4c766e2e74c9d33d595338c21fe3b305c73ba45d47e96a235675c33142a2ec50 "$root/third_party/android-adapters/sherpa.aar"
download 'https://jitpack.io/com/github/adaptech-cz/tesseract4android/tesseract4android/4.9.0/tesseract4android-4.9.0.aar' \
    bce5d6413a1a5ae3d7240033fbbc851ba3217d0a08d9769400e17a077f42cb2a "$root/third_party/android-adapters/tesseract.aar"

opencl_version=2024.10.24
opencl_path="$root/third_party/opencl-headers"
if [[ ! -f "$opencl_path/.runlocal-revision" ]] || [[ "$(cat "$opencl_path/.runlocal-revision")" != "$opencl_version" ]]; then
    if [[ -e "$opencl_path" ]]; then
        echo "Move the existing opencl-headers directory aside before changing its revision." >&2
        exit 1
    fi
    download "https://codeload.github.com/KhronosGroup/OpenCL-Headers/tar.gz/refs/tags/v$opencl_version" \
        159f2a550592bae49859fee83d372acd152328fdf95c0dcd8b9409f8fad5db93 "$scratch/opencl-headers.tar.gz"
    mkdir "$scratch/opencl-headers"
    tar xzf "$scratch/opencl-headers.tar.gz" --strip-components=1 -C "$scratch/opencl-headers"
    printf '%s\n' "$opencl_version" > "$scratch/opencl-headers/.runlocal-revision"
    mv "$scratch/opencl-headers" "$opencl_path"
fi

vulkan_version=1.4.304
vulkan_path="$root/third_party/vulkan-headers"
if [[ ! -f "$vulkan_path/.runlocal-revision" ]] || [[ "$(cat "$vulkan_path/.runlocal-revision")" != "$vulkan_version" ]]; then
    if [[ -e "$vulkan_path" ]]; then
        echo "Move the existing vulkan-headers directory aside before changing its revision." >&2
        exit 1
    fi
    download "https://codeload.github.com/KhronosGroup/Vulkan-Headers/tar.gz/refs/tags/v$vulkan_version" \
        5e1a06b3f27e7581b55d1dea176fd97ee0a2f299406db2f437c1d2f297ceba5b "$scratch/vulkan-headers.tar.gz"
    mkdir "$scratch/vulkan-headers"
    tar xzf "$scratch/vulkan-headers.tar.gz" --strip-components=1 -C "$scratch/vulkan-headers"
    printf '%s\n' "$vulkan_version" > "$scratch/vulkan-headers/.runlocal-revision"
    mv "$scratch/vulkan-headers" "$vulkan_path"
fi

spirv_version=vulkan-sdk-1.4.304.0
spirv_path="$root/third_party/spirv-headers"
if [[ ! -f "$spirv_path/.runlocal-revision" ]] || [[ "$(cat "$spirv_path/.runlocal-revision")" != "$spirv_version" ]]; then
    if [[ -e "$spirv_path" ]]; then
        echo "Move the existing spirv-headers directory aside before changing its revision." >&2
        exit 1
    fi
    download "https://codeload.github.com/KhronosGroup/SPIRV-Headers/tar.gz/refs/tags/$spirv_version" \
        162b864ebaf339d66953fc2c4ad974bc4f453e0f04155cd3755a85e33f408eee "$scratch/spirv-headers.tar.gz"
    mkdir "$scratch/spirv-headers"
    tar xzf "$scratch/spirv-headers.tar.gz" --strip-components=1 -C "$scratch/spirv-headers"
    printf '%s\n' "$spirv_version" > "$scratch/spirv-headers/.runlocal-revision"
    mv "$scratch/spirv-headers" "$spirv_path"
fi

llama_commit=1f1e6cb26a478c772d8d1c1d456f62ecd1a3be6c
llama_revision="${llama_commit}-loyal-v1"
llama_path="$root/third_party/llama.cpp"
if [[ ! -f "$llama_path/.runlocal-revision" ]] || [[ "$(cat "$llama_path/.runlocal-revision")" != "$llama_revision" ]]; then
    if [[ -e "$llama_path" ]]; then
        echo "Move the existing llama.cpp directory aside before changing its revision." >&2
        exit 1
    fi
    download "https://codeload.github.com/ggml-org/llama.cpp/tar.gz/$llama_commit" \
        b529c6955021d857770c66827abf3139377442f1ac0245ba75031cfd772691e1 "$scratch/llama.tar.gz"
    mkdir "$scratch/llama"
    tar xzf "$scratch/llama.tar.gz" --strip-components=1 -C "$scratch/llama"
    (
        cd "$scratch/llama"
        git apply "$root/patches/llama-cpp-explicit-post.patch"
        git apply "$root/patches/llama-cpp-android-mmap.patch"
    )
    printf '%s\n' "$llama_revision" > "$scratch/llama/.runlocal-revision"
    mv "$scratch/llama" "$llama_path"
fi

poly_commit=cbb613499adcda2d3039861c7d347c902e60fbd0
poly_path="$root/third_party/polyg2p"
if [[ ! -f "$poly_path/.runlocal-revision" ]] || [[ "$(cat "$poly_path/.runlocal-revision")" != "$poly_commit" ]]; then
    if [[ -e "$poly_path" ]]; then
        echo "Move the existing polyg2p directory aside before changing its revision." >&2
        exit 1
    fi
    download "https://codeload.github.com/maxmelichov/polyg2p/tar.gz/$poly_commit" \
        d4acfdfd4b90dac2100b37113efbef0e16c2aa2fb9212e5a76f0539aebd2b4d2 "$scratch/poly.tar.gz"
    mkdir "$scratch/poly"
    tar xzf "$scratch/poly.tar.gz" --strip-components=1 -C "$scratch/poly"
    printf '%s\n' "$poly_commit" > "$scratch/poly/.runlocal-revision"
    mv "$scratch/poly" "$poly_path"
fi
# GitHub Android CI and local builds use the Rust standard library for the supported Android ABIs.
rustup target add aarch64-linux-android x86_64-linux-android
