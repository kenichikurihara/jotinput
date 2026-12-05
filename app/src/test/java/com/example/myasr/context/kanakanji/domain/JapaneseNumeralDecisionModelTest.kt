package com.example.myasr.context.kanakanji.domain

import com.example.myasr.context.kanakanji.domain.JapaneseNumeralDecisionModel.NumeralContextKind
import com.example.myasr.context.kanakanji.domain.JapaneseNumeralDecisionModel.NumeralConversionAction
import com.example.myasr.context.kanakanji.domain.JapaneseNumeralDecisionModel.NumeralConversionContextInput
import com.example.myasr.context.kanakanji.domain.JapaneseNumeralDecisionModel.NumeralFormatStyle
import com.example.myasr.context.kanakanji.domain.JapaneseNumeralDecisionModel.NumeralFormatStyleInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JapaneseNumeralDecisionModelTest {

    @Test
    fun `NumeralFormatStylePolicy covers all 7 rules with deterministic FIRST precedence`() {
        // R1: Decimal with myriad unit -> HYBRID_ARABIC_MYRIAD
        val r1 = JapaneseNumeralDecisionModel.evaluateFormatStyle(
            NumeralFormatStyleInput(
                hasDecimalPoint = true,
                hasMyriadUnit = true,
                hasLargeScale = true,
                hasArabicOrFullWidthInput = false,
                manChunk = 0L,
                onesChunk = 0L,
                allNonZeroChunksSingleSigDigit = false,
                isLeadingZeroPositionalCode = false
            )
        )
        assertEquals("NUM_STYLE_R1_DECIMAL_MYRIAD", r1.selectedRuleId)
        assertEquals(NumeralFormatStyle.HYBRID_ARABIC_MYRIAD, r1.result)

        // R2: Leading-zero positional code -> ARABIC_POSITIONAL_ZERO_PADDED
        val r2 = JapaneseNumeralDecisionModel.evaluateFormatStyle(
            NumeralFormatStyleInput(
                hasDecimalPoint = false,
                hasMyriadUnit = false,
                hasLargeScale = false,
                hasArabicOrFullWidthInput = false,
                manChunk = 0L,
                onesChunk = 7L,
                allNonZeroChunksSingleSigDigit = true,
                isLeadingZeroPositionalCode = true
            )
        )
        assertEquals("NUM_STYLE_R2_LEADING_ZERO_CODE", r2.selectedRuleId)
        assertEquals(NumeralFormatStyle.ARABIC_POSITIONAL_ZERO_PADDED, r2.result)

        // R3: Sub-myriad -> ARABIC_PLAIN
        val r3 = JapaneseNumeralDecisionModel.evaluateFormatStyle(
            NumeralFormatStyleInput(
                hasDecimalPoint = false,
                hasMyriadUnit = false,
                hasLargeScale = false,
                hasArabicOrFullWidthInput = false,
                manChunk = 0L,
                onesChunk = 1000L,
                allNonZeroChunksSingleSigDigit = true,
                isLeadingZeroPositionalCode = false
            )
        )
        assertEquals("NUM_STYLE_R3_SUB_MYRIAD", r3.selectedRuleId)
        assertEquals(NumeralFormatStyle.ARABIC_PLAIN, r3.result)

        // R4: Existing Arabic/full-width with myriad -> HYBRID_ARABIC_MYRIAD
        val r4 = JapaneseNumeralDecisionModel.evaluateFormatStyle(
            NumeralFormatStyleInput(
                hasDecimalPoint = false,
                hasMyriadUnit = true,
                hasLargeScale = true,
                hasArabicOrFullWidthInput = true,
                manChunk = 0L,
                onesChunk = 0L,
                allNonZeroChunksSingleSigDigit = true,
                isLeadingZeroPositionalCode = false
            )
        )
        assertEquals("NUM_STYLE_R4_EXISTING_ARABIC_MYRIAD", r4.selectedRuleId)
        assertEquals(NumeralFormatStyle.HYBRID_ARABIC_MYRIAD, r4.result)

        // R5: Compact 5-digit (1..9万 + non-zero remainder) -> ARABIC_PLAIN
        val r5 = JapaneseNumeralDecisionModel.evaluateFormatStyle(
            NumeralFormatStyleInput(
                hasDecimalPoint = false,
                hasMyriadUnit = true,
                hasLargeScale = false,
                hasArabicOrFullWidthInput = false,
                manChunk = 3L,
                onesChunk = 5000L,
                allNonZeroChunksSingleSigDigit = true,
                isLeadingZeroPositionalCode = false
            )
        )
        assertEquals("NUM_STYLE_R5_COMPACT_FIVE_DIGIT_MIXED_MAN", r5.selectedRuleId)
        assertEquals(NumeralFormatStyle.ARABIC_PLAIN, r5.result)

        // R6: Simple Kanji myriad (e.g. 二兆, 一億, 一万) -> PRESERVE_KANJI_MYRIAD
        val r6 = JapaneseNumeralDecisionModel.evaluateFormatStyle(
            NumeralFormatStyleInput(
                hasDecimalPoint = false,
                hasMyriadUnit = true,
                hasLargeScale = true,
                hasArabicOrFullWidthInput = false,
                manChunk = 0L,
                onesChunk = 0L,
                allNonZeroChunksSingleSigDigit = true,
                isLeadingZeroPositionalCode = false
            )
        )
        assertEquals("NUM_STYLE_R6_SIMPLE_KANJI_MYRIAD", r6.selectedRuleId)
        assertEquals(NumeralFormatStyle.PRESERVE_KANJI_MYRIAD, r6.result)

        // Default: Complex multi-digit myriad (e.g. 二百五十万, 十二万八千) -> HYBRID_ARABIC_MYRIAD
        val def = JapaneseNumeralDecisionModel.evaluateFormatStyle(
            NumeralFormatStyleInput(
                hasDecimalPoint = false,
                hasMyriadUnit = true,
                hasLargeScale = false,
                hasArabicOrFullWidthInput = false,
                manChunk = 250L,
                onesChunk = 0L,
                allNonZeroChunksSingleSigDigit = false,
                isLeadingZeroPositionalCode = false
            )
        )
        assertEquals("NUM_STYLE_DEFAULT_HYBRID_MYRIAD", def.selectedRuleId)
        assertTrue(def.usedDefaultFallback)
        assertEquals(NumeralFormatStyle.HYBRID_ARABIC_MYRIAD, def.result)
    }

    @Test
    fun `NumeralConversionContextPolicy protects phrases, invalid parses, quantifiers, morphology, homographs, and prefix compounds`() {
        fun baseInput(kind: NumeralContextKind = NumeralContextKind.UNIT_SUFFIX) =
            NumeralConversionContextInput(
                contextKind = kind,
                isInsideProtectedPhrase = false,
                isValidNumeralParse = true,
                isIndefiniteQuantifier = false,
                hasInvalidCounterMorphology = false,
                isLexicalHomograph = false,
                isLexicalCompoundAfterPrefix = false
            )

        val r1 = JapaneseNumeralDecisionModel.evaluateConversionContext(
            baseInput().copy(isInsideProtectedPhrase = true)
        )
        assertEquals("NUM_CTX_R1_PROTECTED_PHRASE", r1.selectedRuleId)
        assertEquals(NumeralConversionAction.PRESERVE_ORIGINAL, r1.result)

        val r2 = JapaneseNumeralDecisionModel.evaluateConversionContext(
            baseInput().copy(isValidNumeralParse = false)
        )
        assertEquals("NUM_CTX_R2_INVALID_PARSE", r2.selectedRuleId)
        assertEquals(NumeralConversionAction.PRESERVE_ORIGINAL, r2.result)

        val r3 = JapaneseNumeralDecisionModel.evaluateConversionContext(
            baseInput().copy(isIndefiniteQuantifier = true)
        )
        assertEquals("NUM_CTX_R3_INDEFINITE_QUANTIFIER", r3.selectedRuleId)
        assertEquals(NumeralConversionAction.PRESERVE_ORIGINAL, r3.result)

        val r4 = JapaneseNumeralDecisionModel.evaluateConversionContext(
            baseInput().copy(hasInvalidCounterMorphology = true)
        )
        assertEquals("NUM_CTX_R4_INVALID_COUNTER_MORPHOLOGY", r4.selectedRuleId)
        assertEquals(NumeralConversionAction.PRESERVE_ORIGINAL, r4.result)

        val r5 = JapaneseNumeralDecisionModel.evaluateConversionContext(
            baseInput().copy(isLexicalHomograph = true)
        )
        assertEquals("NUM_CTX_R5_LEXICAL_HOMOGRAPH", r5.selectedRuleId)
        assertEquals(NumeralConversionAction.PRESERVE_ORIGINAL, r5.result)

        val r6Alnum = JapaneseNumeralDecisionModel.evaluateConversionContext(
            baseInput(NumeralContextKind.ALPHANUMERIC_PREFIX).copy(isLexicalCompoundAfterPrefix = true)
        )
        assertEquals("NUM_CTX_R6_PREFIX_LEXICAL_COMPOUND", r6Alnum.selectedRuleId)
        assertEquals(NumeralConversionAction.PRESERVE_ORIGINAL, r6Alnum.result)

        val r6Keyword = JapaneseNumeralDecisionModel.evaluateConversionContext(
            baseInput(NumeralContextKind.NUMERIC_KEYWORD_PREFIX).copy(isLexicalCompoundAfterPrefix = true)
        )
        assertEquals("NUM_CTX_R6_PREFIX_LEXICAL_COMPOUND", r6Keyword.selectedRuleId)
        assertEquals(NumeralConversionAction.PRESERVE_ORIGINAL, r6Keyword.result)

        // UNIT_SUFFIX ignores isLexicalCompoundAfterPrefix and falls through to CONVERT
        val unitOk = JapaneseNumeralDecisionModel.evaluateConversionContext(
            baseInput(NumeralContextKind.UNIT_SUFFIX).copy(isLexicalCompoundAfterPrefix = true)
        )
        assertEquals("NUM_CTX_DEFAULT_CONVERT", unitOk.selectedRuleId)
        assertFalse(unitOk.usedDefaultFallback.not())
        assertEquals(NumeralConversionAction.CONVERT, unitOk.result)
    }

    @Test
    fun `parseMyriadDecomposition rejects malformed sequences and preserves leading zeroes`() {
        assertNull(JapaneseNumeralUtils.parseMyriadDecomposition("十十"))
        assertNull(JapaneseNumeralUtils.parseMyriadDecomposition("百千"))
        assertNull(JapaneseNumeralUtils.parseMyriadDecomposition("万万"))
        assertNull(JapaneseNumeralUtils.parseMyriadDecomposition("一万十億"))
        assertNull(JapaneseNumeralUtils.parseMyriadDecomposition("二十五六"))

        assertEquals("01", JapaneseNumeralUtils.formatNumeral("〇一"))
        assertEquals("007", JapaneseNumeralUtils.formatNumeral("〇〇七"))
        assertEquals("二兆", JapaneseNumeralUtils.formatNumeral("二兆"))
        assertEquals("250万", JapaneseNumeralUtils.formatNumeral("二百五十万"))
        assertEquals("12万8000", JapaneseNumeralUtils.formatNumeral("十二万八千"))
        assertEquals("35000", JapaneseNumeralUtils.formatNumeral("三万五千"))
        assertEquals("2.5兆", JapaneseNumeralUtils.formatNumeral("二点五兆"))
        assertEquals("2.10.1", JapaneseNumeralUtils.formatNumeral("二点十点一", allowMultiDotVersion = true))
        assertNull(JapaneseNumeralUtils.formatNumeral("二点十点一", allowMultiDotVersion = false))
    }
}
