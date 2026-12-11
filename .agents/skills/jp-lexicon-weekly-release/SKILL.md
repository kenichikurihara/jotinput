---
name: jp-lexicon-weekly-release
description: >-
  Weekly unattended workflow to detect upstream Japanese dictionary changes (Mozc OSS / mozcdic-ut),
  incrementally score new surfaces with Qwen/Qwen3.5-2B, fit Mozc-anchored calibration under strict
  Wikipedia CC BY-SA isolation, compile MYASRDIC v1 binaries, and publish `lexicon-jp-*` and
  `lexicon-jawiki-*` GitHub prereleases.
---

# Weekly Japanese Lexicon Calibration & Release Workflow

This skill orchestrates the weekly check-and-release pipeline for prebuilt Japanese dictionaries (`MYASRDIC v1`), ensuring that Android's **Option 1 (Prebuilt-Authoritative)** update tracker only notifies users after LLM-calibrated binaries have been rebuilt and published.

---

## 1. Upstream Change Detection Gate (Run First)

Check upstream GitHub Atom feeds against the latest published `lexicon-jp-latest` and `lexicon-jawiki-latest` metadata:

```bash
python3 tools/check_jp_dict_upstream_changes.py --json --fail-on-error > /tmp/jp_dict_changes.json
cat /tmp/jp_dict_changes.json
```

- **If `hasChanges` is `false`**:
  - Stop immediately. Report that all Japanese dictionaries match or post-date the latest upstream commits.
  - Do **not** run calibration, package bundles, or modify any GitHub Release.
- **If `hasChanges` is `true`**:
  - Inspect `jpNeedsRelease` / `jpBuildDicts` and `jawikiNeedsRelease` / `jawikiBuildDicts` separately.
  - Never merge `jawiki` into `jpBuildDicts`.

---

## 2. Verification & CC BY-SA Isolation Safety Gate

Run the calibration & isolation unit tests before touching any release:

```bash
python3 -m py_compile \
  tools/calibrate_mozc_dict_with_llm.py \
  tools/package_jp_lexicon_release.py \
  tools/check_jp_dict_upstream_changes.py \
  tools/test_llm_lexicon_calibration.py
python3 tools/test_llm_lexicon_calibration.py
```

### Mandatory CC BY-SA (`jawiki`) Invariants
1. **Anchor safety**: Only `mozc_general` may act as the calibration anchor (`MozcCostCalibrator`). Never pass `jawiki` as `--anchor-source-id`.
2. **Cache separation**: Store `jawiki` scores strictly in `scores_jawiki.tsv`, separate from `scores_mozc_general.tsv`.
3. **Binary & channel isolation**: Compile `dict_jawiki.bin.gz` cleanly in `<out>/jawiki/` with `LICENSE_dict_jawiki.txt`, and publish strictly to `lexicon-jawiki-YYYY.MM` / `lexicon-jawiki-latest`.

---

## 3. Hydrate Release Score Caches & Score Changed Surfaces Incrementally

Before compiling any changed dictionary, hydrate baseline `scores_*.tsv.gz` and `calibration_model.json` from the live GitHub Releases (`lexicon-jp-latest` / `lexicon-jawiki-latest`), refresh upstream sources, and inspect the surface diff:

```bash
SCORES_DIR="tools/data_sources/jp_scores"
INPUT_DIR="tools/data_sources/jp_dicts"
mkdir -p "${SCORES_DIR}" "${INPUT_DIR}"

python3 tools/calibrate_mozc_dict_with_llm.py hydrate-cache \
  --dicts "${ALL_BUILD_DICTS}" \
  --scores-dir "${SCORES_DIR}" \
  --calibration-model-out "${SCORES_DIR}/calibration_model.json"

python3 tools/calibrate_mozc_dict_with_llm.py diff \
  --dicts "${ALL_BUILD_DICTS}" \
  --input-dir "${INPUT_DIR}" \
  --scores-dir "${SCORES_DIR}" \
  --refresh-inputs \
  --json
```

When `needsScoring` is `true`:
1. **Default — Host C++ Bigram Diff Scorer (`--backend llama_bigram`)**:
   - Works out-of-the-box on CPU (no GPU needed) and matches the live `Qwen/Qwen3.5-2B (Q4_K_M bigram-factorized)` baseline caches:
   ```bash
   ./tools/build_qwen_bigram_scorer.sh
   BACKEND="llama_bigram"
   ```
   - Ensure `tools/models/Qwen3.5-2B-Q4_K_M.gguf` (`sha256: aaf42c8b7c3cab2bf3d69c355048d4a0ee9973d48f16c731c0520ee914699223`) is present.
2. **Fail-Closed Policy**:
   - Always pass `--fail-on-missing-scores` to `pipeline` so uncached/unscored diff surfaces fail loudly rather than publishing default uncalibrated weights (`8000`).

---

## 4. Calibrate, Compile & Package Channel-Isolated Releases (Including Pruned `scores_*.tsv.gz`)

Run the isolated pipeline on `ALL_BUILD_DICTS` (combining `jpBuildDicts` + `jawikiBuildDicts` from `/tmp/jp_dict_changes.json`):

