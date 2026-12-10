# System Design & Runbook: Offline LLM-Calibrated Japanese Dictionary Weights (Option A)

## 1. Overview & Motivation

JotInput supports optional external Japanese lexicons (`sudachidict`, `place_names`, `personal_names`, `jawiki`, `emoji_symbols`) compiled to compact little-endian memory-mapped binary files (`MYASRDIC v1`, stored on device as `dict_<id>.bin`). Previously, external dictionary entries either carried heuristic fixed/coarse costs from `mozcdic-ut` or—in the case of unweighted 2-column (`reading\tsurface`) dictionaries—lacked empirical frequency weights altogether.

**Option A** shifts neural unigram cost calibration offline into reproducible tooling and distributes calibrated `MYASRDIC v1` gzip binaries (`dict_<id>.bin.gz`) directly from GitHub Releases:

1. **Offline LLM Scoring**: Compute context-free token negative log-likelihood (`NLL`) for unique dictionary surfaces using an Apache-2.0 causal LM (default: `Qwen/Qwen3.5-2B`, context prefix `"これは"`).
2. **POS-Stratified Monotone Calibration**: Fit a two-stage Ridge + PAVA Isotonic regression model anchored **strictly** to Mozc OSS CRF-trained unigram costs (`mozc_general`), mapping `(NLL, surface_len, reading_len)` onto the Mozc Viterbi unigram integer (`i16`) cost scale.
3. **Channel-Isolated Packaging & Prebuilt Distribution**: Compile standalone single-source `MYASRDIC v1` binaries and publish two license-isolated GitHub prerelease channels (`lexicon-jp-*` and `lexicon-jawiki-*`).
4. **Zero-Regression Android Consumer**: JotInput on Android attempts to download the prebuilt `dict_<id>.bin.gz` via `HttpsDownloadGuard`, verifies the `MYASRDIC v1` header and bounds via `MmapDictionaryCompiler.installPrebuiltBinaryStream`, and transparently falls back to upstream TSV/bz2 + on-device compilation on HTTP 404 or network/validation error.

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
| `lexicon-<YYYY.MM>` / `lexicon-latest` | English new-words neural/swipe lexicon | `--prerelease --latest=false` | No |
| **`lexicon-jp-<YYYY.MM>` / `lexicon-jp-latest`** | Permissive Japanese `MYASRDIC v1` bundles (`jp-lexicon-metadata.json`) | `--prerelease --latest=false` | **No** |
| **`lexicon-jawiki-<YYYY.MM>` / `lexicon-jawiki-latest`** | Isolated CC BY-SA Wikipedia `MYASRDIC v1` bundle (`jawiki-lexicon-metadata.json`) | `--prerelease --latest=false` | **No** |

Notice that metadata JSON (`jp-lexicon-metadata.json` / `jawiki-lexicon-metadata.json`) is uploaded **after** all `dict_*.bin.gz`, `LICENSE_*.txt`, and `SHA256SUMS.txt` assets in `.github/workflows/publish-jp-lexicon-release.yml` so clients checking updates never observe a metadata file pointing to an unuploaded binary.

---

## 3. Five CC BY-SA (`jawiki`) License Isolation Invariants

Because Japanese Wikipedia titles and entities are licensed under CC BY-SA 3.0 / 4.0, mixing `jawiki` with permissive sources during calibration or packaging could propagate ShareAlike obligations or muddle attribution. [`tools/calibrate_mozc_dict_with_llm.py`](../tools/calibrate_mozc_dict_with_llm.py) and [`tools/package_jp_lexicon_release.py`](../tools/package_jp_lexicon_release.py) enforce hard structural barriers raising `LicenseIsolationError` on violation:

1. **Calibration Anchor Restriction (`assert_calibration_anchor_safe`)**: Only `mozc_general` is permitted to fit `MozcCostCalibrator`. Any `share_alike=True` source or `jawiki` is rejected before calibration runs. The fitted regression + PAVA model is purely a function of Apache-2.0 LLM likelihoods (`Qwen/Qwen3.5-2B`) and permissive Mozc OSS costs—never Wikipedia data.
2. **Single-Source Binary Isolation (`assert_single_dictionary_binary_isolation`)**: Every compiled `dict_<id>.bin` must originate from **strictly one** `source_id`. Merging `jawiki` with any other dictionary into a shared `MYASRDIC v1` binary is impossible.
3. **Score Cache Isolation (`assert_score_cache_isolated`)**: `jawiki` surface NLL caches (`scores_jawiki.tsv`) cannot share or write into the calibration anchor cache path (`scores_mozc_general.tsv`), and the `pipeline` subcommand isolates work directories into `<out_dir>/jp/` and `<out_dir>/jawiki/`.
4. **Per-Binary Explicit Attribution (`build_dictionary_license_text`)**: Every binary ships alongside `LICENSE_dict_<id>.txt`. `LICENSE_dict_jawiki.txt` documents CC BY-SA 3.0 / 4.0, Japanese Wikipedia contributor attribution, upstream `utuhiro78/mozcdic-ut-jawiki` provenance, and the exact modification (recalibrated `i16` unigram costs in `MYASRDIC v1` format).
5. **Channel-Isolated Packaging & Endpoints (`package_jp_release`, `DictionaryUpdateTracker`)**:
   - Channel `jp` rejects `jawiki` and emits `jp-lexicon-metadata.json`.
   - Channel `jawiki` rejects every source except `jawiki` and emits `jawiki-lexicon-metadata.json`.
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

