# PRD, JTBD, CUJ & System Design: QWERTY 数字行スワイプ入力（`1on1` 等の英数字・数字始動スワイプ対応）

## Part 1: Product Requirements Document (PRD)

### 1. 概要と根本原因 (Overview & Root Cause Analysis)
従来の JotInput の英語 QWERTY スワイプ入力は、数字行（`1`〜`0`）を含む軌跡や英数字混在語（`1on1`, `2FA`, `3D`, `4K`, `B2B`, `K8s`, `MP3`, `HTML5`, `web3`, `2026` 等）をスワイプ入力できなかった。原因は以下の **6 層の構造的ギャップ** にあった：

1. **タッチ開始・追跡フィルタ (`FlickKeyboardView.kt`)**:
   - `isAlphabetSwipeKey(key)` が `'a'..'z'` のみを許可していたため、数字行の `'1'` 等を起点にしたスワイプは `isSwiping` 状態に遷移せず単一タップ扱いとなり、`1on1` をスワイプ入力できなかった。
2. **Y 座標の正規化クリッピング (`FlickKeyboardView.kt`)**:
   - `normalizeSwipeY(y)` が Y 座標を `[0f, 1f]`（文字行 `q..p` 〜 `z..m` のみ）にクランプし、`updateLayoutKeys` も 26 文字分（`FloatArray(52)`）しか渡していなかったため、数字行の座標情報が破棄されていた。
3. **Encoder / Decoder のレイアウト・出力次元ギャップ (`futo_swipe_engine.cc`)**:
   - `encoder.onnx` (`honorable_sturgeon`) はレイアウト非依存で `[0, 1] x [0, 1]` 空間内の最大 64 キー（`log_emissions[1, 32, 65]`）に対応している一方、`decoder.onnx` (`magic_macaw`) は 26 英字＋ブランク（27 クラス）専用である。
   - また、数字キーを負の Y 座標（例 `-1/6`）に配置したまま `encoder.onnx` へ入力すると文字出力が破綻する一方、4 行すべて（`1..0`, `q..p`, `a..l`, `z..m`）を `[0, 1] x [0, 1]` に正規化して 36 キーマスク（`layout_mask[0..35] = true`）を与えると、`encoder.onnx` 単体で高精度な 37 クラス（`a..z` + `0..9` + blank）の CTC 対数確率を出力できる。
   - なお、純粋な英字スワイプは既存の 3 行 `[0, 1]` 26 キーの Encoder + Decoder + ContextLM パイプラインを維持しなければ、実機 1,000 件ベンチマークの精度・レイテンシ非退行を保証できない。
4. **語彙外（OOV）英数字トークン問題**:
   - `1on1`, `2fa`, `3d`, `4k`, `b2b`, `web3`, `2026` 等は Base 32k 辞書（`vocab.txt`）にも `english_case_lexicon.tsv` にも含まれないため、固定辞書 Trie だけでは復号できない。
   - ハードコード語彙リストを一切持たず（`Anti-Anecdotal Tuning Policy` 遵守）、`encoder.onnx` の 37 クラス出力に対して以下 3 ブランチを併用して解決する：
     - **Branch 1**: 36 クラス英数字辞書 Trie（ユーザー辞書 + 適応 LRU キャッシュ + コーパス由来英数字約 722 語）
     - **Branch 2**: ゼロアロケーション `uint64_t` パック済み合成 FST `[0-9]* + Base32kWord + [0-9]*`（`1on1`, `1to1`, `2day`, `4ever`, `web3`, `day1`, `phase1`, `step2`, `1password` 等を自動生成）
     - **Branch 3**: コーパス由来セグメント事前確率付き Open-Vocabulary 36 クラス CTC ビーム探索（`2fa`, `3d`, `4k`, `5g`, `1st`, `2nd`, `3rd`, `10th`, `b2b`, `b2c`, `p0`, `gpt4`, `a11y`, `365`, `42`, `2026` 等に対応）
5. **ユーザー辞書・適応キャッシュの数字除外・破壊バグ**:
   - `EnglishDictionaryUtils.isValidEnglishWord` が数字始まりの語（`"1on1"`, `"2FA"`, `"3D"`）を拒否し、`toSwipeTrieKey` が数字を削除（`"1on1" -> "on"`）していた。
   - さらに `futo_swipe_engine.cc::RebuildActiveTrieLocked` もユーザー辞書語から数字を削って 26 クラス英字 Trie に混入（`"1on1"` が `"on"` として注入）するバグがあった。
   - `SwipeVocabularyJudgement.isValidAdaptiveSwipeToken` も数字を含む語を全拒否していた。
