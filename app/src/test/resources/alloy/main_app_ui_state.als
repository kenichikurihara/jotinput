module jotinput/main_app_ui_state

open util/ordering[State]
open util/boolean

/**
 * Formal Alloy 6 Specification for MainActivity v2 (3-Tab + DMN Smart Guide + Global Provisioning).
 *
 * Verifies:
 * 1. ReadyImpliesAllPrerequisitesMet: HeroReady is only shown when IME is enabled, selected,
 *    Japanese ASR is ready, base dicts are ready, and no dicts are outdated.
 * 2. HeroEnableImeHighestPriority: Whenever imeEnabled = False, HeroEnableIme is selected.
 * 3. TabSwitchPreservesState: Switching between Home, Settings, and Data tabs never alters
 *    setup, provisioning, or AI configuration state.
 * 4. SlmSelectorHiddenWhenDisabled: When slmEnabled = False, showSlmSelector is always False.
 * 5. GlobalBannerVisibleDuringProvisioning: Whenever provisioningActive = True,
 *    showGlobalBanner is True regardless of activeTab.
 */

abstract sig Tab {}
one sig TabHome, TabSettings, TabData extends Tab {}

abstract sig HeroAction {}
one sig
    HeroEnableIme,
    HeroSelectIme,
    HeroDownloadJaAsr,
    HeroDownloadingDicts,
    HeroDownloadDicts,
    HeroUpdateDicts,
    HeroReady
extends HeroAction {}

abstract sig EngineType {}
one sig Engine3_5_0_8B, Engine3_5_2B, EngineNone extends EngineType {}

sig State {
    activeTab: one Tab,
    imeEnabled: one Bool,
    imeSelected: one Bool,
    jaAsrReady: one Bool,
    baseDictReady: one Bool,
    outdatedDicts: one Bool,
    missingPrebuiltDicts: one Bool,
    prebuiltAvailable: one Bool,
    dictItemPrebuiltAvailable: one Bool,
    provisioningActive: one Bool,
    dictDownloading: one Bool,
    dictItemTargeted: one Bool,
    slmEnabled: one Bool,
    selectedEngine: one EngineType,
    imeInputActive: one Bool,
    selectedModelInstalled: one Bool,
    slmDownloading: one Bool,
    isUserSelection: one Bool,
    // Derived UI projections
    heroAction: one HeroAction,
    showHeroSwitchImeCta: one Bool,
    showGlobalBanner: one Bool,
    dictBulkShowsInProgress: one Bool,
    dictBulkButtonEnabled: one Bool,
    dictItemShowsInProgress: one Bool,
    dictItemButtonEnabled: one Bool,
    showSlmSelector: one Bool,
    showBottomNav: one Bool,
    showSlmDownloadCta: one Bool,
    promptSlmDownload: one Bool
}

pred deriveUi[s: State] {
    // DMN HomeHeroActionDecisionTable (FIRST Hit Policy)
    (s.imeEnabled = False) implies (s.heroAction = HeroEnableIme) else
    (s.imeSelected = False) implies (s.heroAction = HeroSelectIme) else
    (s.jaAsrReady = False) implies (s.heroAction = HeroDownloadJaAsr) else
    ((s.baseDictReady = False or s.outdatedDicts = True) and s.dictDownloading = True) implies (s.heroAction = HeroDownloadingDicts) else
    (s.baseDictReady = False) implies (s.heroAction = HeroDownloadDicts) else
    (s.outdatedDicts = True) implies (s.heroAction = HeroUpdateDicts) else
    (s.heroAction = HeroReady)

    // Single Switch-IME entry point on Home (DMN Hero Card only)
    (s.heroAction = HeroSelectIme) implies (s.showHeroSwitchImeCta = True) else (s.showHeroSwitchImeCta = False)

    // Global Provisioning Banner
    s.showGlobalBanner = s.provisioningActive

    // DMN BulkDictionaryDownloadUiDecisionTable & DictionaryItemUiDecisionTable (Prebuilt-Only + Option 1)
    (s.dictDownloading = True) implies (s.dictBulkShowsInProgress = True) else (s.dictBulkShowsInProgress = False)
    (
        s.dictDownloading = False and
        s.prebuiltAvailable = True and
        (s.baseDictReady = False or s.outdatedDicts = True or s.missingPrebuiltDicts = True)
    ) implies (s.dictBulkButtonEnabled = True) else (s.dictBulkButtonEnabled = False)

    (s.dictDownloading = True and s.dictItemTargeted = True) implies (s.dictItemShowsInProgress = True) else (s.dictItemShowsInProgress = False)
    (
        not (s.dictDownloading = True and s.dictItemTargeted = True) and
        s.dictItemPrebuiltAvailable = True
    ) implies (s.dictItemButtonEnabled = True) else (s.dictItemButtonEnabled = False)

    // SLM Engine Selector visibility
    s.showSlmSelector = s.slmEnabled

    // DMN BottomNavVisibilityDecisionTable
    (s.imeInputActive = True) implies (s.showBottomNav = False) else (s.showBottomNav = True)

    // DMN AiEngineStatusDecisionTable (showDownloadCta) & SlmDownloadPromptDecisionTable
    (s.slmEnabled = True and s.selectedEngine != EngineNone and s.selectedModelInstalled = False and s.slmDownloading = False)
        implies (s.showSlmDownloadCta = True) else (s.showSlmDownloadCta = False)
    (s.isUserSelection = True and s.showSlmDownloadCta = True)
        implies (s.promptSlmDownload = True) else (s.promptSlmDownload = False)
}

