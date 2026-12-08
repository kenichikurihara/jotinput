package com.example.myasr.context.reranking.domain

import com.example.myasr.context.kanakanji.domain.ConversionCandidate
import com.example.myasr.shared.domain.Judgement
import com.example.myasr.shared.domain.JudgementResult
import com.example.myasr.shared.domain.dmn.DecisionTable
import com.example.myasr.shared.domain.dmn.DecisionTrace
import com.example.myasr.shared.domain.dmn.HitPolicy
import com.example.myasr.shared.domain.dmn.decisionTable

/**
 * BC-2 (Neural Language Modeling & Reranking) におけるリランキング実行可否・デバウンス・
 * タップ安全ウィンドウ保護（Policy ⑤）を司る純粋ドメイン DMN DecisionTable / Judgement 群。
 *
 * 従来 [com.example.myasr.VoiceInputMethodService] 内に直接記述されていた判定ロジックを
 * DMN (Decision Model and Notation) の決定表として宣言的に定義し、
 * 監査可能なトレース付きで JVM 単体テスト可能にする。
 */
object CandidateRerankJudgement {

    const val RAPID_TYPING_IKI_THRESHOLD_MS = 140L
    const val RAPID_TYPING_MAX_READING_LEN = 2
    const val RAPID_TYPING_DEBOUNCE_MS = 40L
    const val NORMAL_DEBOUNCE_MS = 4L
    const val TAP_SAFE_WINDOW_MS = 100L

    // Anti-Jitter UI (UI-Idea 1 + UI-Idea 2 + UI-Idea 8) constants
    const val MICRO_WAIT_HOLD_MS = 50L
    const val RAPID_TYPING_HOLD_MS = 85L
    const val DEFAULT_VISIBLE_SLOT_FALLBACK = 3

    enum class UiRenderStrategy {
        DIRECT_SINGLE_PASS_SLM,
        PHASE1_HERO_PLACEHOLDER_AND_FROZEN_VIEWPORT,
        PHASE1_FROZEN_VIEWPORT_NO_PLACEHOLDER,
        PHASE2_POPULATE_HERO_AND_RERANK_OFFSCREEN_TAIL,
        PHASE2_HIGHLIGHT_VIEWPORT_AND_RERANK_OFFSCREEN_TAIL,
        DEFER_WHILE_USER_TOUCHING
    }

    data class Phase1HeroPlaceholderInput(
        val isAntiJitterUiEnabled: Boolean,
        val isHeroPlaceholderEnabled: Boolean
    )

    data class Phase1HeroPlaceholderDecision(
        val strategy: UiRenderStrategy,
        val reserveHeroSlot: Boolean,
        val reason: String
    )

    data class ViewportAwareOrderingInput(
        val baseCandidates: List<ConversionCandidate>,
        val rerankedCandidates: List<ConversionCandidate>,
        val isPhase1AlreadyRendered: Boolean,
        val hasReservedHeroSlot: Boolean,
        val frozenVisibleCount: Int,
        val isUserTouchingStrip: Boolean,
        val isSlmApplied: Boolean = true
    )

    data class ViewportAwareOrderingDecision(
        val strategy: UiRenderStrategy,
        val heroSlotCandidate: ConversionCandidate?,
        val frozenZoneBCandidates: List<ConversionCandidate>,
        val offScreenZoneCCandidates: List<ConversionCandidate>,
        val finalCandidates: List<ConversionCandidate>,
        val spotlightIndexInViewport: Int?,
        val reason: String,
        val spotlightIndexInOffScreenZoneC: Int? = null
    )

    data class ExecutionInput(
        val isRerankEnabled: Boolean,
        val candidateCount: Int,
        val isSlmReady: Boolean,
        val interKeyIntervalMs: Long,
        val readingLength: Int
    )

    data class ExecutionDecision(
        val shouldRerank: Boolean,
        val debounceMs: Long,
        val reason: String
    )

    data class TapSafeOrderingInput(
        val baseCandidates: List<ConversionCandidate>,
        val rerankedCandidates: List<ConversionCandidate>,
        val initialRenderedTop1: String?,
        val reading: String,
        val elapsedFromFirstRenderMs: Long,
        val isUserTouchingStrip: Boolean
    )

    data class TapSafeOrderingDecision(
        val finalCandidates: List<ConversionCandidate>,
        val pinnedInitialTop1: Boolean,
        val reason: String
    )

    data class NextPhraseRerankInput(
        val isRerankEnabled: Boolean,
        val isSlmReady: Boolean,
        val textBeforeCursor: String
    )

    enum class WarmTrigger {
        TEXT_COMMITTED,
        INPUT_VIEW_STARTED,
        CURSOR_MOVED_EXTERNAL,
        KEY_TOUCH_DOWN,
        VOICE_CHUNK_DECODING,
        COMPOSING_TOP1_STABLE
    }

    data class ZeroQueryHorizonInput(
        val candidateCount: Int,
        val top1IsHistoryBigram: Boolean,
        val top1IsCompoundChunk: Boolean,
        val hasSameStemShortCandidate: Boolean,
        val hasPivotParticleCandidate: Boolean
    )

    enum class Slot2PairingStrategy {
        KEEP_UTILITY_ORDER,
        PAIR_SAME_STEM_SHORT_CANDIDATE,
        PAIR_TOP_PIVOT_PARTICLE
    }

    data class ZeroQueryHorizonDecision(
        val slot2Strategy: Slot2PairingStrategy,
        val reason: String
    )

    data class SpeculativeWarmInput(
        val isRerankEnabled: Boolean,
        val isSlmReady: Boolean,
        val isAlreadyComposing: Boolean,
        val trigger: WarmTrigger
    )

    data class SpeculativeWarmDecision(
        val shouldWarm: Boolean,
        val reason: String
    )

    enum class PredictionRestorationAction {
        SHOW_EMPTY_STATUS,
        RESTORE_CHECKPOINT_SINGLE_PASS,
        RESTORE_CHECKPOINT_AND_COMPLETE_SLM,
        RECOMPUTE_FROM_SURROUNDING_CONTEXT
    }

    data class PredictionRestorationInput(
        val isKanaMode: Boolean,
        val isComposingOrStreaming: Boolean,
        val isPasswordOrBypassedField: Boolean,
        val textBeforeCursor: String,
        val hasMatchingCheckpoint: Boolean,
        val checkpointIsFullyReranked: Boolean,
        val hasTrailingPredictablePhrase: Boolean
    )

    data class PredictionRestorationDecision(
        val action: PredictionRestorationAction,
        val reason: String
    )

