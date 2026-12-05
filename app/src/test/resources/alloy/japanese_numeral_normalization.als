module jotinput/japanese_numeral_normalization

open util/boolean

/**
 * Formal Alloy 6 Specification for JotInput Japanese Voice Numeral Normalization:
 *   1. NumeralFormatStylePolicy (DMN FIRST Hit Policy)
 *   2. NumeralConversionContextPolicy (DMN FIRST Hit Policy)
 */

// ---------------------------------------------------------------------------
// Part 1: NumeralFormatStylePolicy
// ---------------------------------------------------------------------------

abstract sig StyleRule {}
one sig
    NumStyleR1, NumStyleR2, NumStyleR3, NumStyleR4, NumStyleR5, NumStyleR6, NumStyleDefault
extends StyleRule {}

abstract sig FormatStyle {}
one sig
    StyleArabicPlain,
    StyleArabicZeroPadded,
    StyleHybridMyriad,
    StylePreserveKanjiMyriad
extends FormatStyle {}

sig StyleQuery {
    hasDecimalPoint: one Bool,
    hasMyriadUnit: one Bool,
    hasLargeScale: one Bool,
    hasArabicInput: one Bool,
    manIn1To9: one Bool,
    manGe10: one Bool,
    onesPositive: one Bool,
    allChunksSingleSigDigit: one Bool,
    isLeadingZeroCode: one Bool
} {
    hasLargeScale = True implies hasMyriadUnit = True
    manIn1To9 = True implies (hasMyriadUnit = True and manGe10 = False)
    manGe10 = True implies (hasMyriadUnit = True and manIn1To9 = False)
    hasMyriadUnit = True implies (hasLargeScale = True or manIn1To9 = True or manGe10 = True)
    isLeadingZeroCode = True implies (hasMyriadUnit = False and hasDecimalPoint = False)
}

pred numStyleR1[q: StyleQuery] {
    q.hasDecimalPoint = True and q.hasMyriadUnit = True
}

pred numStyleR2[q: StyleQuery] {
    not numStyleR1[q] and q.isLeadingZeroCode = True
}

pred numStyleR3[q: StyleQuery] {
    not numStyleR1[q] and not numStyleR2[q] and q.hasMyriadUnit = False
}

pred numStyleR4[q: StyleQuery] {
    not numStyleR1[q] and not numStyleR2[q] and not numStyleR3[q] and
    q.hasArabicInput = True and q.hasMyriadUnit = True
}

pred numStyleR5[q: StyleQuery] {
    not numStyleR1[q] and not numStyleR2[q] and not numStyleR3[q] and not numStyleR4[q] and
    q.hasLargeScale = False and q.manIn1To9 = True and q.onesPositive = True
}

pred numStyleR6[q: StyleQuery] {
    not numStyleR1[q] and not numStyleR2[q] and not numStyleR3[q] and
    not numStyleR4[q] and not numStyleR5[q] and
    q.allChunksSingleSigDigit = True
}

fun evalStyleRule[q: StyleQuery]: one StyleRule {
    numStyleR1[q] => NumStyleR1 else
    numStyleR2[q] => NumStyleR2 else
    numStyleR3[q] => NumStyleR3 else
    numStyleR4[q] => NumStyleR4 else
    numStyleR5[q] => NumStyleR5 else
    numStyleR6[q] => NumStyleR6 else
    NumStyleDefault
}

fun evalStyle[q: StyleQuery]: one FormatStyle {
    let r = evalStyleRule[q] |
        (r = NumStyleR1) => StyleHybridMyriad else
        (r = NumStyleR2) => StyleArabicZeroPadded else
        (r = NumStyleR3) => StyleArabicPlain else
        (r = NumStyleR4) => StyleHybridMyriad else
        (r = NumStyleR5) => StyleArabicPlain else
        (r = NumStyleR6) => StylePreserveKanjiMyriad else
        StyleHybridMyriad
}

// ---------------------------------------------------------------------------
// Part 2: NumeralConversionContextPolicy
// ---------------------------------------------------------------------------

abstract sig ContextKind {}
one sig
    KindUnitSuffix,
    KindAlnumPrefix,
    KindKeywordPrefix,
    KindFraction,
    KindDecimalStandalone,
    KindRatioDimension,
    KindRangeEndpoint
extends ContextKind {}

abstract sig ContextRule {}
one sig
    NumCtxR1, NumCtxR2, NumCtxR3, NumCtxR4, NumCtxR5, NumCtxR6, NumCtxDefault
extends ContextRule {}

abstract sig ContextAction {}
one sig ActConvert, ActPreserve extends ContextAction {}

sig ContextQuery {
    kind: one ContextKind,
    isInsideProtected: one Bool,
    isValidParse: one Bool,
    isIndefiniteQuantifier: one Bool,
    hasInvalidMorphology: one Bool,
    isLexicalHomograph: one Bool,
    isPrefixLexicalCompound: one Bool
}

pred numCtxR1[q: ContextQuery] {
    q.isInsideProtected = True
}

pred numCtxR2[q: ContextQuery] {
    not numCtxR1[q] and q.isValidParse = False
}

pred numCtxR3[q: ContextQuery] {
    not numCtxR1[q] and not numCtxR2[q] and q.isIndefiniteQuantifier = True
}

pred numCtxR4[q: ContextQuery] {
    not numCtxR1[q] and not numCtxR2[q] and not numCtxR3[q] and q.hasInvalidMorphology = True
}

pred numCtxR5[q: ContextQuery] {
    not numCtxR1[q] and not numCtxR2[q] and not numCtxR3[q] and not numCtxR4[q] and
    q.isLexicalHomograph = True
}

