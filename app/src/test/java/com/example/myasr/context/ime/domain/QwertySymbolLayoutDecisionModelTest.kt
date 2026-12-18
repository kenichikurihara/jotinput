package com.example.myasr.context.ime.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QwertySymbolLayoutDecisionModelTest {

    @Test
    fun `pageTransitionTable covers all navigation rules and resets symbol page on exit`() {
        // SYM_NAV_R1: TAP_TO_SYMBOLS opens Page 1 and notifies mode change when coming from QWERTY
        val r1 = QwertySymbolLayoutDecisionModel.evaluatePageTransition(
            QwertySymbolLayoutDecisionModel.PageTransitionInput(
                currentMode = QwertySymbolLayoutDecisionModel.LayoutMode.QWERTY,
                currentSymbolPage = QwertySymbolLayoutDecisionModel.SymbolPage.PAGE_2,
                previousPrimaryMode = QwertySymbolLayoutDecisionModel.PrimaryMode.QWERTY,
                action = QwertySymbolLayoutDecisionModel.NavigationAction.TAP_TO_SYMBOLS
            )
        )
        assertEquals("SYM_NAV_R1", r1.selectedRuleId)
        assertEquals(QwertySymbolLayoutDecisionModel.LayoutMode.QWERTY_SYMBOLS, r1.result.targetMode)
        assertEquals(QwertySymbolLayoutDecisionModel.SymbolPage.PAGE_1, r1.result.targetSymbolPage)
        assertTrue(r1.result.shouldNotifyModeChange)

        // SYM_NAV_R2: PAGE_1 -> PAGE_2 in-place without mode change notification
        val r2 = QwertySymbolLayoutDecisionModel.evaluatePageTransition(
            QwertySymbolLayoutDecisionModel.PageTransitionInput(
                currentMode = QwertySymbolLayoutDecisionModel.LayoutMode.QWERTY_SYMBOLS,
                currentSymbolPage = QwertySymbolLayoutDecisionModel.SymbolPage.PAGE_1,
                previousPrimaryMode = QwertySymbolLayoutDecisionModel.PrimaryMode.QWERTY,
                action = QwertySymbolLayoutDecisionModel.NavigationAction.TAP_SYMBOL_PAGE_TOGGLE
            )
        )
        assertEquals("SYM_NAV_R2", r2.selectedRuleId)
        assertEquals(QwertySymbolLayoutDecisionModel.LayoutMode.QWERTY_SYMBOLS, r2.result.targetMode)
        assertEquals(QwertySymbolLayoutDecisionModel.SymbolPage.PAGE_2, r2.result.targetSymbolPage)
        assertFalse(r2.result.shouldNotifyModeChange)

        // SYM_NAV_R3: PAGE_2 -> PAGE_1 in-place without mode change notification
        val r3 = QwertySymbolLayoutDecisionModel.evaluatePageTransition(
            QwertySymbolLayoutDecisionModel.PageTransitionInput(
                currentMode = QwertySymbolLayoutDecisionModel.LayoutMode.QWERTY_SYMBOLS,
                currentSymbolPage = QwertySymbolLayoutDecisionModel.SymbolPage.PAGE_2,
                previousPrimaryMode = QwertySymbolLayoutDecisionModel.PrimaryMode.QWERTY,
                action = QwertySymbolLayoutDecisionModel.NavigationAction.TAP_SYMBOL_PAGE_TOGGLE
            )
        )
        assertEquals("SYM_NAV_R3", r3.selectedRuleId)
        assertEquals(QwertySymbolLayoutDecisionModel.LayoutMode.QWERTY_SYMBOLS, r3.result.targetMode)
        assertEquals(QwertySymbolLayoutDecisionModel.SymbolPage.PAGE_1, r3.result.targetSymbolPage)
        assertFalse(r3.result.shouldNotifyModeChange)

        // SYM_NAV_R4: TAP_NUMPAD from Page 2 moves to NUMBER and resets to PAGE_1
        val r4 = QwertySymbolLayoutDecisionModel.evaluatePageTransition(
            QwertySymbolLayoutDecisionModel.PageTransitionInput(
                currentMode = QwertySymbolLayoutDecisionModel.LayoutMode.QWERTY_SYMBOLS,
                currentSymbolPage = QwertySymbolLayoutDecisionModel.SymbolPage.PAGE_2,
                previousPrimaryMode = QwertySymbolLayoutDecisionModel.PrimaryMode.QWERTY,
                action = QwertySymbolLayoutDecisionModel.NavigationAction.TAP_NUMPAD
            )
        )
        assertEquals("SYM_NAV_R4", r4.selectedRuleId)
        assertEquals(QwertySymbolLayoutDecisionModel.LayoutMode.NUMBER, r4.result.targetMode)
        assertEquals(QwertySymbolLayoutDecisionModel.SymbolPage.PAGE_1, r4.result.targetSymbolPage)
        assertTrue(r4.result.shouldNotifyModeChange)

        // SYM_NAV_R5: TAP_BACK_TO_PRIMARY returns to QWERTY or KANA and resets to PAGE_1
        val r5 = QwertySymbolLayoutDecisionModel.evaluatePageTransition(
            QwertySymbolLayoutDecisionModel.PageTransitionInput(
                currentMode = QwertySymbolLayoutDecisionModel.LayoutMode.QWERTY_SYMBOLS,
                currentSymbolPage = QwertySymbolLayoutDecisionModel.SymbolPage.PAGE_2,
                previousPrimaryMode = QwertySymbolLayoutDecisionModel.PrimaryMode.QWERTY,
                action = QwertySymbolLayoutDecisionModel.NavigationAction.TAP_BACK_TO_PRIMARY
            )
        )
        assertEquals("SYM_NAV_R5", r5.selectedRuleId)
        assertEquals(QwertySymbolLayoutDecisionModel.LayoutMode.QWERTY, r5.result.targetMode)
        assertEquals(QwertySymbolLayoutDecisionModel.SymbolPage.PAGE_1, r5.result.targetSymbolPage)
        assertTrue(r5.result.shouldNotifyModeChange)

        // SYM_NAV_R6: TAP_KANA_ALPHA_TOGGLE toggles KANA <-> QWERTY
        val r6 = QwertySymbolLayoutDecisionModel.evaluatePageTransition(
            QwertySymbolLayoutDecisionModel.PageTransitionInput(
                currentMode = QwertySymbolLayoutDecisionModel.LayoutMode.KANA,
                currentSymbolPage = QwertySymbolLayoutDecisionModel.SymbolPage.PAGE_1,
                previousPrimaryMode = QwertySymbolLayoutDecisionModel.PrimaryMode.KANA,
                action = QwertySymbolLayoutDecisionModel.NavigationAction.TAP_KANA_ALPHA_TOGGLE
            )
        )
        assertEquals("SYM_NAV_R6", r6.selectedRuleId)
        assertEquals(QwertySymbolLayoutDecisionModel.LayoutMode.QWERTY, r6.result.targetMode)
        assertEquals(QwertySymbolLayoutDecisionModel.SymbolPage.PAGE_1, r6.result.targetSymbolPage)
        assertTrue(r6.result.shouldNotifyModeChange)

        // SYM_NAV_R7: EXTERNAL_MODE_CHANGE resets page when leaving QWERTY_SYMBOLS
        val r7 = QwertySymbolLayoutDecisionModel.evaluatePageTransition(
            QwertySymbolLayoutDecisionModel.PageTransitionInput(
                currentMode = QwertySymbolLayoutDecisionModel.LayoutMode.QWERTY_SYMBOLS,
                currentSymbolPage = QwertySymbolLayoutDecisionModel.SymbolPage.PAGE_2,
                previousPrimaryMode = QwertySymbolLayoutDecisionModel.PrimaryMode.QWERTY,
                action = QwertySymbolLayoutDecisionModel.NavigationAction.EXTERNAL_MODE_CHANGE,
                externalTargetMode = QwertySymbolLayoutDecisionModel.LayoutMode.KANA
            )
        )
        assertEquals("SYM_NAV_R7", r7.selectedRuleId)
        assertEquals(QwertySymbolLayoutDecisionModel.LayoutMode.KANA, r7.result.targetMode)
        assertEquals(QwertySymbolLayoutDecisionModel.SymbolPage.PAGE_1, r7.result.targetSymbolPage)
        assertTrue(r7.result.shouldNotifyModeChange)

        // SYM_NAV_DEFAULT: EXTERNAL_MODE_CHANGE with null target falls through to default
        val rDef = QwertySymbolLayoutDecisionModel.evaluatePageTransition(
            QwertySymbolLayoutDecisionModel.PageTransitionInput(
                currentMode = QwertySymbolLayoutDecisionModel.LayoutMode.KANA,
                currentSymbolPage = QwertySymbolLayoutDecisionModel.SymbolPage.PAGE_2,
                previousPrimaryMode = QwertySymbolLayoutDecisionModel.PrimaryMode.KANA,
                action = QwertySymbolLayoutDecisionModel.NavigationAction.EXTERNAL_MODE_CHANGE,
                externalTargetMode = null
            )
        )
        assertEquals("SYM_NAV_DEFAULT", rDef.selectedRuleId)
        assertTrue(rDef.usedDefaultFallback)
        assertEquals(QwertySymbolLayoutDecisionModel.SymbolPage.PAGE_1, rDef.result.targetSymbolPage)
        assertFalse(rDef.result.shouldNotifyModeChange)
    }

    @Test
    fun `longPressPopupTable enforces swipe suppression, flick-up restriction, and strip activation`() {
        // LP_R1: Swiping suppresses popup even with multiple options
        val lp1 = QwertySymbolLayoutDecisionModel.evaluateLongPressPopup(
            QwertySymbolLayoutDecisionModel.LongPressPopupInput(
                mode = QwertySymbolLayoutDecisionModel.LayoutMode.QWERTY,
                trigger = QwertySymbolLayoutDecisionModel.LongPressTrigger.HOLD_TIMEOUT,
                hasVisibleSubLabel = true,
                optionCount = 7,
                isSwiping = true
            )
        )
        assertEquals("LP_R1", lp1.selectedRuleId)
        assertEquals(QwertySymbolLayoutDecisionModel.LongPressPopupAction.NONE, lp1.result.action)

        // LP_R2: Upward flick blocked on QWERTY_SYMBOLS or keys without visible subLabel (e.g. '.' or number row)
        val lp2Sym = QwertySymbolLayoutDecisionModel.evaluateLongPressPopup(
            QwertySymbolLayoutDecisionModel.LongPressPopupInput(
                mode = QwertySymbolLayoutDecisionModel.LayoutMode.QWERTY_SYMBOLS,
                trigger = QwertySymbolLayoutDecisionModel.LongPressTrigger.UPWARD_FLICK,
                hasVisibleSubLabel = false,
                optionCount = 6,
                isSwiping = false
            )
        )
        assertEquals("LP_R2", lp2Sym.selectedRuleId)
        assertEquals(QwertySymbolLayoutDecisionModel.LongPressPopupAction.NONE, lp2Sym.result.action)

        val lp2Period = QwertySymbolLayoutDecisionModel.evaluateLongPressPopup(
            QwertySymbolLayoutDecisionModel.LongPressPopupInput(
                mode = QwertySymbolLayoutDecisionModel.LayoutMode.QWERTY,
                trigger = QwertySymbolLayoutDecisionModel.LongPressTrigger.UPWARD_FLICK,
                hasVisibleSubLabel = false,
                optionCount = 17,
                isSwiping = false
            )
        )
        assertEquals("LP_R2", lp2Period.selectedRuleId)
        assertEquals(QwertySymbolLayoutDecisionModel.LongPressPopupAction.NONE, lp2Period.result.action)

        // LP_R3: Upward flick allowed on QWERTY letter key with visible subLabel (even if currency has 7 options -> selects index 0 '$')
        val lp3 = QwertySymbolLayoutDecisionModel.evaluateLongPressPopup(
            QwertySymbolLayoutDecisionModel.LongPressPopupInput(
                mode = QwertySymbolLayoutDecisionModel.LayoutMode.QWERTY,
                trigger = QwertySymbolLayoutDecisionModel.LongPressTrigger.UPWARD_FLICK,
                hasVisibleSubLabel = true,
                optionCount = 7,
                isSwiping = false
            )
        )
        assertEquals("LP_R3", lp3.selectedRuleId)
        assertEquals(QwertySymbolLayoutDecisionModel.LongPressPopupAction.SINGLE_ALTERNATE, lp3.result.action)
        assertEquals(0, lp3.result.defaultSelectedIndex)

        // LP_R4: Single option on hold -> SINGLE_ALTERNATE
        val lp4 = QwertySymbolLayoutDecisionModel.evaluateLongPressPopup(
            QwertySymbolLayoutDecisionModel.LongPressPopupInput(
                mode = QwertySymbolLayoutDecisionModel.LayoutMode.QWERTY_SYMBOLS,
                trigger = QwertySymbolLayoutDecisionModel.LongPressTrigger.HOLD_TIMEOUT,
                hasVisibleSubLabel = false,
                optionCount = 1,
                isSwiping = false
            )
        )
        assertEquals("LP_R4", lp4.selectedRuleId)
        assertEquals(QwertySymbolLayoutDecisionModel.LongPressPopupAction.SINGLE_ALTERNATE, lp4.result.action)

        // LP_R5: Hold timeout with 2+ options -> MULTI_OPTION_STRIP
        val lp5 = QwertySymbolLayoutDecisionModel.evaluateLongPressPopup(
            QwertySymbolLayoutDecisionModel.LongPressPopupInput(
                mode = QwertySymbolLayoutDecisionModel.LayoutMode.QWERTY_SYMBOLS,
                trigger = QwertySymbolLayoutDecisionModel.LongPressTrigger.HOLD_TIMEOUT,
                hasVisibleSubLabel = false,
                optionCount = 6,
                isSwiping = false
            )
        )
        assertEquals("LP_R5", lp5.selectedRuleId)
        assertEquals(QwertySymbolLayoutDecisionModel.LongPressPopupAction.MULTI_OPTION_STRIP, lp5.result.action)
        assertEquals(0, lp5.result.defaultSelectedIndex)
    }

    @Test
    fun `all 32 printable ASCII symbols are directly reachable on Page 1 and Page 2 primary keys`() {
        val allAsciiSymbols = (33..126)
            .map { it.toChar() }
            .filter { !it.isLetterOrDigit() }
            .map { it.toString() }
            .toSet()
        assertEquals(32, allAsciiSymbols.size)

        val directKeys = QwertySymbolLayoutDecisionModel.allDirectlyInputtableSymbolKeys()
        val missingAscii = allAsciiSymbols - directKeys
        assertTrue("Missing ASCII symbols from direct Symbol Page 1/2 keys: $missingAscii", missingAscii.isEmpty())
    }

    @Test
    fun `all empirical ARCVM Gboard extended and long-press symbols are supported`() {
        val supported = QwertySymbolLayoutDecisionModel.allSupportedSymbols()
        val expectedGboardSymbols = listOf(
            // Fractions & superscripts
            "¹", "½", "⅓", "¼", "⅕", "⅙", "⅐", "⅛", "⅑", "⅒",
            "²", "⅔", "⅖", "³", "¾", "⅗", "⅜", "⁴", "⅘", "⁵", "⅚", "⅝",
            "⁶", "⁷", "⅞", "⁸", "⁹", "⁰", "ⁿ", "∅",
            // Currencies
            "$", "¢", "£", "€", "¥", "₱", "₹",
            // Math & Greek
            "√", "π", "Π", "μ", "Ω", "÷", "×", "±", "≠", "≈", "∞", "°", "′", "″", "∆",
            // Arrows
            "↑", "↓", "←", "→",
            // Legal, bullets, marks
            "©", "®", "™", "✓", "§", "¶", "№", "•", "♪", "♥", "♠", "♦", "♣", "†", "‡", "★", "‰", "℅",
            // Typography, quotes, inverted punctuation, brackets
            "–", "—", "·", "‚", "‘", "’", "‹", "›", "„", "“", "”", "«", "»", "¡", "¿", "‽", "…",
            "≤", "≥", "⟨", "⟩"
        )
        val missing = expectedGboardSymbols.filterNot { it in supported }
        assertTrue("Missing Gboard symbols: $missing", missing.isEmpty())
    }
}
