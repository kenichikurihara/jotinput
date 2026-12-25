---
id: ADR-0004
status: accepted
date: 2026-12-25
contexts: [speech, ime]
---

# ADR-0004: Voice Punctuation & Instant Sentence Boundary Contract

## Context
Japanese spoken punctuation commands (`てん`, `まる`, `から`, etc.) collide with common nouns and expressions (`天気`, `満点`, `まるで`, `ですから`). Latency regressions also break pause-free dictation.

## Decision
- Any change touching ASR, VAD, punctuation, or IME must preserve 100% pass rate on `JapanesePunctuationEvaluationTest` (67+ unit tests).
- Never weaken vocabulary false-positive protection rules.
- Keep micro-pause flush threshold ≤ 200 ms and continuous sentence pacing ≤ 2400 ms.

## Reference & Enforcement
- Criteria: [`../punctuation_and_voice_boundary_evaluation_criteria.md`](../punctuation_and_voice_boundary_evaluation_criteria.md)
- Formal spec: `app/src/test/resources/alloy/japanese_punctuation_comma_safety.als`
- Command: `just test-punctuation`
