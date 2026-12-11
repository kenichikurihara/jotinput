# System Design & Runbook: Offline LLM-Calibrated Japanese Dictionary Weights (Option A)

## 1. Overview & Motivation

JotInput supports optional external Japanese lexicons (`sudachidict`, `place_names`, `personal_names`, `jawiki`, `emoji_symbols`) compiled to compact little-endian memory-mapped binary files (`MYASRDIC v1`, stored on device as `dict_<id>.bin`). Previously, external dictionary entries either carried heuristic fixed/coarse costs from `mozcdic-ut` or—in the case of unweighted 2-column (`reading\tsurface`) dictionaries—lacked empirical frequency weights altogether.

**Option A** shifts neural unigram cost calibration offline into reproducible tooling and distributes calibrated `MYASRDIC v1` gzip binaries (`dict_<id>.bin.gz`) directly from GitHub Releases:

1. **Offline LLM Scoring**: Compute context-free token negative log-likelihood (`NLL`) for unique dictionary surfaces using an Apache-2.0 causal LM (default: `Qwen/Qwen3.5-2B`, context prefix `"これは"`).
2. **POS-Stratified Monotone Calibration**: Fit a two-stage Ridge + PAVA Isotonic regression model anchored **strictly** to Mozc OSS CRF-trained unigram costs (`mozc_general`), mapping `(NLL, surface_len, reading_len)` onto the Mozc Viterbi unigram integer (`i16`) cost scale.
3. **Channel-Isolated Packaging & Prebuilt Distribution**: Compile standalone single-source `MYASRDIC v1` binaries and publish two license-isolated GitHub prerelease channels (`lexicon-jp-*` and `lexicon-jawiki-*`), along with compressed surface score caches (`scores_<id>.tsv.gz`) and Mozc-anchored `calibration_model.json`.
4. **Prebuilt-Only Fail-Closed Android Consumer**: JotInput on Android downloads exclusively the prebuilt `dict_<id>.bin.gz` via `HttpsDownloadGuard`, verifies the `MYASRDIC v1` header and bounds via `MmapDictionaryCompiler.installPrebuiltBinaryStream`, and refuses silent degradation to uncalibrated upstream text/bz2 dictionaries.

This design complies with:
- **Anti-Anecdotal Tuning Policy**: zero manual unigram cost patches; all weights derive systematically from Mozc OSS corpus CRF statistics and LLM NLL calibration.
- **Model & Lexicon Decoupling Contract**: heavy lexicons remain out of the APK (`app/src/main/assets/` keeps only `connection_data.bin`).

---

## 2. Supported Dictionaries & Release Channel Topology

| `source_id` | Description | Upstream License | Calibrate by Default | Binary Asset | Metadata Channel |
| :--- | :--- | :--- | :--- | :--- | :--- |
| `mozc_general` | Mozc OSS General Vocabulary (`dictionary00..09.txt`) | `BSD-3-Clause AND NAIST-2003 AND ICOT AND Public-Domain` | Anchor (`False`) | `dict_mozc_general.bin.gz` | `jp` |
| `sudachidict` | SudachiDict Modern & Compound Vocabulary | `Apache-2.0 AND BSD-3-Clause` | `True` | `dict_sudachidict.bin.gz` | `jp` |
| `place_names` | Place Names, Stations & Postal Codes | `Public-Domain AND Apache-2.0` | `True` | `dict_place_names.bin.gz` | `jp` |
| `personal_names` | Japanese Personal Names | `Apache-2.0` | `True` | `dict_personal_names.bin.gz` | `jp` |
| `emoji_symbols` | Mozc Emoji, Emoticons, Single Kanji & Symbols | `BSD-3-Clause` | `False` | `dict_emoji_symbols.bin.gz` | `jp` |
| `jawiki` | Japanese Wikipedia Entities (`mozcdic-ut-jawiki`) | **`CC-BY-SA-3.0 OR CC-BY-SA-4.0`** | `True` | `dict_jawiki.bin.gz` | **`jawiki` (Isolated)** |

Custom/unweighted 2-column UTF-8 TSV inputs (`reading\tsurface`) are also supported directly by `tools/calibrate_mozc_dict_with_llm.py` (`orig_cost = None`, default `lid = 1851` `POS_NOUN_GENERAL`, `rid = 1851`, fallback `cost = 8000` when uncalibrated).

### GitHub Release Tag Namespaces (Collision-Free)

