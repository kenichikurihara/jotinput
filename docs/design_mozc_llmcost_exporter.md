# Design Doc: Mozc 互換 LLM コストエクスポータ(`tools/export_mozc_llmcost.py`)

- Status: **Implemented (P0)**
- 親計画: [`plan_mozc_community_weight_publication.md`](plan_mozc_community_weight_publication.md) の P0
- 評価計画: [`plan_mozc_native_evaluation.md`](plan_mozc_native_evaluation.md)(P1。本エクスポータの出力を評価する)
- 関連実装:
  - [`tools/export_mozc_llmcost.py`](../tools/export_mozc_llmcost.py)(F1/F2/F3 生成・V1–V8 検証・`apply-overlay`)
  - [`tools/mozc_compat/mergeut_normalize.py`](../tools/mozc_compat/mergeut_normalize.py)(`utuhiro78/merge-ut-dictionaries` 正規化移植)
  - [`tools/test_export_mozc_llmcost.py`](../tools/test_export_mozc_llmcost.py)(ユニットテスト T1–T10)
  - [`tools/calibrate_mozc_dict_with_llm.py`](../tools/calibrate_mozc_dict_with_llm.py)(`parse_dictionary_file`、`MozcCostCalibrator`、`predict_cost_raw`、`classify_cost_source`、`load_score_cache_with_meta`、`LicenseIsolationError` 群)
  - [`tools/package_jp_lexicon_release.py`](../tools/package_jp_lexicon_release.py)

---

## 1. 目的とスコープ

### 目的

JotInput が週次で作っている LLM 較正コストを、**Mozc のビルド手順と merge-ut-dictionaries の手順にそのまま入る形**で出力することです。出力は決定的で検証可能なものにします。

### スコープ

- F1: Mozc システム辞書形式の 5 列 TSV
- F2: コストオーバーレイ TSV
- F3: 生スコアと較正モデル
- これらの生成、検証、マニフェスト作成
- merge-ut-dictionaries の出力にオーバーレイを適用する補助コマンド(`apply-overlay`)。P1 の評価(M2 / M4 アーム)とコミュニティへの提案の両方で使います。

### 非スコープ

- Mozc の `mozc.data` の配布
- Mozc 本体との重複除去(merge-ut の責務)
- Android 側の変更(`DictionaryUpdateTracker` や `jp-lexicon-metadata.json` の契約は不変)

---

## 2. 設計を左右する上流の事実(2026-12-11 に確認)

merge-ut-dictionaries(`src/merge/merge_dictionaries.py`)は次の処理をしています。

1. **全 UT エントリの `left_id` / `right_id` を、Mozc `id.def` で ` 名詞,一般,` に当たる ID で上書きする**。master の `id.def` から動的に取得しています。
   → UT 辞書のエントリは、実運用では品詞情報を持ちません。
2. Mozc の `dictionary0*.txt` と `(yomi, hyouki)` が重複する UT エントリを削除します。
3. `normalize_entry()` で表記を正規化し、`remove_short_or_long_hyouki()` で極端な長さの表記を除外します。
4. `apply_jawiki_hit()` で、**コストを jawiki 索引(CC BY-SA)のヒット数から再計算**します。
   - ヒット 0: `9000 + cost//20`
   - ヒット 1: `8000 + cost//20`
   - ヒット 2 以上: `8000 - hit*10`(hit は 30 で上限)
   - 英数字だけの表記でヒット 0 のものは**削除**されます。

### 帰結

- **品詞キーは不要です**。F2 の結合キーは `(reading, surface)` にします。親計画 §8-2 はこれで解決します。
- F1 の ID 方針は、既定で merge-ut と同じ「名詞,一般」にします(`--id-policy noun-general`)。
- merge-ut 側では表記が正規化されるので、**正規化後の表記でも突き合わせられるように**、F2 に `surface_mergeut` 列を持たせます(§4.2)。
- UT の実運用コストは **7,000〜9,xxx 帯**に集中します。一方、我々の較正値は `[3000, 14000]` の範囲です。Mozc 中核語彙を押しのけるリスクがあるため、**コストの下限(floor)は評価で決めるパラメータとして外に出します**(§5.3。P1 の評価計画 §5 で dev 分割を使って掃引します)。

