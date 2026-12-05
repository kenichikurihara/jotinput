package com.example.myasr.context.kanakanji.domain

import com.example.myasr.shared.domain.dmn.DecisionTable
import com.example.myasr.shared.domain.dmn.DecisionTrace
import com.example.myasr.shared.domain.dmn.HitPolicy
import com.example.myasr.shared.domain.dmn.decisionTable

/**
 * Pure-domain DMN decision model for Japanese numeral formatting style and
 * conversion-context eligibility arbitration.
 *
 * Bridges BC-1 (Kana-Kanji) and BC-3 (Speech Recognition) post-processing
 * without Android UI or infrastructure dependencies.
 */
object JapaneseNumeralDecisionModel {

    enum class NumeralFormatStyle {
        ARABIC_PLAIN,
        ARABIC_POSITIONAL_ZERO_PADDED,
        HYBRID_ARABIC_MYRIAD,
        PRESERVE_KANJI_MYRIAD
    }

    data class NumeralFormatStyleInput(
        val hasDecimalPoint: Boolean,
        val hasMyriadUnit: Boolean,
        val hasLargeScale: Boolean,
        val hasArabicOrFullWidthInput: Boolean,
        val manChunk: Long,
        val onesChunk: Long,
        val allNonZeroChunksSingleSigDigit: Boolean,
        val isLeadingZeroPositionalCode: Boolean
    )

    enum class NumeralContextKind {
        UNIT_SUFFIX,
        ALPHANUMERIC_PREFIX,
        NUMERIC_KEYWORD_PREFIX,
        FRACTION,
        DECIMAL_STANDALONE,
        RATIO_OR_DIMENSION,
        RANGE_ENDPOINT
    }

    enum class NumeralConversionAction {
        CONVERT,
        PRESERVE_ORIGINAL
    }

    data class NumeralConversionContextInput(
        val contextKind: NumeralContextKind,
        val isInsideProtectedPhrase: Boolean,
        val isValidNumeralParse: Boolean,
        val isIndefiniteQuantifier: Boolean,
        val hasInvalidCounterMorphology: Boolean,
        val isLexicalHomograph: Boolean,
        val isLexicalCompoundAfterPrefix: Boolean
    )

    val numeralFormatStylePolicy: DecisionTable<NumeralFormatStyleInput, NumeralFormatStyle> =
        decisionTable(
            name = "NumeralFormatStylePolicy",
            hitPolicy = HitPolicy.FIRST
        ) {
            rule(
                id = "NUM_STYLE_R1_DECIMAL_MYRIAD",
                description = "Decimal with myriad unit (e.g. 二点五兆) renders in hybrid Arabic-myriad notation (2.5兆)"
            ) {
                `when` { it.hasDecimalPoint && it.hasMyriadUnit }
                thenValue(NumeralFormatStyle.HYBRID_ARABIC_MYRIAD)
            }
            rule(
                id = "NUM_STYLE_R2_LEADING_ZERO_CODE",
                description = "Leading-zero positional digit strings (e.g. 〇一, 〇〇七) preserve zero padding (01, 007)"
            ) {
                `when` { it.isLeadingZeroPositionalCode }
                thenValue(NumeralFormatStyle.ARABIC_POSITIONAL_ZERO_PADDED)
            }
            rule(
                id = "NUM_STYLE_R3_SUB_MYRIAD",
                description = "Sub-myriad numerals (< 10000, e.g. 千, 二千二十六, 二十六) render as plain Arabic numerals"
            ) {
                `when` { !it.hasMyriadUnit }
                thenValue(NumeralFormatStyle.ARABIC_PLAIN)
            }
            rule(
                id = "NUM_STYLE_R4_EXISTING_ARABIC_MYRIAD",
                description = "Already Arabic or full-width numerals with myriad unit (e.g. 2兆, １００万) preserve hybrid myriad notation"
            ) {
                `when` { it.hasArabicOrFullWidthInput && it.hasMyriadUnit }
                thenValue(NumeralFormatStyle.HYBRID_ARABIC_MYRIAD)
            }
            rule(
                id = "NUM_STYLE_R5_COMPACT_FIVE_DIGIT_MIXED_MAN",
                description = "Compact 5-digit numbers with 1..9万 and non-zero remainder (e.g. 三万五千, 四万二千百九十五) render as plain Arabic (35000, 42195)"
            ) {
                `when` { !it.hasLargeScale && it.manChunk in 1L..9L && it.onesChunk > 0L }
                thenValue(NumeralFormatStyle.ARABIC_PLAIN)
            }
            rule(
                id = "NUM_STYLE_R6_SIMPLE_KANJI_MYRIAD",
                description = "Simple large Kanji myriad numerals where each chunk has at most one significant digit (e.g. 二兆, 一億, 百万, 一兆五千億, 一万) preserve natural Kanji myriad orthography"
            ) {
                `when` { it.allNonZeroChunksSingleSigDigit }
                thenValue(NumeralFormatStyle.PRESERVE_KANJI_MYRIAD)
            }
            defaultValue(
                id = "NUM_STYLE_DEFAULT_HYBRID_MYRIAD",
                description = "Complex multi-digit myriad numerals (e.g. 二百五十万, 十二万八千, 一億二千五百万) render in hybrid Arabic-myriad notation",
                value = NumeralFormatStyle.HYBRID_ARABIC_MYRIAD
            )
        }

