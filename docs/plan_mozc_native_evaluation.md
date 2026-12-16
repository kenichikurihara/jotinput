# 詳細計画: Mozc 本体 (`google/mozc`) による LLM 較正コスト評価 (P1)

- Status: **Completed (P1 — GO)**
- 評価レポート: [`report_mozc_native_evaluation.md`](report_mozc_native_evaluation.md) (P1-v3 Run `49752604369`, `cost_floor=7700`, `cost_offset=1300`, 総合判定 **`GO` (`G1`–`G5` 全合格)**; 履歴: P1-v1 Run `49560016126`, P1-v2 Run `49748262199`)
- 親計画: [`plan_mozc_community_weight_publication.md`](plan_mozc_community_weight_publication.md) (P1)
- 入力仕様: [`design_mozc_llmcost_exporter.md`](design_mozc_llmcost_exporter.md) (P0)
- 対象 Mozc リビジョン: `google/mozc` `master` SHA `2b9916deb8204f121a91e6ddad7bf88f0567d706` (調査時点。実際の評価実行時にコミット SHA を固定し、結果レポートへ記録する)

---

## 1. 目的と前提

### 1.1 なぜ JotInput 内部の評価だけでは不十分か

先行評価(`prebuilt_dict_topline_eval`)では JotInput 独自の Viterbi エンジン上で 5 スイート合算 Top-1 が 72.28% (`Arm1`) → 72.40% (`Arm3`) となったが、**これをそのまま Mozc 本体での効果と見なすことはできない**。理由は以下のとおり Mozc 本体の変換パイプラインが大きく異なるためである。

1. **デコーダと連接行列**: Mozc は独自の Viterbi デコーダ、文節境界規則 (`segmenter.def`)、共起テーブル (`collocation.txt` / `collocation_suppression.txt`)、および接続コスト行列を使う。
2. **リライタ群**: 候補生成後に SingleKanji・Variants・Number・Emoticon・UserBoundaryHistory などのリライタが候補順位やセグメント構成を書き換える。
3. **辞書ビルド時フィルタ**: `//data/dictionary_oss:mozc_dataset_for_oss` ビルド時に `gen_filtered_dictionary` (`dictionary_filter.tsv`) と `gen_aux_dictionary` (`aux_dictionary.tsv`) が通る。

### 1.2 P0 調査で見えた最大の技術リスク

[`design_mozc_llmcost_exporter.md`](design_mozc_llmcost_exporter.md) §2 で確認したとおり、上流の `utuhiro78/merge-ut-dictionaries` (`src/merge/merge_dictionaries.py`) は以下の特異な処理を行う。

- すべての UT エントリの `left_id` / `right_id` を Mozc の `名詞,一般` ID で上書きする。
- `apply_jawiki_hit()` により、**実運用コストを `7,000〜9,xxx` 帯に圧縮**している。

一方、JotInput の LLM 較正コストは `[3000, 14000]` の範囲をとる。Mozc 本体の Viterbi 上で低コスト帯 (3000〜6000) の拡張語彙が Mozc 中核語彙を不適切に押しのけないか、逆に 9000 台に寄せすぎて新語・固有名詞が埋もれないかを **Mozc 実機 (`mozc.data`) の変換結果で直接検証する**ことが本計画の目的である。

### 1.3 成果物

- 再現可能な評価ハーネス一式: `tools/mozc_eval/` 配下に配置
- 最終評価レポート: `docs/report_mozc_native_evaluation.md` (全メトリクス・統計検定・退行ケース分析を含む)
- 評価生データ: 各アームの `mozc.data` ハッシュ、変換結果 JSONL / Quality Regression TSV

---

## 2. 比較アーム設計(統制実験)

エントリ集合・正規化・品詞 ID の違いによる交絡を排除し、**「コスト値の違いだけ」の効果を厳密に分離**するため、以下の 5 主アーム (`M0`–`M4`) と 1 補助サニティアーム (`M2-direct`) を定義する。