    val executionDecisionTable: DecisionTable<ExecutionInput, ExecutionDecision> = decisionTable(
        name = "CandidateRerankExecution",
        hitPolicy = HitPolicy.FIRST
    ) {
        rule(id = "RERANK_EXEC_R1", description = "Reject when SLM rerank is disabled") {
            `when` { !it.isRerankEnabled }
            thenValue(ExecutionDecision(shouldRerank = false, debounceMs = 0L, reason = "slm_rerank_disabled"))
        }
        rule(id = "RERANK_EXEC_R2", description = "Reject when SLM engine is not ready") {
            `when` { !it.isSlmReady }
            thenValue(ExecutionDecision(shouldRerank = false, debounceMs = 0L, reason = "slm_not_ready"))
        }
        rule(id = "RERANK_EXEC_R3", description = "Reject when candidate count <= 1") {
            `when` { it.candidateCount <= 1 }
            thenValue(ExecutionDecision(shouldRerank = false, debounceMs = 0L, reason = "insufficient_candidates"))
        }
        rule(id = "RERANK_EXEC_R4", description = "Debounce 40ms during rapid short-reading typing") {
            `when` {
                it.interKeyIntervalMs < RAPID_TYPING_IKI_THRESHOLD_MS &&
                    it.readingLength <= RAPID_TYPING_MAX_READING_LEN
            }
            thenValue(
                ExecutionDecision(
                    shouldRerank = true,
                    debounceMs = RAPID_TYPING_DEBOUNCE_MS,
                    reason = "rapid_short_typing_debounce"
                )
            )
        }
        default(id = "RERANK_EXEC_DEFAULT", description = "Normal 4ms rerank execution") {
            ExecutionDecision(shouldRerank = true, debounceMs = NORMAL_DEBOUNCE_MS, reason = "normal_rerank")
        }
    }

    val tapSafeOrderingDecisionTable: DecisionTable<TapSafeOrderingInput, TapSafeOrderingDecision> = decisionTable(
        name = "TapSafeCandidateOrdering",
        hitPolicy = HitPolicy.FIRST
    ) {
        rule(id = "TAP_SAFE_R1", description = "Skip pinning when Top-1 is unchanged or absent") {
            `when` { input ->
                val currentTop1 = input.initialRenderedTop1
                val newTop1 = input.rerankedCandidates.firstOrNull()?.surface
                currentTop1 == null || newTop1 == currentTop1
            }
            then { input ->
                TapSafeOrderingDecision(
                    finalCandidates = input.rerankedCandidates,
                    pinnedInitialTop1 = false,
                    reason = "top1_unchanged_or_absent"
                )
            }
        }
        rule(id = "TAP_SAFE_R2", description = "Allow Top-1 promotion within 100ms tap-safe window when not touching") {
            `when` { input ->
                !(input.elapsedFromFirstRenderMs > TAP_SAFE_WINDOW_MS || input.isUserTouchingStrip)
            }
            then { input ->
                TapSafeOrderingDecision(
                    finalCandidates = input.rerankedCandidates,
                    pinnedInitialTop1 = false,
                    reason = "within_tap_safe_window"
                )
            }
        }
        rule(id = "TAP_SAFE_R3", description = "Allow full-span candidate to promote over partial prefix") {
            `when` { input ->
                val currentTop1 = input.initialRenderedTop1
                val preservedCand = input.baseCandidates.find { it.surface == currentTop1 }
                val isPreservedPartial = preservedCand != null &&
                    (preservedCand.source == "viterbi_prefix" ||
                        (preservedCand.reading.isNotEmpty() && preservedCand.reading.length < input.reading.length))
                val isNewTopFull = input.rerankedCandidates.firstOrNull()?.let {
                    it.source != "viterbi_prefix" && !it.isPrediction && it.reading.length == input.reading.length
                } ?: false
                isPreservedPartial && isNewTopFull
            }
            then { input ->
                TapSafeOrderingDecision(
                    finalCandidates = input.rerankedCandidates,
                    pinnedInitialTop1 = false,
                    reason = "promote_full_span_over_partial"
                )
            }
        }
        rule(id = "TAP_SAFE_R4", description = "Allow high-utility prediction to promote over short prefix when not touching") {
            `when` { input ->
                val newTop = input.rerankedCandidates.firstOrNull()
                val isHighUtilityPredictionPromotion = newTop != null &&
                    newTop.isPrediction &&
                    (input.reading.length in 2..4 || (input.reading.length == 1 && (newTop.priority >= 3.5f || newTop.source == "context_collocation"))) &&
                    newTop.reading.length > input.reading.length &&
                    (newTop.priority >= 3.5f || newTop.historyCount >= 2 || newTop.source == "history_bigram" || newTop.source == "context_collocation")
                !input.isUserTouchingStrip && isHighUtilityPredictionPromotion
            }
            then { input ->
                TapSafeOrderingDecision(
                    finalCandidates = input.rerankedCandidates,
                    pinnedInitialTop1 = false,
                    reason = "promote_high_utility_prediction"
                )
            }
        }
        default(id = "TAP_SAFE_DEFAULT", description = "Pin initial Top-1 for tap safety") { input ->
            val currentTop1 = input.initialRenderedTop1!!
            val pinnedTop = input.rerankedCandidates.find { it.surface == currentTop1 }
                ?: ConversionCandidate(surface = currentTop1, reading = input.reading, isPrediction = false)
            val otherCands = input.rerankedCandidates.filter { it.surface != currentTop1 }
            TapSafeOrderingDecision(
                finalCandidates = listOf(pinnedTop) + otherCands,
                pinnedInitialTop1 = true,
                reason = "pinned_initial_top1_for_tap_safety"
            )
        }
    }

    val nextPhraseRerankDecisionTable: DecisionTable<NextPhraseRerankInput, JudgementResult<Boolean>> = decisionTable(
        name = "NextPhraseSlmRerank",
        hitPolicy = HitPolicy.FIRST
    ) {
        rule(id = "NEXT_PHRASE_R1", description = "Reject when SLM rerank is disabled") {
            `when` { !it.isRerankEnabled }
            thenValue(JudgementResult(false, "slm_rerank_disabled"))
        }
        rule(id = "NEXT_PHRASE_R2", description = "Reject when SLM engine is not ready") {
            `when` { !it.isSlmReady }
            thenValue(JudgementResult(false, "slm_not_ready"))
        }
        rule(id = "NEXT_PHRASE_R3", description = "Reject when text before cursor is blank") {
            `when` { it.textBeforeCursor.isBlank() }
            thenValue(JudgementResult(false, "empty_context_before_cursor"))
        }
        defaultValue(
            id = "NEXT_PHRASE_DEFAULT",
            description = "Eligible for next-phrase SLM reranking",
            value = JudgementResult(true, "eligible_for_next_phrase_slm")
        )
    }

