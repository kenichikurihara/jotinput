package com.example.myasr.context.kanakanji.domain

object JapaneseKanaUtils {

    enum class FlickDirection {
        CENTER,
        LEFT,
        UP,
        RIGHT,
        DOWN
    }

    enum class KeyboardMode {
        KANA,
        QWERTY,
        QWERTY_SYMBOLS,
        NUMBER;

        // Backward-compatibility alias for existing references
        companion object {
            val ALPHABET = QWERTY
        }
    }

    /**
     * Converts Katakana characters in the string to Hiragana.
     * Leaves other characters (such as chōonpu 'ー') untouched.
     */
    fun katakanaToHiragana(text: String): String {
        return text.map { ch ->
            if (ch in '\u30A1'..'\u30F6') (ch - 0x60) else ch
        }.joinToString("")
    }

    /**
     * Converts Hiragana characters in the string to Katakana.
     * Leaves other characters untouched.
     */
    fun hiraganaToKatakana(text: String): String {
        return text.map { ch ->
            if (ch in '\u3041'..'\u3096') (ch + 0x60) else ch
        }.joinToString("")
    }

    /**
     * Checks if the given reading is composed of valid Japanese Kana (Hiragana, Katakana, chōonpu 'ー').
     */
    fun isValidKana(text: String): Boolean {
        if (text.isBlank()) return false
        val trimmed = text.trim()
        return trimmed.all { ch ->
            (ch in '\u3041'..'\u3096') || // Hiragana
            (ch in '\u30A1'..'\u30F6') || // Katakana
            ch == 'ー' || ch == '・' || ch == ' ' || ch == '　'
        }
    }

    /**
     * Checks if the given text consists entirely of Hiragana characters (including chōonpu 'ー').
     * Such candidates do not need to be displayed or ranked in IME candidate lists since
     * pressing the commit/enter button directly commits the un-converted Hiragana composing text.
     */
    fun isAllHiragana(text: String): Boolean {
        if (text.isBlank()) return false
        val trimmed = text.trim()
        return trimmed.all { ch ->
            (ch in '\u3041'..'\u309F') || ch == 'ー'
        }
    }

    /**
     * Standard Japanese case particles and functional connection particles.
     * When entered as 1-character composing text, these are legitimate grammatical words
     * and must be preserved in candidate suggestions rather than discarded as redundant composing hiragana.
     */
    val COMMON_CASE_PARTICLES: Set<String> = setOf(
        "は", "が", "を", "に", "で", "の", "と", "も", "へ", "から", "まで", "より", "ので"
    )

    fun isCommonParticle(text: String): Boolean {
        return COMMON_CASE_PARTICLES.contains(text.trim())
    }

    /**
     * Extracts the trailing particle or word from contextPrefix to use as a prediction trigger.
     * For example:
     * - "資料を" -> "を"
     * - "会議に" -> "に"
     * - "準備が" -> "が"
     * - "よろしく" -> "よろしく"
     * - "お疲れ様です。" -> "" (punctuation ends sentence context)
     */
    fun extractLastWordOrParticle(contextPrefix: String): String {
        if (contextPrefix.isBlank()) return ""
        val trimmed = contextPrefix.trimEnd()
        if (trimmed.isEmpty()) return ""

        val lastChar = trimmed.last()
        if (lastChar in listOf('。', '、', '！', '？', '!', '?', '\n', '.', ',')) {
            return ""
        }

        // 1. Check if trailing 2 characters match a known case particle
        if (trimmed.length >= 2) {
            val twoCharParticle = trimmed.takeLast(2)
            if (twoCharParticle in listOf("ので", "から", "まで", "より")) {
                return twoCharParticle
            }
        }
        val oneChar = lastChar.toString()
        if (isCommonParticle(oneChar)) {
            return oneChar
        }

        // 2. Otherwise extract trailing chunk of Japanese word (up to 8 chars)
        val sb = StringBuilder()
        for (i in trimmed.length - 1 downTo 0) {
            val ch = trimmed[i]
            if (ch.isWhitespace() || ch in listOf('。', '、', '！', '？', '!', '?', '\n', '.', ',')) {
                break
            }
            sb.append(ch)
            if (sb.length >= 8) break
        }
        return sb.reverse().toString()
    }

