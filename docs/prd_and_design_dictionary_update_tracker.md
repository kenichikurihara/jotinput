# PRD & System Design: 自動辞書更新チェック・更新日可視化・更新通知システム (Dictionary Update Tracker & Notification)

## Part 1: Product Requirements Document (PRD)

### 1. 概要 (Overview)
JotInput が採用しているオンデマンド辞書アーキテクチャ（Mozc 基本辞書、Mozc 一般語彙、SudachiDict 新語、Wikipedia 固有名詞、地名・駅名、人名、絵文字・記号の計7種）において、**「ユーザーがいつ辞書を更新すべきか一目で分かり、ネット上の辞書が更新された際に自動検知・通知する仕組み」** を導入する。

具体的には以下の3点を提供する：
1. **ネット上の辞書更新日の自動取得**: バックグラウンド（非同期）で各辞書リポジトリ（GitHub / Gist）の最新コミット日時・更新日時を自動取得する。
2. **ユーザー更新日とネット更新日の並列可視化**: アプリ内の辞書一覧（Card 3「辞書・言語データ」）において、各辞書の **「端末の更新日（ローカル導入日）」** と **「ネット上の最新更新日（リモート公開日）」**、および **「最新 / 更新あり / 未取得」** のステータスを一目で比較できるようにする。
3. **更新通知（In-App バナー ＆ OS システム通知）**: 導入済み辞書よりもネット上の辞書の方が新しい場合、カード上部の通知バナー・バッジ強調表示および Android システム通知によって、更新が必要であることをユーザーへ自動的に知らせる。

---

### 1.5 v2 Prebuilt-Only ポリシー（事前ビルド辞書専用・Fail-Closed 改定）

ベンチマーク評価により、事前ビルド（Qwen3.5-2B 較正済み `MYASRDIC v1` / コーパス検証済み英語語彙）辞書は未較正の上流生辞書に対し変換精度（Top-1 +14件 / Top-16 +11件）・応答レイテンシ（P50 -0.30ms）の両面で優れることが実証された。一方、従来のフォールバック設計には「一時的な通信エラー時に未較正上流辞書へサイレント劣化する」「端末内で重い `.bz2` 展開・コンパイルや API パースが走る」「英語辞書だけ Homebrew API 直結で更新通知が頻発する」課題があった。v2 ではアプリ UI・更新検知・ダウンロード経路のすべてを **事前ビルド配布物専用（Prebuilt-Only / Fail-Closed）** へ統一する。

#### 1.5.1 Jobs to be Done (JTBD)
- **ユーザー文脈 (Context)**: 音声・フリック・QWERTY 入力の精度を最大化するため、最新かつ品質検証済みの日本語・英語辞書をアプリから迷わず安全に導入・維持したい。
- **動機と期待成果 (Motivation & Outcome)**:
  1. **品質保証**: アプリから取得・更新した辞書が常に Qwen3.5-2B 較正済み・品質ゲート通過済みの事前ビルド辞書であること（未較正生辞書へ勝手に劣化しないこと）。
  2. **明確な可否判断**: すべて最新なら一括更新ボタンを無効化して「最新です」と安心感を示し、逆に未公開・配信停止中の辞書は押せない状態（`準備中`）にして失敗操作を防ぐ。
  3. **破損時復旧の維持**: すべて最新であっても、個別管理リストからは端末破損・削除後の「再取得」を行える。

