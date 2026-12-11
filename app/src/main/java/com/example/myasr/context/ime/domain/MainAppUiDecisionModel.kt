package com.example.myasr.context.ime.domain

import com.example.myasr.context.reranking.domain.RerankEngineType
import com.example.myasr.shared.domain.dmn.DecisionTable
import com.example.myasr.shared.domain.dmn.DecisionTrace
import com.example.myasr.shared.domain.dmn.HitPolicy
import com.example.myasr.shared.domain.dmn.decisionTable

/**
 * BC-7 (IME Session & Main App UI) におけるメイン画面状態決定のための
 * 純粋ドメイン DMN DecisionModel。
 */
object MainAppUiDecisionModel {

    enum class StatusTone {
        SUCCESS,
        INFO,
        WARNING,
        NEUTRAL
    }

    enum class HeroActionKind {
        ENABLE_IME,
        SELECT_IME,
        DOWNLOAD_JA_ASR,
        DOWNLOADING_DICTS,
        DOWNLOAD_DICTS,
        UPDATE_DICTS,
        READY
    }

    data class HomeHeroInput(
        val imeEnabled: Boolean,
        val imeSelected: Boolean,
        val japaneseAsrReady: Boolean,
        val totalDictWords: Int,
        val outdatedDictCount: Int,
        val isDictDownloading: Boolean = false
    )

    data class HomeHeroDecision(
        val actionKind: HeroActionKind,
        val badgeText: String,
        val title: String,
        val description: String,
        val ctaLabel: String?,
        val tone: StatusTone
    )

    val homeHeroDecisionTable: DecisionTable<HomeHeroInput, HomeHeroDecision> =
        decisionTable(
            name = "HomeHeroActionDecisionTable",
            hitPolicy = HitPolicy.FIRST
        ) {
            rule(id = "HERO_R1", description = "Step 1: Enable JotInput IME in Android Settings") {
                `when` { !it.imeEnabled }
                thenValue(
                    HomeHeroDecision(
                        actionKind = HeroActionKind.ENABLE_IME,
                        badgeText = "Step 1 / 2",
                        title = "キーボードを有効にする",
                        description = "まずAndroidの設定で「JotInput」をオンにしてください。",
                        ctaLabel = "キーボード設定を開く",
                        tone = StatusTone.WARNING
                    )
                )
            }
            rule(id = "HERO_R2", description = "Step 2: Switch active input method to JotInput") {
                `when` { it.imeEnabled && !it.imeSelected }
                thenValue(
                    HomeHeroDecision(
                        actionKind = HeroActionKind.SELECT_IME,
                        badgeText = "Step 2 / 2",
                        title = "入力方法を JotInput に切替",
                        description = "有効化されました。使用するキーボードとして選択してください。",
                        ctaLabel = "入力方法を切り替える",
                        tone = StatusTone.INFO
                    )
                )
            }
            rule(id = "HERO_R3", description = "Download Japanese ReazonSpeech ASR model") {
                `when` { !it.japaneseAsrReady }
                thenValue(
                    HomeHeroDecision(
                        actionKind = HeroActionKind.DOWNLOAD_JA_ASR,
                        badgeText = "音声モデル未取得",
                        title = "音声認識モデルを取得 (~160MB)",
                        description = "完全オフラインの日本語音声入力を有効にするためモデルを取得してください。",
                        ctaLabel = "音声モデルを取得",
                        tone = StatusTone.WARNING
                    )
                )
            }
            rule(id = "HERO_R4_DOWNLOADING", description = "Dictionaries are currently downloading in background") {
                `when` { (it.totalDictWords <= 0 || it.outdatedDictCount > 0) && it.isDictDownloading }
                thenValue(
                    HomeHeroDecision(
                        actionKind = HeroActionKind.DOWNLOADING_DICTS,
                        badgeText = "辞書取得中",
                        title = "変換辞書を取得中...",
                        description = "バックグラウンドで拡張辞書をダウンロード・構築しています。",
                        ctaLabel = "辞書を取得中...",
                        tone = StatusTone.INFO
                    )
                )
            }
            rule(id = "HERO_R4", description = "Download recommended Japanese dictionaries") {
                `when` { it.totalDictWords <= 0 }
                thenValue(
                    HomeHeroDecision(
                        actionKind = HeroActionKind.DOWNLOAD_DICTS,
                        badgeText = "辞書未取得",
                        title = "推奨変換辞書を取得",
                        description = "SudachiDict・Wikipedia等の拡張辞書を導入すると変換精度が大幅に向上します。",
                        ctaLabel = "推奨辞書を一括取得",
                        tone = StatusTone.INFO
                    )
                )
            }
            rule(id = "HERO_R5", description = "Update outdated dictionaries") {
                `when` { it.outdatedDictCount > 0 }
                then { input ->
                    HomeHeroDecision(
                        actionKind = HeroActionKind.UPDATE_DICTS,
                        badgeText = "更新あり (${input.outdatedDictCount}件)",
                        title = "新しい辞書データがあります",
                        description = "${input.outdatedDictCount}件の拡張辞書に最新版が公開されています。",
                        ctaLabel = "今すぐアップデート",
                        tone = StatusTone.WARNING
                    )
                }
            }
            defaultValue(
                id = "HERO_READY",
                description = "All prerequisites met; ready for voice and touch input",
                value = HomeHeroDecision(
                    actionKind = HeroActionKind.READY,
                    badgeText = "準備完了",
                    title = "すぐに入力できます",
                    description = "下のテスト欄をタップして、音声入力やフリック・スワイプをお試しください。",
                    ctaLabel = null,
                    tone = StatusTone.SUCCESS
                )
            )
        }

