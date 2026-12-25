# Architectural Decision Records (`docs/adr/`)

Concise, single-topic ADRs extracted from core project policies and [`../findings_and_decisions.md`](../findings_and_decisions.md) (320 KB historical monolith). Agents should read these short ADRs instead of loading the entire historical log.

| ID | Title | Status |
| --- | --- | --- |
| [ADR-0001](0001-model-lexicon-decoupling.md) | Model & Lexicon Decoupling (Download-Only APK) | Accepted |
| [ADR-0002](0002-anti-anecdotal-corpus-tuning.md) | Anti-Anecdotal Tuning & Corpus-Driven Costing | Accepted |
| [ADR-0003](0003-ddd-konsist-dmn-alloy-guardrails.md) | DDD Boundaries, Konsist, DMN & Alloy Formal Verification | Accepted |
| [ADR-0004](0004-voice-punctuation-boundary-contract.md) | Voice Punctuation & Instant Sentence Boundary Contract | Accepted |
| [ADR-0005](0005-dual-tier-verification-and-pr-ci-gate.md) | Two-Tier Verification & Mandatory Pre-Merge PR CI Gate | Accepted |

## Creating a New ADR
1. Copy the frontmatter format (`id`, `status`, `date`, `contexts`).
2. Keep each ADR concise (≤ 60 lines): Context → Decision → Consequences → Enforcement.
3. Link the ADR from [`../manifest.yaml`](../manifest.yaml).
