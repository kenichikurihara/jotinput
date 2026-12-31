package com.example.myasr.context.speech.domain

/**
 * Resolved Sherpa-ONNX decoding configuration for Japanese ReazonSpeech Zipformer transducer.
 */
data class AsrDecodingConfig(
    val decodingMethod: String,
    val maxActivePaths: Int,
    val hotwordsScore: Float
)

/**
 * Pure domain policy selecting the Japanese ASR decoding strategy.
 *
 * Empirical evidence (`eval/evaluate_jp_asr_decoding.py`, ReazonSpeech int8, n=400 CUJ-1):
 * without an external LM, `modified_beam_search` (max_active_paths=8) exhibits label/length
 * bias that splits kanji into kana tokens and degrades both accuracy and latency relative to
 * `greedy_search` (all: EIS 209.08 -> 215.11 cpm, CER 2.56% -> 2.36%, paired W/L 15:2,
 * decoding time -33%; frozen test: EIS 205.01 -> 210.72 cpm, paired W/L 5:1).
 *
 * When user hotwords are present, `modified_beam_search` is still required so in-beam
 * biasing can promote custom vocabulary and learned voice corrections.
 */
object AsrDecodingPolicy {
    const val METHOD_GREEDY_SEARCH = "greedy_search"
    const val METHOD_MODIFIED_BEAM_SEARCH = "modified_beam_search"
    const val DEFAULT_MAX_ACTIVE_PATHS = 8
    const val DEFAULT_HOTWORDS_SCORE = 3.5f

    fun resolveJapanese(hasHotwords: Boolean): AsrDecodingConfig {
        return if (hasHotwords) {
            AsrDecodingConfig(
                decodingMethod = METHOD_MODIFIED_BEAM_SEARCH,
                maxActivePaths = DEFAULT_MAX_ACTIVE_PATHS,
                hotwordsScore = DEFAULT_HOTWORDS_SCORE
            )
        } else {
            AsrDecodingConfig(
                decodingMethod = METHOD_GREEDY_SEARCH,
                maxActivePaths = 1,
                hotwordsScore = 0.0f
            )
        }
    }

    fun shouldPassDynamicHotwords(hasHotwordsConfigured: Boolean, hotwords: String): Boolean {
        return hasHotwordsConfigured && hotwords.isNotBlank()
    }
}
