# Kana-Kanji Context Instructions (`context/kanakanji/`)

Read alongside root [`AGENTS.md`](../../../../../../../../../AGENTS.md) and [`docs/manifest.yaml`](../../../../../../../../../docs/manifest.yaml).

## Rules
1. **Anti-Anecdotal Tuning ([ADR-0002](../../../../../../../../../docs/adr/0002-anti-anecdotal-corpus-tuning.md))**: Never hand-hack unigram word costs, insert ad-hoc entries into `registerCanonicalVocabulary()`, or add isolated penalty hacks. Derive costs systematically from corpus statistics / CRF weights and rely on SLM re-ranking for contextual disambiguation.
2. **Model & Lexicon Decoupling ([ADR-0001](../../../../../../../../../docs/adr/0001-model-lexicon-decoupling.md))**: Keep `app/src/main/assets/mozc/connection_data.bin` (~14.28 MB) bundled. Never bundle large word dictionaries (`system_dictionary.bin`, SudachiDict, Wikipedia) inside `app/src/main/assets/`.
3. **Domain Purity**: Keep `domain/` free of `infrastructure/`, `presentation/`, and Android UI (`android.view.*`, `android.widget.*`) imports.
4. **God-File Ratchet**: `KanaKanjiEngine.kt`, `JapaneseNumeralUtils.kt`, and `NextPhrasePredictor.kt` are capped by the Konsist ratchet test — extract cohesive helpers rather than growing them.

## Verification
- `just test-unit` (includes Viterbi, numeral normalization, Konsist, and Alloy checks)
- `tools/mozc_eval/` for corpus-level conversion regression checks