| アーム | 辞書構成 | 品詞 ID・正規化・重複除去 | コスト算出方法 | ライセンス区分 | 役割 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **`M0`** | Mozc OSS 本体のみ (`dictionary00..09.txt` + `zip_code_data`) | Mozc OSS 標準 | Mozc CRF 標準コスト | Permissive | ベースライン |
| **`M1`** | Mozc OSS + `merge-ut` permissive 3 辞書 (`sudachidict`, `place_names`, `personal_names`、`jawiki=false`) | `merge-ut` 標準 (`名詞,一般` 統一、Mozc 重複除去あり) | `merge-ut` 現行コスト (`apply_jawiki_hit` 由来) | Permissive 辞書 + **CC BY-SA 索引依存コスト** | Permissive 拡張の比較対象 |
| **`M2`** | **`M1` と 100% 同一エントリ** | **`M1` と 100% 同一** | `export_mozc_llmcost.py apply-overlay --key surface_mergeut` で `jp` チャネル LLM 較正値 (`cost_floor = floor*`) に置換 | **完全 Permissive** (Qwen Apache-2.0 + Mozc OSS) | **主評価対象 (permissive)** |
| **`M3`** | Mozc OSS + `merge-ut` デフォルト 4 辞書 (`jp` 3 辞書 + `jawiki`) | `merge-ut` 標準 | `merge-ut` 現行コスト (`apply_jawiki_hit` 由来) | CC BY-SA 混在 | 実世界の標準 `mozc-ut` 比較対象 |
| **`M4`** | **`M3` と 100% 同一エントリ** | **`M3` と 100% 同一** | `apply-overlay` で `jp` + `jawiki` LLM 較正値 (`cost_floor = floor*`) に置換 | CC BY-SA (各チャネル分離較正) | **主評価対象 (full UT)** |
| **`M2-direct`** | Mozc OSS + F1 (`mozcdic-llmcost-{sudachidict,place_names,personal_names}.txt.bz2` を直接追記、`merge-ut` 非経由) | F1 (`名詞,一般`、ファイル内最小コスト重複排除) | `jp` チャネル LLM 較正値 (`cost_floor = floor*`) | **完全 Permissive** | 実利用手順 (`bzcat >> dictionary00.txt`) のサニティ確認 |

### 統制実験の不変条件

1. **エントリ集合の厳密一致**: `M2 vs M1` および `M4 vs M3` は `(reading, left_id, right_id, surface)` のマルチセットが 100% 一致することを検証する。`apply-overlay` の未一致率 (`coverage.json`) は **0.1% 未満** を要求し、未一致行のみ `--on-miss keep` とする。
2. **学習履歴の完全無効化**: 全アームで新鮮な空の `TempDirectory` をプロファイルディレクトリに指定し、`config.set_history_learning_level(config::Config::NO_HISTORY)` を強制して入力順序依存・過去変換学習の混入を防ぐ。
3. **同一リビジョン・同一ビルド条件**: 全アームで同一の `google/mozc` コミット SHA および同一の `bazelisk build --config release_build` オプションを用いる。

---

## 3. 評価データセットと重複・リーク防止

事前の重複調査により、[`tools/eval_1000_cases.tsv`](../tools/eval_1000_cases.tsv) (1,000 件) と [`tools/eval_500_natural_empty.tsv`](../tools/eval_500_natural_empty.tsv) (500 件) はいずれも [`tools/eval_dataset_10000.jsonl`](../tools/eval_dataset_10000.jsonl) (10,000 件) の **100% 部分集合**であることが判明している。これらを単純合算(従来の n=11,950 方式)すると同一文例が二重・三重に重み付けされるため、**本計画では単純合算を禁止**し、役割の異なる 4 つの独立スイート (`S1`–`S4`) として分離評価する。

### S1: Mozc 公式 Quality Regression テスト

- **データ源**: `google/mozc/src/data/test/quality_regression_test/`
  - `oss.tsv` (500 件: OSS 版品質回帰スイート)
  - `regression.tsv` (183 件: 既知回帰ケース)
  - `myoji.tsv` (~2.43 MB: 苗字変換スイート — `personal_names` 拡張による不自然な苗字優遇の有無を監視)
- **実行バイナリ**: 無改変の `//converter:quality_regression_main`
- **役割**: Mozc 公式の回帰テストで退行が出ないことの証明。

### S2: 第三者標準ベンチマーク `AJIMEE-Bench`

- **データ源**: `azooKey/AJIMEE-Bench` (`JWTD_v2/v1/evaluation_items.json`)
  - 200 件 (左文脈あり `context_text` 非空: 100 件 / 左文脈なし: 100 件)
  - 各文例に複数許容正解 `expected_output` を持ち、指標は Accuracy@1 (`calculate_accuracy_at1`) および MinCER (`calculate_MinCER`)。