## 5. Android Consumer Architecture & Fallback Flow

1. **[`MmapDictionaryCompiler.installPrebuiltBinaryStream`](../app/src/main/java/com/example/myasr/context/kanakanji/infrastructure/MmapDictionaryCompiler.kt)**:
   - Accepts an uncompressed raw `MYASRDIC v1` byte stream (supplied by `MultiDictionaryManager.tryDownloadPrebuiltBinary` after `GZIPInputStream` decompression wrapped in `HttpsDownloadGuard.BoundedInputStream` capped at 256 MiB), verifies optional SHA-256, checks magic `MYAS` / `RDIC`, `version == 1`, file length `>= 64`, `readingTableOffset == 64`, `readingCount > 0`, `tokenCount > 0`, and non-zero reading/surface string pools.
   - Stages to a temporary file and atomically replaces `targetFile` only after full validation (leaving any previously installed `.bin` untouched on cancellation or corruption).
2. **[`MultiDictionaryManager`](../app/src/main/java/com/example/myasr/context/provisioning/infrastructure/MultiDictionaryManager.kt)**:
   - Each [`DictionaryType`](../app/src/main/java/com/example/myasr/context/provisioning/infrastructure/MultiDictionaryManager.kt) exposes an optional `prebuiltBinaryUrl`:
     - `MOZC_GENERAL` -> `.../releases/download/lexicon-jp-latest/dict_mozc_general.bin.gz`
     - `SUDACHIDICT` -> `.../releases/download/lexicon-jp-latest/dict_sudachidict.bin.gz`
     - `PLACE_NAMES` -> `.../releases/download/lexicon-jp-latest/dict_place_names.bin.gz`
     - `PERSONAL_NAMES` -> `.../releases/download/lexicon-jp-latest/dict_personal_names.bin.gz`
     - `EMOJI_SYMBOLS` -> `.../releases/download/lexicon-jp-latest/dict_emoji_symbols.bin.gz`
     - `JAWIKI` -> `.../releases/download/lexicon-jawiki-latest/dict_jawiki.bin.gz`
   - `downloadDictionary` tries `tryDownloadPrebuiltBinary` first (decompressing `.bin.gz` via `GZIPInputStream` inside `HttpsDownloadGuard.BoundedInputStream` capped at 256 MiB before calling `MmapDictionaryCompiler.installPrebuiltBinaryStream`). If the release does not exist yet (HTTP 404) or stream validation fails, it silently falls back to the upstream TSV/bz2 download + `MmapDictionaryCompiler.compileFromTextStream`.
3. **[`DictionaryUpdateTracker`](../app/src/main/java/com/example/myasr/context/provisioning/domain/DictionaryUpdateTracker.kt)**:
   - Maps `sourceId` via `getPrebuiltMetadataEndpoint(sourceId)` (`jp-lexicon-metadata.json` for `jp` sources, `jawiki-lexicon-metadata.json` for `jawiki`).
   - Uses **Option 1 (Prebuilt-Authoritative)** via `parsePrebuiltChannelMetadata` and `resolveEffectiveRemoteMillis`: once a prebuilt channel release is published (`publishedAtMs > 0` and `sourceId` is listed in top-level `assets`), Android notifies updates strictly from `prebuiltMillis` and does not prompt for uncalibrated upstream commits until a calibrated prebuilt release is published.
   - Only when a prebuilt release is absent (HTTP 404, offline fallback, or `sourceId` omitted from `assets`) does it fall back to upstream Atom feeds (`*.atom`), Gist API, or Brew formula API (`getRemoteCheckEndpoint`).

---

## 6. Offline Calibration & Release Runbook

### A. Generate LLM Scores Locally (GPU or `llama-server`)

Score `mozc_general` anchors plus target dictionaries using `Qwen/Qwen3.5-2B` (outputs go into an isolated directory with separate `scores_<source_id>.tsv` files):

#### Option 1: HuggingFace Transformers (`torch` + `transformers` on GPU)

