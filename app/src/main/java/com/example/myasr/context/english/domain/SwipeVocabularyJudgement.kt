package com.example.myasr.context.english.domain

import com.example.myasr.shared.domain.Judgement
import com.example.myasr.shared.domain.JudgementResult
import com.example.myasr.shared.domain.dmn.DecisionTable
import com.example.myasr.shared.domain.dmn.DecisionTrace
import com.example.myasr.shared.domain.dmn.HitPolicy
import com.example.myasr.shared.domain.dmn.decisionTable

/**
 * BC-4 (English Typing & Swipe) におけるスワイプ大規模語彙拡張（Idea A Compact CSR Dual-Trie）の
 * 第 2 パス発火制御、および適応型オンデバイス Swipe LRU キャッシュ（Idea C）の受理・保護ポリシーを司る
 * 純粋ドメイン DMN DecisionTable / Judgement 群。
 */
object SwipeVocabularyJudgement {

    const val EXTENDED_PASS2_GATE_CTC_LOG_PROB = -0.50f
    const val EXTENDED_PASS2_BEAM_WIDTH = 40
    const val EXTENDED_OOV_PENALTY_SPATIAL = 1.50f
    const val EXTENDED_OOV_PENALTY_CONTEXT = 2.50f
    const val EXTENDED_LOG_FREQ_WEIGHT = 0.20f
    const val EXTENDED_MIN_WORD_LEN = 3
    const val EXTENDED_MAX_WORD_LEN = 28

    const val ADAPTIVE_CACHE_MAX_ENTRIES = 500
    const val ADAPTIVE_CACHE_PENDING_MAX_ENTRIES = 256
    const val ADAPTIVE_CACHE_MIN_WORD_LEN = 3
    const val ADAPTIVE_CACHE_MAX_WORD_LEN = 28

    // Number-row routing & alpha/alnum arbitration thresholds (mirrored verbatim in futo_swipe_engine.cc)
    const val START_DIGIT_Y_THRESHOLD = 0.0f
    const val END_DIGIT_Y_THRESHOLD = -0.10f
    const val MID_DIGIT_Y_THRESHOLD = -0.11f
    const val DEEP_DIGIT_CENTER_Y_THRESHOLD = -0.15f
    const val ALNUM_USER_MIN_CTC_LOG_PROB = -6.0f
    const val ALNUM_LEXICON_MIN_CTC_LOG_PROB = -5.5f
    const val ALPHA_CERTAIN_PROTECT_CTC_LOG_PROB = -0.05f
    const val ALPHA_STRONG_PROTECT_CTC_LOG_PROB = -0.85f
    const val ALNUM_OVERRIDE_MIN_CTC_LOG_PROB = -2.0f
    const val ALNUM_OPEN_MIN_CTC_LOG_PROB = -4.5f
    const val ALPHA_DEGRADED_CTC_LOG_PROB = -1.0f

    private val ADAPTIVE_TOKEN_REGEX = Regex("^(?=.*[A-Za-z])[A-Za-z0-9][A-Za-z0-9'\\-]*[A-Za-z0-9]$")
    private val CONSECUTIVE_3_DIGITS_REGEX = Regex("[0-9]{3}")
    private val WHITESPACE_REGEX = Regex("\\s+")
    private const val TRIM_EDGE_PUNCTUATION = ".,!?;:()[]{}\"'“”‘’*#<>|`~"

    enum class Pass2TriggerAction {
        SKIP_NO_LEXICON,
        SKIP_BASE_CONFIDENT,
        RUN_EXTENDED_PASS2
    }

    data class Pass2TriggerInput(
        val hasExtendedLexicon: Boolean,
        val bestBaseCtcLogProb: Float,
        val gateThreshold: Float = EXTENDED_PASS2_GATE_CTC_LOG_PROB
    )

