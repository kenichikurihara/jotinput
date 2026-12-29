package com.example.myasr.context.english.domain

import com.example.myasr.context.kanakanji.domain.ConversionCandidate
import com.example.myasr.context.kanakanji.domain.NextPhrasePredictor

/**
 * Pure domain helper that retains user history bigram continuation candidates in QWERTY mode
 * for any prefix length (1, 2, or N chars), case-insensitively.
 */
object EnglishHistoryBigramHelper {

    const val SOURCE_ENGLISH_HISTORY_BIGRAM = "english_history_bigram"

    fun suggestPrefixCandidates(
        precedingContext: String,
        rawWord: String,
        predictor: NextPhrasePredictor,
        maxCandidates: Int = 3
    ): List<ConversionCandidate> {
        if (rawWord.isEmpty() || precedingContext.isBlank() || maxCandidates <= 0) {
            return emptyList()
        }
        val continuations = predictor.predictUserBigramContinuations(
            textBeforeCursor = precedingContext
        )
        if (continuations.isEmpty()) return emptyList()

        val result = ArrayList<ConversionCandidate>(minOf(maxCandidates, continuations.size))
        val seen = HashSet<String>()
        for (cand in continuations) {
            val surface = cand.surface
            if (surface.isEmpty() || surface == rawWord) continue
            if (!surface.startsWith(rawWord, ignoreCase = true)) continue
            if (!seen.add(surface)) continue
            result.add(
                ConversionCandidate(
                    surface = surface,
                    reading = rawWord,
                    isPrediction = surface.length > rawWord.length,
                    source = SOURCE_ENGLISH_HISTORY_BIGRAM,
                    priority = 5.5f,
                    obsPenalty = 0.0f,
                    historyCount = maxOf(1, cand.historyCount),
                    lastUsedAtMs = cand.lastUsedAtMs
                )
            )
            if (result.size >= maxCandidates) break
        }
        return result
    }
}
