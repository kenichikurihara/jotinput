# PRD & Detailed Design Document (DD): Optional Hero Placeholder (Default OFF) & Width-Invariant Sparkle (`✨`) Spotlight

> [!IMPORTANT]
> - **ステータス**: 設計策定・実装（[`docs/prd_and_design_slm_rerank_ui_anti_jitter.md`](docs/prd_and_design_slm_rerank_ui_anti_jitter.md) および [`docs/prd_and_design_next_phrase_anti_jitter.md`](docs/prd_and_design_next_phrase_anti_jitter.md) の拡張・改訂）
> - **目的**: 言語モデル（SLM）リランキングにおいて、候補バー先頭の AI 予約枠（プレイスホルダー: `[✨ …]`）を**詳細設定でのオプトイン（デフォルト OFF）**とし、プレイスホルダーの狙った効果とトレードオフを明示した上で、プレイスホルダー OFF 時は **Above-the-Fold（表示中領域: Zone B）の順位と幅を 1px も変えずにトップ候補へ `✨` ハイライトのみを挿入**し、Below-the-Fold（画面外スクロール領域: Zone C）を SLM 順でリランクする。
> - **設計原則遵守**: [`docs/ui_design_and_simplicity_guidelines.md`](docs/ui_design_and_simplicity_guidelines.md) 原則 0（PRD / JTBD / CUJ 事前策定・DMN / Alloy モデル検査）および原則 3（詳細設定の段階的開示）に準拠。

---

## Part 1: Product Requirements Document (PRD)

### 1. 背景と課題 (Background & Problem)

従来の Anti-Jitter UI（UI-Idea 1 + 2 + 8）では、SLM 推論が $50\text{ ms}$ を超えて Phase 1 描画にフォールバックすると、常に候補バー先頭（Slot 0）に固定幅の AI 予約枠（プレイスホルダー `[✨ …]`）を配置していました。
しかし運用上、以下の不自然さが生じるケースがありました：

1. **SLM 最有力候補がすでに Above-the-Fold（Zone B）に表示されている場合の先頭枠汚染**:
   Above-the-Fold に並んでいる候補群（例: `[記者, 貴社, 汽車]`）はミスタップ防止のため位置・順番を変えずそのままハイライト（Spotlight）されます。すると、Slot 0 のプレイスホルダーには「まだ画面内に出ていない残りの候補（Zone C）の中で最上位のもの」が入る仕様となっていたため、**リランク順位がかなり下位の候補（たとえば複合語や低確率候補）が一番先頭の目立つプレイスホルダーに出現し、見た目に不自然**になることがありました。
2. **プレイスホルダーの意図がユーザーに伝わりにくい**:
   先頭に予約枠を置く本来の狙い（$50\text{ ms}$ 超過時でも表示中候補の X 座標を 1px も動かさず、画面外で発掘した最有力候補を左端 1 タップ位置へ提示する）とトレードオフが設定画面上で説明されていませんでした。
3. **Spotlight ハイライト時の視覚的識別と幅固定**:
   プレイスホルダー OFF 時に Above-the-Fold のトップランク候補をハイライトする際、背景色だけでなくプレイスホルダー由来の `✨`（きらきらした星絵文字）も候補チップに表示したいが、後から `✨` を挿入するとチップ幅が広がり右隣の候補が押されてミスタップ（レイアウトシフト）を起こす恐れがあります。そのため、**チップ外枠幅を一切変えずに（部分クロップ／省略を許容して）`✨` を挿入する**必要があります。

---

### 2. Jobs to be Done (JTBD)

