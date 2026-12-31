package com.example.myasr.context.speech.domain

import java.util.Locale

/**
 * Pure domain Inverse Text Normalization (ITN) and finalized-utterance Punctuation/Casing (PnC)
 * post-processor for English ASR outputs (Parakeet TDT-CTC 110M).
 *
 * Strictly zero Android / infrastructure dependencies and strictly idempotent across repeated
 * streaming formatting passes. Terminal punctuation is only restored when [normalize] is called
 * with `isFinal = true` so in-flight streaming partials never freeze premature periods.
 */
object EnglishItnNormalizer {

    private val TOKEN_REGEX = Regex("^([A-Za-z0-9'\\-]+)([.,!?;:]*)$")
    private val WHITESPACE_REGEX = Regex("\\s+")
    private val STARTS_WITH_DIGIT_REGEX = Regex("^\\d")

    private val LEADING_DISCOURSE_REGEX = Regex(
        "^(?:wait|oh|hey|well|actually|excuse me|by the way|sorry)[,\\s]+",
        RegexOption.IGNORE_CASE
    )
    private val NEGATIVE_IMPERATIVE_REGEX = Regex(
        "^(?:don't|do not)\\s+(?:worry|forget|hesitate|miss|be|let)\\b",
        RegexOption.IGNORE_CASE
    )
    private val WISH_IMPERATIVE_REGEX = Regex(
        "^have\\s+(?:a|an|some|fun|good)\\b",
        RegexOption.IGNORE_CASE
    )
    private val EXCLAMATION_WHAT_A_REGEX = Regex("^what\\s+a\\b", RegexOption.IGNORE_CASE)
    private val WH_QUESTION_REGEX = Regex("^(?:who|what|where|when|why|how)\\b", RegexOption.IGNORE_CASE)
    private val AUX_INVERSION_REGEX = Regex(
        "^(?:are|is|was|were|do|does|did|can|could|would|will|should|have|has|had|may|might|" +
            "isn't|aren't|wasn't|weren't|didn't|doesn't|don't|won't|wouldn't|couldn't|shouldn't|" +
            "haven't|hasn't)\\s+" +
            "(?:you|we|they|he|she|it|i|there|this|that|these|those|the|a|an|my|your|our|" +
            "any|anyone|anybody|someone|everyone)\\b",
        RegexOption.IGNORE_CASE
    )

    private val UNITS: Map<String, Long> = mapOf(
        "zero" to 0L, "one" to 1L, "two" to 2L, "three" to 3L, "four" to 4L, "five" to 5L,
        "six" to 6L, "seven" to 7L, "eight" to 8L, "nine" to 9L, "ten" to 10L,
        "eleven" to 11L, "twelve" to 12L, "thirteen" to 13L, "fourteen" to 14L, "fifteen" to 15L,
        "sixteen" to 16L, "seventeen" to 17L, "eighteen" to 18L, "nineteen" to 19L
    )

    private val TENS: Map<String, Long> = mapOf(
        "twenty" to 20L, "thirty" to 30L, "forty" to 40L, "fifty" to 50L,
        "sixty" to 60L, "seventy" to 70L, "eighty" to 80L, "ninety" to 90L
    )

    private val SCALES: Map<String, Long> = mapOf(
        "hundred" to 100L,
        "thousand" to 1_000L,
        "million" to 1_000_000L,
        "billion" to 1_000_000_000L
    )

    private val MAGNITUDE_WORDS = setOf("million", "billion", "trillion")

    private val ORDINALS: Map<String, Pair<Int, String>> = mapOf(
        "first" to (1 to "st"), "second" to (2 to "nd"), "third" to (3 to "rd"),
        "fourth" to (4 to "th"), "fifth" to (5 to "th"), "sixth" to (6 to "th"),
        "seventh" to (7 to "th"), "eighth" to (8 to "th"), "ninth" to (9 to "th"),
        "tenth" to (10 to "th"), "eleventh" to (11 to "th"), "twelfth" to (12 to "th"),
        "thirteenth" to (13 to "th"), "fourteenth" to (14 to "th"), "fifteenth" to (15 to "th"),
        "sixteenth" to (16 to "th"), "seventeenth" to (17 to "th"), "eighteenth" to (18 to "th"),
        "nineteenth" to (19 to "th"), "twentieth" to (20 to "th"), "thirtieth" to (30 to "th")
    )