    enum class SwipeLearnSource {
        TAP_CANDIDATE_SELECTED,
        TAP_SPACE_COMMITTED,
        VOICE_ENGLISH_COMMITTED,
        SWIPE_COMMITTED,
        CLIPBOARD_PASTE_NON_SENSITIVE,
        SENSITIVE_OR_BYPASS
    }

    enum class AdaptiveCacheAdmissionAction {
        REJECT_SENSITIVE_OR_BYPASS,
        REJECT_INVALID_TOKEN,
        SKIP_COVERED_BY_USER_DICT,
        SKIP_COVERED_BY_BASE_VOCAB,
        DEFER_UNVERIFIED_SINGLE_TYPO_GUARD,
        ADMIT_TO_ADAPTIVE_CACHE
    }

    data class AdaptiveCacheAdmissionInput(
        val isSensitiveOrPasswordField: Boolean,
        val isValidSwipeToken: Boolean,
        val isExplicitUserDictWord: Boolean,
        val isAlreadyInBase32kVocab: Boolean,
        val isKnownInExtendedLexicon: Boolean,
        val commitSource: SwipeLearnSource,
        val observedCount: Int
    )

    enum class NumberRowRouteAction {
        ALPHA_ONLY_3ROW,
        ALNUM_PRIMARY_4ROW,
        DUAL_ARBITRATE_4ROW_AND_3ROW
    }

    data class NumberRowRouteInput(
        val hasNumberRow: Boolean,
        val startYAlpha: Float,
        val endYAlpha: Float,
        val minYAlpha: Float
    )

    enum class AlphaAlnumArbitrationAction {
        PREFER_ALPHA,
        PREFER_ALNUM,
        PREFER_ALNUM_WITH_ALPHA_ALT,
        PREFER_ALPHA_WITH_ALNUM_ALT
    }

    data class AlphaAlnumArbitrationInput(
        val hasAlphaCandidate: Boolean,
        val hasAlnumCandidate: Boolean,
        val startedOnDigit: Boolean,
        val isUserOrAdaptiveAlnum: Boolean,
        val isCorpusLexiconAlnum: Boolean,
        val bestAlphaCtcLogProb: Float,
        val bestAlnumCtcLogProb: Float,
        val minYAlpha: Float
    )

    val extendedPass2TriggerDecisionTable: DecisionTable<Pass2TriggerInput, JudgementResult<Pass2TriggerAction>> =
        decisionTable(
            name = "SwipeExtendedPass2TriggerPolicy",
            hitPolicy = HitPolicy.FIRST
        ) {
            rule(
                id = "SWIPE_EXT_R1",
                description = "Skip Pass 2 when Compact CSR extended lexicon is not loaded"
            ) {
                `when` { !it.hasExtendedLexicon }
                thenValue(JudgementResult(Pass2TriggerAction.SKIP_NO_LEXICON, "no_extended_lexicon"))
            }
            rule(
                id = "SWIPE_EXT_R2",
                description = "Skip Pass 2 at 0ms extra cost when Pass 1 base 32k match is confident"
            ) {
                `when` { it.bestBaseCtcLogProb >= it.gateThreshold }
                thenValue(JudgementResult(Pass2TriggerAction.SKIP_BASE_CONFIDENT, "base_32k_confident"))
            }
            defaultValue(
                id = "SWIPE_EXT_DEFAULT",
                description = "Run Compact CSR extended Pass 2 when base 32k yields low CTC confidence",
                value = JudgementResult(Pass2TriggerAction.RUN_EXTENDED_PASS2, "run_extended_pass2")
            )
        }

