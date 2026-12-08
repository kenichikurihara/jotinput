package com.example.myasr.context.ime.domain

import com.example.myasr.shared.domain.dmn.DecisionTable
import com.example.myasr.shared.domain.dmn.DecisionTrace
import com.example.myasr.shared.domain.dmn.HitPolicy
import com.example.myasr.shared.domain.dmn.decisionTable

/**
 * Pure-domain DMN decision model for BC-7 (IME Session & Keyboard UI) governing
 * classification and bidirectional synchronization between Android OS [InputMethodSubtype]
 * (`ja_JP` Japanese 12-key flick / `en_US` English QWERTY ASCII-capable) and JotInput's
 * keyboard mode (`KANA` / `QWERTY` / `QWERTY_SYMBOLS` / `NUMBER`).
 *
 * Intentionally free of `android.*`, `.presentation.`, and `.infrastructure.` imports.
 */
object ImeSubtypeDecisionModel {

    enum class ImeSubtypeKind(
        val subtypeId: Int,
        val locale: String,
        val languageTag: String,
        val layoutSet: String,
        val isAsciiCapable: Boolean
    ) {
        JAPANESE_KANA(
            subtypeId = 0x4A4F5401,
            locale = "ja_JP",
            languageTag = "ja-JP",
            layoutSet = "flick",
            isAsciiCapable = false
        ),
        ENGLISH_QWERTY(
            subtypeId = 0x4A4F5402,
            locale = "en_US",
            languageTag = "en-US",
            layoutSet = "qwerty",
            isAsciiCapable = true
        )
    }

    enum class ImeKeyboardMode {
        KANA,
        QWERTY,
        QWERTY_SYMBOLS,
        NUMBER
    }

    enum class PrimaryKeyboardMode {
        KANA,
        QWERTY
    }

    data class InitialModeInput(
        val isAsciiForcedField: Boolean,
        val osSubtype: ImeSubtypeKind?,
        val bothSubtypesEnabledInOs: Boolean,
        val osSubtypeChangedSinceLastStart: Boolean,
        val hasSavedMode: Boolean,
        val savedMode: PrimaryKeyboardMode,
        val restarting: Boolean,
        val currentMode: ImeKeyboardMode
    )

    data class InitialModeDecision(
        val targetMode: ImeKeyboardMode,
        val persistMode: Boolean
    )

    data class OsSubtypeChangeInput(
        val newSubtype: ImeSubtypeKind?,
        val previousSubtype: ImeSubtypeKind?,
        val currentMode: ImeKeyboardMode,
        val isAsciiForcedField: Boolean
    )

    data class OsSubtypeChangeDecision(
        val shouldSwitchMode: Boolean,
        val targetMode: ImeKeyboardMode?,
        val persistMode: Boolean
    )

    data class ModeToOsSubtypeSyncInput(
        val newMode: ImeKeyboardMode,
        val currentOsSubtype: ImeSubtypeKind?,
        val isJapaneseSubtypeEnabled: Boolean,
        val isEnglishSubtypeEnabled: Boolean
    )

    data class ModeToOsSubtypeSyncDecision(
        val shouldSyncOsSubtype: Boolean,
        val targetSubtype: ImeSubtypeKind?
    )

    /**
     * Classifies an Android OS subtype descriptor (extracted by the IME service layer)
     * into JotInput's canonical [ImeSubtypeKind], or `null` if unknown.
     */
    fun classifySubtype(
        locale: String?,
        languageTag: String?,
        extraValue: String?,
        isAsciiCapable: Boolean
    ): ImeSubtypeKind? {
        if (!extraValue.isNullOrBlank()) {
            val tokens = extraValue.split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            for (token in tokens) {
                if (token.equals("KeyboardLayoutSet=qwerty", ignoreCase = true)) {
                    return ImeSubtypeKind.ENGLISH_QWERTY
                }
                if (token.equals("KeyboardLayoutSet=flick", ignoreCase = true)) {
                    return ImeSubtypeKind.JAPANESE_KANA
                }
            }
        }

        val normTag = languageTag?.trim()?.lowercase().orEmpty()
        if (normTag.startsWith("en")) {
            return ImeSubtypeKind.ENGLISH_QWERTY
        }
        if (normTag.startsWith("ja")) {
            return ImeSubtypeKind.JAPANESE_KANA
        }

        val normLocale = locale?.trim()?.lowercase().orEmpty()
        if (normLocale.startsWith("en")) {
            return ImeSubtypeKind.ENGLISH_QWERTY
        }
        if (normLocale.startsWith("ja")) {
            return ImeSubtypeKind.JAPANESE_KANA
        }

        if (isAsciiCapable) {
            return ImeSubtypeKind.ENGLISH_QWERTY
        }

        return null
    }

