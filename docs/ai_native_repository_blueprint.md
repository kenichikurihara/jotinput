# JotInput を最新の AI-Native レポジトリへ進化させるための設計・移行ガイド

> [!NOTE]
> 本ドキュメントは、[`kenichikurihara/jotinput`](..) の現行コードベース・ドキュメント・CI/CD・検証資産を実測調査したうえで、2026 年時点の最新 **AI-Native / Agentic Software Engineering（Context Engineering・Harness Engineering）** の標準に照らし、「何を・なぜ・どう変えるべきか」を具体化した設計書です。

---

## 1. エグゼクティブサマリー & 現状診断

JotInput は、一般的な OSS や商用 Android アプリと比べても**すでに極めて先進的な AI-Native 基盤**を備えています。

### すでに確立されている強力な資産（維持・拡張すべき強み）
- **実行可能なアーキテクチャ制約**: [`DddArchitectureKonsistTest.kt`](../app/src/test/java/com/example/myasr/ddd/DddArchitectureKonsistTest.kt) により、8 つの Bounded Context・Shared Kernel・`Judgement` 純粋性・ドキュメント同期がテストで自動強制されている。
- **形式手法と宣言的意思決定の統合**: 23 本の Alloy 仕様（[`app/src/test/resources/alloy/`](../app/src/test/resources/alloy)）と DMN `DecisionTable` が CI で自動検証されている。
- **スマートなローカルゲート**: [`.githooks/pre-commit`](../.githooks/pre-commit) / [`.githooks/pre-push`](../.githooks/pre-push) が変更スコープに応じて検証を切り替え、`main` 直 push や重量アセット混入をブロックしている。
- **ドメイン特化スキルと評価資産**: [`.agents/skills/`](../.agents/skills)（3 スキル）および [`tools/`](../tools)・[`eval/`](../eval) に豊富なオフライン評価基盤がある。

### 最新の AI-Native 基準（2026）とのギャップ（実測値）

一方で、現在のレポジトリは **「強いガードレールを持つ、人間＋単一ローカルエージェント向けレポ」** に留まっており、**複数の自律エージェントが低コスト・高精度・高並列で開発を回すための構造（Context 効率・コード粒度・決定論的ハーネス・クラウド再現性）** に明確なボトルネックがあります。

| 観点 | 現状（実測） | AI-Native における課題 | 目指す姿（2026 最新基準） |
| --- | --- | --- | --- |
| **エージェント指示書** | [`AGENTS.md`](../AGENTS.md) と [`GEMINI.md`](../GEMINI.md) がほぼ二重管理（diff 81 行）。ルート単一ファイルのみ。 | 指示のドリフト、ツール非互換（Claude/Codex 等）、無関係なルールの常時読込によるトークン浪費。 | ルートは軽量ルーター化＋サブディレクトリ毎の **Scoped `AGENTS.md`**。ツール別ファイルは薄いポインタに統一。 |
| **知識・ドキュメント構造** | [`docs/`](../docs) に **141 ファイル**がフラット配置。[`findings_and_decisions.md`](findings_and_decisions.md) は **320 KB**、[`index.md`](index.md) すら **62 KB**。 | `AGENTS.md` 冒頭で 320 KB のファイル参照を要求しており、**Context Rot（コンテキスト劣化）** の温床。 | **Active Spec / ADR / Archive** の 3 層分離＋機械可読マニフェスト（`docs/manifest.yaml`）。 |
| **コード粒度 & モジュール境界** | 全 116 ソース（54.6K LOC）中、**上位 8 ファイルが約 19.6K LOC（全体の 36%）** を占有。[`settings.gradle.kts`](../settings.gradle.kts) は単一 `:app` モジュール。 | 3,600 行超の God File は部分読込・編集衝突・見落としを誘発。単一モジュールのためテストループが遅い。 | 1 ファイル **600〜800 行上限**の Konsist 制約＋純粋ドメインの **Gradle マルチモジュール分離**。 |
| **実行インターフェース（Harness）** | `justfile` / `Makefile` なし。静的解析（`ktlint`/`detekt`/`clang-tidy`/`ruff`）未導入。MCP 定義なし。 | エージェントがコマンド体系を毎回推測し、スタイル揺れや "AI Slop" を機械的に弾けない。 | **`justfile` による単一コマンド契約**＋多言語自動 Lint/Format＋**Project-local MCP**。 |
| **実行・検証環境の再現性** | `.devcontainer/` なし。検証が ARCVM + 実機 ADB に強く依存。 | クラウド上の非同期コーディングエージェント（GitHub / Remote VM）が自己完結で UI・IME を検証できない。 | `.devcontainer` による Hermetic 環境＋**ヘッドレス UI 検証（Roborazzi 等）** の分離。 |
| **仕様→検証→証跡ループ** | PRD・Alloy・DMN・Eval は充実しているが、PR 検証証跡との自動紐付けがない。 | レビュー負荷が人間に集中し、エージェントの「完了宣言」の根拠が散逸する。 | **構造化 Verification Report**＋PR 毎の自動 Eval 差分コメント＋定期 Entropy 監査。 |