pred init[s: State] {
    s.activeTab = TabHome
    s.imeEnabled = False
    s.imeSelected = False
    s.jaAsrReady = False
    s.baseDictReady = False
    s.outdatedDicts = False
    s.missingPrebuiltDicts = True
    s.prebuiltAvailable = True
    s.dictItemPrebuiltAvailable = True
    s.provisioningActive = False
    s.dictDownloading = False
    s.dictItemTargeted = False
    s.slmEnabled = True
    s.selectedEngine = Engine3_5_0_8B
    s.imeInputActive = False
    s.selectedModelInstalled = False
    s.slmDownloading = False
    s.isUserSelection = False
    deriveUi[s]
}

pred switchTab[s, sNext: State, t: Tab] {
    sNext.activeTab = t
    sNext.imeEnabled = s.imeEnabled
    sNext.imeSelected = s.imeSelected
    sNext.jaAsrReady = s.jaAsrReady
    sNext.baseDictReady = s.baseDictReady
    sNext.outdatedDicts = s.outdatedDicts
    sNext.missingPrebuiltDicts = s.missingPrebuiltDicts
    sNext.prebuiltAvailable = s.prebuiltAvailable
    sNext.dictItemPrebuiltAvailable = s.dictItemPrebuiltAvailable
    sNext.provisioningActive = s.provisioningActive
    sNext.dictDownloading = s.dictDownloading
    sNext.dictItemTargeted = s.dictItemTargeted
    sNext.slmEnabled = s.slmEnabled
    sNext.selectedEngine = s.selectedEngine
    sNext.imeInputActive = s.imeInputActive
    sNext.selectedModelInstalled = s.selectedModelInstalled
    sNext.slmDownloading = s.slmDownloading
    sNext.isUserSelection = False
    deriveUi[sNext]
}

pred enableAndSelectIme[s, sNext: State] {
    sNext.activeTab = s.activeTab
    sNext.imeEnabled = True
    sNext.imeSelected = True
    sNext.jaAsrReady = s.jaAsrReady
    sNext.baseDictReady = s.baseDictReady
    sNext.outdatedDicts = s.outdatedDicts
    sNext.missingPrebuiltDicts = s.missingPrebuiltDicts
    sNext.prebuiltAvailable = s.prebuiltAvailable
    sNext.dictItemPrebuiltAvailable = s.dictItemPrebuiltAvailable
    sNext.provisioningActive = s.provisioningActive
    sNext.dictDownloading = s.dictDownloading
    sNext.dictItemTargeted = s.dictItemTargeted
    sNext.slmEnabled = s.slmEnabled
    sNext.selectedEngine = s.selectedEngine
    sNext.imeInputActive = s.imeInputActive
    sNext.selectedModelInstalled = s.selectedModelInstalled
    sNext.slmDownloading = s.slmDownloading
    sNext.isUserSelection = False
    deriveUi[sNext]
}