#### 1.5.2 Critical User Journeys (CUJ)
- **CUJ-1（初回一括導入）**: 全7辞書（日本語6種＋英語拡張1種）が未導入・配信済み → 一括CTA「ビルド済み辞書を一括ダウンロード (約400万語)」が有効 → `lexicon-jp-latest` / `lexicon-jawiki-latest` / `lexicon-latest` から `.bin.gz` / `.tsv.gz` を直接ストリーム検証インストール。
- **CUJ-2（部分導入の不足補完）**: 一部のみ導入済みで他が未導入 → 一括CTA「未導入のビルド済み辞書を一括取得 (N件)」で未導入かつ配信済みのビルド済み辞書のみを追加取得。
- **CUJ-3（事前ビルド更新の適用）**: リモート `*-metadata.json` の `publishedAtMs > localUpdatedAtMillis` を検知 → 更新バナー・ホーム Hero・更新CTAで差分があるビルド済み辞書のみを一括更新（または個別行「更新」）。
- **CUJ-4（全辞書最新状態 — Option 1）**: 配信可能なすべての事前ビルド辞書が導入済みかつ最新 → **一括ボタンは無効化（「ビルド済み辞書はすべて最新です」）** し、個別行の「再取得」のみ破損リカバリ用に有効維持する。
- **CUJ-5（事前ビルド未公開 / 404 / アセット除外 — Fail-Closed）**: チャネルメタデータ HTTP 404/410 または `assets` から除外された辞書は `isPrebuiltPublished = false` と記録し、個別行は「配信準備中 / ボタン無効（`準備中`）」・一括対象からも除外。すべて未公開時は一括ボタンも無効化。ダウンロード失敗時も生の上流リポジトリや Homebrew API へフォールバックせず明示的に失敗を返す。
- **CUJ-6（オフライン起動・更新確認失敗）**: ネットワークエラー・タイムアウト時は既存のキャッシュ済み `remoteUpdatedAtMillis` および `isPrebuiltPublished` を保持し、導入済みユーザーが不当にロックアウトされない。

#### 1.5.3 DMN / Alloy 対応仕様
- **DMN (`MainAppUiDecisionModel`)**:
  - `BulkDictionaryDownloadUiDecisionTable`: `BULK_DICT_ACTIVE` / `BULK_DICT_QUEUED` / `BULK_DICT_NO_PREBUILT` (`availablePrebuiltCount <= 0` → 無効) / `BULK_DICT_OUTDATED` / `BULK_DICT_PARTIAL_MISSING` / `BULK_DICT_UP_TO_DATE`（無効・最新表示） / `BULK_DICT_NOT_INSTALLED`。
  - `DictionaryItemUiDecisionTable`: `DICT_ITEM_ACTIVE` / `DICT_ITEM_QUEUED` / `DICT_ITEM_PREBUILT_UNAVAILABLE`（`!isPrebuiltAvailable` → ボタン無効「準備中」） / `DICT_ITEM_UPDATE_AVAILABLE` / `DICT_ITEM_UP_TO_DATE`（破損復旧用「再取得」有効） / `DICT_ITEM_INSTALLED_UNKNOWN` / `DICT_ITEM_NOT_INSTALLED`。
- **Alloy ([`main_app_ui_state.als`](../app/src/test/resources/alloy/main_app_ui_state.als))**:
  - `BulkButtonDisabledWhenAllPrebuiltUpToDate`, `BulkButtonDisabledWhenNoPrebuiltAvailable`, `DictItemButtonDisabledWhenPrebuiltUnavailable`, `ItemRepairButtonRemainsEnabledWhenUpToDateAndPrebuiltAvailable` の4不変条件を検証。

---

### 2. 背景と課題 (Background & Problem Statement)
- **現状の課題**:
  - JotInput は APK サイズをコンパクト（$\le 110\text{ MB}$）に保つため、約400万語の拡張辞書群を端末ストレージへオンデマンドダウンロードする設計（Model & Lexicon Decoupling Contract）を採っている。
  - しかし従来の UI（Card 3）では、各辞書について `有効 (1,284,512 語)` という語数バッジと `再取得` ボタンしか表示されない。
  - そのため、ユーザーからは **「自分が最後にいつ辞書をダウンロードしたのか」「ネット上の事前ビルド辞書に新しいリリースが公開されているのか」「いつ『再取得』ボタンを押すべきなのか」が全く分からない** という課題があった。
- **目指すユーザー体験 (Target UX)**:
  - アプリを開いた瞬間に、自動で GitHub Releases 上の事前ビルド辞書メタデータがチェックされ、古い辞書があれば「🔔 N件のビルド済み辞書に更新があります」と案内される。
  - 個別の辞書一覧を開くと、全7種について `端末更新: YYYY/MM/DD ｜ 配信最新: YYYY/MM/DD` が一目で比較でき、更新・導入が必要な事前ビルド辞書だけを狙ってワンタップで更新（または一括導入・更新）できる。

