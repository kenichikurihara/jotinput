module jotinput/dmn_decision_safety

open util/boolean

/**
 * Formal Alloy 6 Specification for JotInput DMN Decision Tables:
 * 1. BC-2 TapSafeCandidateOrdering (Policy ⑤)
 * 2. BC-8 ClipboardSuggestionEligibility
 * 3. General FIRST-hit DMN DecisionTable Totality
 */

// --- Part 1: TapSafeCandidateOrdering (BC-2) ---

abstract sig TapSafeRule {}
one sig TapSafeR1, TapSafeR2, TapSafeR3, TapSafeR4, TapSafeDefault extends TapSafeRule {}

sig TapSafeInput {
    hasInitialTop1: one Bool,
    top1Unchanged: one Bool,
    withinSafeWindow: one Bool,
    userTouching: one Bool,
    preservedPartial: one Bool,
    newTopFull: one Bool,
    highUtilityPrediction: one Bool
}

pred tapSafeR1Matches[i: TapSafeInput] {
    i.hasInitialTop1 = False or i.top1Unchanged = True
}

pred tapSafeR2Matches[i: TapSafeInput] {
    not tapSafeR1Matches[i] and
    i.withinSafeWindow = True and i.userTouching = False
}

pred tapSafeR3Matches[i: TapSafeInput] {
    not tapSafeR1Matches[i] and
    not tapSafeR2Matches[i] and
    i.preservedPartial = True and i.newTopFull = True
}

pred tapSafeR4Matches[i: TapSafeInput] {
    not tapSafeR1Matches[i] and
    not tapSafeR2Matches[i] and
    not tapSafeR3Matches[i] and
    i.userTouching = False and i.highUtilityPrediction = True
}

fun evalTapSafeRule[i: TapSafeInput]: one TapSafeRule {
    tapSafeR1Matches[i] => TapSafeR1 else
    tapSafeR2Matches[i] => TapSafeR2 else
    tapSafeR3Matches[i] => TapSafeR3 else
    tapSafeR4Matches[i] => TapSafeR4 else
    TapSafeDefault
}

fun isPinnedTop1[i: TapSafeInput]: one Bool {
    (evalTapSafeRule[i] = TapSafeDefault) => True else False
}

// Assertion 1: Every TapSafeInput resolves to a unique rule (totality)
assert TapSafeTableIsTotal {
    all i: TapSafeInput | one evalTapSafeRule[i]
}

// Assertion 2: Never pins when Top-1 is absent or unchanged
assert NeverPinsWhenTop1UnchangedOrAbsent {
    all i: TapSafeInput |
        (i.hasInitialTop1 = False or i.top1Unchanged = True) implies isPinnedTop1[i] = False
}

// Assertion 3: Never pins within 100ms window unless user is touching the candidate strip
assert NeverPinsWithinWindowUnlessTouching {
    all i: TapSafeInput |
        (i.withinSafeWindow = True and i.userTouching = False) implies isPinnedTop1[i] = False
}

// Assertion 4: Never pins partial prefix when full-span candidate is promoted
assert NeverPinsPartialOverFullSpan {
    all i: TapSafeInput |
        (i.preservedPartial = True and i.newTopFull = True) implies isPinnedTop1[i] = False
}

// Assertion 4b: Never pins when high-utility prediction promotes and user is not touching
assert NeverPinsHighUtilityPredictionWhenNotTouching {
    all i: TapSafeInput |
        (i.userTouching = False and i.highUtilityPrediction = True) implies isPinnedTop1[i] = False
}

// Assertion 4c: Always pins high-utility prediction after window if user IS touching strip (and not partial->full)
assert PinsPredictionWhenUserTouchingAfterWindow {
    all i: TapSafeInput |
        (i.hasInitialTop1 = True and i.top1Unchanged = False and
         i.withinSafeWindow = False and i.userTouching = True and
         not (i.preservedPartial = True and i.newTopFull = True)) implies isPinnedTop1[i] = True
}

// --- Part 2: ClipboardSuggestionEligibility (BC-8) ---

