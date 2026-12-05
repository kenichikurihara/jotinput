package com.example.myasr.context.kanakanji.domain

import com.example.myasr.context.kanakanji.domain.JapaneseNumeralDecisionModel.NumeralContextKind
import com.example.myasr.context.kanakanji.domain.JapaneseNumeralDecisionModel.NumeralConversionAction
import com.example.myasr.context.kanakanji.domain.JapaneseNumeralDecisionModel.NumeralConversionContextInput
import com.example.myasr.context.kanakanji.domain.JapaneseNumeralDecisionModel.NumeralFormatStyle
import com.example.myasr.context.kanakanji.domain.JapaneseNumeralDecisionModel.NumeralFormatStyleInput
import java.util.regex.Matcher
import java.util.regex.Pattern

/**
 * High-performance Japanese numeral normalization and candidate generation utility.
 *
 * Capabilities:
 * 1. Converts Kanji and full-width numerals followed by measurement units, calendar years,
 *    dates, times, currency, percentages, counters, alphanumeric codes/versions, numeric
 *    keyword prefixes, ranges, fractions, decimals, and ratios into natural Japanese orthography
 *    (backed by [JapaneseNumeralDecisionModel] DMN policies).
 * 2. Preserves natural Kanji myriad forms for simple large scales (e.g., 二兆円, 一億円, 一万円)
 *    while rendering complex/mixed myriad values cleanly (e.g., 250万円, 12万8000円, 2.5兆円)
 *    and compact sub-myriad values as half-width Arabic numerals (e.g., 1000円, 35000円, CT26).
 * 3. Safely protects Japanese idioms, four-character idioms (四字熟語), proper nouns,
 *    indefinite quantifiers (数十人, 数百万件), homographs (十分, 一時, 一度/二度),
 *    and prefix+Kanji lexical compounds (API一覧, JR九州, PC 一つ, バージョン一覧).
 * 4. Phonetically synthesizes Arabic numeral candidates for IME Kana-Kanji conversion
 *    (e.g., "ごきろ" -> "5キロ", "にせんにじゅうろくねん" -> "2026年", "さんじゅっぷん" -> "30分").
 */
object JapaneseNumeralUtils {

    // Preserved Japanese idioms, fixed expressions, and corpus-audited lexical compounds
    // where Kanji numbers must NOT be converted.
    private val PRESERVED_IDIOMS = setOf(
        // Classic idioms & proverbs
        "一期一会", "一石二鳥", "四字熟語", "三日月", "七転び八起き", "五里霧中",
        "九死に一生", "十人十色", "一生懸命", "五分五分", "二日酔い", "三角関係",
        "千差万別", "百発百中", "万が一", "一般人", "一部分", "一番", "一概に",
        "一息", "四方八方", "危機一髪", "一朝一夕", "三日坊主", "百聞は一見に如かず",
        "一刀両断", "一心同体", "一喜一憂", "二律背反", "三人寄れば文殊の知恵",
        "二者択一", "百人力", "千載一遇", "天下統一", "唯一無二", "四苦八苦",
        "七味唐辛子", "十全", "五十歩百歩", "一網打尽", "一進一退", "一心不乱",
        "一挙両得", "千里の道も一歩から", "一枚岩", "一大事", "一幕", "一抹",
        "一律", "一人前", "一人暮らし", "一目惚れ", "一面", "一理", "一周忌",
        "三本締め", "五重塔", "二枚目", "三枚目", "十八番", "三文判",
        // Corpus-audited proper nouns & fixed compounds
        "六本木", "四日市", "二本松", "千曲川", "新千歳", "千歳",
        "二階堂", "上七軒", "三軒茶屋", "麻布十番", "一条天皇", "燕三条",
        "二条城", "三社祭", "千社札", "百名山", "同一人物", "同一人",
        "精一杯", "不十分", "十二分", "百人一首", "人一倍", "三位一体",
        "二十四節気", "一歩先", "第一歩", "大一番", "九分九厘", "九寸五分",
        "四分五裂", "四分六", "一丁字", "五月晴れ", "五月晴", "五月雨",
        "二足歩行", "一人称", "二人称", "三人称", "二度寝", "二度手間",
        "二度と", "もう一度", "一度に", "一度も", "万歳", "一通り",
        "一点集中", "一点張り", "一歩一歩", "一発屋", "三本柱", "二本柱",
        "四畳半", "十中八九", "三拍子", "四面楚歌", "五体満足", "七福神",
        "八方美人", "百戦錬磨", "一騎当千", "千客万来", "万事休す",
        "一念発起", "一目瞭然", "一日中", "一日千秋"
    )

    private val SORTED_PRESERVED_IDIOMS = PRESERVED_IDIOMS.sortedByDescending { it.length }

    // Recognized measurement units, calendar/time suffixes, currency, technical units, and counters (助数詞).
    // Note: "億円", "万円", "兆円" are intentionally excluded so myriad scales are parsed structurally for ALL units.
    private val UNIT_WORDS = listOf(
        // Weight
        "キログラム", "キロ", "グラム", "トン", "ミリグラム", "ポンド", "オンス", "kg", "g", "mg", "t",
        // Length & Distance
        "キロメートル", "メートル", "センチメートル", "センチ", "ミリメートル", "ミリ", "ヤード", "インチ", "フィート", "マイル", "km", "m", "cm", "mm",
        // Era / Year / Date / Time
        "年代", "年", "月", "日",
        "時間半", "時間", "時間目", "日間", "週間",
        "ヶ月間", "か月間", "ヵ月間", "カ月間", "ケ月間",
        "ヶ月", "ヵ月", "か月", "カ月", "ケ月",
        "年間", "分間", "秒間", "ミリ秒", "マイクロ秒", "ナノ秒", "ms", "時半", "時", "分", "秒",
        // Temperature & Energy
        "度", "℃", "℉", "カロリー", "キロカロリー", "kcal", "cal",
        // Area / Volume
        "平方キロメートル", "平方メートル", "平方センチメートル", "坪", "ヘクタール", "リットル", "ミリリットル", "シーシー", "cc", "L", "ml", "mL", "dl", "dL", "㎡", "㎢", "㎥",
        // Speed / Frequency / Digital / Electrical
        "キロ/時", "km/h", "ヘルツ", "Hz", "kHz", "MHz", "GHz", "fps", "bps", "Mbps", "Gbps",
        "ペタバイト", "テラバイト", "ギガバイト", "メガバイト", "キロバイト", "バイト", "ビット",
        "ギガ", "メガ", "テラ",
        "KB", "MB", "GB", "TB", "PB", "KiB", "MiB", "GiB",
        "px", "ピクセル", "コア", "スレッド",
        "dB", "デシベル", "hPa", "ヘクトパスカル", "mAh", "kWh", "Wh", "kW", "ワット", "ボルト", "ポイント", "pt",
        // Currency
        "円", "ドル", "ユーロ", "セント", "￥", "$",
        // Ratio & Percentage
        "パーセント", "％", "%", "割引き", "割引", "割",
        // Counters & Structural Units (助数詞)
        "ページ目", "ページ", "周年", "世紀", "章", "桁", "倍", "歩",
        "個", "本", "枚", "台", "人", "匹", "頭", "冊", "通", "着", "軒", "棟", "階", "点", "票", "杯", "粒", "丁", "隻", "便", "件", "組", "足", "歳", "才", "回", "丁目", "番地", "番", "号", "勝", "敗", "戦", "話", "曲", "局", "発", "門"
    )

