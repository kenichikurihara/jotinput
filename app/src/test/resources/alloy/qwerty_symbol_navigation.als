module jotinput/qwerty_symbol_navigation

open util/boolean

/**
 * Formal Alloy 6 Specification for JotInput English QWERTY Two-Page Symbol Navigation
 * and Long-Press / Flick-Up Alternate Symbol Policy (BC-7: QwertySymbolLayoutDecisionModel).
 *
 * Verifies:
 * 1. Totality of both DMN decision tables (QwertySymbolPageTransitionPolicy, QwertyLongPressPopupPolicy).
 * 2. NonSymbolModesAlwaysResetToPage1: entering or exiting to any non-symbol mode always resets
 *    SymbolPage to Page1.
 * 3. SymbolPagesAreInvolutionAndNeverTrap: Page1 <-> Page2 toggles cleanly in-place without
 *    triggering OS mode changes, and users can always exit directly to primary or numpad modes.
 * 4. UpwardFlickNeverTriggersWithoutVisibleSubLabelOrOnSymbols: accidental flick-up is blocked
 *    on QWERTY_SYMBOLS, number row, and bottom-row '.' (no visible subLabel).
 * 5. SwipingBlocksLongPressPopup: active gesture swipe typing always suppresses popup alternates.
 */

abstract sig SymbolPage {}
one sig Page1, Page2 extends SymbolPage {}

abstract sig LayoutMode {}
one sig ModeKana, ModeQwerty, ModeQwertySymbols, ModeNumber extends LayoutMode {}

abstract sig PrimaryMode {}
one sig PrimaryKana, PrimaryQwerty extends PrimaryMode {}

abstract sig NavigationAction {}
one sig
    ActToSymbols,
    ActSymbolPageToggle,
    ActNumpad,
    ActBackToPrimary,
    ActKanaAlphaToggle,
    ActExternalModeChange
extends NavigationAction {}

abstract sig TransitionRule {}
one sig
    SymNavR1,
    SymNavR2,
    SymNavR3,
    SymNavR4,
    SymNavR5,
    SymNavR6,
    SymNavR7,
    SymNavDefault
extends TransitionRule {}

sig PageTransitionInput {
    currentMode: one LayoutMode,
    currentSymbolPage: one SymbolPage,
    previousPrimaryMode: one PrimaryMode,
    action: one NavigationAction,
    externalTargetMode: lone LayoutMode
}

fun evalTransitionRule[i: PageTransitionInput]: one TransitionRule {
    (i.action = ActToSymbols) => SymNavR1 else
    (i.action = ActSymbolPageToggle and i.currentMode = ModeQwertySymbols and i.currentSymbolPage = Page1) => SymNavR2 else
    (i.action = ActSymbolPageToggle and i.currentMode = ModeQwertySymbols and i.currentSymbolPage = Page2) => SymNavR3 else
    (i.action = ActNumpad) => SymNavR4 else
    (i.action = ActBackToPrimary) => SymNavR5 else
    (i.action = ActKanaAlphaToggle) => SymNavR6 else
    (i.action = ActExternalModeChange and some i.externalTargetMode) => SymNavR7 else
    SymNavDefault
}

fun evalTransitionTargetMode[i: PageTransitionInput]: one LayoutMode {
    let r = evalTransitionRule[i] |
        (r = SymNavR1 or r = SymNavR2 or r = SymNavR3) => ModeQwertySymbols else
        (r = SymNavR4) => ModeNumber else
        (r = SymNavR5) => ((i.previousPrimaryMode = PrimaryQwerty) => ModeQwerty else ModeKana) else
        (r = SymNavR6) => ((i.currentMode = ModeKana) => ModeQwerty else ModeKana) else
        (r = SymNavR7) => i.externalTargetMode else
        i.currentMode
}

fun evalTransitionTargetPage[i: PageTransitionInput]: one SymbolPage {
    let r = evalTransitionRule[i] |
        (r = SymNavR2) => Page2 else
        (r = SymNavR7 and i.externalTargetMode = ModeQwertySymbols and i.currentMode = ModeQwertySymbols) => i.currentSymbolPage else
        (r = SymNavDefault and i.currentMode = ModeQwertySymbols) => i.currentSymbolPage else
        Page1
}

fun evalTransitionShouldNotify[i: PageTransitionInput]: one Bool {
    let r = evalTransitionRule[i], target = evalTransitionTargetMode[i] |
        (r = SymNavR2 or r = SymNavR3 or r = SymNavDefault) => False else
        (target != i.currentMode) => True else
        False
}

// =========================================================================
// 2. DMN Table 2: QwertyLongPressPopupPolicy
// =========================================================================

abstract sig LongPressTrigger {}
one sig TrigHoldTimeout, TrigUpwardFlick extends LongPressTrigger {}

abstract sig OptionCountBucket {}
one sig OptZero, OptOne, OptMulti extends OptionCountBucket {}

abstract sig PopupAction {}
one sig PopNone, PopSingleAlternate, PopMultiOptionStrip extends PopupAction {}

abstract sig LongPressRule {}
one sig LpR1, LpR2, LpR3, LpR4, LpR5, LpDefault extends LongPressRule {}

sig LongPressPopupInput {
    mode: one LayoutMode,
    trigger: one LongPressTrigger,
    hasVisibleSubLabel: one Bool,
    optionBucket: one OptionCountBucket,
    isSwiping: one Bool
}

fun evalLongPressRule[i: LongPressPopupInput]: one LongPressRule {
    (i.isSwiping = True or i.optionBucket = OptZero) => LpR1 else
    (i.trigger = TrigUpwardFlick and (i.mode != ModeQwerty or i.hasVisibleSubLabel = False)) => LpR2 else
    (i.trigger = TrigUpwardFlick) => LpR3 else
    (i.optionBucket = OptOne) => LpR4 else
    (i.trigger = TrigHoldTimeout and i.optionBucket = OptMulti) => LpR5 else
    LpDefault
}

