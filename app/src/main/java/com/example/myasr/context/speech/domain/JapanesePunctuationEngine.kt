package com.example.myasr.context.speech.domain

import java.util.regex.Pattern

/**
 * Acoustic & prosodic boundary metadata associated with speech audio and cursor context.
 */
data class ProsodyBoundaryMetadata(
    val trailingPauseMs: Long = 0L,              // 無音ポーズ長 (ms)
    val isPacingForcedFlush: Boolean = false,     // 2400ms連続発話ペーシングによる分割か
    val terminalPitchSlopeSemitones: Float = 0f, // 末尾200msのF0ピッチ勾配 (半音単位, >= +3.0 で疑問符)
    val precedingCommittedTail: String = ""      // カーソル直前の確定済みテキスト末尾
)

/**
 * Result of punctuation formatting, including text and retroactive edit instructions.
 */
data class PunctuationFormatResult(
    val formattedText: String,
    val deletePrecedingChars: Int = 0            // 直前チャンク末尾の「。」等を遡及削除する文字数
)

/**
 * High-performance, ASR-model-agnostic Japanese punctuation restoration engine.
 *
 * Capabilities:
 * 1. ASR Output Canonicalizer (Stage 0):
 *    - Normalizes half/full-width comma/period artifacts (,, ., ，, ．, ...) across CTC/Whisper/Seq2Seq models.
 *    - Collapses unnatural CJK whitespace while preserving alphanumeric/Latin boundaries.
 * 2. Spoken Punctuation Commands (音声記号コマンド):
 *    - "まる" / "くてん" -> "。"
 *    - "てん" / "とうてん" -> "、"
 *    - "かいぎょう" -> "\n"
 *    - "はてな" / "ぎもんふ" -> "？"
 *    - "びっくりまーく" / "かんたんふ" -> "！"
 *    - Strict context validation to prevent false positives (e.g. てんき, まるで, 満点, 交差点, 一丸, 弾丸).
 * 3. Cross-Chunk Retroactive Boundary Linker (Stage 2):
 *    - Links continuous speech chunks by retroactively eliminating premature periods ("。")
 *      when followed by subordinate particles (e.g. "確認しました。" + "が..." -> "確認しましたが、...").
 * 4. Automatic 句点 (Period: '。') & 疑問符 ('？') Insertion (Stage 3):
 *    - Grammatical sentence-ending copulas & auxiliary verbs (です, ます, でした, ました, ません, である, だ).
 *    - Sentence-final particles (ね, よ, よね, わ, かな, なあ).
 *    - Polite request forms (ください, してください, お願いします).
 *    - Conversational greetings & closures (お疲れ様です, ありがとうございます, こんにちは, 失礼します).
 *    - Intonation-aware question mark promotion (terminal pitch slope >= +3.0 semitones).
 *    - Noun endings with full pauses (体言止め + >=500ms silence).
 * 5. Automatic 読点 (Comma: '、') Spacing & Rhythm Budget (Stage 4):
 *    - Subordinate conjunctive particles (ので, から, けど, けれど, けれども, のに, たら, なら).
 *    - Connective sentence/clause starters (しかし, そして, また, ただし, そのため, したがって, さらに, ちなみに, ところで, さて, まず, 次に, 最後に, 実は, もちろん).
 *    - Anti-overpunctuation distance budget (<5 chars) and long-span breathing comma (>=18 chars).
 * 6. Sentence Boundary Detection & Progressive Committing.
 */
object JapanesePunctuationEngine {

    // Words that contain "まる" or "てん" as sub-morphemes and must NOT be replaced with punctuation
    private val PRESERVED_WORDS = setOf(
        "てんき", "天気", "てんねん", "天然", "てんさい", "天才", "てんぼう", "展望",
        "てんとう", "点灯", "てんかい", "展開", "てんすう", "点数", "てんち", "天地",
        "てんけん", "点検", "てんぷ", "添付", "てんぽ", "店舗", "てんかん", "転換",
        "てんし", "天使", "てんごく", "天国", "てんぷら", "天ぷら", "てんどん", "天丼",
        "じてんしゃ", "自転車", "うんてん", "運転", "まんてん", "満点", "こうさてん", "交差点",
        "きってん", "起点", "しゅうてん", "終点", "じゅうてん", "重点", "ろんてん", "論点",
        "かんてん", "観点", "してん", "視点", "しょうてん", "焦点", "けってん", "欠点",
        "りてん", "利点", "とくてん", "得点", "さいてん", "採点", "げんてん", "原点", "減点",
        "まるで", "まるごと", "丸ごと", "まるい", "丸い", "まるみ", "丸み", "まるまる",
        "日の丸", "丸投げ", "丸出し", "丸焼き", "丸太", "丸一日", "丸見え", "丸腰", "丸刈り",
        "弾丸", "一丸", "本丸", "丸文字",
        "ですから", "ですので", "ですが", "ですし", "ますます", "益々", "ますと"
    )

    /**
     * Formats raw speech text by converting spoken punctuation commands and inserting
     * natural commas ('、') and periods ('。').
     */
    fun formatPunctuation(text: String): String {
        return formatPunctuation(text, metadata = null).formattedText
    }

    /**
     * Formats raw speech text using ASR-model-agnostic canonicalization, cross-chunk retroactive linking,
     * prosody metadata (pause duration & F0 pitch slope), and rhythm-aware punctuation insertion.
     */
    fun formatPunctuation(
        text: String,
        metadata: ProsodyBoundaryMetadata? = null
    ): PunctuationFormatResult {
        if (text.isBlank()) return PunctuationFormatResult(text, 0)

        val leadingSpaces = text.takeWhile { it.isWhitespace() }
        var result = text.trim()

        // Stage 0: Canonicalize ASR variations (half-width, full-width, CJK whitespace, dots)
        result = canonicalizeAsrArtifacts(result)

        // Stage 1: Spoken Punctuation Commands with PRESERVED_WORDS protection
        result = convertSpokenPunctuationCommands(result)

        // Stage 2: Cross-Chunk Retroactive Boundary Linker
        val (linkedText, deletePreceding) = applyCrossChunkRetroactiveLink(result, metadata)
        result = linkedText

        // Stage 3: Automatic Sentence Endings (句点 '。' and 疑問符 '？' with F0 pitch contour)
        result = insertSentenceEndingPeriods(result, metadata)

        // Stage 4: Automatic Clause Boundaries (読点 '、') with distance/rhythm budget
        result = insertClauseCommas(result, metadata)

        // Stage 5: Cleanup redundant or adjacent punctuation marks
        result = cleanupPunctuation(result)

        return PunctuationFormatResult(
            formattedText = leadingSpaces + result,
            deletePrecedingChars = deletePreceding
        )
    }