    val adaptiveCacheAdmissionDecisionTable: DecisionTable<AdaptiveCacheAdmissionInput, JudgementResult<AdaptiveCacheAdmissionAction>> =
        decisionTable(
            name = "SwipeAdaptiveCacheAdmissionPolicy",
            hitPolicy = HitPolicy.FIRST
        ) {
            rule(
                id = "SWIPE_CACHE_R1",
                description = "Reject learning from password fields, email fields, or sensitive clipboard data"
            ) {
                `when` { it.isSensitiveOrPasswordField || it.commitSource == SwipeLearnSource.SENSITIVE_OR_BYPASS }
                thenValue(
                    JudgementResult(
                        AdaptiveCacheAdmissionAction.REJECT_SENSITIVE_OR_BYPASS,
                        "sensitive_or_bypass_field"
                    )
                )
            }
            rule(
                id = "SWIPE_CACHE_R2",
                description = "Reject tokens unsuitable for QWERTY swipe Trie (too short/long, pure digits, 3+ consecutive digit IDs, symbols)"
            ) {
                `when` { !it.isValidSwipeToken }
                thenValue(
                    JudgementResult(
                        AdaptiveCacheAdmissionAction.REJECT_INVALID_TOKEN,
                        "invalid_swipe_token"
                    )
                )
            }
            rule(
                id = "SWIPE_CACHE_R3",
                description = "Skip tokens already covered by explicit custom user dictionary"
            ) {
                `when` { it.isExplicitUserDictWord }
                thenValue(
                    JudgementResult(
                        AdaptiveCacheAdmissionAction.SKIP_COVERED_BY_USER_DICT,
                        "covered_by_user_dictionary"
                    )
                )
            }
            rule(
                id = "SWIPE_CACHE_R4",
                description = "Skip tokens already indexed in FUTO base 32k Pass 1 Trie"
            ) {
                `when` { it.isAlreadyInBase32kVocab }
                thenValue(
                    JudgementResult(
                        AdaptiveCacheAdmissionAction.SKIP_COVERED_BY_BASE_VOCAB,
                        "covered_by_base_32k_vocab"
                    )
                )
            }
            rule(
                id = "SWIPE_CACHE_R5",
                description = "Guard against 1-shot raw typo pollution on unknown space-committed tokens"
            ) {
                `when` {
                    !it.isKnownInExtendedLexicon &&
                        it.commitSource == SwipeLearnSource.TAP_SPACE_COMMITTED &&
                        it.observedCount < 2
                }
                thenValue(
                    JudgementResult(
                        AdaptiveCacheAdmissionAction.DEFER_UNVERIFIED_SINGLE_TYPO_GUARD,
                        "defer_single_raw_typo"
                    )
                )
            }
            defaultValue(
                id = "SWIPE_CACHE_DEFAULT",
                description = "Admit verified or repeated OOV token into adaptive LRU cache",
                value = JudgementResult(
                    AdaptiveCacheAdmissionAction.ADMIT_TO_ADAPTIVE_CACHE,
                    "admit_to_adaptive_cache"
                )
            )
        }

    val numberRowRoutingDecisionTable: DecisionTable<NumberRowRouteInput, JudgementResult<NumberRowRouteAction>> =
        decisionTable(
            name = "SwipeNumberRowRoutingPolicy",
            hitPolicy = HitPolicy.FIRST
        ) {
            rule(
                id = "SWIPE_NUM_ROUTE_R1",
                description = "Always route to 3-row alpha decoder when QWERTY number row is hidden"
            ) {
                `when` { !it.hasNumberRow }
                thenValue(JudgementResult(NumberRowRouteAction.ALPHA_ONLY_3ROW, "no_number_row"))
            }
            rule(
                id = "SWIPE_NUM_ROUTE_R2",
                description = "Route to primary 4-row 36-class alphanumeric decoder when swipe starts on digit key"
            ) {
                `when` { it.startYAlpha < START_DIGIT_Y_THRESHOLD }
                thenValue(JudgementResult(NumberRowRouteAction.ALNUM_PRIMARY_4ROW, "started_on_digit_key"))
            }
            rule(
                id = "SWIPE_NUM_ROUTE_R3",
                description = "Dual-decode and arbitrate when swipe ends in number row"
            ) {
                `when` { it.endYAlpha <= END_DIGIT_Y_THRESHOLD }
                thenValue(JudgementResult(NumberRowRouteAction.DUAL_ARBITRATE_4ROW_AND_3ROW, "ended_in_number_row"))
            }
            rule(
                id = "SWIPE_NUM_ROUTE_R4",
                description = "Dual-decode and arbitrate when mid-stroke visits number row deeply"
            ) {
                `when` { it.minYAlpha <= MID_DIGIT_Y_THRESHOLD }
                thenValue(JudgementResult(NumberRowRouteAction.DUAL_ARBITRATE_4ROW_AND_3ROW, "mid_stroke_number_row_visit"))
            }
            defaultValue(
                id = "SWIPE_NUM_ROUTE_DEFAULT",
                description = "Keep pure alpha trajectories on 3-row Encoder+Decoder+ContextLM at 0ms extra cost",
                value = JudgementResult(NumberRowRouteAction.ALPHA_ONLY_3ROW, "alpha_only_trajectory")
            )
        }

