---
id: ADR-0001
status: accepted
date: 2026-12-25
contexts: [provisioning, kanakanji, speech, reranking, english]
---

# ADR-0001: Model & Lexicon Decoupling (Download-Only APK)

## Context
Bundling neural models (ASR, SLM, VAD) and multi-million-word dictionaries inside the Android APK bloats installs, slows CI/CD, and complicates lexicon licensing isolation.

## Decision
- **Prohibited in `app/src/main/assets/`**: All neural models (ONNX, GGUF, TFLite) and large word dictionaries (SudachiDict, Wikipedia, place/personal names).
- **Required Exception**: `app/src/main/assets/mozc/connection_data.bin` (~14.28 MB) is bundled to guarantee deterministic Mozc 2D bigram transition costs out-of-the-box.
- Load models and large lexicons from device storage (`context.getExternalFilesDir(null)` / `context.filesDir`) via HTTPS on-demand downloaders with progress UI.
- Keep target APK size ≤ 110 MB.

## Enforcement
- `.githooks/pre-commit` blocks any staged file under `app/src/main/assets/` other than `connection_data.bin`.
- Developer/test copies live under `tools/models/`, `tools/mozc_dict/`, or `app/src/test/resources/`.