```mermaid
flowchart LR
    subgraph Current["現状: Guardrail-Strong Repo"]
        A1["肥大化した単一コンテキスト\nAGENTS.md + GEMINI.md + 320KB知見集"]
        A2["単一 :app モジュール\n上位8ファイルが36%占有"]
        A3["ローカル実機依存の検証\nコマンド・評価が分散"]
    end

    subgraph Target["目標: AI-Native Harness Repo (H3)"]
        B1["階層型コンテキスト\n軽量Root + Scoped AGENTS.md\n+ 3層docs/ADR + manifest"]
        B2["疎結合マルチモジュール\n純粋Kotlinドメイン + 800行上限\n並列マルチエージェント対応"]
        B3["決定論的ハーネス\njustfile + MCP + devcontainer\n+ 自動Eval差分 + Entropy監査"]
    end

    A1 --> B1
    A2 --> B2
    A3 --> B3
```

---

## 2. 変革の 7 つの柱（何をどう変えるか）

### 柱 1: Context Engineering — 階層型 `AGENTS.md` とドキュメント 3 層分離

> [!IMPORTANT]
> 最新の研究（Agentic Context Engineering 等）では、「巨大な静的コンテキストファイルを毎回読ませる」ことは精度向上に寄与せず、むしろ注意散漫・コスト増・ルール無視を引き起こすことが示されています。**必要な瞬間に必要な粒度だけ渡す（Progressive Disclosure）** 設計が不可欠です。

#### 変更内容
1. **`AGENTS.md` の Single Source of Truth 化とスリム化**
   - ルート [`AGENTS.md`](../AGENTS.md) は **150〜200 行以内**に圧縮し、「レポジトリ地図（どこに何があるか）」「絶対不変の安全制約」「主要コマンド入口（`just ...`）」のみを記述する。
   - [`GEMINI.md`](../GEMINI.md) と新規 `CLAUDE.md` はルール本文を重複記載せず、1〜5 行のポインタ（またはシンボリックリンク）にしてドリフトを根絶する。
2. **Scoped `AGENTS.md`（サブディレクトリ別ルール）の導入**
   - エージェントが対象ディレクトリを触る時だけ読む局所ルールを配置する：
     - `app/src/main/cpp/AGENTS.md` — NDK 26.3 / 16KB ELF アラインメント / JNI メモリ安全性 / C++ ベンチマーク実行法
     - `app/src/main/java/com/example/myasr/context/kanakanji/AGENTS.md` — Anti-Anecdotal Tuning ポリシー、Mozc コスト体系、辞書生成手順
     - `app/src/main/java/com/example/myasr/context/ime/AGENTS.md` — UI Simplicity、PRD/JTBD/CUJ 必須ルール、DMN/Alloy 同期手順
     - `tools/AGENTS.md` & `eval/AGENTS.md` — Python 評価スクリプトの規約、データセット配置、ライセンス隔離（Wikipedia CC BY-SA 等）
