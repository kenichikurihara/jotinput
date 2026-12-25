# AGENTS.md — JotInput Agent Instructions (Router)

This file is the **single source of truth** for AI coding agents working on **JotInput** (Japanese & English 100% on-device Android IME). Keep it concise; load task-specific context on demand via [`docs/manifest.yaml`](docs/manifest.yaml), [`docs/adr/`](docs/adr/README.md), and scoped `AGENTS.md` files.

## Repository Map

- `app/src/main/java/com/example/myasr/` — Android entrypoints (`MainActivity`, `VoiceInputMethodService`, `DictionaryActivity`, `OnboardingActivity`, `AsrApp`)
- `core-shared/src/main/kotlin/com/example/myasr/shared/` — Pure JVM `:core-shared` module (Shared Kernel, DMN engine, `DomainEventBus`)
- `app/src/main/java/com/example/myasr/context/<ctx>/` — 8 Bounded Contexts: `kanakanji`, `reranking`, `speech`, `english`, `vocabulary`, `provisioning`, `ime`, `clipboard`
- `app/src/main/cpp/` — Native NDK C++ engines (`llama.cpp` SLM reranker, FUTO swipe, English spell engine)
- `app/src/test/resources/alloy/` — Alloy 6 formal specs (auto-discovered by [`AlloyVerificationTest`](app/src/test/java/com/example/myasr/formal/AlloyVerificationTest.kt))
- `docs/manifest.yaml` — Machine-readable index mapping contexts/tasks to active specs, ADRs, Alloy specs, and checks
- `docs/adr/` — Accepted Architectural Decision Records (concise replacements for reading the full 320 KB [`docs/findings_and_decisions.md`](docs/findings_and_decisions.md))
- `docs/ddd/` — DDD Context Map, DMN DecisionTable catalog, Alloy verification index
- `tools/` & `eval/` — Dictionary builders, benchmarks, offline evaluation suites
- `.agents/skills/` — Reusable multi-step agent playbooks

### Scoped Instructions (Read Only When Editing Those Areas)
- [`core-shared/AGENTS.md`](core-shared/AGENTS.md) (Pure JVM Shared Kernel)
- [`app/src/main/cpp/AGENTS.md`](app/src/main/cpp/AGENTS.md) (NDK / 16KB ELF / JNI)
- [`app/src/main/java/com/example/myasr/context/kanakanji/AGENTS.md`](app/src/main/java/com/example/myasr/context/kanakanji/AGENTS.md) (Mozc / Anti-Anecdotal Tuning)
- [`app/src/main/java/com/example/myasr/context/ime/AGENTS.md`](app/src/main/java/com/example/myasr/context/ime/AGENTS.md) (UI / PRD / DMN / Alloy)
- [`tools/AGENTS.md`](tools/AGENTS.md) & [`eval/AGENTS.md`](eval/AGENTS.md) (Python tooling & license isolation)

## Command Registry (`justfile`)

Prefer [`justfile`](justfile) recipes (or run the underlying command directly if `just` is unavailable):

| Task | Command |
| --- | --- |
| Fast contract + Konsist check | `just test-contract` |
| Full JVM unit tests (incl. Punctuation, Alloy, Konsist) | `just test-unit` |
| Voice punctuation evaluation | `just test-punctuation` |
| Alloy 6 formal model checks | `just test-alloy` |
| Strict microbenchmark latency gate | `just bench-strict` |
| Debug APK build | `just build-debug` |
| Multi-language lint/syntax checks | `just lint` |
| Dual-target device deploy & verify | `just deploy-verify` (`./deploy.sh --verify`) |
| PR workflow helpers | `just pr-status` / `just pr-open "<title>"` / `just pr-merge` |

## Immutable Contracts

1. **Mandatory Topic Branch, PR & Pre-Merge CI Gate** ([ADR-0005](docs/adr/0005-dual-tier-verification-and-pr-ci-gate.md))
   - Never commit or push directly to `main` (blocked by [`.githooks/pre-push`](.githooks/pre-push)).
   - Create a topic branch (`feat/<topic>`, `fix/<topic>`, `docs/<topic>`), push, and open a PR targeting `main` via `gh pr create --base main ...` (or [`./scripts/pr_ship.sh`](scripts/pr_ship.sh) `open`).
   - **Pre-merge CI/CD gate**: Wait until `Android CI` (`Build & Test`) is 100% green before merging (`gh pr merge --admin --squash --delete-branch` / `./scripts/pr_ship.sh merge`). Watch the post-merge `main` workflow (including `Publish Remote HEAD Prerelease`) to completion.
   - **CI failure feedback**: Whenever CI fails, add/enhance a local test (`./gradlew testDebugUnitTest`, Konsist, or eval) to reproduce and prevent recurrence.
   - Official `v*` tag pushes run [`.github/workflows/release.yml`](.github/workflows/release.yml).