    val speculativeWarmDecisionTable: DecisionTable<SpeculativeWarmInput, SpeculativeWarmDecision> = decisionTable(
        name = "SpeculativeContextWarming",
        hitPolicy = HitPolicy.FIRST
    ) {
        rule(id = "WARM_R1", description = "Skip warming when SLM rerank is disabled") {
            `when` { !it.isRerankEnabled }
            thenValue(SpeculativeWarmDecision(shouldWarm = false, reason = "slm_rerank_disabled"))
        }
        rule(id = "WARM_R2", description = "Skip warming when SLM engine is not ready") {
            `when` { !it.isSlmReady }
            thenValue(SpeculativeWarmDecision(shouldWarm = false, reason = "slm_not_ready"))
        }
        rule(id = "WARM_R3", description = "Skip external cursor warm while actively composing") {
            `when` { it.trigger == WarmTrigger.CURSOR_MOVED_EXTERNAL && it.isAlreadyComposing }
            thenValue(SpeculativeWarmDecision(shouldWarm = false, reason = "composing_in_progress"))
        }
        rule(id = "WARM_R4", description = "Skip touch-down warm when already composing") {
            `when` { it.trigger == WarmTrigger.KEY_TOUCH_DOWN && it.isAlreadyComposing }
            thenValue(SpeculativeWarmDecision(shouldWarm = false, reason = "touch_down_already_composing"))
        }
        defaultValue(
            id = "WARM_DEFAULT",
            description = "Execute speculative background KV cache warming",
            value = SpeculativeWarmDecision(shouldWarm = true, reason = "execute_speculative_warm")
        )
    }

    val phase1HeroPlaceholderDecisionTable: DecisionTable<Phase1HeroPlaceholderInput, Phase1HeroPlaceholderDecision> = decisionTable(
        name = "Phase1HeroPlaceholderPolicy",
        hitPolicy = HitPolicy.FIRST
    ) {
        rule(id = "PHASE1_HERO_R1", description = "Disable Phase 1 reservation when anti-jitter UI is disabled") {
            `when` { !it.isAntiJitterUiEnabled }
            thenValue(
                Phase1HeroPlaceholderDecision(
                    strategy = UiRenderStrategy.DIRECT_SINGLE_PASS_SLM,
                    reserveHeroSlot = false,
                    reason = "anti_jitter_ui_disabled"
                )
            )
        }
        rule(id = "PHASE1_HERO_R2", description = "Reserve fixed-width Hero Slot when opt-in placeholder is enabled") {
            `when` { it.isHeroPlaceholderEnabled }
            thenValue(
                Phase1HeroPlaceholderDecision(
                    strategy = UiRenderStrategy.PHASE1_HERO_PLACEHOLDER_AND_FROZEN_VIEWPORT,
                    reserveHeroSlot = true,
                    reason = "hero_placeholder_opt_in_enabled"
                )
            )
        }
        defaultValue(
            id = "PHASE1_HERO_DEFAULT",
            description = "Render Phase 1 without Hero Slot placeholder by default",
            value = Phase1HeroPlaceholderDecision(
                strategy = UiRenderStrategy.PHASE1_FROZEN_VIEWPORT_NO_PLACEHOLDER,
                reserveHeroSlot = false,
                reason = "hero_placeholder_disabled_default"
            )
        )
    }

    val viewportAwareOrderingDecisionTable: DecisionTable<ViewportAwareOrderingInput, ViewportAwareOrderingDecision> = decisionTable(
        name = "ViewportAwareCandidateOrdering",
        hitPolicy = HitPolicy.FIRST
    ) {
        rule(id = "VP_SAFE_R1", description = "Defer DOM update while user is actively touching or scrolling strip after Phase 1") {
            `when` { it.isUserTouchingStrip && it.isPhase1AlreadyRendered }
            then { input ->
                ViewportAwareOrderingDecision(
                    strategy = UiRenderStrategy.DEFER_WHILE_USER_TOUCHING,
                    heroSlotCandidate = null,
                    frozenZoneBCandidates = emptyList(),
                    offScreenZoneCCandidates = emptyList(),
                    finalCandidates = input.baseCandidates,
                    spotlightIndexInViewport = null,
                    reason = "defer_while_user_touching",
                    spotlightIndexInOffScreenZoneC = null
                )
            }
        }
        rule(id = "VP_SAFE_R2", description = "UI-Idea 2: SLM completed within micro-wait hold before Phase 1 render") {
            `when` { !it.isPhase1AlreadyRendered }
            then { input ->
                val list = input.rerankedCandidates.ifEmpty { input.baseCandidates }
                ViewportAwareOrderingDecision(
                    strategy = UiRenderStrategy.DIRECT_SINGLE_PASS_SLM,
                    heroSlotCandidate = null,
                    frozenZoneBCandidates = emptyList(),
                    offScreenZoneCCandidates = list,
                    finalCandidates = list,
                    spotlightIndexInViewport = null,
                    reason = "single_pass_within_micro_wait",
                    spotlightIndexInOffScreenZoneC = null
                )
            }
        }
        rule(id = "VP_SAFE_R3", description = "UI-Idea 1 + 8: Populate reserved Hero Slot, freeze Zone B, and rerank off-screen Zone C") {
            `when` { it.isPhase1AlreadyRendered && it.hasReservedHeroSlot }
            then { input ->
                buildPhase2HeroAndOffscreenDecision(input, withHeroSlot = true, reason = "populate_hero_and_rerank_offscreen")
            }
        }
        default(id = "VP_SAFE_DEFAULT", description = "UI-Idea 8: Freeze Zone B, highlight top rank in-place, and rerank off-screen Zone C without Hero Slot") { input ->
            buildPhase2HeroAndOffscreenDecision(input, withHeroSlot = false, reason = "freeze_viewport_and_rerank_offscreen")
        }
    }