---

## 3. 入力

| 入力 | 取得元 | 検証 |
| :--- | :--- | :--- |
| 上流辞書テキスト(`mozcdic-ut-*.txt(.bz2)`) | パイプラインと同じ取得ロジック。CI では `lexicon-jp-*` の対応リビジョン | ファイルの SHA-256 と、上流の Atom フィードのエントリ ID をマニフェストに記録 |
| `scores_<id>.tsv.gz` | `lexicon-jp-<tag>` / `lexicon-jawiki-<tag>`。`hydrate_score_caches` を再利用 | メタデータの SHA-256、`model_id` / `scoring_method` / `context_prefix` の互換性(`assert_score_cache_compatible`) |
| `calibration_model.json` | **`lexicon-jp-<tag>` だけ**から取得 | `MozcCostCalibrator.from_dict`(アンカーが `mozc_general` であることを検証) |
| Mozc `id.def` | `--mozc-id-def <path>` か `--mozc-commit <sha>`(raw.githubusercontent から取得) | SHA-256 を記録。` 名詞,一般,` の行がちょうど 1 つあること |
| (検証用)`dict_<id>.bin.gz` | 同じリリースタグ | §6 V5 の一致検証に使う |

### jawiki の扱い

- `calibration_model.json` は jp チャネル(permissive)から**読み取り専用**で使います。permissive から CC BY-SA 側へ読む向きなので、ライセンス上問題ありません。逆向き(jawiki の情報を jp チャネルに流すこと)は既存の `assert_*` で禁止されています。
- 出力は jawiki チャネル専用ディレクトリに限定します。

---

## 4. 出力フォーマット仕様

共通の規則:

- UTF-8(BOM なし)、改行は LF、区切りはタブ
- 行は「reading の UTF-8 バイト列 → surface の UTF-8 バイト列 → cost」の昇順でソートし、**バイト単位で決定的**にします。
- 圧縮は決定的に行います(gzip は `mtime=0`。bz2 はレベル 9 に固定)。

### 4.1 F1: `mozcdic-llmcost-<id>.txt.bz2`

```
reading<TAB>left_id<TAB>right_id<TAB>cost<TAB>surface
```

- **ヘッダ行もコメント行も置きません**。Mozc の `dictionary0*.txt` と同じ形にし、`#` で始まる表層(例: `#SleepMeister`)との衝突を構造的に避けます。PR #33 で直した不具合の再発防止です。
- `left_id = right_id = <id.def の 名詞,一般 の ID>`(`--id-policy noun-general`、既定)。
  - `--id-policy preserve` を指定すると上流の ID を残しますが、その場合は全 ID が指定 `id.def` に存在することを検証します。
- `cost` は `llm_cost`(§5)。
- `(reading, surface)` が重複したら最小コストの 1 行に縮約します。
- 来歴はすべてサイドカーの `mozcdic-llmcost-<id>.meta.json` に書きます。

### 4.2 F2: `mozc-llmcost-overlay-<id>.tsv.gz`

1 行目は**固定の列名ヘッダ**です(パーサは 1 行目を必ずヘッダとして読み飛ばします)。コメント行はありません。

| 列 | 型 | 説明 |
| :--- | :--- | :--- |
| `reading` | str | 正規化済みの読み(平仮名) |
| `surface` | str | 上流のままの表層 |
| `surface_mergeut` | str | merge-ut の `normalize_entry()` と同等の処理をした表層。merge-ut で除外される表層は空文字 |
| `llm_cost` | int16 | クランプ済みのコスト。F1 と同じ値 |
| `llm_cost_raw` | float(小数第 2 位) | クランプ前の較正値 |
| `nll` | float | Qwen3.5-2B の bigram 分解 NLL |
| `n_tokens` | int | トークン数 |
| `upstream_cost` | int または空 | 上流ファイルの元のコスト(merge-ut による再計算の前) |
| `cost_source` | enum | `llm` / `upstream_fallback`(NLL 欠損)/ `default`(NLL もコストも無い) |

