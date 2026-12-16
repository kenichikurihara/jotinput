# 計画: LLM 較正済み辞書ウエイトを Mozc コミュニティ向けフォーマットで公開する

- Status: **Ready for P2 (P0 実装済・P1 `GO` 判定済)**
- Owner: JotInput maintainers
- 関連: [`report_mozc_native_evaluation.md`](report_mozc_native_evaluation.md) (P1 評価レポート), [`design_mozc_llmcost_exporter.md`](design_mozc_llmcost_exporter.md) (P0 設計), [`plan_mozc_native_evaluation.md`](plan_mozc_native_evaluation.md) (P1 評価計画), [`system_design_llm_dictionary_weight_calibration.md`](system_design_llm_dictionary_weight_calibration.md), [`mozc_ut_dictionary_best_practices.md`](mozc_ut_dictionary_best_practices.md), [`tools/calibrate_mozc_dict_with_llm.py`](../tools/calibrate_mozc_dict_with_llm.py), [`tools/package_jp_lexicon_release.py`](../tools/package_jp_lexicon_release.py)

---

## 1. 背景と課題

### 1.1 現在公開しているもの(Mozc とは非互換)

`lexicon-jp-*` / `lexicon-jawiki-*` プレリリースで、次のファイルを配布しています。

| アセット | 形式 | Mozc からそのまま使えるか |
| :--- | :--- | :--- |
| `dict_<id>.bin.gz` | JotInput 独自の `MYASRDIC v1`(mmap 前提のリトルエンディアン・バイナリ。64 バイトヘッダ、`<IHHI>` reading レコード、`<IHhHH>` token レコード) | **不可**。Mozc のビルドの入力は `dictionary_oss/dictionary*.txt` 形式の TSV。 |
| `scores_<id>.tsv.gz` | `surface \t NLL \t token数`(Qwen3.5-2B、bigram 分解、`"これは"` を接頭辞) | **不可**。品詞 ID もコストも持たない、生の言語モデル統計。 |
| `calibration_model.json` | 品詞バケット別の Ridge + PAVA モデル | **不可**。適用には JotInput のツールが必要。 |

### 1.2 公開する意義

