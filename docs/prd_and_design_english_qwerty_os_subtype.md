# PRD & Detailed Design Document (DD): Android OS English QWERTY Subtype Recognition & Bidirectional Sync

> [!IMPORTANT]
> - **ステータス**: 設計策定・実装
> - **目的**: Android OS が JotInput の QWERTY レイアウトを正式な「英語言語・ASCII 入力可能なキーボード（`en_US` / `en-US`、`imeSubtypeMode="keyboard"`、`isAsciiCapable="true"`）」として認識できるようにし、日本語キーボード（`ja_JP` / `ja-JP`、`imeSubtypeMode="keyboard"`、`isAsciiCapable="false"`）と併せて OS 側の言語／IME 切替・パスワード欄自動対応・Android 設定からの Gboard 無効化（`mAsciiCapableEnabledImis` 要件充足）を可能にする。
> - **設計原則遵守**: [`docs/ui_design_and_simplicity_guidelines.md`](ui_design_and_simplicity_guidelines.md) 原則 0（PRD / JTBD / CUJ 事前策定・DMN / Alloy モデル検査）に準拠。

---

## Part 1: Product Requirements Document (PRD)

### 1. 背景と課題 (Background & Problem)

これまで [`app/src/main/res/xml/method.xml`](../app/src/main/res/xml/method.xml) は以下の 1 つのサブタイプのみを定義していた：

```xml
<subtype
    android:label="@string/ime_subtype_japanese"
    android:imeSubtypeLocale="ja_JP"
    android:imeSubtypeMode="voice" />
```

この構成には以下の 3 つの問題があった：

1. **Android OS が Gboard のオフ（無効化）を許可しない**:
   Android 設定の `InputMethodSettingValuesWrapper.updateAsciiCapableEnabledImis()` および `isAlwaysCheckedIme()` は、「有効化された IME のうち `imeSubtypeMode="keyboard"` かつ `isAsciiCapable="true"` のサブタイプを持つ IME」をカウントして `mAsciiCapableEnabledImis` を構築する。従来の JotInput は `imeSubtypeMode="voice"` かつ `isAsciiCapable` 未設定（既定 `false`）だったため、`mAsciiCapableEnabledImis` に含まれず、Gboard が最後の ASCII 対応キーボードとしてロック（トグル無効化）され、設定からオフにできなかった。
2. **Android OS が JotInput の QWERTY を英語キーボードとして認識できない**:
   `en_US`（`en-US`）かつ `KeyboardLayoutSet=qwerty` の `<subtype>` が存在しなかったため、OS の言語切替・物理キーボードレイアウト紐付け・パスワード欄／`IME_FLAG_FORCE_ASCII` 欄で英語 QWERTY キーボードとして選択・起動できなかった。
3. **OS サブタイプ状態とアプリ内部 `KeyboardMode`（`KANA` / `QWERTY`）の乖離**:
   `VoiceInputMethodService` が `onCurrentInputMethodSubtypeChanged` を実装しておらず、`FlickKeyboardView.syncPreferences()` が設定変更や `onStartInputView` のたびに永続化済み `KEY_LAST_KEYBOARD_MODE` で `currentMode` を上書きしていたため、OS 側言語切替・パスワード欄・キー内 `あa` 切替が競合するリスクがあった。

---

### 2. Jobs to be Done (JTBD)

| ID | 状況 (When) | ユーザーの要望 (I want to) | 期待成果 (So I can) |
| :--- | :--- | :--- | :--- |
| **JTBD-1** | Android 端末で JotInput を有効化し、Gboard を無効化（オフ）したいとき | Android OS に JotInput の QWERTY レイアウトを英語の ASCII 対応キーボードとして認識してほしい | Android 設定のオンスクリーンキーボード管理から Gboard を安全にオフにし、JotInput のみで運用できる。 |
| **JTBD-2** | OS のキーボード／言語切替（IME スイッチャー、`Ctrl+Space`）やパスワード欄／ASCII 強制入力欄を使うとき | 日本語サブタイプでは日本語フリック（`KANA`）、英語サブタイプやパスワード欄では英語 `QWERTY` を自動で開いてほしい | アプリや入力欄を移動するたびに手動で `あa` を押し直さず、またパスワード入力後も元の設定が壊れない。 |
| **JTBD-3** | キーボード上の `あa` キーで日本語フリックと英語 QWERTY を切り替えたとき | OS が保持する現在サブタイプも同期しつつ、単一サブタイプのみ有効な OS 環境でもスムーズに切り替わってほしい | OS 側の現在言語表示とキー配列が常に一致し、OS 側で `en_US` のみ有効な環境でも日本語入力へ戻れる。 |