fun evalPopupAction[i: LongPressPopupInput]: one PopupAction {
    let r = evalLongPressRule[i] |
        (r = LpR3 or r = LpR4) => PopSingleAlternate else
        (r = LpR5) => PopMultiOptionStrip else
        PopNone
}

// =========================================================================
// 3. Safety Assertions
// =========================================================================

assert SymbolTransitionPolicyIsTotal {
    all i: PageTransitionInput | one evalTransitionRule[i]
}
check SymbolTransitionPolicyIsTotal for 4

assert LongPressPolicyIsTotal {
    all i: LongPressPopupInput | one evalLongPressRule[i]
}
check LongPressPolicyIsTotal for 4

assert NonSymbolModesAlwaysResetToPage1 {
    all i: PageTransitionInput |
        (evalTransitionTargetMode[i] != ModeQwertySymbols) implies
            evalTransitionTargetPage[i] = Page1
    all i: PageTransitionInput |
        (i.currentMode != ModeQwertySymbols and evalTransitionTargetMode[i] = ModeQwertySymbols) implies
            evalTransitionTargetPage[i] = Page1
}
check NonSymbolModesAlwaysResetToPage1 for 4

assert SymbolPagesAreInvolutionAndNeverTrap {
    all i1, i2: PageTransitionInput |
        (i1.currentMode = ModeQwertySymbols and
         i1.currentSymbolPage = Page1 and
         i1.action = ActSymbolPageToggle and
         i2.currentMode = evalTransitionTargetMode[i1] and
         i2.currentSymbolPage = evalTransitionTargetPage[i1] and
         i2.action = ActSymbolPageToggle) implies
            (evalTransitionTargetMode[i1] = ModeQwertySymbols and
             evalTransitionTargetPage[i1] = Page2 and
             evalTransitionShouldNotify[i1] = False and
             evalTransitionTargetMode[i2] = ModeQwertySymbols and
             evalTransitionTargetPage[i2] = Page1 and
             evalTransitionShouldNotify[i2] = False)
    all i: PageTransitionInput |
        (i.currentMode = ModeQwertySymbols and i.action = ActBackToPrimary) implies
            (evalTransitionTargetMode[i] != ModeQwertySymbols and
             evalTransitionTargetPage[i] = Page1 and
             evalTransitionShouldNotify[i] = True)
    all i: PageTransitionInput |
        (i.currentMode = ModeQwertySymbols and i.action = ActNumpad) implies
            (evalTransitionTargetMode[i] = ModeNumber and
             evalTransitionTargetPage[i] = Page1 and
             evalTransitionShouldNotify[i] = True)
}
check SymbolPagesAreInvolutionAndNeverTrap for 4

assert UpwardFlickNeverTriggersWithoutVisibleSubLabelOrOnSymbols {
    all i: LongPressPopupInput |
        (i.trigger = TrigUpwardFlick and (i.mode != ModeQwerty or i.hasVisibleSubLabel = False)) implies
            evalPopupAction[i] = PopNone
}
check UpwardFlickNeverTriggersWithoutVisibleSubLabelOrOnSymbols for 4

assert SwipingBlocksLongPressPopup {
    all i: LongPressPopupInput |
        (i.isSwiping = True) implies evalPopupAction[i] = PopNone
}
check SwipingBlocksLongPressPopup for 4

// =========================================================================
// 4. Reachability Predicates (Non-Vacuity)
// =========================================================================

pred canTogglePage1ToPage2AndBack {
    some i1, i2: PageTransitionInput |
        i1.currentMode = ModeQwertySymbols and
        i1.currentSymbolPage = Page1 and
        i1.action = ActSymbolPageToggle and
        evalTransitionTargetMode[i1] = ModeQwertySymbols and
        evalTransitionTargetPage[i1] = Page2 and
        evalTransitionShouldNotify[i1] = False and
        i2.currentMode = ModeQwertySymbols and
        i2.currentSymbolPage = Page2 and
        i2.action = ActSymbolPageToggle and
        evalTransitionTargetMode[i2] = ModeQwertySymbols and
        evalTransitionTargetPage[i2] = Page1 and
        evalTransitionShouldNotify[i2] = False
}
run canTogglePage1ToPage2AndBack for 4

pred canExitPage2ToQwertyResettingPage1 {
    some i: PageTransitionInput |
        i.currentMode = ModeQwertySymbols and
        i.currentSymbolPage = Page2 and
        i.previousPrimaryMode = PrimaryQwerty and
        i.action = ActBackToPrimary and
        evalTransitionTargetMode[i] = ModeQwerty and
        evalTransitionTargetPage[i] = Page1 and
        evalTransitionShouldNotify[i] = True
}
run canExitPage2ToQwertyResettingPage1 for 4

pred canOpenMultiOptionStripOnSymbols {
    some i: LongPressPopupInput |
        i.mode = ModeQwertySymbols and
        i.trigger = TrigHoldTimeout and
        i.hasVisibleSubLabel = False and
        i.optionBucket = OptMulti and
        i.isSwiping = False and
        evalPopupAction[i] = PopMultiOptionStrip
}
run canOpenMultiOptionStripOnSymbols for 4

pred canFlickUpOnQwertyLetterSubLabel {
    some i: LongPressPopupInput |
        i.mode = ModeQwerty and
        i.trigger = TrigUpwardFlick and
        i.hasVisibleSubLabel = True and
        i.optionBucket = OptMulti and
        i.isSwiping = False and
        evalPopupAction[i] = PopSingleAlternate
}
run canFlickUpOnQwertyLetterSubLabel for 4