| Release Tag Pattern | Purpose | Flags | Touches `/releases/latest`? |
| :--- | :--- | :--- | :--- |
| `v*` | Stable App APK releases (`.github/workflows/release.yml`) | Signed release | **Yes** |
| `main-head` | Rolling APK prerelease (`.github/workflows/android-ci.yml`) | `--prerelease --latest=false` | No |
| `lexicon-<YYYY.MM>` / `lexicon-latest` | English prebuilt lexicon (`english_case_lexicon.tsv.gz`) | `--prerelease --latest=false` | No |
| **`lexicon-jp-<YYYY.MM>` / `lexicon-jp-latest`** | Permissive Japanese `MYASRDIC v1` bundles + `scoreCaches` + `calibration_model.json` | `--prerelease --latest=false` | **No** |
| **`lexicon-jawiki-<YYYY.MM>` / `lexicon-jawiki-latest`** | Isolated CC BY-SA Wikipedia `MYASRDIC v1` bundle + `scores_jawiki.tsv.gz` | `--prerelease --latest=false` | **No** |

Notice that metadata JSON (`jp-lexicon-metadata.json` / `jawiki-lexicon-metadata.json`) is uploaded **after** all `dict_*.bin.gz`, `scores_*.tsv.gz`, `calibration_model.json`, `LICENSE_*.txt`, and `SHA256SUMS.txt` assets in `.github/workflows/publish-jp-lexicon-release.yml` so clients checking updates never observe a metadata file pointing to an unuploaded asset.

---

## 3. Five CC BY-SA (`jawiki`) License Isolation Invariants

Because Japanese Wikipedia titles and entities are licensed under CC BY-SA 3.0 / 4.0, mixing `jawiki` with permissive sources during calibration or packaging could propagate ShareAlike obligations or muddle attribution. [`tools/calibrate_mozc_dict_with_llm.py`](../tools/calibrate_mozc_dict_with_llm.py) and [`tools/package_jp_lexicon_release.py`](../tools/package_jp_lexicon_release.py) enforce hard structural barriers raising `LicenseIsolationError` on violation:

1. **Calibration Anchor Restriction (`assert_calibration_anchor_safe`)**: Only `mozc_general` is permitted to fit `MozcCostCalibrator`. Any `share_alike=True` source or `jawiki` is rejected before calibration runs. The fitted regression + PAVA model is purely a function of Apache-2.0 LLM likelihoods (`Qwen/Qwen3.5-2B`) and permissive Mozc OSS costs—never Wikipedia data.
2. **Single-Source Binary Isolation (`assert_single_dictionary_binary_isolation`)**: Every compiled `dict_<id>.bin` must originate from **strictly one** `source_id`. Merging `jawiki` with any other dictionary into a shared `MYASRDIC v1` binary is impossible.
3. **Score Cache Isolation (`assert_score_cache_isolated`)**: `jawiki` surface NLL caches (`scores_jawiki.tsv` / `scores_jawiki.tsv.gz` and `jawiki_pair_lp.bin`) cannot share or write into the calibration anchor cache path (`scores_mozc_general.tsv`), and the `pipeline` subcommand isolates work directories into `<out_dir>/jp/` and `<out_dir>/jawiki/`.
4. **Per-Binary Explicit Attribution (`build_dictionary_license_text`)**: Every binary ships alongside `LICENSE_dict_<id>.txt`. `LICENSE_dict_jawiki.txt` documents CC BY-SA 3.0 / 4.0, Japanese Wikipedia contributor attribution, upstream `utuhiro78/mozcdic-ut-jawiki` provenance, and the exact modification (recalibrated `i16` unigram costs in `MYASRDIC v1` format).
5. **Channel-Isolated Packaging & Endpoints (`package_jp_release`, `hydrate_score_caches`, `DictionaryUpdateTracker`)**:
   - Channel `jp` rejects `jawiki` (both `dict_jawiki*` and `scores_jawiki*`) and emits `jp-lexicon-metadata.json`.
   - Channel `jawiki` rejects every source except `jawiki` (including non-`jawiki` `scores_*` and `calibration_model.json`) and emits `jawiki-lexicon-metadata.json`.
   - Android checks `lexicon-jp-latest/.../jp-lexicon-metadata.json` for `mozc_general`, `sudachidict`, `place_names`, `personal_names`, and `emoji_symbols`, and checks `lexicon-jawiki-latest/.../jawiki-lexicon-metadata.json` exclusively for `jawiki`.

---

## 4. Calibration Model (`MozcCostCalibrator`)

Implemented in pure Python 3.12 standard library inside `tools/calibrate_mozc_dict_with_llm.py` so CI runs cleanly without NumPy/SciPy:

- **POS Buckets (`pos_bucket_for_lid`)**:
  - `noun_general`: `lid == 1851` (`POS_NOUN_GENERAL`)
  - `proper_noun`: `1917 <= lid <= 1940`
  - `sahen_noun`: `lid == 1841` or `2035 <= lid <= 2150`
  - `noun_other`: remaining `1841 <= lid <= 2195`
  - `global`: fallback / non-noun POS (buckets with fewer than `min_bucket_samples`, default `200`, fall back to `global`)