    private fun buildPhase2HeroAndOffscreenDecision(
        input: ViewportAwareOrderingInput,
        withHeroSlot: Boolean,
        reason: String
    ): ViewportAwareOrderingDecision {
        val safeFrozenCount = input.frozenVisibleCount.coerceIn(0, input.baseCandidates.size)
        val frozenZoneB = input.baseCandidates.take(safeFrozenCount)
        val frozenSurfaces = frozenZoneB.mapTo(HashSet()) { it.surface.trim() }

        val reranked = input.rerankedCandidates.ifEmpty { input.baseCandidates }
        val slmTop1 = reranked.firstOrNull()
        val spotlightIdx = if (input.isSlmApplied && slmTop1 != null) {
            frozenZoneB.indexOfFirst { it.surface.trim() == slmTop1.surface.trim() }.takeIf { it >= 0 }
        } else {
            null
        }

        val heroCandidate = if (withHeroSlot && input.isSlmApplied) {
            if (slmTop1 != null && slmTop1.surface.trim() !in frozenSurfaces) {
                slmTop1
            } else {
                // SLM Top-1 is already visible in Zone B: spotlight it in-place and place best unseen SLM candidate in Hero
                reranked.firstOrNull { it.surface.trim() !in frozenSurfaces } ?: slmTop1
            }
        } else {
            null
        }

        val shownSurfaces = HashSet<String>(frozenSurfaces)
        if (heroCandidate != null) {
            shownSurfaces.add(heroCandidate.surface.trim())
        }

        val offScreenZoneC = reranked.filter { cand ->
            val key = cand.surface.trim()
            key.isNotEmpty() && shownSurfaces.add(key)
        }

        val spotlightOffScreenIdx = if (input.isSlmApplied && !withHeroSlot && spotlightIdx == null && slmTop1 != null) {
            offScreenZoneC.indexOfFirst { it.surface.trim() == slmTop1.surface.trim() }.takeIf { it >= 0 }
        } else {
            null
        }

        val finalList = buildList {
            if (heroCandidate != null) add(heroCandidate)
            addAll(frozenZoneB)
            addAll(offScreenZoneC)
        }

        val phase2Strategy = if (withHeroSlot) {
            UiRenderStrategy.PHASE2_POPULATE_HERO_AND_RERANK_OFFSCREEN_TAIL
        } else {
            UiRenderStrategy.PHASE2_HIGHLIGHT_VIEWPORT_AND_RERANK_OFFSCREEN_TAIL
        }

        return ViewportAwareOrderingDecision(
            strategy = phase2Strategy,
            heroSlotCandidate = heroCandidate,
            frozenZoneBCandidates = frozenZoneB,
            offScreenZoneCCandidates = offScreenZoneC,
            finalCandidates = finalList,
            spotlightIndexInViewport = spotlightIdx,
            reason = reason,
            spotlightIndexInOffScreenZoneC = spotlightOffScreenIdx
        )
    }

    val zeroQueryHorizonDecisionTable: DecisionTable<ZeroQueryHorizonInput, ZeroQueryHorizonDecision> = decisionTable(
        name = "ZeroQueryHorizonPolicy",
        hitPolicy = HitPolicy.FIRST
    ) {
        rule(id = "ZQ_HORIZON_R1", description = "Keep order when candidate count <= 1") {
            `when` { it.candidateCount <= 1 }
            thenValue(ZeroQueryHorizonDecision(Slot2PairingStrategy.KEEP_UTILITY_ORDER, "insufficient_candidates"))
        }
        rule(id = "ZQ_HORIZON_R2", description = "Preserve short history bigram at Top-1") {
            `when` { it.top1IsHistoryBigram && !it.top1IsCompoundChunk }
            thenValue(ZeroQueryHorizonDecision(Slot2PairingStrategy.KEEP_UTILITY_ORDER, "preserve_short_history_top1"))
        }
        rule(id = "ZQ_HORIZON_R3", description = "Pair same-stem short candidate into Slot 2 when compound chunk is Top-1") {
            `when` { it.top1IsCompoundChunk && it.hasSameStemShortCandidate }
            thenValue(
                ZeroQueryHorizonDecision(
                    Slot2PairingStrategy.PAIR_SAME_STEM_SHORT_CANDIDATE,
                    "pair_short_stem_anchor_with_chunk_top1"
                )
            )
        }
        rule(id = "ZQ_HORIZON_R4", description = "Pair pivot particle into Slot 2 when compound chunk is Top-1") {
            `when` { it.top1IsCompoundChunk && it.hasPivotParticleCandidate }
            thenValue(
                ZeroQueryHorizonDecision(
                    Slot2PairingStrategy.PAIR_TOP_PIVOT_PARTICLE,
                    "pair_pivot_particle_with_chunk_top1"
                )
            )
        }
        defaultValue(
            id = "ZQ_HORIZON_DEFAULT",
            description = "Keep default utility order",
            value = ZeroQueryHorizonDecision(Slot2PairingStrategy.KEEP_UTILITY_ORDER, "default_utility_order")
        )
    }

    val predictionRestorationDecisionTable: DecisionTable<PredictionRestorationInput, PredictionRestorationDecision> = decisionTable(
        name = "PredictionRestorationPolicy",
        hitPolicy = HitPolicy.FIRST
    ) {
        rule(id = "PRED_RESTORE_R1", description = "Show empty status outside Kana keyboard mode") {
            `when` { !it.isKanaMode }
            thenValue(
                PredictionRestorationDecision(
                    action = PredictionRestorationAction.SHOW_EMPTY_STATUS,
                    reason = "non_kana_mode"
                )
            )
        }
        rule(id = "PRED_RESTORE_R2", description = "Show empty status while composing or streaming voice is active") {
            `when` { it.isComposingOrStreaming }
            thenValue(
                PredictionRestorationDecision(
                    action = PredictionRestorationAction.SHOW_EMPTY_STATUS,
                    reason = "active_composing_or_streaming"
                )
            )
        }
        rule(id = "PRED_RESTORE_R3", description = "Show empty status in password or bypassed fields") {
            `when` { it.isPasswordOrBypassedField }
            thenValue(
                PredictionRestorationDecision(
                    action = PredictionRestorationAction.SHOW_EMPTY_STATUS,
                    reason = "password_or_bypassed_field"
                )
            )
        }
        rule(id = "PRED_RESTORE_R4", description = "Restore exact fully-reranked checkpoint in single pass") {
            `when` { it.hasMatchingCheckpoint && it.checkpointIsFullyReranked }
            thenValue(
                PredictionRestorationDecision(
                    action = PredictionRestorationAction.RESTORE_CHECKPOINT_SINGLE_PASS,
                    reason = "restore_exact_reranked_checkpoint"
                )
            )
        }
        rule(id = "PRED_RESTORE_R5", description = "Restore partial fast-path checkpoint and complete SLM rerank") {
            `when` { it.hasMatchingCheckpoint && !it.checkpointIsFullyReranked }
            thenValue(
                PredictionRestorationDecision(
                    action = PredictionRestorationAction.RESTORE_CHECKPOINT_AND_COMPLETE_SLM,
                    reason = "restore_fast_checkpoint_and_complete_slm"
                )
            )
        }
        rule(id = "PRED_RESTORE_R6", description = "Show empty status when context before cursor has no predictable phrase") {
            `when` { it.textBeforeCursor.isBlank() || !it.hasTrailingPredictablePhrase }
            thenValue(
                PredictionRestorationDecision(
                    action = PredictionRestorationAction.SHOW_EMPTY_STATUS,
                    reason = "no_predictable_context_before_cursor"
                )
            )
        }
        defaultValue(
            id = "PRED_RESTORE_DEFAULT",
            description = "Recompute next-phrase predictions from trailing surrounding context",
            value = PredictionRestorationDecision(
                action = PredictionRestorationAction.RECOMPUTE_FROM_SURROUNDING_CONTEXT,
                reason = "recompute_predictions_from_context"
            )
        )
    }

