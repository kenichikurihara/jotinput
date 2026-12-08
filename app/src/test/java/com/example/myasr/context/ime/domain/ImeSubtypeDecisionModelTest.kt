package com.example.myasr.context.ime.domain

import com.example.myasr.context.ime.domain.ImeSubtypeDecisionModel.ImeKeyboardMode
import com.example.myasr.context.ime.domain.ImeSubtypeDecisionModel.ImeSubtypeKind
import com.example.myasr.context.ime.domain.ImeSubtypeDecisionModel.InitialModeInput
import com.example.myasr.context.ime.domain.ImeSubtypeDecisionModel.ModeToOsSubtypeSyncInput
import com.example.myasr.context.ime.domain.ImeSubtypeDecisionModel.OsSubtypeChangeInput
import com.example.myasr.context.ime.domain.ImeSubtypeDecisionModel.PrimaryKeyboardMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ImeSubtypeDecisionModelTest {

    @Test
    fun `classifySubtype resolves layoutSet extraValue, languageTag, locale, and ascii capability`() {
        assertEquals(
            ImeSubtypeKind.ENGLISH_QWERTY,
            ImeSubtypeDecisionModel.classifySubtype(
                locale = "en_US",
                languageTag = "en-US",
                extraValue = "KeyboardLayoutSet=qwerty,AsciiCapable",
                isAsciiCapable = true
            )
        )
        assertEquals(
            ImeSubtypeKind.JAPANESE_KANA,
            ImeSubtypeDecisionModel.classifySubtype(
                locale = "ja_JP",
                languageTag = "ja-JP",
                extraValue = "KeyboardLayoutSet=flick",
                isAsciiCapable = false
            )
        )
        // Fallback via languageTag when extraValue is empty
        assertEquals(
            ImeSubtypeKind.ENGLISH_QWERTY,
            ImeSubtypeDecisionModel.classifySubtype(
                locale = null,
                languageTag = "en-GB",
                extraValue = "",
                isAsciiCapable = false
            )
        )
        assertEquals(
            ImeSubtypeKind.JAPANESE_KANA,
            ImeSubtypeDecisionModel.classifySubtype(
                locale = null,
                languageTag = "ja",
                extraValue = null,
                isAsciiCapable = false
            )
        )
        // Fallback via locale when languageTag and extraValue are absent
        assertEquals(
            ImeSubtypeKind.ENGLISH_QWERTY,
            ImeSubtypeDecisionModel.classifySubtype(
                locale = "en_AU",
                languageTag = null,
                extraValue = null,
                isAsciiCapable = false
            )
        )
        assertEquals(
            ImeSubtypeKind.JAPANESE_KANA,
            ImeSubtypeDecisionModel.classifySubtype(
                locale = "ja_JP",
                languageTag = null,
                extraValue = null,
                isAsciiCapable = false
            )
        )
        // Fallback via isAsciiCapable
        assertEquals(
            ImeSubtypeKind.ENGLISH_QWERTY,
            ImeSubtypeDecisionModel.classifySubtype(
                locale = "fr_FR",
                languageTag = "fr-FR",
                extraValue = "",
                isAsciiCapable = true
            )
        )
        // Unknown returns null
        assertNull(
            ImeSubtypeDecisionModel.classifySubtype(
                locale = "",
                languageTag = "",
                extraValue = "",
                isAsciiCapable = false
            )
        )
    }

    @Test
    fun `initialModeResolution selects QWERTY without persisting for password or force-ascii fields`() {
        val trace = ImeSubtypeDecisionModel.decideInitialModeWithTrace(
            InitialModeInput(
                isAsciiForcedField = true,
                osSubtype = ImeSubtypeKind.JAPANESE_KANA,
                bothSubtypesEnabledInOs = true,
                osSubtypeChangedSinceLastStart = true,
                hasSavedMode = true,
                savedMode = PrimaryKeyboardMode.KANA,
                restarting = true,
                currentMode = ImeKeyboardMode.KANA
            )
        )
        assertEquals("INIT_MODE_R1", trace.selectedRuleId)
        assertEquals(ImeKeyboardMode.QWERTY, trace.result.targetMode)
        assertFalse(trace.result.persistMode)
    }

    @Test
    fun `initialModeResolution preserves temporary QWERTY_SYMBOLS and NUMBER across restarts`() {
        val symTrace = ImeSubtypeDecisionModel.decideInitialModeWithTrace(
            InitialModeInput(
                isAsciiForcedField = false,
                osSubtype = ImeSubtypeKind.ENGLISH_QWERTY,
                bothSubtypesEnabledInOs = true,
                osSubtypeChangedSinceLastStart = false,
                hasSavedMode = true,
                savedMode = PrimaryKeyboardMode.QWERTY,
                restarting = true,
                currentMode = ImeKeyboardMode.QWERTY_SYMBOLS
            )
        )
        assertEquals("INIT_MODE_R2", symTrace.selectedRuleId)
        assertEquals(ImeKeyboardMode.QWERTY_SYMBOLS, symTrace.result.targetMode)
        assertFalse(symTrace.result.persistMode)

        val numTrace = ImeSubtypeDecisionModel.decideInitialModeWithTrace(
            InitialModeInput(
                isAsciiForcedField = false,
                osSubtype = ImeSubtypeKind.JAPANESE_KANA,
                bothSubtypesEnabledInOs = true,
                osSubtypeChangedSinceLastStart = false,
                hasSavedMode = true,
                savedMode = PrimaryKeyboardMode.KANA,
                restarting = true,
                currentMode = ImeKeyboardMode.NUMBER
            )
        )
        assertEquals("INIT_MODE_R3", numTrace.selectedRuleId)
        assertEquals(ImeKeyboardMode.NUMBER, numTrace.result.targetMode)
        assertFalse(numTrace.result.persistMode)
    }

    @Test
    fun `initialModeResolution honors authoritative OS subtype when both enabled or subtype changed or no saved mode`() {
        val enTrace = ImeSubtypeDecisionModel.decideInitialModeWithTrace(
            InitialModeInput(
                isAsciiForcedField = false,
                osSubtype = ImeSubtypeKind.ENGLISH_QWERTY,
                bothSubtypesEnabledInOs = true,
                osSubtypeChangedSinceLastStart = false,
                hasSavedMode = true,
                savedMode = PrimaryKeyboardMode.KANA,
                restarting = false,
                currentMode = ImeKeyboardMode.KANA
            )
        )
        assertEquals("INIT_MODE_R4", enTrace.selectedRuleId)
        assertEquals(ImeKeyboardMode.QWERTY, enTrace.result.targetMode)
        assertTrue(enTrace.result.persistMode)

        val jaTrace = ImeSubtypeDecisionModel.decideInitialModeWithTrace(
            InitialModeInput(
                isAsciiForcedField = false,
                osSubtype = ImeSubtypeKind.JAPANESE_KANA,
                bothSubtypesEnabledInOs = true,
                osSubtypeChangedSinceLastStart = false,
                hasSavedMode = true,
                savedMode = PrimaryKeyboardMode.QWERTY,
                restarting = false,
                currentMode = ImeKeyboardMode.QWERTY
            )
        )
        assertEquals("INIT_MODE_R5", jaTrace.selectedRuleId)
        assertEquals(ImeKeyboardMode.KANA, jaTrace.result.targetMode)
        assertTrue(jaTrace.result.persistMode)

        // Fresh install without saved mode adopts OS subtype
        val freshEn = ImeSubtypeDecisionModel.decideInitialModeWithTrace(
            InitialModeInput(
                isAsciiForcedField = false,
                osSubtype = ImeSubtypeKind.ENGLISH_QWERTY,
                bothSubtypesEnabledInOs = false,
                osSubtypeChangedSinceLastStart = false,
                hasSavedMode = false,
                savedMode = PrimaryKeyboardMode.KANA,
                restarting = false,
                currentMode = ImeKeyboardMode.KANA
            )
        )
        assertEquals("INIT_MODE_R4", freshEn.selectedRuleId)
        assertEquals(ImeKeyboardMode.QWERTY, freshEn.result.targetMode)
    }

    @Test
    fun `initialModeResolution respects saved user mode on single-subtype OS setups`() {
        // Single en_US subtype in OS, but user toggled to KANA via あa earlier
        val singleEnSavedKana = ImeSubtypeDecisionModel.decideInitialModeWithTrace(
            InitialModeInput(
                isAsciiForcedField = false,
                osSubtype = ImeSubtypeKind.ENGLISH_QWERTY,
                bothSubtypesEnabledInOs = false,
                osSubtypeChangedSinceLastStart = false,
                hasSavedMode = true,
                savedMode = PrimaryKeyboardMode.KANA,
                restarting = false,
                currentMode = ImeKeyboardMode.KANA
            )
        )
        assertEquals("INIT_MODE_DEFAULT", singleEnSavedKana.selectedRuleId)
        assertEquals(ImeKeyboardMode.KANA, singleEnSavedKana.result.targetMode)
        assertFalse(singleEnSavedKana.result.persistMode)

        // Single ja_JP subtype in OS, but user toggled to QWERTY via あa earlier
        val singleJaSavedQwerty = ImeSubtypeDecisionModel.decideInitialModeWithTrace(
            InitialModeInput(
                isAsciiForcedField = false,
                osSubtype = ImeSubtypeKind.JAPANESE_KANA,
                bothSubtypesEnabledInOs = false,
                osSubtypeChangedSinceLastStart = false,
                hasSavedMode = true,
                savedMode = PrimaryKeyboardMode.QWERTY,
                restarting = false,
                currentMode = ImeKeyboardMode.QWERTY
            )
        )
        assertEquals("INIT_MODE_R6", singleJaSavedQwerty.selectedRuleId)
        assertEquals(ImeKeyboardMode.QWERTY, singleJaSavedQwerty.result.targetMode)
        assertFalse(singleJaSavedQwerty.result.persistMode)
    }

    @Test
    fun `osSubtypeChange handles null, no-op echo, ascii-forced safety, and genuine switches`() {
        // Null ignored
        val nullTrace = ImeSubtypeDecisionModel.decideModeOnOsSubtypeChangedWithTrace(
            OsSubtypeChangeInput(
                newSubtype = null,
                previousSubtype = ImeSubtypeKind.JAPANESE_KANA,
                currentMode = ImeKeyboardMode.KANA,
                isAsciiForcedField = false
            )
        )
        assertEquals("SUBTYPE_CHG_R1", nullTrace.selectedRuleId)
        assertFalse(nullTrace.result.shouldSwitchMode)

        // Already in QWERTY or QWERTY_SYMBOLS -> ignore en_US echo
        for (mode in listOf(ImeKeyboardMode.QWERTY, ImeKeyboardMode.QWERTY_SYMBOLS)) {
            val enEcho = ImeSubtypeDecisionModel.decideModeOnOsSubtypeChangedWithTrace(
                OsSubtypeChangeInput(
                    newSubtype = ImeSubtypeKind.ENGLISH_QWERTY,
                    previousSubtype = ImeSubtypeKind.JAPANESE_KANA,
                    currentMode = mode,
                    isAsciiForcedField = false
                )
            )
            assertEquals("SUBTYPE_CHG_R2", enEcho.selectedRuleId)
            assertFalse(enEcho.result.shouldSwitchMode)
        }

        // Password / FORCE_ASCII ignores ja_JP switch
        val forcedJa = ImeSubtypeDecisionModel.decideModeOnOsSubtypeChangedWithTrace(
            OsSubtypeChangeInput(
                newSubtype = ImeSubtypeKind.JAPANESE_KANA,
                previousSubtype = ImeSubtypeKind.ENGLISH_QWERTY,
                currentMode = ImeKeyboardMode.QWERTY,
                isAsciiForcedField = true
            )
        )
        assertEquals("SUBTYPE_CHG_R3", forcedJa.selectedRuleId)
        assertFalse(forcedJa.result.shouldSwitchMode)

        // Already in KANA -> ignore ja_JP echo
        val kanaEcho = ImeSubtypeDecisionModel.decideModeOnOsSubtypeChangedWithTrace(
            OsSubtypeChangeInput(
                newSubtype = ImeSubtypeKind.JAPANESE_KANA,
                previousSubtype = ImeSubtypeKind.ENGLISH_QWERTY,
                currentMode = ImeKeyboardMode.KANA,
                isAsciiForcedField = false
            )
        )
        assertEquals("SUBTYPE_CHG_R4", kanaEcho.selectedRuleId)
        assertFalse(kanaEcho.result.shouldSwitchMode)

        // NUMBER overlay preserves itself when OS re-notifies JAPANESE_KANA
        val numberEcho = ImeSubtypeDecisionModel.decideModeOnOsSubtypeChangedWithTrace(
            OsSubtypeChangeInput(
                newSubtype = ImeSubtypeKind.JAPANESE_KANA,
                previousSubtype = ImeSubtypeKind.JAPANESE_KANA,
                currentMode = ImeKeyboardMode.NUMBER,
                isAsciiForcedField = false
            )
        )
        assertEquals("SUBTYPE_CHG_R5", numberEcho.selectedRuleId)
        assertFalse(numberEcho.result.shouldSwitchMode)

        // OS changes to ENGLISH_QWERTY in forced field -> switch without persisting
        val enForcedSwitch = ImeSubtypeDecisionModel.decideModeOnOsSubtypeChangedWithTrace(
            OsSubtypeChangeInput(
                newSubtype = ImeSubtypeKind.ENGLISH_QWERTY,
                previousSubtype = ImeSubtypeKind.JAPANESE_KANA,
                currentMode = ImeKeyboardMode.KANA,
                isAsciiForcedField = true
            )
        )
        assertEquals("SUBTYPE_CHG_R6_FORCED", enForcedSwitch.selectedRuleId)
        assertTrue(enForcedSwitch.result.shouldSwitchMode)
        assertEquals(ImeKeyboardMode.QWERTY, enForcedSwitch.result.targetMode)
        assertFalse(enForcedSwitch.result.persistMode)

        // OS changes to ENGLISH_QWERTY normally -> switch & persist
        val enNormalSwitch = ImeSubtypeDecisionModel.decideModeOnOsSubtypeChangedWithTrace(
            OsSubtypeChangeInput(
                newSubtype = ImeSubtypeKind.ENGLISH_QWERTY,
                previousSubtype = ImeSubtypeKind.JAPANESE_KANA,
                currentMode = ImeKeyboardMode.KANA,
                isAsciiForcedField = false
            )
        )
        assertEquals("SUBTYPE_CHG_R6_NORMAL", enNormalSwitch.selectedRuleId)
        assertTrue(enNormalSwitch.result.shouldSwitchMode)
        assertEquals(ImeKeyboardMode.QWERTY, enNormalSwitch.result.targetMode)
        assertTrue(enNormalSwitch.result.persistMode)

        // OS changes to JAPANESE_KANA normally -> switch & persist
        val jaNormalSwitch = ImeSubtypeDecisionModel.decideModeOnOsSubtypeChangedWithTrace(
            OsSubtypeChangeInput(
                newSubtype = ImeSubtypeKind.JAPANESE_KANA,
                previousSubtype = ImeSubtypeKind.ENGLISH_QWERTY,
                currentMode = ImeKeyboardMode.QWERTY,
                isAsciiForcedField = false
            )
        )
        assertEquals("SUBTYPE_CHG_R7", jaNormalSwitch.selectedRuleId)
        assertTrue(jaNormalSwitch.result.shouldSwitchMode)
        assertEquals(ImeKeyboardMode.KANA, jaNormalSwitch.result.targetMode)
        assertTrue(jaNormalSwitch.result.persistMode)
    }

    @Test
    fun `modeToOsSubtypeSync blocks overlays and disabled subtypes and prevents ping-pong loops`() {
        // Temporary overlays never trigger OS switch
        for (overlay in listOf(ImeKeyboardMode.QWERTY_SYMBOLS, ImeKeyboardMode.NUMBER)) {
            val trace = ImeSubtypeDecisionModel.decideModeToOsSubtypeSyncWithTrace(
                ModeToOsSubtypeSyncInput(
                    newMode = overlay,
                    currentOsSubtype = ImeSubtypeKind.JAPANESE_KANA,
                    isJapaneseSubtypeEnabled = true,
                    isEnglishSubtypeEnabled = true
                )
            )
            assertEquals("SYNC_OS_R1", trace.selectedRuleId)
            assertFalse(trace.result.shouldSyncOsSubtype)
        }

        // Disabled target subtype suppressed
        val disabledEn = ImeSubtypeDecisionModel.decideModeToOsSubtypeSyncWithTrace(
            ModeToOsSubtypeSyncInput(
                newMode = ImeKeyboardMode.QWERTY,
                currentOsSubtype = ImeSubtypeKind.JAPANESE_KANA,
                isJapaneseSubtypeEnabled = true,
                isEnglishSubtypeEnabled = false
            )
        )
        assertEquals("SYNC_OS_R2", disabledEn.selectedRuleId)
        assertFalse(disabledEn.result.shouldSyncOsSubtype)

        val disabledJa = ImeSubtypeDecisionModel.decideModeToOsSubtypeSyncWithTrace(
            ModeToOsSubtypeSyncInput(
                newMode = ImeKeyboardMode.KANA,
                currentOsSubtype = ImeSubtypeKind.ENGLISH_QWERTY,
                isJapaneseSubtypeEnabled = false,
                isEnglishSubtypeEnabled = true
            )
        )
        assertEquals("SYNC_OS_R3", disabledJa.selectedRuleId)
        assertFalse(disabledJa.result.shouldSyncOsSubtype)

        // Already synced -> no-op
        assertEquals(
            "SYNC_OS_R4",
            ImeSubtypeDecisionModel.decideModeToOsSubtypeSyncWithTrace(
                ModeToOsSubtypeSyncInput(
                    newMode = ImeKeyboardMode.QWERTY,
                    currentOsSubtype = ImeSubtypeKind.ENGLISH_QWERTY,
                    isJapaneseSubtypeEnabled = true,
                    isEnglishSubtypeEnabled = true
                )
            ).selectedRuleId
        )
        assertEquals(
            "SYNC_OS_R5",
            ImeSubtypeDecisionModel.decideModeToOsSubtypeSyncWithTrace(
                ModeToOsSubtypeSyncInput(
                    newMode = ImeKeyboardMode.KANA,
                    currentOsSubtype = ImeSubtypeKind.JAPANESE_KANA,
                    isJapaneseSubtypeEnabled = true,
                    isEnglishSubtypeEnabled = true
                )
            ).selectedRuleId
        )

        // Valid bidirectional sync + roundtrip no-ping-pong verification
        for (targetMode in listOf(ImeKeyboardMode.QWERTY, ImeKeyboardMode.KANA)) {
            val initialOs = if (targetMode == ImeKeyboardMode.QWERTY) {
                ImeSubtypeKind.JAPANESE_KANA
            } else {
                ImeSubtypeKind.ENGLISH_QWERTY
            }
            val syncDecision = ImeSubtypeDecisionModel.decideModeToOsSubtypeSync(
                ModeToOsSubtypeSyncInput(
                    newMode = targetMode,
                    currentOsSubtype = initialOs,
                    isJapaneseSubtypeEnabled = true,
                    isEnglishSubtypeEnabled = true
                )
            )
            assertTrue(syncDecision.shouldSyncOsSubtype)
            val echoDecision = ImeSubtypeDecisionModel.decideModeOnOsSubtypeChanged(
                OsSubtypeChangeInput(
                    newSubtype = syncDecision.targetSubtype,
                    previousSubtype = initialOs,
                    currentMode = targetMode,
                    isAsciiForcedField = false
                )
            )
            assertFalse("OS echo for $targetMode must not trigger reverse switch", echoDecision.shouldSwitchMode)
        }
    }
}