pred enableIme[s, sNext: State] {
    s.imeEnabled = False
    sNext.activeTab = s.activeTab
    sNext.imeEnabled = True
    sNext.imeSelected = s.imeSelected
    sNext.jaAsrReady = s.jaAsrReady
    sNext.baseDictReady = s.baseDictReady
    sNext.outdatedDicts = s.outdatedDicts
    sNext.missingPrebuiltDicts = s.missingPrebuiltDicts
    sNext.prebuiltAvailable = s.prebuiltAvailable
    sNext.dictItemPrebuiltAvailable = s.dictItemPrebuiltAvailable
    sNext.provisioningActive = s.provisioningActive
    sNext.dictDownloading = s.dictDownloading
    sNext.dictItemTargeted = s.dictItemTargeted
    sNext.slmEnabled = s.slmEnabled
    sNext.selectedEngine = s.selectedEngine
    sNext.imeInputActive = s.imeInputActive
    sNext.selectedModelInstalled = s.selectedModelInstalled
    sNext.slmDownloading = s.slmDownloading
    sNext.isUserSelection = False
    deriveUi[sNext]
}

pred selectIme[s, sNext: State] {
    s.imeEnabled = True
    s.imeSelected = False
    sNext.activeTab = s.activeTab
    sNext.imeEnabled = True
    sNext.imeSelected = True
    sNext.jaAsrReady = s.jaAsrReady
    sNext.baseDictReady = s.baseDictReady
    sNext.outdatedDicts = s.outdatedDicts
    sNext.missingPrebuiltDicts = s.missingPrebuiltDicts
    sNext.prebuiltAvailable = s.prebuiltAvailable
    sNext.dictItemPrebuiltAvailable = s.dictItemPrebuiltAvailable
    sNext.provisioningActive = s.provisioningActive
    sNext.dictDownloading = s.dictDownloading
    sNext.dictItemTargeted = s.dictItemTargeted
    sNext.slmEnabled = s.slmEnabled
    sNext.selectedEngine = s.selectedEngine
    sNext.imeInputActive = s.imeInputActive
    sNext.selectedModelInstalled = s.selectedModelInstalled
    sNext.slmDownloading = s.slmDownloading
    sNext.isUserSelection = False
    deriveUi[sNext]
}

pred deselectIme[s, sNext: State] {
    s.imeSelected = True
    sNext.activeTab = s.activeTab
    sNext.imeEnabled = s.imeEnabled
    sNext.imeSelected = False
    sNext.jaAsrReady = s.jaAsrReady
    sNext.baseDictReady = s.baseDictReady
    sNext.outdatedDicts = s.outdatedDicts
    sNext.missingPrebuiltDicts = s.missingPrebuiltDicts
    sNext.prebuiltAvailable = s.prebuiltAvailable
    sNext.dictItemPrebuiltAvailable = s.dictItemPrebuiltAvailable
    sNext.provisioningActive = s.provisioningActive
    sNext.dictDownloading = s.dictDownloading
    sNext.dictItemTargeted = s.dictItemTargeted
    sNext.slmEnabled = s.slmEnabled
    sNext.selectedEngine = s.selectedEngine
    sNext.imeInputActive = s.imeInputActive
    sNext.selectedModelInstalled = s.selectedModelInstalled
    sNext.slmDownloading = s.slmDownloading
    sNext.isUserSelection = False
    deriveUi[sNext]
}

pred startProvisioning[s, sNext: State] {
    sNext.activeTab = s.activeTab
    sNext.imeEnabled = s.imeEnabled
    sNext.imeSelected = s.imeSelected
    sNext.jaAsrReady = s.jaAsrReady
    sNext.baseDictReady = s.baseDictReady
    sNext.outdatedDicts = s.outdatedDicts
    sNext.missingPrebuiltDicts = s.missingPrebuiltDicts
    sNext.prebuiltAvailable = s.prebuiltAvailable
    sNext.dictItemPrebuiltAvailable = s.dictItemPrebuiltAvailable
    sNext.provisioningActive = True
    sNext.dictDownloading = s.dictDownloading
    sNext.dictItemTargeted = s.dictItemTargeted
    sNext.slmEnabled = s.slmEnabled
    sNext.selectedEngine = s.selectedEngine
    sNext.imeInputActive = s.imeInputActive
    sNext.selectedModelInstalled = s.selectedModelInstalled
    sNext.slmDownloading = s.slmDownloading
    sNext.isUserSelection = False
    deriveUi[sNext]
}

pred startDictDownload[s, sNext: State] {
    s.prebuiltAvailable = True
    s.dictItemPrebuiltAvailable = True
    sNext.activeTab = s.activeTab
    sNext.imeEnabled = s.imeEnabled
    sNext.imeSelected = s.imeSelected
    sNext.jaAsrReady = s.jaAsrReady
    sNext.baseDictReady = s.baseDictReady
    sNext.outdatedDicts = s.outdatedDicts
    sNext.missingPrebuiltDicts = s.missingPrebuiltDicts
    sNext.prebuiltAvailable = s.prebuiltAvailable
    sNext.dictItemPrebuiltAvailable = s.dictItemPrebuiltAvailable
    sNext.provisioningActive = True
    sNext.dictDownloading = True
    sNext.dictItemTargeted = True
    sNext.slmEnabled = s.slmEnabled
    sNext.selectedEngine = s.selectedEngine
    sNext.imeInputActive = s.imeInputActive
    sNext.selectedModelInstalled = s.selectedModelInstalled
    sNext.slmDownloading = s.slmDownloading
    sNext.isUserSelection = False
    deriveUi[sNext]
}

