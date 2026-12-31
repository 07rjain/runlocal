#!/usr/bin/env bash
# Build the JNI bridge and Kotlin bindings from the same pinned revision.
set -euo pipefail
root=$1
ndk=$2
abi=$3
out=$4
deps="$root/third_party/android-adapters"
build="$out/build-$abi"
export SHERPA_ONNXRUNTIME_INCLUDE_DIR="$deps/ort/headers"
export SHERPA_ONNXRUNTIME_LIB_DIR="$deps/ort/jni/$abi"
test -f "$SHERPA_ONNXRUNTIME_LIB_DIR/libonnxruntime.so"
# Kaldifst uses LINK_LIBRARY, introduced in CMake 3.24. Android SDK 3.22 is too old.
cmake_bin=${SHERPA_CMAKE:-/usr/bin/cmake}
if [[ ! -x "$cmake_bin" ]]; then cmake_bin=cmake; fi
"$cmake_bin" -S "$deps/sherpa" -B "$build" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="$abi" -DANDROID_PLATFORM=android-31 \
    -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=ON \
    -DSHERPA_ONNX_ENABLE_WEBSOCKET=OFF -DSHERPA_ONNX_ENABLE_TTS=ON -DSHERPA_ONNX_ENABLE_JNI=ON \
    -DSHERPA_ONNX_ENABLE_SPEAKER_DIARIZATION=OFF -DSHERPA_ONNX_ENABLE_BINARY=OFF \
    -DSHERPA_ONNX_ENABLE_PYTHON=OFF -DSHERPA_ONNX_ENABLE_TESTS=OFF \
    -DSHERPA_ONNX_ENABLE_CHECK=OFF -DSHERPA_ONNX_ENABLE_PORTAUDIO=OFF \
    -DSHERPA_ONNX_LINK_LIBSTDCPP_STATICALLY=OFF -DSHERPA_ONNX_ENABLE_C_API=OFF
"$cmake_bin" --build "$build" --target sherpa-onnx-jni --parallel 4
mkdir -p "$out/jni/$abi"
cp "$build/lib/libsherpa-onnx-jni.so" "$SHERPA_ONNXRUNTIME_LIB_DIR/libonnxruntime.so" "$out/jni/$abi/"