---

### 3. 機能要件 (Functional Requirements)

#### FR-1: 全7種（JP 6辞書 + EN 1辞書）の事前ビルド辞書更新日トラッキング
以下の事前ビルド配信済み全7辞書を対象とする（旧 `base_dictionary` Gist・生上流 `.atom`/`.bz2`・Homebrew 直アクセスは廃止）：

| # | 辞書ID (`sourceId`) | 表示名 | 事前ビルド配信チャネル (`tag`) | メタデータ・バイナリ |
| :--- | :--- | :--- | :--- | :--- |
| 1 | `mozc_general` | Mozc 基本・一般語彙 | `lexicon-jp-latest` | `dict_mozc_general.bin.gz` / `jp-lexicon-metadata.json` |
| 2 | `sudachidict` | SudachiDict 現代語・複合語・新語 | `lexicon-jp-latest` | `dict_sudachidict.bin.gz` / `jp-lexicon-metadata.json` |
| 3 | `jawiki` | Wikipedia 百科事典 (CC BY-SA 隔離) | `lexicon-jawiki-latest` | `dict_jawiki.bin.gz` / `jawiki-lexicon-metadata.json` |
| 4 | `place_names` | 地名・駅名・郵便番号 | `lexicon-jp-latest` | `dict_place_names.bin.gz` / `jp-lexicon-metadata.json` |
| 5 | `personal_names` | 人名・姓名辞書 | `lexicon-jp-latest` | `dict_personal_names.bin.gz` / `jp-lexicon-metadata.json` |
| 6 | `emoji_symbols` | 絵文字・記号・単漢字 | `lexicon-jp-latest` | `dict_emoji_symbols.bin.gz` / `jp-lexicon-metadata.json` |
| 7 | `english_lexicon` | 英語拡張・最新技術語彙辞書 | `lexicon-latest` | `english_case_lexicon.tsv.gz` / `lexicon-metadata.json` (`caseLexiconGz`) |

#### FR-2: 辞書一覧 UI における更新日・ステータスのひと目表示
各辞書アイテム（`item_multi_dict.xml`）および Card 3 サマリーにおいて、以下の情報をひと目で判別可能にする：
- **日付比較行 (`tvDictDates`)**:
  - フォーマット: `端末更新: YYYY/MM/DD ｜ 配信最新: YYYY/MM/DD`
  - 未導入の場合: `端末更新: 未導入 ｜ 配信最新: YYYY/MM/DD`
  - 配信準備中の場合 (`!isPrebuiltPublished`): `端末更新: YYYY/MM/DD (または未導入) ｜ 配信状態: 準備中`
  - オフライン等でリモート未取得の場合: `端末更新: YYYY/MM/DD ｜ 配信最新: 未確認`
- **ステータスバッジ (`tvDictStatusBadge`) の色分け**:
  - **最新 (`UP_TO_DATE`)**: 緑バッジ（`@color/badge_success_bg` / `最新 (1,284,512 語)`）
  - **更新あり (`UPDATE_AVAILABLE`)**: オレンジ/警告バッジ（`@color/badge_warning_bg` / `更新あり (1,284,512 語)`）
  - **未取得 (`NOT_INSTALLED`)**: グレーバッジ（`@color/badge_neutral_bg` / `未取得`）
  - **配信準備中 (`!isPrebuiltAvailable`)**: 既導入時は `導入済 (語数)`、未導入時は `配信準備中`
- **アクションボタン (`btnDictAction`) の制御**:
  - 事前ビルド未配信時: `準備中`（無効）
  - 未取得時: `取得`
  - 更新あり時: `更新`
  - 最新 / 導入済（オフライン不明時）: `再取得`（破損復旧用。一括ボタン `btnDownloadAllDicts` は全事前ビルド辞書が最新時は「ビルド済み辞書はすべて最新です」で無効化）

#### FR-3: 自動更新チェックと通知（In-App & Android システム通知）
1. **起動時・復帰時の自動バックグラウンドチェック**:
   - `MainActivity` 起動時（および前回のチェックから一定時間［デフォルト6時間］経過時、または事前ビルド配信可能ソースの公開日時未取得時）に非同期で `*-metadata.json` を並列取得する。
