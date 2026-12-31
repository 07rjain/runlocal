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
deps="$root/third_party/android-adapters"
read -r sherpa_rev sherpa_sha < <(awk '$1=="sherpa-onnx-android" {print $2,$3}' "$root/native-deps.lock")
read -r ort_rev ort_sha < <(awk '$1=="onnxruntime-android" {print $2,$3}' "$root/native-deps.lock")
if [[ ! -f "$deps/sherpa/.runlocal-revision" || $(cat "$deps/sherpa/.runlocal-revision") != "$sherpa_rev" ]]; then
    download "https://codeload.github.com/k2-fsa/sherpa-onnx/tar.gz/$sherpa_rev" "$sherpa_sha" "$scratch/sherpa.tar.gz"
    mkdir "$scratch/sherpa"
    tar xzf "$scratch/sherpa.tar.gz" --strip-components=1 -C "$scratch/sherpa"
    echo "$sherpa_rev" > "$scratch/sherpa/.runlocal-revision"
    if [[ -e "$deps/sherpa" ]]; then echo "Move the existing sherpa source aside first." >&2; exit 1; fi
    mv "$scratch/sherpa" "$deps/sherpa"
fi
if [[ ! -f "$deps/ort/.runlocal-revision" || $(cat "$deps/ort/.runlocal-revision") != "$ort_rev" ]]; then
    download "https://github.com/csukuangfj/onnxruntime-libs/releases/download/v$ort_rev/onnxruntime-android-$ort_rev.zip" "$ort_sha" "$scratch/ort.zip"
    unzip -q "$scratch/ort.zip" -d "$scratch/ort"
    ort="$scratch/ort"
    if [[ -d "$ort/onnxruntime-android-$ort_rev" ]]; then ort="$ort/onnxruntime-android-$ort_rev"; fi
    test -f "$ort/headers/onnxruntime_c_api.h"
    echo "$ort_rev" > "$ort/.runlocal-revision"
    if [[ -e "$deps/ort" ]]; then echo "Move the existing ort directory aside first." >&2; exit 1; fi
    mv "$ort" "$deps/ort"
fi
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

llama_commit=0cac1220e35a25fcfbe58e115ee2282a2de76142
llama_path="$root/third_party/llama.cpp"
if [[ ! -f "$llama_path/.runlocal-revision" ]] || [[ "$(cat "$llama_path/.runlocal-revision")" != "$llama_commit" ]]; then
    if [[ -e "$llama_path" ]]; then
        echo "Move the existing llama.cpp directory aside before changing its revision." >&2
        exit 1
    fi
    download "https://codeload.github.com/ggml-org/llama.cpp/tar.gz/$llama_commit" \
        cc79fd9bbe83c9d2fe407ac41eacca3d189083ececdc9f5f075f77c8e6e6e0f2 "$scratch/llama.tar.gz"
    mkdir "$scratch/llama"
    tar xzf "$scratch/llama.tar.gz" --strip-components=1 -C "$scratch/llama"
    printf '%s\n' "$llama_commit" > "$scratch/llama/.runlocal-revision"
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