    fun evaluateHomeHero(input: HomeHeroInput): HomeHeroDecision =
        homeHeroDecisionTable.evaluate(input)

    fun evaluateHomeHeroWithTrace(input: HomeHeroInput): DecisionTrace<HomeHeroDecision> =
        homeHeroDecisionTable.evaluateWithTrace(input)

    // ------------------------------------------------------------------------

    data class ProvisioningBannerInput(
        val hasActiveTask: Boolean,
        val queuedCount: Int,
        val progress: Int,
        val statusText: String
    )

    data class ProvisioningBannerDecision(
        val isVisible: Boolean,
        val title: String,
        val progress: Int,
        val isIndeterminate: Boolean
    )

    val provisioningBannerDecisionTable: DecisionTable<ProvisioningBannerInput, ProvisioningBannerDecision> =
        decisionTable(
            name = "ProvisioningBannerDecisionTable",
            hitPolicy = HitPolicy.FIRST
        ) {
            rule(id = "PROV_R1", description = "Show progress when task is actively running (indeterminate at 0%)") {
                `when` { it.hasActiveTask }
                then { input ->
                    val suffix = if (input.queuedCount > 0) " (待機中: ${input.queuedCount}件)" else ""
                    val clamped = input.progress.coerceIn(0, 100)
                    ProvisioningBannerDecision(
                        isVisible = true,
                        title = input.statusText.ifBlank { "バックグラウンドで準備中..." } + suffix,
                        progress = clamped,
                        isIndeterminate = clamped <= 0
                    )
                }
            }
            rule(id = "PROV_R2", description = "Show indeterminate progress when tasks are queued") {
                `when` { it.queuedCount > 0 }
                then { input ->
                    ProvisioningBannerDecision(
                        isVisible = true,
                        title = "ダウンロード待機中 (${input.queuedCount}件)...",
                        progress = 0,
                        isIndeterminate = true
                    )
                }
            }
            defaultValue(
                id = "PROV_IDLE",
                description = "Hide global banner when no provisioning tasks are active or queued",
                value = ProvisioningBannerDecision(
                    isVisible = false,
                    title = "",
                    progress = 0,
                    isIndeterminate = false
                )
            )
        }

    fun evaluateProvisioningBanner(input: ProvisioningBannerInput): ProvisioningBannerDecision =
        provisioningBannerDecisionTable.evaluate(input)

    // ------------------------------------------------------------------------

    enum class AiRuntimeState {
        READY,
        INITIALIZING,
        IDLE_OR_ERROR
    }

    data class AiEngineStatusInput(
        val slmEnabled: Boolean,
        val engineType: RerankEngineType,
        val runtimeState: AiRuntimeState,
        val modelInstalled: Boolean,
        val isDownloading: Boolean = false
    )

    data class AiEngineStatusDecision(
        val showEngineSelector: Boolean,
        val badgeText: String,
        val descriptionText: String,
        val tone: StatusTone,
        val showDownloadCta: Boolean = false
    )