```bash
for src in mozc_general sudachidict place_names personal_names jawiki; do
  python3 tools/calibrate_mozc_dict_with_llm.py score \
    --source-id "${src}" \
    --backend hf \
    --model-id Qwen/Qwen3.5-2B \
    --batch-size 128 \
    --anchor-cache tools/data_sources/jp_scores/scores_mozc_general.tsv \
    --scores-out "tools/data_sources/jp_scores/scores_${src}.tsv"
done
```

#### Option 2: Running `llama-server` (`Qwen3.5-2B-Q4_K_M.gguf`)

Start `llama-server` locally on port `8080`, then run:

```bash
for src in mozc_general sudachidict place_names personal_names jawiki; do
  python3 tools/calibrate_mozc_dict_with_llm.py score \
    --source-id "${src}" \
    --backend llama_server \
    --server-url http://127.0.0.1:8080 \
    --anchor-cache tools/data_sources/jp_scores/scores_mozc_general.tsv \
    --scores-out "tools/data_sources/jp_scores/scores_${src}.tsv"
done
```

Package `tools/data_sources/jp_scores/scores_*.tsv` into a `.tar.gz` archive uploaded to an HTTPS host (e.g., temporary artifact/bucket) if executing the GitHub workflow remotely.

### B. Fit Calibrator & Compile Binaries Locally

```bash
python3 tools/calibrate_mozc_dict_with_llm.py pipeline \
  --dicts mozc_general,sudachidict,place_names,personal_names,emoji_symbols,jawiki \
  --input-dir tools/data_sources/jp_dicts \
  --scores-dir tools/data_sources/jp_scores \
  --out-dir build/jp_lexicons \
  --backend cached
```

Outputs are partitioned strictly into `build/jp_lexicons/jp/` (with `calibration_model.json`, `dict_*.bin.gz`, `LICENSE_dict_*.txt`) and `build/jp_lexicons/jawiki/` (`dict_jawiki.bin.gz`, `LICENSE_dict_jawiki.txt`).

### C. Dry-Run or Publish via GitHub Actions

1. **Dry run** (builds, verifies `MYASRDIC v1` headers & isolation, uploads workflow artifact without touching releases):
   ```bash
   gh workflow run publish-jp-lexicon-release.yml \
     --ref main \
     -f dry_run=true \
     -f dicts=mozc_general,sudachidict,place_names,personal_names,emoji_symbols,jawiki
   ```
2. **Publish prereleases** (creates/updates `lexicon-jp-YYYY.MM` + `lexicon-jp-latest` and `lexicon-jawiki-YYYY.MM` + `lexicon-jawiki-latest` with `--prerelease --latest=false`):
   ```bash
   gh workflow run publish-jp-lexicon-release.yml \
     --ref main \
     -f dry_run=false \
     -f snapshot_month=2026.12 \
     -f scores_archive_url="https://<host>/jp-qwen35-2b-scores.tar.gz" \
     -f publish_jawiki=true
   ```

---

## 7. Weekly Upstream Change Detection & Antigravity Automation

Because Android uses **Option 1** (notifying only on `publishedAtMs` from prebuilt channels once published), upstream dictionary updates must trigger offline calibration and channel publication automatically:

1. **Change Detection Gate (`tools/check_jp_dict_upstream_changes.py`)**:
   ```bash
   python3 tools/check_jp_dict_upstream_changes.py --json
   ```
   - Compares each upstream Atom commit feed (`google/mozc` `dictionary_oss.atom` / `emoji.atom`, `utuhiro78/mozcdic-ut-*` `main.atom`) against `lexicon-jp-latest/jp-lexicon-metadata.json` and `lexicon-jawiki-latest/jawiki-lexicon-metadata.json`.
   - Emits separate `jpNeedsRelease` (`jpBuildDicts`) and `jawikiNeedsRelease` (`jawikiBuildDicts`) plans while cascading anchor rebuilds only when `mozc_general` changes.
2. **Antigravity Skill (`.agents/skills/jp-lexicon-weekly-release/SKILL.md`)**:
   - Exposes the end-to-end weekly runbook to Antigravity Automations (short-circuit on no changes -> Python isolation tests -> incremental Qwen3.5-2B scoring -> pipeline compile -> channel-isolated prerelease publish).
3. **Weekly Antigravity Scheduling (`CRON_TZ=Asia/Tokyo 0 4 * * 1`)**:
   - **Antigravity App / Web (`/automation`)**: Schedule a weekly prompt invoking `.agents/skills/jp-lexicon-weekly-release/SKILL.md`.
   - **Local Antigravity App Sidecar (`~/.gemini/config/sidecars/jp-lexicon-weekly-release/sidecar.json`)**: Runs `builtin: schedule` on local hardware where CUDA GPU (`--backend hf`) or `llama-server` (`--backend llama_server`) is available, then publishes calibrated releases cleanly.