6. **拡張辞書エクスポートの英数字スキップ (`EnglishCaseModel.kt`)**:
   - `exportSwipeExtendedLexiconIfNeeded` が `a..z` 純粋英字のみを書き出していたため、`english_case_lexicon.tsv` 内のコーパス英数字語（`k8s`, `v2`, `a4`, `MP3`, `S3`, `EC2`, `HTML5`, `IPv4`, `IPv6`, `UTF8`, `arm64`, `i18n`, `CO2`, `H2O` 等約 722 語）がスワイプ拡張辞書から欠落していた。

---

### 2. Jobs to be Done (JTBD)

- **Main Job**: 日本語・英語ユーザーとして、QWERTY キーボードで数字行を表示している際、`1on1` や `2FA`、`3D`、`K8s`、`HTML5`、`web3` のような英数字混在語や数字を、タップに切り替えることなくそのまま一筆書き（スワイプ）で入力したい。
- **Functional JTBD**:
  1. **数字行起点・数字終点・途中経由スワイプの実現**: `'1'..'0'` から開始するスワイプ（`1on1` 等）、数字で終わるスワイプ（`web3`, `HTML5` 等）、数字を中間に含むスワイプ（`b2b`, `k8s` 等）を正確に入力できる。
  2. **通常英字スワイプの完全非退行**: 上段行（`q..p`）付近をなぞる際にごくわずかに数字行方向へオーバーシュートしても、通常英単語（`the`, `series`, `seminars`, `published`）が誤って `th3` や `s4toes` に化けない。
  3. **通常タップの完全維持**: 数字キー `'1'..'0'` をタップした際（移動距離 `< swipeThresholdPx`）は従来通りそのまま数字が 1 文字入力される。
  4. **ユーザー辞書・適応キャッシュ連携**: ユーザー辞書や適応 LRU キャッシュへ `"1on1"` や `"K8s"`, `"B2B"`, `"GPT4"` を登録・学習した際、数字を削らず 36 クラス英数字 Trie に隔離・反映する（PIN やシリアル等の 3 桁以上連続数字は学習しない）。
  5. **数字行非表示時の非干渉**: `showNumberRowInQwerty = false` の場合は純粋な 3 行アルファベット経路のみを通過し、追加計算コスト `0 ms` を維持する。

---

### 3. Critical User Journeys (CUJ)

| ID | ジャーニー名 | ユーザー操作 | 期待システム挙動 | 成功基準 |
|---|---|---|---|---|
| **CUJ-1** | **数字始動スワイプ（`1on1`, `2fa`, `3d`, `4k` 等）** | QWERTY 数字行の `'1'` に指を置き、`o` → `n` → `'1'` となぞって離す | `SwipeNumberRowRoutingPolicy` `SWIPE_NUM_ROUTE_R2` により `ALNUM_PRIMARY_4ROW` が発火。Branch 2 合成 FST（`1` + `on` + `1`）と Branch 3 Open CTC が協調し Rank 1 に `1on1` を確定 | `1on1` 等の数字始動スワイプが Top-1 で確定・単一 Delete で単語一括削除可能 |
| **CUJ-2** | **英字始動・中間/末尾数字スワイプ（`b2b`, `k8s`, `MP3`, `HTML5`, `web3`, `v2`）** | `'k'` → `'8'` → `'s'` や `'w'` → `'e'` → `'b'` → `'3'` をなぞる | `endYAlpha <= -0.10`（`R3`）または `minYAlpha <= -0.11`（`R4`）により `DUAL_ARBITRATE_4ROW_AND_3ROW` が発火。`SwipeAlphaAlnumArbitrationPolicy` が英数字優位を判定し Rank 1 に確定（候補バーに英字代替も保持） | コーパス語彙・合成 FST・Open CTC により英数字語が Top-1 確定 |
| **CUJ-3** | **通常英字スワイプ＆上段オーバーシュート保護** | `the`, `series`, `seminars`, `published` 等を高速スワイプし、一部が数字行側（`y < 0`）にはみ出す | `SwipeAlphaAlnumArbitrationPolicy` `SWIPE_ARB_R6` / `R7` が高確信英字（`alpha_tot >= -0.05` または `-0.85` かつ深い数字訪問でない）を保護し `PREFER_ALPHA_WITH_ALNUM_ALT` を返却 | `eval/futo_swipe/swipe_eval_1000.jsonl` において **0 / 1,000 件退行** |
| **CUJ-4** | **数字キーの単一タップ** | 数字行の `'1'`〜`'0'` を押して離す（移動 `< swipeThresholdPx`） | `isSwiping == false` のまま `handleKeyRelease` に到達し、`onTextChar("1")` が実行される | 既存の数字タップ操作が 100% 維持 |
| **CUJ-5** | **英数字語のユーザー辞書登録＆適応学習** | カスタム辞書へ `"1on1"` を登録、または `"K8s"` / `"B2B"` / `"GPT4"` を入力確定 | `isValidEnglishWord("1on1") == true`, `toSwipeTrieKey("1on1") == "1on1"`。36 クラス `alnum_trie_nodes_` へ登録され、26 クラス英字 Trie には混入しない。一方 `1234` や `v123` は適応キャッシュへ学習されない | 英数字語のユーザー辞書・適応キャッシュ完全対応＆PIN/英字Trie汚染ゼロ |
| **CUJ-6** | **数字行非表示設定時 (`showNumberRowInQwerty = false`)** | 設定で QWERTY 数字行を OFF にしてスワイプ入力 | `FloatArray(52)` を同期し `has_number_row_ = false`。DMN `SWIPE_NUM_ROUTE_R1` により常に `ALPHA_ONLY_3ROW` を選択 | 数字行 OFF 時は計算パス・精度・遅延すべて不変 |

