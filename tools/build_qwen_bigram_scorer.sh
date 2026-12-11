#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$REPO_ROOT"

FORCE=0
if [ "${1:-}" = "--force" ]; then
    FORCE=1
fi

OUT_BIN="$REPO_ROOT/tools/qwen_bigram_scorer"
SRC_CC="$REPO_ROOT/tools/qwen_bigram_scorer.cc"
BUILD_DIR="$REPO_ROOT/tools/llama_bin/host_build"

if [ "$FORCE" -eq 0 ] && [ -x "$OUT_BIN" ] && [ "$OUT_BIN" -nt "$SRC_CC" ]; then
    echo "tools/qwen_bigram_scorer is up-to-date."
    exit 0
fi

./tools/setup_native_deps.sh

LLAMA_SRC="$REPO_ROOT/tools/llama_cpp_src"
LIB_LLAMA="$BUILD_DIR/src/libllama.a"
LIB_GGML="$BUILD_DIR/ggml/src/libggml.a"
LIB_GGML_CPU="$BUILD_DIR/ggml/src/libggml-cpu.a"
LIB_GGML_BASE="$BUILD_DIR/ggml/src/libggml-base.a"

if [ "$FORCE" -eq 1 ] || [ ! -f "$LIB_LLAMA" ] || [ ! -f "$LIB_GGML" ] || [ ! -f "$LIB_GGML_CPU" ] || [ ! -f "$LIB_GGML_BASE" ]; then
    mkdir -p "$BUILD_DIR"
    CMAKE_GEN_ARGS=()
    if command -v ninja >/dev/null 2>&1; then
        CMAKE_GEN_ARGS=(-G Ninja)
    fi
    GGML_NATIVE="${GGML_NATIVE:-OFF}"
    CMAKE_ARCH_ARGS=("-DGGML_NATIVE=${GGML_NATIVE}")
    ARCH_NAME="$(uname -m)"
    if [ "${GGML_NATIVE}" = "OFF" ] && { [ "${ARCH_NAME}" = "x86_64" ] || [ "${ARCH_NAME}" = "amd64" ]; }; then
        CMAKE_ARCH_ARGS+=(
            -DGGML_SSE42=ON
            -DGGML_AVX=ON
            -DGGML_AVX2=ON
            -DGGML_FMA=ON
            -DGGML_F16C=ON
            -DGGML_BMI2=ON
        )
    fi
    cmake -S "$LLAMA_SRC" -B "$BUILD_DIR" "${CMAKE_GEN_ARGS[@]}" \
        -DCMAKE_BUILD_TYPE=Release \
        -DBUILD_SHARED_LIBS=OFF \
        -DLLAMA_BUILD_COMMON=OFF \
        -DLLAMA_BUILD_EXAMPLES=OFF \
        -DLLAMA_BUILD_SERVER=OFF \
        -DLLAMA_BUILD_TESTS=OFF \
        -DLLAMA_BUILD_TOOLS=OFF \
        -DGGML_OPENMP=ON \
        "${CMAKE_ARCH_ARGS[@]}"

    JOBS="$(nproc 2>/dev/null || echo 4)"
    cmake --build "$BUILD_DIR" --target llama ggml ggml-cpu ggml-base -j"$JOBS"
fi

TMP_BIN="${OUT_BIN}.tmp"
g++ -O3 -std=c++17 -fopenmp \
    -I"$LLAMA_SRC/include" \
    -I"$LLAMA_SRC/ggml/include" \
    "$SRC_CC" \
    "$LIB_LLAMA" \
    "$LIB_GGML" \
    "$LIB_GGML_CPU" \
    "$LIB_GGML_BASE" \
    -lpthread -lm -ldl \
    -o "$TMP_BIN"

chmod +x "$TMP_BIN"
mv "$TMP_BIN" "$OUT_BIN"
echo "Built $OUT_BIN"