    val aiEngineStatusDecisionTable: DecisionTable<AiEngineStatusInput, AiEngineStatusDecision> =
        decisionTable(
            name = "AiEngineStatusDecisionTable",
            hitPolicy = HitPolicy.FIRST
        ) {
            rule(id = "AI_R1", description = "AI engine disabled or NONE") {
                `when` { !it.slmEnabled || it.engineType == RerankEngineType.NONE }
                thenValue(
                    AiEngineStatusDecision(
                        showEngineSelector = false,
                        badgeText = "オフ",
                        descriptionText = "AI 変換エンジンは無効です (Mozc辞書・Viterbiのみ使用)",
                        tone = StatusTone.NEUTRAL,
                        showDownloadCta = false
                    )
                )
            }
            rule(id = "AI_R2", description = "Selected AI engine is ready") {
                `when` { it.runtimeState == AiRuntimeState.READY }
                then { input ->
                    val label = input.engineType.badgeLabel
                    val full = input.engineType.displayName
                    AiEngineStatusDecision(
                        showEngineSelector = true,
                        badgeText = "$label (Ready)",
                        descriptionText = "$full 稼働中 (文脈補正・かな漢字変換)",
                        tone = StatusTone.SUCCESS,
                        showDownloadCta = false
                    )
                }
            }
            rule(id = "AI_R3", description = "Selected AI engine is initializing") {
                `when` { it.runtimeState == AiRuntimeState.INITIALIZING }
                then { input ->
                    val full = input.engineType.displayName
                    AiEngineStatusDecision(
                        showEngineSelector = true,
                        badgeText = "読込中...",
                        descriptionText = "$full モデルをメモリにロードしています...",
                        tone = StatusTone.INFO,
                        showDownloadCta = false
                    )
                }
            }
            rule(id = "AI_DOWNLOADING", description = "Selected AI engine is currently downloading") {
                `when` { it.isDownloading }
                then { input ->
                    val full = input.engineType.displayName
                    AiEngineStatusDecision(
                        showEngineSelector = true,
                        badgeText = "取得中...",
                        descriptionText = "$full をバックグラウンドでダウンロードしています...",
                        tone = StatusTone.INFO,
                        showDownloadCta = false
                    )
                }
            }
            rule(id = "AI_R4", description = "Selected AI engine installed on disk and idle") {
                `when` { it.modelInstalled }
                then { input ->
                    val full = input.engineType.displayName
                    AiEngineStatusDecision(
                        showEngineSelector = true,
                        badgeText = "待機中",
                        descriptionText = "$full 検出済み。選択で初期化します",
                        tone = StatusTone.NEUTRAL,
                        showDownloadCta = false
                    )
                }
            }
            defaultValue(
                id = "AI_MISSING",
                description = "Selected AI model file is not installed",
                value = AiEngineStatusDecision(
                    showEngineSelector = true,
                    badgeText = "未導入",
                    descriptionText = "モデルファイルが端末に未配置です（ダウンロードして有効化できます）",
                    tone = StatusTone.WARNING,
                    showDownloadCta = true
                )
            )
        }

    fun evaluateAiEngineStatus(input: AiEngineStatusInput): AiEngineStatusDecision =
        aiEngineStatusDecisionTable.evaluate(input)

    // ------------------------------------------------------------------------

    data class SlmDownloadPromptInput(
        val isUserSelection: Boolean,
        val slmEnabled: Boolean,
        val selectedEngine: RerankEngineType,
        val modelInstalled: Boolean,
        val isDownloading: Boolean
    )

    data class SlmDownloadPromptDecision(
        val shouldPromptDownload: Boolean,
        val targetEngine: RerankEngineType?,
        val reason: String
    )