    /**
     * Returns true if contextPrefix ends directly with a predictable word or particle
     * (i.e., non-empty, does not end with whitespace, newline, or punctuation, and
     * [extractLastWordOrParticle] extracts a non-empty trigger).
     */
    fun hasTrailingPredictablePhrase(contextPrefix: String): Boolean {
        if (contextPrefix.isEmpty()) return false
        val lastChar = contextPrefix.last()
        if (lastChar.isWhitespace() || lastChar == '\u3000') return false
        if (lastChar in listOf('。', '、', '！', '？', '!', '?', '\n', '.', ',')) return false
        return extractLastWordOrParticle(contextPrefix).isNotEmpty()
    }

    /**
     * Particle-bridged trailing context anchor for 2nd-order Skip-Bigram next-phrase prediction.
     */
    data class TrailingContextAnchor(
        val lastToken: String,
        val contentWord: String?,
        val skipBigramKey: String?
    )

    /**
     * Extracts both the immediate trailing token and, when that token is a case/topic particle,
     * the preceding content word so `NextPhrasePredictor` can bridge across particles
     * (e.g. "作業を" -> lastToken="を", contentWord="作業", skipBigramKey="作業|を").
     */
    fun extractTrailingContentAndParticle(contextPrefix: String): TrailingContextAnchor {
        if (contextPrefix.isBlank()) return TrailingContextAnchor("", null, null)
        val trimmed = contextPrefix.trimEnd()
        if (trimmed.isEmpty()) return TrailingContextAnchor("", null, null)

        val lastToken = extractLastWordOrParticle(trimmed)
        if (lastToken.isEmpty()) return TrailingContextAnchor("", null, null)

        if (isCommonParticle(lastToken) && trimmed.length > lastToken.length) {
            val beforeParticle = trimmed.dropLast(lastToken.length).trimEnd()
            val contentWord = extractLastWordOrParticle(beforeParticle)
            if (contentWord.isNotEmpty() && !isCommonParticle(contentWord)) {
                return TrailingContextAnchor(
                    lastToken = lastToken,
                    contentWord = contentWord,
                    skipBigramKey = "$contentWord|$lastToken"
                )
            }
        }
        return TrailingContextAnchor(lastToken, null, null)
    }

    /**
     * Normalizes a user-inputted reading into canonical Hiragana.
     */
    fun normalizeReading(text: String): String {
        val trimmed = text.trim()
        return katakanaToHiragana(trimmed)
    }

    private val HIRAGANA_VOICING_EXPANSION_MAP: Map<Char, List<Char>> = mapOf(
        'か' to listOf('か', 'が'),
        'き' to listOf('き', 'ぎ'),
        'く' to listOf('く', 'ぐ'),
        'け' to listOf('け', 'げ'),
        'こ' to listOf('こ', 'ご'),

        'さ' to listOf('さ', 'ざ'),
        'し' to listOf('し', 'じ'),
        'す' to listOf('す', 'ず'),
        'せ' to listOf('せ', 'ぜ'),
        'そ' to listOf('そ', 'ぞ'),

        'た' to listOf('た', 'だ'),
        'ち' to listOf('ち', 'ぢ'),
        'つ' to listOf('つ', 'づ'),
        'て' to listOf('て', 'で'),
        'と' to listOf('と', 'ど'),

        'は' to listOf('は', 'ば', 'ぱ'),
        'ひ' to listOf('ひ', 'び', 'ぴ'),
        'ふ' to listOf('ふ', 'ぶ', 'ぷ'),
        'へ' to listOf('へ', 'べ', 'ぺ'),
        'ほ' to listOf('ほ', 'ぼ', 'ぽ'),

        'う' to listOf('う', 'ゔ')
    )

    private val HIRAGANA_SMALL_KANA_EXPANSION_MAP: Map<Char, List<Char>> = mapOf(
        'や' to listOf('や', 'ゃ'),
        'ゆ' to listOf('ゆ', 'ゅ'),
        'よ' to listOf('よ', 'ょ'),
        'つ' to listOf('つ', 'っ'),
        'わ' to listOf('わ', 'ゎ'),
        'あ' to listOf('あ', 'ぁ'),
        'い' to listOf('い', 'ぃ'),
        'う' to listOf('う', 'ぅ'),
        'え' to listOf('え', 'ぇ'),
        'お' to listOf('お', 'ぉ')
    )