2. **Two-Tier Verification & Dual-Target Deployment** ([ADR-0005](docs/adr/0005-dual-tier-verification-and-pr-ci-gate.md))
   - **Tier 1 (Hermetic / Cloud-ready)**: Always run JVM unit tests, Konsist, Alloy, and `assembleDebug` (plus headless UI checks when available).
   - **Tier 2 (Hardware / ADB)**: Whenever Android app code, resources, or config change and targets are attached, deploy to **both** ARCVM (`arc:5555`) and the physical phone (Pixel 10 Pro) via `./deploy.sh --verify`, checking `logcat` (`MainActivity` + `AsrManager`). For UI/IME changes, verify `screencap` and `dumpsys window windows`. If running in a headless/cloud VM without ADB devices, never silently skip — explicitly report Tier 2 as unverified due to environment constraints.

3. **Custom Dictionary Persistence**
   - Keep `context.filesDir/custom_dictionary.json` empty by default on fresh installs.
   - Never erase or overwrite it across app updates or schema changes.

4. **Model & Lexicon Decoupling (Download-Only)** ([ADR-0001](docs/adr/0001-model-lexicon-decoupling.md))
   - Never bundle neural models (ONNX/GGUF/TFLite) or large dictionaries (SudachiDict, Wikipedia) inside `app/src/main/assets/`.
   - **Exception**: `app/src/main/assets/mozc/connection_data.bin` (~14.28 MB) is required and must remain bundled. Target APK size ≤ 110 MB.
   - Keep developer/test assets in `tools/models/`, `tools/mozc_dict/`, or `app/src/test/resources/` (gitignored where large).

5. **Anti-Anecdotal Tuning Policy** ([ADR-0002](docs/adr/0002-anti-anecdotal-corpus-tuning.md))
   - Never hand-hack word costs, insert arbitrary entries into `registerCanonicalVocabulary()`, or add ad-hoc penalties from isolated examples.
   - Derive costs systematically from corpus statistics / CRF weights and handle contextual disambiguation via SLM re-ranking.

6. **Voice Punctuation & Sentence Boundary Non-Regression** ([ADR-0004](docs/adr/0004-voice-punctuation-boundary-contract.md))
   - Changes touching ASR, VAD, punctuation, or IME must pass [`JapanesePunctuationEvaluationTest`](app/src/test/java/com/example/myasr/JapanesePunctuationEvaluationTest.kt) 100% (67+ tests).
   - Protect spoken punctuation false-positive guards (`天気`, `天然`, `満点`, `交差点`, `重点`, `10点`, `まるで`, `一丸`, `日の丸`, `ですから`, `ますます`).
   - Keep micro-pause flush threshold ≤ 200 ms and continuous sentence pacing ≤ 2400 ms.

7. **UI Simplicity, PRD/JTBD/CUJ & Progressive Disclosure**
   - Before any UI/IME/navigation change, create/update a PRD (`docs/prd_and_design_*.md`) with explicit **JTBD** and **CUJ**.
   - Preserve the v2 3-tab structure in `MainActivity` (Home / Settings / Data), collapse advanced knobs by default, prefer optimal defaults over UI knobs, and delete dead UI resources ([`docs/ui_design_and_simplicity_guidelines.md`](docs/ui_design_and_simplicity_guidelines.md)).
   - Model UI decision logic and state transitions with declarative DMN (`DecisionTable` / `DecisionModel`) and Alloy specs (`app/src/test/resources/alloy/*.als`).

8. **DDD / DSL Boundary Review, Konsist & Alloy Sync** ([ADR-0003](docs/adr/0003-ddd-konsist-dmn-alloy-guardrails.md))
   - Before committing boundary changes (`shared/`, public contracts, `Judgement`, cross-context imports, `docs/ddd/`), verify alignment with [`docs/ddd/context_map.md`](docs/ddd/context_map.md) and [`docs/ddd/README.md`](docs/ddd/README.md).
   - Keep `domain` and `shared` free of `infrastructure`, `presentation`, and Android UI (`android.view.*`, `android.widget.*`) dependencies.
   - Never weaken [`DddArchitectureKonsistTest`](app/src/test/java/com/example/myasr/ddd/DddArchitectureKonsistTest.kt). Keep `docs/ddd/dmn_decision_models.md` and `docs/ddd/alloy_formal_verification.md` synced with code and `.als` files.