- merge-ut の `normalize_entry` / `remove_short_or_long_hyouki` は Apache-2.0 のコードです。`tools/mozc_compat/mergeut_normalize.py` に**出典を明記して移植**し、上流の挙動と一致することをテストで固定します(§8 T8)。
- 上流が変わったときは、週次ワークフローの検出器に merge-ut も追加して追従します。

### 4.3 F3

- `scores_<id>.tsv.gz` と `calibration_model.json` は既存アセットを再掲します(SHA-256 は一致させます)。
- 加えて `SCHEMA.md` を同梱します。内容は列の定義、NLL の定義(`"これは"` 接頭辞、bigram 分解)、較正モデルの適用手順の擬似コードです。

### 4.4 共通ファイル

- `manifest.json`:
  - `formatVersion: 1`
  - `channel`
  - `mozcCommit`、`idDefSha256`、`nounGeneralId`
  - `upstream`(source ごとの URL、SHA-256、フィードのエントリ ID)
  - `scoreCacheSha256`、`calibrationModelSha256`
  - `modelId`、`scoringMethod`、`contextPrefix`
  - `costFloor`、`maxCostCeiling`、`costOffset`、`idPolicy`
  - `counts`(`entries`、`llm`、`upstream_fallback`、`default`、`dedupRemoved`)
  - `license`
- `LICENSE_<id>.txt`: 既存の `build_dictionary_license_text` を拡張し、改変内容を「cost 列を LLM 較正値に置換」と明記します。
- `SHA256SUMS.txt`

---

## 5. コスト計算

### 5.1 計算式

既存の `MozcCostCalibrator.predict_cost` を**振る舞いを変えずに 2 段に分けます**。

```python
def predict_cost_raw(self, reading, surface, lid, nll, orig_cost=None, blend_alpha=0.0) -> float: ...
def predict_cost(self, ..., cost_floor_override=None) -> int:
    return clamp_round(self.predict_cost_raw(...), floor, ceiling)  # 既存の出力とビット単位で一致
```

- 回帰テストとして「全キャッシュに対して、分割前後の出力が完全に一致すること」を確認します。

### 5.2 `cost_source` の判定

| 条件 | `cost_source` | `llm_cost_raw` |
| :--- | :--- | :--- |
| NLL がある(有限値) | `llm` | 較正値 |
| NLL が無く、上流のコストがある | `upstream_fallback` | 上流のコスト |
| どちらも無い | `default` | バケットの中央値 + 1500(既存ロジック) |

- **NLL が欠損した比率が `--max-fallback-ratio`(既定 0.001)を超えたら失敗**にします。`--fail-on-missing-scores` と同じ思想です。

### 5.3 floor / ceiling と OOV オフセット (`--cost-offset`)

- 既定値は `calibration_model.json` の `costFloor` / `maxCostCeiling` (`cost_offset=0`) で、JotInput の出荷物と同じ値です(`cost_offset == 0` かつ bounds 未指定時は V5 バイナリ一致検証と 100% 等価)。
- `--cost-floor N` と `--cost-offset D` (クランプ前に全エントリへ一律加算するグローバル OOV 事前分布オフセット) を指定できます。Mozc 向けの値は P1 の評価の dev 分割(`S3-dev` + `anchor_dev`)で決め、決定値(`costFloor`, `costOffset`)と根拠を `manifest.json`・`.meta.json` に記録します。F2 の `llm_cost_raw` 列にはオフセット適用前の較正値のみを出力し、単調性・相対順位は常に保存されます。P1-v3 評価 ([`report_mozc_native_evaluation.md`](report_mozc_native_evaluation.md), Run `49752604369`) により、Mozc コミュニティ公開向けの検証済み設定は **`--cost-floor 7700 --cost-offset 1300`** (`G1`–`G5` 全ゲート `GO`) として確定済みです(CLI 既定値は後方互換のため `cost_offset=0` を維持)。
- 語ごとの調整は**一切しません**(Anti-Anecdotal Policy)。