2. **In-App 更新通知バナー（Card 3 内）**:
   - 配信済み辞書の中に `配信最新 > 端末更新` となる辞書が1件以上存在する場合、Card 3 内に目立つ更新通知バー（`🔔 N件のビルド済み辞書に更新があります`）を表示し、一括ボタンを有効化する。
   - すべての事前ビルド辞書が導入済みかつ最新のときは `✓ ビルド済み辞書はすべて最新です` と表示し、一括ボタンを無効化する。
3. **Android OS システム通知 (`NotificationCompat`)**:
   - 新しいリモート更新日時を検知した際（同一のリモート更新日時につき1回のみ通知し、スパム通知を防止）、Android システム通知チャネル（`辞書アップデート通知`）へ通知を発行する。通知をタップすると `MainActivity` が開き、直ちに更新を行える。

---

### 4. 非機能要件・UIガバナンス遵守 (Non-Functional Requirements & Governance)
- **UI Simplicity Contract（4カード上限ルール）の厳守**:
  - [`docs/ui_design_and_simplicity_guidelines.md`](docs/ui_design_and_simplicity_guidelines.md) に従い、新たなトップレベル `MaterialCardView` は追加しない。すべての UI 要素は既存の **Card 3 (`cardMozcDict`: 辞書・言語データ)** の内部および `item_multi_dict.xml` 内に美しく統合する。
- **事前ビルド専用・低通信量・Fail-Closed**:
  - 更新日時およびアセット有無の判定には、3チャネル（`lexicon-jp-latest`, `lexicon-jawiki-latest`, `lexicon-latest`）の軽量 JSON メタデータ（各数 KB）のみを参照し、レート制限・上流ソースへのフォールバックを行わない。
- **レガシー導入済み環境のフォールバック**:
  - 本機能導入前にすでに辞書をダウンロード済みの端末では、辞書ファイル（`dict_*.bin` 等）のファイルシステム最終更新日時（`File.lastModified()`）を初期の「端末更新日」として補完し、「未確認」連発を防ぐ。

---

### 5. PRD におけるオープンクエスチョンとベスト解 (Open Questions & Best Solutions)

#### Q1: なぜアプリ側から上流生リポジトリ（Atom / Homebrew API）へのフォールバックを完全に禁止するのか？
> **【ベスト解】**
> **GitHub Releases の専用プレリリース（`lexicon-jp-latest` / `lexicon-jawiki-latest` / `lexicon-latest`）の `*-metadata.json` とビルド済みアセットのみを信頼（Prebuilt-Only / Fail-Closed）する。**
> - **理由**:
>   1. 実測評価で未較正の上流辞書は Qwen3.5-2B 較正済み辞書より Top-1/Top-16/レイテンシのすべてで劣り、一時的なネットワーク失敗でサイレント劣化させるべきではない。
>   2. 端末側での `.txt.bz2` 展開や JSON ストリーミング解析が不要になり、通信量・CPU負荷・メモリ消費・失敗率が大幅に低下する。
>   3. 全7辞書が GitHub Releases JSON に統一されるため、レート制限（API 60回/時）も回避できる。

#### Q2: ユーザーが「今日」辞書を更新した場合、配信日と端末の更新日はどう比較・表示されるべきか？
> **【ベスト解】**
> **画面には実際の「端末更新日」と「配信最新日」の両方を表示し、`remoteUpdatedAtMillis > localUpdatedAtMillis` のときのみ「更新あり」と判定する。ダウンロード完了時に `localUpdatedAtMillis = max(System.currentTimeMillis(), remoteUpdatedAtMillis)` と保存することで即座に「最新」になる。**

#### Q3: すべて「最新」または一部未導入の状態での一括ボタン・個別ボタンの振る舞いはどうすべきか？
> **【ベスト解】**
> **Option 1（一括無効・個別再取得残し）**: 一括ボタンは「導入済み以外で未導入がある」または「更新ありがある」場合のみ有効化し、すべて最新ならボタンを無効化して明示する。個別行のみファイル破損時の自己復旧用に「再取得」ボタンを有効のまま残す（事前ビルド未公開時は「準備中」として無効化）。