sig ClipboardInput {
    inputViewActive: one Bool,
    voiceIdle: one Bool,
    historyShowing: one Bool,
    keyboardComposing: one Bool,
    streamingComposing: one Bool,
    typingSessionActive: one Bool,
    nonClipboardCandidates: one Bool
}

fun evalClipboardEligible[c: ClipboardInput]: one Bool {
    (c.inputViewActive = True and
     c.voiceIdle = True and
     c.historyShowing = False and
     c.keyboardComposing = False and
     c.streamingComposing = False and
     c.typingSessionActive = False and
     c.nonClipboardCandidates = False) => True else False
}

// Assertion 5: Clipboard suggestion never intrudes during composing, typing, or active voice
assert ClipboardNeverIntrudesDuringActiveInput {
    all c: ClipboardInput |
        (c.keyboardComposing = True or
         c.streamingComposing = True or
         c.typingSessionActive = True or
         c.voiceIdle = False) implies evalClipboardEligible[c] = False
}

// Non-vacuity reachability checks
pred canPinTop1Safely {
    some i: TapSafeInput | isPinnedTop1[i] = True
}

pred canPromoteHighUtilityPrediction {
    some i: TapSafeInput | evalTapSafeRule[i] = TapSafeR4
}

pred canShowClipboardSuggestion {
    some c: ClipboardInput | evalClipboardEligible[c] = True
}

// --- Part 3: ViewportAwareCandidateOrdering (UI-Idea 1 + 2 + 8) ---

abstract sig ViewportRule {}
one sig VpSafeR1, VpSafeR2, VpSafeR3, VpSafeDefault extends ViewportRule {}

abstract sig UiRenderStrategy {}
one sig StrategyDirectSinglePass, StrategyPhase2HeroAndOffscreen, StrategyPhase2HighlightAndOffscreen, StrategyDeferWhileTouching extends UiRenderStrategy {}

sig ViewportOrderingInput {
    isPhase1AlreadyRendered: one Bool,
    hasReservedHeroSlot: one Bool,
    isUserTouchingStrip: one Bool
}

pred vpSafeR1Matches[i: ViewportOrderingInput] {
    i.isUserTouchingStrip = True and i.isPhase1AlreadyRendered = True
}

pred vpSafeR2Matches[i: ViewportOrderingInput] {
    not vpSafeR1Matches[i] and
    i.isPhase1AlreadyRendered = False
}

pred vpSafeR3Matches[i: ViewportOrderingInput] {
    not vpSafeR1Matches[i] and
    not vpSafeR2Matches[i] and
    i.isPhase1AlreadyRendered = True and i.hasReservedHeroSlot = True
}

fun evalViewportRule[i: ViewportOrderingInput]: one ViewportRule {
    vpSafeR1Matches[i] => VpSafeR1 else
    vpSafeR2Matches[i] => VpSafeR2 else
    vpSafeR3Matches[i] => VpSafeR3 else
    VpSafeDefault
}

fun evalViewportStrategy[i: ViewportOrderingInput]: one UiRenderStrategy {
    vpSafeR1Matches[i] => StrategyDeferWhileTouching else
    vpSafeR2Matches[i] => StrategyDirectSinglePass else
    vpSafeR3Matches[i] => StrategyPhase2HeroAndOffscreen else
    StrategyPhase2HighlightAndOffscreen
}

// Assertion 6: ViewportAwareCandidateOrdering is total
assert ViewportTableIsTotal {
    all i: ViewportOrderingInput | one evalViewportRule[i]
}

// Assertion 7: Completing within 50ms Micro-Wait (Phase 1 not rendered) always uses Single-Pass SLM
assert MicroWaitBypassesPlaceholder {
    all i: ViewportOrderingInput |
        i.isPhase1AlreadyRendered = False implies evalViewportStrategy[i] = StrategyDirectSinglePass
}

// Assertion 8: Active touch after Phase 1 always defers DOM mutation
assert ActiveTouchDefersUpdate {
    all i: ViewportOrderingInput |
        (i.isUserTouchingStrip = True and i.isPhase1AlreadyRendered = True) implies
            evalViewportStrategy[i] = StrategyDeferWhileTouching
}