    val slmDownloadPromptDecisionTable: DecisionTable<SlmDownloadPromptInput, SlmDownloadPromptDecision> =
        decisionTable(
            name = "SlmDownloadPromptDecisionTable",
            hitPolicy = HitPolicy.FIRST
        ) {
            rule(id = "SLM_PROMPT_R1", description = "Do not prompt on programmatic/initial UI sync") {
                `when` { !it.isUserSelection }
                thenValue(
                    SlmDownloadPromptDecision(
                        shouldPromptDownload = false,
                        targetEngine = null,
                        reason = "not_user_selection"
                    )
                )
            }
            rule(id = "SLM_PROMPT_R2", description = "Do not prompt when SLM is disabled or NONE") {
                `when` { !it.slmEnabled || it.selectedEngine == RerankEngineType.NONE }
                thenValue(
                    SlmDownloadPromptDecision(
                        shouldPromptDownload = false,
                        targetEngine = null,
                        reason = "slm_disabled"
                    )
                )
            }
            rule(id = "SLM_PROMPT_R3", description = "Do not prompt when selected model is already installed") {
                `when` { it.modelInstalled }
                thenValue(
                    SlmDownloadPromptDecision(
                        shouldPromptDownload = false,
                        targetEngine = null,
                        reason = "already_installed"
                    )
                )
            }
            rule(id = "SLM_PROMPT_R4", description = "Do not prompt when selected model is already downloading") {
                `when` { it.isDownloading }
                thenValue(
                    SlmDownloadPromptDecision(
                        shouldPromptDownload = false,
                        targetEngine = null,
                        reason = "already_downloading"
                    )
                )
            }
            defaultValue(
                id = "SLM_PROMPT_ASK",
                description = "Prompt user to download missing SLM model on selection",
                value = SlmDownloadPromptDecision(
                    shouldPromptDownload = true,
                    targetEngine = null,
                    reason = "prompt_missing_model_download"
                )
            )
        }

    fun evaluateSlmDownloadPrompt(input: SlmDownloadPromptInput): SlmDownloadPromptDecision {
        val raw = slmDownloadPromptDecisionTable.evaluate(input)
        return if (raw.shouldPromptDownload) {
            raw.copy(targetEngine = input.selectedEngine)
        } else {
            raw
        }
    }

    fun evaluateSlmDownloadPromptWithTrace(input: SlmDownloadPromptInput): DecisionTrace<SlmDownloadPromptDecision> {
        val trace = slmDownloadPromptDecisionTable.evaluateWithTrace(input)
        return if (trace.result.shouldPromptDownload) {
            trace.copy(result = trace.result.copy(targetEngine = input.selectedEngine))
        } else {
            trace
        }
    }

    // ------------------------------------------------------------------------

    data class RerankEngineSelectionInput(
        val rerankEnabled: Boolean,
        val currentEngine: RerankEngineType?
    )

    data class RerankEngineSelectionDecision(
        val effectiveRerankEnabled: Boolean,
        val selectedEngine: RerankEngineType,
        val shouldInitializeModel: Boolean,
        val reason: String
    )

    val rerankEngineSelectionDecisionTable: DecisionTable<RerankEngineSelectionInput, RerankEngineSelectionDecision> =
        decisionTable(
            name = "RerankEngineSelectionDecisionTable",
            hitPolicy = HitPolicy.FIRST
        ) {
            rule(id = "RERANK_SEL_R1", description = "Disable rerank engine when switch is turned off") {
                `when` { !it.rerankEnabled }
                thenValue(
                    RerankEngineSelectionDecision(
                        effectiveRerankEnabled = false,
                        selectedEngine = RerankEngineType.NONE,
                        shouldInitializeModel = false,
                        reason = "rerank_disabled"
                    )
                )
            }
            rule(id = "RERANK_SEL_R2", description = "Keep Qwen3.5 2B model when rerank is enabled and 2B was active") {
                `when` { it.currentEngine == RerankEngineType.LOCAL_SLM_3_5_2B }
                thenValue(
                    RerankEngineSelectionDecision(
                        effectiveRerankEnabled = true,
                        selectedEngine = RerankEngineType.LOCAL_SLM_3_5_2B,
                        shouldInitializeModel = true,
                        reason = "keep_3_5_2b"
                    )
                )
            }
            rule(id = "RERANK_SEL_R3", description = "Keep Qwen3.5 0.8B model when rerank is enabled and 0.8B was active") {
                `when` { it.currentEngine == RerankEngineType.LOCAL_SLM_3_5_0_8B }
                thenValue(
                    RerankEngineSelectionDecision(
                        effectiveRerankEnabled = true,
                        selectedEngine = RerankEngineType.LOCAL_SLM_3_5_0_8B,
                        shouldInitializeModel = true,
                        reason = "keep_3_5_0_8b"
                    )
                )
            }
            defaultValue(
                id = "RERANK_SEL_DEFAULT",
                description = "Default to Qwen3.5 0.8B model when rerank is enabled without a valid active model (invariant: enabled rerank requires a selected model)",
                value = RerankEngineSelectionDecision(
                    effectiveRerankEnabled = true,
                    selectedEngine = RerankEngineType.LOCAL_SLM_3_5_0_8B,
                    shouldInitializeModel = true,
                    reason = "default_to_3_5_0_8b_when_enabled"
                )
            )
        }