---

## Part 2: Design Document (DD / システム設計)

### 1. アーキテクチャ全体像 (Architecture Overview)

```mermaid
flowchart TD
    subgraph UI Layer ["MainActivity (Card 3: 変換辞書・言語データ)"]
        Header["Card 3 Header & Update Summary Banner\n(tvDictUpdateBanner / btnCheckDictUpdates)"]
        BatchBtn["Smart Action Button (btnDownloadAllDicts)\nDMN: BulkDictionaryDownloadUiDecisionTable"]
        ItemList["Individual Dictionary List (layoutDictItemsContainer)\nitem_multi_dict.xml × 7 (DMN: DictionaryItemUiDecisionTable)"]
    end

    subgraph Domain Layer ["DictionaryUpdateTracker & MainAppUiDecisionModel"]
        Tracker["DictionaryUpdateTracker\n- checkRemoteUpdates(force)\n- getStatusInfo(sourceId)\n- markDictionaryUpdated(sourceId)"]
        Notifier["DictionaryUpdateNotifier\n- postSystemNotificationIfNeeded()"]
    end

    subgraph Storage & Network ["Persistence & Prebuilt Release Channels"]
        Prefs["SharedPreferences ('dictionary_update_metadata')\n- local_updated_ms_{id}\n- remote_updated_ms_{id}\n- prebuilt_published_{id}"]
        Releases["GitHub Releases (Prebuilt Only)\n- lexicon-jp-latest (jp-lexicon-metadata.json)\n- lexicon-jawiki-latest (jawiki-lexicon-metadata.json)\n- lexicon-latest (lexicon-metadata.json)"]
    end

    UI Layer --> Tracker
    Tracker --> Prefs
    Tracker --> Releases
    Tracker --> Notifier
```

---

### 2. データモデルと状態定義 (Data Models & State Machine)

#### 2.1 `DictUpdateState` 列挙型
各辞書の更新状態を以下の4状態で表現する：

```kotlin
enum class DictUpdateState {
    NOT_INSTALLED,            // 未取得 (ローカル語数 == 0)
    UP_TO_DATE,               // 最新 (導入済 && remoteUpdatedAt > 0 && localUpdatedAt >= remoteUpdatedAt)
    UPDATE_AVAILABLE,         // 更新あり (導入済 && remoteUpdatedAt > localUpdatedAt)
    INSTALLED_REMOTE_UNKNOWN  // 導入済・リモート日付未確認 (オフライン初回起動時など)
}
```

#### 2.2 `DictionaryStatusInfo` データクラス
UI 描画に必要なすべての情報を集約したイミュータブルモデル：

```kotlin
data class DictionaryStatusInfo(
    val sourceId: String,
    val displayName: String,
    val isInstalled: Boolean,
    val wordCount: Int,
    val localUpdatedAtMillis: Long,   // 0L if not installed
    val remoteUpdatedAtMillis: Long,  // 0L if not fetched or unpublished
    val state: DictUpdateState,
    val isPrebuiltPublished: Boolean = true
) {
    fun formatLocalDate(): String // "2026/12/10" or "未導入"
    fun formatRemoteDate(): String // "2026/12/10" or "未確認"
    fun formatComparisonLine(): String
}
```

---

### 3. リモート更新日取得プロトコル詳細 (Prebuilt-Only Protocol)

各辞書の `sourceId` と事前ビルドメタデータおよび配布物のマッピング（上流フォールバックなし）：