3. **`docs/`（141 ファイル）の 3 層構造化と `findings_and_decisions.md`（320 KB）の解体**
   - `docs/specs/`（**Active**: 現在有効な PRD・設計書・DDD 契約・評価基準のみ）
   - `docs/adr/`（**Decision Log**: `findings_and_decisions.md` の重要判断を `0001-connection-matrix-bundling.md` のような 1 テーマ 1 ファイルの ADR に分解。各 ADR に `status: accepted | superseded` フロントマターを付与）
   - `docs/archive/`（**Historical**: 過去の実験レポート・ブレインストーミング・完了済み調査。エージェントのデフォルト検索対象外とする）
   - `docs/manifest.yaml`（**機械可読インデックス**）: タスク種別・Bounded Context ごとに「読むべき Active Spec と ADR」をマッピングし、62 KB の人間向け [`docs/index.md`](index.md) を探索するコストをゼロにする。

---

### 柱 2: Agent-Friendly なコードベース構造 — God File 解体とマルチモジュール化

エージェントの編集成功率と並列作業効率は、**1 ファイルの行数**と**ビルド・テスト単位の小ささ**に強く相関します。

#### 現状のボトルネック（実測トップ 8 ファイル）
1. [`VoiceInputMethodService.kt`](../app/src/main/java/com/example/myasr/VoiceInputMethodService.kt) — **3,662 行**
2. [`KanaKanjiEngine.kt`](../app/src/main/java/com/example/myasr/context/kanakanji/domain/KanaKanjiEngine.kt) — **3,528 行**
3. [`MainActivity.kt`](../app/src/main/java/com/example/myasr/MainActivity.kt) — **2,511 行**
4. [`futo_swipe_engine.cc`](../app/src/main/cpp/swipe/futo_swipe_engine.cc) — **2,256 行**
5. [`llm_reranker.cc`](../app/src/main/cpp/llm_reranker.cc) — **2,223 行**
6. [`LlmReranker.kt`](../app/src/main/java/com/example/myasr/context/reranking/infrastructure/LlmReranker.kt) — **1,974 行**
7. [`FlickKeyboardView.kt`](../app/src/main/java/com/example/myasr/context/ime/presentation/FlickKeyboardView.kt) — **1,900 行**
8. [`VoiceTouchInputArbitrator.kt`](../app/src/main/java/com/example/myasr/context/ime/domain/VoiceTouchInputArbitrator.kt) — **1,550 行**

#### 変更内容
1. **Gradle マルチモジュール化（ドメイン層の純粋 JVM 化）**
   - 現在の単一 `:app`（[`settings.gradle.kts`](../settings.gradle.kts)）から、すでに Konsist で純粋性が証明されている領域を段階的に切り出す：
     - `:core-shared`（`shared/domain`, `shared/event`, DMN エンジン基盤）
     - `:domain-speech`, `:domain-reranking`, `:domain-english`, `:domain-vocabulary`, `:domain-clipboard`
     - `:domain-kanakanji`（Android 依存をインターフェース反転して分離）
     - `:app`（Android Framework 統合・UI・JNI 配線のみ）
   - **効果**: ドメイン変更時の単体テストが Android ビルドや NDK を経由せず **1〜3 秒**で完了し、複数エージェントが別コンテキストをコンフリクトなく並列編集できる。
2. **ファイルサイズ上限の Konsist ガードレール化**
   - [`DddArchitectureKonsistTest.kt`](../app/src/test/java/com/example/myasr/ddd/DddArchitectureKonsistTest.kt) に「新規ファイルは 600〜800 行以内、既存 God File はベースライン行数以下（肥大化禁止・ラチェット方式）」のテストを追加する。