    /**
     * Expands an unvoiced Hiragana character to its voiced (濁音) and semi-voiced (半濁音) variants.
     * If the character is already voiced, semi-voiced, or does not support voicing, returns a singleton list containing the character itself.
     */
    fun getVoicingExpansions(char: Char): List<Char> {
        return HIRAGANA_VOICING_EXPANSION_MAP[char] ?: listOf(char)
    }

    /**
     * Expands a Hiragana character to all phonetically modified variants:
     * 1. Voiced (濁音) and semi-voiced (半濁音) variants (e.g. 'か' -> ['か', 'が'], 'は' -> ['は', 'ば', 'ぱ']).
     * 2. Small-kana / Youon / Sokuon variants (e.g. 'よ' -> ['よ', 'ょ'], 'つ' -> ['つ', 'づ', 'っ']).
     * If the character does not support modifier expansion, returns a singleton list containing the character itself.
     */
    fun getPhoneticModifierExpansions(char: Char): List<Char> {
        val voicing = HIRAGANA_VOICING_EXPANSION_MAP[char]
        val small = HIRAGANA_SMALL_KANA_EXPANSION_MAP[char]
        if (voicing == null && small == null) return listOf(char)
        val result = LinkedHashSet<Char>()
        result.add(char)
        voicing?.let { result.addAll(it) }
        small?.let { result.addAll(it) }
        return result.toList()
    }

    /**
     * Flick typing error expansions:
     * 1. Incomplete flick (falling back to Center "a" row, e.g. 'さ' when intending 'し', 'す', 'せ', 'そ')
     * 2. Key-adjacent taps (neighboring 12-key buttons, e.g. 'さ' <-> 'か', 'は')
     */
    data class FlickExpansion(val char: Char, val costPenalty: Int)

    private val FLICK_TYPO_EXPANSION_MAP: Map<Char, List<FlickExpansion>> = buildFlickTypoExpansionMap()

    private fun buildFlickTypoExpansionMap(): Map<Char, List<FlickExpansion>> {
        val acc = LinkedHashMap<Char, LinkedHashMap<Char, Int>>()

        fun add(from: Char, to: Char, cost: Int) {
            if (from == to) return
            val map = acc.getOrPut(from) { LinkedHashMap() }
            val existing = map[to]
            if (existing == null || cost < existing) {
                map[to] = cost
            }
        }

        // Standard 5-direction keys: [center(a), left(i), up(u), right(e), down(o)]
        // 90° adjacent directions on the cross: left(1)<->up(2)/down(4), right(3)<->up(2)/down(4).
        val fiveDirRows = listOf(
            // Unvoiced rows
            charArrayOf('あ', 'い', 'う', 'え', 'お'),
            charArrayOf('か', 'き', 'く', 'け', 'こ'),
            charArrayOf('さ', 'し', 'す', 'せ', 'そ'),
            charArrayOf('た', 'ち', 'つ', 'て', 'と'),
            charArrayOf('な', 'に', 'ぬ', 'ね', 'の'),
            charArrayOf('は', 'ひ', 'ふ', 'へ', 'ほ'),
            charArrayOf('ま', 'み', 'む', 'め', 'も'),
            charArrayOf('ら', 'り', 'る', 'れ', 'ろ'),
            // Voiced rows (dakuten)
            charArrayOf('が', 'ぎ', 'ぐ', 'げ', 'ご'),
            charArrayOf('ざ', 'じ', 'ず', 'ぜ', 'ぞ'),
            charArrayOf('だ', 'ぢ', 'づ', 'で', 'ど'),
            charArrayOf('ば', 'び', 'ぶ', 'べ', 'ぼ'),
            // Semi-voiced row (handakuten)
            charArrayOf('ぱ', 'ぴ', 'ぷ', 'ぺ', 'ぽ')
        )

        for (row in fiveDirRows) {
            val center = row[0]
            for (d in 1..4) {
                add(center, row[d], 2200)
                add(row[d], center, 2200)
            }
            // Same-key 90-degree adjacent flick directions
            add(row[1], row[2], 2600); add(row[1], row[4], 2600) // left <-> up, down
            add(row[2], row[1], 2600); add(row[2], row[3], 2600) // up <-> left, right
            add(row[3], row[2], 2600); add(row[3], row[4], 2600) // right <-> up, down
            add(row[4], row[1], 2600); add(row[4], row[3], 2600) // down <-> left, right
        }

        // や column (Key 7: center 'や', up 'ゆ', down 'よ') and わ column (Key 10)
        add('や', 'ゆ', 2200); add('や', 'よ', 2200)
        add('ゆ', 'や', 2200); add('よ', 'や', 2200)
        add('わ', 'を', 2200); add('わ', 'ん', 2200); add('わ', 'ー', 2200)

        // Adjacent 12-key center neighbors (directed as defined by 12-key grid adjacency)
        val centerNeighbors = mapOf(
            'あ' to charArrayOf('か', 'た'),
            'か' to charArrayOf('あ', 'さ', 'な'),
            'さ' to charArrayOf('か', 'は'),
            'た' to charArrayOf('あ', 'な', 'ま'),
            'な' to charArrayOf('か', 'た', 'は', 'や'),
            'は' to charArrayOf('さ', 'な', 'ら'),
            'ま' to charArrayOf('た', 'や'),
            'や' to charArrayOf('な', 'ま', 'ら'),
            'ら' to charArrayOf('は', 'や')
        )
        for ((from, tos) in centerNeighbors) {
            for (to in tos) add(from, to, 3200)
        }

        // Adjacent 12-key directional neighbors across matching flick directions:
        // か<->さ (Key 1 <-> Key 2) and voiced が<->ざ (Key 1 <-> Key 2), ざ<->ば (Key 2 <-> Key 5)
        val parallelKeyPairs = listOf(
            charArrayOf('か', 'き', 'く', 'け', 'こ') to charArrayOf('さ', 'し', 'す', 'せ', 'そ'),
            charArrayOf('が', 'ぎ', 'ぐ', 'げ', 'ご') to charArrayOf('ざ', 'じ', 'ず', 'ぜ', 'ぞ'),
            charArrayOf('ざ', 'じ', 'ず', 'ぜ', 'ぞ') to charArrayOf('ば', 'び', 'ぶ', 'べ', 'ぼ')
        )
        for ((rowA, rowB) in parallelKeyPairs) {
            for (d in 0..4) {
                add(rowA[d], rowB[d], 3200)
                add(rowB[d], rowA[d], 3200)
            }
        }

        return acc.mapValues { (_, targets) ->
            targets.entries
                .sortedBy { it.value }
                .map { FlickExpansion(it.key, it.value) }
        }
    }

