module jotinput/swipe_number_row_alnum

open util/boolean

/**
 * Formal Alloy 6 Specification for JotInput BC-4 QWERTY Number-Row Swipe Support:
 *   1. SwipeNumberRowRoutingPolicy (3-row alpha vs 4-row alnum vs dual arbitration)
 *   2. SwipeAlphaAlnumArbitrationPolicy (protecting alpha overshoots while enabling 1on1/k8s/b2b)
 */

// ---------------------------------------------------------------------------
// Part 1: SwipeNumberRowRoutingPolicy (DMN FIRST Hit Policy)
// ---------------------------------------------------------------------------

abstract sig RouteRule {}
one sig SwNumR1, SwNumR2, SwNumR3, SwNumR4, SwNumDefault extends RouteRule {}

abstract sig RouteAction {}
one sig ActAlphaOnly3Row, ActAlnumPrimary4Row, ActDualArbitrate extends RouteAction {}

sig RouteQuery {
    hasNumberRow: one Bool,
    startedOnDigit: one Bool,      // startYAlpha < 0.0
    endedInNumberRow: one Bool,    // endYAlpha <= -0.10
    midStrokeDeepVisit: one Bool   // minYAlpha <= -0.11
}

pred swNumR1Matches[q: RouteQuery] {
    q.hasNumberRow = False
}

pred swNumR2Matches[q: RouteQuery] {
    not swNumR1Matches[q] and q.startedOnDigit = True
}

pred swNumR3Matches[q: RouteQuery] {
    not swNumR1Matches[q] and not swNumR2Matches[q] and q.endedInNumberRow = True
}

pred swNumR4Matches[q: RouteQuery] {
    not swNumR1Matches[q] and not swNumR2Matches[q] and not swNumR3Matches[q] and
    q.midStrokeDeepVisit = True
}

fun evalRouteRule[q: RouteQuery]: one RouteRule {
    swNumR1Matches[q] => SwNumR1 else
    swNumR2Matches[q] => SwNumR2 else
    swNumR3Matches[q] => SwNumR3 else
    swNumR4Matches[q] => SwNumR4 else
    SwNumDefault
}

fun evalRouteAction[q: RouteQuery]: one RouteAction {
    let r = evalRouteRule[q] |
        (r = SwNumR1) => ActAlphaOnly3Row else
        (r = SwNumR2) => ActAlnumPrimary4Row else
        (r = SwNumR3) => ActDualArbitrate else
        (r = SwNumR4) => ActDualArbitrate else
        ActAlphaOnly3Row
}

// ---------------------------------------------------------------------------
// Part 2: SwipeAlphaAlnumArbitrationPolicy (DMN FIRST Hit Policy)
// ---------------------------------------------------------------------------

abstract sig ArbRule {}
one sig
    SwArbR1, SwArbR2, SwArbR3, SwArbR4, SwArbR5, SwArbR6, SwArbR7, SwArbR8, SwArbDefault
extends ArbRule {}

abstract sig ArbAction {}
one sig
    ActPreferAlpha,
    ActPreferAlnum,
    ActPreferAlnumWithAlphaAlt,
    ActPreferAlphaWithAlnumAlt
extends ArbAction {}

sig ArbQuery {
    hasAlphaCandidate: one Bool,
    hasAlnumCandidate: one Bool,
    startedOnDigit: one Bool,
    userOrAdaptiveValid: one Bool,  // isUserOrAdaptiveAlnum && alnum_tot >= -6.0
    corpusLexiconValid: one Bool,   // isCorpusLexiconAlnum && alnum_tot >= -5.5
    alphaCertain: one Bool,         // alpha_tot >= -0.05
    alphaStrong: one Bool,          // alpha_tot >= -0.85
    alphaDegraded: one Bool,        // alpha_tot < -1.0
    deepDigitCenter: one Bool,      // minYAlpha <= -0.15
    alnumOverrideStrong: one Bool,  // alnum_tot >= -2.0
    alnumOpenValid: one Bool        // alnum_tot >= -4.5
} {
    // Threshold monotonicity facts matching real number line
    alphaCertain = True implies alphaStrong = True
    alphaStrong = True implies alphaDegraded = False
    alnumOverrideStrong = True implies alnumOpenValid = True
    userOrAdaptiveValid = True implies hasAlnumCandidate = True
    corpusLexiconValid = True implies hasAlnumCandidate = True
    alnumOpenValid = True implies hasAlnumCandidate = True
}