```bash
OUT_BUILD="/tmp/jp-lexicon-build"
STAGE_DIR="/tmp/jp-lexicon-stage"
SNAPSHOT_MONTH="$(date -u +%Y.%m)"
rm -rf "${OUT_BUILD}" "${STAGE_DIR}"

python3 tools/calibrate_mozc_dict_with_llm.py pipeline \
  --dicts "${ALL_BUILD_DICTS}" \
  --input-dir "${INPUT_DIR}" \
  --scores-dir "${SCORES_DIR}" \
  --out-dir "${OUT_BUILD}" \
  --backend "${BACKEND:-cached}" \
  --fail-on-missing-scores
```

This scores **only newly added/changed surfaces**, prunes deleted surfaces when writing compacted `scores_<id>.tsv.gz` into `<out>/jp/` or `<out>/jawiki/`, and reuses `calibration_model.json` cleanly unless `mozc_general` changed.

Then package and publish **only channels where `*NeedsRelease` is true** (`--prerelease --latest=false` mandatory):

### Channel `jp` (only if `jpNeedsRelease == true`)
```bash
for tag in "lexicon-jp-${SNAPSHOT_MONTH}" "lexicon-jp-latest"; do
  DEST="${STAGE_DIR}/${tag}"
  python3 tools/package_jp_lexicon_release.py \
    --channel jp \
    --tag "${tag}" \
    --snapshot-tag "lexicon-jp-${SNAPSHOT_MONTH}" \
    --input-dir "${OUT_BUILD}/jp" \
    --out-dir "${DEST}" \
    --dicts "${JP_BUILD_DICTS}"
done
```

### Channel `jawiki` (only if `jawikiNeedsRelease == true`)
```bash
for tag in "lexicon-jawiki-${SNAPSHOT_MONTH}" "lexicon-jawiki-latest"; do
  DEST="${STAGE_DIR}/${tag}"
  python3 tools/package_jp_lexicon_release.py \
    --channel jawiki \
    --tag "${tag}" \
    --snapshot-tag "lexicon-jawiki-${SNAPSHOT_MONTH}" \
    --input-dir "${OUT_BUILD}/jawiki" \
    --out-dir "${DEST}" \
    --dicts "jawiki"
done
```

### Safe Atomic Upload Order (`*-lexicon-metadata.json` Last)
For each packaged directory `DEST` with `TAG`, `TITLE`, and `META_FILE`:
1. Upload binaries, `scores_*.tsv.gz`, `calibration_model.json` (`jp` only), `LICENSE_dict_*.txt`, and `SHA256SUMS.txt` first (`--prerelease --latest=false`).
2. Upload `${META_FILE}` **last** (`--clobber`) so Android Option 1 never observes new metadata before binaries are ready.
3. Verify `gh release list --limit 10` still leaves `v*` as `Latest` and never alters `main-head` or English `lexicon-latest`.

Alternatively, delegate differential scoring, compilation, packaging, and publication directly to GitHub Actions (which hydrates baseline caches from live Releases and runs `llama_bigram` on diff words only):
```bash
gh workflow run publish-jp-lexicon-release.yml \
  --ref main \
  -f dry_run=false \
  -f snapshot_month="${SNAPSHOT_MONTH}" \
  -f dicts="${ALL_BUILD_DICTS}" \
  -f publish_jawiki="${JAWIKI_NEEDS_RELEASE}" \
  -f hydrate_from_release=true \
  -f score_diff_in_ci=true \
  -f fail_on_missing_scores=true
```

---

## 5. Antigravity Scheduled Automation Templates (Every Monday 04:00 JST)

### Option A: Interactive `/automation` command (Antigravity App / Web)
```text
/automation every Monday at 4:00 AM JST (CRON_TZ=Asia/Tokyo 0 4 * * 1), in the jotinput repository run the jp-lexicon-weekly-release skill: run `python3 tools/check_jp_dict_upstream_changes.py --json --fail-on-error`; if `hasChanges` is false stop immediately; otherwise verify `tools/test_llm_lexicon_calibration.py`, score changed surfaces with Qwen3.5-2B (or stop with instructions if no GPU/llama-server is reachable), compile MYASRDIC v1 binaries, and publish only changed `lexicon-jp-*` / `lexicon-jawiki-*` prereleases (`--prerelease --latest=false`) without affecting `v*` Latest or `main-head`.
```

### Option B: Local Sidecar Configuration (`~/.gemini/config/sidecars/jp-lexicon-weekly-release/sidecar.json`)
```json
{
  "display_name": "Weekly JP Lexicon Calibration & Release",
  "description": "Checks upstream Mozc/mozcdic-ut updates weekly and publishes calibrated MYASRDIC v1 prereleases under CC BY-SA isolation.",
  "builtin": "schedule",
  "args": [
    "CRON_TZ=Asia/Tokyo 0 4 * * 1",
    "agentapi",
    "new-conversation",
    "--",
    "In ${repo_dir}, execute the jp-lexicon-weekly-release skill (.agents/skills/jp-lexicon-weekly-release/SKILL.md)."
  ],
  "arguments": [
    {
      "key": "repo_dir",
      "description": "Local path to kenichikurihara/jotinput",
      "workspace_arg": {}
    }
  ],
  "agent_permissions": {
    "workspace_uris": ["${repo_dir}"],
    "access_grants": [
      "command(python3 tools/check_jp_dict_upstream_changes.py)",
      "command(python3 tools/test_llm_lexicon_calibration.py)",
      "command(python3 tools/calibrate_mozc_dict_with_llm.py)",
      "command(python3 tools/package_jp_lexicon_release.py)",
      "command(gh release)",
      "command(gh workflow run)"
    ]
  }
}
```
