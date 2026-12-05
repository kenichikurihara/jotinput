# 音声入力における自然な日本語数値正規化の評価とアルゴリズミック改善仕様書

## 1. 背景と根本原因分析 (Root Cause Diagnosis)

音声認識（ReazonSpeech Zipformer int8）を含む日本語音声入力パイプラインにおいて、ユーザー発話に含まれる数値表現は以下のような不自然な変換を引き起こしていた：

| 発話読み | ASR出力 | 従来の変換結果 | 期待値 | 根本原因 |
| :--- | :--- | :--- | :--- | :--- |
| `にちょうえん` | `二兆円` | `2000000000000円` | `二兆円` | 万・億・兆を無条件で素の整数（`Long.toString()`）へ展開していた |
| `しーてぃーにーろく` | `CT二十六` | `CT二十六` | `CT26` | 助数詞・単位が後続しない英数字コード・型番・バージョン接頭辞を未処理 |
| `せんえん` | `千円` | `1000円` | `1000円` | 1万未満の金額・数量は半角算用数字が自然 |
| `じゅうぶんにけんしょう` | `十分に検証` | `10分に検証` | `十分に検証` | 時間文脈の有無を考慮せず `十分` を一様に `10分` へ変換していた |
| `まいびょうすうひゃくまんけん` | `毎秒数百万件` | `毎秒数1000000件` | `毎秒数百万件` | 不定数量接頭辞（`数` / `何` / `幾`）の保護欠如 |

### 1.1 ASR 語彙・コーパス分析
1. **ReazonSpeech 語彙制約 (`tools/models/reazonspeech/tokens.txt`)**:
   - 全 5,224 トークンのうち、漢数字トークンは 21 個（`〇一二三四五六七八九十百千万億兆零壱弐参拾`）含まれる一方、**算用数字トークン（`0`–`9`, `０`–`９`）は 0 個**。
   - そのため、ASR デコーダは `二兆円`・`CT二十六`・`HTTP−二`・`Python三点十二` などを必ず漢数字列として出力する。後処理による構造的・文脈的正規化が不可欠である。
2. **Mozc コーパス衝突監査 (`tools/mozc_dict/base_dictionary.tsv`, 51,315 エントリ)**:
   - 従来の `<漢数字><単位>` 正規表現と衝突する複合語・固有名詞・同形異義語を網羅的に抽出し（衝突 118 語＋頻度上位の漢数字始まり 2 字熟語 216 語）、慣用句マスク・不定数量詞判定・形態素後続文字ガード・同形異義語文脈判定を体系的に構築した。
3. **実音声出力監査 (`eval/eval_checkpoint.json`, 1,000 発話)**:
   - `十分に検証`・`一時的に停止`・`毎秒数百万件`・`一人称と二人称`・`危うく二度寝`・`初参戦` の誤変換と、`HTTP−二`・`HTTP三`・`八ビット整数`・`一ページ目`・`創業五十周年` の未変換を同時に特定した。

---

## 2. アルゴリズミック設計 (Architecture & DMN / Alloy)

### 2.1 DMN 意思決定モデル ([`JapaneseNumeralDecisionModel.kt`](../app/src/main/java/com/example/myasr/context/kanakanji/domain/JapaneseNumeralDecisionModel.kt))

純粋ドメイン層（`context.kanakanji.domain`）に 2 つの `HitPolicy.FIRST` 決定表を導入した：

1. **`NumeralFormatStylePolicy` (表記スタイル裁定)**
   - **万進法 4 桁チャンク分解 (`MyriadDecomposition`)**: 入力数値を `(兆, 億, 万, 一の位)` に分解し、位取り単調性（`千 > 百 > 十`）および大数単調性（`兆 > 億 > 万`）を厳格に検証（`十十`, `百千`, `万万`, `二十五六` 等の不正列を拒否）。
   - **4 種類の出力スタイル**:
     - `NUM_STYLE_R1_DECIMAL_MYRIAD`: 小数＋万/億/兆 → ハイブリッド表記（`二点五兆円` → `2.5兆円`）
     - `NUM_STYLE_R2_LEADING_ZERO_CODE`: ゼロ埋め位置記法コード → ゼロ埋め保持（`CT〇一` → `CT01`, `CT〇〇七` → `CT007`）
     - `NUM_STYLE_R3_SUB_MYRIAD`: 1 万未満 → 算用数字（`千円` → `1000円`, `CT二十六` → `CT26`, `二千二十六年` → `2026年`）
     - `NUM_STYLE_R4_EXISTING_ARABIC_MYRIAD`: 既出の算用/全角数字＋万/億/兆 → ハイブリッド保持（`2兆円` → `2兆円`, `１００万円` → `100万円`）
     - `NUM_STYLE_R5_COMPACT_FIVE_DIGIT_MIXED_MAN`: `1..9万` かつ 1 万未満端数あり（5 桁の日常金額・距離）→ 素の算用数字（`三万五千円` → `35000円`, `四万二千百九十五メートル` → `42195メートル`）
     - `NUM_STYLE_R6_SIMPLE_KANJI_MYRIAD`: 各非ゼロチャンクの有効数字が 1 桁のみ（`isSingleSignificantDigit(n)`：`二兆`, `一億`, `十億`, `百万円`, `一兆五千億`, `三億五千万`, `一万`）→ **自然な漢数字万進表記を保持**
     - `NUM_STYLE_DEFAULT_HYBRID_MYRIAD`: 複数有効数字・億兆複合 → ハイブリッド算用万進表記（`二百五十万円` → `250万円`, `十二万八千円` → `12万8000円`, `一億二千五百万人` → `1億2500万人`）

