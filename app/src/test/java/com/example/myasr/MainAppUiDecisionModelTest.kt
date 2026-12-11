package com.example.myasr

import com.example.myasr.context.ime.domain.MainAppUiDecisionModel
import com.example.myasr.context.ime.domain.MainAppUiDecisionModel.AiEngineStatusInput
import com.example.myasr.context.ime.domain.MainAppUiDecisionModel.AiRuntimeState
import com.example.myasr.context.ime.domain.MainAppUiDecisionModel.BulkDictionaryUiInput
import com.example.myasr.context.ime.domain.MainAppUiDecisionModel.DictionaryInstallStatus
import com.example.myasr.context.ime.domain.MainAppUiDecisionModel.DictionaryItemUiInput
import com.example.myasr.context.ime.domain.MainAppUiDecisionModel.HeroActionKind
import com.example.myasr.context.ime.domain.MainAppUiDecisionModel.HeroPlaceholderSettingUiInput
import com.example.myasr.context.ime.domain.MainAppUiDecisionModel.HomeHeroInput
import com.example.myasr.context.ime.domain.MainAppUiDecisionModel.ProvisioningBannerInput
import com.example.myasr.context.ime.domain.MainAppUiDecisionModel.StatusTone
import com.example.myasr.context.reranking.domain.RerankEngineType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MainAppUiDecisionModelTest {

    @Test
    fun `homeHeroDecisionTable prioritizes ENABLE_IME over all other missing items`() {
        val trace = MainAppUiDecisionModel.evaluateHomeHeroWithTrace(
            HomeHeroInput(
                imeEnabled = false,
                imeSelected = false,
                japaneseAsrReady = false,
                totalDictWords = 0,
                outdatedDictCount = 3
            )
        )
        assertEquals("HERO_R1", trace.selectedRuleId)
        assertEquals(HeroActionKind.ENABLE_IME, trace.result.actionKind)
        assertEquals(StatusTone.WARNING, trace.result.tone)
    }

    @Test
    fun `homeHeroDecisionTable progresses through SELECT_IME, DOWNLOAD_JA_ASR, DOWNLOAD_DICTS, UPDATE_DICTS, and READY`() {
        val selectIme = MainAppUiDecisionModel.evaluateHomeHero(
            HomeHeroInput(true, false, false, 0, 0)
        )
        assertEquals(HeroActionKind.SELECT_IME, selectIme.actionKind)

        val jaAsr = MainAppUiDecisionModel.evaluateHomeHero(
            HomeHeroInput(true, true, false, 0, 0)
        )
        assertEquals(HeroActionKind.DOWNLOAD_JA_ASR, jaAsr.actionKind)

        val dicts = MainAppUiDecisionModel.evaluateHomeHero(
            HomeHeroInput(true, true, true, 0, 0)
        )
        assertEquals(HeroActionKind.DOWNLOAD_DICTS, dicts.actionKind)

        val update = MainAppUiDecisionModel.evaluateHomeHero(
            HomeHeroInput(true, true, true, 150000, 2)
        )
        assertEquals(HeroActionKind.UPDATE_DICTS, update.actionKind)
        assertTrue(update.badgeText.contains("2"))

        val ready = MainAppUiDecisionModel.evaluateHomeHero(
            HomeHeroInput(true, true, true, 150000, 0)
        )
        assertEquals(HeroActionKind.READY, ready.actionKind)
        assertEquals(StatusTone.SUCCESS, ready.tone)
        assertNull(ready.ctaLabel)
    }

    @Test
    fun `homeHeroDecisionTable always exposes SELECT_IME iff imeEnabled and not imeSelected`() {
        val asrFlags = listOf(false, true)
        val wordCounts = listOf(0, 150000)
        val outdatedCounts = listOf(0, 2)

        for (jaAsrReady in asrFlags) {
            for (dictWords in wordCounts) {
                for (outdated in outdatedCounts) {
                    val enabledUnselected = MainAppUiDecisionModel.evaluateHomeHeroWithTrace(
                        HomeHeroInput(
                            imeEnabled = true,
                            imeSelected = false,
                            japaneseAsrReady = jaAsrReady,
                            totalDictWords = dictWords,
                            outdatedDictCount = outdated
                        )
                    )
                    assertEquals("HERO_R2", enabledUnselected.selectedRuleId)
                    assertEquals(HeroActionKind.SELECT_IME, enabledUnselected.result.actionKind)
                    assertEquals("入力方法を切り替える", enabledUnselected.result.ctaLabel)

                    val disabled = MainAppUiDecisionModel.evaluateHomeHero(
                        HomeHeroInput(
                            imeEnabled = false,
                            imeSelected = false,
                            japaneseAsrReady = jaAsrReady,
                            totalDictWords = dictWords,
                            outdatedDictCount = outdated
                        )
                    )
                    assertTrue(disabled.actionKind != HeroActionKind.SELECT_IME)

                    val selected = MainAppUiDecisionModel.evaluateHomeHero(
                        HomeHeroInput(
                            imeEnabled = true,
                            imeSelected = true,
                            japaneseAsrReady = jaAsrReady,
                            totalDictWords = dictWords,
                            outdatedDictCount = outdated
                        )
                    )
                    assertTrue(selected.actionKind != HeroActionKind.SELECT_IME)
                }
            }
        }
    }

    @Test
    fun `provisioningBannerDecisionTable handles active, queued, and idle states`() {
        val active = MainAppUiDecisionModel.evaluateProvisioningBanner(
            ProvisioningBannerInput(hasActiveTask = true, queuedCount = 1, progress = 42, statusText = "SudachiDict 取得中...")
        )
        assertTrue(active.isVisible)
        assertFalse(active.isIndeterminate)
        assertEquals(42, active.progress)
        assertTrue(active.title.contains("待機中: 1件"))

        val queued = MainAppUiDecisionModel.evaluateProvisioningBanner(
            ProvisioningBannerInput(hasActiveTask = false, queuedCount = 2, progress = 0, statusText = "")
        )
        assertTrue(queued.isVisible)
        assertTrue(queued.isIndeterminate)

        val idle = MainAppUiDecisionModel.evaluateProvisioningBanner(
            ProvisioningBannerInput(hasActiveTask = false, queuedCount = 0, progress = 0, statusText = "")
        )
        assertFalse(idle.isVisible)
    }

    @Test
    fun `aiEngineStatusDecisionTable hides selector when disabled and reflects runtime state when enabled`() {
        val disabled = MainAppUiDecisionModel.evaluateAiEngineStatus(
            AiEngineStatusInput(false, RerankEngineType.LOCAL_SLM_3_5_0_8B, AiRuntimeState.READY, true)
        )
        assertFalse(disabled.showEngineSelector)
        assertEquals("オフ", disabled.badgeText)

        val ready35_08b = MainAppUiDecisionModel.evaluateAiEngineStatus(
            AiEngineStatusInput(true, RerankEngineType.LOCAL_SLM_3_5_0_8B, AiRuntimeState.READY, true)
        )
        assertTrue(ready35_08b.showEngineSelector)
        assertEquals("Qwen3.5 0.8B (Ready)", ready35_08b.badgeText)
        assertEquals(StatusTone.SUCCESS, ready35_08b.tone)

        val ready35_2b = MainAppUiDecisionModel.evaluateAiEngineStatus(
            AiEngineStatusInput(true, RerankEngineType.LOCAL_SLM_3_5_2B, AiRuntimeState.READY, true)
        )
        assertTrue(ready35_2b.showEngineSelector)
        assertEquals("Qwen3.5 2B (Ready)", ready35_2b.badgeText)
        assertEquals(StatusTone.SUCCESS, ready35_2b.tone)
    }

    @Test
    fun `rerankEngineSelectionDecisionTable defaults to Qwen3_5_0_8B when enabled with NONE or null engine`() {
        val traceNone = MainAppUiDecisionModel.evaluateRerankEngineSelectionWithTrace(
            MainAppUiDecisionModel.RerankEngineSelectionInput(
                rerankEnabled = true,
                currentEngine = RerankEngineType.NONE
            )
        )
        assertEquals("RERANK_SEL_DEFAULT", traceNone.selectedRuleId)
        assertTrue(traceNone.result.effectiveRerankEnabled)
        assertEquals(RerankEngineType.LOCAL_SLM_3_5_0_8B, traceNone.result.selectedEngine)
        assertTrue(traceNone.result.shouldInitializeModel)
        assertEquals("default_to_3_5_0_8b_when_enabled", traceNone.result.reason)

        val traceNull = MainAppUiDecisionModel.evaluateRerankEngineSelectionWithTrace(
            MainAppUiDecisionModel.RerankEngineSelectionInput(
                rerankEnabled = true,
                currentEngine = null
            )
        )
        assertEquals("RERANK_SEL_DEFAULT", traceNull.selectedRuleId)
        assertTrue(traceNull.result.effectiveRerankEnabled)
        assertEquals(RerankEngineType.LOCAL_SLM_3_5_0_8B, traceNull.result.selectedEngine)
        assertTrue(traceNull.result.shouldInitializeModel)
    }

    @Test
    fun `rerankEngineSelectionDecisionTable preserves existing engines when rerank is enabled`() {
        val trace35_2b = MainAppUiDecisionModel.evaluateRerankEngineSelectionWithTrace(
            MainAppUiDecisionModel.RerankEngineSelectionInput(
                rerankEnabled = true,
                currentEngine = RerankEngineType.LOCAL_SLM_3_5_2B
            )
        )
        assertEquals("RERANK_SEL_R2", trace35_2b.selectedRuleId)
        assertTrue(trace35_2b.result.effectiveRerankEnabled)
        assertEquals(RerankEngineType.LOCAL_SLM_3_5_2B, trace35_2b.result.selectedEngine)
        assertTrue(trace35_2b.result.shouldInitializeModel)

        val trace35_08b = MainAppUiDecisionModel.evaluateRerankEngineSelectionWithTrace(
            MainAppUiDecisionModel.RerankEngineSelectionInput(
                rerankEnabled = true,
                currentEngine = RerankEngineType.LOCAL_SLM_3_5_0_8B
            )
        )
        assertEquals("RERANK_SEL_R3", trace35_08b.selectedRuleId)
        assertTrue(trace35_08b.result.effectiveRerankEnabled)
        assertEquals(RerankEngineType.LOCAL_SLM_3_5_0_8B, trace35_08b.result.selectedEngine)
        assertTrue(trace35_08b.result.shouldInitializeModel)
    }

    @Test
    fun `rerankEngineSelectionDecisionTable enforces invariant that rerank ON requires a valid selected model`() {
        val testEngines = listOf(
            RerankEngineType.LOCAL_SLM_3_5_0_8B,
            RerankEngineType.LOCAL_SLM_3_5_2B,
            RerankEngineType.NONE,
            null
        )
        for (engine in testEngines) {
            val decision = MainAppUiDecisionModel.evaluateRerankEngineSelection(
                MainAppUiDecisionModel.RerankEngineSelectionInput(
                    rerankEnabled = true,
                    currentEngine = engine
                )
            )
            assertTrue(
                "When rerank is enabled, effectiveRerankEnabled must be true for engine: $engine",
                decision.effectiveRerankEnabled
            )
            org.junit.Assert.assertNotEquals(
                "When rerank is enabled, selectedEngine must NEVER be NONE. Invariant violated for input: $engine",
                RerankEngineType.NONE,
                decision.selectedEngine
            )
            assertTrue(
                "When rerank is enabled, selected model must be a valid Qwen3.5 SLM engine (0.8B or 2B)",
                decision.selectedEngine == RerankEngineType.LOCAL_SLM_3_5_0_8B ||
                    decision.selectedEngine == RerankEngineType.LOCAL_SLM_3_5_2B
            )
        }
    }

    @Test
    fun `rerankEngineSelectionDecisionTable selects NONE and disables rerank when switch is turned off`() {
        val from35_08b = MainAppUiDecisionModel.evaluateRerankEngineSelection(
            MainAppUiDecisionModel.RerankEngineSelectionInput(
                rerankEnabled = false,
                currentEngine = RerankEngineType.LOCAL_SLM_3_5_0_8B
            )
        )
        assertFalse(from35_08b.effectiveRerankEnabled)
        assertEquals(RerankEngineType.NONE, from35_08b.selectedEngine)
        assertFalse(from35_08b.shouldInitializeModel)

        val from35_2b = MainAppUiDecisionModel.evaluateRerankEngineSelection(
            MainAppUiDecisionModel.RerankEngineSelectionInput(
                rerankEnabled = false,
                currentEngine = RerankEngineType.LOCAL_SLM_3_5_2B
            )
        )
        assertFalse(from35_2b.effectiveRerankEnabled)
        assertEquals(RerankEngineType.NONE, from35_2b.selectedEngine)
        assertFalse(from35_2b.shouldInitializeModel)
    }

    @Test
    fun `bottomNavVisibilityDecisionTable hides navigation when IME is visible to prevent upward scroll displacement`() {
        val visibleTrace = MainAppUiDecisionModel.evaluateBottomNavVisibilityWithTrace(
            MainAppUiDecisionModel.BottomNavVisibilityInput(isImeVisible = true)
        )
        assertEquals("NAV_VIS_R1", visibleTrace.selectedRuleId)
        assertEquals(MainAppUiDecisionModel.NavigationVisibility.GONE, visibleTrace.result.visibility)
        assertEquals("hide_on_ime_visible", visibleTrace.result.reason)

        val hiddenTrace = MainAppUiDecisionModel.evaluateBottomNavVisibilityWithTrace(
            MainAppUiDecisionModel.BottomNavVisibilityInput(isImeVisible = false)
        )
        assertEquals("NAV_VIS_DEFAULT", hiddenTrace.selectedRuleId)
        assertEquals(MainAppUiDecisionModel.NavigationVisibility.VISIBLE, hiddenTrace.result.visibility)
        assertEquals("show_on_ime_hidden", hiddenTrace.result.reason)
    }

    @Test
    fun `aiEngineStatusDecisionTable shows download CTA when missing and hides while downloading`() {
        val missing = MainAppUiDecisionModel.evaluateAiEngineStatus(
            MainAppUiDecisionModel.AiEngineStatusInput(
                slmEnabled = true,
                engineType = RerankEngineType.LOCAL_SLM_3_5_0_8B,
                runtimeState = MainAppUiDecisionModel.AiRuntimeState.IDLE_OR_ERROR,
                modelInstalled = false,
                isDownloading = false
            )
        )
        assertEquals("未導入", missing.badgeText)
        assertTrue(missing.showDownloadCta)

        val downloading = MainAppUiDecisionModel.evaluateAiEngineStatus(
            MainAppUiDecisionModel.AiEngineStatusInput(
                slmEnabled = true,
                engineType = RerankEngineType.LOCAL_SLM_3_5_0_8B,
                runtimeState = MainAppUiDecisionModel.AiRuntimeState.IDLE_OR_ERROR,
                modelInstalled = false,
                isDownloading = true
            )
        )
        assertEquals("取得中...", downloading.badgeText)
        assertFalse(downloading.showDownloadCta)
    }

    @Test
    fun `slmDownloadPromptDecisionTable prompts only on user selection of missing idle model`() {
        val prompt = MainAppUiDecisionModel.evaluateSlmDownloadPromptWithTrace(
            MainAppUiDecisionModel.SlmDownloadPromptInput(
                isUserSelection = true,
                slmEnabled = true,
                selectedEngine = RerankEngineType.LOCAL_SLM_3_5_0_8B,
                modelInstalled = false,
                isDownloading = false
            )
        )
        assertEquals("SLM_PROMPT_ASK", prompt.selectedRuleId)
        assertTrue(prompt.result.shouldPromptDownload)
        assertEquals(RerankEngineType.LOCAL_SLM_3_5_0_8B, prompt.result.targetEngine)

        val installed = MainAppUiDecisionModel.evaluateSlmDownloadPromptWithTrace(
            MainAppUiDecisionModel.SlmDownloadPromptInput(
                isUserSelection = true,
                slmEnabled = true,
                selectedEngine = RerankEngineType.LOCAL_SLM_3_5_2B,
                modelInstalled = true,
                isDownloading = false
            )
        )
        assertEquals("SLM_PROMPT_R3", installed.selectedRuleId)
        assertFalse(installed.result.shouldPromptDownload)

        val downloading = MainAppUiDecisionModel.evaluateSlmDownloadPromptWithTrace(
            MainAppUiDecisionModel.SlmDownloadPromptInput(
                isUserSelection = true,
                slmEnabled = true,
                selectedEngine = RerankEngineType.LOCAL_SLM_3_5_0_8B,
                modelInstalled = false,
                isDownloading = true
            )
        )
        assertEquals("SLM_PROMPT_R4", downloading.selectedRuleId)
        assertFalse(downloading.result.shouldPromptDownload)

        val nonUser = MainAppUiDecisionModel.evaluateSlmDownloadPromptWithTrace(
            MainAppUiDecisionModel.SlmDownloadPromptInput(
                isUserSelection = false,
                slmEnabled = true,
                selectedEngine = RerankEngineType.LOCAL_SLM_3_5_0_8B,
                modelInstalled = false,
                isDownloading = false
            )
        )
        assertEquals("SLM_PROMPT_R1", nonUser.selectedRuleId)
        assertFalse(nonUser.result.shouldPromptDownload)
    }

    @Test
    fun `provisioningBannerDecisionTable marks progress 0 active task as indeterminate`() {
        val starting = MainAppUiDecisionModel.evaluateProvisioningBanner(
            ProvisioningBannerInput(
                hasActiveTask = true,
                queuedCount = 0,
                progress = 0,
                statusText = "SudachiDict を準備中..."
            )
        )
        assertTrue(starting.isVisible)
        assertTrue(starting.isIndeterminate)
        assertEquals(0, starting.progress)
    }

    @Test
    fun `homeHeroDecisionTable shows DOWNLOADING_DICTS when missing or outdated dicts are actively downloading`() {
        val missingDownloading = MainAppUiDecisionModel.evaluateHomeHeroWithTrace(
            HomeHeroInput(
                imeEnabled = true,
                imeSelected = true,
                japaneseAsrReady = true,
                totalDictWords = 0,
                outdatedDictCount = 0,
                isDictDownloading = true
            )
        )
        assertEquals("HERO_R4_DOWNLOADING", missingDownloading.selectedRuleId)
        assertEquals(HeroActionKind.DOWNLOADING_DICTS, missingDownloading.result.actionKind)
        assertEquals("辞書取得中", missingDownloading.result.badgeText)
        assertEquals(StatusTone.INFO, missingDownloading.result.tone)

        val outdatedDownloading = MainAppUiDecisionModel.evaluateHomeHeroWithTrace(
            HomeHeroInput(
                imeEnabled = true,
                imeSelected = true,
                japaneseAsrReady = true,
                totalDictWords = 1200000,
                outdatedDictCount = 2,
                isDictDownloading = true
            )
        )
        assertEquals("HERO_R4_DOWNLOADING", outdatedDownloading.selectedRuleId)
        assertEquals(HeroActionKind.DOWNLOADING_DICTS, outdatedDownloading.result.actionKind)

        // Higher-priority prerequisites (ENABLE_IME / SELECT_IME / DOWNLOAD_JA_ASR) still take precedence
        val needIme = MainAppUiDecisionModel.evaluateHomeHero(
            HomeHeroInput(
                imeEnabled = false,
                imeSelected = false,
                japaneseAsrReady = false,
                totalDictWords = 0,
                outdatedDictCount = 0,
                isDictDownloading = true
            )
        )
        assertEquals(HeroActionKind.ENABLE_IME, needIme.actionKind)

        // Already installed and up-to-date stays READY even during manual re-fetch
        val alreadyReady = MainAppUiDecisionModel.evaluateHomeHero(
            HomeHeroInput(
                imeEnabled = true,
                imeSelected = true,
                japaneseAsrReady = true,
                totalDictWords = 1200000,
                outdatedDictCount = 0,
                isDictDownloading = true
            )
        )
        assertEquals(HeroActionKind.READY, alreadyReady.actionKind)
    }

    @Test
    fun `bulkDictionaryDownloadUiDecisionTable covers active, queued, no-prebuilt, outdated, partial-missing, up-to-date-disabled, and empty states`() {
        val activeZero = MainAppUiDecisionModel.evaluateBulkDictionaryUiWithTrace(
            BulkDictionaryUiInput(
                isDictTaskActive = true,
                isDictTaskQueued = false,
                progressPercent = 0,
                statusText = "",
                totalWords = 0,
                totalWordsFormatted = "0",
                outdatedCount = 0
            )
        )
        assertEquals("BULK_DICT_ACTIVE", activeZero.selectedRuleId)
        assertEquals("取得中...", activeZero.result.badgeText)
        assertEquals("辞書を取得中...", activeZero.result.buttonLabel)
        assertFalse(activeZero.result.buttonEnabled)
        assertTrue(activeZero.result.showProgress)
        assertTrue(activeZero.result.isProgressIndeterminate)
        assertEquals("ビルド済み辞書を取得中...", activeZero.result.statusMessage)

        val activeDeterminate = MainAppUiDecisionModel.evaluateBulkDictionaryUi(
            BulkDictionaryUiInput(
                isDictTaskActive = true,
                isDictTaskQueued = false,
                progressPercent = 65,
                statusText = "SudachiDict 取得中...",
                totalWords = 1200000,
                totalWordsFormatted = "1,200,000",
                outdatedCount = 1
            )
        )
        assertEquals("取得中 65%", activeDeterminate.badgeText)
        assertEquals("辞書を取得中... (65%)", activeDeterminate.buttonLabel)
        assertFalse(activeDeterminate.buttonEnabled)
        assertTrue(activeDeterminate.showProgress)
        assertFalse(activeDeterminate.isProgressIndeterminate)
        assertEquals(65, activeDeterminate.progressPercent)

        val queued = MainAppUiDecisionModel.evaluateBulkDictionaryUiWithTrace(
            BulkDictionaryUiInput(
                isDictTaskActive = false,
                isDictTaskQueued = true,
                progressPercent = 0,
                statusText = "",
                totalWords = 0,
                totalWordsFormatted = "0",
                outdatedCount = 0
            )
        )
        assertEquals("BULK_DICT_QUEUED", queued.selectedRuleId)
        assertFalse(queued.result.buttonEnabled)
        assertTrue(queued.result.showProgress)
        assertTrue(queued.result.isProgressIndeterminate)
        assertEquals("取得待機中", queued.result.badgeText)

        val noPrebuilt = MainAppUiDecisionModel.evaluateBulkDictionaryUiWithTrace(
            BulkDictionaryUiInput(
                isDictTaskActive = false,
                isDictTaskQueued = false,
                progressPercent = 0,
                statusText = "",
                totalWords = 0,
                totalWordsFormatted = "0",
                outdatedCount = 0,
                missingPrebuiltCount = 0,
                availablePrebuiltCount = 0
            )
        )
        assertEquals("BULK_DICT_NO_PREBUILT", noPrebuilt.selectedRuleId)
        assertFalse(noPrebuilt.result.buttonEnabled)
        assertEquals("配信準備中", noPrebuilt.result.badgeText)
        assertEquals("ビルド済み辞書は配信準備中です", noPrebuilt.result.buttonLabel)

        val outdatedOnly = MainAppUiDecisionModel.evaluateBulkDictionaryUiWithTrace(
            BulkDictionaryUiInput(false, false, 0, "", 1200000, "1,200,000", outdatedCount = 2, missingPrebuiltCount = 0)
        )
        assertEquals("BULK_DICT_OUTDATED", outdatedOnly.selectedRuleId)
        assertTrue(outdatedOnly.result.buttonEnabled)
        assertFalse(outdatedOnly.result.showProgress)
        assertEquals(StatusTone.WARNING, outdatedOnly.result.tone)
        assertTrue(outdatedOnly.result.buttonLabel.contains("2件"))

        val outdatedAndMissing = MainAppUiDecisionModel.evaluateBulkDictionaryUiWithTrace(
            BulkDictionaryUiInput(false, false, 0, "", 1200000, "1,200,000", outdatedCount = 2, missingPrebuiltCount = 1)
        )
        assertEquals("BULK_DICT_OUTDATED", outdatedAndMissing.selectedRuleId)
        assertTrue(outdatedAndMissing.result.buttonEnabled)
        assertTrue(outdatedAndMissing.result.buttonLabel.contains("3件"))

        val partialMissing = MainAppUiDecisionModel.evaluateBulkDictionaryUiWithTrace(
            BulkDictionaryUiInput(false, false, 0, "", 1200000, "1,200,000", outdatedCount = 0, missingPrebuiltCount = 2)
        )
        assertEquals("BULK_DICT_PARTIAL_MISSING", partialMissing.selectedRuleId)
        assertTrue(partialMissing.result.buttonEnabled)
        assertTrue(partialMissing.result.buttonLabel.contains("2件"))

        // Option 1: when all available prebuilt dictionaries are installed and up to date, disable bulk button
        val upToDate = MainAppUiDecisionModel.evaluateBulkDictionaryUiWithTrace(
            BulkDictionaryUiInput(false, false, 0, "", 1200000, "1,200,000", outdatedCount = 0, missingPrebuiltCount = 0)
        )
        assertEquals("BULK_DICT_UP_TO_DATE", upToDate.selectedRuleId)
        assertFalse(upToDate.result.buttonEnabled)
        assertFalse(upToDate.result.showProgress)
        assertEquals(StatusTone.SUCCESS, upToDate.result.tone)
        assertEquals("ビルド済み辞書はすべて最新です", upToDate.result.buttonLabel)

        val empty = MainAppUiDecisionModel.evaluateBulkDictionaryUiWithTrace(
            BulkDictionaryUiInput(false, false, 0, "", 0, "0", outdatedCount = 0, missingPrebuiltCount = 7)
        )
        assertEquals("BULK_DICT_NOT_INSTALLED", empty.selectedRuleId)
        assertTrue(empty.result.buttonEnabled)
        assertFalse(empty.result.showProgress)
        assertEquals(StatusTone.NEUTRAL, empty.result.tone)
    }

    @Test
    fun `dictionaryItemUiDecisionTable covers active, queued, prebuilt-unavailable, and all install states`() {
        val activeStart = MainAppUiDecisionModel.evaluateDictionaryItemUiWithTrace(
            DictionaryItemUiInput(
                isActiveDownload = true,
                isQueuedDownload = false,
                progressPercent = 0,
                statusText = "",
                installStatus = DictionaryInstallStatus.NOT_INSTALLED,
                wordCountLabel = "0語"
            )
        )
        assertEquals("DICT_ITEM_ACTIVE", activeStart.selectedRuleId)
        assertEquals("取得中...", activeStart.result.badgeText)
        assertEquals("取得中...", activeStart.result.buttonLabel)
        assertFalse(activeStart.result.buttonEnabled)
        assertTrue(activeStart.result.showProgress)
        assertTrue(activeStart.result.isProgressIndeterminate)

        val activeDeterminate = MainAppUiDecisionModel.evaluateDictionaryItemUi(
            DictionaryItemUiInput(
                isActiveDownload = true,
                isQueuedDownload = false,
                progressPercent = 48,
                statusText = "取得中 (4200 KB)...",
                installStatus = DictionaryInstallStatus.UP_TO_DATE,
                wordCountLabel = "1,280,000語"
            )
        )
        assertEquals("取得中 48%", activeDeterminate.badgeText)
        assertEquals("取得中...", activeDeterminate.buttonLabel)
        assertFalse(activeDeterminate.buttonEnabled)
        assertFalse(activeDeterminate.isProgressIndeterminate)
        assertEquals(48, activeDeterminate.progressPercent)

        val queued = MainAppUiDecisionModel.evaluateDictionaryItemUiWithTrace(
            DictionaryItemUiInput(
                isActiveDownload = false,
                isQueuedDownload = true,
                progressPercent = 0,
                statusText = "",
                installStatus = DictionaryInstallStatus.NOT_INSTALLED,
                wordCountLabel = "0語"
            )
        )
        assertEquals("DICT_ITEM_QUEUED", queued.selectedRuleId)
        assertEquals("待機中", queued.result.badgeText)
        assertEquals("待機中...", queued.result.buttonLabel)
        assertFalse(queued.result.buttonEnabled)
        assertTrue(queued.result.showProgress)
        assertTrue(queued.result.isProgressIndeterminate)

        val unavailableNotInstalled = MainAppUiDecisionModel.evaluateDictionaryItemUiWithTrace(
            DictionaryItemUiInput(
                isActiveDownload = false,
                isQueuedDownload = false,
                progressPercent = 0,
                statusText = "",
                installStatus = DictionaryInstallStatus.NOT_INSTALLED,
                wordCountLabel = "0語",
                isPrebuiltAvailable = false
            )
        )
        assertEquals("DICT_ITEM_PREBUILT_UNAVAILABLE", unavailableNotInstalled.selectedRuleId)
        assertEquals("配信準備中", unavailableNotInstalled.result.badgeText)
        assertEquals("準備中", unavailableNotInstalled.result.buttonLabel)
        assertFalse(unavailableNotInstalled.result.buttonEnabled)

        val unavailableInstalled = MainAppUiDecisionModel.evaluateDictionaryItemUiWithTrace(
            DictionaryItemUiInput(
                isActiveDownload = false,
                isQueuedDownload = false,
                progressPercent = 0,
                statusText = "",
                installStatus = DictionaryInstallStatus.UP_TO_DATE,
                wordCountLabel = "87,000語",
                isPrebuiltAvailable = false
            )
        )
        assertEquals("DICT_ITEM_PREBUILT_UNAVAILABLE", unavailableInstalled.selectedRuleId)
        assertEquals("導入済 (87,000語)", unavailableInstalled.result.badgeText)
        assertEquals("準備中", unavailableInstalled.result.buttonLabel)
        assertFalse(unavailableInstalled.result.buttonEnabled)

        val updateAvailable = MainAppUiDecisionModel.evaluateDictionaryItemUi(
            DictionaryItemUiInput(false, false, 0, "", DictionaryInstallStatus.UPDATE_AVAILABLE, "87,000語")
        )
        assertEquals("更新", updateAvailable.buttonLabel)
        assertTrue(updateAvailable.buttonEnabled)
        assertFalse(updateAvailable.showProgress)
        assertEquals(StatusTone.WARNING, updateAvailable.tone)

        // Option 1: row keeps "再取得" enabled for corruption recovery when up to date
        val upToDate = MainAppUiDecisionModel.evaluateDictionaryItemUi(
            DictionaryItemUiInput(false, false, 0, "", DictionaryInstallStatus.UP_TO_DATE, "87,000語")
        )
        assertEquals("再取得", upToDate.buttonLabel)
        assertTrue(upToDate.buttonEnabled)
        assertEquals(StatusTone.SUCCESS, upToDate.tone)

        val installedUnknown = MainAppUiDecisionModel.evaluateDictionaryItemUi(
            DictionaryItemUiInput(false, false, 0, "", DictionaryInstallStatus.INSTALLED_REMOTE_UNKNOWN, "87,000語")
        )
        assertEquals("再取得", installedUnknown.buttonLabel)
        assertTrue(installedUnknown.buttonEnabled)
        assertEquals("導入済 (87,000語)", installedUnknown.badgeText)

        val notInstalled = MainAppUiDecisionModel.evaluateDictionaryItemUi(
            DictionaryItemUiInput(false, false, 0, "", DictionaryInstallStatus.NOT_INSTALLED, "0語")
        )
        assertEquals("取得", notInstalled.buttonLabel)
        assertEquals("未取得", notInstalled.badgeText)
        assertTrue(notInstalled.buttonEnabled)
    }

    @Test
    fun `heroPlaceholderSettingUiDecisionTable hides option when anti-jitter OFF and toggles cleanly when ON`() {
        val antiJitterOff = MainAppUiDecisionModel.evaluateHeroPlaceholderSettingUiWithTrace(
            HeroPlaceholderSettingUiInput(
                isAntiJitterUiEnabled = false,
                isHeroPlaceholderEnabled = true
            )
        )
        assertEquals("HERO_SETTING_R1", antiJitterOff.selectedRuleId)
        assertFalse(antiJitterOff.result.showPlaceholderOption)
        assertFalse(antiJitterOff.result.effectivePlaceholderActive)

        val defaultOff = MainAppUiDecisionModel.evaluateHeroPlaceholderSettingUiWithTrace(
            HeroPlaceholderSettingUiInput(
                isAntiJitterUiEnabled = true,
                isHeroPlaceholderEnabled = false
            )
        )
        assertEquals("HERO_SETTING_DEFAULT", defaultOff.selectedRuleId)
        assertTrue(defaultOff.result.showPlaceholderOption)
        assertFalse(defaultOff.result.effectivePlaceholderActive)
        assertTrue(defaultOff.result.antiJitterSummaryText.contains("ハイライト"))

        val optInOn = MainAppUiDecisionModel.evaluateHeroPlaceholderSettingUiWithTrace(
            HeroPlaceholderSettingUiInput(
                isAntiJitterUiEnabled = true,
                isHeroPlaceholderEnabled = true
            )
        )
        assertEquals("HERO_SETTING_R2", optInOn.selectedRuleId)
        assertTrue(optInOn.result.showPlaceholderOption)
        assertTrue(optInOn.result.effectivePlaceholderActive)
        assertTrue(optInOn.result.antiJitterSummaryText.contains("AI予約枠"))
    }
}

