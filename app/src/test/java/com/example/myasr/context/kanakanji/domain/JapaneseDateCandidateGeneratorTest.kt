package com.example.myasr.context.kanakanji.domain

import com.example.myasr.context.reranking.infrastructure.LlmReranker
import com.example.myasr.context.vocabulary.domain.DictionaryEntry
import com.example.myasr.context.vocabulary.domain.Priority
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.util.Locale

class JapaneseDateCandidateGeneratorTest {

    private fun createEngineWithBaseDict(today: LocalDate): KanaKanjiEngine {
        val tsvFile = listOf(
            File("src/test/resources/mozc/base_dictionary.tsv"),
            File("app/src/test/resources/mozc/base_dictionary.tsv"),
            File("tools/mozc_dict/base_dictionary.tsv"),
            File("../tools/mozc_dict/base_dictionary.tsv")
        ).firstOrNull { it.exists() }
        requireNotNull(tsvFile) { "base_dictionary.tsv not found for test" }

        return KanaKanjiEngine(null).apply {
            currentDateProvider = { today }
            tsvFile.inputStream().use { stream ->
                initializeWithStream(stream)
            }
        }
    }

    @Test
    fun `formats slash and kanji dates accurately across dates and non-Latin locales`() {
        val dec2 = LocalDate.of(2026, 12, 2)
        assertEquals("2026/12/02", JapaneseDateCandidateGenerator.formatSlashDate(dec2))
        assertEquals("2026年12月2日", JapaneseDateCandidateGenerator.formatKanjiDate(dec2))

        val jan5 = LocalDate.of(2026, 1, 5)
        assertEquals("2026/01/05", JapaneseDateCandidateGenerator.formatSlashDate(jan5))
        assertEquals("2026年1月5日", JapaneseDateCandidateGenerator.formatKanjiDate(jan5))

        val mar15 = LocalDate.of(2026, 3, 15)
        assertEquals("2026/03/15", JapaneseDateCandidateGenerator.formatSlashDate(mar15))
        assertEquals("2026年3月15日", JapaneseDateCandidateGenerator.formatKanjiDate(mar15))

        val leapDay = LocalDate.of(2028, 2, 29)
        assertEquals("2028/02/29", JapaneseDateCandidateGenerator.formatSlashDate(leapDay))
        assertEquals("2028年2月29日", JapaneseDateCandidateGenerator.formatKanjiDate(leapDay))

        val originalLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale("ar", "EG"))
            val generated = JapaneseDateCandidateGenerator.generateDateCandidates("きょう", dec2)
            assertEquals(listOf("2026/12/02", "2026年12月2日"), generated.map { it.surface })
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun `trigger selectivity only activates on exact normalized reading kyou`() {
        val today = LocalDate.of(2026, 12, 2)
        val nonTriggerReadings = listOf("きょ", "きょうは", "とうきょう", "きよう", "あした", "きのう", "")
        for (reading in nonTriggerReadings) {
            assertFalse("Reading '$reading' should not trigger date candidates", JapaneseDateCandidateGenerator.isDateTriggerReading(reading))
            assertTrue(
                "Reading '$reading' should produce no date candidates",
                JapaneseDateCandidateGenerator.generateDateCandidates(reading, today).isEmpty()
            )
        }

        val engine = createEngineWithBaseDict(today)
        val katakanaCands = engine.getBaseCandidates("キョウ")
        assertTrue(katakanaCands.any { it.surface == "2026/12/02" && it.source == JapaneseDateCandidateGenerator.SOURCE_DATE })
        assertTrue(katakanaCands.any { it.surface == "2026年12月2日" && it.source == JapaneseDateCandidateGenerator.SOURCE_DATE })

        val trimmedCands = engine.getBaseCandidates(" きょう ")
        assertTrue(trimmedCands.any { it.surface == "2026/12/02" && it.source == JapaneseDateCandidateGenerator.SOURCE_DATE })
        assertTrue(trimmedCands.any { it.surface == "2026年12月2日" && it.source == JapaneseDateCandidateGenerator.SOURCE_DATE })
    }