    private val MONTHS: Map<String, String> = mapOf(
        "january" to "January", "february" to "February", "march" to "March",
        "april" to "April", "may" to "May", "june" to "June",
        "july" to "July", "august" to "August", "september" to "September",
        "october" to "October", "november" to "November", "december" to "December"
    )

    private val DATE_PREPOSITIONS = setOf("in", "on", "by", "of", "since", "until", "from", "next", "last")
    private val ID_PREFIX_WORDS = setOf("number", "account", "id", "code")
    private val SENTENCE_END_CHARS = setOf('.', '?', '!', '\n')
    private val TERMINAL_PUNCT_CHARS = setOf('.', '?', '!', ':', ';')

    private val UNIT_FOLLOWERS = setOf(
        "bedroom", "bedrooms", "bathroom", "bathrooms", "hour", "hours", "minute", "minutes",
        "second", "seconds", "day", "days", "week", "weeks", "month", "months", "year", "years",
        "quarter", "quarters", "core", "cores", "cpu", "kilogram", "kilograms", "pound", "pounds",
        "mile", "miles", "kilometer", "kilometers", "degree", "degrees", "megabyte", "megabytes",
        "gigabyte", "gigabytes", "ms", "mbps", "mvps", "khz", "yen", "sample", "samples",
        "page", "pages", "diagram", "diagrams", "case", "cases", "warning", "warnings",
        "copy", "copies", "response", "responses", "request", "requests", "engineer", "engineers",
        "square", "consecutive", "potential", "technical", "evaluation", "annual"
    )

    private val ORDINAL_FOLLOWERS = setOf(
        "anniversary", "century", "floor", "grade", "edition", "quarter", "birthday"
    )

    private data class CardinalResult(val value: Long, val nextIdx: Int)
    private data class DecimalResult(val decimalText: String?, val nextIdx: Int, val isDecimal: Boolean, val intValue: Long)
    private data class YearResult(val yearText: String, val nextIdx: Int)
    private data class OrdinalResult(val value: Int, val formatted: String, val nextIdx: Int)

    fun normalize(
        text: String,
        contextBefore: String = "",
        applyItn: Boolean = true,
        isFinal: Boolean = false
    ): String {
        val collapsed = text.trim().replace(WHITESPACE_REGEX, " ")
        if (collapsed.isEmpty()) return ""

        val rawTokens = collapsed.split(" ")
        val words = ArrayList<String>(rawTokens.size)
        val puncts = ArrayList<String>(rawTokens.size)
        for (rt in rawTokens) {
            val match = TOKEN_REGEX.matchEntire(rt)
            if (match != null) {
                words.add(match.groupValues[1])
                puncts.add(match.groupValues[2])
            } else {
                words.add(rt)
                puncts.add("")
            }
        }

        val normalizedBody = if (applyItn) {
            applyEnglishItn(words, puncts)
        } else {
            collapsed
        }

        var result = capitalizeSentenceStart(normalizedBody, contextBefore)

        if (isFinal && rawTokens.size >= 2) {
            if (result.endsWith(",")) {
                result = result.dropLast(1).trimEnd()
            }
            if (result.isNotEmpty() && result.last() !in TERMINAL_PUNCT_CHARS) {
                result += if (isInterrogative(result)) "?" else "."
            }
        }

        return result
    }