3. **ルートパッケージ直下の 5 クラス整理**
   - `VoiceInputMethodService.kt` を「ライフサイクル／InputConnection アダプタ」「音声セッション調停」「候補ストリップ連携」「サブタイプ同期」に責務分割し、エージェントが局所修正できる構造にする。

---

### 柱 3: 決定論的 Harness Engineering — 単一コマンド契約・静的解析・MCP

AI エージェントが最も失敗しやすいのは「何のコマンドで検証すべきか」「出力のどこが失敗か」が曖昧な時です。

#### 変更内容
1. **Unified Command Registry（`justfile` の導入）**
   - 全言語（Kotlin / C++ / Python / Alloy / ADB）の操作を `just` に集約し、エージェントが参照する唯一のコマンド契約とする：
     - `just check-fast` — 変更差分に対する高速 Lint + Konsist + 対象ドメイン単体テスト（目標 < 15 秒）
     - `just test-unit` — 全 JVM 単体テスト + 音声句読点評価 100% + Alloy 23 仕様検証
     - `just lint` — `ktlint` + `detekt` + `clang-format --dry-run` + `ruff` + YAML/Shell 構文チェック
     - `just eval-smoke` — PR 用軽量オフライン Eval（JSON 出力＋ベースライン比較）
     - `just deploy-verify` — [`deploy.sh`](../deploy.sh) のラップ（実機あり環境用）
2. **多言語 "Anti-Slop" 品質ゲートの追加**
   - **Kotlin**: `ktlint`（または `spotless`）＋ `detekt`（複雑度・未使用コード・危険パターン検知）を [`app/build.gradle.kts`](../app/build.gradle.kts) と pre-commit に組み込む。
   - **C++**: `.clang-format` / `.clang-tidy` を導入し、[`app/src/main/cpp/`](../app/src/main/cpp) のメモリ安全性・スタイルを機械保証。
   - **Python**: `pyproject.toml`（`ruff`, `pytest`, `mypy`）をルートに置き、[`tools/`](../tools) と [`eval/`](../eval) のスクリプト群をテスト対象に含める。
3. **Project-Local MCP Server（`.mcp.json`）**
   - エージェントがよく行う定型操作を、構造化 JSON を返すローカル MCP サーバー（軽量 Python/Node スクリプト）として公開する：
     - `jotinput_eval_status` — 最新 Eval ベースラインと差分照会
     - `jotinput_context_lookup` — `docs/manifest.yaml` と Bounded Context 定義から関連仕様・Alloy・DMN を即座に返す
     - `jotinput_device_probe` — 接続中 ADB デバイス（ARCVM / Pixel）の状態・最新 logcat 異常・`dumpsys window` 抽出を安全に返す

---

### 柱 4: 再現可能なサンドボックス環境（`.devcontainer` & Headless UI 検証）

クラウド上の自律エージェント（GitHub Actions / Remote Devbox / マルチエージェント並列ワーカー）が**人間のローカル PC（USB 接続 Pixel + ARCVM）なしでも 95% 以上の検証を完結できる**状態にします。

#### 変更内容
1. **`.devcontainer/devcontainer.json` の整備**
   - JDK 17、Android SDK 34、NDK `26.3.11579264`、CMake、Python 3.12、`just`、`gh`、`ruff` を固定バージョンで定義。
   - `postCreateCommand` で `./scripts/setup_git_hooks.sh` とテスト用辞書シンボリックリンク構築を自動実行。
2. **検証階層の 2 段分離（Hermetic Tier vs Hardware Tier）**
   - **Tier 1（Hermetic / クラウド完結）**: JVM 単体テスト、Konsist、Alloy、C++ ネイティブテスト、**Roborazzi / Paparazzi によるヘッドレス UI・IME レイアウトスナップショットテスト**。
   - **Tier 2（実機 / ARCVM 検証）**: 実マイク音声・実 IME ウィンドウインセット・実機レイテンシ計測。実機がないクラウド環境では Tier 1 の全証跡を PR に添付し、実機未検証である旨を構造化フラグで明示する契約にする（`AGENTS.md` の実機必須ルールとクラウドエージェント運用が衝突しないように明文化）。

