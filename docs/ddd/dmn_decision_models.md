# DMN (Decision Model and Notation) in JotInput

## 1. 導入の目的

JotInput では、DDD の `Judgement<in I, out O>` 契約によってドメイン意思決定ロジックを UI / Android Framework (`VoiceInputMethodService`) から分離した。さらに **DMN (Decision Model and Notation)** を導入することで、以下の課題を一歩進めて解決する：

1. **宣言的な決定表（Decision Table）**: 手続き的な `when` / `if-else` の羅列を、ルール ID・説明・優先度・Hit Policy を持つ構造化された決定表へ昇華させる。
2. **Hit Policy による意図の明文化**:
   - `UNIQUE (U)`: 相互排他なルール集合（重複マッチは即座に例外で検知）
   - `FIRST (F)`: 上から順に評価するガード節 / フォールバック連鎖
   - `PRIORITY (P)`: 複数条件が同時に成立した際の明示的優先度解決（例: `SLM > USER > CAPS > SPELL`）
   - `ANY (A)`: 複数ルールが同一結論に合意することを保証
   - `COLLECT (C)` / `RULE_ORDER (R)`: 該当する全ルールの出力収集
3. **完全な監査可能性（Auditability / Traceability）**:
   - `evaluateWithTrace(input)` により、`decisionName`、`hitPolicy`、`matchedRuleIds`、`selectedRuleId`、`usedDefaultFallback`、`result` を取得でき、デバッグおよび単体テストの検証性を高める。
4. **Judgement とのシームレスな統合**:
   - `DecisionTable<I, O>` は `Judgement<I, O>` を実装しているため、既存の DDD `Judgement` 利用箇所を破壊せず透過的に利用できる。

---

## 2. コアエンジン (`shared/domain/dmn/DmnEngine.kt`)

- `HitPolicy`: `UNIQUE`, `FIRST`, `PRIORITY`, `ANY`, `COLLECT`, `RULE_ORDER`
- `DecisionRule<I, O>`: `id`, `description`, `priority`, `condition`, `output`
- `DecisionTable<I, O> : Judgement<I, O>`: `evaluate(input)`, `evaluateWithTrace(input)`, `evaluateAll(input)`, `describeTable()`
- `DmnFeel`: `any`, `eq`, `neq`, `oneOf`, `inRange`, `lt`, `lte`, `gt`, `gte` などの FEEL 風述語ヘルパ
- `decisionTable(...)`: 型安全な Kotlin DSL
- `composeWith(...)`: 複数の `DecisionTable` を連結し、全段の `DecisionTrace` を保持する DRG（Decision Requirements Graph）合成

---

## 3. 導入済み DMN 決定表一覧