    fun getFlickTypoExpansions(char: Char): List<FlickExpansion> {
        return FLICK_TYPO_EXPANSION_MAP[char] ?: emptyList()
    }

    private val DAKUTEN_SMALL_MAP = mapOf(
        // Hiragana
        'か' to 'が', 'が' to 'か',
        'き' to 'ぎ', 'ぎ' to 'き',
        'く' to 'ぐ', 'ぐ' to 'く',
        'け' to 'げ', 'げ' to 'け',
        'こ' to 'ご', 'ご' to 'こ',

        'さ' to 'ざ', 'ざ' to 'さ',
        'し' to 'じ', 'じ' to 'し',
        'す' to 'ず', 'ず' to 'す',
        'せ' to 'ぜ', 'ぜ' to 'せ',
        'そ' to 'ぞ', 'ぞ' to 'そ',

        'た' to 'だ', 'だ' to 'た',
        'ち' to 'ぢ', 'ぢ' to 'ち',
        'つ' to 'っ', 'っ' to 'づ', 'づ' to 'つ',
        'て' to 'で', 'で' to 'て',
        'と' to 'ど', 'ど' to 'と',

        'は' to 'ば', 'ば' to 'ぱ', 'ぱ' to 'は',
        'ひ' to 'び', 'び' to 'ぴ', 'ぴ' to 'ひ',
        'ふ' to 'ぶ', 'ぶ' to 'ぷ', 'ぷ' to 'ふ',
        'へ' to 'べ', 'べ' to 'ぺ', 'ぺ' to 'へ',
        'ほ' to 'ぼ', 'ぼ' to 'ぽ', 'ぽ' to 'ほ',

        'あ' to 'ぁ', 'ぁ' to 'あ',
        'い' to 'ぃ', 'ぃ' to 'い',
        'う' to 'ぅ', 'ぅ' to 'ゔ', 'ゔ' to 'う',
        'え' to 'ぇ', 'ぇ' to 'え',
        'お' to 'ぉ', 'ぉ' to 'お',

        'や' to 'ゃ', 'ゃ' to 'や',
        'ゆ' to 'ゅ', 'ゅ' to 'ゆ',
        'よ' to 'ょ', 'ょ' to 'よ',
        'わ' to 'ゎ', 'ゎ' to 'わ',

        // Katakana
        'カ' to 'ガ', 'ガ' to 'カ',
        'キ' to 'ギ', 'ギ' to 'キ',
        'ク' to 'グ', 'グ' to 'ク',
        'ケ' to 'ゲ', 'ゲ' to 'ケ',
        'コ' to 'ゴ', 'ゴ' to 'コ',

        'サ' to 'ザ', 'ザ' to 'サ',
        'シ' to 'ジ', 'ジ' to 'シ',
        'ス' to 'ズ', 'ズ' to 'ス',
        'セ' to 'ゼ', 'ゼ' to 'セ',
        'ソ' to 'ゾ', 'ゾ' to 'ソ',

        'タ' to 'ダ', 'ダ' to 'タ',
        'チ' to 'ヂ', 'ヂ' to 'チ',
        'ツ' to 'ッ', 'ッ' to 'ヅ', 'ヅ' to 'ツ',
        'テ' to 'デ', 'デ' to 'テ',
        'ト' to 'ド', 'ド' to 'ト',

        'ハ' to 'バ', 'バ' to 'パ', 'パ' to 'ハ',
        'ヒ' to 'ビ', 'ビ' to 'ピ', 'ピ' to 'ヒ',
        'フ' to 'ブ', 'ブ' to 'プ', 'プ' to 'フ',
        'ヘ' to 'ベ', 'ベ' to 'ペ', 'ペ' to 'ヘ',
        'ホ' to 'ボ', 'ボ' to 'ポ', 'ポ' to 'ホ',

        'ア' to 'ァ', 'ァ' to 'ア',
        'イ' to 'ィ', 'ィ' to 'イ',
        'ウ' to 'ゥ', 'ゥ' to 'ヴ', 'ヴ' to 'ウ',
        'エ' to 'ェ', 'ェ' to 'エ',
        'オ' to 'ォ', 'ォ' to 'オ',

        'ヤ' to 'ャ', 'ャ' to 'ヤ',
        'ユ' to 'ュ', 'ュ' to 'ユ',
        'ヨ' to 'ョ', 'ョ' to 'ヨ',
        'ワ' to 'ヮ', 'ヮ' to 'ワ'
    )