- **ライセンス・評価衛生ルール**: 元データは CC BY-SA 3.0 であるため、本リポジトリへはコミットせず**評価実行時のみローカルへ一時取得**する。また **厳格なテスト専用ホールドアウト**とし、較正パラメータや §5 の `cost_floor` 選定には一切使用しない。
- **役割**: 社外・第三者が作成した文脈付き長文中心のベンチマークによる独立検証。

### S3: JotInput 汎用かな漢字ベンチマーク ([`tools/eval_dataset_10000.jsonl`](../tools/eval_dataset_10000.jsonl))

- **規模と内訳**: 10,000 件
  - ドメイン別: `web_article` 8,339 件 / `dialogue` 1,321 件 / `homophone_matrix` 340 件
  - 左文脈あり (`context_prev` 非空): 8,598 件 / 左文脈なし: 1,402 件
- **分割**: §5 の手順に従い、**`dev` (20%, 2,000 件)** と **凍結 `test` (80%, 8,000 件)** に固定分割する。
- **必須診断スライス (`test` 8,000 件上)**:
  1. 全体集計 (`test` 8,000 件)
  2. Mozc OSS OOV / 拡張寄与スライス (`M0` で誤り、または正解語彙が拡張辞書にのみ含まれる文例群)
  3. Mozc OSS IV 非退行スライス (`M0` で Top-1 正解していた文例が `M1`/`M2`/`M3`/`M4` で誤答に転じる率)
  4. ドメイン別 (`web_article`, `dialogue`, `homophone_matrix`)
  5. 左文脈あり (`ReconstructHistory` 使用) vs 左文脈なし

### S4: 補助スイート(非退行監視、独立セット)

- [`tools/eval_nbest_diversity_dataset.jsonl`](../tools/eval_nbest_diversity_dataset.jsonl) (350 件): 同音語幹・N-best 候補の多様性および `forbidden_substrings` (不自然な区切り誤変換) の出現監視。
- [`eval/flick_headroom_dataset_100.json`](../eval/flick_headroom_dataset_100.json) (100 件): フリック特有のスケルトン入力等を除外し、通常のかな漢字変換入力として Mozc が受理できるサブセットのみを明示抽出して参考集計する。

---

## 4. Mozc ビルドと評価ハーネス設計

### 4.1 `mozc.data` ビルド手順

1. **ビルド環境**: `google/mozc/.github/workflows/linux.yaml` に準拠 (`ubuntu-26.04` または `ubuntu-24.04` + `bazelisk` + `libibus-1.0-dev qt6-base-dev`、`ANDROID_NDK_HOME=""`)。
2. **`google/mozc` への最小ローカルパッチ**:
   - `src/data/dictionary_oss/BUILD.bazel` の `filegroup(name = "base_dictionary_data", ...)` に `dictionary_ext.txt` を 1 行追加する。
   - `base_dictionary_data` は `:filtered_dictionary` (`gen_filtered_dictionary`) と `:aux_dictionary` (`gen_aux_dictionary`) の両方に渡されるため、実際の `merge-ut` の利用手順 (`cat mozcdic-ut.txt >> dictionary00.txt`) と等価のパイプラインを通しつつ、`dictionary00.txt` 自体を汚さずにアームごとの差し替えが可能になる。
3. **アーム別ビルドと成果物退避**:
   - `M0` では空の `dictionary_ext.txt`、各実験アームでは対象辞書を `dictionary_ext.txt` に配置して `bazelisk build //data_manager/oss:mozc.data --config release_build` を実行する。
   - 出力 `src/bazel-bin/data_manager/oss/mozc.data` を `artifacts/mozc_<arm>.data` へコピーし、SHA-256 とファイルサイズを記録する。C++ ツール群のコンパイルは Bazel キャッシュにより 2 アーム目以降ほぼ再利用される。

### 4.2 評価バイナリ(2 本立て)

#### バイナリ 1: 無改変 `//converter:quality_regression_main` (S1 用)

```sh
bazel-bin/converter/quality_regression_main \
  --data_file=artifacts/mozc_<arm>.data \
  --data_type=oss \
  --engine_type=desktop \
  --test_files=data/test/quality_regression_test/oss.tsv,data/test/quality_regression_test/regression.tsv,data/test/quality_regression_test/myoji.tsv \
  --output=out/qr_<arm>_desktop.tsv
```

