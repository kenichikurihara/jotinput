package com.example.myasr.context.reranking.domain

import com.example.myasr.context.kanakanji.domain.ConversionCandidate

/**
 * Pure domain merger for zero-query next-phrase candidates and contextual SLM continuations.
 *
 * Extracted from `CandidateRerankJudgement` to preserve the architecture file-size ratchet
 * while keeping candidate slot budgeting pure and independently unit-testable.
 */
object ZeroQueryCandidateMerger {

    /**
     * Merges fast-path zero-query candidates with SLM continuations using whitespace-trimmed
     * surface deduplication. Reserves leading slots for up to [maxHistoryBeforeSlm] history
     * entries and [maxCanonicalBeforeSlm] canonical collocations before SLM continuations so
     * top-8 SLM reranking neither evicts curated collocations nor starves neural continuations.
     */
    fun merge(
        fastPredictions: List<ConversionCandidate>,
        slmContinuations: List<ConversionCandidate>,
        maxHistoryBeforeSlm: Int = 3,
        maxCanonicalBeforeSlm: Int = 3
    ): List<ConversionCandidate> {
        val combined = mutableListOf<ConversionCandidate>()
        val seenSurfaces = HashSet<String>()
        fun addCombinedCandidate(cand: ConversionCandidate): Boolean {
            val trimmedSurface = cand.surface.trim { it.isWhitespace() || it == '\u3000' }
            if (trimmedSurface.isNotEmpty() && seenSurfaces.add(trimmedSurface)) {
                combined.add(
                    if (trimmedSurface == cand.surface) cand else cand.copy(surface = trimmedSurface)
                )
                return true
            }
            return false
        }

        // 1. Priority: Top user history skip-bigrams and bigrams
        var historyAdded = 0
        for (cand in fastPredictions) {
            if (historyAdded >= maxHistoryBeforeSlm) break
            if (cand.source == "history_skip_bigram" || cand.source == "history_bigram") {
                if (addCombinedCandidate(cand)) historyAdded++
            }
        }
        // 2. Priority: Top curated canonical collocations and projections
        var canonicalAdded = 0
        for (cand in fastPredictions) {
            if (canonicalAdded >= maxCanonicalBeforeSlm) break
            if (cand.source == "canonical_collocation" || cand.source == "canonical_projected") {
                if (addCombinedCandidate(cand)) canonicalAdded++
            }
        }
        // 3. Priority: Contextual SLM generation
        for (cand in slmContinuations) {
            addCombinedCandidate(cand)
        }
        // 4. Priority: Remaining history, canonical, punctuation, and particle candidates
        for (cand in fastPredictions) {
            addCombinedCandidate(cand)
        }
        return combined
    }
}