    private val DAKUTEN_DIRECT_MAP = mapOf(
        'か' to 'が', 'が' to 'か', 'き' to 'ぎ', 'ぎ' to 'き', 'く' to 'ぐ', 'ぐ' to 'く', 'け' to 'げ', 'げ' to 'け', 'こ' to 'ご', 'ご' to 'こ',
        'さ' to 'ざ', 'ざ' to 'さ', 'し' to 'じ', 'じ' to 'し', 'す' to 'ず', 'ず' to 'す', 'せ' to 'ぜ', 'ぜ' to 'せ', 'そ' to 'ぞ', 'ぞ' to 'そ',
        'た' to 'だ', 'だ' to 'た', 'ち' to 'ぢ', 'ぢ' to 'ち', 'つ' to 'づ', 'っ' to 'づ', 'づ' to 'つ', 'て' to 'で', 'で' to 'て', 'と' to 'ど', 'ど' to 'と',
        'は' to 'ば', 'ば' to 'は', 'ぱ' to 'ば', 'ひ' to 'び', 'び' to 'ひ', 'ぴ' to 'び', 'ふ' to 'ぶ', 'ぶ' to 'ふ', 'ぷ' to 'ぶ', 'へ' to 'べ', 'べ' to 'へ', 'ぺ' to 'べ', 'ほ' to 'ぼ', 'ぼ' to 'ほ', 'ぽ' to 'ぼ',
        'う' to 'ゔ', 'ぅ' to 'ゔ', 'ゔ' to 'う',
        'カ' to 'ガ', 'ガ' to 'カ', 'キ' to 'ギ', 'ギ' to 'キ', 'ク' to 'グ', 'グ' to 'ク', 'ケ' to 'ゲ', 'ゲ' to 'ケ', 'コ' to 'ゴ', 'ゴ' to 'コ',
        'サ' to 'ザ', 'ザ' to 'サ', 'シ' to 'ジ', 'ジ' to 'シ', 'ス' to 'ズ', 'ズ' to 'ス', 'セ' to 'ゼ', 'ゼ' to 'セ', 'ソ' to 'ゾ', 'ゾ' to 'ソ',
        'タ' to 'ダ', 'ダ' to 'タ', 'チ' to 'ヂ', 'ヂ' to 'チ', 'ツ' to 'ヅ', 'ッ' to 'ヅ', 'ヅ' to 'ツ', 'テ' to 'デ', 'デ' to 'テ', 'ト' to 'ド', 'ド' to 'ト',
        'ハ' to 'バ', 'バ' to 'ハ', 'パ' to 'バ', 'ヒ' to 'ビ', 'ビ' to 'ヒ', 'ピ' to 'ビ', 'フ' to 'ブ', 'ブ' to 'フ', 'プ' to 'ブ', 'ヘ' to 'ベ', 'ベ' to 'ヘ', 'ペ' to 'ベ', 'ホ' to 'ボ', 'ボ' to 'ホ', 'ポ' to 'ボ',
        'ウ' to 'ヴ', 'ゥ' to 'ヴ', 'ヴ' to 'ウ'
    )