- Mozc 標準の `QualityRegressionUtil::GetRank` と `RE2::FullMatch` による `OK:` / `FAILED:` 出力をそのまま集計する(副次条件として `--engine_type=mobile` も取得)。

#### バイナリ 2: 専用 C++ バッチ評価ハーネス `mozc_eval_batch_main` (S2 / S3 / S4 用)

**既存 `//converter:converter_main` では不十分な具体的理由**:
`google/mozc/src/converter/converter_main.cc` を精査した結果、標準入出力から `startconversion` / `startprediction` / `disableuserhistory` を実行できる一方、**`ConverterInterface::ReconstructHistory(Segments*, preceding_text)` を呼び出すコマンドが存在しない**。そのため `AJIMEE-Bench` (100/200 件) や `eval_dataset_10000` (8,598/10,000 件) の左文脈付き変換を再現できない。また対話出力のテキストパースによる誤解釈やプロセス通信レイテンシの混入も避ける必要がある。

そこで ~150 行の軽量 C++ バイナリ `mozc_eval_batch_main` を Bazel 上でビルドする (`//engine:eval_engine_factory`、`//converter:converter_interface`、`//composer:composer`、`//request:conversion_request` にリンク)。

- **初期化**:
  - `mozc::CreateEvalEngine(data_file, "oss")` で `artifacts/mozc_<arm>.data` をロード。
  - 新鮮な `TempDirectory` を設定し、`config.set_history_learning_level(config::Config::NO_HISTORY)` で履歴学習を無効化。
  - `--engine_type=desktop` (標準 `Request` + `StartConversion`、**主条件**) と `--engine_type=mobile` (`FillMobileRequest` + `StartPrediction`、**副次条件**) の両モードに対応。
- **変換ループ (JSONL 入出力)**:
  - 入力 1 行 (`id`, `reading`, `context_prev`) ごとに `Segments` と `Composer` を初期化。
  - `context_prev` が非空の場合、`converter->ReconstructHistory(&segments, context_prev)` で確定済み左文脈セグメントを構築してから `composer.SetPreeditTextForTestOnly(reading)` を設定し変換を実行。
  - `std::chrono::steady_clock` で C++ 変換単体の所要時間 `elapsed_us` を計測。
  - 出力 JSONL へ `{id, top1, segments: [...], nbest: [...], elapsed_us}` を書き出す(各文節の Top-1 連結文字列だけでなく N-best およびセグメント境界を保持し、§6 の Top-3 / Top-5 / MRR・N-best 多様性計算に使う)。
- **無改変バイナリとのクロスチェック (セルフテスト)**:
  - 文脈なしの 100 クエリについて、無改変の `//converter:converter_main --engine_data_path=... --engine_name=oss --engine_type=desktop` (なお `converter_main.cc` の `IsConsistentEngineNameAndType` の制約により `mobile` 指定時は `--engine_name=""` が必要) の出力と `mozc_eval_batch_main` の Top-1 を突き合わせ、**100% 一致**を確認してから本測定に入る。

---

## 5. Dev / Test 分割と `cost_floor` 掃引プロトコル

P0 の設計 ([`design_mozc_llmcost_exporter.md`](design_mozc_llmcost_exporter.md) §2・§5.3) で示したとおり、`merge-ut` は `7,000〜9,xxx` 帯の狭い範囲にコストを置くため、JotInput 向けの既定下限 `3000` をそのまま Mozc 本体に持ち込むと、拡張語彙が Mozc の基本語彙を押しのける恐れがある。一方で、Anti-Anecdotal Policy に従い**個別単語のコスト調整は一切行わず**、単一のスカラーハイパーパラメータ `cost_floor` のみを `dev` 分割で最適化する。

### 5.1 決定的な Dev / Test 分割

- `tools/eval_dataset_10000.jsonl` (10,000 件) を、`domain` ごとに層別化したうえで各レコードの決定ハッシュ `sha256(f"mozc-eval-v1:{id}")` に基づき **20% (`dev`: 2,000 件) / 80% (`test`: 8,000 件)** に固定分割する。
- 分割 ID リストとその SHA-256 を `tools/mozc_eval/splits.json` に永続化する。
- S1 (公式 QR)、S2 (`AJIMEE-Bench`)、S3-`test` (8,000 件)、S4 は **`cost_floor` 選定中には一切実行・参照しない**。

### 5.2 掃引グリッドと選定基準