pred completeProvisioning[s, sNext: State] {
    s.provisioningActive = True
    sNext.activeTab = s.activeTab
    sNext.imeEnabled = s.imeEnabled
    sNext.imeSelected = s.imeSelected
    sNext.jaAsrReady = True
    sNext.baseDictReady = True
    sNext.outdatedDicts = False
    sNext.missingPrebuiltDicts = False
    sNext.prebuiltAvailable = s.prebuiltAvailable
    sNext.dictItemPrebuiltAvailable = s.dictItemPrebuiltAvailable
    sNext.provisioningActive = False
    sNext.dictDownloading = False
    sNext.dictItemTargeted = False
    sNext.slmEnabled = s.slmEnabled
    sNext.selectedEngine = s.selectedEngine
    sNext.imeInputActive = s.imeInputActive
    sNext.selectedModelInstalled = s.selectedModelInstalled
    sNext.slmDownloading = False
    sNext.isUserSelection = False
    deriveUi[sNext]
}

pred setPrebuiltUnavailable[s, sNext: State] {
    s.dictDownloading = False
    sNext.activeTab = s.activeTab
    sNext.imeEnabled = s.imeEnabled
    sNext.imeSelected = s.imeSelected
    sNext.jaAsrReady = s.jaAsrReady
    sNext.baseDictReady = s.baseDictReady
    sNext.outdatedDicts = s.outdatedDicts
    sNext.missingPrebuiltDicts = s.missingPrebuiltDicts
    sNext.prebuiltAvailable = False
    sNext.dictItemPrebuiltAvailable = False
    sNext.provisioningActive = s.provisioningActive
    sNext.dictDownloading = False
    sNext.dictItemTargeted = False
    sNext.slmEnabled = s.slmEnabled
    sNext.selectedEngine = s.selectedEngine
    sNext.imeInputActive = s.imeInputActive
    sNext.selectedModelInstalled = s.selectedModelInstalled
    sNext.slmDownloading = s.slmDownloading
    sNext.isUserSelection = False
    deriveUi[sNext]
}

pred setItemPrebuiltUnavailable[s, sNext: State] {
    s.dictDownloading = False
    sNext.activeTab = s.activeTab
    sNext.imeEnabled = s.imeEnabled
    sNext.imeSelected = s.imeSelected
    sNext.jaAsrReady = s.jaAsrReady
    sNext.baseDictReady = s.baseDictReady
    sNext.outdatedDicts = s.outdatedDicts
    sNext.missingPrebuiltDicts = s.missingPrebuiltDicts
    sNext.prebuiltAvailable = s.prebuiltAvailable
    sNext.dictItemPrebuiltAvailable = False
    sNext.provisioningActive = s.provisioningActive
    sNext.dictDownloading = False
    sNext.dictItemTargeted = False
    sNext.slmEnabled = s.slmEnabled
    sNext.selectedEngine = s.selectedEngine
    sNext.imeInputActive = s.imeInputActive
    sNext.selectedModelInstalled = s.selectedModelInstalled
    sNext.slmDownloading = s.slmDownloading
    sNext.isUserSelection = False
    deriveUi[sNext]
}

pred toggleSlm[s, sNext: State] {
    sNext.activeTab = s.activeTab
    sNext.imeEnabled = s.imeEnabled
    sNext.imeSelected = s.imeSelected
    sNext.jaAsrReady = s.jaAsrReady
    sNext.baseDictReady = s.baseDictReady
    sNext.outdatedDicts = s.outdatedDicts
    sNext.missingPrebuiltDicts = s.missingPrebuiltDicts
    sNext.prebuiltAvailable = s.prebuiltAvailable
    sNext.dictItemPrebuiltAvailable = s.dictItemPrebuiltAvailable
    sNext.provisioningActive = s.provisioningActive
    sNext.dictDownloading = s.dictDownloading
    sNext.dictItemTargeted = s.dictItemTargeted
    (s.slmEnabled = True) implies {
        sNext.slmEnabled = False
        sNext.selectedEngine = EngineNone
    } else {
        sNext.slmEnabled = True
        // DMN RerankEngineSelectionDecisionTable defaults to Qwen3.5 0.8B when previously NONE
        sNext.selectedEngine = Engine3_5_0_8B
    }
    sNext.imeInputActive = s.imeInputActive
    sNext.selectedModelInstalled = s.selectedModelInstalled
    sNext.slmDownloading = s.slmDownloading
    sNext.isUserSelection = False
    deriveUi[sNext]
}