    private fun applyEnglishItn(words: List<String>, puncts: List<String>): String {
        val out = ArrayList<String>(words.size)
        val n = words.size
        var i = 0

        while (i < n) {
            val wl = words[i].lowercase(Locale.ROOT)

            // Rule 1a: Spoken currency "dollar <num>[ million|billion]"
            if (wl == "dollar" && puncts[i].isEmpty() && i + 1 < n) {
                val dec = parseDecimal(words, i + 1)
                if (dec != null) {
                    val numStr = if (dec.isDecimal) dec.decimalText!! else formatInt(dec.intValue, isId = false)
                    out.add("$$numStr${puncts[dec.nextIdx - 1]}")
                    i = dec.nextIdx
                    continue
                }
            }

            // Rule 2: Calendar dates & month capitalization (guard modal "may")
            val monthCap = MONTHS[wl]
            if (monthCap != null) {
                val isMayModal = wl == "may"
                val allowMonth = if (!isMayModal) {
                    true
                } else {
                    val prevL = if (i > 0) words[i - 1].lowercase(Locale.ROOT) else ""
                    val hasOrdNext = puncts[i].isEmpty() && i + 1 < n && parseOrdinal(words, i + 1) != null
                    val hasYearNext = puncts[i].isEmpty() && i + 1 < n && parseYear(words, i + 1) != null
                    hasOrdNext || hasYearNext || prevL in DATE_PREPOSITIONS
                }
                if (allowMonth) {
                    if (puncts[i].isEmpty() && i + 1 < n) {
                        val ord = parseOrdinal(words, i + 1)
                        if (ord != null && ord.value in 1..31) {
                            val ordPunct = puncts[ord.nextIdx - 1]
                            if (ord.nextIdx < n && (ordPunct.isEmpty() || ordPunct == ",")) {
                                val yr = parseYear(words, ord.nextIdx)
                                if (yr != null) {
                                    out.add("$monthCap ${ord.formatted}$ordPunct ${yr.yearText}${puncts[yr.nextIdx - 1]}")
                                    i = yr.nextIdx
                                    continue
                                }
                            }
                            out.add("$monthCap ${ord.formatted}$ordPunct")
                            i = ord.nextIdx
                            continue
                        }
                        val yr = parseYear(words, i + 1)
                        if (yr != null) {
                            out.add("$monthCap ${yr.yearText}${puncts[yr.nextIdx - 1]}")
                            i = yr.nextIdx
                            continue
                        }
                    }
                    out.add("$monthCap${puncts[i]}")
                    i++
                    continue
                }
            }

            // Rule 3: Clock times ("eight zero zero AM", "eight oh five AM", "three thirty PM")
            val hourVal = UNITS[wl]
            if (hourVal != null && hourVal in 1L..12L && puncts[i].isEmpty() && i + 2 < n) {
                val next1 = words[i + 1].lowercase(Locale.ROOT)
                val next2 = words[i + 2].lowercase(Locale.ROOT)
                if (next1 == "zero" && next2 == "zero" && i + 3 < n) {
                    val amPm = words[i + 3].uppercase(Locale.ROOT)
                    if (amPm == "AM" || amPm == "PM") {
                        out.add("$hourVal:00 $amPm${puncts[i + 3]}")
                        i += 4
                        continue
                    }
                }
                val ohDigit = UNITS[next2]
                if (next1 == "oh" && ohDigit != null && ohDigit in 1L..9L && i + 3 < n) {
                    val amPm = words[i + 3].uppercase(Locale.ROOT)
                    if (amPm == "AM" || amPm == "PM") {
                        out.add("$hourVal:0$ohDigit $amPm${puncts[i + 3]}")
                        i += 4
                        continue
                    }
                }
                val minCard = parseCardinal(words, i + 1)
                if (minCard != null && minCard.value in 10L..59L && minCard.nextIdx < n) {
                    val amPm = words[minCard.nextIdx].uppercase(Locale.ROOT)
                    if (amPm == "AM" || amPm == "PM") {
                        val minStr = minCard.value.toString().padStart(2, '0')
                        out.add("$hourVal:$minStr $amPm${puncts[minCard.nextIdx]}")
                        i = minCard.nextIdx + 1
                        continue
                    }
                }
            }

            // Rule 4: Signed negative number ("minus <num>")
            if (wl == "minus" && puncts[i].isEmpty() && i + 1 < n) {
                val dec = parseDecimal(words, i + 1)
                if (dec != null) {
                    val numStr = if (dec.isDecimal) dec.decimalText!! else formatInt(dec.intValue, isId = false)
                    out.add("-$numStr${puncts[dec.nextIdx - 1]}")
                    i = dec.nextIdx
                    continue
                }
            }

            // Rules 1b, 5, 6: Currency plural "dollars", Percent, Decimals, IDs, Ranges, Cardinals
            val dec = parseDecimal(words, i)
            if (dec != null) {
                val nextIdx = dec.nextIdx
                if (nextIdx < n && puncts[nextIdx - 1].isEmpty()) {
                    val nextL = words[nextIdx].lowercase(Locale.ROOT)
                    // Rule 1b: "<num> dollars" (plural only)
                    if (nextL == "dollars") {
                        val numStr = if (dec.isDecimal) dec.decimalText!! else formatInt(dec.intValue, isId = false)
                        out.add("$$numStr${puncts[nextIdx]}")
                        i = nextIdx + 1
                        continue
                    }
                    // Rule 5: "<num> percent" or "<num> per cent"
                    if (nextL == "percent") {
                        val numStr = if (dec.isDecimal) dec.decimalText!! else formatInt(dec.intValue, isId = false)
                        out.add("$numStr%${puncts[nextIdx]}")
                        i = nextIdx + 1
                        continue
                    }
                    if (nextL == "per" && nextIdx + 1 < n && words[nextIdx + 1].lowercase(Locale.ROOT) == "cent") {
                        val numStr = if (dec.isDecimal) dec.decimalText!! else formatInt(dec.intValue, isId = false)
                        out.add("$numStr%${puncts[nextIdx + 1]}")
                        i = nextIdx + 2
                        continue
                    }
                }
                if (dec.isDecimal) {
                    out.add("${dec.decimalText!!}${puncts[nextIdx - 1]}")
                    i = nextIdx
                    continue
                }
                val nextL = if (nextIdx < n) words[nextIdx].lowercase(Locale.ROOT) else ""
                val prevL = if (i > 0) words[i - 1].lowercase(Locale.ROOT) else ""
                val isId = prevL in ID_PREFIX_WORDS
                val isRangeStart = nextL == "to" && nextIdx + 1 < n && parseCardinal(words, nextIdx + 1) != null
                val isRangeEnd = prevL == "to" && out.isNotEmpty() && STARTS_WITH_DIGIT_REGEX.containsMatchIn(out.last())
                val isUnitBound = dec.intValue >= 2L && nextL in UNIT_FOLLOWERS
                if (isId || dec.intValue >= 21L || isRangeStart || isRangeEnd || isUnitBound) {
                    out.add("${formatInt(dec.intValue, isId = isId)}${puncts[nextIdx - 1]}")
                    i = nextIdx
                    continue
                }
            }

            // Rule 7: Ordinals (compound >= 21st or followed by anniversary/century/floor/etc.)
            val ord = parseOrdinal(words, i)
            if (ord != null) {
                val nextL = if (ord.nextIdx < n) words[ord.nextIdx].lowercase(Locale.ROOT) else ""
                if (ord.value >= 21 || nextL in ORDINAL_FOLLOWERS) {
                    out.add("${ord.formatted}${puncts[ord.nextIdx - 1]}")
                    i = ord.nextIdx
                    continue
                }
            }

            out.add("${words[i]}${puncts[i]}")
            i++
        }

        return out.joinToString(" ")
    }