    const val SLM_GATE_COMPOSING_CLEAR_MARGIN = 1500
    const val SLM_GATE_SHORT_READING_LEN = 2

    data class SlmInvocationGateInput(
        val isRerankEnabled: Boolean,
        val isSlmReady: Boolean,
        val effectiveCandidateCount: Int,
        val userDictCandidateCount: Int,
        val top1IsUserDict: Boolean,
        val hasTypoObservation: Boolean,
        val top4KanjiOrKatakanaCount: Int,
        val top2CostMargin: Int,
        val readingLength: Int,
        val isExplicitConversion: Boolean
    )

    data class SlmInvocationGateDecision(
        val shouldInvokeSlm: Boolean,
        val reason: String
    )

    private fun isAllHiraganaForGate(s: String): Boolean {
        if (s.isEmpty()) return false
        return s.all { ch -> ch in '\u3040'..'\u309F' || ch == 'ー' }
    }

    private fun hasKanjiOrKatakanaForGate(s: String): Boolean {
        return s.any { ch ->
            ch in '\u4E00'..'\u9FFF' ||
                ch in '\u3400'..'\u4DBF' ||
                ch in '\u30A1'..'\u30FA' ||
                ch == '々'
        }
    }

    private fun baseGateSortKey(c: ConversionCandidate): Int {
        if (c.source == "user" && c.obsPenalty == 0.0f) {
            return -100_000 - (c.priority * 1000f).toInt()
        }
        return c.dictCost + (c.obsPenalty * 12_000f).toInt()
    }

    fun extractSlmInvocationGateInput(
        candidates: List<ConversionCandidate>,
        reading: String,
        isExplicitConversion: Boolean,
        isRerankEnabled: Boolean,
        isSlmReady: Boolean
    ): SlmInvocationGateInput {
        val effCands = candidates.filter { c ->
            !(isAllHiraganaForGate(c.surface) && c.surface == reading && c.source != "user")
        }
        if (effCands.size <= 1) {
            val singleUserCount = effCands.count { it.source == "user" && it.obsPenalty == 0.0f }
            val hasObs = effCands.any { it.obsPenalty > 0.0f }
            val kanjiCount = effCands.count { hasKanjiOrKatakanaForGate(it.surface) }
            return SlmInvocationGateInput(
                isRerankEnabled = isRerankEnabled,
                isSlmReady = isSlmReady,
                effectiveCandidateCount = effCands.size,
                userDictCandidateCount = singleUserCount,
                top1IsUserDict = singleUserCount == 1,
                hasTypoObservation = hasObs,
                top4KanjiOrKatakanaCount = kanjiCount,
                top2CostMargin = Int.MAX_VALUE,
                readingLength = reading.length,
                isExplicitConversion = isExplicitConversion
            )
        }

        val ordered = effCands.sortedBy { baseGateSortKey(it) }
        val top1 = ordered[0]
        val top2 = ordered[1]
        val userCands = effCands.filter { it.source == "user" && it.obsPenalty == 0.0f }
        val hasTypoObs = effCands.take(8).any { it.obsPenalty > 0.0f }
        val top4KanjiCount = ordered.take(4).count { hasKanjiOrKatakanaForGate(it.surface) }
        val top2Margin = (top2.dictCost - top1.dictCost).coerceAtLeast(0)

        return SlmInvocationGateInput(
            isRerankEnabled = isRerankEnabled,
            isSlmReady = isSlmReady,
            effectiveCandidateCount = effCands.size,
            userDictCandidateCount = userCands.size,
            top1IsUserDict = userCands.size == 1 && top1.source == "user" && top1.obsPenalty == 0.0f,
            hasTypoObservation = hasTypoObs,
            top4KanjiOrKatakanaCount = top4KanjiCount,
            top2CostMargin = top2Margin,
            readingLength = reading.length,
            isExplicitConversion = isExplicitConversion
        )
    }

    /**
     * DMN Decision Table (BC-2): SlmInvocationGate (Idea A1 Smart-Safe Gate)
     *
     * Skips SLM inference on unambiguous non-competing candidates and uncontested
     * custom-dictionary Top-1 entries while preserving SLM reranking for competing
     * homophones, typo observations, and competing user-dictionary entries.
     */
    val slmInvocationGateDecisionTable: DecisionTable<SlmInvocationGateInput, SlmInvocationGateDecision> = decisionTable(
        name = "SlmInvocationGate",
        hitPolicy = HitPolicy.FIRST
    ) {
        rule(id = "SLM_GATE_R1", description = "Skip when rerank is disabled or SLM is not ready") {
            `when` { !it.isRerankEnabled || !it.isSlmReady }
            thenValue(SlmInvocationGateDecision(shouldInvokeSlm = false, reason = "rerank_disabled_or_not_ready"))
        }
        rule(id = "SLM_GATE_R2", description = "Skip when at most one effective candidate remains") {
            `when` { it.effectiveCandidateCount <= 1 }
            thenValue(SlmInvocationGateDecision(shouldInvokeSlm = false, reason = "single_effective_candidate"))
        }
        rule(id = "SLM_GATE_R3", description = "Skip when an uncontested user dictionary word is already Top-1") {
            `when` { it.userDictCandidateCount == 1 && it.top1IsUserDict && !it.hasTypoObservation }
            thenValue(SlmInvocationGateDecision(shouldInvokeSlm = false, reason = "uncontested_user_dict_top1"))
        }
        rule(id = "SLM_GATE_R4", description = "Invoke SLM to disambiguate competing user dictionary entries") {
            `when` { it.userDictCandidateCount >= 2 }
            thenValue(SlmInvocationGateDecision(shouldInvokeSlm = true, reason = "competing_user_dict"))
        }
        rule(id = "SLM_GATE_R5", description = "Invoke SLM when QWERTY/Flick typo observation candidates exist") {
            `when` { it.hasTypoObservation }
            thenValue(SlmInvocationGateDecision(shouldInvokeSlm = true, reason = "typo_observation_candidate"))
        }
        rule(id = "SLM_GATE_R6", description = "Skip when there are no competing Kanji/Katakana homophones in Top-4") {
            `when` { it.top4KanjiOrKatakanaCount <= 1 }
            thenValue(SlmInvocationGateDecision(shouldInvokeSlm = false, reason = "no_kanji_homophone_competition"))
        }
        rule(id = "SLM_GATE_R7", description = "Skip during incremental composing on short readings or clear Viterbi margins") {
            `when` {
                !it.isExplicitConversion &&
                    (it.readingLength <= SLM_GATE_SHORT_READING_LEN || it.top2CostMargin >= SLM_GATE_COMPOSING_CLEAR_MARGIN)
            }
            thenValue(SlmInvocationGateDecision(shouldInvokeSlm = false, reason = "composing_short_or_clear_margin"))
        }
        defaultValue(
            id = "SLM_GATE_DEFAULT",
            description = "Invoke SLM for ambiguous Kanji/Katakana homophone competition",
            value = SlmInvocationGateDecision(shouldInvokeSlm = true, reason = "ambiguous_homophone_race")
        )
    }

