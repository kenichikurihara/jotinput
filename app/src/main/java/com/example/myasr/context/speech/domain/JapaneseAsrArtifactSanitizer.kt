package com.example.myasr.context.speech.domain

/**
 * Pure domain sanitizer that removes ReazonSpeech / NHK broadcast-caption bracket artifacts
 * (`〈...〉`, `《...》`, `［...］`) from raw Japanese ASR transcripts while preserving standard
 * Japanese quotation marks (`「...」`, `『...』`, `（...）`, `(...)`) and inner paired titles.
 */
object JapaneseAsrArtifactSanitizer {

    private val TV_CAPTION_BRACKET_PAIRS: List<Pair<Char, Char>> = listOf(
        '〈' to '〉',
        '《' to '》',
        '［' to '］'
    )

    fun sanitize(rawText: String): String {
        if (rawText.isBlank()) return rawText
        var res = rawText.trim()

        // Strip full-utterance outer TV-caption wrappers (only when matching count is 1 each).
        var strippedOuter = true
        while (strippedOuter && res.length >= 2) {
            strippedOuter = false
            for ((open, close) in TV_CAPTION_BRACKET_PAIRS) {
                if (res.first() == open &&
                    res.last() == close &&
                    res.count { it == open } == 1 &&
                    res.count { it == close } == 1
                ) {
                    res = res.substring(1, res.length - 1).trim()
                    strippedOuter = true
                }
            }
        }

        // Strip stray unpaired TV-caption boundary brackets.
        for ((open, close) in TV_CAPTION_BRACKET_PAIRS) {
            val hasOpen = open in res
            val hasClose = close in res
            if (hasOpen && !hasClose) {
                res = res.replace(open.toString(), "")
            } else if (hasClose && !hasOpen) {
                res = res.replace(close.toString(), "")
            }
        }

        return res
    }
}