    val alphaAlnumArbitrationDecisionTable: DecisionTable<AlphaAlnumArbitrationInput, JudgementResult<AlphaAlnumArbitrationAction>> =
        decisionTable(
            name = "SwipeAlphaAlnumArbitrationPolicy",
            hitPolicy = HitPolicy.FIRST
        ) {
            rule(
                id = "SWIPE_ARB_R1",
                description = "Prefer alpha when 4-row alphanumeric decoder produced no candidates"
            ) {
                `when` { !it.hasAlnumCandidate }
                thenValue(JudgementResult(AlphaAlnumArbitrationAction.PREFER_ALPHA, "no_alnum_candidate"))
            }
            rule(
                id = "SWIPE_ARB_R2",
                description = "Prefer alphanumeric when 3-row alpha decoder produced no candidates"
            ) {
                `when` { !it.hasAlphaCandidate }
                thenValue(JudgementResult(AlphaAlnumArbitrationAction.PREFER_ALNUM, "no_alpha_candidate"))
            }
            rule(
                id = "SWIPE_ARB_R3",
                description = "Prefer alphanumeric unconditionally when swipe started on a digit key"
            ) {
                `when` { it.startedOnDigit }
                thenValue(JudgementResult(AlphaAlnumArbitrationAction.PREFER_ALNUM, "started_on_digit"))
            }
            rule(
                id = "SWIPE_ARB_R4",
                description = "Prefer explicit user-dictionary or adaptive-cached alphanumeric candidate when spatially valid"
            ) {
                `when` { it.isUserOrAdaptiveAlnum && it.bestAlnumCtcLogProb >= ALNUM_USER_MIN_CTC_LOG_PROB }
                thenValue(
                    JudgementResult(
                        AlphaAlnumArbitrationAction.PREFER_ALNUM_WITH_ALPHA_ALT,
                        "user_or_adaptive_alnum_match"
                    )
                )
            }
            rule(
                id = "SWIPE_ARB_R5",
                description = "Prefer corpus-known alphanumeric lexicon candidate when spatially valid"
            ) {
                `when` { it.isCorpusLexiconAlnum && it.bestAlnumCtcLogProb >= ALNUM_LEXICON_MIN_CTC_LOG_PROB }
                thenValue(
                    JudgementResult(
                        AlphaAlnumArbitrationAction.PREFER_ALNUM_WITH_ALPHA_ALT,
                        "corpus_lexicon_alnum_match"
                    )
                )
            }
            rule(
                id = "SWIPE_ARB_R6",
                description = "Protect near-certain alpha word against accidental top-row overshoot into digits"
            ) {
                `when` { it.bestAlphaCtcLogProb >= ALPHA_CERTAIN_PROTECT_CTC_LOG_PROB }
                thenValue(
                    JudgementResult(
                        AlphaAlnumArbitrationAction.PREFER_ALPHA_WITH_ALNUM_ALT,
                        "protect_near_certain_alpha"
                    )
                )
            }
            rule(
                id = "SWIPE_ARB_R7",
                description = "Protect strong alpha word on shallow overshoot or weak open-CTC digit hallucination"
            ) {
                `when` {
                    it.bestAlphaCtcLogProb >= ALPHA_STRONG_PROTECT_CTC_LOG_PROB &&
                        (it.minYAlpha > DEEP_DIGIT_CENTER_Y_THRESHOLD ||
                            it.bestAlnumCtcLogProb < ALNUM_OVERRIDE_MIN_CTC_LOG_PROB)
                }
                thenValue(
                    JudgementResult(
                        AlphaAlnumArbitrationAction.PREFER_ALPHA_WITH_ALNUM_ALT,
                        "protect_strong_alpha_overshoot"
                    )
                )
            }
            rule(
                id = "SWIPE_ARB_R8",
                description = "Prefer strong open-CTC alphanumeric candidate when alpha is degraded or digit center visited deeply"
            ) {
                `when` {
                    it.bestAlnumCtcLogProb >= ALNUM_OPEN_MIN_CTC_LOG_PROB &&
                        (it.bestAlphaCtcLogProb < ALPHA_DEGRADED_CTC_LOG_PROB ||
                            it.minYAlpha <= DEEP_DIGIT_CENTER_Y_THRESHOLD)
                }
                thenValue(
                    JudgementResult(
                        AlphaAlnumArbitrationAction.PREFER_ALNUM_WITH_ALPHA_ALT,
                        "alnum_beats_degraded_alpha_or_deep_digit"
                    )
                )
            }
            defaultValue(
                id = "SWIPE_ARB_DEFAULT",
                description = "Default safely to alpha Rank 1 while preserving alphanumeric alternative in strip",
                value = JudgementResult(
                    AlphaAlnumArbitrationAction.PREFER_ALPHA_WITH_ALNUM_ALT,
                    "default_prefer_alpha_with_alnum_alt"
                )
            )
        }