    val numeralConversionContextPolicy: DecisionTable<NumeralConversionContextInput, NumeralConversionAction> =
        decisionTable(
            name = "NumeralConversionContextPolicy",
            hitPolicy = HitPolicy.FIRST
        ) {
            rule(
                id = "NUM_CTX_R1_PROTECTED_PHRASE",
                description = "Numeral inside a protected idiom or fixed expression must be preserved verbatim"
            ) {
                `when` { it.isInsideProtectedPhrase }
                thenValue(NumeralConversionAction.PRESERVE_ORIGINAL)
            }
            rule(
                id = "NUM_CTX_R2_INVALID_PARSE",
                description = "Malformed or unparseable numeral token must not be modified"
            ) {
                `when` { !it.isValidNumeralParse }
                thenValue(NumeralConversionAction.PRESERVE_ORIGINAL)
            }
            rule(
                id = "NUM_CTX_R3_INDEFINITE_QUANTIFIER",
                description = "Indefinite quantifier prefixes (数/何/幾 + 十/百/千/万/億/兆) must preserve Kanji form"
            ) {
                `when` { it.isIndefiniteQuantifier }
                thenValue(NumeralConversionAction.PRESERVE_ORIGINAL)
            }
            rule(
                id = "NUM_CTX_R4_INVALID_COUNTER_MORPHOLOGY",
                description = "Non-counter lexical morphology (e.g. okurigana or compound verb/noun stems) must preserve original text"
            ) {
                `when` { it.hasInvalidCounterMorphology }
                thenValue(NumeralConversionAction.PRESERVE_ORIGINAL)
            }
            rule(
                id = "NUM_CTX_R5_LEXICAL_HOMOGRAPH",
                description = "Non-numeric homographs (十分/一時/一度/二度 in non-temporal/non-thermal contexts) must be preserved"
            ) {
                `when` { it.isLexicalHomograph }
                thenValue(NumeralConversionAction.PRESERVE_ORIGINAL)
            }
            rule(
                id = "NUM_CTX_R6_PREFIX_LEXICAL_COMPOUND",
                description = "Prefix followed by lexical Kanji/native compound (e.g. API一覧, JR九州, PC 一つ, バージョン一覧, レベル一定) must be preserved"
            ) {
                `when` {
                    (it.contextKind == NumeralContextKind.ALPHANUMERIC_PREFIX ||
                        it.contextKind == NumeralContextKind.NUMERIC_KEYWORD_PREFIX ||
                        it.contextKind == NumeralContextKind.RATIO_OR_DIMENSION) &&
                        it.isLexicalCompoundAfterPrefix
                }
                thenValue(NumeralConversionAction.PRESERVE_ORIGINAL)
            }
            defaultValue(
                id = "NUM_CTX_DEFAULT_CONVERT",
                description = "Eligible numeral context converts according to NumeralFormatStylePolicy",
                value = NumeralConversionAction.CONVERT
            )
        }

    fun evaluateFormatStyle(input: NumeralFormatStyleInput): DecisionTrace<NumeralFormatStyle> =
        numeralFormatStylePolicy.evaluateWithTrace(input)

    fun evaluateConversionContext(input: NumeralConversionContextInput): DecisionTrace<NumeralConversionAction> =
        numeralConversionContextPolicy.evaluateWithTrace(input)
}
