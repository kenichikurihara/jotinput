package com.example.myasr.context.kanakanji.domain

import java.time.LocalDate
import java.util.Locale

/**
 * Generates dynamic formatted date candidates for temporal readings such as "きょう".
 *
 * Produces two formats in order:
 * - Zero-padded slash format: `YYYY/MM/DD` (e.g., `2026/12/02`)
 * - Kanji format without zero-padding on month/day: `YYYY年M月D日` (e.g., `2026年12月2日`)
 */
object JapaneseDateCandidateGenerator {

    const val SOURCE_DATE = "date"
    private const val TRIGGER_READING_TODAY = "きょう"

    /**
     * Returns true when the normalized reading should produce today's date candidates.
     */
    fun isDateTriggerReading(normalizedReading: String): Boolean =
        normalizedReading == TRIGGER_READING_TODAY

    /**
     * Formats [date] as `YYYY/MM/DD` using ASCII digits regardless of default locale.
     */
    fun formatSlashDate(date: LocalDate): String =
        String.format(Locale.ROOT, "%04d/%02d/%02d", date.year, date.monthValue, date.dayOfMonth)

    /**
     * Formats [date] as `YYYY年M月D日` without zero-padding month or day.
     */
    fun formatKanjiDate(date: LocalDate): String =
        "${date.year}年${date.monthValue}月${date.dayOfMonth}日"

    /**
     * Generates today's date [ConversionCandidate] items for [normalizedReading] if triggered.
     */
    fun generateDateCandidates(
        normalizedReading: String,
        today: LocalDate = LocalDate.now()
    ): List<ConversionCandidate> {
        if (!isDateTriggerReading(normalizedReading)) return emptyList()
        return listOf(
            ConversionCandidate(
                surface = formatSlashDate(today),
                reading = normalizedReading,
                isPrediction = false,
                source = SOURCE_DATE
            ),
            ConversionCandidate(
                surface = formatKanjiDate(today),
                reading = normalizedReading,
                isPrediction = false,
                source = SOURCE_DATE
            )
        )
    }

    /**
     * Inserts [dateCandidates] right after leading exact user-dictionary entries, or after the
     * primary non-system Top-1 candidate (e.g., "今日") when no leading user entries exist,
     * deduplicating surfaces already present in [candidates].
     */
    fun insertDateCandidates(
        candidates: List<ConversionCandidate>,
        dateCandidates: List<ConversionCandidate>
    ): List<ConversionCandidate> {
        if (dateCandidates.isEmpty()) return candidates
        val seenSurfaces = candidates.mapTo(HashSet()) { it.surface }
        val toInsert = dateCandidates.filter { seenSurfaces.add(it.surface) }
        if (toInsert.isEmpty()) return candidates

        val leadingUserCount = candidates.takeWhile {
            (it.source == "user" || it.source == "user_english") && it.obsPenalty == 0.0f
        }.size
        val insertAt = when {
            leadingUserCount > 0 -> leadingUserCount
            candidates.isNotEmpty() && candidates[0].source != "system" -> 1
            else -> 0
        }
        return candidates.subList(0, insertAt) + toInsert + candidates.subList(insertAt, candidates.size)
    }
}