| Bounded Context | クラス / オブジェクト | DecisionTable 名 | Hit Policy | 役割 |
|---|---|---|---|---|
| **BC-2: Neural Reranking** | `CandidateRerankJudgement` | `CandidateRerankExecution` | `FIRST` | SLM リランキング実行可否・デバウンス時間 (40ms / 4ms) |
| **BC-2: Neural Reranking** | `CandidateRerankJudgement` | `TapSafeCandidateOrdering` | `FIRST` | Policy ⑤ タップ安全ウィンドウ保護（100ms / タッチ中ピン留め） |
| **BC-2: Neural Reranking** | `CandidateRerankJudgement` | `Phase1HeroPlaceholderPolicy` | `FIRST` | 50ms超過時における先頭AI予約枠（プレイスホルダー）確保有無の判定（オプトイン・デフォルトOFF） |
| **BC-2: Neural Reranking** | `CandidateRerankJudgement` | `ViewportAwareCandidateOrdering` | `FIRST` | ゼロ・ジッター候補UI（50ms待機・AI予約枠任意化・可視領域位置固定＆幅不変 `✨` ハイライト・画面外リランク） |
| **BC-2: Neural Reranking** | `CandidateRerankJudgement` | `NextPhraseSlmRerank` | `FIRST` | 次文節予測の SLM リランキング適用可否 |
| **BC-2: Neural Reranking** | `CandidateRerankJudgement` | `ZeroQueryHorizonPolicy` | `FIRST` | 確定直後ゼロクエリ候補における複合チャンクと短語幹/ピボット助詞の Slot 2 ペアリング方針 |
| **BC-2: Neural Reranking** | `CandidateRerankJudgement` | `SpeculativeContextWarming` | `FIRST` | 文節確定・起動・カーソル移動・キー押下・Composing安定時の投機的 KV ウォーミング可否 |
| **BC-2: Neural Reranking** | `CandidateRerankJudgement` | `PredictionRestorationPolicy` | `FIRST` | バックスペース削除・カーソル復帰時のチェックポイント予測候補復元／再計算／空ステータス裁定 |
| **BC-2: Neural Reranking** | `CandidateRerankJudgement` | `SlmInvocationGate` | `FIRST` | Idea A1 動的 SLM 実行ゲート（非競合語・単一ユーザー辞書Top1のスキップ、競合漢字同音異義語・タイポ・複数ユーザー辞書の保護） |
| **BC-2: Neural Reranking** | `CandidateRerankJudgement` | `ExtensionSlot1PromotionPolicy` | `FIRST` | 多文節・予測拡張候補の Slot 1 昇格裁定（SLM 文脈非整合な拡張の Slot 1 乗っ取り抑止と正当文脈コロケーションの保護） |
| **BC-2: Neural Reranking** | `CandidateRerankJudgement` | `Stage2VerificationPolicy` | `FIRST` | 日本語同音異義語・BPE 1-token vs 2-token 衝突・フルスパンタイポに対する `ADAPTIVE_BNB` Stage-2 厳密対数尤度検証方針の裁定 |
| **BC-4: English Typing** | `EnglishAssistJudgement` | `EnglishAutoAssistBypass` | `FIRST` | QWERTY モード・対象フィールドによる英語アシストバイパス判定 |
| **BC-4: English Typing** | `EnglishAssistJudgement` | `EnglishWordCandidateEligibility` | `FIRST` | 英語単語候補生成の適格性判定（大文字化・1文字履歴バイグラム前方一致の保護を含む） |
| **BC-4: English Typing** | `EnglishAssistJudgement` | `EnglishGecClauseEligibility` | `FIRST` | GEC（文法/文脈修正）対象節の抽出と適格性判定 |
| **BC-4: English Typing** | `EnglishAssistJudgement` | `EnglishCandidateBadge` | `PRIORITY` | 候補バッジ選択（`SLM`(100) > `USER`(80) > `CAPS`(60) > `SPELL`） |
| **BC-4: English Typing** | `EnglishAssistJudgement` | `EnglishPrefixCompletionPolicy` | `FIRST` | 英語プレフィックス補完と既知短語保護（`NONE` / `PROTECT_EXACT_WORD` / `PROMOTE_PREFIX_COMPLETION` / `RAW_AND_TYPO_ONLY`） |
| **BC-4: English Typing** | `EnglishAssistJudgement` | `EnglishOtaOverlayAdmissionPolicy` | `FIRST` | OTA 拡張英語語彙の安全受入・コア短語（4文字以下）保護・容量上限制御（`REJECT_*` / `ADMIT_NEW_WORD` / `UPGRADE_EXISTING_FREQ` / `KEEP_BUNDLED`） |
| **BC-4: English Typing** | `SwipeVocabularyJudgement` | `SwipeExtendedPass2TriggerPolicy` | `FIRST` | スワイプ Pass 1 確信度（`-0.50`）による Compact CSR 拡張 68k+ 語彙第 2 探索トリガー裁定（`SKIP_NO_LEXICON` / `SKIP_BASE_CONFIDENT` / `RUN_EXTENDED_PASS2`） |
| **BC-4: English Typing** | `SwipeVocabularyJudgement` | `SwipeAdaptiveCacheAdmissionPolicy` | `FIRST` | スワイプ適応 LRU キャッシュ（最大 500 語）への機密除外・1 発タイポガード・ユーザー辞書/32k 隔離裁定（`REJECT_*` / `SKIP_*` / `DEFER_*` / `ADMIT_TO_ADAPTIVE_CACHE`） |
| **BC-4: English Typing** | `SwipeVocabularyJudgement` | `SwipeNumberRowRoutingPolicy` | `FIRST` | QWERTY 数字行表示時のスワイプ軌跡ルーティング裁定（`ALPHA_ONLY_3ROW` / `ALNUM_PRIMARY_4ROW` / `DUAL_ARBITRATE_4ROW_AND_3ROW`） |
| **BC-4: English Typing** | `SwipeVocabularyJudgement` | `SwipeAlphaAlnumArbitrationPolicy` | `FIRST` | 4 行 36 クラス英数字候補と 3 行 26 クラス英字候補の調停（数字始動・ユーザー/コーパス英数字優先、上段オーバーシュート保護 `PREFER_ALPHA*` / `PREFER_ALNUM*`） |
| **BC-8: Clipboard** | `ClipboardSuggestionJudgement` | `ClipboardSuggestionEligibility` | `FIRST` | アイドル時のクリップボード提案チップ表示可否 |
| **BC-8: Clipboard** | `ClipboardSuggestionJudgement` | `SafeClipboardHandling` | `FIRST` | 機密クリップ（`EXTRA_IS_SENSITIVE`）・パスワード欄での非永続化・マスク表示・非学習裁定 |
| **BC-7: IME Session & UI** | `MainAppUiDecisionModel` | `HomeHeroActionDecisionTable` | `FIRST` | ホーム画面のスマートガイド（次の唯一アクション / 準備完了）決定 |
| **BC-7: IME Session & UI** | `MainAppUiDecisionModel` | `ProvisioningBannerDecisionTable` | `FIRST` | タブ横断グローバル進捗バナーの表示・進捗状態決定 |
| **BC-7: IME Session & UI** | `MainAppUiDecisionModel` | `AiEngineStatusDecisionTable` | `FIRST` | AI 変換エンジンのセレクタ表示・ステータスバッジ・ダウンロードCTA表示決定 |
| **BC-7: IME Session & UI** | `MainAppUiDecisionModel` | `HeroPlaceholderSettingUiDecisionTable` | `FIRST` | 詳細設定の AI予約枠（プレイスホルダー）オプション表示・有効状態・概要文の段階的開示決定 |
| **BC-7: IME Session & UI** | `MainAppUiDecisionModel` | `SlmDownloadPromptDecisionTable` | `FIRST` | 未導入 SLM モデル選択時のダウンロード確認ダイアログ提案可否決定 |
| **BC-7: IME Session & UI** | `MainAppUiDecisionModel` | `RerankEngineSelectionDecisionTable` | `FIRST` | リランクON/OFF切替時のモデル選定・Qwen3.5-0.8Bデフォルト選定・整合性不変条件保護 |
| **BC-7: IME Session & UI** | `MainAppUiDecisionModel` | `BottomNavVisibilityDecisionTable` | `FIRST` | IME 表示時のボトムナビゲーション非表示（キーボード連動・無駄なスクロール/ホワイトスペース排除）決定 |
| **BC-7: IME Session & UI** | `MainAppUiDecisionModel` | `BulkDictionaryDownloadUiDecisionTable` | `FIRST` | 事前ビルド済み辞書一括取得カードの「取得中/待機中/配信準備中(無効)/更新あり/一部未導入/すべて最新(無効)/未取得」UI・進捗・ボタン制御決定 |
| **BC-7: IME Session & UI** | `MainAppUiDecisionModel` | `DictionaryItemUiDecisionTable` | `FIRST` | 個別事前ビルド辞書行の「取得中/待機中/準備中(未配信無効)/更新/再取得(破損復旧用)/取得」バッジ・行内進捗バー・ボタン制御決定 |
| **BC-7: IME Session & UI** | `ImeHeaderDecisionModel` | `ImeHeaderVisibilityDecisionTable` | `FIRST` | フリック入力（キー押下中）・未確定中におけるマイク・辞書・クリップボードアイコン非表示と候補表示幅最大化決定 |
| **BC-7: IME Session & UI** | `ImeSubtypeDecisionModel` | `ImeInitialModeResolutionPolicy` | `FIRST` | `onStartInputView` 時の初期キーボードモード（パスワード/`FORCE_ASCII` 優先・OSサブタイプ同期・単一サブタイプ保存値尊重）裁定 |
| **BC-7: IME Session & UI** | `ImeSubtypeDecisionModel` | `ImeOsSubtypeChangePolicy` | `FIRST` | Android OS `onCurrentInputMethodSubtypeChanged` 時のレイアウト切替要否・エコー抑止・永続化裁定 |
| **BC-7: IME Session & UI** | `ImeSubtypeDecisionModel` | `ImeModeToOsSubtypeSyncPolicy` | `FIRST` | ユーザー操作（`あa` 等）に伴う OS `switchInputMethod` サブタイプ同期可否・一時オーバーレイ除外裁定 |
| **BC-7: IME Session & UI** | `ImePrivacyDecisionModel` | `InputLearningPrivacyPolicy` | `FIRST` | パスワード欄・`IME_FLAG_NO_PERSONALIZED_LEARNING`・機密クリップ・メール欄における履歴学習/音声修正/スワイプ学習/SLM文脈ウォーム・SLM KVキャッシュ/候補表示/音声入力遮断およびデバッグCTXオーバーレイマスク裁定 |
| **BC-7: IME Session & UI** | `QwertySymbolLayoutDecisionModel` | `QwertySymbolPageTransitionPolicy` | `FIRST` | 英語記号レイヤー Page 1 (`?123`) ⇔ Page 2 (`=\<`) 切替・`1234`/`ABC` 退出時の Page 1 リセット・モード通知要否裁定 |
| **BC-7: IME Session & UI** | `QwertySymbolLayoutDecisionModel` | `QwertyLongPressPopupPolicy` | `FIRST` | スワイプ中抑止・QWERTY 可視サブラベル限定上フリック・単一置換 vs マルチオプション長押し記号ピッカー起動裁定 |
| **BC-7: IME Session & UI** | `OnboardingDecisionModel` | `OnboardingLaunchDecisionTable` | `FIRST` | 起動時オンボーディング要否・再インストール/既存移行判定 |
| **BC-7: IME Session & UI** | `OnboardingDecisionModel` | `DriveRestoreStatusDecisionTable` | `FIRST` | Google Drive 履歴復元・SAF権限失効検知と表示状態決定 |
| **BC-7: IME Session & UI** | `OnboardingDecisionModel` | `OnboardingStepGuidanceDecisionTable` | `FIRST` | 各ステップのCTA・非ブロッキング進行・スキップ制御決定 |
| **BC-7: IME Session & UI** | `OnboardingDecisionModel` | `OnboardingSlmProposalDecisionTable` | `FIRST` | オンボーディング Step 1 における Qwen3.5 モデル取得提案状態決定 |
| **BC-1: Kana-Kanji & Sync** | `HistorySyncDecisionModel` | `SyncScheduleDecisionTable` | `FIRST` | 定期バックグラウンド同期ジョブの登録・停止方針決定 |
| **BC-1: Kana-Kanji & Sync** | `HistorySyncDecisionModel` | `SettingsSyncCardDecisionTable` | `FIRST` | 設定タブ Google Drive 同期カードのUI状態・操作可否決定 |
| **BC-1: Kana-Kanji & Sync** | `JapaneseNumeralDecisionModel` | `NumeralFormatStylePolicy` | `FIRST` | 音声・日本語テキスト数値の表記スタイル（アラビア数字・ゼロ埋めコード・万億兆ハイブリッド・単純大数漢数字保持）裁定 |
| **BC-1: Kana-Kanji & Sync** | `JapaneseNumeralDecisionModel` | `NumeralConversionContextPolicy` | `FIRST` | 慣用句・不定数量詞（数十人・数百万件）・助数詞形態素・同形異義語（十分・一時・一度/二度）・英数字/キーワード接頭辞複合語（API一覧・JR九州）の数値変換適格性裁定 |
| **BC-6: Provisioning** | `AppUpdateDecisionModel` | `AppBuildFreshnessDecisionTable` | `FIRST` | 実行中ビルドと公開 GitHub Releases (`RELEASE`: SemVer/versionCode) またはローリング `main-head` (`REMOTE_HEAD`: SHA/runId/時刻) の新旧判定 |
| **BC-6: Provisioning** | `AppUpdateDecisionModel` | `AppUpdateUiDecisionTable` | `FIRST` | Debug/Release 両対応・トークン不要 GitHub 更新カードのチャネル切替ロック・Fail-Safe 状態・CTA・進捗表示決定 |
| **BC-6: Provisioning** | `AppUpdateDecisionModel` | `ApkInstallCompatibilityDecisionTable` | `FIRST` | ダウンロード済みAPKのインストール前整合性（読込可否・パッケージID・ダウングレード・署名証明書SHA-256一致）判定 |
| **BC-3: Speech Recognition** | `VoiceCorrectionDecisionModel` | `VoiceCorrectionEligibilityDecisionTable` | `FIRST` | 音声確定後編集の修正検知妥当性・意味的書き換え除外判定 |
| **BC-3: Speech Recognition** | `VoiceCorrectionDecisionModel` | `VoiceCorrectionBoostPolicyDecisionTable` | `FIRST` | 学習済み音声修正の3段階昇格・SLM文脈整合性ゲート・自己修復抑制決定 |
| **BC-3: Speech Recognition** | `EnglishUserDictDecisionModel` | `EnglishVoiceUserDictResolutionPolicy` | `FIRST` | 英語音声入力におけるユーザー辞書優先適用（完全正規化・音韻類似・一般英単語保護・SLM文脈整合性ゲート・1タップ提案チップ）裁定 |
| **BC-3: Speech Recognition** | `JapanesePunctuationDecisionModel` | `JapaneseCommaBoundaryDecisionTable` | `FIRST` | 日本語音声入力の読点（「、」）挿入可否（文節内右文脈拘束・非用言左文脈・緊密モダリティ/目的「のに」抑止・接続詞/長大トピック読点・短節/過密抑止）裁定 |
| **BC-5: Custom Vocabulary** | `DictionaryInputDecisionModel` | `DictionaryReadingFormUiPolicy` | `FIRST` | ユーザー辞書フォーム（新規・編集）におけるよみ入力欄の常時表示保証・任意性・日英バイリンガルガイド表示裁定 |
| **BC-5: Custom Vocabulary** | `DictionaryInputDecisionModel` | `DictionaryEntryRegistrationPolicy` | `FIRST` | 単語・よみ入力ペアからの登録種別（日英バイリンガル ASCII+かな / 英語単独1ステップ / 日本語かな / 各種バリデーションエラー）裁定 |
| **Shared Kernel (`:core-shared`)** | `LogPrivacyDecisionModel` | `LogOutputPrivacyPolicy` | `FIRST` | 全ビルド・全コンテキスト横断のログ出力プライバシー裁定（生ユーザーテキストおよびユーザーデータ由来例外メッセージ `e.message` の出力禁止・型名のみ出力・Debug固定フィクスチャ限定許可） |

---

## 4. アーキテクチャ適合度関数（Konsist）

[`DddArchitectureKonsistTest`](app/src/test/java/com/example/myasr/ddd/DddArchitectureKonsistTest.kt) により以下が CI で自動検証される：
- `com.example.myasr.shared.domain.dmn..` は `infrastructure`・`presentation`・`android.*` に依存しない純粋 Kotlin であること。
- `*DecisionTable` / `*DecisionModel` クラスは `..domain..` パッケージに配置されること。
