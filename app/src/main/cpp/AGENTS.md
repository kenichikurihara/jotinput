# Native C++ / NDK Instructions (`app/src/main/cpp/`)

Read alongside root [`AGENTS.md`](../../../../AGENTS.md). Applies to `llama.cpp` SLM reranker, FUTO swipe engine, and English spell engine.

## Rules
1. **Toolchain**: Android NDK `26.3.11579264`, CMake, static self-contained linking (no OpenMP runtime dependency; see `Finding 10` in `docs/findings_and_decisions.md`).
2. **16 KB ELF Page Alignment (Mandatory)**: Preserve `-Wl,-z,max-page-size=16384` for Android 15+ `arm64-v8a` compatibility. CI verifies this on every release build.
3. **JNI Memory Safety**: Validate array lengths, check null/exception state, and avoid throwing across JNI boundaries. Release local refs inside loops.
4. **Formatting**: Follow root [`.clang-format`](../../../../.clang-format) (`clang-format --dry-run --Werror` on touched files).
5. **Latency Budget**: Preserve sub-millisecond KV-cache rollback (`llama_memory_seq_rm`) and avoid heap allocations on per-keystroke hot paths.

## Verification
- `just build-debug` (compiles native `.so` libraries via CMake/NDK)
- Benchmarks live in `tools/bench_*.cc` (run offline when tuning reranking or swipe logic)
