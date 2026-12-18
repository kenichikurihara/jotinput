package com.example.myasr.context.ime.domain

import com.example.myasr.shared.domain.dmn.DecisionTable
import com.example.myasr.shared.domain.dmn.DecisionTrace
import com.example.myasr.shared.domain.dmn.HitPolicy
import com.example.myasr.shared.domain.dmn.decisionTable

/**
 * Pure-domain DMN decision model for BC-7 (IME Session & Keyboard UI) governing:
 * 1. English QWERTY Symbol layer navigation across Page 1 (`?123`) and Page 2 (`=\<`)
 *    within `QWERTY_SYMBOLS` mode, plus deterministic resets to `PAGE_1` on mode exits.
 * 2. Long-press & upward-flick popup selection rules (preventing accidental flick-up
 *    triggers on symbol pages / number row / `.` while enabling multi-option strips).
 * 3. Empirical ARCVM Gboard (`en-US`) symbol grids and long-press alternate symbol tables.
 *
 * Intentionally free of `android.*`, `.presentation.`, and `.infrastructure.` imports.
 */
object QwertySymbolLayoutDecisionModel {

    enum class SymbolPage {
        PAGE_1,
        PAGE_2
    }

    enum class LayoutMode {
        KANA,
        QWERTY,
        QWERTY_SYMBOLS,
        NUMBER
    }

    enum class PrimaryMode {
        KANA,
        QWERTY
    }

    enum class NavigationAction {
        TAP_TO_SYMBOLS,
        TAP_SYMBOL_PAGE_TOGGLE,
        TAP_NUMPAD,
        TAP_BACK_TO_PRIMARY,
        TAP_KANA_ALPHA_TOGGLE,
        EXTERNAL_MODE_CHANGE
    }

    enum class LongPressTrigger {
        HOLD_TIMEOUT,
        UPWARD_FLICK
    }

    enum class LongPressPopupAction {
        NONE,
        SINGLE_ALTERNATE,
        MULTI_OPTION_STRIP
    }

    data class PageTransitionInput(
        val currentMode: LayoutMode,
        val currentSymbolPage: SymbolPage,
        val previousPrimaryMode: PrimaryMode,
        val action: NavigationAction,
        val externalTargetMode: LayoutMode? = null
    )

    data class PageTransitionDecision(
        val targetMode: LayoutMode,
        val targetSymbolPage: SymbolPage,
        val shouldNotifyModeChange: Boolean
    )

    data class LongPressPopupInput(
        val mode: LayoutMode,
        val trigger: LongPressTrigger,
        val hasVisibleSubLabel: Boolean,
        val optionCount: Int,
        val isSwiping: Boolean
    )

    data class LongPressPopupDecision(
        val action: LongPressPopupAction,
        val defaultSelectedIndex: Int
    )