// Assertion 9: Phase 2 never mutates frozen Zone B and only reranks off-screen Zone C
assert Phase2PreservesViewportWhenNotTouching {
    all i: ViewportOrderingInput |
        (i.isPhase1AlreadyRendered = True and i.isUserTouchingStrip = False) implies
            (evalViewportStrategy[i] = StrategyPhase2HeroAndOffscreen or
             evalViewportStrategy[i] = StrategyPhase2HighlightAndOffscreen)
}

// Assertion 9b: Without reserved Hero Slot, Phase 2 highlights Above-the-Fold in-place and reranks off-screen Zone C
assert Phase2WithoutHeroUsesHighlightOnlyAndOffscreen {
    all i: ViewportOrderingInput |
        (i.isPhase1AlreadyRendered = True and i.isUserTouchingStrip = False and i.hasReservedHeroSlot = False) implies
            evalViewportStrategy[i] = StrategyPhase2HighlightAndOffscreen
}

// Assertion 9c: With reserved Hero Slot, Phase 2 populates Hero Slot and preserves Zone B
assert Phase2WithHeroPopulatesHeroSlot {
    all i: ViewportOrderingInput |
        (i.isPhase1AlreadyRendered = True and i.isUserTouchingStrip = False and i.hasReservedHeroSlot = True) implies
            evalViewportStrategy[i] = StrategyPhase2HeroAndOffscreen
}

pred canApplyPhase2HeroAndOffscreen {
    some i: ViewportOrderingInput | evalViewportRule[i] = VpSafeR3
}

pred canApplyPhase2HighlightOnlyWithoutHero {
    some i: ViewportOrderingInput |
        evalViewportRule[i] = VpSafeDefault and
        evalViewportStrategy[i] = StrategyPhase2HighlightAndOffscreen
}

// --- Part 3b: Phase1HeroPlaceholderPolicy (BC-2 Opt-In Hero Slot Default OFF) ---

abstract sig Phase1HeroRule {}
one sig Phase1HeroR1, Phase1HeroR2, Phase1HeroDefault extends Phase1HeroRule {}

sig Phase1HeroInput {
    isAntiJitterUiEnabled: one Bool,
    isHeroPlaceholderEnabled: one Bool
}

pred phase1HeroR1Matches[p: Phase1HeroInput] {
    p.isAntiJitterUiEnabled = False
}

pred phase1HeroR2Matches[p: Phase1HeroInput] {
    not phase1HeroR1Matches[p] and
    p.isHeroPlaceholderEnabled = True
}

fun evalPhase1HeroRule[p: Phase1HeroInput]: one Phase1HeroRule {
    phase1HeroR1Matches[p] => Phase1HeroR1 else
    phase1HeroR2Matches[p] => Phase1HeroR2 else
    Phase1HeroDefault
}

fun evalPhase1ReserveHero[p: Phase1HeroInput]: one Bool {
    (evalPhase1HeroRule[p] = Phase1HeroR2) => True else False
}

assert Phase1HeroTableIsTotal {
    all p: Phase1HeroInput | one evalPhase1HeroRule[p]
}

assert PlaceholderOffNeverReservesHeroSlot {
    all p: Phase1HeroInput |
        p.isHeroPlaceholderEnabled = False implies evalPhase1ReserveHero[p] = False
}

assert AntiJitterOffNeverReservesHeroSlot {
    all p: Phase1HeroInput |
        p.isAntiJitterUiEnabled = False implies evalPhase1ReserveHero[p] = False
}

pred canReserveHeroOnlyWhenOptedIn {
    some p: Phase1HeroInput |
        p.isAntiJitterUiEnabled = True and
        p.isHeroPlaceholderEnabled = True and
        evalPhase1ReserveHero[p] = True
}

// --- Part 4: SlmInvocationGate (BC-2 Idea A1 Smart-Safe Gate) ---

abstract sig SlmGateRule {}
one sig SlmGateR1, SlmGateR2, SlmGateR3, SlmGateR4, SlmGateR5, SlmGateR6, SlmGateR7, SlmGateDefault extends SlmGateRule {}