    /**
     * Checks if the given text ends with a completed sentence boundary ('。', '？', '！', '\n' or terminal predicate).
     */
    fun isSentenceEnding(text: String, metadata: ProsodyBoundaryMetadata? = null): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        val lastChar = trimmed.last()
        if (lastChar == '。' || lastChar == '？' || lastChar == '！' || lastChar == '\n') {
            return true
        }

        val terminalEndings = listOf(
            "です", "ます", "でした", "ました", "ません", "ませんでした", "ましょう", "でしょう",
            "である", "であった", "ください", "してください", "お願いします", "いたします",
            "ね", "よ", "よね", "かな", "わ", "ありがとう", "ありがとうございました", "お疲れ様でした", "お疲れ様です"
        )
        if (terminalEndings.any { trimmed.endsWith(it) }) return true

        // Pause >= 500ms allows noun-ending sentence boundaries (体言止め)
        if (metadata != null && metadata.trailingPauseMs >= 500L) {
            val nounEndings = listOf("以上", "件", "予定", "報告", "完了", "終了", "結果", "方針", "対策")
            if (nounEndings.any { trimmed.endsWith(it) }) return true
        }

        return false
    }

    /**
     * Splits a text into completed sentences and in-flight trailing text.
     * @return Pair(completedText, inFlightText)
     */
    fun splitCompletedSentences(text: String): Pair<String, String> {
        val lastBoundaryIndex = maxOf(
            text.lastIndexOf('。'),
            text.lastIndexOf('？'),
            text.lastIndexOf('！'),
            text.lastIndexOf('\n')
        )

        return if (lastBoundaryIndex >= 0) {
            val completed = text.substring(0, lastBoundaryIndex + 1)
            val inFlight = text.substring(lastBoundaryIndex + 1).trimStart()
            Pair(completed, inFlight)
        } else {
            Pair("", text)
        }
    }

    /**
     * Splits a multi-sentence text into frozen historical sentences (ready for permanent commit)
     * and the active revision horizon (which remains in Composing text for dynamic prefix rewriting).
     *
     * @param text The full recognized & formatted speech text.
     * @param keepTrailingSentences Number of recent sentences to keep active in Composing text (default: 1).
     * @return Pair(frozenPrefix, activeHorizonSuffix)
     */
    fun splitHorizonSentences(text: String, keepTrailingSentences: Int = 1): Pair<String, String> {
        val boundaries = mutableListOf<Int>()
        for (i in text.indices) {
            val c = text[i]
            if (c == '。' || c == '？' || c == '！' || c == '\n') {
                boundaries.add(i)
            }
        }

        if (boundaries.size <= keepTrailingSentences) {
            return Pair("", text)
        }

        val splitBoundaryIndex = boundaries[boundaries.size - keepTrailingSentences - 1]
        val frozen = text.substring(0, splitBoundaryIndex + 1)
        val active = text.substring(splitBoundaryIndex + 1).trimStart()
        return Pair(frozen, active)
    }

    // Particles and subordinate conjunctives after which a phrase/clause can be safely frozen
    private val SAFE_PARTICLE_ENDINGS = listOf(
        "ので", "から", "けど", "けれど", "けれども", "のに", "たら", "なら", "して",
        "ですが", "ですし", "ため", "より", "では", "には", "とは", "について", "において",
        "であり", "であって", "によって", "として"
    )

    /**
     * Calculates the Longest Common Prefix (LCP) across a list of inference candidate strings.
     */
    fun calculateLongestCommonPrefix(history: List<String>): String {
        if (history.isEmpty()) return ""
        if (history.size == 1) return history[0]

        val first = history[0]
        var lcpLen = first.length

        for (k in 1 until history.size) {
            val s = history[k]
            var currentMatch = 0
            val maxLen = minOf(lcpLen, s.length)
            while (currentMatch < maxLen && first[currentMatch] == s[currentMatch]) {
                currentMatch++
            }
            lcpLen = currentMatch
            if (lcpLen == 0) break
        }
        return first.substring(0, lcpLen)
    }

    private enum class ScriptType {
        KANJI, HIRAGANA, KATAKANA, ALPHANUMERIC, PUNCTUATION, OTHER
    }

    private fun getScriptType(c: Char): ScriptType {
        return when {
            c == '。' || c == '、' || c == '？' || c == '！' || c == '\n' || c == ' ' || c == '　' || c == '，' || c == '．' -> ScriptType.PUNCTUATION
            c in '\u4E00'..'\u9FFF' || c in '\u3400'..'\u4DBF' -> ScriptType.KANJI
            c in '\u3040'..'\u309F' -> ScriptType.HIRAGANA
            c in '\u30A0'..'\u30FF' || c == 'ー' -> ScriptType.KATAKANA
            c in '0'..'9' || c in '０'..'９' || c in 'a'..'z' || c in 'A'..'Z' || c in 'ａ'..'ｚ' || c in 'Ａ'..'Ｚ' -> ScriptType.ALPHANUMERIC
            else -> ScriptType.OTHER
        }
    }

    /**
     * Finds the closest safe freeze boundary index (<= candidateLength) to prevent morpheme splitting.
     * Boundaries are prioritized:
     * 1. Punctuation / newline boundary (。、？！\n)
     * 2. Subordinate conjunctive particle endings (ので, から, けど, して, etc.)
     * 3. Script transition boundary (Hiragana -> Kanji, Katakana -> Hiragana/Kanji, etc.)
     *
     * @return Safe boundary end index (substring end), or 0 if no safe boundary is found.
     */
    fun findSafeFreezeBoundary(text: String, candidateLength: Int): Int {
        val clampedLen = minOf(candidateLength, text.length)
        if (clampedLen <= 0) return 0

        var bestPunctuationIndex = 0
        var bestParticleIndex = 0
        var bestScriptTransitionIndex = 0

        // Scan from candidateLength down to 1 (prefer longest safe prefix)
        for (i in clampedLen downTo 1) {
            val prefix = text.substring(0, i)
            val lastChar = text[i - 1]

            // 1. Punctuation boundary
            if (lastChar == '。' || lastChar == '、' || lastChar == '？' || lastChar == '！' || lastChar == '\n') {
                if (bestPunctuationIndex == 0) bestPunctuationIndex = i
            }

            // 2. Safe particle ending
            if (bestParticleIndex == 0) {
                if (SAFE_PARTICLE_ENDINGS.any { prefix.endsWith(it) }) {
                    bestParticleIndex = i
                }
            }

            // 3. Script transition boundary (safe split between words/morphemes)
            if (bestScriptTransitionIndex == 0 && i < text.length) {
                val currType = getScriptType(text[i - 1])
                val nextType = getScriptType(text[i])

                val isSafeTransition = when {
                    // Hiragana ending before Kanji (e.g. "〜は(かな) 今日(漢字)", "〜ので(かな) 私(漢字)")
                    currType == ScriptType.HIRAGANA && nextType == ScriptType.KANJI -> true
                    // Katakana word ending before Hiragana/Kanji (e.g. "ピクニック(カナ) を(かな)")
                    currType == ScriptType.KATAKANA && (nextType == ScriptType.HIRAGANA || nextType == ScriptType.KANJI) -> true
                    // Hiragana/Kanji ending before Katakana loanword (e.g. "の(かな) カフェ(カナ)")
                    (currType == ScriptType.HIRAGANA || currType == ScriptType.KANJI) && nextType == ScriptType.KATAKANA -> true
                    // Alphanumeric word ending before Japanese
                    currType == ScriptType.ALPHANUMERIC && nextType != ScriptType.ALPHANUMERIC -> true
                    else -> false
                }

                if (isSafeTransition) {
                    bestScriptTransitionIndex = i
                }
            }
        }

        return when {
            bestPunctuationIndex > 0 -> bestPunctuationIndex
            bestParticleIndex > 0 -> bestParticleIndex
            bestScriptTransitionIndex > 0 -> bestScriptTransitionIndex
            else -> 0
        }
    }

    /**
     * Extracts a stable, morpheme-aligned frozen prefix from inference history using a hybrid of
     * N-Step LCP stability agreement, clause/morpheme boundary snapping, and active horizon clamping.
     *
     * @param history List of recent formatted inference strings.
     * @param currentFormatted The latest formatted speech string.
     * @param minConsecutiveSteps Number of consistent steps required for LCP freeze (default: 3).
     * @param protectTrailingChars Number of trailing characters kept in active Composing text (default: 12).
     * @return Pair(frozenPrefix, activeHorizonSuffix)
     */
    fun extractMorphemeAwareFreezePrefix(
        history: List<String>,
        currentFormatted: String,
        minConsecutiveSteps: Int = 3,
        protectTrailingChars: Int = 12
    ): Pair<String, String> {
        if (currentFormatted.isBlank()) {
            return Pair("", currentFormatted)
        }

        // 1. Sentence-level terminal boundary (句点 '。' etc.) takes precedence
        val (sentenceFrozen, sentenceActive) = splitHorizonSentences(currentFormatted, keepTrailingSentences = 1)

        if (history.size < minConsecutiveSteps) {
            return Pair(sentenceFrozen, sentenceActive)
        }

        // 2. N-Step Longest Common Prefix (LCP)
        val recentSteps = history.takeLast(minConsecutiveSteps)
        val lcp = calculateLongestCommonPrefix(recentSteps)
        if (lcp.isEmpty()) {
            return Pair(sentenceFrozen, sentenceActive)
        }

        // 3. Active Horizon Clamp: protect the trailing N characters for dynamic right-context revision
        val maxAllowedFreezeLen = maxOf(0, currentFormatted.length - protectTrailingChars)
        val effectiveCandidateLen = minOf(lcp.length, maxAllowedFreezeLen)

        if (effectiveCandidateLen <= sentenceFrozen.length) {
            return Pair(sentenceFrozen, sentenceActive)
        }

        // 4. Snapping to safe morpheme / clause / punctuation boundary
        val safeIndex = findSafeFreezeBoundary(currentFormatted, effectiveCandidateLen)
        val finalFrozenIndex = maxOf(sentenceFrozen.length, safeIndex)

        if (finalFrozenIndex > 0) {
            val frozen = currentFormatted.substring(0, finalFrozenIndex)
            val active = currentFormatted.substring(finalFrozenIndex).trimStart()
            return Pair(frozen, active)
        }

        return Pair(sentenceFrozen, sentenceActive)
    }

    // =========================================================================
    // Internal Punctuation Rules & Replacements
    // =========================================================================

    /**
     * Stage 0: Canonicalizes ASR model-specific variations, whitespace, and punctuation artifacts.
     */
    fun canonicalizeAsrArtifacts(text: String): String {
        var res = text

        // 1. Full-width / half-width punctuation standardization
        res = res.replace("，", "、")
        res = res.replace("．", "。")

        // 2. Normalize half-width commas and periods (e.g. Whisper / Seq2Seq outputs)
        // Protect comma and dot between digits (e.g. "1,000", "3.14") and alphanumeric abbreviations (e.g. "No.3", "Ver.3.5", "Fig. 2")
        res = res.replace(Regex("(?<=\\d),(?=\\d)"), "\uE102")
        res = res.replace(Regex("(?<=\\d)\\.(?=\\d)"), "\uE103")
        res = res.replace(Regex("(?<=[A-Za-z])\\.(?=\\s*\\d)"), "\uE103")

        // Repeated dots e.g. "..." -> "…"
        res = res.replace(Regex("\\.{2,}"), "…")

        // Standalone commas and dots
        res = res.replace(",", "、")
        res = res.replace(".", "。")

        // Restore protected numeric separators
        res = res.replace("\uE102", ",")
        res = res.replace("\uE103", ".")

        // Half-width ? and ! to full-width ？ and ！
        res = res.replace("?", "？")
        res = res.replace("!", "！")

        // 3. Remove whitespace between CJK characters (Hiragana, Katakana, Kanji)
        // e.g. "今日 は 良い 天気 です" -> "今日は良い天気です"
        res = res.replace(
            Regex("(?<=[\\u3040-\\u309F\\u30A0-\\u30FF\\u4E00-\\u9FFF])\\s+(?=[\\u3040-\\u309F\\u30A0-\\u30FF\\u4E00-\\u9FFF])"),
            ""
        )

        return res
    }

    private val SPOKEN_KANJI_BLOCKED_LEFT_ROLES = setOf(
        MorphPosRole.RENTAISHI,
        MorphPosRole.ADJ_BASE,
        MorphPosRole.ADJ_OTHER,
        MorphPosRole.VERB_BASE,
        MorphPosRole.PREFIX,
        MorphPosRole.NOUN_GENERAL
    )

    private val SPOKEN_KANJI_BLOCKED_RIGHT_ROLES = setOf(
        MorphPosRole.CASE_PARTICLE,
        MorphPosRole.BOUND_PARTICLE,
        MorphPosRole.AUX_VERB,
        MorphPosRole.NOUN_SUFFIX
    )

    private val SPOKEN_HIRA_BLOCKED_LEFT_ROLES = setOf(
        MorphPosRole.ADJ_OTHER,
        MorphPosRole.PREFIX,
        MorphPosRole.RENTAISHI
    )

    private fun isKanjiOrNumericChar(c: Char): Boolean {
        return c in '\u4E00'..'\u9FFF' ||
            c in '\u3400'..'\u4DBF' ||
            c in '0'..'9' ||
            c in '０'..'９' ||
            c in "一二三四五六七八九〇零十百千万億"
    }

    private fun shouldReplaceSpokenTenOrMaruToken(tokens: List<MorphToken>, idx: Int): Boolean {
        val tok = tokens[idx]
        val surface = tok.surface
        if (surface != "てん" && surface != "点" && surface != "まる" && surface != "丸") {
            return false
        }
        val prev = if (idx > 0) tokens[idx - 1] else null
        val next = if (idx + 1 < tokens.size) tokens[idx + 1] else null

        if (surface == "点" || surface == "丸") {
            if (prev != null) {
                val lastChar = prev.surface.lastOrNull()
                if (lastChar != null && isKanjiOrNumericChar(lastChar)) {
                    return false
                }
                if (prev.rightRole in SPOKEN_KANJI_BLOCKED_LEFT_ROLES) {
                    return false
                }
            }
            if (next != null) {
                val firstChar = next.surface.firstOrNull()
                if (firstChar != null && isKanjiOrNumericChar(firstChar)) {
                    return false
                }
                if (next.leftRole in SPOKEN_KANJI_BLOCKED_RIGHT_ROLES) {
                    return false
                }
            }
            return true
        }

        // Hiragana "てん" / "まる"
        if (prev != null) {
            if (prev.rightRole in SPOKEN_HIRA_BLOCKED_LEFT_ROLES) {
                return false
            }
            // Reject single-char bound/inflectional verb stems (e.g. き+まる, せ+まる)
            if (prev.rightRole == MorphPosRole.VERB_OTHER && prev.surface.length == 1 && prev.surface != "し") {
                return false
            }
        }
        return true
    }

    private fun convertSpokenPunctuationCommands(text: String): String {
        var res = text

        // Protect known false-positive words by masking
        val masks = mutableListOf<Pair<String, String>>()
        for ((idx, word) in PRESERVED_WORDS.withIndex()) {
            if (res.contains(word)) {
                val placeholder = "\uE100_${idx}_\uE101"
                masks.add(Pair(placeholder, word))
                res = res.replace(word, placeholder)
            }
        }

        // 1. Spoken newlines: "かいぎょう" / "改行"
        res = res.replace(Regex("\\s*(?:かいぎょう|改行)"), "\n")

        // 2. Spoken question mark: "はてな" / "ぎもんふ" / "疑問符"
        res = res.replace(Regex("\\s*(?:はてな|ぎもんふ|疑問符)"), "？")

        // 3. Spoken exclamation mark: "びっくりまーく" / "びっくりマーク" / "かんたんふ" / "感嘆符"
        res = res.replace(Regex("\\s*(?:びっくりまーく|びっくりマーク|かんたんふ|感嘆符)"), "！")

        // 4. Spoken period: "くてん" / "句点" (Run before "てん" to prevent "くてん" -> "く、")
        res = res.replace(Regex("\\s*(?:くてん|句点)"), "。")

        // 5. Spoken comma: "とうてん" / "読点"
        res = res.replace(Regex("\\s*(?:とうてん|読点)"), "、")

        // 6 & 7. Short ambiguous spoken commands ("てん"/"点" -> "、", "まる"/"丸" -> "。")
        // Disambiguate via Mozc morphological tokenization whenever any candidate exists
        if (res.contains("てん") || res.contains("点") || res.contains("まる") || res.contains("丸")) {
            val tokens = JapaneseMorphologicalAnalyzer.tokenize(res)
            if (tokens != null) {
                val sb = StringBuilder(res.length)
                for (i in tokens.indices) {
                    val tok = tokens[i]
                    if (shouldReplaceSpokenTenOrMaruToken(tokens, i)) {
                        // Trim whitespace immediately preceding the spoken punctuation command
                        while (sb.isNotEmpty() && sb[sb.length - 1].isWhitespace()) {
                            sb.setLength(sb.length - 1)
                        }
                        val punct = if (tok.surface == "てん" || tok.surface == "点") "、" else "。"
                        sb.append(punct)
                    } else {
                        sb.append(tok.surface)
                    }
                }
                res = sb.toString()
            } else {
                // Tier-1 fallback when morphological matrix is unavailable
                res = res.replace(
                    Regex("(?<![\\p{IsHan}0-9０-９一二三四五六七八九〇零])\\s*(?:てん|点)(?=$|\\s|[^\\p{IsHan}\\u3040-\\u309F])"),
                    "、"
                )
                res = res.replace(
                    Regex("(?<![\\p{IsHan}0-9０-９一二三四五六七八九〇零])\\s*(?:まる|丸)(?=$|\\s|[^\\p{IsHan}\\u3040-\\u309F])"),
                    "。"
                )
            }
        }

        // Restore masked preserved words
        for ((placeholder, word) in masks) {
            res = res.replace(placeholder, word)
        }

        return res
    }

    private fun applyCrossChunkRetroactiveLink(
        text: String,
        metadata: ProsodyBoundaryMetadata?
    ): Pair<String, Int> {
        if (metadata == null || metadata.precedingCommittedTail.isEmpty()) {
            return Pair(text, 0)
        }

        val tail = metadata.precedingCommittedTail.trimEnd()
        if (!tail.endsWith("。")) {
            return Pair(text, 0)
        }

        // Check if text begins with subordinate conjunctives or connective particles
        // Longest match first so "けれども" / "けれど" never truncate to "けど"
        val connectiveRegex = Regex("^(けれども|けれど|けど|が|ので|から|のに|し|ため)(?=[^ぁ-んァ-ン]|$)")
        val match = connectiveRegex.find(text)
        if (match != null) {
            val particle = match.groupValues[1]
            val tokens = JapaneseMorphologicalAnalyzer.tokenize(text)
            if (tokens != null && tokens.isNotEmpty()) {
                val firstTok = tokens[0]
                if (firstTok.surface != particle) {
                    return Pair(text, 0)
                }
                val validLeadingRole = when (particle) {
                    "ため" -> firstTok.leftRole == MorphPosRole.NOUN_NON_INDEP
                    "が", "から" -> firstTok.leftRole == MorphPosRole.CONJ_PARTICLE ||
                        firstTok.leftRole == MorphPosRole.CASE_PARTICLE
                    "けど", "けれど", "けれども" -> firstTok.leftRole == MorphPosRole.CONJ_PARTICLE ||
                        firstTok.leftRole == MorphPosRole.CONNECTIVE
                    else -> firstTok.leftRole == MorphPosRole.CONJ_PARTICLE
                }
                if (!validLeadingRole) {
                    return Pair(text, 0)
                }
            }
            val remainder = text.substring(particle.length).trimStart()
            val linkedText = if (remainder.startsWith("、") || remainder.startsWith("。")) {
                "$particle$remainder"
            } else {
                "$particle、$remainder"
            }
            return Pair(linkedText, 1)
        }

        return Pair(text, 0)
    }

    private fun insertSentenceEndingPeriods(
        text: String,
        metadata: ProsodyBoundaryMetadata? = null
    ): String {
        var res = text
        val isRisingPitch = metadata != null && metadata.terminalPitchSlopeSemitones >= 3.0f
        val terminalMark = if (isRisingPitch) "？" else "。"

        // Sentence-ending markers:
        // Group A: Copula and auxiliary verbs
        // e.g. "です", "でした", "でしょう", "ます", "ました", "ません", "である", "であった", "ください", "してください", "お願いします", "お願いいたします"
        // Avoid "ですから", "ですので", "ですが", "ですし", "ますます"
        // Must NOT already be followed by punctuation: (?![、。！？\n])
        val copulaPattern = Pattern.compile(
            "([でま]す|[でま]した|[でま]せん|ましょう|でしょう|である|であった|ください|してください|お願いします|お願いいたします)" +
            "(?![、。！？\n])(?=(?:しかし|そして|また|ただし|そのため|したがって|ですから|ですが|さらに|ちなみに|ところで|さて|まず|次に|最後に|実は|もちろん|明日|今日|昨日|私|僕|今|これから|今後|それでは|では|\\s|$))"
        )
        val m1 = copulaPattern.matcher(res)
        val sb1 = StringBuffer()
        while (m1.find()) {
            val matched = m1.group(1)
            m1.appendReplacement(sb1, java.util.regex.Matcher.quoteReplacement("$matched$terminalMark"))
        }
        m1.appendTail(sb1)
        res = sb1.toString()

        // Group B: Sentence-final particles
        val particlePattern = Pattern.compile(
            "([でま]す(?:ね|よ|よね)|[だ好楽]よ|[だ好]ね|ですよね|かな|なあ)" +
            "(?![、。！？\n])(?=(?:しかし|そして|また|ただし|そのため|したがって|ですから|ですが|さらに|ちなみに|ところで|さて|まず|次に|最後に|実は|もちろん|明日|今日|昨日|私|僕|今|これから|今後|それでは|では|\\s|$))"
        )
        val m2 = particlePattern.matcher(res)
        val sb2 = StringBuffer()
        while (m2.find()) {
            val matched = m2.group(1)
            m2.appendReplacement(sb2, java.util.regex.Matcher.quoteReplacement("$matched$terminalMark"))
        }
        m2.appendTail(sb2)
        res = sb2.toString()

        // Group C: Conversational greetings and closures
        val greetingPattern = Pattern.compile(
            "(お疲れ様でした|お疲れ様です|ありがとうございます|ありがとうございました|よろしくお願い[い致]します|宜しくお願いします|よろしくおねがいします|こんにちは|こんばんは|おはようございます|失礼します|失礼しました)" +
            "(?![、。！？\n])(?=(?:しかし|そして|また|ただし|そのため|したがって|ですから|ですが|さらに|ちなみに|ところで|さて|まず|次に|最後に|実は|もちろん|明日|今日|昨日|私|僕|今|これから|今後|それでは|では|\\s|$))"
        )
        val m3 = greetingPattern.matcher(res)
        val sb3 = StringBuffer()
        while (m3.find()) {
            val matched = m3.group(1)
            m3.appendReplacement(sb3, java.util.regex.Matcher.quoteReplacement("$matched$terminalMark"))
        }
        m3.appendTail(sb3)
        res = sb3.toString()

        // Group D: Rising intonation interrogation on expressive phrases (e.g. 本当, 大丈夫)
        if (isRisingPitch) {
            val expressivePattern = Pattern.compile(
                "(^|[\\p{IsHan}\\u3040-\\u309F\\u30A0-\\u30FF\\s])(本当|大丈夫|平気|いい)(?![、。！？\n])(?=(?:\\s|$))"
            )
            val mExp = expressivePattern.matcher(res)
            val sbExp = StringBuffer()
            while (mExp.find()) {
                val prefix = mExp.group(1) ?: ""
                val matched = mExp.group(2) ?: ""
                mExp.appendReplacement(sbExp, java.util.regex.Matcher.quoteReplacement("$prefix$matched？"))
            }
            mExp.appendTail(sbExp)
            res = sbExp.toString()
        }

        // Group E: Noun endings with full pauses (体言止め + >=500ms silence)
        if (metadata != null && metadata.trailingPauseMs >= 500L) {
            val nounPattern = Pattern.compile(
                "(^|[\\p{IsHan}\\u3040-\\u309F\\u30A0-\\u30FF\\s])(以上|予定|報告|完了|終了|方針|対策|こと)(?![、。！？\n])(?=(?:\\s|$))"
            )
            val mNoun = nounPattern.matcher(res)
            val sbNoun = StringBuffer()
            while (mNoun.find()) {
                val prefix = mNoun.group(1) ?: ""
                val matched = mNoun.group(2) ?: ""
                mNoun.appendReplacement(sbNoun, java.util.regex.Matcher.quoteReplacement("$prefix$matched。"))
            }
            mNoun.appendTail(sbNoun)
            res = sbNoun.toString()
        }

        return res
    }

    private val CLAUSE_START_CONNECTIVES = setOf(
        "しかし", "しかしながら", "そして", "また", "ただし", "そのため", "したがって",
        "ですから", "ですが", "ですので", "さらに", "ちなみに", "ところで", "さて",
        "まず", "次に", "最後に", "実は", "もちろん", "幸い", "あいにく", "例えば",
        "はい", "いいえ", "ええ"
    )

    private val TWO_TOKEN_CONNECTIVES = setOf(
        "そのため", "ですから", "ですが", "ですので", "ところで", "最後に", "次に", "実は"
    )

    private val CONJ_TRIGGER_SURFACES = setOf(
        "ので", "から", "けど", "けれど", "けれども", "のに"
    )

    private val CONJ_TRIGGER_RIDS = setOf(
        JapaneseMorphologicalAnalyzer.POS_CONJ_NODE,
        JapaneseMorphologicalAnalyzer.POS_CONJ_KARA,
        JapaneseMorphologicalAnalyzer.POS_CONJ_KEDO,
        JapaneseMorphologicalAnalyzer.POS_CONJ_KEREDO,
        JapaneseMorphologicalAnalyzer.POS_CONJ_KEREDOMO,
        JapaneseMorphologicalAnalyzer.POS_CONJ_NONI
    )

    private val COND_TRIGGER_RIDS = setOf(
        JapaneseMorphologicalAnalyzer.POS_AUX_TARA,
        JapaneseMorphologicalAnalyzer.POS_AUX_DARA,
        JapaneseMorphologicalAnalyzer.POS_AUX_NARA
    )

    private val PREDICATE_OR_AUX_LEFT_ROLES = setOf(
        MorphPosRole.VERB_BASE,
        MorphPosRole.VERB_OTHER,
        MorphPosRole.ADJ_BASE,
        MorphPosRole.ADJ_OTHER,
        MorphPosRole.AUX_VERB
    )

    private val BOUND_RIGHT_ROLES = setOf(
        MorphPosRole.CONJ_PARTICLE,
        MorphPosRole.CASE_PARTICLE,
        MorphPosRole.BOUND_PARTICLE,
        MorphPosRole.OTHER_PARTICLE,
        MorphPosRole.AUX_VERB,
        MorphPosRole.AUX_TARA,
        MorphPosRole.AUX_NARA,
        MorphPosRole.SYMBOL
    )

    private val ALWAYS_BOUND_FINAL_PARTICLES = setOf(
        "なあ", "なぁ", "ねえ", "ねぇ", "よね", "かな", "かしら"
    )

    private val TIGHT_MODAL_COMPLEMENTS = setOf(
        "いい", "よい", "良い", "どう", "どうしよ", "どうしよう", "どうする", "どうなる",
        "だめ", "ダメ", "ともかく", "まだしも", "みたい", "らしい"
    )

    private val SARANI_IDIOMS = setOf("言え", "いえ", "言う", "いう")

    private val PURPOSE_NONI_EXEMPT_VERBS = setOf("いる", "ある", "できる", "おる")

    private fun isBoundOrSymbolRightToken(tokens: List<MorphToken>, nextIdx: Int): Boolean {
        if (nextIdx >= tokens.size) return true
        val next = tokens[nextIdx]
        val firstChar = next.surface.firstOrNull() ?: return true
        if (firstChar in "、。！？\n」』）】)〜～…・,.") return true
        if (next.leftRole in BOUND_RIGHT_ROLES) return true
        if (next.leftRole == MorphPosRole.FINAL_PARTICLE) {
            if (next.surface in ALWAYS_BOUND_FINAL_PARTICLES) return true
            if (nextIdx + 1 >= tokens.size) return true
            val after = tokens[nextIdx + 1]
            val afterChar = after.surface.firstOrNull()
            if (afterChar != null && afterChar in "、。！？\n」』）】)〜～…・,.") return true
            if (after.leftRole == MorphPosRole.FINAL_PARTICLE ||
                after.leftRole == MorphPosRole.CASE_PARTICLE ||
                after.leftRole == MorphPosRole.BOUND_PARTICLE ||
                after.leftRole == MorphPosRole.SYMBOL
            ) {
                return true
            }
        }
        return false
    }

    private fun isValidPastAdversativePrefix(prev: MorphToken): Boolean {
        return prev.rid == JapaneseMorphologicalAnalyzer.POS_AUX_TA_PAST_BASE ||
            prev.rightRole == MorphPosRole.ADJ_BASE ||
            prev.surface.endsWith("た") ||
            prev.surface.endsWith("だ") ||
            prev.surface == "な"
    }

    private fun insertClauseCommas(
        text: String,
        metadata: ProsodyBoundaryMetadata? = null
    ): String {
        val tokens = JapaneseMorphologicalAnalyzer.tokenize(text)
            ?: return insertClauseCommasFallback(text, metadata)

        val hasPauseHint = metadata != null && metadata.trailingPauseMs >= 250L
        val insertPositions = ArrayList<Int>()
        var lastBoundaryPos = 0
        var lastCommaPos = -1

        var idx = 0
        while (idx < tokens.size) {
            val tok = tokens[idx]
            if (tok.surface == "、") {
                lastCommaPos = tok.start
                idx++
                continue
            }
            if (tok.surface == "。" || tok.surface == "！" || tok.surface == "？" || tok.surface == "\n") {
                lastBoundaryPos = tok.end
                lastCommaPos = -1
                idx++
                continue
            }

            val atClauseStart = idx == 0 || tokens[idx - 1].surface in setOf("。", "！", "？", "\n")

            var category = JapanesePunctuationDecisionModel.CommaBoundaryCategory.NON_BOUNDARY
            var boundaryEndOffset = tok.end
            var nextIdx = idx + 1
            var precedingPredicateValid = true
            var nextTokenIsTightModalComplement = false
            var isPurposeNominalizerNoni = false
            var advanceSteps = 1

            // 1. Clause/sentence-initial connectives (1-token or 2-token compound)
            if (atClauseStart) {
                val twoTokSurface = if (idx + 1 < tokens.size) tok.surface + tokens[idx + 1].surface else null
                if (twoTokSurface != null && twoTokSurface in TWO_TOKEN_CONNECTIVES && idx + 2 < tokens.size) {
                    category = JapanesePunctuationDecisionModel.CommaBoundaryCategory.SENTENCE_INITIAL_CONNECTIVE
                    boundaryEndOffset = tokens[idx + 1].end
                    nextIdx = idx + 2
                    advanceSteps = 2
                } else if (tok.surface in CLAUSE_START_CONNECTIVES && idx + 1 < tokens.size) {
                    category = JapanesePunctuationDecisionModel.CommaBoundaryCategory.SENTENCE_INITIAL_CONNECTIVE
                    boundaryEndOffset = tok.end
                    nextIdx = idx + 1
                }
            }

            // 2. Subordinate conjunctive particles (ので, から, けど, けれど, けれども, のに)
            if (category == JapanesePunctuationDecisionModel.CommaBoundaryCategory.NON_BOUNDARY &&
                idx + 1 < tokens.size &&
                tok.rid in CONJ_TRIGGER_RIDS &&
                CONJ_TRIGGER_SURFACES.any { tok.surface.endsWith(it) }
            ) {
                category = JapanesePunctuationDecisionModel.CommaBoundaryCategory.SUBORDINATE_CONJUNCTIVE
                boundaryEndOffset = tok.end
                nextIdx = idx + 1
                if (tok.rid == JapaneseMorphologicalAnalyzer.POS_CONJ_KARA && tok.surface == "から") {
                    precedingPredicateValid = idx > 0 && tokens[idx - 1].rightRole in PREDICATE_OR_AUX_LEFT_ROLES
                }
                if (tok.rid == JapaneseMorphologicalAnalyzer.POS_CONJ_NONI && idx > 0) {
                    val prevTok = tokens[idx - 1]
                    isPurposeNominalizerNoni = prevTok.rightRole == MorphPosRole.VERB_BASE &&
                        prevTok.surface !in PURPOSE_NONI_EXEMPT_VERBS
                }
            }

            // 2b. Split adversative "の (2080) + に (372)" after past/adj/copula (excluding "もの" 2090)
            if (category == JapanesePunctuationDecisionModel.CommaBoundaryCategory.NON_BOUNDARY &&
                idx > 0 &&
                idx + 2 < tokens.size &&
                tok.rid == JapaneseMorphologicalAnalyzer.POS_NOUN_NON_INDEP_NO &&
                tok.surface == "の" &&
                tokens[idx + 1].lid == JapaneseMorphologicalAnalyzer.POS_CASE_NI &&
                tokens[idx + 1].surface == "に"
            ) {
                val prevTok = tokens[idx - 1]
                if (isValidPastAdversativePrefix(prevTok)) {
                    category = JapanesePunctuationDecisionModel.CommaBoundaryCategory.SUBORDINATE_CONJUNCTIVE
                    boundaryEndOffset = tokens[idx + 1].end
                    nextIdx = idx + 2
                    isPurposeNominalizerNoni = prevTok.rightRole == MorphPosRole.VERB_BASE &&
                        prevTok.surface !in PURPOSE_NONI_EXEMPT_VERBS
                    advanceSteps = 2
                }
            }

            // 3. Conditional auxiliaries (たら / だら / なら)
            if (category == JapanesePunctuationDecisionModel.CommaBoundaryCategory.NON_BOUNDARY &&
                idx + 1 < tokens.size &&
                tok.rid in COND_TRIGGER_RIDS &&
                (tok.surface.endsWith("たら") || tok.surface.endsWith("だら") || tok.surface.endsWith("なら"))
            ) {
                category = JapanesePunctuationDecisionModel.CommaBoundaryCategory.CONDITIONAL_AUXILIARY
                boundaryEndOffset = tok.end
                nextIdx = idx + 1
                val nextTok = tokens[nextIdx]
                nextTokenIsTightModalComplement = nextTok.surface in TIGHT_MODAL_COMPLEMENTS ||
                    ((tok.rid == JapaneseMorphologicalAnalyzer.POS_AUX_TARA ||
                        tok.rid == JapaneseMorphologicalAnalyzer.POS_AUX_DARA) && nextTok.surface == "かし")
            }

            if (category != JapanesePunctuationDecisionModel.CommaBoundaryCategory.NON_BOUNDARY) {
                val isSaraniIdiom = category == JapanesePunctuationDecisionModel.CommaBoundaryCategory.SENTENCE_INITIAL_CONNECTIVE &&
                    tok.surface == "さらに" &&
                    nextIdx < tokens.size &&
                    tokens[nextIdx].surface in SARANI_IDIOMS
                val nextBound = isSaraniIdiom || isBoundOrSymbolRightToken(tokens, nextIdx)
                val lastBoundaryOrComma = maxOf(lastBoundaryPos, lastCommaPos)
                val leftSegmentLength = boundaryEndOffset - lastBoundaryOrComma
                val distanceSinceLastComma = if (lastCommaPos >= 0) {
                    boundaryEndOffset - lastCommaPos
                } else {
                    Int.MAX_VALUE
                }

                val decision = JapanesePunctuationDecisionModel.evaluateCommaBoundary(
                    JapanesePunctuationDecisionModel.CommaBoundaryInput(
                        category = category,
                        precedingPredicateValid = precedingPredicateValid,
                        nextTokenIsBoundOrSymbol = nextBound,
                        nextTokenIsTightModalComplement = nextTokenIsTightModalComplement,
                        isPurposeNominalizerNoni = isPurposeNominalizerNoni,
                        leftSegmentLength = leftSegmentLength,
                        distanceSinceLastComma = distanceSinceLastComma,
                        hasPauseHint = hasPauseHint,
                        isLongSpanSegment = false
                    )
                )
                if (decision.result.shouldInsertComma) {
                    insertPositions.add(boundaryEndOffset)
                    lastCommaPos = boundaryEndOffset
                }
            }

            idx += advanceSteps
        }

        var res = if (insertPositions.isEmpty()) {
            text
        } else {
            val sb = StringBuilder(text.length + insertPositions.size)
            var prevOff = 0
            for (pos in insertPositions) {
                if (pos > prevOff && pos <= text.length) {
                    sb.append(text, prevOff, pos)
                    sb.append('、')
                    prevOff = pos
                }
            }
            if (prevOff < text.length) {
                sb.append(text, prevOff, text.length)
            }
            sb.toString()
        }

        // 4. Long-Span Breathing Comma (>=18 characters without punctuation)
        res = insertLongSpanBreathingCommas(res)
        return res
    }

    /**
     * Inflectional Tier-1 fallback used only if Mozc transition matrix / lexicon cannot be loaded.
     */
    private fun insertClauseCommasFallback(
        text: String,
        metadata: ProsodyBoundaryMetadata? = null
    ): String {
        var res = text

        // 1. Connective words at clause or sentence start (block bound suffixes like または/まずは/しかしながら/そのために)
        val connectivesPattern = Pattern.compile(
            "(^|[。！？\n\\s])(しかしながら|しかし|そして|また|ただし|そのため|したがって|ですから|ですが|ですので|さらに|ちなみに|ところで|さて|まず|次に|最後に|実は|もちろん|幸い|あいにく|例えば|はい|いいえ|ええ)(?![はもにをのへがでと、。！？\n\\s]|ながら|です|だ|な|い|り)"
        )
        val m1 = connectivesPattern.matcher(res)
        val sb1 = StringBuffer()
        while (m1.find()) {
            val prefix = m1.group(1)
            val word = m1.group(2)
            m1.appendReplacement(sb1, java.util.regex.Matcher.quoteReplacement("$prefix$word、"))
        }
        m1.appendTail(sb1)
        res = sb1.toString()

        // 2. Subordinate clause conjunctive particles with inflectional left & bound right guards
        // Match longest particles first (けれども before けれど before けど)
        val clausePattern = Pattern.compile(
            "(?<=[\\u3040-\\u309F])(けれども|けれど|けど|ので|から|のに|たら|なら)(?=[^、。！？\n])"
        )
        val m2 = clausePattern.matcher(res)
        val sb2 = StringBuffer()
        var lastCommaPos = -1
        val hasPause = metadata != null && metadata.trailingPauseMs >= 250L
        val rentaikeiEnds = "うくぐすつぬぶむるいただな"
        val shushikeiEnds = "うくぐすつぬぶむるいただ"
        val renyokeiTaraEnds = "っいきぎしじちぢにひびぴみりえけげせぜてでねへべぺめれ"
        val boundRightPrefixes = listOf(
            "は", "も", "の", "に", "を", "が", "で", "へ", "と", "か",
            "こそ", "まで", "だけ", "しか", "だって", "でも", "って",
            "です", "でした", "だ", "ね", "よ", "な", "さ", "わ",
            "ない", "なく", "なかっ", "ず", "ぬ", "ん", "れ", "せ",
            "いい", "よい", "良い", "どう", "だめ", "ダメ", "かし"
        )

        while (m2.find()) {
            val particle = m2.group(1) ?: ""
            val start = m2.start()
            val end = m2.end()
            val leftChar = if (start > 0) res[start - 1] else '\u0000'
            val leftContext = res.substring(0, start)
            val rightContext = res.substring(end)

            val validLeft = when (particle) {
                "ので", "のに" -> leftChar != 'で' && (
                    leftChar in rentaikeiEnds || leftContext.endsWith("ません")
                    ) && (particle != "のに" || leftChar !in "うくぐすつぬぶむ")
                "たら" -> leftChar != 'に' && leftChar in renyokeiTaraEnds
                else -> leftChar in shushikeiEnds || leftContext.endsWith("ません")
            }
            val rightBound = boundRightPrefixes.any { rightContext.startsWith(it) } ||
                (particle == "ので" && (rightContext.startsWith("す") || rightContext.startsWith("した") || rightContext.startsWith("しょう")))
            val lastPunct = maxOf(
                leftContext.lastIndexOf('、'),
                leftContext.lastIndexOf('。'),
                leftContext.lastIndexOf('！'),
                leftContext.lastIndexOf('？'),
                leftContext.lastIndexOf('\n')
            )
            val leftSegLen = end - (lastPunct + 1)
            val tooClose = lastCommaPos >= 0 && (end - lastCommaPos) < 5

            if (validLeft && !rightBound && leftSegLen >= 4 && (!tooClose || hasPause)) {
                m2.appendReplacement(sb2, java.util.regex.Matcher.quoteReplacement("$particle、"))
                lastCommaPos = end
            } else {
                m2.appendReplacement(sb2, java.util.regex.Matcher.quoteReplacement(particle))
            }
        }
        m2.appendTail(sb2)
        res = sb2.toString()

        // 3. Long-Span Breathing Comma (>=18 characters without punctuation)
        res = insertLongSpanBreathingCommas(res)
        return res
    }

    private fun insertLongSpanBreathingCommas(text: String): String {
        val topicMarkers = listOf("については", "に関しては", "に対しては", "においては")
        val threshold = JapanesePunctuationDecisionModel.LONG_SPAN_BREATHING_THRESHOLD_CHARS
        val sb = StringBuilder(text.length + 4)
        var segStart = 0
        val n = text.length

        while (segStart <= n) {
            var segEnd = segStart
            while (segEnd < n && text[segEnd] !in "、。！？\n") {
                segEnd++
            }
            val segment = text.substring(segStart, segEnd)
            var insertedInSeg = false
            if (segment.length >= threshold) {
                for (marker in topicMarkers) {
                    val localIdx = segment.indexOf(marker)
                    val afterOffset = localIdx + marker.length
                    if (localIdx >= 0 && afterOffset < segment.length) {
                        val rightRest = segment.substring(afterOffset)
                        val rightBound = rightRest.startsWith("ない") ||
                            rightRest.startsWith("なく") ||
                            rightRest.startsWith("ず")
                        val decision = JapanesePunctuationDecisionModel.evaluateCommaBoundary(
                            JapanesePunctuationDecisionModel.CommaBoundaryInput(
                                category = JapanesePunctuationDecisionModel.CommaBoundaryCategory.LONG_SPAN_TOPIC_MARKER,
                                precedingPredicateValid = true,
                                nextTokenIsBoundOrSymbol = rightBound,
                                nextTokenIsTightModalComplement = false,
                                isPurposeNominalizerNoni = false,
                                leftSegmentLength = afterOffset,
                                distanceSinceLastComma = Int.MAX_VALUE,
                                hasPauseHint = false,
                                isLongSpanSegment = true
                            )
                        )
                        if (decision.result.shouldInsertComma) {
                            sb.append(segment, 0, afterOffset)
                            sb.append('、')
                            sb.append(segment, afterOffset, segment.length)
                            insertedInSeg = true
                            break
                        }
                    }
                }
            }
            if (!insertedInSeg) {
                sb.append(segment)
            }
            if (segEnd < n) {
                sb.append(text[segEnd])
                segStart = segEnd + 1
            } else {
                break
            }
        }
        return sb.toString()
    }

    private fun cleanupPunctuation(text: String): String {
        var res = text
        // Deduplicate repeated punctuation marks
        res = res.replace(Regex("、+"), "、")
        res = res.replace(Regex("。+"), "。")
        res = res.replace(Regex("、。"), "。")
        res = res.replace(Regex("。、"), "。")
        res = res.replace(Regex("？。"), "？")
        res = res.replace(Regex("！。"), "！")
        res = res.replace(Regex("、\n"), "\n")
        res = res.replace(Regex("。\n+"), "。\n")
        res = res.replace(Regex("\n+"), "\n")
        // Remove whitespace before and after Japanese punctuation marks and newlines
        res = res.replace(Regex("\\s+([、。！？\n])"), "$1")
        res = res.replace(Regex("([、。！？\n])\\s+"), "$1")
        return res
    }
}