---

## 6. 検証(`validate` サブコマンド。fail-closed)

| ID | 検証内容 |
| :--- | :--- |
| V1 | F1 の各行がちょうど 5 列。`cost` が int16 範囲内。`left_id` / `right_id` が `id.def` に存在する |
| V2 | 読みは平仮名・長音・Mozc で許可される記号だけ。表層にタブや改行が無い。不正な UTF-8 が無い |
| V3 | **エントリ集合の一致**: F1 の `(reading, surface)` 集合が、上流をパースして重複除去した集合と完全に一致する(コスト以外の差分ゼロ) |
| V4 | **往復一致**: 上流ファイルに F2 を適用(`apply-overlay --key surface`)した結果が F1 とバイト単位で一致する |
| V5 | **出荷物との一致**: floor と ceiling を出荷時と同じにしたとき、`(reading, surface)` ごとのコストが `dict_<id>.bin.gz` のトークンと一致する(全件) |
| V6 | ライセンス分離: jp チャネルのエクスポートに `jawiki` が入っていないこと。逆も同様。既存の `assert_single_dictionary_binary_isolation` / `assert_score_cache_isolated` を使う |
| V7 | 決定性: 同じ入力で 2 回実行し、全出力の SHA-256 が一致する |
| V8 | NLL 欠損比率が `--max-fallback-ratio` 以下 |

---

## 7. CLI

```sh
# 生成(jp チャネル。sudachidict / place_names / personal_names)
python3 tools/export_mozc_llmcost.py export \
  --channel jp --release-tag lexicon-jp-2026.12 \
  --upstream-dir /tmp/jp_dict_probe --mozc-commit <sha> \
  --formats f1,f2,f3 --out-dir out/mozc-llmcost/jp

# 生成(jawiki チャネル。較正モデルは jp から読み取り専用で使う)
python3 tools/export_mozc_llmcost.py export --channel jawiki --release-tag lexicon-jawiki-2026.12 \
  --calibration-from lexicon-jp-2026.12 --mozc-commit <sha> --out-dir out/mozc-llmcost/jawiki

# 検証
python3 tools/export_mozc_llmcost.py validate --dir out/mozc-llmcost/jp --check-release lexicon-jp-2026.12

# merge-ut の出力(mozcdic-ut.txt)のコストを置き換える(P1 評価と上流提案で使う)
python3 tools/export_mozc_llmcost.py apply-overlay \
  --mergeut-file mozcdic-ut.txt --overlay out/mozc-llmcost/jp/mozc-llmcost-overlay-*.tsv.gz \
  --key surface_mergeut --on-miss keep --report coverage.json --out mozcdic-ut.llmcost.txt
```

- `apply-overlay` は merge-ut の出力の**行集合を一切変えず**、cost 列だけを置き換えます。
- 一致しなかった行は `--on-miss keep`(元のコストを残す)か `fail` で扱います。
- 一致率は `coverage.json` に記録します。
- これにより、P1 の評価で「エントリ集合が同じでコストだけ違う」A/B を作れます。

---

## 8. テスト(`tools/test_export_mozc_llmcost.py`、unittest)

| ID | ケース |
| :--- | :--- |
| T1 | 小さな `id.def` と UT 断片から、期待どおりの F1 / F2 がバイト単位で生成される |
| T2 | `#` で始まる表層(`#SleepMeister`)が F1 / F2 / apply-overlay のすべてで欠落しない |
| T3 | カタカナの読みが平仮名に正規化され、重複が最小コストに縮約される |
| T4 | NLL 欠損時の `cost_source`。欠損比率が閾値を超えると失敗する |
| T5 | `predict_cost` の分割前後で出力がビット単位で一致する(合成キャッシュ + 実在の `calibration_model.json` フィクスチャ) |
| T6 | V5: `compile_myasrdic_v1` で作ったバイナリとコストが一致する |
| T7 | jp エクスポートに jawiki を渡すと `LicenseIsolationError` になる。逆も同様 |
| T8 | `mergeut_normalize` が merge-ut 上流の `normalize_entry` / `remove_short_or_long_hyouki` と同じ出力を返す(上流コードから生成したゴールデンケース) |
| T9 | 決定性(2 回実行して SHA-256 が一致) |
| T10 | `apply-overlay` が行集合を保存し、一致率を正しく報告する |