| `sourceId` | 配信チャネル | メタデータ URL | アセット確認キー | 配布アセット |
| :--- | :--- | :--- | :--- | :--- |
| `mozc_general` | `lexicon-jp-latest` | `.../lexicon-jp-latest/jp-lexicon-metadata.json` | `mozc_general` | `dict_mozc_general.bin.gz` |
| `sudachidict` | `lexicon-jp-latest` | `.../lexicon-jp-latest/jp-lexicon-metadata.json` | `sudachidict` | `dict_sudachidict.bin.gz` |
| `jawiki` | `lexicon-jawiki-latest` | `.../lexicon-jawiki-latest/jawiki-lexicon-metadata.json` | `jawiki` | `dict_jawiki.bin.gz` |
| `place_names` | `lexicon-jp-latest` | `.../lexicon-jp-latest/jp-lexicon-metadata.json` | `place_names` | `dict_place_names.bin.gz` |
| `personal_names` | `lexicon-jp-latest` | `.../lexicon-jp-latest/jp-lexicon-metadata.json` | `personal_names` | `dict_personal_names.bin.gz` |
| `emoji_symbols` | `lexicon-jp-latest` | `.../lexicon-jp-latest/jp-lexicon-metadata.json` | `emoji_symbols` | `dict_emoji_symbols.bin.gz` |
| `english_lexicon` | `lexicon-latest` | `.../lexicon-latest/lexicon-metadata.json` | `caseLexiconGz` / `caseLexicon` | `english_case_lexicon.tsv.gz` |

#### 3.1 パーサー設計 (`parseIso8601ToMillis`)
- GitHub の Atom フィードおよび REST API はすべて UTC の ISO-8601 形式（例: `2026-11-03T19:29:10Z` または `2026-10-20T07:38:20-07:00`）を返す。
- `java.time.Instant` / `java.time.OffsetDateTime`（または `SimpleDateFormat` フォールバック）を用いてエポックミリ秒（`Long`）へ変換する。
- 表示時は日本のタイムゾーン（または端末のデフォルトロケール `yyyy/MM/dd`）にフォーマットして表示する。

#### 3.2 キャッシュとスロットリング戦略
- **自動チェック間隔 (TTL)**: `6時間` (`6 * 3600 * 1000L`)。
  - `MainActivity.onResume()` / `onCreate()` 時に、前回のチェックから6時間以上経過している場合、またはまだ一度もリモート更新日を取得できていない辞書がある場合に、バックグラウンド (`Dispatchers.IO`) で並列取得（`coroutineScope { async { ... } }`）を実行する。
- **手動チェックボタン**:
  - Card 3 ヘッダーまたは折りたたみセクション付近に「更新確認 ↻」アクションを用意し、ユーザーが任意のタイミングで即座に最新状態を再確認できるようにする。

---

### 4. ローカル更新日の永続化とフォールバック設計 (Local Timestamp Persistence)

1. **ダウンロード完了時の記録**:
   - `BaseDictionaryDownloader.download()` 成功時: `DictionaryUpdateTracker.markDictionaryUpdated("base_dictionary")` を呼び出す。
   - `MultiDictionaryManager.downloadDictionary(type)` 成功時: `DictionaryUpdateTracker.markDictionaryUpdated(type.id)` を呼び出す。
   - `markDictionaryUpdated(sourceId)` は `SharedPreferences` の `local_updated_ms_${sourceId}` に `System.currentTimeMillis()` を保存する。
2. **既存インストール済み環境の自動マイグレーション（フォールバック）**:
   - `getLocalUpdatedAtMillis(sourceId)` 呼び出し時、対象辞書が導入済み（`wordCount > 0` または `isBaseDictionaryDownloaded() == true`）であるにもかかわらず `local_updated_ms_${sourceId}` が未記録（`0L`）の場合：
     - `base_dictionary`: `KanaKanjiEngine.getInstance(context).getBaseDictionaryFile().lastModified()` を取得して初期値として保存・返却する。
     - 拡張辞書 (`DictionaryType`): 各 `dict_${type.id}.bin` の `lastModified()` を取得して初期値として保存・返却する。
   - これにより、アップデート前から利用しているユーザー環境でも即座に正確なローカル導入日が表示される。

---

### 5. UI 設計詳細 (UI Layout & Visual Design)

#### 5.1 Card 3 サマリー＆通知バナー (`activity_main.xml`)
Card 3（`cardMozcDict`）内に以下の要素を配置する（トップレベルカード数は4枚のまま維持）：
- **更新ステータス行 (`layoutDictUpdateBanner`)**:
  - リモート更新チェック結果に応じて動的に表示を切り替える：
    - **更新あり時**: 背景 `@drawable/badge_background` (tint: アンバー/警告系またはプライマリ薄色)、テキスト `🔔 N件の辞書に新しい更新があります（最新公開: YYYY/MM/DD）` ＋ 右端に `更新確認 ↻`
    - **すべて最新時**: `✓ 導入済みの辞書はすべて最新です` ＋ 右端に `更新確認 ↻`
    - **確認中**: `ネット上の辞書更新日を確認中...`