    fun evaluateRerankEngineSelection(input: RerankEngineSelectionInput): RerankEngineSelectionDecision =
        rerankEngineSelectionDecisionTable.evaluate(input)

    fun evaluateRerankEngineSelectionWithTrace(input: RerankEngineSelectionInput): DecisionTrace<RerankEngineSelectionDecision> =
        rerankEngineSelectionDecisionTable.evaluateWithTrace(input)

    enum class NavigationVisibility {
        VISIBLE,
        GONE
    }

    data class BottomNavVisibilityInput(
        val isImeVisible: Boolean
    )

    data class BottomNavVisibilityDecision(
        val visibility: NavigationVisibility,
        val reason: String
    )

    val bottomNavVisibilityDecisionTable: DecisionTable<BottomNavVisibilityInput, BottomNavVisibilityDecision> =
        decisionTable(
            name = "BottomNavVisibilityDecisionTable",
            hitPolicy = HitPolicy.FIRST
        ) {
            rule(id = "NAV_VIS_R1", description = "Hide bottom navigation bar when IME is visible to prevent upward scroll displacement and eliminate whitespace") {
                `when` { it.isImeVisible }
                thenValue(
                    BottomNavVisibilityDecision(
                        visibility = NavigationVisibility.GONE,
                        reason = "hide_on_ime_visible"
                    )
                )
            }
            defaultValue(
                id = "NAV_VIS_DEFAULT",
                description = "Show bottom navigation bar when IME is hidden",
                value = BottomNavVisibilityDecision(
                    visibility = NavigationVisibility.VISIBLE,
                    reason = "show_on_ime_hidden"
                )
            )
        }

    fun evaluateBottomNavVisibility(input: BottomNavVisibilityInput): BottomNavVisibilityDecision =
        bottomNavVisibilityDecisionTable.evaluate(input)

    fun evaluateBottomNavVisibilityWithTrace(input: BottomNavVisibilityInput): DecisionTrace<BottomNavVisibilityDecision> =
        bottomNavVisibilityDecisionTable.evaluateWithTrace(input)

    // ------------------------------------------------------------------------

    data class BulkDictionaryUiInput(
        val isDictTaskActive: Boolean,
        val isDictTaskQueued: Boolean,
        val progressPercent: Int,
        val statusText: String,
        val totalWords: Int,
        val totalWordsFormatted: String,
        val outdatedCount: Int,
        val missingPrebuiltCount: Int = 0,
        val availablePrebuiltCount: Int = 7
    )

    data class BulkDictionaryUiDecision(
        val badgeText: String,
        val tone: StatusTone,
        val buttonLabel: String,
        val buttonEnabled: Boolean,
        val showProgress: Boolean,
        val isProgressIndeterminate: Boolean,
        val progressPercent: Int,
        val statusMessage: String
    )