pred swArbR1Matches[q: ArbQuery] {
    q.hasAlnumCandidate = False
}

pred swArbR2Matches[q: ArbQuery] {
    not swArbR1Matches[q] and q.hasAlphaCandidate = False
}

pred swArbR3Matches[q: ArbQuery] {
    not swArbR1Matches[q] and not swArbR2Matches[q] and q.startedOnDigit = True
}

pred swArbR4Matches[q: ArbQuery] {
    not swArbR1Matches[q] and not swArbR2Matches[q] and not swArbR3Matches[q] and
    q.userOrAdaptiveValid = True
}

pred swArbR5Matches[q: ArbQuery] {
    not swArbR1Matches[q] and not swArbR2Matches[q] and not swArbR3Matches[q] and
    not swArbR4Matches[q] and q.corpusLexiconValid = True
}

pred swArbR6Matches[q: ArbQuery] {
    not swArbR1Matches[q] and not swArbR2Matches[q] and not swArbR3Matches[q] and
    not swArbR4Matches[q] and not swArbR5Matches[q] and q.alphaCertain = True
}

pred swArbR7Matches[q: ArbQuery] {
    not swArbR1Matches[q] and not swArbR2Matches[q] and not swArbR3Matches[q] and
    not swArbR4Matches[q] and not swArbR5Matches[q] and not swArbR6Matches[q] and
    q.alphaStrong = True and (q.deepDigitCenter = False or q.alnumOverrideStrong = False)
}

pred swArbR8Matches[q: ArbQuery] {
    not swArbR1Matches[q] and not swArbR2Matches[q] and not swArbR3Matches[q] and
    not swArbR4Matches[q] and not swArbR5Matches[q] and not swArbR6Matches[q] and
    not swArbR7Matches[q] and
    q.alnumOpenValid = True and (q.alphaDegraded = True or q.deepDigitCenter = True)
}

fun evalArbRule[q: ArbQuery]: one ArbRule {
    swArbR1Matches[q] => SwArbR1 else
    swArbR2Matches[q] => SwArbR2 else
    swArbR3Matches[q] => SwArbR3 else
    swArbR4Matches[q] => SwArbR4 else
    swArbR5Matches[q] => SwArbR5 else
    swArbR6Matches[q] => SwArbR6 else
    swArbR7Matches[q] => SwArbR7 else
    swArbR8Matches[q] => SwArbR8 else
    SwArbDefault
}

fun evalArbAction[q: ArbQuery]: one ArbAction {
    let r = evalArbRule[q] |
        (r = SwArbR1) => ActPreferAlpha else
        (r = SwArbR2) => ActPreferAlnum else
        (r = SwArbR3) => ActPreferAlnum else
        (r = SwArbR4) => ActPreferAlnumWithAlphaAlt else
        (r = SwArbR5) => ActPreferAlnumWithAlphaAlt else
        (r = SwArbR6) => ActPreferAlphaWithAlnumAlt else
        (r = SwArbR7) => ActPreferAlphaWithAlnumAlt else
        (r = SwArbR8) => ActPreferAlnumWithAlphaAlt else
        ActPreferAlphaWithAlnumAlt
}

// ---------------------------------------------------------------------------
// Safety Assertions
// ---------------------------------------------------------------------------

assert RoutingTableIsTotal {
    all q: RouteQuery | one evalRouteRule[q] and one evalRouteAction[q]
}

assert NoNumberRowAlwaysRoutesAlphaOnly {
    all q: RouteQuery |
        q.hasNumberRow = False implies evalRouteAction[q] = ActAlphaOnly3Row
}

assert DigitStartAlwaysRoutesAlnumPrimary {
    all q: RouteQuery |
        (q.hasNumberRow = True and q.startedOnDigit = True) implies
            evalRouteAction[q] = ActAlnumPrimary4Row
}