    val initialModeResolutionTable: DecisionTable<InitialModeInput, InitialModeDecision> =
        decisionTable(
            name = "ImeInitialModeResolutionPolicy",
            hitPolicy = HitPolicy.FIRST
        ) {
            rule(
                id = "INIT_MODE_R1",
                description = "Password or IME_FLAG_FORCE_ASCII field always opens in QWERTY without overwriting saved mode"
            ) {
                `when` { it.isAsciiForcedField }
                thenValue(
                    InitialModeDecision(
                        targetMode = ImeKeyboardMode.QWERTY,
                        persistMode = false
                    )
                )
            }

            rule(
                id = "INIT_MODE_R2",
                description = "Preserve temporary QWERTY_SYMBOLS overlay across editor restarts unless OS subtype switched to Japanese"
            ) {
                `when` {
                    it.restarting &&
                        it.currentMode == ImeKeyboardMode.QWERTY_SYMBOLS &&
                        it.osSubtype != ImeSubtypeKind.JAPANESE_KANA
                }
                thenValue(
                    InitialModeDecision(
                        targetMode = ImeKeyboardMode.QWERTY_SYMBOLS,
                        persistMode = false
                    )
                )
            }

            rule(
                id = "INIT_MODE_R3",
                description = "Preserve temporary NUMBER overlay across editor restarts unless OS subtype switched to English"
            ) {
                `when` {
                    it.restarting &&
                        it.currentMode == ImeKeyboardMode.NUMBER &&
                        it.osSubtype != ImeSubtypeKind.ENGLISH_QWERTY
                }
                thenValue(
                    InitialModeDecision(
                        targetMode = ImeKeyboardMode.NUMBER,
                        persistMode = false
                    )
                )
            }

            rule(
                id = "INIT_MODE_R4",
                description = "Use English QWERTY when OS subtype is en_US and authoritative (dual-enabled, changed, or no saved mode)"
            ) {
                `when` {
                    it.osSubtype == ImeSubtypeKind.ENGLISH_QWERTY &&
                        (it.bothSubtypesEnabledInOs || it.osSubtypeChangedSinceLastStart || !it.hasSavedMode)
                }
                thenValue(
                    InitialModeDecision(
                        targetMode = ImeKeyboardMode.QWERTY,
                        persistMode = true
                    )
                )
            }

            rule(
                id = "INIT_MODE_R5",
                description = "Use Japanese KANA when OS subtype is ja_JP and authoritative (dual-enabled, changed, or no saved mode)"
            ) {
                `when` {
                    it.osSubtype == ImeSubtypeKind.JAPANESE_KANA &&
                        (it.bothSubtypesEnabledInOs || it.osSubtypeChangedSinceLastStart || !it.hasSavedMode)
                }
                thenValue(
                    InitialModeDecision(
                        targetMode = ImeKeyboardMode.KANA,
                        persistMode = true
                    )
                )
            }

            rule(
                id = "INIT_MODE_R6",
                description = "Respect user's saved QWERTY mode on single-subtype OS setups"
            ) {
                `when` { it.savedMode == PrimaryKeyboardMode.QWERTY }
                thenValue(
                    InitialModeDecision(
                        targetMode = ImeKeyboardMode.QWERTY,
                        persistMode = false
                    )
                )
            }

            rule(
                id = "INIT_MODE_DEFAULT",
                description = "Default to Japanese KANA flick mode"
            ) {
                `when` { true }
                thenValue(
                    InitialModeDecision(
                        targetMode = ImeKeyboardMode.KANA,
                        persistMode = false
                    )
                )
            }
        }