sig SlmGateInput {
    isRerankEnabled: one Bool,
    isSlmReady: one Bool,
    hasMultipleEffectiveCands: one Bool,
    hasSingleUserTop1: one Bool,
    competingUserDict: one Bool,
    hasTypoObservation: one Bool,
    multipleKanjiHomophones: one Bool,
    isExplicitConversion: one Bool,
    isShortReading: one Bool,
    hasClearViterbiMargin: one Bool
}

fact SlmGateInputConsistent {
    all g: SlmGateInput |
        not (g.hasSingleUserTop1 = True and g.competingUserDict = True)
}

pred slmGateR1Matches[g: SlmGateInput] {
    g.isRerankEnabled = False or g.isSlmReady = False
}

pred slmGateR2Matches[g: SlmGateInput] {
    not slmGateR1Matches[g] and
    g.hasMultipleEffectiveCands = False
}

pred slmGateR3Matches[g: SlmGateInput] {
    not slmGateR1Matches[g] and
    not slmGateR2Matches[g] and
    g.hasSingleUserTop1 = True and g.hasTypoObservation = False
}

pred slmGateR4Matches[g: SlmGateInput] {
    not slmGateR1Matches[g] and
    not slmGateR2Matches[g] and
    not slmGateR3Matches[g] and
    g.competingUserDict = True
}

pred slmGateR5Matches[g: SlmGateInput] {
    not slmGateR1Matches[g] and
    not slmGateR2Matches[g] and
    not slmGateR3Matches[g] and
    not slmGateR4Matches[g] and
    g.hasTypoObservation = True
}

pred slmGateR6Matches[g: SlmGateInput] {
    not slmGateR1Matches[g] and
    not slmGateR2Matches[g] and
    not slmGateR3Matches[g] and
    not slmGateR4Matches[g] and
    not slmGateR5Matches[g] and
    g.multipleKanjiHomophones = False
}

pred slmGateR7Matches[g: SlmGateInput] {
    not slmGateR1Matches[g] and
    not slmGateR2Matches[g] and
    not slmGateR3Matches[g] and
    not slmGateR4Matches[g] and
    not slmGateR5Matches[g] and
    not slmGateR6Matches[g] and
    g.isExplicitConversion = False and
    (g.isShortReading = True or g.hasClearViterbiMargin = True)
}

fun evalSlmGateRule[g: SlmGateInput]: one SlmGateRule {
    slmGateR1Matches[g] => SlmGateR1 else
    slmGateR2Matches[g] => SlmGateR2 else
    slmGateR3Matches[g] => SlmGateR3 else
    slmGateR4Matches[g] => SlmGateR4 else
    slmGateR5Matches[g] => SlmGateR5 else
    slmGateR6Matches[g] => SlmGateR6 else
    slmGateR7Matches[g] => SlmGateR7 else
    SlmGateDefault
}

fun shouldInvokeSlmGate[g: SlmGateInput]: one Bool {
    (evalSlmGateRule[g] = SlmGateR4 or
     evalSlmGateRule[g] = SlmGateR5 or
     evalSlmGateRule[g] = SlmGateDefault) => True else False
}

// Assertion 10: SlmInvocationGate is total
assert SlmGateTableIsTotal {
    all g: SlmGateInput | one evalSlmGateRule[g]
}

// Assertion 11: Never invokes SLM when disabled, unready, or single effective candidate
assert SlmGateNeverInvokesWhenUnreadyOrSingle {
    all g: SlmGateInput |
        (g.isRerankEnabled = False or g.isSlmReady = False or g.hasMultipleEffectiveCands = False) implies
            shouldInvokeSlmGate[g] = False
}

// Assertion 12: Always skips when an uncontested user dictionary word is Top-1 without typo observation
assert SlmGateAlwaysSkipsUncontestedUserDictWithoutTypo {
    all g: SlmGateInput |
        (g.hasSingleUserTop1 = True and g.hasTypoObservation = False) implies
            shouldInvokeSlmGate[g] = False
}

// Assertion 13: Never skips explicit 2+ Kanji/Katakana homophone conversion (unless disabled/unready/single/uncontested user Top-1)
assert SlmGateNeverSkipsExplicitKanjiHomophone {
    all g: SlmGateInput |
        (g.isRerankEnabled = True and g.isSlmReady = True and
         g.hasMultipleEffectiveCands = True and g.multipleKanjiHomophones = True and
         g.isExplicitConversion = True and
         not (g.hasSingleUserTop1 = True and g.hasTypoObservation = False)) implies
            shouldInvokeSlmGate[g] = True
}