    private val SORTED_UNITS = UNIT_WORDS.distinct().sortedByDescending { it.length }

    // Corpus-derived 2-kanji numeral-initial lexical compounds (from base_dictionary.tsv)
    // used to protect expressions like API一覧, JR九州, CPU二重化, バージョン一覧, レベル一定.
    private val LEXICAL_NUMERAL_KANJI_PREFIXES = setOf(
        "一方", "一部", "一番", "一応", "一家", "一切", "一層", "一族", "一面", "一緒",
        "一時", "一体", "一旦", "一瞬", "一般", "一生", "一例", "一見", "一覧", "一次",
        "一門", "一定", "一列", "一律", "一重", "一致", "一貫", "一括", "一式", "一択",
        "一強", "一筋", "一斉", "一任", "一変", "一新", "一掃", "一挙", "一気", "一員",
        "一因", "一端", "一環", "一角", "一躍", "一線", "一報", "一考", "一読", "一様",
        "一概", "一丸", "一極", "一長", "一喜", "一進", "一網", "一刀", "一心", "一朝",
        "一息", "一度", "一歩", "一社", "一平", "一郎", "一宮", "一言", "一人", "一晩",
        "一夜", "一日", "一月", "一語", "一文", "一味", "一徹", "一別", "一対",
        "二重", "二次", "二乗", "二者", "二択", "二極", "二大", "二度", "二郎", "二条",
        "二階", "二人", "二年",
        "三重", "三菱", "三井", "三越", "三方", "三鷹", "三宅", "三輪", "三浦", "三国",
        "三条", "三木", "三和", "三共", "三河", "三郎", "三角", "三次", "三大",
        "四国", "四方", "四隅", "四半", "四季", "四谷",
        "五感", "五輪", "五郎", "五条",
        "六法", "六甲", "六条", "七夕",
        "八方", "八戸", "八代", "八幡", "八木", "八尾",
        "九州", "九大", "九郎", "九份",
        "十分", "十字", "十全", "十勝", "十条",
        "千葉", "千年", "千代", "千姫", "千歳", "千里",
        "百合", "百科", "百年",
        "万全", "万能", "万一", "万歳", "万端", "万年", "万部"
    )

    private val NUMERIC_KEYWORD_PREFIXES = listOf(
        "バージョン", "ステップ", "フェーズ", "エピソード", "チャプター",
        "チャンネル", "セクション", "パターン", "ナンバー", "シーズン",
        "フレーム", "ブロック", "マイナス", "トラック", "ステージ",
        "ラウンド", "レイヤー", "フォーム", "プラス", "レベル",
        "モデル", "タイプ", "パート", "サイズ", "ルート",
        "エラー", "ゲート", "クラス", "コード", "ポート",
        "ルール", "プラン", "ノード", "ケース"
    ).sortedByDescending { it.length }

    private val DOT_ABBREV_PREFIXES = setOf(
        "no", "vol", "ver", "fig", "ch", "sec", "eq", "tab", "art", "v", "p", "pp"
    )

    private val RANGE_LEFT_ALLOWED_KANJI_PREFIXES = setOf('約', '全', '計', '各', '第', '毎')

    private val METRIC_SUU_STEMS = setOf(
        '点', '人', '件', '回', '個', '枚', '台', '年', '日', '部',
        '本', '冊', '総', '字', '行', '桁', '票', '席', '株', '組'
    )

    private val TEMPORAL_JUPPUN_BEFORE_CUES = listOf(
        "時", "あと", "残り", "約", "およそ", "もう", "わずか", "たった",
        "より", "毎", "から", "まで", "計", "合計"
    )
    private val TEMPORAL_JUPPUN_AFTER_CUES = listOf(
        "間", "前", "後", "ほど", "くらい", "ぐらい", "程度", "以内", "以上",
        "以下", "未満", "弱", "強", "遅れ", "待ち", "待", "歩", "走",
        "かか", "掛か", "経", "たっ", "経過", "延長", "休憩", "刻み",
        "おき", "ごと", "毎", "発", "着", "開始", "終了", "半", "台",
        "過ぎ", "すぎ", "近く", "から", "まで"
    )

    private val CLOCK_ICHIJI_BEFORE_CUES = listOf(
        "午前", "午後", "朝", "毎朝", "昼", "夜", "深夜", "夕方",
        "毎日", "明日", "今日", "昨日", "日", "から", "まで", "約"
    )
    private val CLOCK_ICHIJI_AFTER_CUES = listOf(
        "半", "前", "後", "頃", "ころ", "過", "すぎ", "台", "発", "着",
        "開始", "終了", "から", "まで", "に"
    )

    private val DEGREE_NUMERIC_BEFORE_CUES = listOf(
        "気温", "体温", "室温", "水温", "マイナス", "氷点下", "プラス",
        "角度", "約", "誤差", "緯度", "経度", "震度", "華氏", "摂氏", "傾斜"
    )
    private val DEGREE_NUMERIC_AFTER_CUES = listOf(
        "上が", "下が", "上昇", "下降", "低下", "高い", "低い", "五分",
        "以上", "以下", "未満", "前後", "くらい", "ぐらい", "ほど", "℃", "°"
    )

    private val SINGLE_LETTER_ASCII_UNITS = setOf("g", "t", "m", "L", "W", "V")

    // Character classes excluding daiji (壱弐参拾) for free-text ASR normalization
    // to prevent false positives like 初参戦 -> 初3戦.
    private const val SUB_MYRIAD_NUM_PATTERN = "[一二三四五六七八九〇零十百千０-９0-9]+"
    private const val POSITIONAL_DIGITS_PATTERN = "[一二三四五六七八九〇零０-９0-9]+"
    private const val FULL_MYRIAD_NUM_PATTERN =
        "(?:$SUB_MYRIAD_NUM_PATTERN[点.．]$POSITIONAL_DIGITS_PATTERN[万億兆]?|[一二三四五六七八九〇零十百千万億兆０-９0-9]+)"

    private val FRACTION_PATTERN = Pattern.compile(
        "($SUB_MYRIAD_NUM_PATTERN)分の($SUB_MYRIAD_NUM_PATTERN)"
    )

    private val UNIT_WITH_RANGE_PATTERN = run {
        val unitGroup = SORTED_UNITS.joinToString("|") { Pattern.quote(it) }
        Pattern.compile(
            "(?:($SUB_MYRIAD_NUM_PATTERN)(〜|～|~|から))?($FULL_MYRIAD_NUM_PATTERN)($unitGroup)"
        )
    }

    private val ALPHANUM_PREFIX_PATTERN = Pattern.compile(
        "([A-Za-z][A-Za-z0-9]*|№)([\\-−‐_/ ]|\\.[ ]?)?($SUB_MYRIAD_NUM_PATTERN(?:[点.．]$SUB_MYRIAD_NUM_PATTERN)*)"
    )

    private val KEYWORD_PREFIX_PATTERN = run {
        val prefixGroup = NUMERIC_KEYWORD_PREFIXES.joinToString("|") { Pattern.quote(it) }
        Pattern.compile(
            "($prefixGroup)([ \\-−‐・])?($SUB_MYRIAD_NUM_PATTERN(?:[点.．]$SUB_MYRIAD_NUM_PATTERN)*)"
        )
    }

    private val STANDALONE_DECIMAL_PATTERN = Pattern.compile(
        "($SUB_MYRIAD_NUM_PATTERN)点($POSITIONAL_DIGITS_PATTERN)(?![点.．])"
    )