    private val HANDAKUTEN_DIRECT_MAP = mapOf(
        'は' to 'ぱ', 'ば' to 'ぱ', 'ぱ' to 'は',
        'ひ' to 'ぴ', 'び' to 'ぴ', 'ぴ' to 'ひ',
        'ふ' to 'ぷ', 'ぶ' to 'ぷ', 'ぷ' to 'ふ',
        'へ' to 'ぺ', 'べ' to 'ぺ', 'ぺ' to 'へ',
        'ほ' to 'ぽ', 'ぼ' to 'ぽ', 'ぽ' to 'ほ',
        'ハ' to 'パ', 'バ' to 'パ', 'パ' to 'ハ',
        'ヒ' to 'ピ', 'ビ' to 'ピ', 'ピ' to 'ヒ',
        'フ' to 'プ', 'ブ' to 'プ', 'プ' to 'フ',
        'ヘ' to 'ペ', 'ベ' to 'ペ', 'ペ' to 'ヘ',
        'ホ' to 'ポ', 'ボ' to 'ポ', 'ポ' to 'ホ'
    )

    private val SMALL_DIRECT_MAP = mapOf(
        'あ' to 'ぁ', 'ぁ' to 'あ', 'い' to 'ぃ', 'ぃ' to 'い', 'う' to 'ぅ', 'ぅ' to 'う', 'ゔ' to 'ぅ', 'え' to 'ぇ', 'ぇ' to 'え', 'お' to 'ぉ', 'ぉ' to 'お',
        'つ' to 'っ', 'っ' to 'つ', 'づ' to 'っ',
        'や' to 'ゃ', 'ゃ' to 'や', 'ゆ' to 'ゅ', 'ゅ' to 'ゆ', 'よ' to 'ょ', 'ょ' to 'よ',
        'わ' to 'ゎ', 'ゎ' to 'わ', 'か' to 'ゕ', 'ゕ' to 'か', 'け' to 'ゖ', 'ゖ' to 'け',
        'ア' to 'ァ', 'ァ' to 'ア', 'イ' to 'ィ', 'ィ' to 'イ', 'ウ' to 'ゥ', 'ゥ' to 'ウ', 'ヴ' to 'ゥ', 'エ' to 'ェ', 'ェ' to 'エ', 'オ' to 'ォ', 'ォ' to 'オ',
        'ツ' to 'ッ', 'ッ' to 'ツ', 'ヅ' to 'ッ',
        'ヤ' to 'ャ', 'ャ' to 'ヤ', 'ユ' to 'ュ', 'ュ' to 'ユ', 'ヨ' to 'ョ', 'ョ' to 'ヨ',
        'ワ' to 'ヮ', 'ヮ' to 'ワ', 'カ' to 'ヵ', 'ヵ' to 'カ', 'ケ' to 'ヶ', 'ヶ' to 'ケ'
    )

    /**
     * Cycles the given character through its dakuten / handakuten / small variants.
     */
    fun toggleDakutenHandakutenSmall(char: Char): Char {
        return DAKUTEN_SMALL_MAP[char] ?: char
    }