---

### 3. Critical User Journeys (CUJ)

#### CUJ-1: JotInput 有効化と Gboard の無効化
1. ユーザーが Android 設定 $\to$ システム $\to$ キーボード $\to$ オンスクリーン キーボード で JotInput を有効化する。
2. JotInput の `method.xml` は `ja_JP`（`mode="keyboard"`, `isAsciiCapable="false"`）と `en_US`（`mode="keyboard"`, `isAsciiCapable="true"`）を宣言しているため、AOSP の `getImplicitlyApplicableSubtypesLocked()` により日本語環境でも `en_US`（ASCII 対応）が暗黙的に有効化され、英語環境でも `en_US` が有効化される。
3. 結果として Android 設定の `mAsciiCapableEnabledImis` に JotInput が登録され、Gboard のスイッチがロック解除されてオフにできるようになる。

#### CUJ-2: OS 言語／サブタイプ切替（`JotInput (日本語)` $\leftrightarrow$ `JotInput (English (QWERTY))`）
1. ユーザーが OS の IME スイッチャーやハードウェアショートカット等で `English (QWERTY)` サブタイプを選択する。
2. Android が `VoiceInputMethodService.onCurrentInputMethodSubtypeChanged(newSubtype)` を呼び出す。
3. `ImeOsSubtypeChangePolicy` が `ENGLISH_QWERTY` への遷移と判定し、変換中の未確定テキストを確定／クリーンアップした上で `FlickKeyboardView.setMode(QWERTY, persist = true, notifyListener = false)` を呼ぶ（逆向きに `switchInputMethod` を再送しないためピンポンループが発生しない）。

#### CUJ-3: キーボード内 `あa` キーによる切替と OS サブタイプ同期
1. ユーザーがキーボード左下の `あa` キーをタップし、`KANA` $\leftrightarrow$ `QWERTY` を切り替える。
2. `FlickKeyboardView` が `onModeChanged(mode)` を通知し、`VoiceInputMethodService` が変換中クリーンアップを実行した上で `ImeModeToOsSubtypeSyncPolicy` を評価する。
3. 両方のサブタイプが OS で有効かつ現在 OS サブタイプと異なる場合、`switchInputMethod(imeId, targetSubtype)`（API 28+。API 26–27 は `setInputMethodAndSubtype`）を呼び出して OS のサブタイプ表示も一致させる。
4. `?123`（`QWERTY_SYMBOLS` / `NUMBER`）は一時的な記号／数字オーバーレイであるため、OS サブタイプ切替（`switchInputMethod`）を一切発火しない。

#### CUJ-4: パスワード欄・`IME_FLAG_FORCE_ASCII` 欄へのフォーカス
1. ユーザーがパスワード入力欄や `IME_FLAG_FORCE_ASCII` 指定のある欄にフォーカスする。
2. `ImeInitialModeResolutionPolicy` の最優先ルール `INIT_MODE_R1` により、`QWERTY` が選択される（`persistMode = false` によりユーザーの通常入力モード設定は上書きされない）。
3. 次の通常テキスト欄に戻ると、OS サブタイプまたは保存済みモードに応じて日本語フリックへ戻る。

#### CUJ-5: 単一サブタイプ有効環境（例: `en_US` のみ有効）での `あa` 切替保持
1. OS 上で `en_US` のみが有効化されている端末で、ユーザーが `あa` を押して `KANA` に切り替える。
2. `ImeModeToOsSubtypeSyncPolicy`（`SYNC_OS_R3`）は無効な `ja_JP` への `switchInputMethod` を抑止し、`KeyboardHeightManager` が `KANA` を永続化する。
3. 次の `onStartInputView` では `bothSubtypesEnabledInOs == false && !osSubtypeChangedSinceLastStart && hasSavedMode` のため `INIT_MODE_R6` / `INIT_MODE_DEFAULT` が働き、OS 側の `en_US` に引き戻されず `KANA` が維持される。