// Assertion 14: Never skips competing user dictionary entries or typo observation candidates when ready
assert SlmGateNeverSkipsCompetingUserOrTypo {
    all g: SlmGateInput |
        (g.isRerankEnabled = True and g.isSlmReady = True and
         g.hasMultipleEffectiveCands = True and
         (g.competingUserDict = True or g.hasTypoObservation = True)) implies
            shouldInvokeSlmGate[g] = True
}

pred canSkipNonCompetingOrComposingSafely {
    some g1, g2: SlmGateInput |
        evalSlmGateRule[g1] = SlmGateR6 and evalSlmGateRule[g2] = SlmGateR7 and
        shouldInvokeSlmGate[g1] = False and shouldInvokeSlmGate[g2] = False
}

pred canInvokeOnAmbiguousHomophone {
    some g: SlmGateInput |
        evalSlmGateRule[g] = SlmGateDefault and shouldInvokeSlmGate[g] = True
}

// --- Part 5: ExtensionSlot1PromotionPolicy (BC-2 Finding 67) ---

abstract sig ExtSlot1Action {}
one sig ActPromoteSlot1, ActPlaceSlot2, ActKeepFullTop1 extends ExtSlot1Action {}

abstract sig ExtSlot1Rule {}
one sig ExtSlot1R1, ExtSlot1R2a, ExtSlot1R2b, ExtSlot1R3a, ExtSlot1R3b,
    ExtSlot1R4, ExtSlot1R5, ExtSlot1R6, ExtSlot1R7, ExtSlot1R8, ExtSlot1R9, ExtSlot1Default extends ExtSlot1Rule {}

sig ExtSlot1Input {
    isEnglishPool: one Bool,
    readingZeroOrOver4: one Bool,
    readingOne: one Bool,
    isContextCollocation: one Bool,
    isHistoryPreferred: one Bool,
    isStrictCoherent: one Bool,
    isDeadEndReading: one Bool,
    utilityExceedsMargin: one Bool,
    deadEndPositiveUtility: one Bool,
    historyBaseScoreBetter: one Bool,
    isPhraseChunk: one Bool
}

fact ExtSlot1InputConsistent {
    all x: ExtSlot1Input |
        not (x.readingZeroOrOver4 = True and x.readingOne = True)
}

pred extSlot1R1Matches[x: ExtSlot1Input] {
    x.isEnglishPool = True
}

pred extSlot1R2aMatches[x: ExtSlot1Input] {
    not extSlot1R1Matches[x] and
    x.readingZeroOrOver4 = True and x.isHistoryPreferred = True
}

pred extSlot1R2bMatches[x: ExtSlot1Input] {
    not extSlot1R1Matches[x] and
    not extSlot1R2aMatches[x] and
    x.readingZeroOrOver4 = True
}

pred extSlot1R3aMatches[x: ExtSlot1Input] {
    not extSlot1R1Matches[x] and
    not extSlot1R2aMatches[x] and
    not extSlot1R2bMatches[x] and
    x.isStrictCoherent = False and x.isDeadEndReading = False and x.isHistoryPreferred = True
}

pred extSlot1R3bMatches[x: ExtSlot1Input] {
    not extSlot1R1Matches[x] and
    not extSlot1R2aMatches[x] and
    not extSlot1R2bMatches[x] and
    not extSlot1R3aMatches[x] and
    x.isStrictCoherent = False and x.isDeadEndReading = False
}

pred extSlot1R4Matches[x: ExtSlot1Input] {
    not extSlot1R1Matches[x] and
    not extSlot1R2aMatches[x] and
    not extSlot1R2bMatches[x] and
    not extSlot1R3aMatches[x] and
    not extSlot1R3bMatches[x] and
    x.readingOne = True and x.isContextCollocation = True
}