    /**
     * Applies Gboard-style directional modifier flicks:
     * - CENTER: cycles dakuten -> handakuten -> small -> base
     * - LEFT: applies dakuten directly (゛)
     * - RIGHT: applies handakuten directly (゜)
     * - UP / DOWN: toggles small/large kana directly (大⇔小)
     */
    fun applyDirectionalModifier(char: Char, direction: FlickDirection): Char {
        return when (direction) {
            FlickDirection.CENTER -> toggleDakutenHandakutenSmall(char)
            FlickDirection.LEFT -> DAKUTEN_DIRECT_MAP[char] ?: toggleDakutenHandakutenSmall(char)
            FlickDirection.RIGHT -> HANDAKUTEN_DIRECT_MAP[char] ?: toggleDakutenHandakutenSmall(char)
            FlickDirection.UP, FlickDirection.DOWN -> SMALL_DIRECT_MAP[char] ?: toggleDakutenHandakutenSmall(char)
        }
    }

    private val HALF_WIDTH_KATAKANA_MAP = mapOf(
        'ァ' to "ｧ", 'ィ' to "ｨ", 'ゥ' to "ｩ", 'ェ' to "ｪ", 'ォ' to "ｫ",
        'ャ' to "ｬ", 'ュ' to "ｭ", 'ョ' to "ｮ", 'ッ' to "ｯ",
        'ア' to "ｱ", 'イ' to "ｲ", 'ウ' to "ｳ", 'エ' to "ｴ", 'オ' to "ｵ",
        'カ' to "ｶ", 'キ' to "ｷ", 'ク' to "ｸ", 'ケ' to "ｹ", 'コ' to "ｺ",
        'サ' to "ｻ", 'シ' to "ｼ", 'ス' to "ｽ", 'セ' to "ｾ", 'ソ' to "ｿ",
        'タ' to "ﾀ", 'チ' to "ﾁ", 'ツ' to "ﾂ", 'テ' to "ﾃ", 'ト' to "ﾄ",
        'ナ' to "ﾅ", 'ニ' to "ﾆ", 'ヌ' to "ﾇ", 'ネ' to "ﾈ", 'ノ' to "ﾉ",
        'ハ' to "ﾊ", 'ヒ' to "ﾋ", 'フ' to "ﾌ", 'ヘ' to "ﾍ", 'ホ' to "ﾎ",
        'マ' to "ﾏ", 'ミ' to "ﾐ", 'ム' to "ﾑ", 'メ' to "ﾒ", 'モ' to "ﾓ",
        'ヤ' to "ﾔ", 'ユ' to "ﾕ", 'ヨ' to "ﾖ",
        'ラ' to "ﾗ", 'リ' to "ﾘ", 'ル' to "ﾙ", 'レ' to "ﾚ", 'ロ' to "ﾛ",
        'ワ' to "ﾜ", 'ヲ' to "ｦ", 'ン' to "ﾝ",
        'ガ' to "ｶﾞ", 'ギ' to "ｷﾞ", 'グ' to "ｸﾞ", 'ゲ' to "ｹﾞ", 'ゴ' to "ｺﾞ",
        'ザ' to "ｻﾞ", 'ジ' to "ｼﾞ", 'ズ' to "ｽﾞ", 'ゼ' to "ｾﾞ", 'ゾ' to "ｿﾞ",
        'ダ' to "ﾀﾞ", 'ヂ' to "ﾁﾞ", 'ヅ' to "ﾂﾞ", 'デ' to "ﾃﾞ", 'ド' to "ﾄﾞ",
        'バ' to "ﾊﾞ", 'ビ' to "ﾋﾞ", 'ブ' to "ﾌﾞ", 'ベ' to "ﾍﾞ", 'ボ' to "ﾎﾞ",
        'パ' to "ﾊﾟ", 'ピ' to "ﾋﾟ", 'プ' to "ﾌﾟ", 'ペ' to "ﾍﾟ", 'ポ' to "ﾎﾟ",
        'ヴ' to "ｳﾞ", 'ー' to "ｰ"
    )