2. **`NumeralConversionContextPolicy` (変換適格性裁定)**
   - `NUM_CTX_R1_PROTECTED_PHRASE`: 慣用句・四字熟語・固有名詞（`PRESERVED_IDIOMS`）
   - `NUM_CTX_R2_INVALID_PARSE`: 位取り違反・未対応形式
   - `NUM_CTX_R3_INDEFINITE_QUANTIFIER`: 不定数量詞（`数十人`, `毎秒数百万件`, `何万円`, `幾千年`）を保護しつつ、計量名詞＋数値（`回数三回`, `点数十点`）は変換
   - `NUM_CTX_R4_INVALID_COUNTER_MORPHOLOGY`: 大字除外（`初参戦`）、送り仮名・複合語接尾辞ガード（`一通り`, `一人称`, `第一発表`, `万歳三唱`）、英字単位境界（`S九L`, `5max`）
   - `NUM_CTX_R5_LEXICAL_HOMOGRAPH`: 文脈手がかりによる同形異義語解決（`十分に検証` vs `10分ほど遅れた`/`午後3時10分`、`一時的に停止` vs `午後1時に集合`、`二度寝` vs `気温は2度です`）
   - `NUM_CTX_R6_PREFIX_LEXICAL_COMPOUND`: 接頭辞＋1 桁漢数字＋日本語複合語保護（`API一覧`, `JR九州`, `PDF一括`, `CPU二重化`, `PC 一つ`, `バージョン一覧`, `レベル一定`）

### 2.2 7 段階 PUA マスクパイプライン ([`JapaneseNumeralUtils.kt`](../app/src/main/java/com/example/myasr/context/kanakanji/domain/JapaneseNumeralUtils.kt))

各ステージは Unicode 私用領域（`\uE000` + PUA 16 進ニブル + `\uE001`）で変換済み・意図的保持済みスパンを即座にマスクし、後続ステージでの二重置換や句読点誤爆を構造的に防止する：

```mermaid
flowchart LR
    A["Stage A: 慣用句・固有名詞マスク"] --> B["Stage B: 分数<br/>(三分の一 -> 3分の1)"]
    B --> C["Stage C: 範囲 + 単位・助数詞<br/>(三〜五キロ, 二兆円, 1000円, 8ビット)"]
    C --> D["Stage D: 英数字コード・型番・版数<br/>(CT二十六 -> CT26, HTTP−二 -> HTTP-2, No.3)"]
    D --> E["Stage E: キーワード接頭辞<br/>(バージョン3.5, エラー404)"]
    E --> F["Stage F: 独立小数・比・解像度<br/>(3.14, 3対2, 1920×1080)"]
    F --> G["Stage G: PUAマスク逆順復元"]
```

併せて [`JapanesePunctuationEngine.kt`](../app/src/main/java/com/example/myasr/context/speech/domain/JapanesePunctuationEngine.kt) の `canonicalizeAsrArtifacts` にて、英字略号ピリオド直後の数字（`No.3`, `Ver.3.5`, `Fig. 2`）が読点・句点（`。`）へ変換されないよう保護を追加した。

### 2.3 Alloy 6 形式検証 ([`japanese_numeral_normalization.als`](../app/src/test/resources/alloy/japanese_numeral_normalization.als))

`AlloyVerificationTest`（SAT4J）により、以下 8 つの安全性不変条件（反例 0 件）と 4 つの到達可能性述語（非空虚性）を網羅検証した：
- `StylePolicyIsTotal` / `ContextPolicyIsTotal`
- `LargeScaleNeverExpandsToPlainArabic` / `LargeOrPureManNeverExpandsToPlainArabic`
- `ExistingArabicMyriadNeverDowngradesToKanji`
- `SubMyriadNonZeroPaddedAlwaysArabicPlain`
- `ProtectedOrIndefiniteOrHomographNeverConverts` / `PrefixLexicalCompoundNeverConverts`