    private val RATIO_OR_DIMENSION_PATTERN = Pattern.compile(
        "($SUB_MYRIAD_NUM_PATTERN)(対|×)($SUB_MYRIAD_NUM_PATTERN)"
    )

    private val SUB_MYRIAD_SPLIT_MINUTES = Pattern.compile("^[一二三四五六七八九十]+分")

    data class MyriadDecomposition(
        val choChunk: Long = 0L,
        val okuChunk: Long = 0L,
        val manChunk: Long = 0L,
        val onesChunk: Long = 0L,
        val hasMyriadUnit: Boolean = false,
        val hasArabicOrFullWidthInput: Boolean = false,
        val isLeadingZeroPositionalCode: Boolean = false,
        val rawNormalizedPositional: String? = null
    ) {
        val hasLargeScale: Boolean get() = choChunk > 0L || okuChunk > 0L
        val allNonZeroChunksSingleSigDigit: Boolean
            get() {
                val nonZero = listOf(choChunk, okuChunk, manChunk, onesChunk).filter { it > 0L }
                return nonZero.isNotEmpty() && nonZero.all { isSingleSignificantDigit(it) }
            }
    }

    /**
     * Private-Use Area mask registry ensuring placeholders contain zero ASCII letters, digits,
     * underscores, or CJK characters, so regex stages never match inside or across masked spans.
     */
    private class MaskRegistry {
        private val entries = mutableListOf<Pair<String, String>>()

        fun add(originalOrReplacement: String): String {
            val id = entries.size
            val encoded = encodeId(id)
            val placeholder = "\uE000$encoded\uE001"
            entries.add(placeholder to originalOrReplacement)
            return placeholder
        }

        fun restoreAll(text: String): String {
            var res = text
            for (i in entries.indices.reversed()) {
                val (placeholder, value) = entries[i]
                res = res.replace(placeholder, value)
            }
            return res
        }

        private fun encodeId(id: Int): String {
            var n = id
            val sb = StringBuilder()
            do {
                val nibble = n and 0xF
                sb.append(('\uE010'.code + nibble).toChar())
                n = n ushr 4
            } while (n > 0)
            return sb.reverse().toString()
        }
    }

    /**
     * Normalizes Kanji and full-width numerals into natural Japanese numeric representations
     * (Arabic numerals for compact quantities/codes/versions/ratios/decimals, hybrid Arabic-myriad
     * for complex large quantities, and preserved Kanji myriad for simple large scales),
     * while protecting idioms, indefinite quantifiers, non-numeric homographs, and lexical compounds.
     */
    fun normalizeNumeralsWithUnits(text: String): String {
        if (text.isBlank()) return text
        if (text in PRESERVED_IDIOMS) return text

        val masks = MaskRegistry()
        var current = text

        // Stage A: Protect preserved idioms and fixed expressions (longest-first)
        for (idiom in SORTED_PRESERVED_IDIOMS) {
            if (current.contains(idiom)) {
                val placeholder = masks.add(idiom)
                current = current.replace(idiom, placeholder)
            }
        }

        // Stage B: Fractions (e.g. 三分の一 -> 3分の1, 百分の一 -> 100分の1)
        current = applyFractions(current, masks)

        // Stage C: Ranges + Unit-suffixed numerals (e.g. 三〜五キロ, 二兆円, 250万円, 1000円)
        current = applyUnitsAndRanges(current, masks)

        // Stage D: Alphanumeric prefix codes, models, and versions (e.g. CT二十六 -> CT26, HTTP−二 -> HTTP-2)
        current = applyAlphanumericPrefixes(current, masks)

        // Stage E: Explicit numeric keyword prefixes (e.g. バージョン三点五 -> バージョン3.5, エラー四〇四 -> エラー404)
        current = applyKeywordPrefixes(current, masks)

        // Stage F: Standalone decimals & ratios/dimensions (e.g. 三点一四 -> 3.14, 三対二 -> 3対2)
        current = applyStandaloneDecimals(current, masks)
        current = applyRatiosAndDimensions(current, masks)

        // Stage G: Restore all protected/converted placeholders in reverse order
        return masks.restoreAll(current)
    }