    val osSubtypeChangeTable: DecisionTable<OsSubtypeChangeInput, OsSubtypeChangeDecision> =
        decisionTable(
            name = "ImeOsSubtypeChangePolicy",
            hitPolicy = HitPolicy.FIRST
        ) {
            rule(
                id = "SUBTYPE_CHG_R1",
                description = "Ignore unrecognized or null OS subtype updates"
            ) {
                `when` { it.newSubtype == null }
                thenValue(
                    OsSubtypeChangeDecision(
                        shouldSwitchMode = false,
                        targetMode = null,
                        persistMode = false
                    )
                )
            }

            rule(
                id = "SUBTYPE_CHG_R2",
                description = "No-op when OS reports ENGLISH_QWERTY while keyboard is already in QWERTY or QWERTY_SYMBOLS"
            ) {
                `when` {
                    it.newSubtype == ImeSubtypeKind.ENGLISH_QWERTY &&
                        (it.currentMode == ImeKeyboardMode.QWERTY || it.currentMode == ImeKeyboardMode.QWERTY_SYMBOLS)
                }
                thenValue(
                    OsSubtypeChangeDecision(
                        shouldSwitchMode = false,
                        targetMode = null,
                        persistMode = false
                    )
                )
            }

            rule(
                id = "SUBTYPE_CHG_R3",
                description = "Never switch away from QWERTY to KANA while editing an ASCII-forced/password field"
            ) {
                `when` { it.newSubtype == ImeSubtypeKind.JAPANESE_KANA && it.isAsciiForcedField }
                thenValue(
                    OsSubtypeChangeDecision(
                        shouldSwitchMode = false,
                        targetMode = null,
                        persistMode = false
                    )
                )
            }

            rule(
                id = "SUBTYPE_CHG_R4",
                description = "No-op when OS reports JAPANESE_KANA while keyboard is already in KANA"
            ) {
                `when` { it.newSubtype == ImeSubtypeKind.JAPANESE_KANA && it.currentMode == ImeKeyboardMode.KANA }
                thenValue(
                    OsSubtypeChangeDecision(
                        shouldSwitchMode = false,
                        targetMode = null,
                        persistMode = false
                    )
                )
            }

            rule(
                id = "SUBTYPE_CHG_R5",
                description = "Preserve temporary NUMBER overlay when OS echoes the already-active JAPANESE_KANA subtype"
            ) {
                `when` {
                    it.newSubtype == ImeSubtypeKind.JAPANESE_KANA &&
                        it.currentMode == ImeKeyboardMode.NUMBER &&
                        it.previousSubtype == ImeSubtypeKind.JAPANESE_KANA
                }
                thenValue(
                    OsSubtypeChangeDecision(
                        shouldSwitchMode = false,
                        targetMode = null,
                        persistMode = false
                    )
                )
            }

            rule(
                id = "SUBTYPE_CHG_R6_FORCED",
                description = "Switch to QWERTY when OS changes to ENGLISH_QWERTY in ASCII-forced field without overwriting saved mode"
            ) {
                `when` { it.newSubtype == ImeSubtypeKind.ENGLISH_QWERTY && it.isAsciiForcedField }
                thenValue(
                    OsSubtypeChangeDecision(
                        shouldSwitchMode = true,
                        targetMode = ImeKeyboardMode.QWERTY,
                        persistMode = false
                    )
                )
            }

            rule(
                id = "SUBTYPE_CHG_R6_NORMAL",
                description = "Switch to QWERTY and persist when OS changes to ENGLISH_QWERTY"
            ) {
                `when` { it.newSubtype == ImeSubtypeKind.ENGLISH_QWERTY }
                thenValue(
                    OsSubtypeChangeDecision(
                        shouldSwitchMode = true,
                        targetMode = ImeKeyboardMode.QWERTY,
                        persistMode = true
                    )
                )
            }

            rule(
                id = "SUBTYPE_CHG_R7",
                description = "Switch to KANA and persist when OS changes to JAPANESE_KANA"
            ) {
                `when` { it.newSubtype == ImeSubtypeKind.JAPANESE_KANA }
                thenValue(
                    OsSubtypeChangeDecision(
                        shouldSwitchMode = true,
                        targetMode = ImeKeyboardMode.KANA,
                        persistMode = true
                    )
                )
            }

            rule(
                id = "SUBTYPE_CHG_DEFAULT",
                description = "Fallback no-op for unhandled subtype transitions"
            ) {
                `when` { true }
                thenValue(
                    OsSubtypeChangeDecision(
                        shouldSwitchMode = false,
                        targetMode = null,
                        persistMode = false
                    )
                )
            }
        }