pred numCtxR6[q: ContextQuery] {
    not numCtxR1[q] and not numCtxR2[q] and not numCtxR3[q] and
    not numCtxR4[q] and not numCtxR5[q] and
    (q.kind = KindAlnumPrefix or q.kind = KindKeywordPrefix or q.kind = KindRatioDimension) and
    q.isPrefixLexicalCompound = True
}

fun evalContextRule[q: ContextQuery]: one ContextRule {
    numCtxR1[q] => NumCtxR1 else
    numCtxR2[q] => NumCtxR2 else
    numCtxR3[q] => NumCtxR3 else
    numCtxR4[q] => NumCtxR4 else
    numCtxR5[q] => NumCtxR5 else
    numCtxR6[q] => NumCtxR6 else
    NumCtxDefault
}

fun evalContextAction[q: ContextQuery]: one ContextAction {
    let r = evalContextRule[q] |
        (r = NumCtxDefault) => ActConvert else ActPreserve
}

// ---------------------------------------------------------------------------
// Safety Assertions
// ---------------------------------------------------------------------------

assert StylePolicyIsTotal {
    all q: StyleQuery | one evalStyleRule[q] and one evalStyle[q]
}

assert ContextPolicyIsTotal {
    all q: ContextQuery | one evalContextRule[q] and one evalContextAction[q]
}

assert LargeScaleNeverExpandsToPlainArabic {
    all q: StyleQuery |
        q.hasLargeScale = True implies evalStyle[q] != StyleArabicPlain
}

assert LargeOrPureManNeverExpandsToPlainArabic {
    all q: StyleQuery |
        (q.hasMyriadUnit = True and (q.hasLargeScale = True or q.manGe10 = True or q.onesPositive = False)) implies
            evalStyle[q] != StyleArabicPlain
}

assert ExistingArabicMyriadNeverDowngradesToKanji {
    all q: StyleQuery |
        (q.hasArabicInput = True and q.hasMyriadUnit = True) implies
            evalStyle[q] != StylePreserveKanjiMyriad
}

assert SubMyriadNonZeroPaddedAlwaysArabicPlain {
    all q: StyleQuery |
        (q.hasMyriadUnit = False and q.isLeadingZeroCode = False) implies
            evalStyle[q] = StyleArabicPlain
}

assert ProtectedOrIndefiniteOrHomographNeverConverts {
    all q: ContextQuery |
        (q.isInsideProtected = True or q.isValidParse = False or q.isIndefiniteQuantifier = True or
         q.hasInvalidMorphology = True or q.isLexicalHomograph = True) implies
            evalContextAction[q] = ActPreserve
}

assert PrefixLexicalCompoundNeverConverts {
    all q: ContextQuery |
        ((q.kind = KindAlnumPrefix or q.kind = KindKeywordPrefix or q.kind = KindRatioDimension) and
         q.isPrefixLexicalCompound = True) implies
            evalContextAction[q] = ActPreserve
}

// ---------------------------------------------------------------------------
// Non-Vacuity Reachability Predicates
// ---------------------------------------------------------------------------

pred canPreserveSimpleLargeKanji {
    some sq: StyleQuery, cq: ContextQuery |
        cq.kind = KindUnitSuffix and
        cq.isInsideProtected = False and cq.isValidParse = True and
        cq.isIndefiniteQuantifier = False and cq.hasInvalidMorphology = False and
        cq.isLexicalHomograph = False and
        evalContextAction[cq] = ActConvert and
        sq.hasDecimalPoint = False and sq.hasMyriadUnit = True and
        sq.hasLargeScale = True and sq.hasArabicInput = False and
        sq.allChunksSingleSigDigit = True and
        evalStyle[sq] = StylePreserveKanjiMyriad
}

pred canRenderHybridComplexMyriad {
    some sq: StyleQuery |
        sq.hasMyriadUnit = True and sq.hasArabicInput = False and
        (sq.manGe10 = True or sq.hasDecimalPoint = True) and
        evalStyle[sq] = StyleHybridMyriad
}

pred canConvertSubMyriadAndAlnumCode {
    some sq: StyleQuery, cq: ContextQuery |
        cq.kind = KindAlnumPrefix and
        cq.isInsideProtected = False and cq.isValidParse = True and
        cq.isIndefiniteQuantifier = False and cq.hasInvalidMorphology = False and
        cq.isLexicalHomograph = False and cq.isPrefixLexicalCompound = False and
        evalContextAction[cq] = ActConvert and
        sq.hasMyriadUnit = False and sq.isLeadingZeroCode = False and
        evalStyle[sq] = StyleArabicPlain
}

pred canPreservePrefixLexicalCompound {
    some cq: ContextQuery |
        cq.kind = KindAlnumPrefix and
        cq.isInsideProtected = False and cq.isValidParse = True and
        cq.isIndefiniteQuantifier = False and cq.hasInvalidMorphology = False and
        cq.isLexicalHomograph = False and cq.isPrefixLexicalCompound = True and
        evalContextAction[cq] = ActPreserve
}

check StylePolicyIsTotal for 5
check ContextPolicyIsTotal for 7
check LargeScaleNeverExpandsToPlainArabic for 5
check LargeOrPureManNeverExpandsToPlainArabic for 5
check ExistingArabicMyriadNeverDowngradesToKanji for 5
check SubMyriadNonZeroPaddedAlwaysArabicPlain for 5
check ProtectedOrIndefiniteOrHomographNeverConverts for 7
check PrefixLexicalCompoundNeverConverts for 7

run canPreserveSimpleLargeKanji for 4
run canRenderHybridComplexMyriad for 4
run canConvertSubMyriadAndAlnumCode for 4
run canPreservePrefixLexicalCompound for 4