    private fun parseCardinal(words: List<String>, startIdx: Int): CardinalResult? {
        val n = words.size
        var i = startIdx
        var total = 0L
        var current = 0L
        var hasVal = false

        while (i < n) {
            val w = words[i].lowercase(Locale.ROOT)
            if (w == "and" && hasVal && current >= 100L && i + 1 < n) {
                val nextW = words[i + 1].lowercase(Locale.ROOT)
                if (nextW in UNITS || nextW in TENS) {
                    i++
                    continue
                }
            }
            val unitVal = UNITS[w]
            if (unitVal != null) {
                val rem = current % 100L
                if (hasVal && rem in 1L..19L) break
                if (hasVal && current in 1L..19L) break
                current += unitVal
                hasVal = true
                i++
                continue
            }
            val tensVal = TENS[w]
            if (tensVal != null) {
                if (hasVal && (current % 100L) != 0L) break
                current += tensVal
                hasVal = true
                i++
                continue
            }
            if (w == "hundred") {
                if (!hasVal) break
                current = if (current == 0L) 100L else current * 100L
                i++
                continue
            }
            val scaleVal = SCALES[w]
            if (scaleVal != null && w != "hundred") {
                if (!hasVal) break
                val mult = if (current == 0L) 1L else current
                total += mult * scaleVal
                current = 0L
                i++
                continue
            }
            break
        }

        return if (hasVal) CardinalResult(total + current, i) else null
    }