    val pageTransitionTable: DecisionTable<PageTransitionInput, PageTransitionDecision> =
        decisionTable(
            name = "QwertySymbolPageTransitionPolicy",
            hitPolicy = HitPolicy.FIRST
        ) {
            rule(
                id = "SYM_NAV_R1",
                description = "Tapping ?123 opens QWERTY_SYMBOLS at Page 1"
            ) {
                `when` { it.action == NavigationAction.TAP_TO_SYMBOLS }
                then {
                    PageTransitionDecision(
                        targetMode = LayoutMode.QWERTY_SYMBOLS,
                        targetSymbolPage = SymbolPage.PAGE_1,
                        shouldNotifyModeChange = (it.currentMode != LayoutMode.QWERTY_SYMBOLS)
                    )
                }
            }

            rule(
                id = "SYM_NAV_R2",
                description = "Tapping =\\< on Symbols Page 1 switches in-place to Symbols Page 2 without OS mode change"
            ) {
                `when` {
                    it.action == NavigationAction.TAP_SYMBOL_PAGE_TOGGLE &&
                        it.currentMode == LayoutMode.QWERTY_SYMBOLS &&
                        it.currentSymbolPage == SymbolPage.PAGE_1
                }
                thenValue(
                    PageTransitionDecision(
                        targetMode = LayoutMode.QWERTY_SYMBOLS,
                        targetSymbolPage = SymbolPage.PAGE_2,
                        shouldNotifyModeChange = false
                    )
                )
            }

            rule(
                id = "SYM_NAV_R3",
                description = "Tapping ?123 on Symbols Page 2 switches in-place back to Symbols Page 1 without OS mode change"
            ) {
                `when` {
                    it.action == NavigationAction.TAP_SYMBOL_PAGE_TOGGLE &&
                        it.currentMode == LayoutMode.QWERTY_SYMBOLS &&
                        it.currentSymbolPage == SymbolPage.PAGE_2
                }
                thenValue(
                    PageTransitionDecision(
                        targetMode = LayoutMode.QWERTY_SYMBOLS,
                        targetSymbolPage = SymbolPage.PAGE_1,
                        shouldNotifyModeChange = false
                    )
                )
            }

            rule(
                id = "SYM_NAV_R4",
                description = "Tapping 1234 switches to NUMBER pad and resets symbol page to Page 1"
            ) {
                `when` { it.action == NavigationAction.TAP_NUMPAD }
                then {
                    PageTransitionDecision(
                        targetMode = LayoutMode.NUMBER,
                        targetSymbolPage = SymbolPage.PAGE_1,
                        shouldNotifyModeChange = (it.currentMode != LayoutMode.NUMBER)
                    )
                }
            }

            rule(
                id = "SYM_NAV_R5",
                description = "Tapping ABC / あいう returns to previous primary mode and resets symbol page to Page 1"
            ) {
                `when` { it.action == NavigationAction.TAP_BACK_TO_PRIMARY }
                then {
                    val target = if (it.previousPrimaryMode == PrimaryMode.QWERTY) {
                        LayoutMode.QWERTY
                    } else {
                        LayoutMode.KANA
                    }
                    PageTransitionDecision(
                        targetMode = target,
                        targetSymbolPage = SymbolPage.PAGE_1,
                        shouldNotifyModeChange = (it.currentMode != target)
                    )
                }
            }

            rule(
                id = "SYM_NAV_R6",
                description = "Tapping あa toggles between KANA and QWERTY and resets symbol page to Page 1"
            ) {
                `when` { it.action == NavigationAction.TAP_KANA_ALPHA_TOGGLE }
                then {
                    val target = if (it.currentMode == LayoutMode.KANA) {
                        LayoutMode.QWERTY
                    } else {
                        LayoutMode.KANA
                    }
                    PageTransitionDecision(
                        targetMode = target,
                        targetSymbolPage = SymbolPage.PAGE_1,
                        shouldNotifyModeChange = (it.currentMode != target)
                    )
                }
            }

            rule(
                id = "SYM_NAV_R7",
                description = "External mode change applies target mode and resets symbol page unless staying on QWERTY_SYMBOLS"
            ) {
                `when` {
                    it.action == NavigationAction.EXTERNAL_MODE_CHANGE &&
                        it.externalTargetMode != null
                }
                then {
                    val target = it.externalTargetMode!!
                    val page = if (target == LayoutMode.QWERTY_SYMBOLS && it.currentMode == LayoutMode.QWERTY_SYMBOLS) {
                        it.currentSymbolPage
                    } else {
                        SymbolPage.PAGE_1
                    }
                    PageTransitionDecision(
                        targetMode = target,
                        targetSymbolPage = page,
                        shouldNotifyModeChange = (it.currentMode != target)
                    )
                }
            }

            default(
                id = "SYM_NAV_DEFAULT",
                description = "Fallback preserves current mode and ensures non-symbol modes remain at Page 1"
            ) {
                PageTransitionDecision(
                    targetMode = it.currentMode,
                    targetSymbolPage = if (it.currentMode == LayoutMode.QWERTY_SYMBOLS) {
                        it.currentSymbolPage
                    } else {
                        SymbolPage.PAGE_1
                    },
                    shouldNotifyModeChange = false
                )
            }
        }