    val modeToOsSubtypeSyncTable: DecisionTable<ModeToOsSubtypeSyncInput, ModeToOsSubtypeSyncDecision> =
        decisionTable(
            name = "ImeModeToOsSubtypeSyncPolicy",
            hitPolicy = HitPolicy.FIRST
        ) {
            rule(
                id = "SYNC_OS_R1",
                description = "Temporary symbol/number overlays never trigger OS subtype switching"
            ) {
                `when` {
                    it.newMode == ImeKeyboardMode.QWERTY_SYMBOLS ||
                        it.newMode == ImeKeyboardMode.NUMBER
                }
                thenValue(
                    ModeToOsSubtypeSyncDecision(
                        shouldSyncOsSubtype = false,
                        targetSubtype = null
                    )
                )
            }

            rule(
                id = "SYNC_OS_R2",
                description = "Do not request switch to ENGLISH_QWERTY when en_US subtype is not enabled in OS"
            ) {
                `when` { it.newMode == ImeKeyboardMode.QWERTY && !it.isEnglishSubtypeEnabled }
                thenValue(
                    ModeToOsSubtypeSyncDecision(
                        shouldSyncOsSubtype = false,
                        targetSubtype = null
                    )
                )
            }

            rule(
                id = "SYNC_OS_R3",
                description = "Do not request switch to JAPANESE_KANA when ja_JP subtype is not enabled in OS"
            ) {
                `when` { it.newMode == ImeKeyboardMode.KANA && !it.isJapaneseSubtypeEnabled }
                thenValue(
                    ModeToOsSubtypeSyncDecision(
                        shouldSyncOsSubtype = false,
                        targetSubtype = null
                    )
                )
            }

            rule(
                id = "SYNC_OS_R4",
                description = "Skip OS sync when ENGLISH_QWERTY subtype is already active"
            ) {
                `when` {
                    it.newMode == ImeKeyboardMode.QWERTY &&
                        it.currentOsSubtype == ImeSubtypeKind.ENGLISH_QWERTY
                }
                thenValue(
                    ModeToOsSubtypeSyncDecision(
                        shouldSyncOsSubtype = false,
                        targetSubtype = null
                    )
                )
            }

            rule(
                id = "SYNC_OS_R5",
                description = "Skip OS sync when JAPANESE_KANA subtype is already active"
            ) {
                `when` {
                    it.newMode == ImeKeyboardMode.KANA &&
                        it.currentOsSubtype == ImeSubtypeKind.JAPANESE_KANA
                }
                thenValue(
                    ModeToOsSubtypeSyncDecision(
                        shouldSyncOsSubtype = false,
                        targetSubtype = null
                    )
                )
            }

            rule(
                id = "SYNC_OS_R6",
                description = "Sync OS subtype to ENGLISH_QWERTY when user switches to QWERTY"
            ) {
                `when` { it.newMode == ImeKeyboardMode.QWERTY }
                thenValue(
                    ModeToOsSubtypeSyncDecision(
                        shouldSyncOsSubtype = true,
                        targetSubtype = ImeSubtypeKind.ENGLISH_QWERTY
                    )
                )
            }

            rule(
                id = "SYNC_OS_R7",
                description = "Sync OS subtype to JAPANESE_KANA when user switches to KANA"
            ) {
                `when` { it.newMode == ImeKeyboardMode.KANA }
                thenValue(
                    ModeToOsSubtypeSyncDecision(
                        shouldSyncOsSubtype = true,
                        targetSubtype = ImeSubtypeKind.JAPANESE_KANA
                    )
                )
            }

            rule(
                id = "SYNC_OS_DEFAULT",
                description = "Default no-op sync policy"
            ) {
                `when` { true }
                thenValue(
                    ModeToOsSubtypeSyncDecision(
                        shouldSyncOsSubtype = false,
                        targetSubtype = null
                    )
                )
            }
        }

    fun decideInitialMode(input: InitialModeInput): InitialModeDecision =
        initialModeResolutionTable.evaluate(input)

    fun decideInitialModeWithTrace(input: InitialModeInput): DecisionTrace<InitialModeDecision> =
        initialModeResolutionTable.evaluateWithTrace(input)

    fun decideModeOnOsSubtypeChanged(input: OsSubtypeChangeInput): OsSubtypeChangeDecision =
        osSubtypeChangeTable.evaluate(input)

    fun decideModeOnOsSubtypeChangedWithTrace(
        input: OsSubtypeChangeInput
    ): DecisionTrace<OsSubtypeChangeDecision> =
        osSubtypeChangeTable.evaluateWithTrace(input)

    fun decideModeToOsSubtypeSync(input: ModeToOsSubtypeSyncInput): ModeToOsSubtypeSyncDecision =
        modeToOsSubtypeSyncTable.evaluate(input)

    fun decideModeToOsSubtypeSyncWithTrace(
        input: ModeToOsSubtypeSyncInput
    ): DecisionTrace<ModeToOsSubtypeSyncDecision> =
        modeToOsSubtypeSyncTable.evaluateWithTrace(input)
}