pred extSlot1R5Matches[x: ExtSlot1Input] {
    not extSlot1R1Matches[x] and
    not extSlot1R2aMatches[x] and
    not extSlot1R2bMatches[x] and
    not extSlot1R3aMatches[x] and
    not extSlot1R3bMatches[x] and
    not extSlot1R4Matches[x] and
    x.readingOne = True and x.isHistoryPreferred = True
}

pred extSlot1R6Matches[x: ExtSlot1Input] {
    not extSlot1R1Matches[x] and
    not extSlot1R2aMatches[x] and
    not extSlot1R2bMatches[x] and
    not extSlot1R3aMatches[x] and
    not extSlot1R3bMatches[x] and
    not extSlot1R4Matches[x] and
    not extSlot1R5Matches[x] and
    x.readingOne = True
}

pred extSlot1R7Matches[x: ExtSlot1Input] {
    not extSlot1R1Matches[x] and
    not extSlot1R2aMatches[x] and
    not extSlot1R2bMatches[x] and
    not extSlot1R3aMatches[x] and
    not extSlot1R3bMatches[x] and
    not extSlot1R4Matches[x] and
    not extSlot1R5Matches[x] and
    not extSlot1R6Matches[x] and
    (x.isContextCollocation = True or
     x.utilityExceedsMargin = True or
     (x.isDeadEndReading = True and x.deadEndPositiveUtility = True) or
     (x.isHistoryPreferred = True and x.historyBaseScoreBetter = True))
}

pred extSlot1R8Matches[x: ExtSlot1Input] {
    not extSlot1R1Matches[x] and
    not extSlot1R2aMatches[x] and
    not extSlot1R2bMatches[x] and
    not extSlot1R3aMatches[x] and
    not extSlot1R3bMatches[x] and
    not extSlot1R4Matches[x] and
    not extSlot1R5Matches[x] and
    not extSlot1R6Matches[x] and
    not extSlot1R7Matches[x] and
    x.isHistoryPreferred = True
}

pred extSlot1R9Matches[x: ExtSlot1Input] {
    not extSlot1R1Matches[x] and
    not extSlot1R2aMatches[x] and
    not extSlot1R2bMatches[x] and
    not extSlot1R3aMatches[x] and
    not extSlot1R3bMatches[x] and
    not extSlot1R4Matches[x] and
    not extSlot1R5Matches[x] and
    not extSlot1R6Matches[x] and
    not extSlot1R7Matches[x] and
    not extSlot1R8Matches[x] and
    x.isPhraseChunk = True and
    x.isStrictCoherent = True
}

fun evalExtSlot1Rule[x: ExtSlot1Input]: one ExtSlot1Rule {
    extSlot1R1Matches[x] => ExtSlot1R1 else
    extSlot1R2aMatches[x] => ExtSlot1R2a else
    extSlot1R2bMatches[x] => ExtSlot1R2b else
    extSlot1R3aMatches[x] => ExtSlot1R3a else
    extSlot1R3bMatches[x] => ExtSlot1R3b else
    extSlot1R4Matches[x] => ExtSlot1R4 else
    extSlot1R5Matches[x] => ExtSlot1R5 else
    extSlot1R6Matches[x] => ExtSlot1R6 else
    extSlot1R7Matches[x] => ExtSlot1R7 else
    extSlot1R8Matches[x] => ExtSlot1R8 else
    extSlot1R9Matches[x] => ExtSlot1R9 else
    ExtSlot1Default
}

fun evalExtSlot1Action[x: ExtSlot1Input]: one ExtSlot1Action {
    (evalExtSlot1Rule[x] = ExtSlot1R4 or evalExtSlot1Rule[x] = ExtSlot1R7) => ActPromoteSlot1 else
    (evalExtSlot1Rule[x] = ExtSlot1R2a or evalExtSlot1Rule[x] = ExtSlot1R3a or
     evalExtSlot1Rule[x] = ExtSlot1R5 or evalExtSlot1Rule[x] = ExtSlot1R8 or
     evalExtSlot1Rule[x] = ExtSlot1R9) => ActPlaceSlot2 else
    ActKeepFullTop1
}

// Assertion 15: ExtensionSlot1PromotionPolicy is total
assert ExtSlot1TableIsTotal {
    all x: ExtSlot1Input | one evalExtSlot1Rule[x]
}