    private fun parseDecimal(words: List<String>, startIdx: Int): DecimalResult? {
        val base = parseCardinal(words, startIdx) ?: return null
        val n = words.size
        var j = base.nextIdx
        if (j + 1 < n && words[j].lowercase(Locale.ROOT) == "point") {
            var k = j + 1
            val frac = StringBuilder()
            while (k < n) {
                val digit = UNITS[words[k].lowercase(Locale.ROOT)]
                if (digit != null && digit in 0L..9L) {
                    frac.append(digit)
                    k++
                } else {
                    break
                }
            }
            if (frac.isNotEmpty()) {
                var magnitude: String? = null
                if (k < n) {
                    val mag = words[k].lowercase(Locale.ROOT)
                    if (mag in MAGNITUDE_WORDS) {
                        magnitude = mag
                        k++
                    }
                }
                val intStr = formatInt(base.value, isId = false)
                val formatted = if (magnitude != null) {
                    "$intStr.$frac $magnitude"
                } else {
                    "$intStr.$frac"
                }
                return DecimalResult(formatted, k, true, base.value)
            }
        }
        return DecimalResult(null, j, false, base.value)
    }

    private fun parseYear(words: List<String>, startIdx: Int): YearResult? {
        val n = words.size
        if (startIdx + 1 >= n) return null
        val w0 = words[startIdx].lowercase(Locale.ROOT)
        if ((w0 == "eighteen" || w0 == "nineteen" || w0 == "twenty") &&
            words[startIdx + 1].lowercase(Locale.ROOT) == "hundred"
        ) {
            val century = UNITS[w0] ?: TENS[w0] ?: return null
            val rest = parseCardinal(words, startIdx + 2) ?: return null
            if (rest.value in 1L..99L) {
                return YearResult((century * 100L + rest.value).toString(), rest.nextIdx)
            }
        }
        if (w0 == "nineteen" || w0 == "twenty") {
            val century = if (w0 == "nineteen") 19L else 20L
            val rest = parseCardinal(words, startIdx + 1) ?: return null
            if (rest.value in 10L..99L) {
                return YearResult((century * 100L + rest.value).toString(), rest.nextIdx)
            }
        }
        if (w0 == "two" && words[startIdx + 1].lowercase(Locale.ROOT) == "thousand") {
            val c = parseCardinal(words, startIdx) ?: return null
            if (c.value in 2000L..2029L) {
                return YearResult(c.value.toString(), c.nextIdx)
            }
        }
        return null
    }

    private fun parseOrdinal(words: List<String>, startIdx: Int): OrdinalResult? {
        val n = words.size
        val w0 = words[startIdx].lowercase(Locale.ROOT)
        ORDINALS[w0]?.let { (value, suffix) ->
            return OrdinalResult(value, "$value$suffix", startIdx + 1)
        }
        val tensVal = TENS[w0]
        if (tensVal != null && startIdx + 1 < n) {
            val unitOrd = ORDINALS[words[startIdx + 1].lowercase(Locale.ROOT)]
            if (unitOrd != null && unitOrd.first in 1..9) {
                val combined = tensVal.toInt() + unitOrd.first
                return OrdinalResult(combined, "$combined${unitOrd.second}", startIdx + 2)
            }
        }
        return null
    }

    private fun formatInt(value: Long, isId: Boolean): String {
        if (isId || (value > -1000L && value < 1000L)) {
            return value.toString()
        }
        return String.format(Locale.US, "%,d", value)
    }

    private fun capitalizeSentenceStart(text: String, contextBefore: String): String {
        if (text.isEmpty() || text[0] !in 'a'..'z') return text
        val trimmedCtx = contextBefore.trimEnd()
        val atSentenceStart = trimmedCtx.isEmpty() || trimmedCtx.last() in SENTENCE_END_CHARS
        return if (atSentenceStart) {
            text[0].uppercaseChar() + text.substring(1)
        } else {
            text
        }
    }

    fun isInterrogative(sentence: String): Boolean {
        var remaining = sentence.trim()
        while (true) {
            val stripped = LEADING_DISCOURSE_REGEX.replaceFirst(remaining, "")
            if (stripped == remaining) break
            remaining = stripped.trimStart()
        }
        if (remaining.isEmpty()) return false
        if (NEGATIVE_IMPERATIVE_REGEX.containsMatchIn(remaining)) return false
        if (WISH_IMPERATIVE_REGEX.containsMatchIn(remaining)) return false
        if (EXCLAMATION_WHAT_A_REGEX.containsMatchIn(remaining)) return false
        return WH_QUESTION_REGEX.containsMatchIn(remaining) ||
            AUX_INVERSION_REGEX.containsMatchIn(remaining)
    }
}
