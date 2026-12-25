---
id: ADR-0002
status: accepted
date: 2026-12-25
contexts: [kanakanji, reranking, vocabulary]
---

# ADR-0002: Anti-Anecdotal Tuning & Corpus-Driven Costing

## Context
Manually tweaking individual unigram word costs to fix isolated conversion bugs causes brittle regressions elsewhere and prevents reproducible dictionary rebuilds.

## Decision
- Never manually alter word costs, insert arbitrary words into `registerCanonicalVocabulary()`, or add ad-hoc penalty entries based on isolated anecdotal observations.
- Derive lexical costs systematically from corpus statistics (e.g., Mozc OSS corpus-trained CRF weights and reproducible dictionary pipelines).
- Handle contextual and semantic disambiguation through principled language modeling (on-device SLM re-ranking) rather than hand-coded unigram patches.

## Enforcement
- Code review checklist in `.github/pull_request_template.md`.
- Offline conversion evaluation scripts under `tools/mozc_eval/` and `tools/eval/`.