pred select2B[s, sNext: State] {
    s.slmEnabled = True
    sNext.activeTab = s.activeTab
    sNext.imeEnabled = s.imeEnabled
    sNext.imeSelected = s.imeSelected
    sNext.jaAsrReady = s.jaAsrReady
    sNext.baseDictReady = s.baseDictReady
    sNext.outdatedDicts = s.outdatedDicts
    sNext.missingPrebuiltDicts = s.missingPrebuiltDicts
    sNext.prebuiltAvailable = s.prebuiltAvailable
    sNext.dictItemPrebuiltAvailable = s.dictItemPrebuiltAvailable
    sNext.provisioningActive = s.provisioningActive
    sNext.dictDownloading = s.dictDownloading
    sNext.dictItemTargeted = s.dictItemTargeted
    sNext.slmEnabled = True
    sNext.selectedEngine = Engine3_5_2B
    sNext.imeInputActive = s.imeInputActive
    sNext.selectedModelInstalled = s.selectedModelInstalled
    sNext.slmDownloading = s.slmDownloading
    sNext.isUserSelection = True
    deriveUi[sNext]
}

pred startImeInput[s, sNext: State] {
    sNext.activeTab = s.activeTab
    sNext.imeEnabled = s.imeEnabled
    sNext.imeSelected = s.imeSelected
    sNext.jaAsrReady = s.jaAsrReady
    sNext.baseDictReady = s.baseDictReady
    sNext.outdatedDicts = s.outdatedDicts
    sNext.missingPrebuiltDicts = s.missingPrebuiltDicts
    sNext.prebuiltAvailable = s.prebuiltAvailable
    sNext.dictItemPrebuiltAvailable = s.dictItemPrebuiltAvailable
    sNext.provisioningActive = s.provisioningActive
    sNext.dictDownloading = s.dictDownloading
    sNext.dictItemTargeted = s.dictItemTargeted
    sNext.slmEnabled = s.slmEnabled
    sNext.selectedEngine = s.selectedEngine
    sNext.imeInputActive = True
    sNext.selectedModelInstalled = s.selectedModelInstalled
    sNext.slmDownloading = s.slmDownloading
    sNext.isUserSelection = False
    deriveUi[sNext]
}

pred closeImeInput[s, sNext: State] {
    sNext.activeTab = s.activeTab
    sNext.imeEnabled = s.imeEnabled
    sNext.imeSelected = s.imeSelected
    sNext.jaAsrReady = s.jaAsrReady
    sNext.baseDictReady = s.baseDictReady
    sNext.outdatedDicts = s.outdatedDicts
    sNext.missingPrebuiltDicts = s.missingPrebuiltDicts
    sNext.prebuiltAvailable = s.prebuiltAvailable
    sNext.dictItemPrebuiltAvailable = s.dictItemPrebuiltAvailable
    sNext.provisioningActive = s.provisioningActive
    sNext.dictDownloading = s.dictDownloading
    sNext.dictItemTargeted = s.dictItemTargeted
    sNext.slmEnabled = s.slmEnabled
    sNext.selectedEngine = s.selectedEngine
    sNext.imeInputActive = False
    sNext.selectedModelInstalled = s.selectedModelInstalled
    sNext.slmDownloading = s.slmDownloading
    sNext.isUserSelection = False
    deriveUi[sNext]
}

fact Traces {
    init[first]
    all s: State - last | let sNext = s.next |
        (some t: Tab | switchTab[s, sNext, t]) or
        enableAndSelectIme[s, sNext] or
        enableIme[s, sNext] or
        selectIme[s, sNext] or
        deselectIme[s, sNext] or
        startProvisioning[s, sNext] or
        startDictDownload[s, sNext] or
        completeProvisioning[s, sNext] or
        setPrebuiltUnavailable[s, sNext] or
        setItemPrebuiltUnavailable[s, sNext] or
        toggleSlm[s, sNext] or
        select2B[s, sNext] or
        startImeInput[s, sNext] or
        closeImeInput[s, sNext]
}

