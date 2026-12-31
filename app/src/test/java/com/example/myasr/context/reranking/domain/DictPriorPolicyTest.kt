package com.example.myasr.context.reranking.domain

import com.example.myasr.context.kanakanji.domain.ConversionCandidate
import com.example.myasr.context.reranking.infrastructure.LlmReranker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DictPriorPolicyTest {

    @Test
    fun `no context keeps full Mozc unigram prior and exempts exact user and English pools`() {
        assertEquals(0.0f, DictPriorPolicy.computeDictCostPenaltyNats(0, hasContext = false, minPoolDictCost = 0), 1e-5f)
        assertEquals(1.0f, DictPriorPolicy.computeDictCostPenaltyNats(3000, hasContext = false, minPoolDictCost = 0), 1e-5f)
        assertEquals(5.0f, DictPriorPolicy.computeDictCostPenaltyNats(20000, hasContext = false, minPoolDictCost = 0), 1e-5f)
        assertEquals(0.0f, DictPriorPolicy.computeDictCostPenaltyNats(9000, hasContext = false, minPoolDictCost = 0, isExactUser = true), 1e-5f)
        assertEquals(0.0f, DictPriorPolicy.computeDictCostPenaltyNats(9000, hasContext = false, minPoolDictCost = 0, isEnglishPool = true), 1e-5f)
    }

    @Test
    fun `context present applies deadzone relative hinge protecting normal homophones while penalizing extremes`() {
        // Normal homophone gaps within CONTEXT_DEADZONE_COST (3000) of pool minimum incur zero penalty
        assertEquals(
            0.0f,
            DictPriorPolicy.computeDictCostPenaltyNats(4434, hasContext = true, minPoolDictCost = 3239),
            1e-5f
        )
        assertEquals(
            0.0f,
            DictPriorPolicy.computeDictCostPenaltyNats(6151, hasContext = true, minPoolDictCost = 3786),
            1e-5f
        )
        // Large excess (12000 - 2000 - 3000 = 7000) receives 7000 / 6000 = 1.1667 nats penalty
        assertEquals(
            7000.0f / 6000.0f,
            DictPriorPolicy.computeDictCostPenaltyNats(12000, hasContext = true, minPoolDictCost = 2000),
            1e-4f
        )
    }

    @Test
    fun `prior lower bound remains admissible across diverse candidate classes`() {
        val pool = listOf(
            ConversionCandidate("実験", "じっけん", source = "mozc_general", dictCost = 3786),
            ConversionCandidate("実権", "じっけん", source = "mozc_general", dictCost = 6151),
            ConversionCandidate("珍語", "じっけん", source = "viterbi", dictCost = 12500, obsPenalty = 0.4f),
            ConversionCandidate("実験室", "じっけん", isPrediction = true, source = "mozc_general", dictCost = 5000),
            ConversionCandidate("実", "じっ", source = "viterbi_prefix", dictCost = 4000),
            ConversionCandidate("独自語", "じっけん", source = "user", dictCost = 0, priority = 1.0f),
            ConversionCandidate("履歴語", "じっけん", source = "mozc_general", dictCost = 8000, historyCount = 2),
            ConversionCandidate("bigram語", "じっけん", source = "history_bigram", dictCost = 9000),
            ConversionCandidate("english_bg", "hello", source = "english_history_bigram", dictCost = 9000),
            ConversionCandidate("colloc語", "じっけん", source = "context_collocation", dictCost = 9000)
        )
        val minDict = DictPriorPolicy.minPoolDictCost(pool)
        val targetLen = 4
        val lambdaObs = 0.50f
        val muSpan = 1.20f

        for (hasContext in listOf(false, true)) {
            for (isEnglishPool in listOf(false, true)) {
                for (cand in pool) {
                    val lb = DictPriorPolicy.computePriorLowerBound(
                        cand = cand,
                        hasContext = hasContext,
                        minPoolDictCost = minDict,
                        isEnglishPool = isEnglishPool,
                        lambdaObs = lambdaObs,
                        muSpan = muSpan,
                        targetInputLength = targetLen
                    )
                    val isExactUser = DictPriorPolicy.isExactUserCandidate(cand)
                    val actualDict = DictPriorPolicy.computeDictCostPenaltyNats(
                        dictCost = cand.dictCost,
                        hasContext = hasContext,
                        minPoolDictCost = minDict,
                        isEnglishPool = isEnglishPool,
                        isExactUser = isExactUser
                    )
                    val minObs = if (isExactUser) 0.0f else lambdaObs * cand.obsPenalty * 5.0f * 0.07f
                    val mLen = if (cand.reading.isNotEmpty()) cand.reading.length else cand.surface.length
                    val deltaUnc = maxOf(0, targetLen - mLen)
                    val spanPen = if (deltaUnc > 0 && cand.completedSurface.isEmpty()) muSpan * deltaUnc else 0.0f
                    val upperRef = if (isExactUser ||
                        cand.historyCount >= 1 ||
                        cand.source == "history_bigram" ||
                        cand.source == "history_skip_bigram" ||
                        cand.source == "english_history_bigram" ||
                        cand.source == "context_collocation"
                    ) {
                        0.0f
                    } else {
                        actualDict + minObs + spanPen
                    }
                    assertTrue(
                        "Lower bound $lb exceeded reference $upperRef for ${cand.surface} (hasContext=$hasContext, en=$isEnglishPool)",
                        lb <= upperRef + 1e-5f
                    )
                }
            }
        }
    }

    @Test
    fun `scoreAndRankPool lets contextual SLM beat moderate dictCost gap only when hasContext is true`() {
        val pool = listOf(
            ConversionCandidate("実験", "じっけん", source = "mozc_general", dictCost = 3786),
            ConversionCandidate("実権", "じっけん", source = "mozc_general", dictCost = 6151)
        )
        // Real contextual SLM NLL gap favoring 実権 by -0.39 nats vs Mozc dictCost gap of +2365
        val scores = floatArrayOf(15.44f, 15.05f)

        val noContextRanked = LlmReranker.scoreAndRankPool(
            topPool = pool,
            scores = scores,
            currentShownTop1 = null,
            weightAlpha = 0.0f,
            lambdaObs = 0.50f,
            gammaUser = 3.00f,
            targetInputLength = 4,
            hysteresisDelta = 0.0f,
            hasContext = false
        )
        assertEquals("Empty context (BOS) should retain strong Mozc frequency guard", "実験", noContextRanked.first().surface)

        val withContextRanked = LlmReranker.scoreAndRankPool(
            topPool = pool,
            scores = scores,
            currentShownTop1 = null,
            weightAlpha = 0.0f,
            lambdaObs = 0.50f,
            gammaUser = 3.00f,
            targetInputLength = 4,
            hysteresisDelta = 0.0f,
            hasContext = true
        )
        assertEquals("Contextual SLM evidence should win within dictCost deadzone", "実権", withContextRanked.first().surface)
    }
}