// Assertion 16: Incoherent non-dead-end extensions never promote to Slot 1
assert IncoherentExtensionNeverPromotesSlot1UnlessDeadEnd {
    all x: ExtSlot1Input |
        (x.isStrictCoherent = False and x.isDeadEndReading = False) implies
            evalExtSlot1Action[x] != ActPromoteSlot1
}

// Assertion 17: English pool never promotes extension over full-span Top-1
assert EnglishNeverPromotesExtensionSlot1 {
    all x: ExtSlot1Input |
        x.isEnglishPool = True implies evalExtSlot1Action[x] = ActKeepFullTop1
}

// Assertion 18: Single-mora reading without genuine context collocation never promotes phrase_chunk to Slot 1
assert SingleMoraNonCollocationNeverPromotesSlot1 {
    all x: ExtSlot1Input |
        (x.readingOne = True and x.isContextCollocation = False) implies
            evalExtSlot1Action[x] != ActPromoteSlot1
}

// Assertion 18b: Incoherent phrase chunk never promotes or captures Slot 2 without history/dead-end
assert IncoherentPhraseChunkNeverPromotes {
    all x: ExtSlot1Input |
        (x.isPhraseChunk = True and x.isStrictCoherent = False and
         x.isDeadEndReading = False and x.isHistoryPreferred = False) implies
            evalExtSlot1Action[x] = ActKeepFullTop1
}

pred canPromoteCoherentOrCollocationSlot1 {
    some x1, x2: ExtSlot1Input |
        evalExtSlot1Rule[x1] = ExtSlot1R4 and evalExtSlot1Action[x1] = ActPromoteSlot1 and
        evalExtSlot1Rule[x2] = ExtSlot1R7 and evalExtSlot1Action[x2] = ActPromoteSlot1 and
        x2.readingZeroOrOver4 = False and x2.readingOne = False and x2.isStrictCoherent = True
}

pred canPlaceCoherentPhraseChunkSlot2 {
    some x: ExtSlot1Input |
        evalExtSlot1Rule[x] = ExtSlot1R9 and evalExtSlot1Action[x] = ActPlaceSlot2
}

// --- Part 6: Stage2VerificationPolicy (BC-2 Adaptive BnB) ---

abstract sig Stage2VerAction {}
one sig ActForceTypoFull, ActAdaptiveBnbFull, ActSkipStage2 extends Stage2VerAction {}

abstract sig Stage2VerRule {}
one sig Stage2VerR1, Stage2VerR2, Stage2VerR3, Stage2VerR4, Stage2VerDefault extends Stage2VerRule {}

sig Stage2VerInput {
    isEnglishPool: one Bool,
    hasTypoCompetition: one Bool,
    hasSingleUncontestedUserExact: one Bool,
    hasMultiFullSpanTargets: one Bool
}

pred stage2VerR1Matches[s: Stage2VerInput] {
    s.hasTypoCompetition = True
}

pred stage2VerR2Matches[s: Stage2VerInput] {
    not stage2VerR1Matches[s] and
    s.isEnglishPool = True
}

pred stage2VerR3Matches[s: Stage2VerInput] {
    not stage2VerR1Matches[s] and
    not stage2VerR2Matches[s] and
    s.hasSingleUncontestedUserExact = True
}

pred stage2VerR4Matches[s: Stage2VerInput] {
    not stage2VerR1Matches[s] and
    not stage2VerR2Matches[s] and
    not stage2VerR3Matches[s] and
    s.hasMultiFullSpanTargets = True
}

fun evalStage2VerRule[s: Stage2VerInput]: one Stage2VerRule {
    stage2VerR1Matches[s] => Stage2VerR1 else
    stage2VerR2Matches[s] => Stage2VerR2 else
    stage2VerR3Matches[s] => Stage2VerR3 else
    stage2VerR4Matches[s] => Stage2VerR4 else
    Stage2VerDefault
}

fun evalStage2VerAction[s: Stage2VerInput]: one Stage2VerAction {
    evalStage2VerRule[s] = Stage2VerR1 => ActForceTypoFull else
    evalStage2VerRule[s] = Stage2VerR4 => ActAdaptiveBnbFull else
    ActSkipStage2
}