    @Test
    fun `places date candidates behind primary candidate, handles user dict, dedups, and works with empty dict or context`() {
        val today = LocalDate.of(2026, 12, 2)
        val engine = createEngineWithBaseDict(today)

        val baseCands = engine.getBaseCandidates("きょう")
        assertTrue("Expected at least 3 candidates for 'きょう', got: ${baseCands.map { it.surface }}", baseCands.size >= 3)
        assertEquals("今日", baseCands[0].surface)
        assertEquals("2026/12/02", baseCands[1].surface)
        assertEquals(JapaneseDateCandidateGenerator.SOURCE_DATE, baseCands[1].source)
        assertEquals("きょう", baseCands[1].reading)
        assertFalse(baseCands[1].isPrediction)
        assertEquals("2026年12月2日", baseCands[2].surface)
        assertEquals(JapaneseDateCandidateGenerator.SOURCE_DATE, baseCands[2].source)
        assertEquals("きょう", baseCands[2].reading)
        assertFalse(baseCands[2].isPrediction)

        val contextCands = engine.getBaseCandidates("きょう", "締切は")
        assertTrue(contextCands.any { it.surface == "2026/12/02" && it.source == JapaneseDateCandidateGenerator.SOURCE_DATE })
        assertTrue(contextCands.any { it.surface == "2026年12月2日" && it.source == JapaneseDateCandidateGenerator.SOURCE_DATE })

        // User dictionary entry for 'きょう' -> '恭' stays Rank 1, dates appear at Ranks 2 & 3, and '今日' remains present
        engine.syncUserDictionary(
            listOf(
                DictionaryEntry(
                    id = "u1",
                    word = "恭",
                    reading = "きょう",
                    priority = Priority.HIGH,
                    isEnabled = true
                )
            )
        )
        val withUserCands = engine.getBaseCandidates("きょう")
        assertEquals("恭", withUserCands[0].surface)
        assertEquals("2026/12/02", withUserCands[1].surface)
        assertEquals("2026年12月2日", withUserCands[2].surface)
        assertTrue(withUserCands.any { it.surface == "今日" })

        // Deduplicates if user dictionary already contains one of the date surfaces
        engine.syncUserDictionary(
            listOf(
                DictionaryEntry(
                    id = "u2",
                    word = "2026/12/02",
                    reading = "きょう",
                    priority = Priority.HIGH,
                    isEnabled = true
                )
            )
        )
        val dedupedCands = engine.getBaseCandidates("きょう")
        assertEquals(1, dedupedCands.count { it.surface == "2026/12/02" })
        assertEquals("2026/12/02", dedupedCands[0].surface)
        assertEquals("2026年12月2日", dedupedCands[1].surface)

        // System-only fallback list places date candidates at index 0 & 1 ahead of katakana fallbacks
        val systemOnly = listOf(
            ConversionCandidate(surface = "キョウ", reading = "きょう", isPrediction = false, source = "system"),
            ConversionCandidate(surface = "ｷｮｳ", reading = "きょう", isPrediction = false, source = "system")
        )
        val insertedSystemOnly = JapaneseDateCandidateGenerator.insertDateCandidates(
            systemOnly,
            JapaneseDateCandidateGenerator.generateDateCandidates("きょう", today)
        )
        assertEquals(listOf("2026/12/02", "2026年12月2日", "キョウ", "ｷｮｳ"), insertedSystemOnly.map { it.surface })

        // Empty dictionary (no base dictionary loaded) places date candidates ahead of system katakana fallbacks
        val emptyEngine = KanaKanjiEngine(null).apply {
            currentDateProvider = { today }
            registerCanonicalVocabulary()
        }
        val emptyDictSurfaces = emptyEngine.getBaseCandidates("きょう").map { it.surface }
        val slashIdx = emptyDictSurfaces.indexOf("2026/12/02")
        val kanjiIdx = emptyDictSurfaces.indexOf("2026年12月2日")
        val katakanaIdx = emptyDictSurfaces.indexOf("キョウ")
        val halfWidthIdx = emptyDictSurfaces.indexOf("ｷｮｳ")
        assertTrue("Expected slash date before katakana fallbacks: $emptyDictSurfaces", slashIdx in 0 until katakanaIdx)
        assertEquals(slashIdx + 1, kanjiIdx)
        assertTrue("Expected kanji date before half-width katakana: $emptyDictSurfaces", kanjiIdx < halfWidthIdx)
    }