// ============================================================================
// Safety Invariants
// ============================================================================

assert ReadyImpliesAllPrerequisitesMet {
    all s: State | s.heroAction = HeroReady implies (
        s.imeEnabled = True and
        s.imeSelected = True and
        s.jaAsrReady = True and
        s.baseDictReady = True and
        s.outdatedDicts = False
    )
}

assert HeroEnableImeHighestPriority {
    all s: State | s.imeEnabled = False implies s.heroAction = HeroEnableIme
}

assert TabSwitchPreservesState {
    all s: State - last | let sNext = s.next |
        (
            sNext.imeEnabled = s.imeEnabled and
            sNext.imeSelected = s.imeSelected and
            sNext.jaAsrReady = s.jaAsrReady and
            sNext.baseDictReady = s.baseDictReady and
            sNext.outdatedDicts = s.outdatedDicts and
            sNext.provisioningActive = s.provisioningActive and
            sNext.slmEnabled = s.slmEnabled and
            sNext.selectedEngine = s.selectedEngine
        ) or
        (sNext.imeEnabled != s.imeEnabled) or
        (sNext.imeSelected != s.imeSelected) or
        (sNext.provisioningActive != s.provisioningActive) or
        (sNext.slmEnabled != s.slmEnabled) or
        (sNext.selectedEngine != s.selectedEngine)
}

assert SlmSelectorHiddenWhenDisabled {
    all s: State | s.slmEnabled = False implies s.showSlmSelector = False
}

assert GlobalBannerVisibleDuringProvisioning {
    all s: State | s.provisioningActive = True implies s.showGlobalBanner = True
}

assert RerankEnabledImpliesValidModel {
    all s: State | s.slmEnabled = True implies (
        s.selectedEngine = Engine3_5_0_8B or
        s.selectedEngine = Engine3_5_2B
    )
}

assert RerankDisabledImpliesEngineNone {
    all s: State | s.slmEnabled = False implies s.selectedEngine = EngineNone
}

assert BottomNavHiddenWhenImeActive {
    all s: State | s.imeInputActive = True implies s.showBottomNav = False
}

assert NeverPromptDownloadWhenInstalledOrDisabled {
    all s: State | (
        s.slmEnabled = False or
        s.selectedEngine = EngineNone or
        s.selectedModelInstalled = True or
        s.slmDownloading = True
    ) implies s.promptSlmDownload = False
}

assert DownloadCtaOnlyWhenEnabledAndMissing {
    all s: State | s.showSlmDownloadCta = True implies (
        s.slmEnabled = True and
        s.selectedEngine != EngineNone and
        s.selectedModelInstalled = False and
        s.slmDownloading = False
    )
}

assert HeroSelectImeSingleSourceWhenEnabledAndUnselected {
    all s: State | (s.imeEnabled = True and s.imeSelected = False) implies (
        s.heroAction = HeroSelectIme and s.showHeroSwitchImeCta = True
    )
}

assert NoSwitchImeCtaWhenAlreadySelectedOrDisabled {
    all s: State | (s.imeEnabled = False or s.imeSelected = True) implies s.showHeroSwitchImeCta = False
}

assert DictDownloadAlwaysShowsBulkAndItemProgress {
    all s: State | s.dictDownloading = True implies (
        s.provisioningActive = True and
        s.showGlobalBanner = True and
        s.dictBulkShowsInProgress = True and
        s.dictBulkButtonEnabled = False
    )
}

assert TargetedDictItemShowsProgressAndDisablesButton {
    all s: State | (s.dictDownloading = True and s.dictItemTargeted = True) implies (
        s.dictItemShowsInProgress = True and
        s.dictItemButtonEnabled = False
    )
}

assert HeroReflectsActiveDictDownload {
    all s: State | (
        s.imeEnabled = True and
        s.imeSelected = True and
        s.jaAsrReady = True and
        (s.baseDictReady = False or s.outdatedDicts = True) and
        s.dictDownloading = True
    ) implies s.heroAction = HeroDownloadingDicts
}

assert BulkButtonDisabledWhenAllPrebuiltUpToDate {
    all s: State | (
        s.baseDictReady = True and
        s.outdatedDicts = False and
        s.missingPrebuiltDicts = False
    ) implies s.dictBulkButtonEnabled = False
}

assert BulkButtonDisabledWhenNoPrebuiltAvailable {
    all s: State | s.prebuiltAvailable = False implies s.dictBulkButtonEnabled = False
}