| ID | 状況 (When) | ユーザーの要望 (I want to) | 期待成果 (So I can) |
| :--- | :--- | :--- | :--- |
| **JTBD-1** | 通常の変換・予測入力で SLM が $50\text{ ms}$ を超過したとき（デフォルト動作） | 先頭に不自然なプレイスホルダー予約枠を出さず、最初に見えている候補群の順位を変えないまま、AI が選んだ最有力候補だけをハイライトしてほしい | 上位候補がすでに並んでいる場面で下位候補が先頭枠に割り込む違和感をなくし、自然な候補バーで快適に確定できる。 |
| **JTBD-2** | Above-the-Fold 内のトップランク候補が AI に選ばれ、後からハイライトされるとき | 背景・枠線ハイライトに加えて `✨` 絵文字で AI 推奨だと一目で分かるようにしつつ、チップの横幅と右隣候補の位置は 1px も変えないでほしい | 多少の文字クロップを許容する代わりに、タップ直前のレイアウトズレ（ミスタップ）を $0\%$ に保ったまま AI 推奨候補を識別できる。 |
| **JTBD-3** | 設定画面「詳細設定・開発者ツール」を確認したとき | プレイスホルダー機能の有無を自分で選べるとともに、なぜプレイスホルダーが存在するのか（狙った効果と副作用）をその場で理解したい | デフォルトはシンプルなハイライト運用にしつつ、画面外救済を重視したい場合は納得してプレイスホルダーを ON に切り替えられる。 |

---

### 3. Critical User Journeys (CUJ)

#### CUJ-1: デフォルト（プレイスホルダー OFF）、SLM が $\le 50\text{ ms}$ 以内または Fast-Path で完了した場合
1. ユーザーは設定を変更せず（`isHeroPlaceholderEnabled == false`）文字を入力する。
2. $50\text{ ms}$ の Micro-Wait Hold 以内（または 0ms Fast-Path）で SLM リランクが完了する。
3. `CandidateRerankJudgement` は `DIRECT_SINGLE_PASS_SLM` を選択し、`CandidateStripView.setCandidatesSinglePass(..., highlightFirstAsAi = slmUsed)` で **SLM 順の候補リストを 1 回だけ描画**（Slot 0 に `✨` ハイライト）。

#### CUJ-2: デフォルト（プレイスホルダー OFF）、SLM が $> 50\text{ ms}$ かかり、SLM 1 位が Above-the-Fold（Zone B）にある場合
1. $50\text{ ms}$ 経過時点で SLM が未完了。`Phase1HeroPlaceholderPolicy` は `PHASE1_FROZEN_VIEWPORT_NO_PLACEHOLDER`（`reserveHeroSlot = false`）を返す。
2. Phase 1 では先頭にプレイスホルダー `[✨ …]` を置かず、ベース候補をそのまま描画する（例: `[記者] [貴社] [汽車] | (画面外) [喜捨] [騎射]`）。
3. $160\text{ ms}$ 後、SLM リランクが完了し、Top-1 が `貴社`（Zone B の index 1）だったとする。
4. `ViewportAwareCandidateOrdering`（`VP_SAFE_DEFAULT` / `PHASE2_HIGHLIGHT_VIEWPORT_AND_RERANK_OFFSCREEN_TAIL`）により：
   - **Zone B（Above-the-Fold）**: 並び順・チップ幅・X 座標を **1px も変更しない**。
   - **Index 1（`貴社`）**: 外枠幅（`lockedWidthPx`）を厳密固定したまま背景・文字色を強調し、テキスト先頭に `✨` を挿入する（幅が足りない場合は余白縮小および省略/右端クロップで対応し、チップ幅変化 $0\text{ px}$）。タップ時は元の `ConversionCandidate("貴社")` を確定する。
   - **Zone C（Off-Screen Tail）**: スクロールしないと見えない領域のみ SLM 順でリランクする。

#### CUJ-3: デフォルト（プレイスホルダー OFF）、SLM が $> 50\text{ ms}$ かかり、SLM 1 位が Below-the-Fold（Zone C）にある場合
1. Phase 1 はプレイスホルダーなしで描画（例: `[記者] [汽車] [帰社] | (画面外) [喜捨] [貴社]`）。
2. SLM 完了後、SLM 1 位が `貴社`（画面外）だったとする。
3. **Zone B（Above-the-Fold）**: 順位も座標も変更せず、ハイライトも付かない。
4. **Zone C（Off-Screen Tail）**: SLM 順にリランクされ、スクロール先頭（`spotlightIndexInOffScreenZoneC = 0`）に `[✨ 貴社]` が配置される。