    val bulkDictionaryDownloadUiDecisionTable: DecisionTable<BulkDictionaryUiInput, BulkDictionaryUiDecision> =
        decisionTable(
            name = "BulkDictionaryDownloadUiDecisionTable",
            hitPolicy = HitPolicy.FIRST
        ) {
            rule(id = "BULK_DICT_ACTIVE", description = "Show clear in-progress label, disabled button, and progress bar while downloading prebuilt dictionaries") {
                `when` { it.isDictTaskActive }
                then { input ->
                    val clamped = input.progressPercent.coerceIn(0, 100)
                    BulkDictionaryUiDecision(
                        badgeText = if (clamped > 0) "取得中 ${clamped}%" else "取得中...",
                        tone = StatusTone.INFO,
                        buttonLabel = if (clamped > 0) "辞書を取得中... (${clamped}%)" else "辞書を取得中...",
                        buttonEnabled = false,
                        showProgress = true,
                        isProgressIndeterminate = clamped <= 0,
                        progressPercent = clamped,
                        statusMessage = input.statusText.ifBlank { "ビルド済み辞書を取得中..." }
                    )
                }
            }
            rule(id = "BULK_DICT_QUEUED", description = "Show queued waiting label and indeterminate progress when queued behind another task") {
                `when` { it.isDictTaskQueued }
                thenValue(
                    BulkDictionaryUiDecision(
                        badgeText = "取得待機中",
                        tone = StatusTone.INFO,
                        buttonLabel = "辞書取得を待機中...",
                        buttonEnabled = false,
                        showProgress = true,
                        isProgressIndeterminate = true,
                        progressPercent = 0,
                        statusMessage = "待機中 (他の処理の完了後に開始)..."
                    )
                )
            }
            rule(id = "BULK_DICT_NO_PREBUILT", description = "Disable bulk action when no prebuilt dictionary releases are published yet") {
                `when` { it.availablePrebuiltCount <= 0 }
                then { input ->
                    BulkDictionaryUiDecision(
                        badgeText = if (input.totalWords > 0) "辞書: ${input.totalWordsFormatted} 語" else "配信準備中",
                        tone = StatusTone.NEUTRAL,
                        buttonLabel = "ビルド済み辞書は配信準備中です",
                        buttonEnabled = false,
                        showProgress = false,
                        isProgressIndeterminate = false,
                        progressPercent = 0,
                        statusMessage = ""
                    )
                }
            }
            rule(id = "BULK_DICT_OUTDATED", description = "Show warning badge and bulk update CTA when published prebuilt updates exist") {
                `when` { it.outdatedCount > 0 }
                then { input ->
                    val label = if (input.missingPrebuiltCount > 0) {
                        "ビルド済み辞書を一括更新・導入 (${input.outdatedCount + input.missingPrebuiltCount}件)"
                    } else {
                        "更新があるビルド済み辞書を一括更新 (${input.outdatedCount}件)"
                    }
                    BulkDictionaryUiDecision(
                        badgeText = "更新あり: ${input.outdatedCount}件",
                        tone = StatusTone.WARNING,
                        buttonLabel = label,
                        buttonEnabled = true,
                        showProgress = false,
                        isProgressIndeterminate = false,
                        progressPercent = 0,
                        statusMessage = ""
                    )
                }
            }
            rule(id = "BULK_DICT_PARTIAL_MISSING", description = "Allow installing remaining unpublished/missing prebuilt dictionaries when partially installed") {
                `when` { it.totalWords > 0 && it.missingPrebuiltCount > 0 }
                then { input ->
                    BulkDictionaryUiDecision(
                        badgeText = "辞書: ${input.totalWordsFormatted} 語",
                        tone = StatusTone.SUCCESS,
                        buttonLabel = "未導入のビルド済み辞書を一括取得 (${input.missingPrebuiltCount}件)",
                        buttonEnabled = true,
                        showProgress = false,
                        isProgressIndeterminate = false,
                        progressPercent = 0,
                        statusMessage = ""
                    )
                }
            }
            rule(id = "BULK_DICT_UP_TO_DATE", description = "Option 1: disable bulk button once all available prebuilt dictionaries are installed and up to date") {
                `when` { it.totalWords > 0 }
                then { input ->
                    BulkDictionaryUiDecision(
                        badgeText = "すべて最新 (${input.totalWordsFormatted} 語)",
                        tone = StatusTone.SUCCESS,
                        buttonLabel = "ビルド済み辞書はすべて最新です",
                        buttonEnabled = false,
                        showProgress = false,
                        isProgressIndeterminate = false,
                        progressPercent = 0,
                        statusMessage = ""
                    )
                }
            }
            defaultValue(
                id = "BULK_DICT_NOT_INSTALLED",
                description = "Show initial prebuilt download CTA when no dictionaries are installed yet",
                value = BulkDictionaryUiDecision(
                    badgeText = "辞書: 未取得",
                    tone = StatusTone.NEUTRAL,
                    buttonLabel = "ビルド済み辞書を一括ダウンロード (約400万語)",
                    buttonEnabled = true,
                    showProgress = false,
                    isProgressIndeterminate = false,
                    progressPercent = 0,
                    statusMessage = ""
                )
            )
        }

    fun evaluateBulkDictionaryUi(input: BulkDictionaryUiInput): BulkDictionaryUiDecision =
        bulkDictionaryDownloadUiDecisionTable.evaluate(input)

    fun evaluateBulkDictionaryUiWithTrace(input: BulkDictionaryUiInput): DecisionTrace<BulkDictionaryUiDecision> =
        bulkDictionaryDownloadUiDecisionTable.evaluateWithTrace(input)