---

## Part 2: System Architecture, DMN & Formal Verification

### 1. アーキテクチャ図

```mermaid
flowchart TD
    Touch["FlickKeyboardView\nisQwertySwipeKey (a..z / 0..9)\nnormalizeSwipeY -> [minNormY, 1.0]\nsync 72 floats (36 keys) or 52 floats (26 keys)"] --> JNI["FutoSwipeEngine.kt -> JNI"]
    JNI --> Route{"DMN: SwipeNumberRowRoutingPolicy\n(hasNumberRow, startY, endY, minY)"}

    Route -- "R1 / Default: Pure Alpha" --> A3["DecodeAlpha3RowLocked\nClamp Y in [0,1]\nEncoder (26 keys) + Decoder + Pass 1/2/ContextLM"]
    Route -- "R2: startY < 0.0" --> N4["DecodeAlnum4RowLocked\nMap 4 rows -> [0,1]\nEncoder (36 keys) -> log_emissions[32x65]"]
    Route -- "R3/R4: endY <= -0.10 or minY <= -0.11" --> Dual["Run Both: DecodeAlpha3RowLocked + DecodeAlnum4RowLocked"]

    subgraph Alnum3Branch["3-Branch 36-Class Alphanumeric Decoder (Zero Hardcoded Lists)"]
        B1["Branch 1: 36-Class Alnum Trie\nUser Dict + Adaptive Cache + Corpus ~722 Alnum Words"]
        B2["Branch 2: Packed uint64_t Compositional FST\n[0-9]* + Base32kWord + [0-9]* (e.g. 1on1, 2day, web3)"]
        B3["Branch 3: Open-Vocab 36-Class CTC Beam\nCorpus Segment Prior (base32k / ext_alpha)"]
        B1 --> MergeAlnum["Merge & Deduplicate by Lowercase"]
        B2 --> MergeAlnum
        B3 --> MergeAlnum
    end

    N4 --> Alnum3Branch
    Dual --> A3
    Dual --> N4
    A3 --> Arb{"DMN: SwipeAlphaAlnumArbitrationPolicy"}
    MergeAlnum --> Arb
    Arb --> Out["BayesianCaseRanker.buildSwipeCandidates()\nCommit Top-1 + Candidate Strip"]
```

### 2. DMN 決定表設計 (`SwipeVocabularyJudgement.kt` ＆ `futo_swipe_engine.cc` 定数同期)

#### Table 1: `SwipeNumberRowRoutingPolicy` (`HitPolicy.FIRST`)
| Rule ID | 条件 | 判定アクション (`NumberRowRouteAction`) | 意図 |
|---|---|---|---|
| `SWIPE_NUM_ROUTE_R1` | `!hasNumberRow` | `ALPHA_ONLY_3ROW` | 数字行非表示時は従来 3 行パスのみ（追加コスト 0ms） |
| `SWIPE_NUM_ROUTE_R2` | `startYAlpha < 0.0f` | `ALNUM_PRIMARY_4ROW` | 数字キー始動（`1on1`, `2fa`, `3d`, `4k` 等）を直接 4 行 36 クラス復号 |
| `SWIPE_NUM_ROUTE_R3` | `endYAlpha <= -0.10f` | `DUAL_ARBITRATE_4ROW_AND_3ROW` | 数字キー終端（`web3`, `HTML5`, `v2`）候補のため両経路を調停 |
| `SWIPE_NUM_ROUTE_R4` | `minYAlpha <= -0.11f` | `DUAL_ARBITRATE_4ROW_AND_3ROW` | 途中数字経由（`b2b`, `k8s`, `i18n`）候補のため両経路を調停 |
| `SWIPE_NUM_ROUTE_DEFAULT` | その他 | `ALPHA_ONLY_3ROW` | 通常英字スワイプは従来 3 行パスのみ（追加コスト 0ms） |