    enum class ExtensionSlot1PromotionAction {
        PROMOTE_SLOT1,
        PLACE_SLOT2,
        KEEP_FULL_SPAN_TOP1
    }

    data class ExtensionSlot1PromotionInput(
        val isEnglishPool: Boolean,
        val readingLength: Int,
        val isContextCollocation: Boolean,
        val isHistoryPreferred: Boolean,
        val isStrictCoherent: Boolean,
        val isDeadEndReading: Boolean,
        val utilityExceedsMargin: Boolean,
        val deadEndPositiveUtility: Boolean,
        val historyBaseScoreBetter: Boolean,
        val isPhraseChunk: Boolean = false
    )

    data class ExtensionSlot1PromotionDecision(
        val action: ExtensionSlot1PromotionAction,
        val ruleId: String,
        val reason: String
    )

    /**
     * DMN Decision Table (BC-2): ExtensionSlot1PromotionPolicy
     *
     * Arbitrates whether a multi-bunsetsu / predictive extension promotes to Slot 1,
     * drops to Slot 2 (for user history), or yields Slot 1 to the best full-span candidate.
     * Incoherent extensions never capture Slot 1 outside dead-end readings.
     */
    val extensionSlot1PromotionDecisionTable: DecisionTable<ExtensionSlot1PromotionInput, ExtensionSlot1PromotionDecision> =
        decisionTable(
            name = "ExtensionSlot1PromotionPolicy",
            hitPolicy = HitPolicy.FIRST
        ) {
            rule(id = "EXT_SLOT1_R1", description = "English QWERTY protects full-span raw/corrected word at Slot 1") {
                `when` { it.isEnglishPool }
                thenValue(
                    ExtensionSlot1PromotionDecision(
                        action = ExtensionSlot1PromotionAction.KEEP_FULL_SPAN_TOP1,
                        ruleId = "EXT_SLOT1_R1",
                        reason = "english_pool_protects_slot1"
                    )
                )
            }
            rule(id = "EXT_SLOT1_R2A", description = "Out-of-range reading with history preference places history at Slot 2") {
                `when` { (it.readingLength <= 0 || it.readingLength > 4) && it.isHistoryPreferred }
                thenValue(
                    ExtensionSlot1PromotionDecision(
                        action = ExtensionSlot1PromotionAction.PLACE_SLOT2,
                        ruleId = "EXT_SLOT1_R2A",
                        reason = "out_of_range_history_slot2"
                    )
                )
            }
            rule(id = "EXT_SLOT1_R2B", description = "Out-of-range reading keeps full-span at Slot 1") {
                `when` { it.readingLength <= 0 || it.readingLength > 4 }
                thenValue(
                    ExtensionSlot1PromotionDecision(
                        action = ExtensionSlot1PromotionAction.KEEP_FULL_SPAN_TOP1,
                        ruleId = "EXT_SLOT1_R2B",
                        reason = "out_of_range_keep_full"
                    )
                )
            }
            rule(id = "EXT_SLOT1_R3A", description = "Incoherent non-dead-end history extension demotes to Slot 2") {
                `when` { !it.isStrictCoherent && !it.isDeadEndReading && it.isHistoryPreferred }
                thenValue(
                    ExtensionSlot1PromotionDecision(
                        action = ExtensionSlot1PromotionAction.PLACE_SLOT2,
                        ruleId = "EXT_SLOT1_R3A",
                        reason = "incoherent_history_demoted_slot2"
                    )
                )
            }
            rule(id = "EXT_SLOT1_R3B", description = "Incoherent non-dead-end extension never promotes to Slot 1") {
                `when` { !it.isStrictCoherent && !it.isDeadEndReading }
                thenValue(
                    ExtensionSlot1PromotionDecision(
                        action = ExtensionSlot1PromotionAction.KEEP_FULL_SPAN_TOP1,
                        ruleId = "EXT_SLOT1_R3B",
                        reason = "incoherent_extension_blocked"
                    )
                )
            }
            rule(id = "EXT_SLOT1_R4", description = "1-mora genuine context collocation promotes to Slot 1") {
                `when` { it.readingLength == 1 && it.isContextCollocation }
                thenValue(
                    ExtensionSlot1PromotionDecision(
                        action = ExtensionSlot1PromotionAction.PROMOTE_SLOT1,
                        ruleId = "EXT_SLOT1_R4",
                        reason = "single_mora_context_collocation"
                    )
                )
            }
            rule(id = "EXT_SLOT1_R5", description = "1-mora non-collocation history preference places at Slot 2") {
                `when` { it.readingLength == 1 && it.isHistoryPreferred }
                thenValue(
                    ExtensionSlot1PromotionDecision(
                        action = ExtensionSlot1PromotionAction.PLACE_SLOT2,
                        ruleId = "EXT_SLOT1_R5",
                        reason = "single_mora_history_slot2"
                    )
                )
            }
            rule(id = "EXT_SLOT1_R6", description = "1-mora non-collocation keeps full-span at Slot 1") {
                `when` { it.readingLength == 1 }
                thenValue(
                    ExtensionSlot1PromotionDecision(
                        action = ExtensionSlot1PromotionAction.KEEP_FULL_SPAN_TOP1,
                        ruleId = "EXT_SLOT1_R6",
                        reason = "single_mora_keep_full"
                    )
                )
            }
            rule(id = "EXT_SLOT1_R7", description = "Coherent extension winning utility, collocation, dead-end, or history promotes to Slot 1") {
                `when` {
                    it.isContextCollocation ||
                        it.utilityExceedsMargin ||
                        (it.isDeadEndReading && it.deadEndPositiveUtility) ||
                        (it.isHistoryPreferred && it.historyBaseScoreBetter)
                }
                thenValue(
                    ExtensionSlot1PromotionDecision(
                        action = ExtensionSlot1PromotionAction.PROMOTE_SLOT1,
                        ruleId = "EXT_SLOT1_R7",
                        reason = "coherent_extension_wins_slot1"
                    )
                )
            }
            rule(id = "EXT_SLOT1_R8", description = "History preference below Slot 1 threshold places at Slot 2") {
                `when` { it.isHistoryPreferred }
                thenValue(
                    ExtensionSlot1PromotionDecision(
                        action = ExtensionSlot1PromotionAction.PLACE_SLOT2,
                        ruleId = "EXT_SLOT1_R8",
                        reason = "history_fallback_slot2"
                    )
                )
            }
            rule(id = "EXT_SLOT1_R9", description = "SLM-coherent canonical phrase chunk places at Slot 2 without overriding Slot 1") {
                `when` { it.isPhraseChunk && it.isStrictCoherent }
                thenValue(
                    ExtensionSlot1PromotionDecision(
                        action = ExtensionSlot1PromotionAction.PLACE_SLOT2,
                        ruleId = "EXT_SLOT1_R9",
                        reason = "coherent_phrase_chunk_slot2"
                    )
                )
            }
            defaultValue(
                id = "EXT_SLOT1_DEFAULT",
                description = "Keep full-span candidate at Slot 1 when extension margin is not met",
                value = ExtensionSlot1PromotionDecision(
                    action = ExtensionSlot1PromotionAction.KEEP_FULL_SPAN_TOP1,
                    ruleId = "EXT_SLOT1_DEFAULT",
                    reason = "keep_full_span_default"
                )
            )
        }

