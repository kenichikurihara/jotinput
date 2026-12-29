package com.example.myasr.context.kanakanji.domain

import android.util.Log
import com.example.myasr.shared.domain.dmn.LogPrivacyDecisionModel
import org.json.JSONObject
import java.io.File

/**
 * Pure domain helpers for bigram history context lookup, persistence, and prefix retention
 * across 1-char, 2-char, and multi-char typing inputs.
 */
object BigramPrefixMatcher {

    const val MAX_BIGRAM_SUFFIX_KEY_LEN = 16

    private val PUNCT_BOUNDARY_CHARS = charArrayOf(
        '。', '、', '！', '？', '!', '?', '\n', '.', ',',
        '「', '」', '『', '』', '（', '）', '(', ')', '[', ']', '{', '}', '・', '：', '；', ':', ';'
    )

    private enum class ScriptClass {
        ASCII_ALNUM,
        KANJI,
        HIRAGANA,
        KATAKANA,
        OTHER
    }

    data class ContextCollocationSelection(
        val exactMatches: List<ConversionCandidate>,
        val voicedUserBigrams: List<ConversionCandidate>,
        val unresolvedUserBigrams: Map<String, ConversionCandidate>
    )

    private fun isAsciiAlnum(ch: Char): Boolean =
        ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9'

    private fun charScriptClass(ch: Char): ScriptClass = when {
        isAsciiAlnum(ch) -> ScriptClass.ASCII_ALNUM
        ch in '\u4E00'..'\u9FFF' || ch == '々' -> ScriptClass.KANJI
        ch in '\u3040'..'\u309F' -> ScriptClass.HIRAGANA
        ch in '\u30A0'..'\u30FF' -> ScriptClass.KATAKANA
        else -> ScriptClass.OTHER
    }

    /**
     * Extracts ordered, deduplicated lookup keys for user bigram history from the explicit
     * [lastPhrase] and full [textBeforeCursor]. Prioritizes multi-char phrase suffixes over
     * single-char particle fallbacks (e.g. "うえの" before "の") while respecting ASCII word
     * boundaries (e.g. "今日はABC" matches "ABC", while "fooABC" does not).
     */
    fun extractBigramLookupKeys(
        lastPhrase: String,
        textBeforeCursor: String,
        maxSuffixLen: Int = MAX_BIGRAM_SUFFIX_KEY_LEN
    ): List<String> {
        val cleanLast = lastPhrase.trim { it.isWhitespace() || it == '\u3000' }
        val trimmedText = textBeforeCursor.trimEnd { it.isWhitespace() || it == '\u3000' }
        val keys = LinkedHashSet<String>()

        val prioritizeLast = cleanLast.isNotEmpty() && (
            cleanLast.length >= 2 ||
                !JapaneseKanaUtils.isCommonParticle(cleanLast) ||
                trimmedText.isEmpty() ||
                trimmedText == cleanLast
            )
        if (prioritizeLast) {
            keys.add(cleanLast)
        }

        val effectiveMax = minOf(trimmedText.length, maxSuffixLen)
        for (len in effectiveMax downTo 2) {
            val startIdx = trimmedText.length - len
            val firstCh = trimmedText[startIdx]
            if (firstCh.isWhitespace() || firstCh == '\u3000') continue
            if (startIdx > 0 && isAsciiAlnum(firstCh) && isAsciiAlnum(trimmedText[startIdx - 1])) {
                continue
            }
            keys.add(trimmedText.substring(startIdx))
        }

        if (cleanLast.isNotEmpty()) {
            keys.add(cleanLast)
        }

        if (trimmedText.isNotEmpty()) {
            val lastCh = trimmedText.last()
            val one = lastCh.toString()
            val prevCh = if (trimmedText.length >= 2) trimmedText[trimmedText.length - 2] else null
            val atBoundary = prevCh == null ||
                prevCh.isWhitespace() ||
                prevCh == '\u3000' ||
                prevCh in PUNCT_BOUNDARY_CHARS ||
                charScriptClass(prevCh) != charScriptClass(lastCh)
            if (trimmedText.length == 1 || JapaneseKanaUtils.isCommonParticle(one) || atBoundary) {
                keys.add(one)
            }
        }

        return keys.toList()
    }

    /**
     * Returns ASCII case lookup variants when [key] contains ASCII letters; otherwise returns [key] only.
     */
    fun resolveAsciiCaseVariants(key: String): List<String> {
        if (key.none { it in 'a'..'z' || it in 'A'..'Z' }) {
            return listOf(key)
        }
        val lower = key.lowercase()
        val title = lower.replaceFirstChar { it.uppercase() }
        return linkedSetOf(key, lower, title, key.uppercase()).toList()
    }

    fun isUserBigramSource(source: String): Boolean =
        source == "history_bigram" || source == "history_skip_bigram"

    fun containsKanji(text: String): Boolean =
        text.any { it in '\u4E00'..'\u9FFF' }