---

## 3. 定量評価結果 (Before vs. After)

### 3.1 新規音声数値評価データセット (`eval/voice_numeral_eval_dataset.json`, 全 191 ケース・12 カテゴリ)

[`JapaneseNumeralEvaluationTest.evaluateNaturalVoiceNumeralDataset`](../app/src/test/java/com/example/myasr/JapaneseNumeralEvaluationTest.kt) による実測比較：

| カテゴリ | 件数 | Before (従来) | After (改善後) | 改善幅 |
| :--- | :---: | :---: | :---: | :---: |
| 1. `large_myriad_simple` (`二兆円`, `一億円`, `一万円`) | 14 | 0 / 14 (0.00%) | **14 / 14 (100.00%)** | +100.00 pt |
| 2. `large_myriad_compound_and_decimal` (`250万円`, `12万8000円`, `2.5兆円`) | 12 | 3 / 12 (25.00%) | **12 / 12 (100.00%)** | +75.00 pt |
| 3. `compact_sub_myriad_and_5digit` (`1000円`, `35000円`, `2026年`) | 10 | 10 / 10 (100.00%) | **10 / 10 (100.00%)** | ±0.00 pt |
| 4. `alphanumeric_codes_and_versions` (`CT26`, `CT01`, `HTTP-2`, `Python3.12`, `No.3`) | 36 | 0 / 36 (0.00%) | **36 / 36 (100.00%)** | +100.00 pt |
| 5. `alphanumeric_false_positive_protection` (`API一覧`, `JR九州`, `PC 一つ`) | 16 | 16 / 16 (100.00%) | **16 / 16 (100.00%)** | ±0.00 pt |
| 6. `numeric_keyword_prefixes` (`バージョン3.5`, `エラー404`, `レベル一定`) | 15 | 3 / 15 (20.00%) | **15 / 15 (100.00%)** | +80.00 pt |
| 7. `expanded_technical_and_everyday_units` (`8ビット整数`, `1ページ目`, `50周年`) | 14 | 1 / 14 (7.14%) | **14 / 14 (100.00%)** | +92.86 pt |
| 8. `ranges_fractions_decimals_ratios` (`3〜5キロ`, `3分の1`, `3.14`, `1920×1080`) | 14 | 1 / 14 (7.14%) | **14 / 14 (100.00%)** | +92.86 pt |
| 9. `indefinite_quantifiers` (`数十人`, `毎秒数百万件`, `回数3回`) | 14 | 3 / 14 (21.43%) | **14 / 14 (100.00%)** | +78.57 pt |
| 10. `homograph_disambiguation` (`十分に検証` vs `10分ほど遅れた`, `一時停止` vs `1時`) | 19 | 8 / 19 (42.11%) | **19 / 19 (100.00%)** | +57.89 pt |
| 11. `lexical_compounds_proper_nouns_daiji` (`同一人物`, `初参戦`, `六本木ヒルズ`) | 19 | 2 / 19 (10.53%) | **19 / 19 (100.00%)** | +89.47 pt |
| 12. `context_aware_e2e_integration` (`ContextAwareProcessor` E2E) | 8 | 1 / 8 (12.50%) | **8 / 8 (100.00%)** | +87.50 pt |
| **合計 (OVERALL)** | **191** | **48 / 191 (25.13%)** | **191 / 191 (100.00%)** | **+74.87 pt** |

### 3.2 既存リグレッション・実コーパス・形式検証スイート
- **既存数値正規化ベンチマーク (`JapaneseNumeralEvaluationTest.evaluateTextNormalizationDataset`)**: **60 / 60 (100.00%)**
- **既存 IME かな数値変換 (`JapaneseNumeralEvaluationTest.evaluateImePhoneticNumeralConversion`)**: **17 / 17 (100.00%)**
- **音声句読点・保護語彙非退行 (`JapanesePunctuationEvaluationTest`)**: **100% PASS**
- **実 ReazonSpeech 1,000 発話監査 (`eval/eval_checkpoint.json`)**: 変更された 15 発話すべてが妥当な変換（`HTTP-2`, `HTTP3`, `8ビット整数`, `1ページ目に`, `創業50周年`, `1カ月間`, `10分ほど遅れて`）であり、非数値語彙（`十分に検証`, `一時的に停止`, `毎秒数百万件`, `一人称と二人称`, `二度寝`）の誤爆 0 件。
- **DMN 単体テスト・DDD Konsist・Alloy 6 (`JapaneseNumeralDecisionModelTest`, `DddArchitectureKonsistTest`, `AlloyVerificationTest`)**: **100% PASS**