- CI では `publish-jp-lexicon-release.yml` の「Python Calibration & License Isolation Safety Gate」ステップにこのテストを追加します。Android CI は `tools/*.py` を `paths-ignore` しているためです。
- ローカルでは `python3 -W error::ResourceWarning -m unittest tools/test_export_mozc_llmcost.py -v` を必須にします。

---

## 9. 配布との統合(P2 で有効化)

- `publish-jp-lexicon-release.yml` に `publish_mozc_exports` 入力を追加します。**P1 の評価ゲートを通過するまでは既定 `false`** です。
- タグ:
  - `mozc-llmcost-<YYYY.MM>` / `mozc-llmcost-latest`(jp)
  - `mozc-llmcost-jawiki-<YYYY.MM>` / `mozc-llmcost-jawiki-latest`
  - いずれも `--prerelease --latest=false`
- `manifest.json` は最後にアップロードします(既存のメタデータ順序規約と同じ)。
- 週次の `weekly-jp-lexicon-check.yml` が上流の変化を検出したときだけ再生成します。差分スコアリングにより、追加の LLM 推論は差分の語だけです。

---

## 10. 性能見積り・実測値・検証結果

- **目標予算**: 10 分以内、ピークメモリ 3 GB 以内(Python 3.12 標準ライブラリの辞書単位ストリーミング解放)。
- **実測結果 (2 vCPU Linux VM / Python 3.12.16)**:
  - **`jp` チャネル** (`sudachidict`, `place_names`, `personal_names` / 合計 `1,575,193` 重複排除後エントリ):
    - 実測時間: **79.68s** (`lexicon-jp-latest` からスコア・較正モデルをハイドレートして生成+検証の前段まで)、ローカルキャッシュ利用時 **91.71s** / 最大子プロセス RSS **1,236.8 MiB**
    - 内訳: `sudachidict` `1,272,408` 件 (`F1` `12.83 MB`, `F2` `33.79 MB`) / `place_names` `214,496` 件 (`mergeutKept=213,655`, `mergeutFilteredOut=841`, `F1` `2.10 MB`, `F2` `5.60 MB`) / `personal_names` `88,289` 件 (`F1` `0.85 MB`, `F2` `2.12 MB`)。`fallback=0` 件
    - `validate --check-release lexicon-jp-latest`: **V1〜V8 全合格** (`v5BinaryParityChecked=true` により `dict_*.bin.gz` と全件コスト完全一致)
  - **`jawiki` チャネル** (`jawiki` / `1,262,012` 重複排除後エントリ、`lexicon-jp-latest` から `calibration_model.json` を読み取り専用参照):
    - 実測時間: **68.22s** (`lexicon-jawiki-latest` ハイドレート含む)、`fallback=0` 件 (`F1` `14.28 MB`, `F2` `35.41 MB`、`calibration_model.json` 非出力を確認)
    - `validate --check-release lexicon-jawiki-latest`: **V1〜V8 全合格** (`v5BinaryParityChecked=true` で `dict_jawiki.bin.gz` と全件コスト完全一致)

---

## 11. リスクと対策

| リスク | 対策 |
| :--- | :--- |
| merge-ut の正規化が変わり、`surface_mergeut` が一致しなくなる | T8 のゴールデンを上流のコミットに固定する。週次の検出器に merge-ut を追加し、変化したらテストを失敗させる |
| 較正コストが UT の帯域より低く、中核語彙を押しのける | floor を P1 評価の dev 分割で決める。評価で非劣性を確認するまでは公開しない |
| Mozc の `id.def` が変わる | 既定の `noun-general` は毎回 `id.def` から ID を引き直す。`mozcCommit` を記録する |
| CC BY-SA の混入 | V6 と既存の assert 群。jp と jawiki で出力ディレクトリとタグを分ける |