#### 5.2 個別辞書リスト行 (`item_multi_dict.xml`)
各辞書アイテムのレイアウトを以下のように拡張し、ユーザーの更新日とネット上の更新日が一目で対比できるようにする：

```
+-------------------------------------------------------------------+
| SudachiDict 現代語・複合語・新語              [更新あり (1,284,512語)] |
| WorksApplicationsによる最新現代日本語・IT用語・日常複合語辞書          |
| 📅 端末更新: 2026/10/10  ｜  🌐 ネット最新: 2026/10/16 (要更新)       |
| 約128万語 (約11.5 MB)                                     [ 更新 ] |
+-------------------------------------------------------------------+
```

- **最新の場合の表示例**:
  - バッジ: `[最新 (1,284,512語)]`（グリーン）
  - 日付行: `📅 端末更新: 2026/11/08  ｜  🌐 ネット最新: 2026/10/16`（セカンダリテキスト色）
  - ボタン: `[ 再取得 ]`（アウトラインボタン）
- **更新ありの場合の表示例**:
  - バッジ: `[更新あり (1,250,000語)]`（オレンジ/レッド強調）
  - 日付行: `📅 端末更新: 2026/10/25  ｜  🌐 ネット最新: 2026/11/03`（強調テキスト色）
  - ボタン: `[ 更新 ]`（プライマリ強調）
- **未導入の場合の表示例**:
  - バッジ: `[未取得]`（ニュートラルグレー）
  - 日付行: `📅 端末更新: 未導入  ｜  🌐 ネット最新: 2026/11/03`
  - ボタン: `[ 取得 ]`

---

### 6. OS システム通知設計 (`DictionaryUpdateNotifier`)

- **通知チャネル**:
  - Channel ID: `dictionary_update_channel`
  - Channel Name: `辞書アップデート通知`
  - Importance: `NotificationManager.IMPORTANCE_DEFAULT`
- **重複通知抑止ロジック**:
  - 更新ありと判定された辞書群の中で最大の `remoteUpdatedAtMillis`（または対象辞書ごとの `remoteUpdatedAtMillis`）を `last_notified_remote_ms` と比較。
  - すでに通知済みのリモート更新日時であれば再通知しない（ユーザーがアプリを開くたびに通知音が鳴るのを防ぐ）。
  - 新しいリモート更新が検出されたときのみ1回通知を発行し、タップ時に `MainActivity` を起動する `PendingIntent` を付与する。
  - Android 13 (API 33) 以降では `Manifest.permission.POST_NOTIFICATIONS` の付与状態を確認し、未付与時は例外を投げずに In-App バナー通知のみで安全に動作させる。

---

### 7. テスト計画と検証基準 (Verification & Test Plan)

1. **単体テスト (`DictionaryUpdateTrackerTest.kt`)**:
   - GitHub Atom Feed XML および Gist JSON からの ISO-8601 タイムスタンプ抽出テスト。
   - `localUpdatedAt` と `remoteUpdatedAt` の比較による `DictUpdateState` (`NOT_INSTALLED`, `UP_TO_DATE`, `UPDATE_AVAILABLE`, `INSTALLED_REMOTE_UNKNOWN`) の状態遷移テスト。
   - レガシー導入済み辞書に対するファイル最終更新日時フォールバックテスト。
   - 重複システム通知の抑止ロジックテスト。
2. **回帰テスト (`JapanesePunctuationEvaluationTest.kt` 他)**:
   - `./gradlew testDebugUnitTest` を実行し、全ユニットテストが 100% パスすることを確認。
3. **実機デュアルターゲット検証 (ARCVM & Pixel 10 Pro)**:
   - `./deploy.sh` により両ターゲットへデプロイ＆Google Drive へ APK 同期。
   - 実機上で GitHub から全7辞書のネット更新日が自動取得され、Card 3 の辞書一覧に「端末更新日」と「ネット最新日」が並んで表示されることを `screencap` で視覚的に確認。
