package com.example.myasr.context.kanakanji.domain

/** Clause-start / topic context (affects B3 tail ordering); shared by cache key and chunk synthesis. */
internal fun isClauseStartOrTopicContext(contextPrefix: String): Boolean {
    val last = contextPrefix.trimEnd().lastOrNull()
    return last == null || last in listOf('、', '。', '！', '？', 'は', 'が', 'も', '\n')
}

/** Returns true when context ends with a bare Kanji/Katakana content noun without a trailing particle/punctuation (e.g. "歌川広重"). */
internal fun endsWithBareContentNoun(contextPrefix: String): Boolean {
    val trimmed = contextPrefix.trimEnd()
    val last = trimmed.lastOrNull() ?: return false
    if (isClauseStartOrTopicContext(trimmed)) return false
    if (last in "、。！？「」『』（）()[]【】・：；…―—,.!?;:\"' \t\r\n") return false
    if (last in '\u3040'..'\u309F') return false // Hiragana (particles, inflections, kana)
    if (last.isDigit() || last in 'A'..'Z' || last in 'a'..'z') return false
    if (last == '\u30FC') {
        return trimmed.length >= 2 && trimmed[trimmed.length - 2] in '\u30A0'..'\u30FF'
    }
    return (last in '\u4E00'..'\u9FFF') || (last in '\u30A0'..'\u30FF') || last == '々'
}

/**
 * Stem round-robin: among phrase_chunk entries carrying a stem, the first occurrence of each stem
 * comes first, then the remaining ones (stable). Other entries keep their positions.
 */
internal fun diversifyByFirstStem(cands: List<ConversionCandidate>): List<ConversionCandidate> {
    val isChunk = { c: ConversionCandidate -> c.source == "phrase_chunk" && c.firstBunsetsuSurface.isNotEmpty() }
    val chunks = cands.filter(isChunk)
    if (chunks.size < 2) return cands.toList()
    val seenStems = HashSet<String>()
    val firsts = ArrayList<ConversionCandidate>()
    val rest = ArrayList<ConversionCandidate>()
    for (c in chunks) {
        if (seenStems.add(c.firstBunsetsuSurface)) firsts.add(c) else rest.add(c)
    }
    val reordered = (firsts + rest).iterator()
    return cands.map { if (isChunk(it)) reordered.next() else it }
}

data class ConversionCandidate(
    val surface: String,
    val reading: String,
    val isPrediction: Boolean = false,
    val source: String = "dict",
    val priority: Float = 0.0f,
    val obsPenalty: Float = 0.0f,
    val dictCost: Int = 5000,
    val firstBunsetsuSurface: String = "",
    val lastContentWordSurface: String = "",
    val completedSurface: String = "",
    val suffixBranchingFactor: Float = 1.0f,
    val isPredicate: Boolean = false,
    val predicateTailSurface: String = "",
    val historyCount: Int = 0,
    val lastUsedAtMs: Long = 0L
)