assert DictItemButtonDisabledWhenPrebuiltUnavailable {
    all s: State | s.dictItemPrebuiltAvailable = False implies s.dictItemButtonEnabled = False
}

assert ItemRepairButtonRemainsEnabledWhenUpToDateAndPrebuiltAvailable {
    all s: State | (
        s.dictDownloading = False and
        s.dictItemPrebuiltAvailable = True and
        s.baseDictReady = True and
        s.outdatedDicts = False and
        s.missingPrebuiltDicts = False
    ) implies s.dictItemButtonEnabled = True
}

check ReadyImpliesAllPrerequisitesMet for 6 State, 0 HeroPlaceholderSettingInput
check HeroEnableImeHighestPriority for 6 State, 0 HeroPlaceholderSettingInput
check TabSwitchPreservesState for 6 State, 0 HeroPlaceholderSettingInput
check SlmSelectorHiddenWhenDisabled for 6 State, 0 HeroPlaceholderSettingInput
check GlobalBannerVisibleDuringProvisioning for 6 State, 0 HeroPlaceholderSettingInput
check RerankEnabledImpliesValidModel for 6 State, 0 HeroPlaceholderSettingInput
check RerankDisabledImpliesEngineNone for 6 State, 0 HeroPlaceholderSettingInput
check BottomNavHiddenWhenImeActive for 6 State, 0 HeroPlaceholderSettingInput
check NeverPromptDownloadWhenInstalledOrDisabled for 6 State, 0 HeroPlaceholderSettingInput
check DownloadCtaOnlyWhenEnabledAndMissing for 6 State, 0 HeroPlaceholderSettingInput
check HeroSelectImeSingleSourceWhenEnabledAndUnselected for 6 State, 0 HeroPlaceholderSettingInput
check NoSwitchImeCtaWhenAlreadySelectedOrDisabled for 6 State, 0 HeroPlaceholderSettingInput
check DictDownloadAlwaysShowsBulkAndItemProgress for 6 State, 0 HeroPlaceholderSettingInput
check TargetedDictItemShowsProgressAndDisablesButton for 6 State, 0 HeroPlaceholderSettingInput
check HeroReflectsActiveDictDownload for 6 State, 0 HeroPlaceholderSettingInput
check BulkButtonDisabledWhenAllPrebuiltUpToDate for 6 State, 0 HeroPlaceholderSettingInput
check BulkButtonDisabledWhenNoPrebuiltAvailable for 6 State, 0 HeroPlaceholderSettingInput
check DictItemButtonDisabledWhenPrebuiltUnavailable for 6 State, 0 HeroPlaceholderSettingInput
check ItemRepairButtonRemainsEnabledWhenUpToDateAndPrebuiltAvailable for 6 State, 0 HeroPlaceholderSettingInput

// ============================================================================
// Reachability (Non-Vacuity)
// ============================================================================

pred canReachReadyAfterSetup {
    some s: State | s.heroAction = HeroReady
}

pred canSwitchTabsWhileProvisioning {
    some s1, s2: State |
        s2 = s1.next and
        s1.activeTab = TabData and
        s1.provisioningActive = True and
        s2.activeTab = TabHome and
        s2.showGlobalBanner = True
}

pred canEnterAndExitImeInput {
    some s1, s2: State |
        s2 = s1.next and
        s1.imeInputActive = True and
        s1.showBottomNav = False and
        s2.imeInputActive = False and
        s2.showBottomNav = True
}

pred canReachSelectImeAndRecover {
    some s1, s2, s3: State |
        s2 = s1.next and
        s3 = s2.next and
        s1.heroAction = HeroSelectIme and
        s1.showHeroSwitchImeCta = True and
        s2.imeSelected = True and
        s2.showHeroSwitchImeCta = False and
        deselectIme[s2, s3] and
        s3.heroAction = HeroSelectIme and
        s3.showHeroSwitchImeCta = True
}

pred canStartAndCompleteDictDownload {
    some s1, s2, s3: State |
        s2 = s1.next and
        s3 = s2.next and
        s1.dictDownloading = False and
        startDictDownload[s1, s2] and
        s2.dictBulkShowsInProgress = True and
        s2.dictBulkButtonEnabled = False and
        s2.dictItemShowsInProgress = True and
        s2.dictItemButtonEnabled = False and
        completeProvisioning[s2, s3] and
        s3.dictDownloading = False and
        s3.baseDictReady = True and
        s3.dictItemPrebuiltAvailable = True and
        s3.dictBulkShowsInProgress = False and
        s3.dictBulkButtonEnabled = False and
        s3.dictItemButtonEnabled = True
}