- **ライセンスが明快なコスト信号**:
  - [merge-ut-dictionaries](https://github.com/utuhiro78/merge-ut-dictionaries) の README によると、単語コストの算出に `jawiki-latest-pages-articles-multistream-index.txt`(CC BY-SA)を使っています。
  - 一方、我々のコストは次の 2 つだけから作られます。
    - Apache-2.0 のモデル(Qwen3.5-2B)の尤度
    - Mozc OSS コスト(BSD-3-Clause 等)へのアンカリング
  - つまり Wikipedia に依存しない代替コストになります。permissive なソース(SudachiDict、地名、人名)の CC BY-SA 汚染を避けたい配布者には価値があります。
- **Mozc のコスト尺度に揃えた較正**: 較正モデルは Mozc OSS の CRF 学習済みユニグラムコストだけにアンカーしています(`assert_calibration_anchor_safe`)。そのため出力は Mozc の `cost` 列と同じ尺度の整数です。
- **継続的な更新**: 週次の上流チェック(`.github/workflows/weekly-jp-lexicon-check.yml`)と差分スコアリングが既に動いており、追加コストほぼゼロで追従できます。

### 1.3 エビデンス (JotInput 内部検証 + Mozc 本体実機 P1 `GO` 結果)

- **Mozc 本体 (`google/mozc`) 実機評価 (P1-v3, Run `49752604369`) — 全 5 ゲート `GO`**:
  - `cost_floor=7700, cost_offset=1300` の条件下で、Mozc 公式 Quality Regression (`G1`: `core` `M2 vs M1` `+2`, `myoji` `+1,175`), `S3-test` (`n=8,000`: `M2 vs M1` `-0.0125 pt`, `M4 vs M3` `+0.0125 pt`), `AJIMEE-Bench` (`G4`), レイテンシ/ビルド健全性 (`G5`) の **全 5 ゲート (`G1`–`G5`) に合格 (`GO`)** した。詳細は [`report_mozc_native_evaluation.md`](report_mozc_native_evaluation.md) を参照。
- *(参考: P0 以前)* `prebuilt_dict_topline_eval`(JotInput 独自の Viterbi エンジンを使用)の 5 スイート合算、n=11,950 の結果:

| Arm | Top-1 | MRR |
| :--- | ---: | ---: |
| Arm1: 未較正の上流 UT + jawiki | 72.28% | 0.7541 |
| Arm3: 較正済み jp + jawiki | 72.40% | 0.7552 |

- `eval_dataset_10000` の head-to-head(Arm3 vs Arm1)は、Top-1 で 15 勝 3 敗です。

---

## 2. 対象ユーザー(JTBD)

| ペルソナ | 状況 | やりたいこと | 期待する成果 |
| :--- | :--- | :--- | :--- |
| A. Mozc UT を自前ビルドするユーザー(AUR `mozc-ut`、fcitx5-mozc など) | `merge-ut-dictionaries` で `mozcdic-ut.txt` を作り、`dictionary00.txt` に追記してビルドしている | コストだけを差し替えて変換精度を試したい | 既存手順に 1 行足すだけで試せる |
| B. 辞書メンテナ(utuhiro78 氏など) | jawiki のページ数からコストを算出している | CC BY-SA に依存しない、あるいは補完的なコスト源を使いたい | 任意の Mozc リビジョン、任意の UT 辞書に適用できる「コスト表」 |
| C. 研究者や他 IME の開発者(SKK、AzooKey、libkkc など) | 表層の頻度推定がほしい | 言語モデル由来の表層スコアを再利用したい | 品詞やコスト体系に依存しない生スコア |

---

## 3. 公開フォーマット(提案)

### F1. Mozc システム辞書 TSV(★主成果物、ペルソナ A)

`mozcdic-ut-*.txt` や `dictionary_oss/dictionary*.txt` と**同じ 5 列**です。

```
reading<TAB>left_id<TAB>right_id<TAB>cost<TAB>surface
```

- ファイル名: `mozcdic-llmcost-<id>.txt.bz2`
  - `<id>` = `sudachidict` / `place_names` / `personal_names` / `jawiki`
  - `mozcdic-ut-*` の名前空間は utuhiro78 氏のものなので、**名前を衝突させません**。
- エントリの集合(reading、surface、id)は上流の UT 辞書と同一とし、**`cost` 列だけを LLM 較正値に置き換えます**。
- 利用手順(既存手順と同じ形):
  ```sh
  bzcat mozcdic-llmcost-sudachidict.txt.bz2 >> mozc/src/data/dictionary_oss/dictionary00.txt
  ```
- 公開しないもの:
  - `mozc_general`(較正のアンカーそのもの。Mozc 本体と同じ)
  - `emoji_symbols`(較正対象外)

### F2. コストオーバーレイ TSV(★メンテナ向け、ペルソナ B)

Mozc のリビジョンや UT のバージョンに依存しない「差し替え表」です。

```
# format: mozc-llmcost-overlay/1
# model_id: Qwen/Qwen3.5-2B (Q4_K_M bigram-factorized)
# context_prefix: これは
# calibration_anchor: mozc_general@<mozc commit>
# id_def_revision: <mozc commit>
reading<TAB>surface<TAB>pos_name<TAB>llm_cost<TAB>upstream_cost<TAB>nll<TAB>n_tokens
```

- 品詞は数値 ID ではなく `id.def` の**品詞名文字列**(例: `名詞,固有名詞,地域,一般,*,*,*`)で持ちます。こうすると Mozc の ID 改番に耐えられます。
- 想定する使い方: merge-ut-dictionaries 側で `(reading, surface, pos)` を突き合わせ、`cost` を `llm_cost` に置き換えるか、既存コストとブレンドするオプションとして取り込んでもらう(§7 で提案)。

### F3. 生の表層スコア + 較正モデル(ペルソナ C、再現性)

- 既存の `scores_<id>.tsv.gz` と `calibration_model.json` をそのまま流用し、スキーマ文書(`SCHEMA.md`)を添えます。
- 再現手順:
  - `tools/calibrate_mozc_dict_with_llm.py`
  - `tools/qwen_bigram_scorer.cc`
  - GGUF の SHA-256

### 採用しないフォーマット

| フォーマット | 理由 |
| :--- | :--- |
| Mozc ユーザー辞書(`読み\t単語\t品詞\tコメント`) | **コスト列が無く、ウエイトが失われる**。数百万語の投入も想定外。 |
| Mozc のコンパイル済み辞書イメージ(`mozc.data`) | Mozc のバージョンと完全に結合し、配布者ごとのビルド設定とも衝突する。 |
| `MYASRDIC v1` の公開推奨 | JotInput 専用形式で、エコシステム上の価値が無い。 |

---

## 4. 互換性上の技術課題と対策

| 課題 | 詳細 | 対策 |
| :--- | :--- | :--- |
| **品詞 ID の改番** | `left_id` / `right_id` は Mozc の `id.def` のリビジョンに依存します。我々の `POS_NOUN_GENERAL = 1851` などは、同梱 `connection_data.bin` のリビジョンに固定されています。 | F1 では `id_def_revision` を必ず記録し、そのリビジョンの `id.def` で全 ID の存在を検証します(未知の ID があれば fail-closed)。F2 は品詞名で持つので改番に強い形式です。merge-ut-dictionaries にある「最新 Mozc 向けの ID 更新」処理にも乗せられる形にします。 |
| **品詞の無い入力** | 2 列入力(未重み付け)には既定で `1851`(名詞,一般)を割り当てています。 | F1 / F2 では `pos_source = default` を示すフラグ列(F2)か別ファイルで区別します。Mozc 向けの出力は、上流に品詞があるエントリだけに限定することも検討します。 |
| **コスト尺度とクランプ** | 予測値は `[3000, 14000]` にクランプされます。これは Mozc 中核語彙より強くならないための JotInput 側の設計です。 | 尺度はそのまま Mozc 互換です。クランプ範囲をメタデータに明記し、F2 では未クランプの値(`llm_cost_raw`)も併記します。 |
| **読みの正規化** | 読みはカタカナから平仮名に正規化されます(`normalize_reading`)。 | Mozc の読みは平仮名なので問題ありません。上流との突き合わせキーは正規化後の値で揃えます。 |
| **重複と衝突** | `compile_myasrdic_v1` は `(reading, surface, lid, rid)` で最小コストに重複排除します。 | F1 も同じ規則にします。Mozc 本体の `dictionary*.txt` との重複除去は、既存慣行どおり merge-ut 側(利用者側)に任せ、我々は行いません。 |

---

## 5. ライセンスとチャネル分離(既存の不変条件を継承)

- **jawiki は CC BY-SA 3.0 / 4.0** です。
  - F1 / F2 / F3 のすべてで `jawiki` は**別アセット、別チャネル**とし、permissive なアセットと同じアーカイブに入れません。
  - `LicenseIsolationError` の 5 不変条件を、エクスポータにもそのまま適用します。
- permissive なアセットのライセンスは、エントリの元ライセンスを引き継ぎます。
  - 例: SudachiDict は `Apache-2.0 AND BSD-3-Clause`。
- 我々が付加するのはコスト値だけです。コスト値は次の 2 つから派生します。
  - Qwen3.5-2B(Apache-2.0)の出力
  - Mozc OSS のコスト
- 各アセットに `LICENSE_<id>.txt` を同梱し、出典と改変内容(「cost 列を LLM 較正値に置換」)を明記します。既存の `build_dictionary_license_text` を拡張して使います。

---

## 6. 品質検証(公開前のゲート)

1. **フォーマット検証(CI、毎回)**:
   - 5 列であること
   - ID が `id.def` に存在すること
   - コストが `int16` 範囲内であること
   - UTF-8 であること
   - 上流とのエントリ集合が一致すること(コスト以外の差分ゼロ)
2. **Mozc ネイティブ評価(初回と大きな更新時)**:
   - Mozc を「上流 UT のコスト」と「LLM 較正コスト」の 2 通りでビルドします。
   - 同じ評価セット(`eval_dataset_10000` ほか 5 スイート)で、Mozc の converter CLI を使って Top-1、Top-3、MRR を比較します。
   - 評価レポートを公開物に同梱します。
3. **公開判断の基準(案)**: Mozc ネイティブ評価で、合算 Top-1 が上流 UT コストに対して**非劣性**であることを公開条件にします。数値は「我々の評価セットでの結果」として限定的に記載し、誇張しません。

---

## 7. 配布チャネルとコミュニティへの働きかけ

| フェーズ | 内容 | 完了条件 |
| :--- | :--- | :--- |
| **P0: エクスポータ実装** | `tools/export_mozc_llmcost.py` を作り、F1 / F2 / F3 を生成する。`tools/test_llm_lexicon_calibration.py` にテストを追加する。 | ユニットテストと §6-1 のフォーマット検証が通る |
| **P1: Mozc ネイティブ評価** | §6-2 を実施し、レポートを [`report_mozc_native_evaluation.md`](report_mozc_native_evaluation.md) へ記録(Run `49752604369` 完了; P1-v1/v2 より改善) | **`GO` (`Run 49752604369`, `cost_floor=7700`, `cost_offset=1300`, `G1`–`G5` 全合格 — P2 移行可)** |
| **P2: 公開(自リポジトリ)** | 新しいタグ名前空間 `mozc-llmcost-<YYYY.MM>` / `mozc-llmcost-latest`(`--prerelease --latest=false`)で配布する。jawiki は `mozc-llmcost-jawiki-*` に分離する。週次ワークフローに組み込む。 | `/releases/latest` = アプリの `v*` のままであること。Android の `DictionaryUpdateTracker` は無関係であること。 |
| **P3: 専用リポジトリ(任意)** | 発見しやすさのために `mozc-llmcost`(仮)リポジトリへ README、SCHEMA、評価レポート、AUR 用 PKGBUILD の例をミラーする | ユーザー判断 |
| **P4: 上流への提案** | utuhiro78/merge-ut-dictionaries に Issue / Discussion を立て、F2 を「任意のコスト源」として取り込むか打診する。google/mozc 本体はデータの寄稿を受け付けるか不明なため、方針を確認してから判断する。 | メンテナの反応次第。押し付けはしない。 |

- **Android への影響なし**: 新しいタグ名前空間を使うので、`lexicon-jp-*` / `lexicon-jawiki-*` の契約(`DictionaryUpdateTracker`、`jp-lexicon-metadata.json`)は変更しません。
- **継続運用**: `weekly-jp-lexicon-check.yml` が上流の更新を検出したら `publish-jp-lexicon-release.yml` の後段で F1 / F2 / F3 を再生成します。差分スコアリングにより追加コストは最小です。

---

## 8. 未決事項(要判断)

1. 公開先: 自リポジトリのタグだけにするか(P2)、専用リポジトリまで作るか(P3)。
2. F2 の品詞キー: 品詞名文字列か、`(id.def のリビジョン, ID)` の組か。現時点の推奨は品詞名。(補足: `merge-ut-dictionaries` の `src/merge/merge_dictionaries.py` が全 UT エントリを `名詞,一般` に上書きするため、[`design_mozc_llmcost_exporter.md`](design_mozc_llmcost_exporter.md) §2 では品詞キーを外して `(reading, surface)` + `surface_mergeut` で結合する設計に整理済み)
3. F1 / F2 でクランプ前の値を公開するか。
4. 上流への提案(P4)をどの時点で行うか。推奨は P1 の評価で非劣性を確認した後。