---

### 柱 5: Spec-Driven Development & 構造化 Verification Report

エージェントが高速にコードを書ける時代、ボトルネックは「書く速度」から「**意図通りの検証・レビュー速度**」へ移ります。

#### 変更内容
1. **実行可能な Spec フォルダ（`specs/<feature-id>/`）**
   - 機能開発・UI 変更の起点となる PRD を単なる散文にせず、以下の構造化セクションを必須化：
     - `JTBD / CUJ`（ユーザー意図）
     - `Invariants`（対応する Alloy `.als` / DMN `DecisionTable` ファイルへのリンク）
     - `Acceptance Checks`（機械実行可能なテスト名・`just` コマンド・Eval しきい値）
     - `Non-Goals / Touch Boundaries`（エージェントが触ってはいけないファイル・コンテキスト）
2. **PR テンプレートの「Evidence Package（証跡パッケージ）」化**
   - [`.github/pull_request_template.md`](../.github/pull_request_template.md) をアップデートし、エージェントが自動生成できる機械検証証跡欄（実行コマンド・通過件数・Alloy 検証結果・Eval メトリクス差分・Konsist 結果・未検証項目の明示）を標準化する。
3. **PR レベルの自動 Eval 回帰ゲート**
   - [`android-ci.yml`](../.github/workflows/android-ci.yml) と [`eval-mozc-native.yml`](../.github/workflows/eval-mozc-native.yml) を連携し、PR に対して主要 KPI（音声句読点 F1、変換 Top-1 精度、SLM レイテンシ等）の **Before/After 差分テーブルを自動コメント**する。

---

### 柱 6: Agentic CI/CD・スキル体系拡充・Entropy 監査

エージェントによる開発速度が上がると、**ドキュメント陳腐化・未使用コード・設定ドリフト（エントロピー増大）** が急速に進行します。これを仕組みで抑え込みます。

#### 変更内容
1. **`.agents/skills/` の体系的拡充**
   - 現行 3 スキル（`myasr-debug`, `myasr-eval`, `jp-lexicon-weekly-release`）に加え、日常開発のワークフローをスキル化：
     - `ui-spec-to-dmn-alloy` — PRD/JTBD/CUJ 作成 → DMN 設計 → Alloy モデル検証 → 実装の一貫手順
     - `ddd-boundary-refactor` — Bounded Context 境界・Konsist ルール・`docs/ddd/` 同期を崩さず分割する手順
     - `ci-failure-triage` — CI 失敗ログの原因帰属 → ローカル再現テスト追加 → 修正の必須プロトコル
     - `pr-evidence-ship` — セルフレビュー、Verification Report 生成、PR 作成〜CI 監視〜マージ手順
2. **Agent-Ready な Issue テンプレート**
   - [`.github/ISSUE_TEMPLATE/`](../.github/ISSUE_TEMPLATE) に `agent_task.yml` を追加し、人間が「目的・対象コンテキスト・再現コマンド・完了条件」を書くだけで自律エージェントがそのまま着手・PR 作成できる入力契約を整える。
3. **週次 Entropy Auditor（GitHub Actions）**
   - 週次で自動実行し、以下をレポート（または自動修復 PR を起票）：
     - `docs/specs/`・`docs/manifest.yaml` のリンク切れや参照先クラス消滅
     - ファイルサイズ上限超過リストの推移
     - 未使用リソース（Android `res/`）や未テストの `DecisionModel` / `Judgement`
     - `tools/`・`eval/` の壊れたスクリプト

---

### 柱 7: Agentic Context Engineering（失敗から自己進化するループ）