    enum class Stage2VerificationAction {
        FORCE_TYPO_FULL_SPAN,
        ADAPTIVE_BNB_FULL_SPAN,
        SKIP_STAGE2
    }

    data class Stage2VerificationInput(
        val isEnglishPool: Boolean,
        val hasTypoCompetition: Boolean,
        val hasSingleUncontestedUserExact: Boolean,
        val fullSpanTargetCount: Int
    )

    data class Stage2VerificationDecision(
        val action: Stage2VerificationAction,
        val maxForcedFullSpan: Int,
        val requireExactBeforeFastRender: Boolean,
        val ruleId: String,
        val reason: String
    )

    /**
     * DMN Decision Table (BC-2): Stage2VerificationPolicy
     *
     * Determines multi-token Stage-2 exact NLL verification budget for Japanese
     * full-span homophones, BPE multi-token vs 1-token collisions, and typo paths.
     */
    val stage2VerificationDecisionTable: DecisionTable<Stage2VerificationInput, Stage2VerificationDecision> =
        decisionTable(
            name = "Stage2VerificationPolicy",
            hitPolicy = HitPolicy.FIRST
        ) {
            rule(id = "STAGE2_VER_R1", description = "Full-span typo competition forces exact multi-token Stage-2 before fast rendering") {
                `when` { it.hasTypoCompetition }
                thenValue(
                    Stage2VerificationDecision(
                        action = Stage2VerificationAction.FORCE_TYPO_FULL_SPAN,
                        maxForcedFullSpan = 10,
                        requireExactBeforeFastRender = true,
                        ruleId = "STAGE2_VER_R1",
                        reason = "full_span_typo_competition"
                    )
                )
            }
            rule(id = "STAGE2_VER_R2", description = "English pool skips multi-token Stage-2 verification") {
                `when` { it.isEnglishPool }
                thenValue(
                    Stage2VerificationDecision(
                        action = Stage2VerificationAction.SKIP_STAGE2,
                        maxForcedFullSpan = 0,
                        requireExactBeforeFastRender = false,
                        ruleId = "STAGE2_VER_R2",
                        reason = "english_pool_skip_stage2"
                    )
                )
            }
            rule(id = "STAGE2_VER_R3", description = "Uncontested user exact entry skips Stage-2 verification") {
                `when` { it.hasSingleUncontestedUserExact }
                thenValue(
                    Stage2VerificationDecision(
                        action = Stage2VerificationAction.SKIP_STAGE2,
                        maxForcedFullSpan = 0,
                        requireExactBeforeFastRender = false,
                        ruleId = "STAGE2_VER_R3",
                        reason = "single_uncontested_user_exact"
                    )
                )
            }
            rule(id = "STAGE2_VER_R4", description = "2+ Japanese full-span contenders run Adaptive Branch-and-Bound Stage-2 verification") {
                `when` { it.fullSpanTargetCount >= 2 }
                thenValue(
                    Stage2VerificationDecision(
                        action = Stage2VerificationAction.ADAPTIVE_BNB_FULL_SPAN,
                        maxForcedFullSpan = 8,
                        requireExactBeforeFastRender = false,
                        ruleId = "STAGE2_VER_R4",
                        reason = "japanese_homophone_adaptive_bnb"
                    )
                )
            }
            defaultValue(
                id = "STAGE2_VER_DEFAULT",
                description = "Single or zero full-span target skips Stage-2 verification",
                value = Stage2VerificationDecision(
                    action = Stage2VerificationAction.SKIP_STAGE2,
                    maxForcedFullSpan = 0,
                    requireExactBeforeFastRender = false,
                    ruleId = "STAGE2_VER_DEFAULT",
                    reason = "single_full_span_skip_stage2"
                )
            )
        }

    val executionJudgement: Judgement<ExecutionInput, ExecutionDecision> = executionDecisionTable
    val tapSafeOrderingJudgement: Judgement<TapSafeOrderingInput, TapSafeOrderingDecision> = tapSafeOrderingDecisionTable
    val nextPhraseRerankJudgement: Judgement<NextPhraseRerankInput, JudgementResult<Boolean>> = nextPhraseRerankDecisionTable
    val speculativeWarmJudgement: Judgement<SpeculativeWarmInput, SpeculativeWarmDecision> = speculativeWarmDecisionTable
    val phase1HeroPlaceholderJudgement: Judgement<Phase1HeroPlaceholderInput, Phase1HeroPlaceholderDecision> = phase1HeroPlaceholderDecisionTable
    val viewportAwareOrderingJudgement: Judgement<ViewportAwareOrderingInput, ViewportAwareOrderingDecision> = viewportAwareOrderingDecisionTable
    val zeroQueryHorizonJudgement: Judgement<ZeroQueryHorizonInput, ZeroQueryHorizonDecision> = zeroQueryHorizonDecisionTable
    val predictionRestorationJudgement: Judgement<PredictionRestorationInput, PredictionRestorationDecision> = predictionRestorationDecisionTable
    val slmInvocationGateJudgement: Judgement<SlmInvocationGateInput, SlmInvocationGateDecision> = slmInvocationGateDecisionTable
    val extensionSlot1PromotionJudgement: Judgement<ExtensionSlot1PromotionInput, ExtensionSlot1PromotionDecision> = extensionSlot1PromotionDecisionTable
    val stage2VerificationJudgement: Judgement<Stage2VerificationInput, Stage2VerificationDecision> = stage2VerificationDecisionTable