    /**
     * Converts a string of Kana into Half-width Katakana.
     */
    fun toHalfWidthKatakana(text: String): String {
        val katakana = hiraganaToKatakana(text)
        val sb = StringBuilder()
        for (ch in katakana) {
            val hw = HALF_WIDTH_KATAKANA_MAP[ch]
            if (hw != null) {
                sb.append(hw)
            } else {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    // 12-key Flick definitions for Kana (Gboard Flick-Only Layout)
    // Index 0..11:
    // 0: あ, 1: か, 2: さ
    // 3: た, 4: な, 5: は
    // 6: ま, 7: や, 8: ら
    // 9: ゛゜大⇔小, 10: わ, 11: 、。？！…
    val KANA_FLICK_MAP = arrayOf(
        // 0: あ
        arrayOf("あ", "い", "う", "え", "お"),
        // 1: か
        arrayOf("か", "き", "く", "け", "こ"),
        // 2: さ
        arrayOf("さ", "し", "す", "せ", "そ"),
        // 3: た
        arrayOf("た", "ち", "つ", "て", "と"),
        // 4: な
        arrayOf("な", "に", "ぬ", "ね", "の"),
        // 5: は
        arrayOf("は", "ひ", "ふ", "へ", "ほ"),
        // 6: ま
        arrayOf("ま", "み", "む", "め", "も"),
        // 7: や
        arrayOf("や", "（", "ゆ", "）", "よ"),
        // 8: ら
        arrayOf("ら", "り", "る", "れ", "ろ"),
        // 9: modifier (゛゜大⇔小)
        arrayOf("゛゜", "゛", "小", "゜", "小"),
        // 10: わ
        arrayOf("わ", "を", "ん", "ー", "〜"),
        // 11: 記号 (Gboard 5-dir punctuation: center 、, left 。, up ？, right ！, down …)
        arrayOf("、", "。", "？", "！", "…")
    )

    // 12-key Flick definitions for Number (Gboard 12-key Numpad)
    val NUMBER_FLICK_MAP = arrayOf(
        arrayOf("1", "", "", "", ""),
        arrayOf("2", "", "", "", ""),
        arrayOf("3", "", "", "", ""),
        arrayOf("4", "", "", "", ""),
        arrayOf("5", "", "", "", ""),
        arrayOf("6", "", "", "", ""),
        arrayOf("7", "", "", "", ""),
        arrayOf("8", "", "", "", ""),
        arrayOf("9", "", "", "", ""),
        arrayOf(",", "!", "?", "#", ""),
        arrayOf("0", "", "", "", ""),
        arrayOf(".", "=", "-", "+", "")
    )

    // Gboard QWERTY Rows and Top-Right Sub-Labels
    val QWERTY_NUMBER_ROW = arrayOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0")
    val QWERTY_ROW_1 = arrayOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p")
    val QWERTY_ROW_1_SUB_WITH_NUM = arrayOf("%", "\\", "|", "=", "[", "]", "<", ">", "{", "}")
    val QWERTY_ROW_1_SUB_NO_NUM = arrayOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0")

    val QWERTY_ROW_2 = arrayOf("a", "s", "d", "f", "g", "h", "j", "k", "l")
    val QWERTY_ROW_2_SUB = arrayOf("@", "#", "$", "_", "&", "-", "+", "(", ")")

    val QWERTY_ROW_3 = arrayOf("z", "x", "c", "v", "b", "n", "m")
    val QWERTY_ROW_3_SUB = arrayOf("*", "\"", "'", ":", ";", "!", "?")

    // Gboard QWERTY Symbols Layer Page 1 (?123)
    val QWERTY_SYM_ROW_0 = arrayOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0")
    val QWERTY_SYM_ROW_1 = arrayOf("@", "#", "$", "_", "&", "-", "+", "(", ")", "/")
    val QWERTY_SYM_ROW_2 = arrayOf("*", "\"", "'", ":", ";", "!", "?")

    // Gboard QWERTY Symbols Layer Page 2 (=\<, SUB_CATEGORY_1)
    val QWERTY_SYM2_ROW_0 = arrayOf("~", "`", "|", "•", "√", "π", "÷", "×", "§", "∆")
    val QWERTY_SYM2_ROW_1 = arrayOf("£", "¢", "€", "¥", "^", "°", "=", "{", "}", "\\")
    val QWERTY_SYM2_ROW_2 = arrayOf("%", "©", "®", "™", "✓", "[", "]")

    fun getFlickString(keyIndex: Int, direction: FlickDirection, mode: KeyboardMode): String {
        val map = when (mode) {
            KeyboardMode.KANA -> KANA_FLICK_MAP
            KeyboardMode.NUMBER -> NUMBER_FLICK_MAP
            else -> KANA_FLICK_MAP
        }
        if (keyIndex !in map.indices) return ""
        val dirIndex = when (direction) {
            FlickDirection.CENTER -> 0
            FlickDirection.LEFT -> 1
            FlickDirection.UP -> 2
            FlickDirection.RIGHT -> 3
            FlickDirection.DOWN -> 4
        }
        val options = map[keyIndex]
        return if (dirIndex in options.indices) options[dirIndex] else ""
    }
}
