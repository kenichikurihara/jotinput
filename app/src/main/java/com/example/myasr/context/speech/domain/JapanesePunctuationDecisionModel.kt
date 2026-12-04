package com.example.myasr.context.speech.domain

import com.example.myasr.shared.domain.dmn.DecisionTable
import com.example.myasr.shared.domain.dmn.DecisionTrace
import com.example.myasr.shared.domain.dmn.HitPolicy
import com.example.myasr.shared.domain.dmn.decisionTable

/**
 * Pure-domain DMN Decision Model governing Japanese comma (読点「、」) boundary arbitration
 * in [JapanesePunctuationEngine] (BC-3: Speech Recognition).
 *
 * Formal safety and totality invariants are verified in
 * `app/src/test/resources/alloy/japanese_punctuation_comma_safety.als`.
 */
object JapanesePunctuationDecisionModel {

    const val MIN_CLAUSE_SEGMENT_CHARS = 4
    const val MIN_INTER_COMMA_CHARS = 5
    const val LONG_SPAN_BREATHING_THRESHOLD_CHARS = 18

    enum class CommaBoundaryCategory {
        NON_BOUNDARY,
        SUBORDINATE_CONJUNCTIVE,
        CONDITIONAL_AUXILIARY,
        SENTENCE_INITIAL_CONNECTIVE,
        LONG_SPAN_TOPIC_MARKER
    }

    enum class CommaDecisionAction {
        SUPPRESS_NON_BOUNDARY,
        SUPPRESS_BOUND_RIGHT_CONTEXT,
        SUPPRESS_NON_PREDICATE_LEFT,
        SUPPRESS_TIGHT_MODAL_OR_PURPOSE,
        SUPPRESS_SHORT_SPAN_OR_DENSE,
        INSERT_CONNECTIVE_COMMA,
        INSERT_CLAUSE_COMMA,
        INSERT_LONG_SPAN_TOPIC_COMMA;

        val shouldInsertComma: Boolean
            get() = this == INSERT_CONNECTIVE_COMMA ||
                this == INSERT_CLAUSE_COMMA ||
                this == INSERT_LONG_SPAN_TOPIC_COMMA
    }

    data class CommaBoundaryInput(
        val category: CommaBoundaryCategory,
        val precedingPredicateValid: Boolean,
        val nextTokenIsBoundOrSymbol: Boolean,
        val nextTokenIsTightModalComplement: Boolean,
        val isPurposeNominalizerNoni: Boolean,
        val leftSegmentLength: Int,
        val distanceSinceLastComma: Int,
        val hasPauseHint: Boolean,
        val isLongSpanSegment: Boolean
    )