    val pass2TriggerJudgement: Judgement<Pass2TriggerInput, JudgementResult<Pass2TriggerAction>> =
        extendedPass2TriggerDecisionTable
    val adaptiveCacheAdmissionJudgement: Judgement<AdaptiveCacheAdmissionInput, JudgementResult<AdaptiveCacheAdmissionAction>> =
        adaptiveCacheAdmissionDecisionTable
    val numberRowRoutingJudgement: Judgement<NumberRowRouteInput, JudgementResult<NumberRowRouteAction>> =
        numberRowRoutingDecisionTable
    val alphaAlnumArbitrationJudgement: Judgement<AlphaAlnumArbitrationInput, JudgementResult<AlphaAlnumArbitrationAction>> =
        alphaAlnumArbitrationDecisionTable

    fun judgePass2Trigger(
        hasExtendedLexicon: Boolean,
        bestBaseCtcLogProb: Float,
        gateThreshold: Float = EXTENDED_PASS2_GATE_CTC_LOG_PROB
    ): JudgementResult<Pass2TriggerAction> = pass2TriggerJudgement.judge(
        Pass2TriggerInput(hasExtendedLexicon, bestBaseCtcLogProb, gateThreshold)
    )

    fun tracePass2Trigger(
        hasExtendedLexicon: Boolean,
        bestBaseCtcLogProb: Float,
        gateThreshold: Float = EXTENDED_PASS2_GATE_CTC_LOG_PROB
    ): DecisionTrace<JudgementResult<Pass2TriggerAction>> = extendedPass2TriggerDecisionTable.evaluateWithTrace(
        Pass2TriggerInput(hasExtendedLexicon, bestBaseCtcLogProb, gateThreshold)
    )