    // ------------------------------------------------------------------------

    enum class DictionaryInstallStatus {
        NOT_INSTALLED,
        UP_TO_DATE,
        UPDATE_AVAILABLE,
        INSTALLED_REMOTE_UNKNOWN
    }

    data class DictionaryItemUiInput(
        val isActiveDownload: Boolean,
        val isQueuedDownload: Boolean,
        val progressPercent: Int,
        val statusText: String,
        val installStatus: DictionaryInstallStatus,
        val wordCountLabel: String,
        val isPrebuiltAvailable: Boolean = true
    )

    data class DictionaryItemUiDecision(
        val badgeText: String,
        val tone: StatusTone,
        val buttonLabel: String,
        val buttonEnabled: Boolean,
        val showProgress: Boolean,
        val isProgressIndeterminate: Boolean,
        val progressPercent: Int,
        val statusMessage: String
    )

    val dictionaryItemUiDecisionTable: DecisionTable<DictionaryItemUiInput, DictionaryItemUiDecision> =
        decisionTable(
            name = "DictionaryItemUiDecisionTable",
            hitPolicy = HitPolicy.FIRST
        ) {
            rule(id = "DICT_ITEM_ACTIVE", description = "Show in-progress badge, disabled button, and inline progress bar for active prebuilt dictionary row") {
                `when` { it.isActiveDownload }
                then { input ->
                    val clamped = input.progressPercent.coerceIn(0, 100)
                    DictionaryItemUiDecision(
                        badgeText = if (clamped > 0) "取得中 ${clamped}%" else "取得中...",
                        tone = StatusTone.INFO,
                        buttonLabel = "取得中...",
                        buttonEnabled = false,
                        showProgress = true,
                        isProgressIndeterminate = clamped <= 0,
                        progressPercent = clamped,
                        statusMessage = input.statusText.ifBlank { "ビルド済み辞書を取得中..." }
                    )
                }
            }
            rule(id = "DICT_ITEM_QUEUED", description = "Show queued badge and disabled button for dictionary row waiting in queue") {
                `when` { it.isQueuedDownload }
                thenValue(
                    DictionaryItemUiDecision(
                        badgeText = "待機中",
                        tone = StatusTone.INFO,
                        buttonLabel = "待機中...",
                        buttonEnabled = false,
                        showProgress = true,
                        isProgressIndeterminate = true,
                        progressPercent = 0,
                        statusMessage = "ダウンロード待機中..."
                    )
                )
            }
            rule(id = "DICT_ITEM_PREBUILT_UNAVAILABLE", description = "Fail-closed: disable action button when no prebuilt asset is published for this dictionary") {
                `when` { !it.isPrebuiltAvailable }
                then { input ->
                    val isInstalled = input.installStatus != DictionaryInstallStatus.NOT_INSTALLED
                    DictionaryItemUiDecision(
                        badgeText = if (isInstalled) "導入済 (${input.wordCountLabel})" else "配信準備中",
                        tone = if (isInstalled) StatusTone.SUCCESS else StatusTone.NEUTRAL,
                        buttonLabel = "準備中",
                        buttonEnabled = false,
                        showProgress = false,
                        isProgressIndeterminate = false,
                        progressPercent = 0,
                        statusMessage = ""
                    )
                }
            }
            rule(id = "DICT_ITEM_UPDATE_AVAILABLE", description = "Show update badge and CTA when newer prebuilt release exists") {
                `when` { it.installStatus == DictionaryInstallStatus.UPDATE_AVAILABLE }
                then { input ->
                    DictionaryItemUiDecision(
                        badgeText = "更新あり (${input.wordCountLabel})",
                        tone = StatusTone.WARNING,
                        buttonLabel = "更新",
                        buttonEnabled = true,
                        showProgress = false,
                        isProgressIndeterminate = false,
                        progressPercent = 0,
                        statusMessage = ""
                    )
                }
            }
            rule(id = "DICT_ITEM_UP_TO_DATE", description = "Option 1: keep row re-download enabled for corruption recovery while showing up-to-date badge") {
                `when` { it.installStatus == DictionaryInstallStatus.UP_TO_DATE }
                then { input ->
                    DictionaryItemUiDecision(
                        badgeText = "最新 (${input.wordCountLabel})",
                        tone = StatusTone.SUCCESS,
                        buttonLabel = "再取得",
                        buttonEnabled = true,
                        showProgress = false,
                        isProgressIndeterminate = false,
                        progressPercent = 0,
                        statusMessage = ""
                    )
                }
            }
            rule(id = "DICT_ITEM_INSTALLED_UNKNOWN", description = "Show installed badge when dictionary is present locally without remote metadata") {
                `when` { it.installStatus == DictionaryInstallStatus.INSTALLED_REMOTE_UNKNOWN }
                then { input ->
                    DictionaryItemUiDecision(
                        badgeText = "導入済 (${input.wordCountLabel})",
                        tone = StatusTone.SUCCESS,
                        buttonLabel = "再取得",
                        buttonEnabled = true,
                        showProgress = false,
                        isProgressIndeterminate = false,
                        progressPercent = 0,
                        statusMessage = ""
                    )
                }
            }
            defaultValue(
                id = "DICT_ITEM_NOT_INSTALLED",
                description = "Show not-installed badge and prebuilt download CTA",
                value = DictionaryItemUiDecision(
                    badgeText = "未取得",
                    tone = StatusTone.NEUTRAL,
                    buttonLabel = "取得",
                    buttonEnabled = true,
                    showProgress = false,
                    isProgressIndeterminate = false,
                    progressPercent = 0,
                    statusMessage = ""
                )
            )
        }