    /**
     * Matches zero-query next-phrase predictions against any prefix [normalizedInput] (1, 2, or N chars),
     * resolving candidate readings from multiple sources and separating exact matches, voicing-expanded
     * user bigrams, and unresolved Kanji user bigrams for post-dictionary promotion.
     */
    fun selectMatchingContextCandidates(
        nextPredictions: List<ConversionCandidate>,
        normalizedInput: String,
        historyReadingsForSurface: (String) -> Collection<String>,
        exactSurfaceReading: (String) -> String?,
        inferReading: (String) -> String
    ): ContextCollocationSelection {
        val exactMatches = ArrayList<ConversionCandidate>()
        val voicedUserBigrams = ArrayList<ConversionCandidate>()
        val unresolvedUserBigrams = LinkedHashMap<String, ConversionCandidate>()
        val isAllHiraganaInput = JapaneseKanaUtils.isAllHiragana(normalizedInput)

        for (cand in nextPredictions) {
            if (JapaneseKanaUtils.isAllHiragana(cand.surface) && cand.surface == normalizedInput) {
                continue
            }
            val isUserBigram = isUserBigramSource(cand.source)
            val candidateReadings = LinkedHashSet<String>(6)
            fun addReading(r: String?) {
                if (!r.isNullOrBlank()) {
                    candidateReadings.add(JapaneseKanaUtils.normalizeReading(r))
                }
            }
            addReading(cand.reading)
            for (hr in historyReadingsForSurface(cand.surface)) {
                addReading(hr)
            }
            addReading(exactSurfaceReading(cand.surface))
            addReading(inferReading(cand.surface))
            addReading(cand.surface)

            val matchingReadings = candidateReadings.filter {
                it.startsWith(normalizedInput, ignoreCase = true)
            }
            val matchedReading = matchingReadings.firstOrNull { JapaneseKanaUtils.isAllHiragana(it) }
                ?: matchingReadings.firstOrNull { it != cand.surface }
                ?: matchingReadings.firstOrNull()

            if (matchedReading != null) {
                val isStrictPrefix = matchedReading.length > normalizedInput.length
                val collocPriority = when {
                    isUserBigram -> 5.5f
                    cand.source == "canonical_projected" -> 4.5f
                    else -> 5.0f
                }
                exactMatches.add(
                    cand.copy(
                        reading = matchedReading,
                        isPrediction = isStrictPrefix,
                        source = "context_collocation",
                        priority = collocPriority,
                        obsPenalty = 0.0f,
                        historyCount = if (isUserBigram) maxOf(1, cand.historyCount) else cand.historyCount
                    )
                )
                continue
            }

            var voicedMatched = false
            if (isUserBigram && normalizedInput.length in 1..4 && isAllHiraganaInput) {
                val maxChanges = if (normalizedInput.length <= 2) 1 else 2
                for (r in candidateReadings) {
                    if (r.length < normalizedInput.length || !JapaneseKanaUtils.isAllHiragana(r)) continue
                    var changes = 0
                    var ok = true
                    for (i in normalizedInput.indices) {
                        val inputChar = normalizedInput[i]
                        val targetChar = r[i]
                        if (targetChar !in JapaneseKanaUtils.getPhoneticModifierExpansions(inputChar)) {
                            ok = false
                            break
                        }
                        if (targetChar != inputChar) {
                            changes++
                            if (changes > maxChanges) {
                                ok = false
                                break
                            }
                        }
                    }
                    if (ok && changes in 1..maxChanges) {
                        voicedUserBigrams.add(
                            cand.copy(
                                reading = r,
                                isPrediction = true,
                                source = "history_bigram",
                                obsPenalty = 1.2f,
                                historyCount = maxOf(1, cand.historyCount)
                            )
                        )
                        voicedMatched = true
                        break
                    }
                }
            }

            if (!voicedMatched &&
                isUserBigram &&
                containsKanji(cand.surface) &&
                candidateReadings.none { JapaneseKanaUtils.isAllHiragana(it) }
            ) {
                unresolvedUserBigrams.putIfAbsent(cand.surface, cand)
            }
        }

        exactMatches.sortWith(
            compareByDescending<ConversionCandidate> { it.historyCount }
                .thenByDescending { it.priority }
        )
        return ContextCollocationSelection(
            exactMatches = exactMatches,
            voicedUserBigrams = voicedUserBigrams,
            unresolvedUserBigrams = unresolvedUserBigrams
        )
    }

    /**
     * Promotes dictionary/mmap-discovered candidates matching unresolved Kanji user bigrams
     * in place and notifies [onReadingDiscovered] so future keystrokes resolve in O(1).
     */
    fun promoteUnresolvedBigramsInResult(
        result: MutableList<ConversionCandidate>,
        unresolvedUserBigrams: Map<String, ConversionCandidate>,
        onReadingDiscovered: (surface: String, reading: String) -> Unit
    ) {
        if (unresolvedUserBigrams.isEmpty()) return
        for (i in result.indices) {
            val existing = result[i]
            val bigramCand = unresolvedUserBigrams[existing.surface] ?: continue
            if (existing.obsPenalty != 0.0f) continue
            result[i] = existing.copy(
                source = "context_collocation",
                priority = 5.5f,
                historyCount = maxOf(existing.historyCount, maxOf(1, bigramCand.historyCount)),
                lastUsedAtMs = maxOf(existing.lastUsedAtMs, bigramCand.lastUsedAtMs)
            )
            if (existing.reading.isNotBlank() && existing.reading != existing.surface) {
                onReadingDiscovered(existing.surface, existing.reading)
            }
        }
    }