    val longPressPopupTable: DecisionTable<LongPressPopupInput, LongPressPopupDecision> =
        decisionTable(
            name = "QwertyLongPressPopupPolicy",
            hitPolicy = HitPolicy.FIRST
        ) {
            rule(
                id = "LP_R1",
                description = "Suppress popup alternates while gesture-swiping or when key has no alternate options"
            ) {
                `when` { it.isSwiping || it.optionCount <= 0 }
                thenValue(LongPressPopupDecision(LongPressPopupAction.NONE, defaultSelectedIndex = -1))
            }

            rule(
                id = "LP_R2",
                description = "Restrict quick upward-flick shortcut strictly to QWERTY keys with a visible top-right subLabel"
            ) {
                `when` {
                    it.trigger == LongPressTrigger.UPWARD_FLICK &&
                        (it.mode != LayoutMode.QWERTY || !it.hasVisibleSubLabel)
                }
                thenValue(LongPressPopupDecision(LongPressPopupAction.NONE, defaultSelectedIndex = -1))
            }

            rule(
                id = "LP_R3",
                description = "Quick upward flick on QWERTY letter key selects its primary sub-label alternate"
            ) {
                `when` { it.trigger == LongPressTrigger.UPWARD_FLICK }
                thenValue(LongPressPopupDecision(LongPressPopupAction.SINGLE_ALTERNATE, defaultSelectedIndex = 0))
            }

            rule(
                id = "LP_R4",
                description = "Hold timeout with a single alternate displays a single-key callout"
            ) {
                `when` { it.optionCount == 1 }
                thenValue(LongPressPopupDecision(LongPressPopupAction.SINGLE_ALTERNATE, defaultSelectedIndex = 0))
            }

            rule(
                id = "LP_R5",
                description = "Hold timeout with 2+ alternates opens the multi-option symbol strip at index 0"
            ) {
                `when` { it.trigger == LongPressTrigger.HOLD_TIMEOUT && it.optionCount >= 2 }
                thenValue(LongPressPopupDecision(LongPressPopupAction.MULTI_OPTION_STRIP, defaultSelectedIndex = 0))
            }

            default(
                id = "LP_DEFAULT",
                description = "No alternate popup action"
            ) {
                LongPressPopupDecision(LongPressPopupAction.NONE, defaultSelectedIndex = -1)
            }
        }

    fun evaluatePageTransition(input: PageTransitionInput): DecisionTrace<PageTransitionDecision> =
        pageTransitionTable.evaluateWithTrace(input)

    fun evaluateLongPressPopup(input: LongPressPopupInput): DecisionTrace<LongPressPopupDecision> =
        longPressPopupTable.evaluateWithTrace(input)

    // -------------------------------------------------------------------------
    // Empirical Gboard (en-US, ARCVM base.apk) Symbol Grids & Long-Press Maps
    // -------------------------------------------------------------------------

    val SYMBOL_PAGE_1_ROW_0: List<String> = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0")
    val SYMBOL_PAGE_1_ROW_1: List<String> = listOf("@", "#", "$", "_", "&", "-", "+", "(", ")", "/")
    val SYMBOL_PAGE_1_ROW_2: List<String> = listOf("*", "\"", "'", ":", ";", "!", "?")

    val SYMBOL_PAGE_2_ROW_0: List<String> = listOf("~", "`", "|", "•", "√", "π", "÷", "×", "§", "∆")
    val SYMBOL_PAGE_2_ROW_1: List<String> = listOf("£", "¢", "€", "¥", "^", "°", "=", "{", "}", "\\")
    val SYMBOL_PAGE_2_ROW_2: List<String> = listOf("%", "©", "®", "™", "✓", "[", "]")

    val NUMBER_LONG_PRESS_OPTIONS: Map<String, List<String>> = mapOf(
        "1" to listOf("¹", "½", "⅓", "¼", "⅕", "⅙", "⅐", "⅛", "⅑", "⅒"),
        "2" to listOf("²", "⅔", "⅖"),
        "3" to listOf("³", "¾", "⅗", "⅜"),
        "4" to listOf("⁴", "⅘"),
        "5" to listOf("⁵", "⅚", "⅝"),
        "6" to listOf("⁶"),
        "7" to listOf("⁷", "⅞"),
        "8" to listOf("⁸"),
        "9" to listOf("⁹"),
        "0" to listOf("⁰", "ⁿ", "∅")
    )