現在のルールにある「CI が落ちたらローカルテストを追加する」という素晴らしい方針を、**コンテキスト資産（知識・スキル）の継続的改善ループ**へ拡張します。

```mermaid
flowchart TD
    T["タスク着手\nScoped AGENTS.md + manifest.yaml 読込"] --> I["実装・検証\njust check-fast / test-unit / eval-smoke"]
    I -->|"失敗 / CI エラー / レビュー指摘"| R["原因帰属 (Failure Attribution)\nコード問題か? コンテキスト不足か? ハーネス不足か?"]
    R --> F1["1. ローカル回帰テスト / Konsist / Alloy 追加"]
    R --> F2["2. 該当 Scoped AGENTS.md / Skill に\n3行以内の教訓を追記（重複・古い記述は剪定）"]
    F1 --> I
    F2 --> I
    I -->|"全ゲート通過"| P["Verification Report 付き PR 作成"]
```

- **原則**: 「エージェントが同じミスを 2 回したら、プロンプトで怒るのではなく **テスト・Lint・Scoped `AGENTS.md`・Skill のいずれかを 1 つ強化して、二度と起きない構造に変える**」。
- **剪定（Curation）ルール**: `AGENTS.md` や各 ADR は追記一辺倒にせず、コードや Konsist で機械強制できるようになったルールは**自然言語の指示から削除する**（コンテキストの肥大化を防ぐ）。

---

## 3. 推奨レポジトリ構成（Target Layout）

```text
jotinput/
├── AGENTS.md                         # 軽量ルーター（<=180行: 地図・絶対制約・just入口のみ）
├── GEMINI.md                         # AGENTS.md への薄いポインタ（重複排除）
├── CLAUDE.md                         # AGENTS.md への薄いポインタ（マルチエージェント互換）
├── justfile                          # 全言語・全検証の単一コマンド契約（Tool Registry）
├── .mcp.json                         # Project-local MCP サーバー定義（eval/context/adb）
├── pyproject.toml                    # tools/ & eval/ 用の ruff / pytest / mypy 設定
├── detekt.yml / .clang-format        # Kotlin / C++ の自動品質ゲート設定
├── .devcontainer/
│   └── devcontainer.json             # クラウドエージェント完全再現用 Hermetic 環境
├── .agents/
│   └── skills/
│       ├── myasr-debug/SKILL.md
│       ├── myasr-eval/SKILL.md
│       ├── jp-lexicon-weekly-release/SKILL.md
│       ├── ui-spec-to-dmn-alloy/SKILL.md      # [NEW]
│       ├── ddd-boundary-refactor/SKILL.md     # [NEW]
│       ├── ci-failure-triage/SKILL.md         # [NEW]
│       └── pr-evidence-ship/SKILL.md          # [NEW]
├── docs/
│   ├── manifest.yaml                 # [NEW] コンテキスト・タスク別の機械可読ドキュメント索引
│   ├── ddd/                          # 現行の DDD / DMN / Alloy 契約（維持）
│   ├── specs/                        # [NEW] Active な PRD・設計書・評価基準のみ
│   ├── adr/                          # [NEW] findings_and_decisions.md を分割した軽量 ADR 群
│   └── archive/                      # [NEW] 過去実験・調査ログ（エージェント探索対象外）
├── core-shared/                      # [NEW] 純粋 JVM: shared/domain, shared/event, DMN 基盤
├── domain-speech/                    # [NEW] 純粋 JVM + Scoped AGENTS.md
├── domain-reranking/                 # [NEW] 純粋 JVM + Scoped AGENTS.md
├── domain-kanakanji/                 # [NEW] 純粋 JVM + Scoped AGENTS.md
├── domain-english/                   # [NEW] 純粋 JVM + Scoped AGENTS.md
├── app/
│   ├── src/main/cpp/AGENTS.md        # [NEW] NDK / JNI / 16KB ELF 局所ルール
│   └── src/main/java/.../ime/AGENTS.md # [NEW] UI / IME / PRD 局所ルール
├── tools/
│   └── AGENTS.md                     # [NEW] 辞書ビルド・評価スクリプト規約
└── eval/
    ├── baselines/                    # [NEW] PR 回帰比較用の正規ベースライン JSON
    └── AGENTS.md                     # [NEW] 評価データセット規約
```