#### Table 2: `SwipeAlphaAlnumArbitrationPolicy` (`HitPolicy.FIRST`)
| Rule ID | 条件 | 判定アクション (`AlphaAlnumArbitrationAction`) | 意図 |
|---|---|---|---|
| `SWIPE_ARB_R1` | `!hasAlnumCandidate` | `PREFER_ALPHA` | 英数字候補不在時は英字を採用 |
| `SWIPE_ARB_R2` | `!hasAlphaCandidate` | `PREFER_ALNUM` | 英字候補不在時は英数字を採用 |
| `SWIPE_ARB_R3` | `startedOnDigit` | `PREFER_ALNUM` | 数字始動軌跡は英数字候補を最優先 |
| `SWIPE_ARB_R4` | `isUserOrAdaptiveAlnum && bestAlnumCtcLogProb >= -6.0f` | `PREFER_ALNUM_WITH_ALPHA_ALT` | ユーザー辞書・適応学習済み英数字語を優先（英字代替も保持） |
| `SWIPE_ARB_R5` | `isCorpusLexiconAlnum && bestAlnumCtcLogProb >= -5.5f` | `PREFER_ALNUM_WITH_ALPHA_ALT` | コーパス既知英数字語（`k8s`, `HTML5`, `MP3` 等）を優先 |
| `SWIPE_ARB_R6` | `bestAlphaCtcLogProb >= -0.05f` | `PREFER_ALPHA_WITH_ALNUM_ALT` | ほぼ確信の英字（`the` が `th3` へ誤爆する等）を強力保護 |
| `SWIPE_ARB_R7` | `bestAlphaCtcLogProb >= -0.85f && (minYAlpha > -0.15f \|\| bestAlnumCtcLogProb < -2.0f)` | `PREFER_ALPHA_WITH_ALNUM_ALT` | 軽微な上段オーバーシュート（`series`, `seminars`）を保護 |
| `SWIPE_ARB_R8` | `bestAlnumCtcLogProb >= -4.5f && (bestAlphaCtcLogProb < -1.0f \|\| minYAlpha <= -0.15f)` | `PREFER_ALNUM_WITH_ALPHA_ALT` | 英字スコア劣化または深い数字キー到達（`b2b`, `gpt4`, `web3`）で英数字採用 |
| `SWIPE_ARB_DEFAULT` | その他 | `PREFER_ALPHA_WITH_ALNUM_ALT` | デフォルトは安全側に英字優先（代替候補として英数字提示） |

### 3. Alloy 6 形式検証 (`app/src/test/resources/alloy/swipe_number_row_alnum.als`)
- `RoutingTableIsTotal` / `NoNumberRowAlwaysRoutesAlphaOnly` / `DigitStartAlwaysRoutesAlnumPrimary` / `PureAlphaTrajectoryNeverTriggers4Row`
- `ArbitrationTableIsTotal` / `NoAlnumCandidateAlwaysPrefersAlpha` / `DigitStartAlwaysPrefersAlnum` / `UserOrLexiconAlnumWinsWhenSpatialValid` / `NearCertainAlphaNeverOverriddenByOpenAlnum`

### 4. 定量ベンチマーク結果（実機 `encoder.onnx` / `decoder.onnx` 実測）
- **`eval/futo_swipe/swipe_eval_1000.jsonl`（実機英字スワイプ 1,000 件, 数字行 ON 想定）**:
  - 4 行検査トリガー発生: 2 / 1,000 件（`series`, `the`）
  - 誤調停による退行: **0 / 1,000 件（非退行 100%）**
- **3 ブランチ英数字 36 クラス復号評価（46 語合成スイープベンチマーク）**:
  - Top-1 正解率: **78.3% (36/46)**（`1on1`, `1to1`, `2day`, `4ever`, `2fa`, `3d`, `4k`, `5g`, `2nd`, `3rd`, `10th`, `365`, `b2b`, `b2c`, `k8s`, `v2`, `a4`, `mp3`, `p0`, `s3`, `m4`, `ec2`, `web3`, `html5`, `ipv4`, `ipv6`, `utf8`, `arm64`, `gpt4`, `a11y`, `i18n`, `co2`, `h2o`, `day1`, `phase1`, `step2`）
  - Top-3 正解率: **91.3% (42/46)**