    val QWERTY_SUBLABEL_EXTRA_OPTIONS: Map<String, List<String>> = mapOf(
        "$" to listOf("$", "¥", "€", "£", "¢", "₱", "₹")
    )

    val QWERTY_PERIOD_LONG_PRESS_OPTIONS: List<String> = listOf(
        "?", "!", ",", "…", "#", ")", "(", "/", ";", "'", "@", ":", "-", "\"", "+", "%", "&"
    )

    val SYMBOL_PAGE_1_LONG_PRESS_OPTIONS: Map<String, List<String>> = buildMap {
        putAll(NUMBER_LONG_PRESS_OPTIONS)
        put("#", listOf("№"))
        put("$", listOf("¢", "£", "€", "¥", "₱", "₹"))
        put("-", listOf("_", "–", "—", "·"))
        put("+", listOf("±"))
        put("(", listOf("<", "{", "["))
        put(")", listOf(">", "}", "]"))
        put("*", listOf("†", "‡", "★"))
        put("\"", listOf("„", "“", "”", "«", "»"))
        put("'", listOf("‚", "‘", "’", "‹", "›"))
        put("!", listOf("¡"))
        put("?", listOf("¿", "‽"))
        put(".", listOf("…"))
    }

    val SYMBOL_PAGE_2_LONG_PRESS_OPTIONS: Map<String, List<String>> = mapOf(
        "•" to listOf("♪", "♥", "♠", "♦", "♣"),
        "π" to listOf("Π", "μ", "Ω"),
        "§" to listOf("¶"),
        "^" to listOf("↑", "↓", "←", "→"),
        "°" to listOf("′", "″"),
        "=" to listOf("≠", "≈", "∞"),
        "{" to listOf("("),
        "}" to listOf(")"),
        "%" to listOf("‰", "℅"),
        "<" to listOf("≤", "‹", "«", "⟨"),
        ">" to listOf("≥", "›", "»", "⟩")
    )

    fun longPressOptionsForNumber(digit: String): List<String> =
        NUMBER_LONG_PRESS_OPTIONS[digit].orEmpty()

    fun longPressOptionsForQwertySubLabel(subLabel: String): List<String> {
        if (subLabel.isEmpty()) return emptyList()
        return QWERTY_SUBLABEL_EXTRA_OPTIONS[subLabel] ?: listOf(subLabel)
    }

    fun longPressOptionsForSymbol(page: SymbolPage, symbol: String): List<String> = when (page) {
        SymbolPage.PAGE_1 -> SYMBOL_PAGE_1_LONG_PRESS_OPTIONS[symbol].orEmpty()
        SymbolPage.PAGE_2 -> SYMBOL_PAGE_2_LONG_PRESS_OPTIONS[symbol].orEmpty()
    }

    fun allDirectlyInputtableSymbolKeys(): Set<String> = buildSet {
        addAll(SYMBOL_PAGE_1_ROW_1)
        addAll(SYMBOL_PAGE_1_ROW_2)
        add(",")
        add(".")
        addAll(SYMBOL_PAGE_2_ROW_0)
        addAll(SYMBOL_PAGE_2_ROW_1)
        addAll(SYMBOL_PAGE_2_ROW_2)
        add("<")
        add(">")
    }

    fun allSupportedSymbols(): Set<String> = buildSet {
        addAll(allDirectlyInputtableSymbolKeys())
        NUMBER_LONG_PRESS_OPTIONS.values.forEach { addAll(it) }
        SYMBOL_PAGE_1_LONG_PRESS_OPTIONS.values.forEach { addAll(it) }
        SYMBOL_PAGE_2_LONG_PRESS_OPTIONS.values.forEach { addAll(it) }
        QWERTY_SUBLABEL_EXTRA_OPTIONS.values.forEach { addAll(it) }
        addAll(QWERTY_PERIOD_LONG_PRESS_OPTIONS)
    }
}
