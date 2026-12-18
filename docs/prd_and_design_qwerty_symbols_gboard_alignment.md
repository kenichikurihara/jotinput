# PRD & Design: 英語QWERTY記号レイアウト Gboard 完全準拠（Symbols Page 1 / Page 2・長押しマルチオプション選択・通貨記号整合）

## 1. 背景と課題 (Background & Problem Statement)

現在、JotInput の英語 QWERTY 配列（`KeyboardMode.QWERTY`）および英語記号レイヤー（`KeyboardMode.QWERTY_SYMBOLS`）には、**英語環境で頻繁に入力するにもかかわらず入力手段が存在しない記号**が残っている。

### 1.1 ARCVM 上の実機 Gboard APK 実測とのギャップ監査
ARCVM 上の Gboard (`com.google.android.inputmethod.latin`, `base.apk`) のリソース（`res/P9P.xml`, `res/NZ-.xml`, `res/z45.xml`, `res/Aay.xml`, `res/KMp.xml`, 文字列 `0x7f140668`）を解析し、JotInput 現状との差分を特定した。

1. **ASCII 32記号のうち `?123` レイヤー単体で欠落している記号（特に数字行 ON 時や直接入力時）**:
   - **完全に入力手段が存在しない記号（数字行 ON の場合を含む / 記号ページに不在）**:
     - `` ` `` (バッククォート)、`~` (チルダ)、`^` (キャレット)、`$` (ドル記号 — QWERTY でも `d` サブラベルが `¥` となっており直接入力不可)
     - 数字行 OFF 時や `?123` 内だけでは直接入力できない記号: `[` `]` `{` `}` `<` `>` `|` `\` `=` `%`
   - **記号ページ 2 (`=\<`) 自体が未実装**:
     - 現在 `?123` 画面 Row 2 左端には `1234`（12キーテンキー）へのボタンが置かれており、Gboard の記号ページ 2 (`=\<`) に切り替える導線が存在しない。
2. **Gboard がサポートする非 ASCII・拡張記号の欠落**:
   - **Page 2 直接キー**: ``~ ` | • √ π ÷ × § ∆ £ ¢ € ¥ ^ ° = { } \ % © ® ™ ✓ [ ] < >``
   - **長押しマルチオプション候補（主要記号・分数・上付き文字・矢印・通貨・引用符・数学記号等）**:
     - 数字 `1..0`: 分数・上付き文字・`ⁿ`・`∅`（`¹ ½ ⅓ ¼ ⅕ ⅙ ⅐ ⅛ ⅑ ⅒`, `² ⅔ ⅖`, `³ ¾ ⅗ ⅜`, `⁴ ⅘`, `⁵ ⅚ ⅝`, `⁶`, `⁷ ⅞`, `⁸`, `⁹`, `⁰ ⁿ ∅`）
     - 記号・句読点長押し: `#`→`№`, `$`→`¢ £ € ¥ ₱ ₹`, `-`→`_ – — ·`, `+`→`±`, `(`→`< { [`, `)`→`> } ]`, `*`→`† ‡ ★`, `"`→`„ “ ” « »`, `'`→`‚ ‘ ’ ‹ ›`, `!`→`¡`, `?`→`¿ ‽`, `.`→`…`（QWERTY では `, ? ! # ) ( / ; ' @ : - " + % &` + `…`）, `•`→`♪ ♥ ♠ ♦ ♣`, `π`→`Π μ Ω`, `§`→`¶`, `^`→`↑ ↓ ← →`, `°`→`′ ″`, `=`→`≠ ≈ ∞`, `{`→`(`, `}`→`)`, `%`→`‰ ℅`, `<`→`≤ ‹ « ⟨`, `>`→`≥ › » ⟩`
3. **単一ラベル・コールアウトポップアップの制約**:
   - `FlickKeyboardView` / `FlickPopupWindow` はこれまで `subLabel` の単一文字長押し（または上フリック）しか対応しておらず、Gboard のような複数候補ストリップ／グリッドから指を滑らせて選択する操作ができなかった。

---

## 2. Jobs to be Done (JTBD)

