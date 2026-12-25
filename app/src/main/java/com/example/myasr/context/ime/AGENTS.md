# IME & UI Context Instructions (`context/ime/`)

Read alongside root [`AGENTS.md`](../../../../../../../../../AGENTS.md) and [`docs/ui_design_and_simplicity_guidelines.md`](../../../../../../../../../docs/ui_design_and_simplicity_guidelines.md).

## Rules
1. **PRD / JTBD / CUJ First**: Before any UI, layout, navigation, or IME interaction change, create/update a PRD (`docs/prd_and_design_*.md`) with explicit Jobs to be Done and Critical User Journeys.
2. **3-Tab Structure & Progressive Disclosure**: Preserve `MainActivity`'s v2 3-tab structure (Home / Settings / Data). Collapse advanced/developer controls by default and prefer optimal code defaults over extra UI knobs. Delete dead UI resources immediately.
3. **DMN & Alloy Sync ([ADR-0003](../../../../../../../../../docs/adr/0003-ddd-konsist-dmn-alloy-guardrails.md))**: Model decision logic in declarative DMN `DecisionTable` / `DecisionModel` outside Android UI, update corresponding `.als` specs in `app/src/test/resources/alloy/`, and sync `docs/ddd/dmn_decision_models.md` + `docs/ddd/alloy_formal_verification.md`.
4. **Punctuation Non-Regression ([ADR-0004](../../../../../../../../../docs/adr/0004-voice-punctuation-boundary-contract.md))**: Changes touching IME voice/touch arbitration must pass `JapanesePunctuationEvaluationTest` 100%.

## Verification
- Tier 1: `just test-unit`, `just test-punctuation`, `just test-alloy`
- Tier 2 (when ADB targets attached): `just deploy-verify` + `screencap` / `dumpsys window windows`