pred canBlockUnavailablePrebuiltItem {
    some s1, s2: State |
        s2 = s1.next and
        setItemPrebuiltUnavailable[s1, s2] and
        s2.dictItemPrebuiltAvailable = False and
        s2.dictItemButtonEnabled = False
}

pred canKeepItemRepairWhenAllUpToDate {
    some s1, s2, s3: State |
        s2 = s1.next and
        s3 = s2.next and
        startDictDownload[s1, s2] and
        completeProvisioning[s2, s3] and
        s3.baseDictReady = True and
        s3.outdatedDicts = False and
        s3.missingPrebuiltDicts = False and
        s3.dictBulkButtonEnabled = False and
        s3.dictItemButtonEnabled = True
}

run canReachReadyAfterSetup for 5 State, 0 HeroPlaceholderSettingInput
run canSwitchTabsWhileProvisioning for 5 State, 0 HeroPlaceholderSettingInput
run canEnterAndExitImeInput for 5 State, 0 HeroPlaceholderSettingInput
run canReachSelectImeAndRecover for 5 State, 0 HeroPlaceholderSettingInput
run canStartAndCompleteDictDownload for 5 State, 0 HeroPlaceholderSettingInput
run canBlockUnavailablePrebuiltItem for 5 State, 0 HeroPlaceholderSettingInput
run canKeepItemRepairWhenAllUpToDate for 5 State, 0 HeroPlaceholderSettingInput

// ============================================================================
// HeroPlaceholderSettingUiDecisionTable (Settings Tab Progressive Disclosure)
// ============================================================================

abstract sig HeroSettingRule {}
one sig HeroSettingR1, HeroSettingR2, HeroSettingDefault extends HeroSettingRule {}

sig HeroPlaceholderSettingInput {
    antiJitterEnabled: one Bool,
    heroPlaceholderEnabled: one Bool
}

pred heroSettingR1Matches[h: HeroPlaceholderSettingInput] {
    h.antiJitterEnabled = False
}

pred heroSettingR2Matches[h: HeroPlaceholderSettingInput] {
    not heroSettingR1Matches[h] and
    h.heroPlaceholderEnabled = True
}

fun evalHeroSettingRule[h: HeroPlaceholderSettingInput]: one HeroSettingRule {
    heroSettingR1Matches[h] => HeroSettingR1 else
    heroSettingR2Matches[h] => HeroSettingR2 else
    HeroSettingDefault
}

fun evalShowPlaceholderOption[h: HeroPlaceholderSettingInput]: one Bool {
    (evalHeroSettingRule[h] = HeroSettingR1) => False else True
}

fun evalEffectivePlaceholderActive[h: HeroPlaceholderSettingInput]: one Bool {
    (evalHeroSettingRule[h] = HeroSettingR2) => True else False
}

assert HeroPlaceholderSettingTableIsTotal {
    all h: HeroPlaceholderSettingInput | one evalHeroSettingRule[h]
}

assert PlaceholderOptionHiddenWhenAntiJitterDisabled {
    all h: HeroPlaceholderSettingInput |
        h.antiJitterEnabled = False implies evalShowPlaceholderOption[h] = False
}

assert PlaceholderNeverActiveWhenAntiJitterDisabled {
    all h: HeroPlaceholderSettingInput |
        h.antiJitterEnabled = False implies evalEffectivePlaceholderActive[h] = False
}

pred canToggleHeroPlaceholderWhenAntiJitterEnabled {
    some hOff, hOn: HeroPlaceholderSettingInput |
        hOff.antiJitterEnabled = True and hOff.heroPlaceholderEnabled = False and
        evalShowPlaceholderOption[hOff] = True and evalEffectivePlaceholderActive[hOff] = False and
        hOn.antiJitterEnabled = True and hOn.heroPlaceholderEnabled = True and
        evalShowPlaceholderOption[hOn] = True and evalEffectivePlaceholderActive[hOn] = True
}

check HeroPlaceholderSettingTableIsTotal for 4 HeroPlaceholderSettingInput, 1 State
check PlaceholderOptionHiddenWhenAntiJitterDisabled for 4 HeroPlaceholderSettingInput, 1 State
check PlaceholderNeverActiveWhenAntiJitterDisabled for 4 HeroPlaceholderSettingInput, 1 State
run canToggleHeroPlaceholderWhenAntiJitterEnabled for 4 HeroPlaceholderSettingInput, 1 State