- **掃引グリッド** (`max_cost_ceiling = 14000` は固定):
  `cost_floor` $\in \{3000,\ 4500,\ 6000,\ 7000,\ 7500\}$ の 5 点で `M2(floor)` をビルドし、S3-`dev` 上で評価する。
- **選定基準** (`M2(floor)` vs `M1` および `M0` on S3-`dev`):
  1. **制約条件 1 (IV 非退行)**: `M0` に対する IV 退行率 (`M0` 正解 → `M2` 誤り) $\le$ `M1` の IV 退行率
  2. **制約条件 2 (非劣性)**: `M2(floor)` の S3-`dev` Top-1 $\ge$ `M1` の S3-`dev` Top-1
  3. **目的関数**: 制約を満たす候補の中で S3-`dev` Top-1 を最大化する値(同点時のタイブレーク: MRR 最大 → IV 退行率最小)
- 選定された `floor*` をロックした後、`M2(floor*)` と `M4(floor*)` (および `M2-direct(floor*)`) を最終ビルドし、凍結テスト一式 (`S1`, `S2`, `S3-test`, `S4`) を **1 回だけ** 実行する。バイアス検証の透明性確保のため、`dev` 掃引 5 点の全数値表も最終レポートに掲載する。

---

## 6. 評価指標・統計検定・エラー分析

### 6.1 評価指標

- **主要精度指標**:
  - **Top-1 完全一致率**: Top-1 全文一致割合(`AJIMEE-Bench` など複数許容正解がある場合はいずれかとの一致)
  - **MinCER / 平均 CER**: 正解集合に対する最小文字誤り率(編集距離 / 参照文字長)
  - **Top-3 / Top-5 正解率・MRR**: N-best 上位での救済性能(単文節 Top-K および `QualityRegressionUtil::GetRank` 相当の連結ランク)
  - **S1 公式 Quality Regression**: OK 件数 / FAILED 件数および `M0` からの新規退行リスト
- **運用・性能指標**:
  - C++ 変換レイテンシ: p50 / p95 / p99 (`ms`) (`elapsed_us` 集計)
  - `mozc.data` バイナリサイズ (`MB`)

### 6.2 統計的検定と非劣性マージン

主な比較対 (`M2 vs M1`, `M4 vs M3`, `M2 vs M0`, `M4 vs M0`) に対して以下を実施する。

- **両側正確 McNemar 検定 ($\alpha = 0.05$)**: 同一文例上の Top-1 正誤ペアの勝敗数 (wins / losses) から有意差を判定。
- **層別ブートストラップ 95% 信頼区間 (10,000 回リサンプリング)**: ドメイン層比を維持したリサンプリングにより $\Delta\text{Top-1}$ と $\Delta\text{CER}$ の 95% 信頼区間を算出。
- **非劣性マージン**: $\Delta\text{Top-1} \ge -0.10\text{ pt}$、かつ 95% 信頼区間の下限が $-0.20\text{ pt}$ を上回ること。

### 6.3 定性エラー分析(必須)

`M2` が `M1` に負けた文例、および `M4` が `M3` に負けた文例から上位 30 件(敗戦が 30 件未満なら全件)を抽出し、以下の 5 カテゴリに分類して件数と代表例をレポートに記載する。

1. `名詞,一般` への品詞統合による接続衝突
2. 過度な低コストによる Mozc 中核語彙の押し出し
3. 同音異義語の頻度逆転
4. 文節境界・セグメント分割の変化
5. 表記ゆれ・正規化差分

---

## 7. Go / No-Go 公開ゲート判定基準

[`plan_mozc_community_weight_publication.md`](plan_mozc_community_weight_publication.md) の **P2(コミュニティ向け公開有効化)** へ進むための必須条件を定める。以下の **G1〜G5 すべて** を満たした場合のみ Go とする。