#### CUJ-4: 設定画面「詳細設定・開発者ツール」でのプレイスホルダー切替と効果説明の確認
1. ユーザーが「設定」タブ $\to$ 「詳細設定・開発者ツール」を展開する。
2. 「ゼロ・ジッター候補UI」の直下に **「AI予約枠 (プレイスホルダー) を使う」** トグル（デフォルト OFF）と、プレイスホルダーの狙った効果・OFF 時との違いの説明文が表示されている。
3. ユーザーがトグルを ON にすると、`50ms` 超過時の Phase 1 で先頭に固定幅の `[✨ …]` 予約枠が表示されるようになる。
4. 「ゼロ・ジッター候補UI」自体を OFF にすると、`HeroPlaceholderSettingUiDecisionTable` によりプレイスホルダー設定カードは非表示（`View.GONE`）になる（段階的開示）。

#### CUJ-5: 確定直後の次文節予測（`showNextPhrasePredictions`）
1. 文節確定後の予測候補表示でも `updateCandidates()` と同じ `Phase1HeroPlaceholderPolicy` および固定幅 `✨` スポットライト仕様を適用する。

---

## Part 2: 詳細設計 (Detailed Design)

### 1. DMN 決定表設計 (BC-2 / BC-7)

#### 1.1 BC-2 `Phase1HeroPlaceholderPolicy` (`CandidateRerankJudgement.kt`)
`Micro-Wait Hold` 超過時（かつ `updateCandidates` / `showNextPhrasePredictions` の Phase 1 描画タイミング）にプレイスホルダーを確保するか否かを決定する純粋ドメイン決定表：

| Rule ID | 条件 | `UiRenderStrategy` | `reserveHeroSlot` |
| :--- | :--- | :--- | :---: |
| `PHASE1_HERO_R1` | `!isAntiJitterUiEnabled` | `DIRECT_SINGLE_PASS_SLM` | `false` |
| `PHASE1_HERO_R2` | `isHeroPlaceholderEnabled` | `PHASE1_HERO_PLACEHOLDER_AND_FROZEN_VIEWPORT` | `true` |
| `PHASE1_HERO_DEFAULT` | otherwise（デフォルト OFF） | `PHASE1_FROZEN_VIEWPORT_NO_PLACEHOLDER` | `false` |

#### 1.2 BC-2 `ViewportAwareCandidateOrdering` 拡張 (`CandidateRerankJudgement.kt`)
- `UiRenderStrategy` に `PHASE1_FROZEN_VIEWPORT_NO_PLACEHOLDER` と `PHASE2_HIGHLIGHT_VIEWPORT_AND_RERANK_OFFSCREEN_TAIL` を追加。
- `ViewportAwareOrderingInput` に `isSlmApplied: Boolean = true` を追加（SLM 未適用フォールバック時に偽の `✨` ハイライトやダミー Hero 昇格を行わない）。
- `ViewportAwareOrderingDecision` に `spotlightIndexInOffScreenZoneC: Int? = null` を追加（プレイスホルダー OFF かつ SLM Top-1 が Zone C にある場合、Zone C 先頭チップへ `✨` を付与）。
- `VP_SAFE_DEFAULT`（`isPhase1AlreadyRendered == true && !hasReservedHeroSlot`）では `PHASE2_HIGHLIGHT_VIEWPORT_AND_RERANK_OFFSCREEN_TAIL` を返し、`heroSlotCandidate = null` とする。

#### 1.3 BC-7 `HeroPlaceholderSettingUiDecisionTable` (`MainAppUiDecisionModel.kt`)
| Rule ID | 条件 | `showPlaceholderOption` | `effectivePlaceholderActive` | 概要テキスト |
| :--- | :--- | :---: | :---: | :--- |
| `HERO_SETTING_R1` | `!isAntiJitterUiEnabled` | `false` | `false` | オフ（従来方式） |
| `HERO_SETTING_R2` | `isHeroPlaceholderEnabled` | `true` | `true` | AI予約枠＋表示中固定＋画面外リランク |
| `HERO_SETTING_DEFAULT` | otherwise | `true` | `false` | 表示中順位不変・`✨` ハイライトのみ＋画面外リランク |