assert PureAlphaTrajectoryNeverTriggers4Row {
    all q: RouteQuery |
        (q.startedOnDigit = False and q.endedInNumberRow = False and q.midStrokeDeepVisit = False) implies
            evalRouteAction[q] = ActAlphaOnly3Row
}

assert ArbitrationTableIsTotal {
    all q: ArbQuery | one evalArbRule[q] and one evalArbAction[q]
}

assert NoAlnumCandidateAlwaysPrefersAlpha {
    all q: ArbQuery |
        q.hasAlnumCandidate = False implies evalArbAction[q] = ActPreferAlpha
}

assert DigitStartAlwaysPrefersAlnum {
    all q: ArbQuery |
        (q.hasAlnumCandidate = True and q.startedOnDigit = True) implies
            evalArbAction[q] = ActPreferAlnum
}

assert UserOrLexiconAlnumWinsWhenSpatialValid {
    all q: ArbQuery |
        (q.hasAlphaCandidate = True and q.hasAlnumCandidate = True and
         (q.userOrAdaptiveValid = True or q.corpusLexiconValid = True)) implies
            (evalArbAction[q] = ActPreferAlnum or evalArbAction[q] = ActPreferAlnumWithAlphaAlt)
}

assert NearCertainAlphaNeverOverriddenByOpenAlnum {
    all q: ArbQuery |
        (q.hasAlphaCandidate = True and q.hasAlnumCandidate = True and
         q.startedOnDigit = False and q.userOrAdaptiveValid = False and q.corpusLexiconValid = False and
         q.alphaCertain = True) implies
            evalArbAction[q] = ActPreferAlphaWithAlnumAlt
}

// ---------------------------------------------------------------------------
// Non-Vacuity Reachability Predicates
// ---------------------------------------------------------------------------

pred canRouteAlnumPrimaryFor1on1 {
    some q: RouteQuery |
        q.hasNumberRow = True and q.startedOnDigit = True and evalRouteAction[q] = ActAlnumPrimary4Row
}

pred canArbitrateMidStrokeToAlnum {
    some rq: RouteQuery, aq: ArbQuery |
        rq.hasNumberRow = True and rq.startedOnDigit = False and rq.midStrokeDeepVisit = True and
        evalRouteAction[rq] = ActDualArbitrate and
        aq.hasAlphaCandidate = True and aq.hasAlnumCandidate = True and aq.startedOnDigit = False and
        aq.userOrAdaptiveValid = False and aq.corpusLexiconValid = False and
        aq.alphaCertain = False and aq.deepDigitCenter = True and aq.alnumOverrideStrong = True and
        evalArbAction[aq] = ActPreferAlnumWithAlphaAlt
}

pred canProtectAlphaOvershoot {
    some rq: RouteQuery, aq: ArbQuery |
        rq.hasNumberRow = True and rq.startedOnDigit = False and rq.endedInNumberRow = True and
        evalRouteAction[rq] = ActDualArbitrate and
        aq.hasAlphaCandidate = True and aq.hasAlnumCandidate = True and aq.startedOnDigit = False and
        aq.userOrAdaptiveValid = False and aq.corpusLexiconValid = False and
        aq.alphaCertain = True and evalArbAction[aq] = ActPreferAlphaWithAlnumAlt
}

check RoutingTableIsTotal for 5
check NoNumberRowAlwaysRoutesAlphaOnly for 5
check DigitStartAlwaysRoutesAlnumPrimary for 5
check PureAlphaTrajectoryNeverTriggers4Row for 5
check ArbitrationTableIsTotal for 6
check NoAlnumCandidateAlwaysPrefersAlpha for 6
check DigitStartAlwaysPrefersAlnum for 6
check UserOrLexiconAlnumWinsWhenSpatialValid for 6
check NearCertainAlphaNeverOverriddenByOpenAlnum for 6

run canRouteAlnumPrimaryFor1on1 for 3
run canArbitrateMidStrokeToAlnum for 4
run canProtectAlphaOvershoot for 4
