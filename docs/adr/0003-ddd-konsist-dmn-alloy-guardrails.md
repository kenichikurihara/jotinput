---
id: ADR-0003
status: accepted
date: 2026-12-25
contexts: [shared, kanakanji, reranking, speech, english, vocabulary, provisioning, ime, clipboard]
---

# ADR-0003: DDD Boundaries, Konsist, DMN & Alloy Formal Verification

## Context
As JotInput grew across Kotlin, native C++, and Android UI layers, implicit cross-context dependencies and imperative decision logic increased regression risk for both humans and AI agents.

## Decision
- Organize production code into `shared/` (Shared Kernel) and 8 Bounded Contexts under `context/`.
- Keep `domain` and `shared` layers independent of `infrastructure`, `presentation`, and Android UI (`android.view.*`, `android.widget.*`).
- Express complex arbitration and UI decision rules as declarative DMN `DecisionTable` / `DecisionModel` definitions outside Android UI.
- Formally specify state transitions and safety invariants in Alloy 6 (`.als`) under `app/src/test/resources/alloy/`.

## Enforcement
- `DddArchitectureKonsistTest` runs automatically in `./gradlew testDebugUnitTest` (enforcing purity, placement, test coverage, and `docs/ddd/` sync).
- `AlloyVerificationTest` auto-discovers and verifies every `.als` spec in CI.