---

## Part 2: 詳細設計 (Detailed Design)

### 1. IME メタデータ (`app/src/main/res/xml/method.xml` & `strings.xml`)

| 属性 | 日本語サブタイプ (`JAPANESE_KANA`) | 英語サブタイプ (`ENGLISH_QWERTY`) |
|---|---|---|
| `android:label` | `@string/ime_subtype_japanese` (`日本語`) | `@string/ime_subtype_english_qwerty` (`English (QWERTY)`) |
| `android:subtypeId` | `0x4a4f5401` | `0x4a4f5402` |
| `android:imeSubtypeLocale` | `ja_JP` | `en_US` |
| `android:languageTag` | `ja-JP` | `en-US` |
| `android:imeSubtypeMode` | `keyboard` | `keyboard` |
| `android:imeSubtypeExtraValue` | `KeyboardLayoutSet=flick` | `KeyboardLayoutSet=qwerty,AsciiCapable` |
| `android:isAsciiCapable` | `false` | `true` |
| `android:physicalKeyboardHintLanguageTag` | — | `en-US` (`tools:targetApi="34"`) |
| `android:physicalKeyboardHintLayoutType` | — | `qwerty` (`tools:targetApi="34"`) |

- `ja_JP` の `isAsciiCapable="false"` により、AOSP `getImplicitlyApplicableSubtypesLocked()` がシステム言語 `ja-JP` 環境でも ASCII 対応の `en_US` サブタイプを自動有効化する。
- `en_US` の `imeSubtypeMode="keyboard"` + `isAsciiCapable="true"` により、Android Settings の `mAsciiCapableEnabledImis` 要件を満たし、Gboard のトグル無効化が可能になる。

### 2. 純粋ドメイン DMN 決定モデル (`ImeSubtypeDecisionModel`)

パッケージ `com.example.myasr.context.ime.domain`（`android.*` / `.presentation.` / `.infrastructure.` への依存ゼロ）に 3 つの `DecisionTable`（全て `HitPolicy.FIRST`）を定義する：

1. **`ImeInitialModeResolutionPolicy`**:
   `onStartInputView(info, restarting)` 時に初期 `ImeKeyboardMode` と永続化有無 (`persistMode`) を裁定する。
2. **`ImeOsSubtypeChangePolicy`**:
   `onCurrentInputMethodSubtypeChanged(newSubtype)` 時にモード切替要否 (`shouldSwitchMode`)、遷移先モード (`targetMode`)、永続化有無 (`persistMode`) を裁定する。
3. **`ImeModeToOsSubtypeSyncPolicy`**:
   ユーザー操作（`あa` 等）による `onModeChanged(mode)` 時に OS への `switchInputMethod` 同期要否 (`shouldSyncOsSubtype`) とターゲットサブタイプ (`targetSubtype`) を裁定する。

### 3. Alloy 6 形式検証 (`app/src/test/resources/alloy/ime_os_subtype_sync.als`)

以下を SAT4J により全網羅検査する：
- 全 3 決定表の全域性（Totality）
- `isAsciiForcedField = True` 時は起動時・サブタイプ変更通知時ともに常に `QWERTY` を返し、保存設定を汚染しないこと
- `あa` $\to$ `switchInputMethod` $\to$ `onCurrentInputMethodSubtypeChanged` エコーによるピンポンループが発生しないこと（`NoPingPongLoopOnOsSubtypeSync`）
- `?123`（`QWERTY_SYMBOLS` / `NUMBER`）オーバーレイ切替が OS サブタイプ同期を発火しないこと
- OS 上で無効なサブタイプへ `switchInputMethod` を行わないこと
- 単一サブタイプ有効環境でユーザーの保存モードを尊重すること、および両サブタイプ有効環境で OS サブタイプが権威を持つこと
- マニフェスト契約が Android OS の英語 ASCII キーボード要件（`en_US` + `keyboard` + `isAsciiCapable=True`）を満たすこと