// Assertion 19: Stage2VerificationPolicy is total
assert Stage2VerTableIsTotal {
    all s: Stage2VerInput | one evalStage2VerRule[s]
}

// Assertion 20: Typo competition always forces full-span Stage-2 verification
assert TypoAlwaysForcesFullSpanStage2 {
    all s: Stage2VerInput |
        s.hasTypoCompetition = True implies evalStage2VerAction[s] = ActForceTypoFull
}

// Assertion 21: English pool or uncontested user exact skips Stage-2 when no typo competition exists
assert EnglishAndSingleUserExactSkipStage2 {
    all s: Stage2VerInput |
        (s.hasTypoCompetition = False and
         (s.isEnglishPool = True or s.hasSingleUncontestedUserExact = True)) implies
            evalStage2VerAction[s] = ActSkipStage2
}

// Assertion 22: Competing Japanese full-span homophones always select Adaptive BnB Stage-2
assert AmbiguousJapaneseFullSpanUsesAdaptiveBnb {
    all s: Stage2VerInput |
        (s.hasTypoCompetition = False and s.isEnglishPool = False and
         s.hasSingleUncontestedUserExact = False and s.hasMultiFullSpanTargets = True) implies
            evalStage2VerAction[s] = ActAdaptiveBnbFull
}

pred canSelectAllStage2VerificationModes {
    some s1, s2, s3: Stage2VerInput |
        evalStage2VerAction[s1] = ActForceTypoFull and
        evalStage2VerAction[s2] = ActAdaptiveBnbFull and
        evalStage2VerAction[s3] = ActSkipStage2
}

check TapSafeTableIsTotal for 4
check NeverPinsWhenTop1UnchangedOrAbsent for 4
check NeverPinsWithinWindowUnlessTouching for 4
check NeverPinsPartialOverFullSpan for 4
check NeverPinsHighUtilityPredictionWhenNotTouching for 4
check PinsPredictionWhenUserTouchingAfterWindow for 4
check ClipboardNeverIntrudesDuringActiveInput for 4
check ViewportTableIsTotal for 4
check MicroWaitBypassesPlaceholder for 4
check ActiveTouchDefersUpdate for 4
check Phase2PreservesViewportWhenNotTouching for 4
check Phase2WithoutHeroUsesHighlightOnlyAndOffscreen for 4
check Phase2WithHeroPopulatesHeroSlot for 4
check Phase1HeroTableIsTotal for 4
check PlaceholderOffNeverReservesHeroSlot for 4
check AntiJitterOffNeverReservesHeroSlot for 4
check SlmGateTableIsTotal for 4
check SlmGateNeverInvokesWhenUnreadyOrSingle for 4
check SlmGateAlwaysSkipsUncontestedUserDictWithoutTypo for 4
check SlmGateNeverSkipsExplicitKanjiHomophone for 4
check SlmGateNeverSkipsCompetingUserOrTypo for 4
check ExtSlot1TableIsTotal for 4
check IncoherentExtensionNeverPromotesSlot1UnlessDeadEnd for 4
check EnglishNeverPromotesExtensionSlot1 for 4
check SingleMoraNonCollocationNeverPromotesSlot1 for 4
check IncoherentPhraseChunkNeverPromotes for 4
check Stage2VerTableIsTotal for 4
check TypoAlwaysForcesFullSpanStage2 for 4
check EnglishAndSingleUserExactSkipStage2 for 4
check AmbiguousJapaneseFullSpanUsesAdaptiveBnb for 4
run canPinTop1Safely for 3
run canPromoteHighUtilityPrediction for 3
run canShowClipboardSuggestion for 3
run canApplyPhase2HeroAndOffscreen for 3
run canApplyPhase2HighlightOnlyWithoutHero for 3
run canReserveHeroOnlyWhenOptedIn for 3
run canSkipNonCompetingOrComposingSafely for 4
run canInvokeOnAmbiguousHomophone for 4
run canPromoteCoherentOrCollocationSlot1 for 4
run canPlaceCoherentPhraseChunkSlot2 for 4
run canSelectAllStage2VerificationModes for 4