- **JTBD-1（プログラム・CLI・技術文書作成時のフル ASCII 記号入力）**:
  - **When**: 英語 QWERTY 配列で Markdown・シェルコマンド・URL・正規表現・数式・コードを書いているとき、
  - **I want**: `` ` ``・`~`・`^`・`$`・`\`・`|`・`{`・`}`・`[`・`]`・`<`・`>`・`=` などの ASCII 全 32 記号を `?123` と `=\<` の 2 ページから迷わず即座に入力したい、
  - **So that**: 日本語キーボードや外部 IME へ切り替えることなく、1 つの英語キーボード内で完結して入力できる。
- **JTBD-2（英語入力での通貨・タイポグラフィ・拡張記号入力）**:
  - **When**: 英語文章やチャットで `$`（ドル）を入力したいとき、または `€` `£` `¢` `¥` `°` `±` `≠` `≈` `∞` `×` `÷` `√` `π` `©` `®` `™` `•` `✓` `—` `“”` `½` `²` `→` 等を入力したいとき、
  - **I want**: `en-US` Gboard と同じ位置・同じ長押し候補配置でそれらにアクセスしたい、
  - **So that**: Gboard からの移行時にも筋肉記憶のまま迷わず記号を入力できる。
- **JTBD-3（ポップアップによるウィンドウ飛び跳ね防止・片手操作性）**:
  - **When**: 最上段（`1..0` / `~..\`）や右端（`)` / `/` / `}` / `\` / `>`）のキーを長押しして複数候補から選ぶとき、
  - **I want**: IME ウィンドウの高さやインセットが揺れず、最初の候補が指の真上に出現し、画面端でも見切れずにドラッグ選択できる、
  - **So that**: 編集中のアプリ画面がガタつかず快適に入力できる。

---

## 3. Critical User Journeys (CUJ)

### CUJ-1: `?123` ⇔ `=\<` 2 ページ切替と全 32 ASCII 記号入力
1. ユーザーは英語 QWERTY 画面で左下の `?123` をタップする → `KeyboardMode.QWERTY_SYMBOLS` の **Page 1 (`?123`)** が開く。
   - 数字行 ON/OFF 設定に関わらず、Page 1 Row 0 は `1 2 3 4 5 6 7 8 9 0`、Row 1 は `@ # $ _ & - + ( ) /`、Row 2 左端は `=\<`、中心は `* " ' : ; ! ?`、右端は `⌫`。
   - Row 3 最下段は Gboard (`res/NZ-.xml`) に準拠し `ABC` | `,` | `1234` | `Space` | `.` | (任意 `◀` `▶`) | `↵`/`確定` となる。