| ゲート ID | 対象 | 合格基準 |
| :--- | :--- | :--- |
| **`G1`** | S1: Mozc 公式 QR | `oss.tsv` + `regression.tsv` において `M2 vs M1` で純退行ゼロ (`losses - wins <= 0`)、`myoji.tsv` で非劣性、かつ `M0` に対する新規 FAILED が `M1` 以下 |
| **`G2`** | S3-`test`: Permissive (`M2 vs M1`) | Top-1 が非劣性マージン内 ($\Delta \ge -0.10\text{ pt}$、95% CI 下限 $> -0.20\text{ pt}$) かつ MinCER が非劣性 |
| **`G3`** | S3-`test`: Full UT (`M4 vs M3`) | Top-1 および MinCER が非劣性マージン内 |
| **`G4`** | S2: `AJIMEE-Bench` | `M2 vs M1` および `M4 vs M3` の双方で Accuracy@1 / MinCER に統計的有意な悪化がないこと |
| **`G5`** | 性能・ビルド健全性 | C++ 変換レイテンシ p95 の増加が基準比 $+5\%$ 以内、`mozc.data` ビルドエラーゼロ、かつ `M2-direct` (F1 直接追記) が正常ビルドしクラッシュや重大 QR 退行がないこと |

### No-Go 時の分岐方針

- いずれか 1 つでも未達の場合は **P2 公開を中止・保留**し、§6.3 のカテゴリ別分析結果から原因を特定する。
- 対策候補は較正器の正則化見直しや、`名詞,一般` 統合前提での POS バケット再設計など較正パイプライン側の改善に限る。**ライセンス分離原則に反するため、`merge-ut` 側の CC BY-SA 由来コスト (`apply_jawiki_hit`) を `M2` へブレンドする妥協は禁止する。**

---

## 8. 実行環境・コスト見積り・成果物

### 8.1 実行方式の選択

- **方式 A(推奨): 専用の手動 GitHub Actions ワークフロー (`workflow_dispatch`)**
  - `ubuntu-26.04` または `ubuntu-24.04` 上に Mozc 依存を導入し、Bazel リポジトリキャッシュを効かせて全アームの `mozc.data` ビルド・`quality_regression_main`・`mozc_eval_batch_main` を通しで実行、結果 JSON/TSV をアーティファクトとして取得する。本開発 VM は 2 vCPU であり `bazelisk` も未導入のため、CI ランナーの方が再現性・速度の両面で有利である。
- **方式 B: ローカル Docker コンテナ**
  - 本開発 VM には `/usr/bin/docker` が導入済みのため、Mozc 公式 Linux ビルド環境コンテナを用いて同一手順をローカル再現することも可能。

### 8.2 所要時間見積り

| 工程 | 初回(キャッシュなし) | 2 アーム目以降 / キャッシュあり |
| :--- | :--- | :--- |
| Mozc C++ ツール群・依存ビルド (`gen_*`, 評価バイナリ) | 約 15〜25 分 | 1 分未満 |
| 各アーム `mozc.data` ビルド (`dev` 5 点 + 最終 6 アーム) | 1 アーム約 2〜5 分 | 合計 約 30〜50 分 |
| C++ バッチ評価 + Quality Regression 実行 | — | 1 アーム約 10〜30 秒 |

### 8.3 成果物一覧

- `tools/mozc_eval/`: 分割スクリプト (`splits.json`)、C++ ハーネスソース & BUILD 定義、集計・統計検定スクリプト (正確 McNemar 検定・層別ブートストラップ)
- `docs/report_mozc_native_evaluation.md`: 最終評価レポート
- 実行時アーティファクト: `qr_*.tsv`、各アーム変換結果 JSONL、`cost_floor` 掃引テーブル、`coverage.json`

---

## 9. 制約と開示事項

評価レポートおよび将来のコミュニティ公開時に、誤解を防ぐため以下の点を明示的に開示する。

1. **`eval_dataset_10000` の粒度**: 主として文節単位のベンチマークであり、長文一括変換や会話文の自然さは `AJIMEE-Bench` および Mozc 公式 Quality Regression テストと併せて解釈する必要がある。
2. **`AJIMEE-Bench` の出典バイアス**: Wikipedia (`JWTD_v2`, CC BY-SA 3.0) 由来であるため、構造上 `jawiki` を含む `M3`/`M4` が `M0`–`M2` より語彙カバー率で有利になる。したがって **LLM コストと上流 UT コストの優劣判定は、必ず同一語彙セット同士 (`M2 vs M1` および `M4 vs M3`) で行う**。
3. **Desktop / Mobile 両モードの併記**: 漢字変換能力の主評価は Desktop モード (`StartConversion`) で行い、予測候補を含む Mobile モード (`StartPrediction`) の結果も隠さず副次評価として併記する。
4. **語単位チューニングの排除**: Anti-Anecdotal Policy に従い、評価結果を見て個別単語のコストを上書きする調整は一切行わない。