    fun judgeExtensionSlot1Promotion(input: ExtensionSlot1PromotionInput): ExtensionSlot1PromotionDecision =
        extensionSlot1PromotionJudgement.judge(input)

    fun judgeExtensionSlot1PromotionWithTrace(input: ExtensionSlot1PromotionInput): DecisionTrace<ExtensionSlot1PromotionDecision> =
        extensionSlot1PromotionDecisionTable.evaluateWithTrace(input)

    fun judgeStage2Verification(input: Stage2VerificationInput): Stage2VerificationDecision =
        stage2VerificationJudgement.judge(input)

    fun judgeStage2VerificationWithTrace(input: Stage2VerificationInput): DecisionTrace<Stage2VerificationDecision> =
        stage2VerificationDecisionTable.evaluateWithTrace(input)

    fun judgeExecution(input: ExecutionInput): ExecutionDecision = executionJudgement.judge(input)

    fun judgeExecutionWithTrace(input: ExecutionInput): DecisionTrace<ExecutionDecision> =
        executionDecisionTable.evaluateWithTrace(input)

    fun judgeTapSafeOrdering(input: TapSafeOrderingInput): TapSafeOrderingDecision =
        tapSafeOrderingJudgement.judge(input)

    fun judgeTapSafeOrderingWithTrace(input: TapSafeOrderingInput): DecisionTrace<TapSafeOrderingDecision> =
        tapSafeOrderingDecisionTable.evaluateWithTrace(input)

    fun judgePhase1HeroPlaceholder(input: Phase1HeroPlaceholderInput): Phase1HeroPlaceholderDecision =
        phase1HeroPlaceholderJudgement.judge(input)

    fun judgePhase1HeroPlaceholderWithTrace(input: Phase1HeroPlaceholderInput): DecisionTrace<Phase1HeroPlaceholderDecision> =
        phase1HeroPlaceholderDecisionTable.evaluateWithTrace(input)

    fun judgeViewportAwareOrdering(input: ViewportAwareOrderingInput): ViewportAwareOrderingDecision =
        viewportAwareOrderingJudgement.judge(input)

    fun judgeViewportAwareOrderingWithTrace(input: ViewportAwareOrderingInput): DecisionTrace<ViewportAwareOrderingDecision> =
        viewportAwareOrderingDecisionTable.evaluateWithTrace(input)

    fun judgeNextPhraseRerank(input: NextPhraseRerankInput): JudgementResult<Boolean> =
        nextPhraseRerankJudgement.judge(input)

    fun judgeNextPhraseRerankWithTrace(input: NextPhraseRerankInput): DecisionTrace<JudgementResult<Boolean>> =
        nextPhraseRerankDecisionTable.evaluateWithTrace(input)

    fun judgeSpeculativeWarm(input: SpeculativeWarmInput): SpeculativeWarmDecision =
        speculativeWarmJudgement.judge(input)

    fun judgeSpeculativeWarmWithTrace(input: SpeculativeWarmInput): DecisionTrace<SpeculativeWarmDecision> =
        speculativeWarmDecisionTable.evaluateWithTrace(input)

    fun judgeZeroQueryHorizon(input: ZeroQueryHorizonInput): ZeroQueryHorizonDecision =
        zeroQueryHorizonJudgement.judge(input)

    fun judgeZeroQueryHorizonWithTrace(input: ZeroQueryHorizonInput): DecisionTrace<ZeroQueryHorizonDecision> =
        zeroQueryHorizonDecisionTable.evaluateWithTrace(input)

    fun judgePredictionRestoration(input: PredictionRestorationInput): PredictionRestorationDecision =
        predictionRestorationJudgement.judge(input)

    fun judgePredictionRestorationWithTrace(input: PredictionRestorationInput): DecisionTrace<PredictionRestorationDecision> =
        predictionRestorationDecisionTable.evaluateWithTrace(input)

    fun judgeSlmInvocationGate(input: SlmInvocationGateInput): SlmInvocationGateDecision =
        slmInvocationGateJudgement.judge(input)

    fun judgeSlmInvocationGateWithTrace(input: SlmInvocationGateInput): DecisionTrace<SlmInvocationGateDecision> =
        slmInvocationGateDecisionTable.evaluateWithTrace(input)

    /**
     * Applies ZeroQueryHorizonPolicy to fast-path zero-query candidates so Slot 2 preserves
     * a short stem anchor or pivot particle alongside a Top-1 compound chunk.
     */
    fun applyZeroQueryHorizonPairing(candidates: List<ConversionCandidate>): List<ConversionCandidate> {
        if (candidates.size <= 2) return candidates
        val top1 = candidates[0]
        val rest = candidates.drop(1)
        val sameStemShort = rest.firstOrNull {
            it.surface.length < top1.surface.length &&
                it.surface.length >= 2 &&
                top1.surface.startsWith(it.surface)
        }
        val pivotParticle = rest.firstOrNull { it.source == "particle" }
        val top1IsHistory = top1.source == "history_bigram" || top1.source == "history_skip_bigram"
        val top1IsChunk = top1.surface.length >= 4 || top1.reading.length >= 5 || sameStemShort != null

        val decision = judgeZeroQueryHorizon(
            ZeroQueryHorizonInput(
                candidateCount = candidates.size,
                top1IsHistoryBigram = top1IsHistory,
                top1IsCompoundChunk = top1IsChunk,
                hasSameStemShortCandidate = sameStemShort != null,
                hasPivotParticleCandidate = pivotParticle != null
            )
        )
        val slot2Anchor = when (decision.slot2Strategy) {
            Slot2PairingStrategy.PAIR_SAME_STEM_SHORT_CANDIDATE -> sameStemShort
            Slot2PairingStrategy.PAIR_TOP_PIVOT_PARTICLE -> pivotParticle
            Slot2PairingStrategy.KEEP_UTILITY_ORDER -> null
        } ?: return candidates

        if (candidates[1].surface == slot2Anchor.surface) return candidates
        val reordered = ArrayList<ConversionCandidate>(candidates.size)
        reordered.add(top1)
        reordered.add(slot2Anchor)
        for (c in rest) {
            if (c.surface != slot2Anchor.surface) reordered.add(c)
        }
        return reordered
    }
}
