---
name: ui-spec-to-dmn-alloy
description: Workflow for UI/IME changes in JotInput: author PRD with JTBD/CUJ, model decisions in DMN, verify state safety in Alloy 6, and sync docs/ddd/ before coding.
---

# UI Spec -> DMN -> Alloy Workflow

Use this playbook before making any change to `MainActivity`, `OnboardingActivity`, `DictionaryActivity`, `VoiceInputMethodService`, `FlickKeyboardView`, or IME candidate UI.

## Steps
1. **Author / update PRD** under `docs/prd_and_design_<feature>.md` with:
   - Explicit **JTBD** (context, trigger, motivation, expected outcome).
   - Explicit **CUJ** (step-by-step flow and edge cases).
   - Non-goals and progressive disclosure plan (keep `MainActivity` 3-tab structure: Home / Settings / Data; collapse advanced knobs by default).
2. **Model decision logic with DMN**:
   - Place declarative `DecisionTable` / `DecisionModel` rules in the appropriate `..domain..` package (zero `android.view.*` or `android.widget.*` imports).
   - Exercise every new `DecisionModel` / `Judgement` in unit tests.
   - Update `docs/ddd/dmn_decision_models.md` with the exact `decisionTable(name = "...")` string.
3. **Model state transitions with Alloy 6**:
   - Add or update `.als` spec in `app/src/test/resources/alloy/`.
   - Document the `.als` filename and invariants in `docs/ddd/alloy_formal_verification.md`.
4. **Verify**:
   - `just test-contract` (Konsist doc sync & purity checks)
   - `just test-alloy` (`AlloyVerificationTest`)
   - `just test-punctuation` (when touching IME voice/touch arbitration)
   - Remove dead XML layouts/resources immediately.