### 2. 幅不変 `✨` スポットライト描画仕様 (`CandidateStripView.kt`)

1 文字候補の生成幅（`createCandidatePillView`）では、`quantizedMinWidthPx(1, density)` を `54dp`（旧 `42dp` から拡張）とし、さらに `paint.measureText("✨$surface") + compactPadH * 2 + 2dp` を下限として確保する。これにより、解像度・`fontScale` の差異や ARCVM 環境でも `"時"` などの 1 文字候補に `"✨ 時"` / `"✨時"` が 0px レイアウトシフトで収まる。

`applyInPlaceSpotlightWithSparkle(spotlightView: TextView, candidate: ConversionCandidate?)` は以下を厳密に実行する：
1. `clipboard_recent` / `clipboard_sensitive` / `voice_correction_suggest` は専用プレフィックスを持つため上書きしない。
2. 背景リソース変更や文字変更の**前**に現在の外枠幅 `lockedWidthPx`（`width > 0` $\to$ `measuredWidth > 0` $\to$ `max(minimumWidth, measureText + paddingH)`）を確定し、`layoutParams.width = lockedWidthPx`・`minWidth = lockedWidthPx`・`maxWidth = lockedWidthPx` で**チップ幅を 1px 単位でロック**する。
3. `setBackgroundResource(R.drawable.bg_candidate_pill_ai_promoted)` の**後**に（drawable が padding を上書きする Android 仕様を回避するため）水平パディングを `3dp` に圧縮し、`✨` 表示用の内側領域を最大化する。
4. 内側幅に収まる場合は `"✨ ${surface}"`、狭い場合は `"✨${surface}"` を選択し、`maxLines = 1` とする。1 文字候補（`codePointCount == 1`）で `"✨X"` すら内側幅に収まらない極端な制約下では、`setHorizontallyScrolling(true)` + `ellipsize = null` + `Gravity.START or Gravity.CENTER_VERTICAL` とすることで、`StaticLayout` による見えない 2 行目への折り返しを防ぎ右端クリップのみに留める。それ以外（通常時および 2 文字以上）では `setHorizontallyScrolling(false)` + `TextUtils.TruncateAt.END` + `Gravity.CENTER` を用いる。

### 3. 設定永続化契約 (`KeyboardHeightManager.kt`)
- `KEY_HERO_PLACEHOLDER_ENABLED = "anti_jitter_hero_placeholder_enabled"`
- `DEFAULT_HERO_PLACEHOLDER_ENABLED = false`

### 4. Alloy 6 形式検証・単体テスト計画
- `dmn_decision_safety.als`: `Phase1HeroPlaceholderPolicy` の網羅性・デフォルト OFF 不変条件と、`ViewportAwareCandidateOrdering` でプレイスホルダー OFF 時に `StrategyPhase2HighlightAndOffscreen` となり Hero Slot を確保しないことを検査。
- `main_app_ui_state.als`: `HeroPlaceholderSettingUiDecisionTable` の網羅性および「ゼロ・ジッター候補UI OFF 時はプレイスホルダー設定が非表示かつ非アクティブ」を検査。
- 単体テスト・Robolectric テスト:
  - `ViewportAwareRerankOrderingTest`: `Phase1HeroPlaceholderPolicy`, `VP_SAFE_DEFAULT`（Zone B ハイライト / Zone C ハイライト / `isSlmApplied = false`）。
  - `CandidateStripViewRobolectricTest`: 1文字・2文字・長文チップで `applyPhase2NonDisruptiveUpdate` 前後の `spotlightView.width` が **0px 変化**、後続兄弟 View の `left` 座標も **0px 変化**、クリック時は元の `ConversionCandidate` が返ること、Zone C スポットライト、Opt-In Hero Slot 動作を検証。
  - `KeyboardHeightManagerTest`・`MainAppUiDecisionModelTest`・`AppLaunchRobolectricTest`: デフォルト OFF・効果説明テキスト・連動非表示を検証。