---

## 4. 段階的移行ロードマップ

一度に大規模リファクタを行うのではなく、**即効性が高くリスクの低い順（Phase 0 → 3）** に進めることを推奨します。

| Phase | 期間目安 | 主な施策 | 期待効果 |
| --- | --- | --- | --- |
| **Phase 0: Context 止血** | 1〜2 日 | ① `AGENTS.md` スリム化 & `GEMINI.md`/`CLAUDE.md` 統合<br>② `docs/` を `specs/`・`adr/`・`archive/` に仕分け＋`docs/manifest.yaml` 作成（320 KB の `findings_and_decisions.md` を常時読込から除外）<br>③ `justfile` 導入 | エージェントの初動トークン消費を大幅削減し、指示ドリフトと Context Rot を即座に解消。 |
| **Phase 1: Harness 強化** | 1〜2 週間 | ① 領域別 Scoped `AGENTS.md`（C++ / kanakanji / ime / tools）配置<br>② `ktlint` + `detekt` + `ruff` + `.clang-format` 導入<br>③ Konsist にファイルサイズ上限ラチェット追加<br>④ `.devcontainer` 整備 & 4 つの新スキル追加 | AI 生成コードの品質ばらつきを機械的にゼロ化し、クラウドエージェントがそのまま動く基盤を確立。 |
| **Phase 2: 構造の疎結合化** | 2〜4 週間 | ① `:core-shared` および純粋ドメインモジュールの Gradle 分離<br>② 上位 God File（`VoiceInputMethodService.kt`, `KanaKanjiEngine.kt`, `MainActivity.kt`）の段階的分割<br>③ Roborazzi/Paparazzi によるヘッドレス UI 検証導入 | ドメインテストが秒単位に高速化。複数エージェントの並列 PR 開発でコンフリクトが激減。 |
| **Phase 3: 自律運用ループ** | 継続運用 | ① Project-local MCP サーバー（`.mcp.json`）<br>② PR 毎の自動 Eval 差分コメント & Verification Report 必須化<br>③ 週次 Entropy Auditor（ドキュメント鮮度・デッドコード自動監査） | 人間は「仕様策定・最終意思決定」に集中し、実装・検証・保守をエージェントが自律循環する状態へ到達。 |

---

## 5. 最初に着手すべき 3 つの高 ROI アクション

もし今すぐ最初の一歩を踏み出すなら、以下の 3 点（すべて 1〜2 PR で完結し、破壊的変更なし）が最も投資対効果が高いです。

1. **コンテキストの軽量化と統合**: [`AGENTS.md`](../AGENTS.md) を 180 行以内のルーターに再編し、[`GEMINI.md`](../GEMINI.md) の重複を解消するとともに、320 KB の [`docs/findings_and_decisions.md`](findings_and_decisions.md) を `docs/manifest.yaml` 経由のオンデマンド参照へ切り替える。
2. **`justfile` と `pyproject.toml` / `detekt` の導入**: エージェントが迷わず叩ける単一コマンド契約（`just check-fast`, `just test-unit`, `just lint`, `just eval-smoke`）を整備する。
3. **Konsist にファイルサイズ・ラチェット規約を追加**: [`VoiceInputMethodService.kt`](../app/src/main/java/com/example/myasr/VoiceInputMethodService.kt)（3,662 行）や [`KanaKanjiEngine.kt`](../app/src/main/java/com/example/myasr/context/kanakanji/domain/KanaKanjiEngine.kt)（3,528 行）のこれ以上の肥大化を止め、今後の変更が自然と小粒度モジュールに分割される仕組みを先に入れる。
