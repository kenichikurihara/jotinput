package com.example.myasr.context.ime.domain

/**
 * Pure domain aligner for streaming voice input prefix freezing.
 *
 * Prevents full-utterance duplication and character-index drift when a later ASR
 * re-decode of the accumulated audio buffer mutates characters or punctuation inside
 * the already-committed [committedPrefix] (e.g. "再発業者" -> "左圧業者", or comma/case edits).
 */
object StreamingPrefixAligner {

    private const val PUNCT_CHARS = "、。，．？！…,.?!:;"
    private const val ENGLISH_BOUNDARY_PRECEDING_PUNCT = ".,!?:;)]\"'"

    /**
     * Aligns [committedPrefix] against a prefix of [currentFullText] and returns the
     * end index in [currentFullText] corresponding to the already-committed region.
     *
     * Fast path is O(|committedPrefix|) on exact match; fallback uses semi-global
     * weighted edit-distance dynamic programming over the diverging suffix.
     */
    fun alignCommittedPrefixEnd(committedPrefix: String, currentFullText: String): Int {
        if (committedPrefix.isEmpty() || currentFullText.isEmpty()) return 0
        if (currentFullText.startsWith(committedPrefix)) return committedPrefix.length

        val lcpLen = commonPrefixLength(committedPrefix, currentFullText)
        if (lcpLen == currentFullText.length) {
            return currentFullText.length
        }
        val pRem = committedPrefix.substring(lcpLen)
        if (pRem.isEmpty()) return lcpLen

        val fRem = currentFullText.substring(lcpLen)
        val pm = pRem.length
        val maxJ = minOf(fRem.length, pm + maxOf(64, pm / 2))

        var prev = IntArray(maxJ + 1)
        var curr = IntArray(maxJ + 1)
        for (j in 1..maxJ) {
            prev[j] = prev[j - 1] + insDelCost(fRem[j - 1])
        }

        for (i in 1..pm) {
            val pc = pRem[i - 1]
            curr[0] = prev[0] + insDelCost(pc)
            for (j in 1..maxJ) {
                val fc = fRem[j - 1]
                val delCost = prev[j] + insDelCost(pc)
                val insCost = curr[j - 1] + insDelCost(fc)
                val repCost = prev[j - 1] + subCost(pc, fc)
                curr[j] = minOf(delCost, insCost, repCost)
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }

        val lastCommittedChar = pRem[pm - 1]
        var bestCost = prev[0]
        var bestJ = 0
        var bestEndMatch = false

        for (j in 1..maxJ) {
            val cost = prev[j]
            val endMatch = fRem[j - 1] == lastCommittedChar
            if (cost < bestCost ||
                (cost == bestCost && (endMatch && !bestEndMatch || endMatch == bestEndMatch))
            ) {
                bestCost = cost
                bestJ = j
                bestEndMatch = endMatch
            }
        }

        return lcpLen + bestJ
    }

    /**
     * Returns true if a single leading whitespace at the boundary between [committedPrefix]
     * and [suffix] is syntactically required (e.g. between English words) and should be preserved.
     */
    fun shouldPreserveLeadingSpace(committedPrefix: String, suffix: String): Boolean {
        if (committedPrefix.isEmpty() || suffix.isEmpty()) return true
        if (!suffix[0].isWhitespace()) return false
        val lastCommitted = committedPrefix.last()
        if (lastCommitted.isWhitespace()) return false
        val nextNonWs = suffix.firstOrNull { !it.isWhitespace() } ?: return false
        val prevIsEnglishBoundary = isAsciiLetterOrDigit(lastCommitted) || lastCommitted in ENGLISH_BOUNDARY_PRECEDING_PUNCT
        val nextIsEnglishWordStart = isAsciiLetterOrDigit(nextNonWs)
        return prevIsEnglishBoundary && nextIsEnglishWordStart
    }

    /**
     * Advances [startIndex] past redundant boundary whitespace in [currentFullText]
     * while preserving meaningful English word-boundary spacing.
     */
    fun advancePastRedundantBoundaryWhitespace(
        committedPrefix: String,
        currentFullText: String,
        startIndex: Int
    ): Int {
        val clamped = startIndex.coerceIn(0, currentFullText.length)
        if (clamped >= currentFullText.length) return currentFullText.length
        if (shouldPreserveLeadingSpace(committedPrefix, currentFullText.substring(clamped))) {
            return clamped
        }
        var idx = clamped
        while (idx < currentFullText.length && currentFullText[idx].isWhitespace()) {
            idx++
        }
        return idx
    }

    private fun commonPrefixLength(a: String, b: String): Int {
        val len = minOf(a.length, b.length)
        var i = 0
        while (i < len && a[i] == b[i]) {
            i++
        }
        return i
    }

    // Katakana prolonged sound mark ('ー', U+30FC) is intentionally NOT included as punctuation.
    private fun isPunctOrSpace(c: Char): Boolean {
        return c.isWhitespace() || c in PUNCT_CHARS
    }

    private fun isAsciiLetterOrDigit(c: Char): Boolean {
        return c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9'
    }

    private fun isAsciiLetter(c: Char): Boolean {
        return c in 'a'..'z' || c in 'A'..'Z'
    }

    private fun insDelCost(c: Char): Int {
        return if (isPunctOrSpace(c)) 1 else 3
    }

    private fun subCost(a: Char, b: Char): Int {
        if (a == b) return 0
        val aPunct = isPunctOrSpace(a)
        val bPunct = isPunctOrSpace(b)
        if (aPunct && bPunct) return 1
        if (aPunct != bPunct) return 4
        if (isAsciiLetter(a) && isAsciiLetter(b) && a.lowercaseChar() == b.lowercaseChar()) return 1
        return 3
    }
}
