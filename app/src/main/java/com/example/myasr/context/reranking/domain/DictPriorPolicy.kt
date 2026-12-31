package com.example.myasr.context.reranking.domain

import com.example.myasr.context.kanakanji.domain.ConversionCandidate

/**
 * Pure domain policy for context-adaptive Mozc dictionary prior penalties
 * and C++ Branch-and-Bound lower-bound admissibility.
 *
 * When preceding context is absent (`<s>`), applies the full Mozc unigram prior
 * (`dictCost / 3000f`) to suppress web-crawl noise. When rich preceding context
 * is present, uses a relative excess hinge above the pool's minimum dictionary
 * cost so normal homophone frequency gaps never override contextual SLM evidence,
 * while extreme archaic/chimeric entries remain gently penalized.
 */
object DictPriorPolicy {
    const val NO_CONTEXT_DIVISOR = 3000.0f
    const val CONTEXT_DEADZONE_COST = 3000
    const val CONTEXT_EXCESS_DIVISOR = 6000.0f
    const val MAX_DICT_COST = 15000

    fun isExactUserCandidate(cand: ConversionCandidate): Boolean {
        return (cand.source == "user" || cand.source == "user_english") && cand.obsPenalty == 0.0f
    }

    fun minPoolDictCost(topPool: List<ConversionCandidate>): Int {
        var minCost = Int.MAX_VALUE
        for (cand in topPool) {
            if (!isExactUserCandidate(cand)) {
                val clamped = cand.dictCost.coerceIn(0, MAX_DICT_COST)
                if (clamped < minCost) {
                    minCost = clamped
                }
            }
        }
        return if (minCost == Int.MAX_VALUE) 0 else minCost
    }

    fun computeDictCostPenaltyNats(
        dictCost: Int,
        hasContext: Boolean,
        minPoolDictCost: Int,
        isEnglishPool: Boolean = false,
        isExactUser: Boolean = false
    ): Float {
        if (isEnglishPool || isExactUser) return 0.0f
        val clamped = dictCost.coerceIn(0, MAX_DICT_COST)
        return if (!hasContext) {
            clamped / NO_CONTEXT_DIVISOR
        } else {
            val excess = maxOf(0, clamped - minPoolDictCost - CONTEXT_DEADZONE_COST)
            excess / CONTEXT_EXCESS_DIVISOR
        }
    }

    fun computePriorLowerBound(
        cand: ConversionCandidate,
        hasContext: Boolean,
        minPoolDictCost: Int,
        isEnglishPool: Boolean,
        lambdaObs: Float,
        muSpan: Float,
        targetInputLength: Int
    ): Float {
        val isExactUser = isExactUserCandidate(cand)
        if (isExactUser ||
            cand.historyCount >= 1 ||
            cand.source == "history_bigram" ||
            cand.source == "history_skip_bigram" ||
            cand.source == "english_history_bigram" ||
            cand.source == "context_collocation"
        ) {
            return 0.0f
        }
        val dictPenalty = computeDictCostPenaltyNats(
            dictCost = cand.dictCost,
            hasContext = hasContext,
            minPoolDictCost = minPoolDictCost,
            isEnglishPool = isEnglishPool,
            isExactUser = false
        )
        val minObsPenalty = lambdaObs * cand.obsPenalty * 5.0f * 0.07f
        val mLen = if (cand.reading.isNotEmpty()) cand.reading.length else cand.surface.length
        val deltaUnc = maxOf(0, targetInputLength - mLen)
        val spanPenalty = if (deltaUnc > 0 && cand.completedSurface.isEmpty()) (muSpan * deltaUnc) else 0.0f
        return dictPenalty + minObsPenalty + spanPenalty
    }
}