    @Test
    fun `midnight rollover refreshes cached date candidates without manual cache clear`() {
        var fakeDate = LocalDate.of(2026, 12, 2)
        val engine = createEngineWithBaseDict(fakeDate).apply {
            currentDateProvider = { fakeDate }
        }

        val day1Surfaces = engine.getBaseCandidates("きょう").map { it.surface }
        assertTrue("2026/12/02" in day1Surfaces)
        assertTrue("2026年12月2日" in day1Surfaces)

        fakeDate = LocalDate.of(2026, 12, 3)
        val day2Surfaces = engine.getBaseCandidates("きょう").map { it.surface }
        assertTrue("2026/12/03" in day2Surfaces)
        assertTrue("2026年12月3日" in day2Surfaces)
        assertFalse("2026/12/02" in day2Surfaces)
        assertFalse("2026年12月2日" in day2Surfaces)
    }

    @Test
    fun `committing a date candidate does not pollute unigram history or displace 今日`() {
        val today = LocalDate.of(2026, 12, 2)
        val engine = createEngineWithBaseDict(today)

        val dateCand = engine.getBaseCandidates("きょう").first { it.surface == "2026/12/02" }
        engine.commitCandidate(dateCand)

        assertFalse(engine.getHistorySnapshot().containsKey("きょう:2026/12/02"))
        val afterCommit = engine.getBaseCandidates("きょう")
        assertEquals("今日", afterCommit[0].surface)
        assertEquals("2026/12/02", afterCommit[1].surface)
        assertEquals("2026年12月2日", afterCommit[2].surface)
    }

    @Test
    fun `SLM rerank preserves both date formats at indices 1 and 2 regardless of which candidate wins Top-1`() {
        val today = LocalDate.of(2026, 12, 2)
        val dateCands = JapaneseDateCandidateGenerator.generateDateCandidates("きょう", today)
        val scorablePool = listOf(
            ConversionCandidate(surface = "今日", reading = "きょう", source = "base", dictCost = 121),
            ConversionCandidate(surface = "京", reading = "きょう", source = "base", dictCost = 3500),
            ConversionCandidate(surface = "教", reading = "きょう", source = "base", dictCost = 4254)
        )

        // Case A: "今日" wins SLM Top-1
        val scoresTodayTop = floatArrayOf(2.1f, 7.5f, 8.2f)
        val rerankedTodayTop = LlmReranker.scoreAndRankPool(
            topPool = scorablePool,
            scores = scoresTodayTop,
            currentShownTop1 = null,
            weightAlpha = 0.20f,
            lambdaObs = 0.50f,
            gammaUser = 3.00f,
            targetInputLength = 3
        )
        val mergedTodayTop = JapaneseDateCandidateGenerator.insertDateCandidates(rerankedTodayTop, dateCands)
        assertEquals("今日", mergedTodayTop[0].surface)
        assertEquals("2026/12/02", mergedTodayTop[1].surface)
        assertEquals("2026年12月2日", mergedTodayTop[2].surface)

        // Case B: "教" wins SLM Top-1 (e.g. contextual disambiguation)
        val scoresTeachTop = floatArrayOf(8.5f, 7.8f, 1.8f)
        val rerankedTeachTop = LlmReranker.scoreAndRankPool(
            topPool = scorablePool,
            scores = scoresTeachTop,
            currentShownTop1 = null,
            weightAlpha = 0.20f,
            lambdaObs = 0.50f,
            gammaUser = 3.00f,
            targetInputLength = 3
        )
        val mergedTeachTop = JapaneseDateCandidateGenerator.insertDateCandidates(rerankedTeachTop, dateCands)
        assertEquals("教", mergedTeachTop[0].surface)
        assertEquals("2026/12/02", mergedTeachTop[1].surface)
        assertEquals("2026年12月2日", mergedTeachTop[2].surface)
    }
}
