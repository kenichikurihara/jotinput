module jotinput/japanese_punctuation_comma_safety

open util/boolean

/**
 * Formal Alloy 6 Specification for Japanese Comma (読点「、」) Boundary Arbitration
 * (`JapanesePunctuationDecisionModel` / `JapaneseCommaBoundaryDecisionTable`, BC-3).
 *
 * Verifies:
 * 1. Totality across all combinations of morphological boundary signals.
 * 2. Non-boundary morpheme sequences never receive a comma.
 * 3. Intra-bunsetsu bound right-contexts (e.g. もので+はない, ため+に, たら+かし) never split.
 * 4. Non-predicate left contexts (e.g. そこ+から, 3月くらい+から) never receive a subordinate comma.
 * 5. Tight modal complements (見れたら+いい) and purpose nominalizer のに never split.
 * 6. Dense clause commas (< 5 chars without pause) and short segments are suppressed.
 * 7. Long-span topic markers insert commas strictly on long unpunctuated spans.
 */

abstract sig BoundaryCategory {}
one sig CatNonBoundary, CatSubordinateConj, CatConditionalAux, CatInitialConnective, CatLongSpanTopic
    extends BoundaryCategory {}

abstract sig CommaAction {}
one sig ActSuppressNonBoundary,
        ActSuppressBoundRight,
        ActSuppressNonPredicateLeft,
        ActSuppressTightModalOrPurpose,
        ActSuppressShortOrDense,
        ActInsertConnective,
        ActInsertClause,
        ActInsertLongSpanTopic
    extends CommaAction {}

sig CommaBoundaryInput {
    category: one BoundaryCategory,
    precedingPredicateValid: one Bool,
    nextTokenIsBoundOrSymbol: one Bool,
    nextTokenIsTightModal: one Bool,
    isPurposeNominalizerNoni: one Bool,
    leftSegmentShort: one Bool,       // leftSegmentLength < 4
    denseRecentComma: one Bool,       // distanceSinceLastComma < 5
    hasPauseHint: one Bool,
    isLongSpanSegment: one Bool       // unpunctuated segment >= 18 chars
}

fun evalCommaDecision[i: CommaBoundaryInput]: one CommaAction {
    (i.category = CatNonBoundary) => ActSuppressNonBoundary else
    (i.nextTokenIsBoundOrSymbol = True) => ActSuppressBoundRight else
    (i.category = CatSubordinateConj and i.precedingPredicateValid = False) => ActSuppressNonPredicateLeft else
    (i.category = CatConditionalAux and i.nextTokenIsTightModal = True) => ActSuppressTightModalOrPurpose else
    (i.category = CatSubordinateConj and i.isPurposeNominalizerNoni = True) => ActSuppressTightModalOrPurpose else
    (i.category = CatInitialConnective) => ActInsertConnective else
    (i.category = CatLongSpanTopic and i.isLongSpanSegment = True) => ActInsertLongSpanTopic else
    (i.category = CatLongSpanTopic and i.isLongSpanSegment = False) => ActSuppressShortOrDense else
    (i.leftSegmentShort = True or (i.denseRecentComma = True and i.hasPauseHint = False)) => ActSuppressShortOrDense else
    (i.category in (CatSubordinateConj + CatConditionalAux)) => ActInsertClause else
    ActSuppressNonBoundary
}

pred isInserted[a: CommaAction] {
    a in (ActInsertConnective + ActInsertClause + ActInsertLongSpanTopic)
}

// --- Safety Assertions ---

assert CommaTableIsTotal {
    all i: CommaBoundaryInput | one evalCommaDecision[i]
}

assert NonBoundaryNeverInsertsComma {
    all i: CommaBoundaryInput |
        i.category = CatNonBoundary implies not isInserted[evalCommaDecision[i]]
}

assert BoundRightContextNeverSplitsBunsetsu {
    all i: CommaBoundaryInput |
        i.nextTokenIsBoundOrSymbol = True implies not isInserted[evalCommaDecision[i]]
}

assert NonPredicateLeftNeverInsertsSubordinateComma {
    all i: CommaBoundaryInput |
        (i.category = CatSubordinateConj and i.precedingPredicateValid = False)
        implies not isInserted[evalCommaDecision[i]]
}

assert TightModalAndPurposeNoniNeverSplit {
    all i: CommaBoundaryInput |
        ((i.category = CatConditionalAux and i.nextTokenIsTightModal = True) or
         (i.category = CatSubordinateConj and i.isPurposeNominalizerNoni = True))
        implies not isInserted[evalCommaDecision[i]]
}

assert DenseClauseCommaSuppressedWithoutPause {
    all i: CommaBoundaryInput |
        (i.category in (CatSubordinateConj + CatConditionalAux) and
         (i.leftSegmentShort = True or (i.denseRecentComma = True and i.hasPauseHint = False)))
        implies not isInserted[evalCommaDecision[i]]
}

assert LongSpanTopicOnlyWhenLong {
    all i: CommaBoundaryInput |
        evalCommaDecision[i] = ActInsertLongSpanTopic
        implies (i.category = CatLongSpanTopic and i.isLongSpanSegment = True and i.nextTokenIsBoundOrSymbol = False)
}

// --- Non-vacuity Reachability Predicates ---

pred canInsertClauseComma {
    some i: CommaBoundaryInput | evalCommaDecision[i] = ActInsertClause
}

pred canInsertConnectiveComma {
    some i: CommaBoundaryInput | evalCommaDecision[i] = ActInsertConnective
}

pred canInsertLongSpanTopicComma {
    some i: CommaBoundaryInput | evalCommaDecision[i] = ActInsertLongSpanTopic
}

pred canSuppressBoundRight {
    some i: CommaBoundaryInput | evalCommaDecision[i] = ActSuppressBoundRight
}

pred canSuppressNonPredicateLeft {
    some i: CommaBoundaryInput | evalCommaDecision[i] = ActSuppressNonPredicateLeft
}

check CommaTableIsTotal for 5
check NonBoundaryNeverInsertsComma for 5
check BoundRightContextNeverSplitsBunsetsu for 5
check NonPredicateLeftNeverInsertsSubordinateComma for 5
check TightModalAndPurposeNoniNeverSplit for 5
check DenseClauseCommaSuppressedWithoutPause for 5
check LongSpanTopicOnlyWhenLong for 5

run canInsertClauseComma for 4
run canInsertConnectiveComma for 4
run canInsertLongSpanTopicComma for 4
run canSuppressBoundRight for 4
run canSuppressNonPredicateLeft for 4