2. ユーザーが Row 2 左端の `=\<` をタップする → 同じ `QWERTY_SYMBOLS` モード内の **Page 2 (`=\<`)** に切り替わる（OS サブタイプ同期 `switchInputMethod` は一切発火しない）。
   - Page 2 Row 0: ``~ ` | • √ π ÷ × § ∆``
   - Page 2 Row 1: `£ ¢ € ¥ ^ ° = { } \`
   - Page 2 Row 2: `?123` | `% © ® ™ ✓ [ ]` | `⌫`
   - Page 2 Row 3: `ABC` | `<` | `1234` | `Space` | `>` | (任意 `◀` `▶`) | `↵`/`確定`
3. `=\<` ページで `?123` をタップすると Page 1 に戻り、`ABC` または `1234` をタップすると即座に `QWERTY`（または `NUMBER`）へ遷移し、内部の記号ページ状態は次回のために `PAGE_1` へリセットされる。

### CUJ-2: 長押しマルチオプション記号ピッカー（ホールド＋スライド選択）
1. ユーザーは長押しインジケータ（右上サブラベルまたは控えめなドット）のあるキー（例: `$`, `-`, `(`, `^`, `=`, `1`, QWERTY の `d` や `.`）を 300ms 長押しする。
2. `FlickPopupWindow`（`isClippingEnabled = false`, `isFocusable = false`）がキーの真上に横並び（6 列超の場合は複数行グリッド）の候補ストリップを表示し、先頭候補（`options[0]`）が初期選択される。
   - **左半分のキー**: `options[0]` がキーの真上に位置し、右方向に候補が展開される。
   - **右半分のキー**: `options[0]` がキーの真上に位置し、左方向に候補が展開され、画面右端ではみ出さない。
3. ユーザーは指を離さずに左右（複数行時は上下）にスライドして目標記号をハイライト（触覚フィードバック付き）し、指を離すとその記号が確定入力される。

### CUJ-3: QWERTY 上での `$` / `¥` 入力および誤爆防止
1. 英語 QWERTY の `d` キーの右上サブラベルは Gboard `en-US` 準拠で `$` とする。
2. `d` を上フリックすると即座に `$` が入力され、`d` を 300ms 長押しすると `["$", "¥", "€", "£", "¢", "₱", "₹"]` のマルチオプションストリップが開き、`$` も `¥` も 1 操作で入力できる（Page 2 Row 1 でも `¥` は直接キーとして配置）。
3. 記号ページ（`QWERTY_SYMBOLS`）や数字行（`1..0`）、および最下段の `.` キーでは「上フリックショートカット」を発火させず、タップの指ブレによる記号誤爆を防ぎつつ、300ms 長押しでのみマルチオプションピッカーを開く。

### CUJ-4: テキスト入力時の自動補助・履歴整合
1. 入力された記号は `VoiceInputMethodService.onTextChar` → `VoiceTouchInputArbitrator.onTypeDirectChar` を通じて確定される。
2. `QWERTY_SYMBOLS` は既存の `ImeSubtypeDecisionModel` / `ime_os_subtype_sync.als` の一時オーバーレイ契約をそのまま維持し、エディタ再起動時の維持および `あa` 切替時のクリーンな復元を保証する。

---

## 4. アーキテクチャと DMN / Alloy 設計

### 4.1 状態管理方針（単一 `KeyboardMode.QWERTY_SYMBOLS` + サブページ `SymbolPage`）
- `JapaneseKanaUtils.KeyboardMode`（および `ImeSubtypeDecisionModel.ImeKeyboardMode`）には新しい enum 値を増やさず、Gboard の `LatinSymbolsKeyboard`（`DEFAULT` / `SUB_CATEGORY_1`）と同様に `QWERTY_SYMBOLS` の内部ページ状態 `SymbolPage.PAGE_1` / `SymbolPage.PAGE_2` として管理する。これにより OS サブタイプ同期契約（`ime_os_subtype_sync.als`）および英語入力補助判定（`EnglishAssistJudgement`）の安定性を維持する。

### 4.2 DMN モデル（[`QwertySymbolLayoutDecisionModel`](../app/src/main/java/com/example/myasr/context/ime/domain/QwertySymbolLayoutDecisionModel.kt)）
Pure Kotlin ドメイン層（`android.*` 依存ゼロ）に 2 つの `DecisionTable` を定義し、`DddArchitectureKonsistTest` 準拠で 100% 単体テストする：
1. **`QwertySymbolPageTransitionPolicy`** (`HitPolicy.FIRST`):
   - `?123` / `=\<` / `1234` / `ABC` / `あa` / 外部モード変更の遷移と `SymbolPage` リセット規則、および `shouldNotifyModeChange` を宣言的に裁定。
2. **`QwertyLongPressPopupPolicy`** (`HitPolicy.FIRST`):
   - スワイプ入力中 (`isSwiping`) の抑止、上フリックショートカットを「QWERTY モードかつ可視 `subLabel` 付き文字キー」のみに限定する保護ルール、単一置換 (`SINGLE_ALTERNATE`) vs マルチオプションストリップ (`MULTI_OPTION_STRIP`) の裁定を定義。

### 4.3 Alloy 6 形式検証（[`qwerty_symbol_navigation.als`](../app/src/test/resources/alloy/qwerty_symbol_navigation.als)）
- 両決定表の全域性（Totality）
- 非記号モード遷移時は常に `PAGE_1` にリセットされる不変条件（`NonSymbolModesAlwaysResetToPage1`）
- `PAGE_1 ⇔ PAGE_2` の対合性・トラップ不在（`SymbolPagesAreInvolutionAndNeverTrap`）
- 記号ページや `subLabel` なしキーでの上フリック誤爆ゼロ（`UpwardFlickNeverTriggersWithoutVisibleSubLabelOrOnSymbols`）
- スワイプ中のポップアップ抑止（`SwipingBlocksLongPressPopup`）
- 全主要遷移の到達可能性述語（`run`）

---

## 5. 検証計画 (Verification Plan)

1. **ドメイン・ジオメトリ・UI ユニットテスト (`./gradlew testDebugUnitTest`)**:
   - `QwertySymbolLayoutDecisionModelTest`: DMN 全ルールのトレース検証、全 32 Printable ASCII 記号の直接入力網羅確認、Gboard ARCVM サポート記号の全包含確認。
   - `FlickPopupGeometryTest`: 1 行・2 行・3 行オプションストリップのジオメトリ・左右端クランプ・`hitTestOptionStrip` 座標検証。
   - `FlickKeyboardSymbolsRobolectricTest`: 実タップ・`=\<` ⇔ `?123` 切替・`1234` / `ABC` 戻り時のページリセット・長押しスライド選択（`$`, `^`, `1`, QWERTY `d`, QWERTY `.`）の挙動検証。
   - `DddArchitectureKonsistTest`, `AlloyVerificationTest`, `JapanesePunctuationEvaluationTest` を含む全テスト 100% パス。
2. **ビルド・ARCVM デプロイ＆実機視覚検証**:
   - `./gradlew assembleDebug`（APK サイズ $\le 110\text{ MB}$ 維持）および `./deploy.sh --verify` で接続ターゲットへのインストール・起動・`AsrManager` ロードログを確認。
   - ARCVM 上で英語 QWERTY・Page 1 (`?123`)・Page 2 (`=\<`)・長押しマルチオプションポップアップの描画と `dumpsys window windows`（`mGivenContentInsets=[0,0][0,0]`）を確認。