    fun evaluateDictionaryItemUi(input: DictionaryItemUiInput): DictionaryItemUiDecision =
        dictionaryItemUiDecisionTable.evaluate(input)

    fun evaluateDictionaryItemUiWithTrace(input: DictionaryItemUiInput): DecisionTrace<DictionaryItemUiDecision> =
        dictionaryItemUiDecisionTable.evaluateWithTrace(input)

    // ------------------------------------------------------------------------

    data class HeroPlaceholderSettingUiInput(
        val isAntiJitterUiEnabled: Boolean,
        val isHeroPlaceholderEnabled: Boolean
    )

    data class HeroPlaceholderSettingUiDecision(
        val showPlaceholderOption: Boolean,
        val effectivePlaceholderActive: Boolean,
        val antiJitterSummaryText: String
    )

    val heroPlaceholderSettingUiDecisionTable: DecisionTable<HeroPlaceholderSettingUiInput, HeroPlaceholderSettingUiDecision> =
        decisionTable(
            name = "HeroPlaceholderSettingUiDecisionTable",
            hitPolicy = HitPolicy.FIRST
        ) {
            rule(id = "HERO_SETTING_R1", description = "Hide hero placeholder option when anti-jitter UI is disabled") {
                `when` { !it.isAntiJitterUiEnabled }
                thenValue(
                    HeroPlaceholderSettingUiDecision(
                        showPlaceholderOption = false,
                        effectivePlaceholderActive = false,
                        antiJitterSummaryText = "オフ（従来方式）: SLM完了後に候補バー全体を再描画"
                    )
                )
            }
            rule(id = "HERO_SETTING_R2", description = "Show hero placeholder option as active when opt-in is enabled") {
                `when` { it.isHeroPlaceholderEnabled }
                thenValue(
                    HeroPlaceholderSettingUiDecision(
                        showPlaceholderOption = true,
                        effectivePlaceholderActive = true,
                        antiJitterSummaryText = "50ms超過時は先頭のAI予約枠に最有力候補を提示し、表示中候補は位置固定・画面外のみリランク"
                    )
                )
            }
            defaultValue(
                id = "HERO_SETTING_DEFAULT",
                description = "Show hero placeholder option as disabled by default (highlight-only Above-the-Fold)",
                value = HeroPlaceholderSettingUiDecision(
                    showPlaceholderOption = true,
                    effectivePlaceholderActive = false,
                    antiJitterSummaryText = "50ms超過時は表示中候補の順位を変えずトップ候補を ✨ ハイライトのみ・画面外のみリランク"
                )
            )
        }

    fun evaluateHeroPlaceholderSettingUi(input: HeroPlaceholderSettingUiInput): HeroPlaceholderSettingUiDecision =
        heroPlaceholderSettingUiDecisionTable.evaluate(input)

    fun evaluateHeroPlaceholderSettingUiWithTrace(input: HeroPlaceholderSettingUiInput): DecisionTrace<HeroPlaceholderSettingUiDecision> =
        heroPlaceholderSettingUiDecisionTable.evaluateWithTrace(input)
}