    fun judgeAdaptiveCacheAdmission(
        input: AdaptiveCacheAdmissionInput
    ): JudgementResult<AdaptiveCacheAdmissionAction> = adaptiveCacheAdmissionJudgement.judge(input)

    fun traceAdaptiveCacheAdmission(
        input: AdaptiveCacheAdmissionInput
    ): DecisionTrace<JudgementResult<AdaptiveCacheAdmissionAction>> =
        adaptiveCacheAdmissionDecisionTable.evaluateWithTrace(input)

    fun judgeNumberRowRoute(
        hasNumberRow: Boolean,
        startYAlpha: Float,
        endYAlpha: Float,
        minYAlpha: Float
    ): JudgementResult<NumberRowRouteAction> = numberRowRoutingJudgement.judge(
        NumberRowRouteInput(hasNumberRow, startYAlpha, endYAlpha, minYAlpha)
    )

    fun traceNumberRowRoute(
        hasNumberRow: Boolean,
        startYAlpha: Float,
        endYAlpha: Float,
        minYAlpha: Float
    ): DecisionTrace<JudgementResult<NumberRowRouteAction>> = numberRowRoutingDecisionTable.evaluateWithTrace(
        NumberRowRouteInput(hasNumberRow, startYAlpha, endYAlpha, minYAlpha)
    )

    fun judgeAlphaAlnumArbitration(
        input: AlphaAlnumArbitrationInput
    ): JudgementResult<AlphaAlnumArbitrationAction> = alphaAlnumArbitrationJudgement.judge(input)

    fun traceAlphaAlnumArbitration(
        input: AlphaAlnumArbitrationInput
    ): DecisionTrace<JudgementResult<AlphaAlnumArbitrationAction>> =
        alphaAlnumArbitrationDecisionTable.evaluateWithTrace(input)

    /**
     * Checks whether [surface] is structurally valid and safe to store in the adaptive swipe Trie.
     */
    fun isValidAdaptiveSwipeToken(surface: String): Boolean {
        val trimmed = surface.trim()
        if (trimmed.length !in ADAPTIVE_CACHE_MIN_WORD_LEN..ADAPTIVE_CACHE_MAX_WORD_LEN) return false
        if (!ADAPTIVE_TOKEN_REGEX.matches(trimmed)) return false
        if (CONSECUTIVE_3_DIGITS_REGEX.containsMatchIn(trimmed)) return false
        if (trimmed.contains("''") || trimmed.contains("--") ||
            trimmed.contains("'-") || trimmed.contains("-'")
        ) {
            return false
        }
        val trieKey = EnglishDictionaryUtils.toSwipeTrieKey(trimmed)
        if (trieKey.length !in ADAPTIVE_CACHE_MIN_WORD_LEN..ADAPTIVE_CACHE_MAX_WORD_LEN) return false
        if (trimmed.length > 10 && trimmed.all { !it.isLetter() || it.isUpperCase() }) {
            return false
        }
        return true
    }

    /**
     * Extracts clean English word tokens from committed text for adaptive cache consideration,
     * rejecting URLs, email addresses, filesystem paths, and code assignment identifiers.
     */
    fun extractEnglishTokensForLearning(text: String): List<String> {
        val trimmedText = text.trim()
        if (trimmedText.isEmpty()) return emptyList()
        val rawTokens = trimmedText.split(WHITESPACE_REGEX)
        val result = ArrayList<String>(rawTokens.size)
        for (raw in rawTokens) {
            if (raw.isEmpty()) continue
            if (raw.contains("://") || raw.contains('@') || raw.contains('/') ||
                raw.contains('\\') || raw.contains('_') || raw.contains('=')
            ) {
                continue
            }
            val clean = raw.trim { it in TRIM_EDGE_PUNCTUATION }
            if (clean.isNotEmpty() && isValidAdaptiveSwipeToken(clean)) {
                result.add(clean)
            }
        }
        return result
    }
}