- **Stage 1 — Constrained 5-Feature Ridge Regression (`fit_ridge_5x5`)**:
  - Features for `(reading, surface, nll)`: `[1.0, nll, nll / max(1, len(surface)), max(1, len(surface)), max(1, len(reading))]`
  - Regularization `ridge_lambda = 1e-2` on non-intercept terms.
  - Enforces non-negative NLL slopes (`w[1] >= 1e-4`, `w[2] >= 0.0`), falling back cleanly if collinearity flips a sign so rarer/higher-NLL words never receive lower costs.
- **Stage 2 — PAVA Isotonic Calibration (`fit_pava_isotonic`, `eval_piecewise_linear`)**:
  - Pool Adjacent Violators Algorithm projects Ridge scores onto held-out/training Mozc OSS `orig_cost` anchors, compressed to `<= 256` non-decreasing piecewise-linear knots.
- **Validation & Bounds**:
  - Deterministic SHA-256 90/10 train/validation split (`_is_train_split`) reports Pearson $r$, Spearman $\rho$, and MAE per bucket.
  - Predicted costs are clamped to `[min_cost_floor, max_cost_ceiling]` (defaults: `[3000, 14000]`), keeping calibrated extension entries cleanly calibrated relative to Mozc core vocabulary while fitting inside signed `i16`.
  - Binary packing matches [`MmapDictionary.kt`](../app/src/main/java/com/example/myasr/context/kanakanji/domain/MmapDictionary.kt) (`<IIHHIIIIII` 64-byte header, `<IHHI` reading records sorted strictly ascending by UTF-8 bytes, `<IHhHH` token records with signed `i16` cost and unsigned `u16` surface length).

---

## 5. Android Consumer Architecture (Prebuilt-Only / Fail-Closed)

1. **[`MmapDictionaryCompiler.installPrebuiltBinaryStream`](../app/src/main/java/com/example/myasr/context/kanakanji/infrastructure/MmapDictionaryCompiler.kt)**:
   - Accepts an uncompressed raw `MYASRDIC v1` byte stream (supplied by `MultiDictionaryManager.downloadPrebuiltBinary` after `GZIPInputStream` decompression wrapped in `HttpsDownloadGuard.BoundedInputStream` capped at 256 MiB), verifies optional SHA-256, checks magic `MYAS` / `RDIC`, `version == 1`, file length `>= 64`, `readingTableOffset == 64`, `readingCount > 0`, `tokenCount > 0`, and non-zero reading/surface string pools.
   - Stages to a temporary file and atomically replaces `targetFile` only after full validation (leaving any previously installed `.bin` untouched on cancellation or corruption).
2. **[`MultiDictionaryManager`](../app/src/main/java/com/example/myasr/context/provisioning/infrastructure/MultiDictionaryManager.kt)**:
   - Every [`DictionaryType`](../app/src/main/java/com/example/myasr/context/provisioning/infrastructure/MultiDictionaryManager.kt) mandates a `prebuiltBinaryUrl` and downloads exclusively from GitHub Releases (`lexicon-jp-latest`, `lexicon-jawiki-latest`, `lexicon-latest`), failing closed on error without compiling raw upstream dictionaries on-device.
3. **[`DictionaryUpdateTracker`](../app/src/main/java/com/example/myasr/context/provisioning/domain/DictionaryUpdateTracker.kt)**:
   - Maps `sourceId` via `getPrebuiltMetadataEndpoint(sourceId)` (`jp-lexicon-metadata.json` for `jp` sources, `jawiki-lexicon-metadata.json` for `jawiki`).
   - Uses strict **Prebuilt-Only + Option 1**: notifies updates strictly when `publishedAtMs > 0` and `sourceId` appears in top-level `assets` (`scoreCaches` / `calibrationModelAsset` are ignored by `extractTopLevelAssetsKeys` so Android never confuses score caches with dictionary binary assets).

---

## 6. Differential Word-Weight Calculation (Incremental Upstream Updates)

To prevent recomputing 3.78M LLM scores whenever Mozc OSS or `mozcdic-ut-*` adds new entries, the pipeline persists baseline NLL caches cleanly in each channel release and computes inference strictly on missing diff surfaces:

1. **Release-Persisted Baseline Caches (`scoreCaches` & `calibrationModelAsset`)**:
   - [`tools/package_jp_lexicon_release.py`](../tools/package_jp_lexicon_release.py) ships pruned, UTF-8-sorted gzip TSVs (`scores_<id>.tsv.gz`) with `# model_id`, `# scoring_method`, `# context_prefix` headers alongside `calibration_model.json` (on `jp` only) and records their SHA-256 digests under `scoreCaches` / `calibrationModelAsset` in metadata JSON.
   - Deleted upstream entries are automatically pruned during each release export so score caches never accumulate unbounded dead entries.
2. **Release Hydration (`hydrate-cache`)**:
   - [`hydrate_score_caches`](../tools/calibrate_mozc_dict_with_llm.py) downloads `scores_*.tsv.gz` and `calibration_model.json` over HTTPS, verifies SHA-256, checks `LicenseIsolationError` isolation boundaries and scoring-method compatibility, and merges underneath any local cache entries.
3. **Surface Diff Inspection (`diff`)**:
   - [`compute_surface_diff`](../tools/calibrate_mozc_dict_with_llm.py) / `compute_corpus_diff` reports exact cached hit rate, `addedCount` (surfaces needing inference), and `removedCount` (to be pruned) without running any LLM inference.
4. **Native Diff Scorer (`--backend llama_bigram` / `tools/qwen_bigram_scorer.cc`)**:
   - [`tools/build_qwen_bigram_scorer.sh`](../tools/build_qwen_bigram_scorer.sh) builds the static OpenMP C++ binary using `tools/llama_cpp_src` + `Qwen3.5-2B-Q4_K_M.gguf`.
   - When `diff` finds newly added surfaces (`addedCount > 0`), `score_surfaces` writes ONLY those missing surfaces to a temporary input list, scores them with bigram factorized NLL (`"これは"` prefix parity-verified), and atomically appends them to the cache.
   - `qwen_bigram_scorer.cc` verifies per-edge completeness `(u, v) in pair_lp` and persists all completed edges in checkpoints so differential runs never throw `std::out_of_range` on unseen token transitions.
5. **Calibrator Reuse & Fail-Closed Guard**:
   - When `mozc_general` is unchanged (`addedCount == 0` or not rebuilt), `run_pipeline` reuses the hydrated/persisted `calibration_model.json` (verified compatible with scoring method and `context_prefix`) rather than refitting all anchor weights.
   - `--fail-on-missing-scores` ensures a build fails loudly instead of silently emitting uncalibrated default costs (`8000`) when diff surfaces remain unscored.

---

## 7. Runbook & GitHub Actions Weekly / On-Demand Workflow

### Local Differential Refresh Example
```bash
# 1. Build host C++ bigram scorer once
./tools/build_qwen_bigram_scorer.sh

# 2. Hydrate latest baseline caches & check diff
python3 tools/calibrate_mozc_dict_with_llm.py hydrate-cache \
  --scores-dir tools/data_sources/jp_scores \
  --calibration-model-out tools/data_sources/jp_scores/calibration_model.json

python3 tools/calibrate_mozc_dict_with_llm.py diff \
  --scores-dir tools/data_sources/jp_scores \
  --refresh-inputs

# 3. Score ONLY missing diff words, calibrate & compile channel-isolated binaries
python3 tools/calibrate_mozc_dict_with_llm.py pipeline \
  --dicts mozc_general,sudachidict,place_names,personal_names,emoji_symbols,jawiki \
  --input-dir tools/data_sources/jp_dicts \
  --scores-dir tools/data_sources/jp_scores \
  --out-dir build/jp_lexicons \
  --backend llama_bigram \
  --fail-on-missing-scores
```

### Automated GitHub Actions (`.github/workflows/publish-jp-lexicon-release.yml`)
- With `hydrate_from_release=true`, `score_diff_in_ci=true`, and `fail_on_missing_scores=true`:
  - Hydrates `scores_*.tsv.gz` & `calibration_model.json` from `lexicon-*-latest`
  - Computes surface diffs (`totalMissing`) and publishes an audit table to `$GITHUB_STEP_SUMMARY`
  - Only builds `tools/qwen_bigram_scorer` and downloads `Qwen3.5-2B-Q4_K_M.gguf` (cached on runner) if `needs_scoring == true`
  - Scores strictly the diff surfaces on CPU with `--backend llama_bigram`, exports compacted `scores_*.tsv.gz` + `dict_*.bin.gz`, and publishes atomically (`*-lexicon-metadata.json` uploaded last).

### Weekly Antigravity Automation (`CRON_TZ=Asia/Tokyo 0 4 * * 1`)
- `.agents/skills/jp-lexicon-weekly-release/SKILL.md` detects upstream Atom changes via `tools/check_jp_dict_upstream_changes.py --json`, hydrates caches, checks `diff`, runs incremental scoring only on newly added words, compiles & packages changed channels only, and preserves `v*` Latest and `main-head`.