    fun serializeBigramHistory(bigramHistory: Map<String, Map<String, Int>>): String {
        val root = JSONObject()
        for ((key, map) in bigramHistory) {
            val child = JSONObject()
            for ((next, count) in map) {
                child.put(next, count)
            }
            root.put(key, child)
        }
        return root.toString()
    }

    fun serializeBigramTimestamps(
        bigramHistory: Map<String, Map<String, Int>>,
        bigramLastUsed: Map<String, Map<String, Long>>
    ): String {
        val tsRoot = JSONObject()
        for ((key, map) in bigramLastUsed) {
            if (!bigramHistory.containsKey(key)) continue
            val child = JSONObject()
            for ((next, ts) in map) {
                if (ts > 0L) child.put(next, ts)
            }
            if (child.length() > 0) tsRoot.put(key, child)
        }
        return tsRoot.toString()
    }

    fun serializeBigramReadings(
        bigramHistory: Map<String, Map<String, Int>>,
        bigramReadings: Map<String, String>
    ): String {
        val activeSurfaces = HashSet<String>()
        for (map in bigramHistory.values) {
            activeSurfaces.addAll(map.keys)
        }
        val root = JSONObject()
        for (surface in activeSurfaces) {
            val reading = bigramReadings[surface] ?: continue
            if (reading.isNotBlank() && reading != surface) {
                root.put(surface, reading)
            }
        }
        return root.toString()
    }

    fun writeAtomicJsonFile(file: File, json: String, tag: String) {
        try {
            file.parentFile?.let { parent -> if (!parent.exists()) parent.mkdirs() }
            val tempFile = File(file.parentFile, "${file.name}.tmp")
            tempFile.writeText(json, Charsets.UTF_8)
            if (!tempFile.renameTo(file)) {
                tempFile.copyTo(file, overwrite = true)
                tempFile.delete()
            }
        } catch (e: Exception) {
            Log.w(tag, "Error saving bigram cache: ${LogPrivacyDecisionModel.formatSafeExceptionLabel(e)}")
        }
    }

    fun loadBigramHistory(
        file: File,
        tag: String
    ): Pair<LinkedHashMap<String, LinkedHashMap<String, Int>>, Int> {
        val history = LinkedHashMap<String, LinkedHashMap<String, Int>>(256, 0.75f, true)
        var totalPairs = 0
        if (!file.exists()) return history to 0
        try {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val keys = root.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val child = root.optJSONObject(k) ?: continue
                val childMap = LinkedHashMap<String, Int>(8, 0.75f, true)
                val childKeys = child.keys()
                while (childKeys.hasNext()) {
                    val ck = childKeys.next()
                    childMap[ck] = child.optInt(ck, 1)
                    totalPairs++
                }
                history[k] = childMap
            }
        } catch (e: Exception) {
            Log.w(tag, "Error loading bigram history: ${LogPrivacyDecisionModel.formatSafeExceptionLabel(e)}")
        }
        return history to totalPairs
    }

    fun loadBigramTimestamps(file: File, tag: String): LinkedHashMap<String, LinkedHashMap<String, Long>> {
        val timestamps = LinkedHashMap<String, LinkedHashMap<String, Long>>(256, 0.75f, true)
        if (!file.exists()) return timestamps
        try {
            val tsRoot = JSONObject(file.readText(Charsets.UTF_8))
            val tsKeys = tsRoot.keys()
            while (tsKeys.hasNext()) {
                val k = tsKeys.next()
                val child = tsRoot.optJSONObject(k) ?: continue
                val childMap = LinkedHashMap<String, Long>(8, 0.75f, true)
                val childKeys = child.keys()
                while (childKeys.hasNext()) {
                    val ck = childKeys.next()
                    val ts = child.optLong(ck, 0L)
                    if (ts > 0L) childMap[ck] = ts
                }
                if (childMap.isNotEmpty()) timestamps[k] = childMap
            }
        } catch (e: Exception) {
            Log.w(tag, "Error loading bigram timestamps: ${LogPrivacyDecisionModel.formatSafeExceptionLabel(e)}")
        }
        return timestamps
    }

    fun loadBigramReadings(file: File, tag: String): HashMap<String, String> {
        val readings = HashMap<String, String>()
        if (!file.exists()) return readings
        try {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val keys = root.keys()
            while (keys.hasNext()) {
                val surface = keys.next()
                val reading = root.optString(surface, "")
                if (surface.isNotBlank() && reading.isNotBlank() && reading != surface) {
                    readings[surface] = reading
                }
            }
        } catch (e: Exception) {
            Log.w(tag, "Error loading bigram readings: ${LogPrivacyDecisionModel.formatSafeExceptionLabel(e)}")
        }
        return readings
    }
}
