#!/bin/bash
# Sets up native build dependencies (llama.cpp source and onnxruntime prebuilts)
set -e

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$REPO_ROOT"

echo "=== Setting up native build dependencies ==="

LLAMA_CPP_COMMIT="279ba5e94eafd82b0ef120dcfae8ba09af4ddc12"

# 1. llama.cpp source (pinned to verified commit SHA for supply-chain integrity)
if [ ! -d "tools/llama_cpp_src/.git" ]; then
    echo "Fetching pinned llama.cpp ($LLAMA_CPP_COMMIT)..."
    rm -rf tools/llama_cpp_src
    mkdir -p tools/llama_cpp_src
    git -C tools/llama_cpp_src init -q
    git -C tools/llama_cpp_src remote add origin https://github.com/ggml-org/llama.cpp.git
    git -C tools/llama_cpp_src fetch --depth 1 origin "$LLAMA_CPP_COMMIT"
    git -C tools/llama_cpp_src checkout -q --detach FETCH_HEAD
else
    CURRENT_COMMIT="$(git -C tools/llama_cpp_src rev-parse HEAD 2>/dev/null || true)"
    if [ "$CURRENT_COMMIT" != "$LLAMA_CPP_COMMIT" ]; then
        echo "Updating llama.cpp to pinned commit $LLAMA_CPP_COMMIT..."
        git -C tools/llama_cpp_src fetch --depth 1 origin "$LLAMA_CPP_COMMIT"
        git -C tools/llama_cpp_src checkout -q --detach FETCH_HEAD
    fi
fi

# 2. Extract onnxruntime from bundled sherpa-onnx AAR
mkdir -p tools/models/futo_swipe/lib/arm64-v8a tools/models/futo_swipe/lib/x86_64
if [ ! -f "tools/models/futo_swipe/lib/arm64-v8a/libonnxruntime.so" ]; then
    echo "Extracting arm64-v8a libonnxruntime.so from sherpa-onnx.aar..."
    unzip -p app/libs/sherpa-onnx-1.13.8.aar jni/arm64-v8a/libonnxruntime.so > tools/models/futo_swipe/lib/arm64-v8a/libonnxruntime.so
fi
if [ ! -f "tools/models/futo_swipe/lib/x86_64/libonnxruntime.so" ]; then
    echo "Extracting x86_64 libonnxruntime.so from sherpa-onnx.aar..."
    unzip -p app/libs/sherpa-onnx-1.13.8.aar jni/x86_64/libonnxruntime.so > tools/models/futo_swipe/lib/x86_64/libonnxruntime.so
fi

echo "=== Native dependencies ready ==="