    val japaneseCommaBoundaryDecisionTable: DecisionTable<CommaBoundaryInput, CommaDecisionAction> =
        decisionTable(
            name = "JapaneseCommaBoundaryDecisionTable",
            hitPolicy = HitPolicy.FIRST
        ) {
            rule(
                id = "JP_COMMA_NON_BOUNDARY",
                description = "Token sequence is not a candidate clause, connective, or topic boundary"
            ) {
                `when` { it.category == CommaBoundaryCategory.NON_BOUNDARY }
                thenValue(CommaDecisionAction.SUPPRESS_NON_BOUNDARY)
            }
            rule(
                id = "JP_COMMA_BOUND_RIGHT",
                description = "Never split inside a bunsetsu before bound particles, auxiliaries, or terminal punctuation"
            ) {
                `when` { it.nextTokenIsBoundOrSymbol }
                thenValue(CommaDecisionAction.SUPPRESS_BOUND_RIGHT_CONTEXT)
            }
            rule(
                id = "JP_COMMA_NON_PREDICATE_LEFT",
                description = "Suppress subordinate conjunctive comma when left token is nominal/adverbial (e.g. そこから, 3月くらいから)"
            ) {
                `when` {
                    it.category == CommaBoundaryCategory.SUBORDINATE_CONJUNCTIVE &&
                        !it.precedingPredicateValid
                }
                thenValue(CommaDecisionAction.SUPPRESS_NON_PREDICATE_LEFT)
            }
            rule(
                id = "JP_COMMA_TIGHT_MODAL",
                description = "Suppress comma inside tight conditional idioms (e.g. 見れたらいい, どうしたらいい, いただけたらと思います)"
            ) {
                `when` {
                    it.category == CommaBoundaryCategory.CONDITIONAL_AUXILIARY &&
                        it.nextTokenIsTightModalComplement
                }
                thenValue(CommaDecisionAction.SUPPRESS_TIGHT_MODAL_OR_PURPOSE)
            }
            rule(
                id = "JP_COMMA_PURPOSE_NONI",
                description = "Suppress comma on purpose nominalizer V(基本形)+の+に (e.g. のみこむのに苦労した)"
            ) {
                `when` {
                    it.category == CommaBoundaryCategory.SUBORDINATE_CONJUNCTIVE &&
                        it.isPurposeNominalizerNoni
                }
                thenValue(CommaDecisionAction.SUPPRESS_TIGHT_MODAL_OR_PURPOSE)
            }
            rule(
                id = "JP_COMMA_CONNECTIVE_INSERT",
                description = "Insert comma after standalone clause-initial connective (e.g. しかし, まず, ですから)"
            ) {
                `when` { it.category == CommaBoundaryCategory.SENTENCE_INITIAL_CONNECTIVE }
                thenValue(CommaDecisionAction.INSERT_CONNECTIVE_COMMA)
            }
            rule(
                id = "JP_COMMA_LONG_SPAN_TOPIC",
                description = "Insert breathing comma after topic marker (e.g. については) on long unpunctuated span (>=18 chars)"
            ) {
                `when` {
                    it.category == CommaBoundaryCategory.LONG_SPAN_TOPIC_MARKER &&
                        it.isLongSpanSegment
                }
                thenValue(CommaDecisionAction.INSERT_LONG_SPAN_TOPIC_COMMA)
            }
            rule(
                id = "JP_COMMA_LONG_SPAN_TOO_SHORT",
                description = "Suppress topic marker breathing comma when unpunctuated segment is < 18 chars"
            ) {
                `when` {
                    it.category == CommaBoundaryCategory.LONG_SPAN_TOPIC_MARKER &&
                        !it.isLongSpanSegment
                }
                thenValue(CommaDecisionAction.SUPPRESS_SHORT_SPAN_OR_DENSE)
            }
            rule(
                id = "JP_COMMA_SHORT_OR_DENSE",
                description = "Suppress short (<4 chars) or dense (<5 chars without pause) clause commas"
            ) {
                `when` {
                    it.leftSegmentLength < MIN_CLAUSE_SEGMENT_CHARS ||
                        (it.distanceSinceLastComma < MIN_INTER_COMMA_CHARS && !it.hasPauseHint)
                }
                thenValue(CommaDecisionAction.SUPPRESS_SHORT_SPAN_OR_DENSE)
            }
            rule(
                id = "JP_COMMA_CLAUSE_INSERT",
                description = "Insert comma at grammatically validated subordinate conjunctive or conditional clause boundary"
            ) {
                `when` {
                    it.category == CommaBoundaryCategory.SUBORDINATE_CONJUNCTIVE ||
                        it.category == CommaBoundaryCategory.CONDITIONAL_AUXILIARY
                }
                thenValue(CommaDecisionAction.INSERT_CLAUSE_COMMA)
            }
            defaultValue(value = CommaDecisionAction.SUPPRESS_NON_BOUNDARY)
        }

    fun evaluateCommaBoundary(input: CommaBoundaryInput): DecisionTrace<CommaDecisionAction> =
        japaneseCommaBoundaryDecisionTable.evaluateWithTrace(input)
}