    private fun applyFractions(text: String, masks: MaskRegistry): String {
        val matcher = FRACTION_PATTERN.matcher(text)
        val sb = StringBuffer()
        while (matcher.find()) {
            val denomStr = matcher.group(1) ?: ""
            val numerStr = matcher.group(2) ?: ""
            val start = matcher.start()

            val denomDec = parseMyriadDecomposition(denomStr, allowDaiji = false)
            val numerDec = parseMyriadDecomposition(numerStr, allowDaiji = false)
            val isIndefinite = isPrecededByIndefinitePrefix(text, start)

            val decision = JapaneseNumeralDecisionModel.evaluateConversionContext(
                NumeralConversionContextInput(
                    contextKind = NumeralContextKind.FRACTION,
                    isInsideProtectedPhrase = false,
                    isValidNumeralParse = denomDec != null && numerDec != null,
                    isIndefiniteQuantifier = isIndefinite,
                    hasInvalidCounterMorphology = false,
                    isLexicalHomograph = false,
                    isLexicalCompoundAfterPrefix = false
                )
            ).result

            val replacement = if (decision == NumeralConversionAction.CONVERT) {
                val fDenom = formatNumeral(denomStr, allowMultiDotVersion = false, allowDaiji = false)
                val fNumer = formatNumeral(numerStr, allowMultiDotVersion = false, allowDaiji = false)
                if (fDenom != null && fNumer != null) {
                    masks.add("${fDenom}分の$fNumer")
                } else {
                    matcher.group(0) ?: ""
                }
            } else {
                matcher.group(0) ?: ""
            }
            matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement))
        }
        matcher.appendTail(sb)
        return sb.toString()
    }

    private fun applyUnitsAndRanges(text: String, masks: MaskRegistry): String {
        val matcher = UNIT_WITH_RANGE_PATTERN.matcher(text)
        val sb = StringBuffer()
        while (matcher.find()) {
            val fullMatch = matcher.group(0) ?: ""
            val leftNumStr = matcher.group(1)
            val rangeSep = matcher.group(2)
            val rightNumStr = matcher.group(3) ?: ""
            val unitStr = matcher.group(4) ?: ""

            val matchStart = matcher.start()
            val rightStart = matcher.start(3)
            val matchEnd = matcher.end()

            // When unit is "点" followed directly by sub-myriad numerals (e.g. 円周率は三点一四です,
            // バージョン二点十, Python三点十二), let Stage D/E/F handle decimals and versions instead of splitting "点".
            if (unitStr == "点" && leftNumStr == null && !rightNumStr.contains("点")) {
                val nextCh = text.getOrNull(matchEnd)
                if (nextCh != null && isSubMyriadNumeralChar(nextCh)) {
                    matcher.appendReplacement(sb, Matcher.quoteReplacement(fullMatch))
                    continue
                }
            }

            val rightFormatted = formatNumeral(rightNumStr, allowMultiDotVersion = false, allowDaiji = false)
            val rightIndefinite = isIndefiniteQuantifier(text, rightStart, rightNumStr)
            val rightBadMorphology = hasInvalidCounterMorphology(text, rightStart, matchEnd, rightNumStr, unitStr)
            val rightHomograph = isLexicalHomograph(text, rightStart, matchEnd, rightNumStr, unitStr)

            val rightAction = JapaneseNumeralDecisionModel.evaluateConversionContext(
                NumeralConversionContextInput(
                    contextKind = NumeralContextKind.UNIT_SUFFIX,
                    isInsideProtectedPhrase = false,
                    isValidNumeralParse = rightFormatted != null,
                    isIndefiniteQuantifier = rightIndefinite,
                    hasInvalidCounterMorphology = rightBadMorphology,
                    isLexicalHomograph = rightHomograph,
                    isLexicalCompoundAfterPrefix = false
                )
            ).result

            if (rightAction == NumeralConversionAction.PRESERVE_ORIGINAL || rightFormatted == null) {
                // Mask preserved match so later stages (e.g. Stage D/E/F) never re-parse inside it
                val maskedPreserved = masks.add(fullMatch)
                matcher.appendReplacement(sb, Matcher.quoteReplacement(maskedPreserved))
                continue
            }

            val rightRendered = "$rightFormatted$unitStr"
            if (leftNumStr == null || rangeSep == null) {
                val masked = masks.add(rightRendered)
                matcher.appendReplacement(sb, Matcher.quoteReplacement(masked))
                continue
            }

            // Evaluate optional left range endpoint (e.g. 三〜五キロ vs 洋一から三通)
            val leftFormatted = formatNumeral(leftNumStr, allowMultiDotVersion = false, allowDaiji = false)
            val leftIndefinite = isIndefiniteQuantifier(text, matchStart, leftNumStr)
            val leftPrefixConflict = hasRangeLeftPrefixConflict(text, matchStart, leftNumStr, rangeSep)
            val leftAction = JapaneseNumeralDecisionModel.evaluateConversionContext(
                NumeralConversionContextInput(
                    contextKind = NumeralContextKind.RANGE_ENDPOINT,
                    isInsideProtectedPhrase = false,
                    isValidNumeralParse = leftFormatted != null,
                    isIndefiniteQuantifier = leftIndefinite || leftPrefixConflict,
                    hasInvalidCounterMorphology = false,
                    isLexicalHomograph = false,
                    isLexicalCompoundAfterPrefix = false
                )
            ).result

            val leftRendered = if (leftAction == NumeralConversionAction.CONVERT && leftFormatted != null) {
                "$leftFormatted$rangeSep"
            } else {
                "$leftNumStr$rangeSep"
            }

            val masked = masks.add("$leftRendered$rightRendered")
            matcher.appendReplacement(sb, Matcher.quoteReplacement(masked))
        }
        matcher.appendTail(sb)
        return sb.toString()
    }

    private fun applyAlphanumericPrefixes(text: String, masks: MaskRegistry): String {
        val matcher = ALPHANUM_PREFIX_PATTERN.matcher(text)
        val sb = StringBuffer()
        while (matcher.find()) {
            val fullMatch = matcher.group(0) ?: ""
            val prefix = matcher.group(1) ?: ""
            val rawSep = matcher.group(2) ?: ""
            val numStr = matcher.group(3) ?: ""
            val numStart = matcher.start(3)
            val matchEnd = matcher.end()

            // Dot separator (e.g. No.3, Ver.3.5) is restricted to recognized abbreviations
            if (rawSep.startsWith(".") && prefix.lowercase() !in DOT_ABBREV_PREFIXES) {
                matcher.appendReplacement(sb, Matcher.quoteReplacement(fullMatch))
                continue
            }

            // Do not convert if numeral starts an indefinite quantifier or precedes a lexical compound
            val formatted = formatNumeral(numStr, allowMultiDotVersion = true, allowDaiji = false)
            val nextChar = text.getOrNull(matchEnd)
            val isLexicalCompound = isLexicalCompoundAfterPrefix(numStr, nextChar)
            val isIndefinite = isIndefiniteQuantifier(text, numStart, numStr)

            val action = JapaneseNumeralDecisionModel.evaluateConversionContext(
                NumeralConversionContextInput(
                    contextKind = NumeralContextKind.ALPHANUMERIC_PREFIX,
                    isInsideProtectedPhrase = false,
                    isValidNumeralParse = formatted != null,
                    isIndefiniteQuantifier = isIndefinite,
                    hasInvalidCounterMorphology = false,
                    isLexicalHomograph = false,
                    isLexicalCompoundAfterPrefix = isLexicalCompound
                )
            ).result

            if (action == NumeralConversionAction.CONVERT && formatted != null) {
                val normalizedSep = when (rawSep) {
                    "−", "‐" -> "-"
                    else -> rawSep
                }
                val masked = masks.add("$prefix$normalizedSep$formatted")
                matcher.appendReplacement(sb, Matcher.quoteReplacement(masked))
            } else {
                matcher.appendReplacement(sb, Matcher.quoteReplacement(fullMatch))
            }
        }
        matcher.appendTail(sb)
        return sb.toString()
    }

    private fun applyKeywordPrefixes(text: String, masks: MaskRegistry): String {
        val matcher = KEYWORD_PREFIX_PATTERN.matcher(text)
        val sb = StringBuffer()
        while (matcher.find()) {
            val fullMatch = matcher.group(0) ?: ""
            val prefix = matcher.group(1) ?: ""
            val rawSep = matcher.group(2) ?: ""
            val numStr = matcher.group(3) ?: ""
            val numStart = matcher.start(3)
            val matchEnd = matcher.end()

            val formatted = formatNumeral(numStr, allowMultiDotVersion = true, allowDaiji = false)
            val nextChar = text.getOrNull(matchEnd)
            val isLexicalCompound = isLexicalCompoundAfterPrefix(numStr, nextChar)
            val isIndefinite = isIndefiniteQuantifier(text, numStart, numStr)

            val action = JapaneseNumeralDecisionModel.evaluateConversionContext(
                NumeralConversionContextInput(
                    contextKind = NumeralContextKind.NUMERIC_KEYWORD_PREFIX,
                    isInsideProtectedPhrase = false,
                    isValidNumeralParse = formatted != null,
                    isIndefiniteQuantifier = isIndefinite,
                    hasInvalidCounterMorphology = false,
                    isLexicalHomograph = false,
                    isLexicalCompoundAfterPrefix = isLexicalCompound
                )
            ).result

            if (action == NumeralConversionAction.CONVERT && formatted != null) {
                val normalizedSep = when (rawSep) {
                    "−", "‐" -> "-"
                    else -> rawSep
                }
                val masked = masks.add("$prefix$normalizedSep$formatted")
                matcher.appendReplacement(sb, Matcher.quoteReplacement(masked))
            } else {
                matcher.appendReplacement(sb, Matcher.quoteReplacement(fullMatch))
            }
        }
        matcher.appendTail(sb)
        return sb.toString()
    }

    private fun applyStandaloneDecimals(text: String, masks: MaskRegistry): String {
        val matcher = STANDALONE_DECIMAL_PATTERN.matcher(text)
        val sb = StringBuffer()
        while (matcher.find()) {
            val fullMatch = matcher.group(0) ?: ""
            val start = matcher.start()
            val isIndefinite = isPrecededByIndefinitePrefix(text, start)
            val formatted = formatNumeral(fullMatch, allowMultiDotVersion = false, allowDaiji = false)

            val action = JapaneseNumeralDecisionModel.evaluateConversionContext(
                NumeralConversionContextInput(
                    contextKind = NumeralContextKind.DECIMAL_STANDALONE,
                    isInsideProtectedPhrase = false,
                    isValidNumeralParse = formatted != null,
                    isIndefiniteQuantifier = isIndefinite,
                    hasInvalidCounterMorphology = false,
                    isLexicalHomograph = false,
                    isLexicalCompoundAfterPrefix = false
                )
            ).result

            if (action == NumeralConversionAction.CONVERT && formatted != null) {
                val masked = masks.add(formatted)
                matcher.appendReplacement(sb, Matcher.quoteReplacement(masked))
            } else {
                matcher.appendReplacement(sb, Matcher.quoteReplacement(fullMatch))
            }
        }
        matcher.appendTail(sb)
        return sb.toString()
    }

    private fun applyRatiosAndDimensions(text: String, masks: MaskRegistry): String {
        val matcher = RATIO_OR_DIMENSION_PATTERN.matcher(text)
        val sb = StringBuffer()
        while (matcher.find()) {
            val fullMatch = matcher.group(0) ?: ""
            val leftNum = matcher.group(1) ?: ""
            val op = matcher.group(2) ?: ""
            val rightNum = matcher.group(3) ?: ""
            val start = matcher.start()
            val end = matcher.end()

            val prevChar = if (start > 0) text[start - 1] else null
            val nextChar = text.getOrNull(end)
            val leftBlockedByKanji = leftNum.length == 1 && prevChar != null && isHanChar(prevChar) &&
                prevChar !in RANGE_LEFT_ALLOWED_KANJI_PREFIXES
            val isIndefinite = isPrecededByIndefinitePrefix(text, start) || leftBlockedByKanji
            val isLexicalRight = isLexicalCompoundAfterPrefix(rightNum, nextChar)

            val fLeft = formatNumeral(leftNum, allowMultiDotVersion = false, allowDaiji = false)
            val fRight = formatNumeral(rightNum, allowMultiDotVersion = false, allowDaiji = false)

            val action = JapaneseNumeralDecisionModel.evaluateConversionContext(
                NumeralConversionContextInput(
                    contextKind = NumeralContextKind.RATIO_OR_DIMENSION,
                    isInsideProtectedPhrase = false,
                    isValidNumeralParse = fLeft != null && fRight != null,
                    isIndefiniteQuantifier = isIndefinite,
                    hasInvalidCounterMorphology = false,
                    isLexicalHomograph = false,
                    isLexicalCompoundAfterPrefix = isLexicalRight
                )
            ).result

            if (action == NumeralConversionAction.CONVERT && fLeft != null && fRight != null) {
                val masked = masks.add("$fLeft$op$fRight")
                matcher.appendReplacement(sb, Matcher.quoteReplacement(masked))
            } else {
                matcher.appendReplacement(sb, Matcher.quoteReplacement(fullMatch))
            }
        }
        matcher.appendTail(sb)
        return sb.toString()
    }

    // =========================================================================
    // Guard Predicates
    // =========================================================================

    private fun isPrecededByIndefinitePrefix(text: String, matchStart: Int): Boolean {
        if (matchStart <= 0) return false
        val prev = text[matchStart - 1]
        if (prev == '何' || prev == '幾') return true
        if (prev == '数') {
            val stem = if (matchStart >= 2) text[matchStart - 2] else null
            return stem == null || stem !in METRIC_SUU_STEMS
        }
        return false
    }

    private fun isIndefiniteQuantifier(text: String, matchStart: Int, rawNum: String): Boolean {
        if (matchStart <= 0 || rawNum.isEmpty()) return false
        val prev = text[matchStart - 1]
        val isAllMultipliers = rawNum.all { it in "十百千万億兆" }
        if (!isAllMultipliers) return false

        if (prev == '何' || prev == '幾') return true
        if (prev == '数') {
            val hasLargeScale = rawNum.any { it in "万億兆" }
            if (hasLargeScale) return true
            val stem = if (matchStart >= 2) text[matchStart - 2] else null
            return stem == null || stem !in METRIC_SUU_STEMS
        }
        return false
    }

    private fun hasRangeLeftPrefixConflict(
        text: String,
        matchStart: Int,
        leftNum: String,
        rangeSep: String
    ): Boolean {
        if (matchStart <= 0) return false
        val prevChar = text[matchStart - 1]
        if (rangeSep == "から" && leftNum.length == 1 && isHanChar(prevChar) &&
            prevChar !in RANGE_LEFT_ALLOWED_KANJI_PREFIXES
        ) {
            return true
        }
        if (rangeSep == "から" && (prevChar in 'A'..'Z' || prevChar in 'a'..'z' || isKatakanaChar(prevChar))) {
            return true
        }
        return false
    }

    private fun hasInvalidCounterMorphology(
        text: String,
        matchStart: Int,
        matchEnd: Int,
        rawNum: String,
        unitStr: String
    ): Boolean {
        val nextChar = text.getOrNull(matchEnd)

        // ASCII unit right-boundary guard (e.g. avoid matching "m" in "5max")
        if (unitStr.isNotEmpty() && unitStr.first().let { it in 'a'..'z' || it in 'A'..'Z' }) {
            if (nextChar != null && (nextChar in 'a'..'z' || nextChar in 'A'..'Z')) {
                return true
            }
        }

        // Single-letter ASCII unit preceded by ASCII letter + single Kanji digit (e.g. S九L)
        if (unitStr in SINGLE_LETTER_ASCII_UNITS && rawNum.length == 1 && !rawNum.first().isDigit()) {
            val prev = if (matchStart > 0) text[matchStart - 1] else null
            if (prev != null && (prev in 'A'..'Z' || prev in 'a'..'z')) {
                return true
            }
        }

        if (nextChar != null) {
            when (unitStr) {
                "通" -> if (nextChar in "りるってし") return true
                "本" -> if (nextChar in "当来気質物格腰木松") return true
                "人" -> if (nextChar in "称物格間生材事類柄情旅芝前") return true
                "勝" -> if (nextChar in "手負利") return true
                "話" -> if (nextChar in "しすせそ題法術") return true
                "発" -> if (nextChar in "表見行生展信送言想売動射達掘揮") return true
                "点" -> if (nextChar in "検灯火滅滴描線字") return true
                "歳" -> if (rawNum == "万" || nextChar in "時末暮出入") return true
            }
        } else if (unitStr == "歳" && rawNum == "万") {
            return true
        }

        return false
    }

    private fun isLexicalHomograph(
        text: String,
        matchStart: Int,
        matchEnd: Int,
        rawNum: String,
        unitStr: String
    ): Boolean {
        val before = text.substring(0, matchStart)
        val after = text.substring(matchEnd)

        // 1. 十分 (じゅうぶん vs 10分)
        if (rawNum == "十" && (unitStr == "分" || unitStr == "分間")) {
            if (unitStr == "分間") return false
            val hasTemporalBefore = TEMPORAL_JUPPUN_BEFORE_CUES.any { before.endsWith(it) }
            val hasTemporalAfter = TEMPORAL_JUPPUN_AFTER_CUES.any { after.startsWith(it) }
            return !(hasTemporalBefore || hasTemporalAfter)
        }

        // 2. 一時 (いちじ vs 一時的 / 一時期 / 一時保存 / 一時停止 / 一時対応)
        if (rawNum == "一" && (unitStr == "時" || unitStr == "時半")) {
            if (unitStr == "時半") return false
            val hasClockBefore = CLOCK_ICHIJI_BEFORE_CUES.any { before.endsWith(it) }
            val hasClockAfter = CLOCK_ICHIJI_AFTER_CUES.any { after.startsWith(it) } ||
                SUB_MYRIAD_SPLIT_MINUTES.matcher(after).find()
            return !(hasClockBefore || hasClockAfter)
        }

        // 3. 一度 / 二度 (once/twice vs 1 degree / 2 degrees)
        if ((rawNum == "一" || rawNum == "二") && unitStr == "度") {
            val hasDegreeBefore = DEGREE_NUMERIC_BEFORE_CUES.any { before.contains(it) }
            val hasDegreeAfter = DEGREE_NUMERIC_AFTER_CUES.any { after.startsWith(it) }
            return !(hasDegreeBefore || hasDegreeAfter)
        }

        return false
    }

    private fun isLexicalCompoundAfterPrefix(rawNum: String, nextChar: Char?): Boolean {
        if (rawNum.length != 1 || nextChar == null) return false
        if (nextChar == 'つ') return true
        if (isHanChar(nextChar) && "$rawNum$nextChar" in LEXICAL_NUMERAL_KANJI_PREFIXES) {
            return true
        }
        return false
    }

    private fun isHanChar(ch: Char): Boolean {
        return ch in '\u4E00'..'\u9FFF' || ch in '\u3400'..'\u4DBF'
    }

    private fun isKatakanaChar(ch: Char): Boolean {
        return ch in '\u30A0'..'\u30FF'
    }

    private fun isSubMyriadNumeralChar(ch: Char): Boolean {
        return ch in '0'..'9' || ch in '０'..'９' || ch in "〇零一二三四五六七八九十百千"
    }

    // =========================================================================
    // Structured Parsing & DMN Style Formatting
    // =========================================================================

    fun isSingleSignificantDigit(n: Long): Boolean {
        if (n == 0L) return true
        if (n !in 1L..9999L) return false
        return n.toString().count { it != '0' } == 1
    }

    /**
     * Parses a Japanese numeral string into structured myriad chunks (兆, 億, 万, ones)
     * while enforcing strict place-value and myriad scale monotonicity.
     */
    fun parseMyriadDecomposition(
        s: String,
        allowDaiji: Boolean = false,
        requireExplicitMyriadPrefix: Boolean = true
    ): MyriadDecomposition? {
        if (s.isEmpty()) return null

        val hasArabicOrFullWidth = s.any { it in '0'..'9' || it in '０'..'９' }
        val normalized = normalizeDigits(s, allowDaiji)

        val hasMyriadMarker = normalized.any { it == '万' || it == '億' || it == '兆' }
        if (!hasMyriadMarker) {
            // Sub-myriad or pure positional digit string
            if (normalized.all { it in '0'..'9' }) {
                val isLeadingZero = normalized.length >= 2 && normalized.startsWith('0')
                val value = normalized.toLongOrNull() ?: return null
                return MyriadDecomposition(
                    onesChunk = if (value < 10000L) value else 0L,
                    hasMyriadUnit = false,
                    hasArabicOrFullWidthInput = hasArabicOrFullWidth,
                    isLeadingZeroPositionalCode = isLeadingZero,
                    rawNormalizedPositional = normalized
                )
            }
            val subVal = parseSubMyriadStrict(normalized) ?: return null
            return MyriadDecomposition(
                onesChunk = subVal,
                hasMyriadUnit = false,
                hasArabicOrFullWidthInput = hasArabicOrFullWidth,
                isLeadingZeroPositionalCode = false,
                rawNormalizedPositional = null
            )
        }

        // Strict myriad scale ordering: 兆 (3) > 億 (2) > 万 (1) > ones (0)
        var cho = 0L
        var oku = 0L
        var man = 0L
        var maxScaleSeen = 4
        var idx = 0
        var chunkStart = 0

        while (idx < normalized.length) {
            val ch = normalized[idx]
            val scaleRank = when (ch) {
                '兆' -> 3
                '億' -> 2
                '万' -> 1
                else -> 0
            }
            if (scaleRank > 0) {
                if (scaleRank >= maxScaleSeen) return null
                maxScaleSeen = scaleRank
                val chunkStr = normalized.substring(chunkStart, idx)
                val chunkVal = if (chunkStr.isEmpty()) {
                    if (requireExplicitMyriadPrefix) return null else 1L
                } else {
                    parseSubMyriadStrict(chunkStr) ?: return null
                }
                if (chunkVal == 0L) return null
                when (scaleRank) {
                    3 -> cho = chunkVal
                    2 -> oku = chunkVal
                    1 -> man = chunkVal
                }
                chunkStart = idx + 1
            }
            idx++
        }

        val tailStr = normalized.substring(chunkStart)
        val ones = if (tailStr.isEmpty()) {
            0L
        } else {
            parseSubMyriadStrict(tailStr) ?: return null
        }

        return MyriadDecomposition(
            choChunk = cho,
            okuChunk = oku,
            manChunk = man,
            onesChunk = ones,
            hasMyriadUnit = true,
            hasArabicOrFullWidthInput = hasArabicOrFullWidth,
            isLeadingZeroPositionalCode = false,
            rawNormalizedPositional = null
        )
    }

    /**
     * Formats a numeral string (including decimals, decimal myriads, leading-zero codes,
     * and optional multi-dot version numbers) using [JapaneseNumeralDecisionModel.numeralFormatStylePolicy].
     */
    fun formatNumeral(
        rawNum: String,
        allowMultiDotVersion: Boolean = false,
        allowDaiji: Boolean = false
    ): String? {
        if (rawNum.isEmpty()) return null

        val hasDotSeparator = rawNum.contains('点') || rawNum.contains('.') || rawNum.contains('．')
        if (hasDotSeparator) {
            return formatDecimalOrVersion(rawNum, allowMultiDotVersion, allowDaiji)
        }

        val decomp = parseMyriadDecomposition(rawNum, allowDaiji = allowDaiji) ?: return null

        val style = JapaneseNumeralDecisionModel.evaluateFormatStyle(
            NumeralFormatStyleInput(
                hasDecimalPoint = false,
                hasMyriadUnit = decomp.hasMyriadUnit,
                hasLargeScale = decomp.hasLargeScale,
                hasArabicOrFullWidthInput = decomp.hasArabicOrFullWidthInput,
                manChunk = decomp.manChunk,
                onesChunk = decomp.onesChunk,
                allNonZeroChunksSingleSigDigit = decomp.allNonZeroChunksSingleSigDigit,
                isLeadingZeroPositionalCode = decomp.isLeadingZeroPositionalCode
            )
        ).result

        return when (style) {
            NumeralFormatStyle.PRESERVE_KANJI_MYRIAD -> rawNum
            NumeralFormatStyle.ARABIC_POSITIONAL_ZERO_PADDED ->
                decomp.rawNormalizedPositional ?: rawNum
            NumeralFormatStyle.ARABIC_PLAIN -> {
                if (!decomp.hasMyriadUnit && decomp.rawNormalizedPositional != null) {
                    decomp.rawNormalizedPositional
                } else {
                    val total = decomp.choChunk * 1_000_000_000_000L +
                        decomp.okuChunk * 100_000_000L +
                        decomp.manChunk * 10_000L +
                        decomp.onesChunk
                    total.toString()
                }
            }
            NumeralFormatStyle.HYBRID_ARABIC_MYRIAD -> renderHybridMyriad(decomp)
        }
    }

    private fun formatDecimalOrVersion(
        rawNum: String,
        allowMultiDotVersion: Boolean,
        allowDaiji: Boolean
    ): String? {
        // Case 1: Decimal with trailing myriad scale (e.g. 二点五兆 -> 2.5兆, 2.5兆 -> 2.5兆)
        val lastCh = rawNum.last()
        if (lastCh == '万' || lastCh == '億' || lastCh == '兆') {
            val prefix = rawNum.dropLast(1)
            val dotCount = prefix.count { it == '点' || it == '.' || it == '．' }
            if (dotCount != 1) return null
            val parts = prefix.split('点', '.', '．', limit = 2)
            val intPart = formatSubMyriadSegment(parts[0], allowSubMyriad = true, allowDaiji = allowDaiji) ?: return null
            val fracPart = formatPositionalDigitsOnly(parts[1], allowDaiji = allowDaiji) ?: return null

            val style = JapaneseNumeralDecisionModel.evaluateFormatStyle(
                NumeralFormatStyleInput(
                    hasDecimalPoint = true,
                    hasMyriadUnit = true,
                    hasLargeScale = lastCh == '億' || lastCh == '兆',
                    hasArabicOrFullWidthInput = rawNum.any { it in '0'..'9' || it in '０'..'９' },
                    manChunk = 0L,
                    onesChunk = 0L,
                    allNonZeroChunksSingleSigDigit = false,
                    isLeadingZeroPositionalCode = false
                )
            ).result

            return when (style) {
                NumeralFormatStyle.PRESERVE_KANJI_MYRIAD -> rawNum
                else -> "$intPart.$fracPart$lastCh"
            }
        }

        // Case 2: Multi-dot semantic versions (e.g. v二点十点一 -> 2.10.1, Python三点十二 -> 3.12)
        val parts = rawNum.split('点', '.', '．')
        if (parts.size > 2 && !allowMultiDotVersion) return null
        if (parts.any { it.isEmpty() }) return null

        val renderedParts = mutableListOf<String>()
        for ((idx, part) in parts.withIndex()) {
            val rendered = if (idx == 0 || allowMultiDotVersion) {
                formatSubMyriadSegment(part, allowSubMyriad = true, allowDaiji = allowDaiji)
            } else {
                formatPositionalDigitsOnly(part, allowDaiji = allowDaiji)
            } ?: return null
            renderedParts.add(rendered)
        }
        return renderedParts.joinToString(".")
    }

    private fun formatSubMyriadSegment(
        s: String,
        allowSubMyriad: Boolean,
        allowDaiji: Boolean
    ): String? {
        if (s.isEmpty()) return null
        val normalized = normalizeDigits(s, allowDaiji)
        if (normalized.all { it in '0'..'9' }) {
            return normalized
        }
        if (!allowSubMyriad) return null
        val valLong = parseSubMyriadStrict(normalized) ?: return null
        return valLong.toString()
    }

    private fun formatPositionalDigitsOnly(s: String, allowDaiji: Boolean): String? {
        if (s.isEmpty()) return null
        val normalized = normalizeDigits(s, allowDaiji)
        if (!normalized.all { it in '0'..'9' }) return null
        return normalized
    }

    private fun renderHybridMyriad(decomp: MyriadDecomposition): String {
        val sb = StringBuilder()
        if (decomp.choChunk > 0L) sb.append(decomp.choChunk).append('兆')
        if (decomp.okuChunk > 0L) sb.append(decomp.okuChunk).append('億')
        if (decomp.manChunk > 0L) sb.append(decomp.manChunk).append('万')
        if (decomp.onesChunk > 0L || sb.isEmpty()) sb.append(decomp.onesChunk)
        return sb.toString()
    }

    private fun normalizeDigits(s: String, allowDaiji: Boolean): String {
        val sb = StringBuilder(s.length)
        for (ch in s) {
            val mapped = when (ch) {
                in '０'..'９' -> ('0'.code + (ch - '０')).toChar()
                '〇', '零' -> '0'
                '一' -> '1'
                '二' -> '2'
                '三' -> '3'
                '四' -> '4'
                '五' -> '5'
                '六' -> '6'
                '七' -> '7'
                '八' -> '8'
                '九' -> '9'
                '壱' -> if (allowDaiji) '1' else ch
                '弐' -> if (allowDaiji) '2' else ch
                '参' -> if (allowDaiji) '3' else ch
                '拾' -> if (allowDaiji) '十' else ch
                else -> ch
            }
            sb.append(mapped)
        }
        return sb.toString()
    }

    /**
     * Parses a normalized sub-myriad chunk (< 10000).
     * Allows either pure positional digits (e.g. "2026", "26", "01", "1234")
     * OR strict descending multiplicative notation (千 > 百 > 十 > single digit).
     */
    private fun parseSubMyriadStrict(normalized: String): Long? {
        if (normalized.isEmpty()) return null

        val hasMultiplier = normalized.any { it == '十' || it == '百' || it == '千' }
        if (!hasMultiplier) {
            if (!normalized.all { it in '0'..'9' }) return null
            return normalized.toLongOrNull()
        }

        var total = 0L
        var pendingDigit: Long? = null
        var maxUnitRankSeen = 4 // 3=千, 2=百, 1=十

        for (ch in normalized) {
            when (ch) {
                in '0'..'9' -> {
                    val d = (ch - '0').toLong()
                    // Once a multiplier has appeared or a digit is pending, reject multi-digit sequences
                    if (pendingDigit != null) return null
                    if (maxUnitRankSeen < 4 && d == 0L) return null
                    pendingDigit = d
                }
                '千' -> {
                    if (3 >= maxUnitRankSeen) return null
                    maxUnitRankSeen = 3
                    if (pendingDigit == 0L) return null
                    val factor = pendingDigit ?: 1L
                    total += factor * 1000L
                    pendingDigit = null
                }
                '百' -> {
                    if (2 >= maxUnitRankSeen) return null
                    maxUnitRankSeen = 2
                    if (pendingDigit == 0L) return null
                    val factor = pendingDigit ?: 1L
                    total += factor * 100L
                    pendingDigit = null
                }
                '十' -> {
                    if (1 >= maxUnitRankSeen) return null
                    maxUnitRankSeen = 1
                    if (pendingDigit == 0L) return null
                    val factor = pendingDigit ?: 1L
                    total += factor * 10L
                    pendingDigit = null
                }
                else -> return null
            }
        }
        if (pendingDigit != null) {
            total += pendingDigit
        }
        return total
    }

    /**
     * Converts a Kanji or full-width numeral string (with optional decimal point '点')
     * into a standard half-width Arabic numeral string.
     */
    fun convertKanjiOrFullWidthToArabic(numStr: String): String? {
        if (numStr.isEmpty()) return null

        if (numStr.contains("点")) {
            val parts = numStr.split("点", limit = 2)
            val integerVal = parseKanjiNumber(parts[0]) ?: return null
            val fractionalDigits = parts[1].map { kanjiDigitToChar(it) }
            if (fractionalDigits.any { it == null }) return null
            return "$integerVal.${fractionalDigits.joinToString("")}"
        }

        val parsedVal = parseKanjiNumber(numStr)
        return parsedVal?.toString()
    }

    private fun kanjiDigitToChar(ch: Char): Char? {
        return when (ch) {
            in '0'..'9' -> ch
            in '０'..'９' -> '0' + (ch - '０')
            '〇', '零' -> '0'
            '一', '壱' -> '1'
            '二', '弐' -> '2'
            '三', '参' -> '3'
            '四' -> '4'
            '五' -> '5'
            '六' -> '6'
            '七' -> '7'
            '八' -> '8'
            '九' -> '9'
            else -> null
        }
    }

    /**
     * Parses a Japanese Kanji numeral string (both positional and multiplicative notation) into a Long.
     */
    fun parseKanjiNumber(s: String): Long? {
        if (s.isEmpty()) return null
        if (s.all { it in '0'..'9' }) {
            return s.toLongOrNull()
        }
        val decomp = parseMyriadDecomposition(
            s,
            allowDaiji = true,
            requireExplicitMyriadPrefix = false
        ) ?: return null
        if (!decomp.hasMyriadUnit && decomp.rawNormalizedPositional != null) {
            return decomp.rawNormalizedPositional.toLongOrNull()
        }
        return decomp.choChunk * 1_000_000_000_000L +
            decomp.okuChunk * 100_000_000L +
            decomp.manChunk * 10_000L +
            decomp.onesChunk
    }

    // =========================================================================
    // IME Phonetic Kana Numeral Parsing & Candidate Generation
    // =========================================================================

    private val KANA_UNITS = mapOf(
        // Weight
        "きろ" to "キロ",
        "きろぐらむ" to "キログラム",
        "ぐらむ" to "グラム",
        "とん" to "トン",
        "みりぐらむ" to "ミリグラム",
        // Length
        "きろめーとる" to "キロメートル",
        "めーとる" to "メートル",
        "せんちめーとる" to "センチメートル",
        "せんち" to "センチ",
        "みりめーとる" to "ミリメートル",
        "みり" to "ミリ",
        // Year / Date
        "ねんだい" to "年代",
        "ねん" to "年",
        "がつ" to "月",
        "にち" to "日",
        // Time
        "じかん" to "時間",
        "にちかん" to "日間",
        "しゅうかん" to "週間",
        "かげつ" to "か月",
        "ねんかん" to "年間",
        "びょう" to "秒",
        "じ" to "時",
        "ふん" to "分",
        "ぷん" to "分",
        // Currency
        "えん" to "円",
        "どる" to "ドル",
        // Temperature
        "ど" to "度",
        // Area / Volume
        "へいほうめーとる" to "平方メートル",
        "りっとる" to "リットル",
        "みりりっとる" to "ミリリットル",
        // Ratio
        "ぱーせんと" to "パーセント",
        "わり" to "割",
        // Counters
        "こ" to "個",
        "ほん" to "本",
        "ぼん" to "本",
        "ぽん" to "本",
        "まい" to "枚",
        "だい" to "台",
        "さつ" to "冊",
        "つう" to "通",
        "かい" to "回",
        "がい" to "階",
        "にん" to "人",
        "ひき" to "匹",
        "びき" to "匹",
        "ぴき" to "匹",
        "さい" to "歳"
    )

    private val SORTED_KANA_UNITS = KANA_UNITS.keys.sortedByDescending { it.length }

    /**
     * Synthesizes Arabic numeral candidates from phonetic Kana readings
     * (e.g. "ごきろ" -> ["5キロ"], "にせんにじゅうろくねん" -> ["2026年"]).
     */
    fun generateNumeralCandidates(reading: String): List<ConversionCandidate> {
        if (reading.length < 2) return emptyList()

        val results = mutableListOf<ConversionCandidate>()

        // Try matching a unit suffix from the end of the reading
        for (kanaUnit in SORTED_KANA_UNITS) {
            if (reading.endsWith(kanaUnit) && reading.length > kanaUnit.length) {
                val numPart = reading.substring(0, reading.length - kanaUnit.length)
                val parsedNum = parseKanaToNumber(numPart) ?: continue
                val unitSurface = KANA_UNITS[kanaUnit] ?: kanaUnit

                // Primary half-width Arabic candidate
                results.add(
                    ConversionCandidate(
                        surface = "$parsedNum$unitSurface",
                        reading = reading,
                        isPrediction = false,
                        source = "numeral"
                    )
                )

                // Optional percentage symbol shortcut for パーセント
                if (kanaUnit == "ぱーせんと") {
                    results.add(
                        ConversionCandidate(
                            surface = "$parsedNum%",
                            reading = reading,
                            isPrediction = false,
                            source = "numeral"
                        )
                    )
                }

                // If found, stop checking shorter unit prefixes
                break
            }
        }

        return results
    }

    /**
     * Parses phonetic Kana numerals (up to 9999) into an integer.
     */
    fun parseKanaToNumber(s: String): Long? {
        if (s.isEmpty()) return null

        var rem = s
        var total = 0L

        // 1. Thousands (千の位)
        val thousandsMap = listOf(
            Pair("きゅうせん", 9000L),
            Pair("はっせん", 8000L),
            Pair("ななせん", 7000L),
            Pair("ろくせん", 6000L),
            Pair("ごせん", 5000L),
            Pair("よんせん", 4000L),
            Pair("さんぜん", 3000L),
            Pair("にせん", 2000L),
            Pair("いっせん", 1000L),
            Pair("せん", 1000L)
        )
        for ((k, v) in thousandsMap) {
            if (rem.startsWith(k)) {
                total += v
                rem = rem.substring(k.length)
                break
            }
        }

        // 2. Hundreds (百の位)
        val hundredsMap = listOf(
            Pair("きゅうひゃく", 900L),
            Pair("はっぴゃく", 800L),
            Pair("ななひゃく", 700L),
            Pair("ろっぴゃく", 600L),
            Pair("ごひゃく", 500L),
            Pair("よんひゃく", 400L),
            Pair("さんびゃく", 300L),
            Pair("にひゃく", 200L),
            Pair("いっぴゃく", 100L),
            Pair("ひゃく", 100L)
        )
        for ((k, v) in hundredsMap) {
            if (rem.startsWith(k)) {
                total += v
                rem = rem.substring(k.length)
                break
            }
        }

        // 3. Tens (十の位)
        val tensMap = listOf(
            Pair("きゅうじゅう", 90L), Pair("きゅうじゅっ", 90L), Pair("きゅうじっ", 90L),
            Pair("はちじゅう", 80L), Pair("はちじゅっ", 80L), Pair("はちじっ", 80L),
            Pair("ななじゅう", 70L), Pair("ななじゅっ", 70L), Pair("ななじっ", 70L),
            Pair("ろくじゅう", 60L), Pair("ろくじゅっ", 60L), Pair("ろくじっ", 60L),
            Pair("ごじゅう", 50L), Pair("ごじゅっ", 50L), Pair("ごじっ", 50L),
            Pair("よんじゅう", 40L), Pair("よんじゅっ", 40L), Pair("よんじっ", 40L),
            Pair("さんじゅう", 30L), Pair("さんじゅっ", 30L), Pair("さんじっ", 30L),
            Pair("にじゅう", 20L), Pair("にじゅっ", 20L), Pair("にじっ", 20L),
            Pair("じゅう", 10L), Pair("じゅっ", 10L), Pair("じっ", 10L)
        )
        for ((k, v) in tensMap) {
            if (rem.startsWith(k)) {
                total += v
                rem = rem.substring(k.length)
                break
            }
        }

        // 4. Units (一の位)
        val unitsMap = listOf(
            Pair("きゅう", 9L), Pair("く", 9L),
            Pair("はち", 8L), Pair("はっ", 8L),
            Pair("なな", 7L), Pair("しち", 7L),
            Pair("ろく", 6L), Pair("ろっ", 6L),
            Pair("ご", 5L),
            Pair("よん", 4L), Pair("し", 4L), Pair("よ", 4L),
            Pair("さん", 3L),
            Pair("に", 2L),
            Pair("いち", 1L), Pair("いっ", 1L),
            Pair("ぜろ", 0L), Pair("れい", 0L)
        )
        for ((k, v) in unitsMap) {
            if (rem.startsWith(k)) {
                total += v
                rem = rem.substring(k.length)
                break
            }
        }

        // If all characters in rem were parsed, return total
        if (rem.isEmpty() && total > 0L) {
            return total
        }

        return null
    }
}
