package com.example.myasr

import com.example.myasr.context.english.domain.BayesianCaseRanker
import com.example.myasr.context.english.domain.EnglishAssistJudgement
import com.example.myasr.context.english.domain.EnglishHistoryBigramHelper
import com.example.myasr.context.english.domain.InputFieldCapPolicy
import com.example.myasr.context.ime.presentation.KeyboardHeightManager
import com.example.myasr.context.kanakanji.domain.BigramPrefixMatcher
import com.example.myasr.context.kanakanji.domain.ConversionCandidate
import com.example.myasr.context.kanakanji.domain.KanaKanjiEngine
import com.example.myasr.context.kanakanji.domain.MmapDictionary
import com.example.myasr.context.kanakanji.domain.NextPhrasePredictor
import com.example.myasr.context.reranking.infrastructure.LlmReranker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Regression tests ensuring user bigram history continuation candidates ("ABC" -> "DEC")
 * are retained for ANY prefix match (1 char, 2 chars, or N chars) across Japanese Kana-Kanji,
 * persistence restarts, legacy Kanji bigrams without saved readings, SLM reranking, and English QWERTY.
 */
class BigramPrefixRetentionTest {

    private lateinit var predictor: NextPhrasePredictor
    private lateinit var engine: KanaKanjiEngine

    @Before
    fun setUp() {
        predictor = NextPhrasePredictor(null)
        engine = KanaKanjiEngine(null)
        engine.predictor = predictor
        val tsvFile = listOf(
            File("app/src/test/resources/mozc/base_dictionary.tsv"),
            File("src/test/resources/mozc/base_dictionary.tsv"),
            File("tools/mozc_dict/base_dictionary.tsv"),
            File("../tools/mozc_dict/base_dictionary.tsv")
        ).firstOrNull { it.exists() }
        requireNotNull(tsvFile) { "base_dictionary.tsv required for test" }
        tsvFile.inputStream().use { engine.initializeWithStream(it) }
    }

    @Test
    fun testJapaneseHiraganaKatakanaKanjiAndAsciiPrefixesAllRetainBigram() {
        data class Case(val prev: String, val target: String, val reading: String, val prefixes: List<String>, val nonPrefix: String)
        val cases = listOf(
            Case("あいう", "えおか", "えおか", listOf("え", "えお"), "わ"),
            Case("アイウ", "エオカ", "えおか", listOf("え", "えお", "えおか"), "わ"),
            Case("亜依宇", "絵岡可", "えおか", listOf("え", "えお", "えおか"), "わ"),
            Case("ABC", "DEC", "DEC", listOf("d", "de", "dec", "D", "DE", "DEC"), "x")
        )

        for (c in cases) {
            val pred = NextPhrasePredictor(null)
            val eng = KanaKanjiEngine(null)
            eng.predictor = pred
            pred.recordTransition(c.prev, c.target, currentReading = c.reading)

            // Zero-query predicts target
            val zeroQuery = pred.predict(c.prev, textBeforeCursor = "${c.prev} ")
            assertEquals("Zero-query for ${c.prev} should suggest ${c.target}", c.target, zeroQuery.first().surface)

            // Every prefix retains target at Rank 1 (both with and without trailing space)
            for (ctx in listOf(c.prev, "${c.prev} ", "${c.prev}　")) {
                for (prefix in c.prefixes) {
                    val cands = eng.getBaseCandidates(prefix, contextPrefix = ctx, lastCommittedPhrase = c.prev)
                    assertTrue(
                        "Expected '${c.target}' retained for ctx='$ctx', prefix='$prefix', got=${cands.take(5).map { it.surface }}",
                        cands.isNotEmpty() && cands.first().surface == c.target
                    )
                    assertEquals("context_collocation", cands.first().source)
                }
            }

            // Non-prefix must not spuriously retain target
            val nonPrefixCands = eng.getBaseCandidates(c.nonPrefix, contextPrefix = "${c.prev} ", lastCommittedPhrase = c.prev)
            assertFalse(
                "Non-prefix '${c.nonPrefix}' must not retain '${c.target}'",
                nonPrefixCands.any { it.surface == c.target }
            )
        }
    }

    @Test
    fun testPersistedBigramReadingsRoundTripAcrossRestart() {
        val tempDir = Files.createTempDirectory("bigram_readings_test").toFile()
        try {
            val first = NextPhrasePredictor(null, tempDir)
            first.recordTransition("あいう", "絵岡可", currentReading = "えおか")
            first.flushSaveHistoryForTesting()

            val readingsFile = File(tempDir, "next_phrase_readings.json")
            assertTrue("Expected next_phrase_readings.json to be written", readingsFile.exists())

            val restarted = NextPhrasePredictor(null, tempDir)
            restarted.ensureHistoryLoaded()
            val eng = KanaKanjiEngine(null)
            eng.predictor = restarted

            for (prefix in listOf("え", "えお", "えおか")) {
                val cands = eng.getBaseCandidates(prefix, contextPrefix = "あいう", lastCommittedPhrase = "あいう")
                assertEquals(
                    "Restarted predictor must retain '絵岡可' for prefix '$prefix'",
                    "絵岡可",
                    cands.firstOrNull()?.surface
                )
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testLegacyKanjiBigramWithoutSavedReadingsResolvesViaHistoryMapAndInferenceAndMmap() {
        // (a) Unigram historyMap fallback
        val predHist = NextPhrasePredictor(null)
        val engHist = KanaKanjiEngine(null)
        engHist.predictor = predHist
        engHist.commitCandidate(ConversionCandidate(surface = "絵岡可", reading = "えおか", source = "dict"))
        predHist.mergeHistory(mapOf("あいう" to mapOf("絵岡可" to 1)))
        for (p in listOf("え", "えお", "えおか")) {
            val cands = engHist.getBaseCandidates(p, contextPrefix = "あいう", lastCommittedPhrase = "あいう")
            assertEquals("historyMap should resolve '絵岡可' for '$p'", "絵岡可", cands.firstOrNull()?.surface)
        }

        // (b) surfaceToReadingMap / inferReading fallback from loaded base dictionary
        predictor.mergeHistory(mapOf("あいう" to mapOf("確認" to 1)))
        for (p in listOf("か", "かく", "かくに")) {
            val cands = engine.getBaseCandidates(p, contextPrefix = "あいう", lastCommittedPhrase = "あいう")
            assertEquals("Dictionary reading map should resolve '確認' for '$p'", "確認", cands.firstOrNull()?.surface)
        }

        // (c) MmapDictionary.resolveReadingsForSurfaces + post-Step-5.2 fallback promotion
        val binFile = listOf(
            File("app/src/test/resources/mozc/system_dictionary.bin"),
            File("src/test/resources/mozc/system_dictionary.bin"),
            File("tools/mozc_dict/system_dictionary.bin"),
            File("../tools/mozc_dict/system_dictionary.bin")
        ).firstOrNull { it.exists() && it.length() > 64 }
        assertNotNull("system_dictionary.bin required for mmap reading resolution test", binFile)
        val mmap = MmapDictionary.loadFromFile(binFile!!)
        assertNotNull(mmap)
        mmap!!.use { dict ->
            val resolved = dict.resolveReadingsForSurfaces(setOf("候補", "今日"))
            assertEquals("こうほ", resolved["候補"])
            assertEquals("きょう", resolved["今日"])

            val predMmap = NextPhrasePredictor(null)
            val engMmap = KanaKanjiEngine(null)
            engMmap.predictor = predMmap
            engMmap.attachMmapDictionaryForTesting("mozc_general", dict)
            predMmap.mergeHistory(mapOf("あいう" to mapOf("候補" to 1)))
            for (p in listOf("こ", "こう", "こうほ")) {
                val cands = engMmap.getBaseCandidates(p, contextPrefix = "あいう", lastCommittedPhrase = "あいう")
                assertEquals("Expected '候補' at Rank 1 for prefix '$p'", "候補", cands.firstOrNull()?.surface)
                assertEquals("Expected context_collocation for prefix '$p'", "context_collocation", cands.first().source)
                if (p == "こうほ") {
                    assertFalse("Exact reading 'こうほ' should not be marked as prediction", cands.first().isPrediction)
                }
            }
        }
    }

    @Test
    fun testAdjacentContextAndParticleEndingAndAsciiBoundary() {
        predictor.recordTransition("山田", "太郎", currentReading = "たろう")
        predictor.recordTransition("ABC", "DEC", currentReading = "DEC")
        predictor.recordTransition("うえの", "駅", currentReading = "えき")
        predictor.recordTransition("まつもと", "さん", currentReading = "さん")

        // Preceding text without space
        assertEquals(
            "太郎",
            engine.getBaseCandidates("た", contextPrefix = "今日は山田").firstOrNull()?.surface
        )
        assertEquals(
            "太郎",
            engine.getBaseCandidates("たろ", contextPrefix = "今日は山田").firstOrNull()?.surface
        )
        assertEquals(
            "DEC",
            engine.getBaseCandidates("d", contextPrefix = "あいうABC").firstOrNull()?.surface
        )

        // Particle-ending phrase keys ("うえの", "まつもと")
        assertEquals(
            "駅",
            engine.getBaseCandidates("え", contextPrefix = "うえの").firstOrNull()?.surface
        )
        assertEquals(
            "さん",
            engine.getBaseCandidates("さ", contextPrefix = "まつもと").firstOrNull()?.surface
        )

        // ASCII boundary: "fooABC" must NOT extract "ABC"
        val keys = BigramPrefixMatcher.extractBigramLookupKeys("", "fooABC")
        assertFalse("Keys for 'fooABC' must not contain 'ABC': $keys", keys.contains("ABC"))
        val candsFoo = engine.getBaseCandidates("d", contextPrefix = "fooABC")
        assertFalse("fooABC must not trigger ABC -> DEC", candsFoo.any { it.surface == "DEC" })
    }

    @Test
    fun testQueryCacheInvalidationAndNoSuffixCollision() {
        // 1. Record + rollback cache invalidation using non-particle context ("あいう" -> "絵岡可")
        val beforeRecord = engine.getBaseCandidates("え", contextPrefix = "あいう")
        assertFalse(beforeRecord.any { it.surface == "絵岡可" })

        val token = predictor.recordTransitionWithToken("あいう", "絵岡可", currentReading = "えおか")
        assertNotNull(token)

        val afterRecord = engine.getBaseCandidates("え", contextPrefix = "あいう")
        assertEquals("絵岡可", afterRecord.firstOrNull()?.surface)
        assertEquals("context_collocation", afterRecord.first().source)

        predictor.rollbackTransition(token!!)
        val afterRollback = engine.getBaseCandidates("え", contextPrefix = "あいう")
        assertFalse("After rollback, '絵岡可' should be absent", afterRollback.any { it.surface == "絵岡可" })

        // 2. mergeHistoryDelta invalidation + particle-ending suffix non-collision
        // (mergeHistoryDelta inserts only "うえの" without Z2 single-particle "の" fallback)
        val beforeMerge = engine.getBaseCandidates("え", contextPrefix = "うえの")
        assertFalse(beforeMerge.any { it.surface == "絵岡可" })

        predictor.mergeHistoryDelta(mapOf("うえの" to mapOf("絵岡可" to 2)), emptyMap())
        predictor.cacheInferredReading("絵岡可", "えおか")

        val afterMerge = engine.getBaseCandidates("え", contextPrefix = "うえの")
        assertEquals("絵岡可", afterMerge.firstOrNull()?.surface)
        assertEquals("context_collocation", afterMerge.first().source)

        val otherNo = engine.getBaseCandidates("え", contextPrefix = "これはの")
        assertFalse("'これはの' must not inherit 'うえの' -> '絵岡可' from cache collision", otherNo.any { it.surface == "絵岡可" })
    }

    @Test
    fun testLlmRerankerRetainsAndPromotesOneCountBigramContextCollocation() {
        val nowMs = 1_700_000_000_000L
        val bigramColloc = ConversionCandidate(
            surface = "えおか",
            reading = "えおか",
            isPrediction = true,
            source = "context_collocation",
            priority = 5.5f,
            historyCount = 1,
            lastUsedAtMs = nowMs - 60_000L
        )
        // Build > 12 competing full candidates so unprioritized predictions would get evicted from topPool
        val distractors = (1..14).map { i ->
            ConversionCandidate(surface = "候補$i", reading = "え", isPrediction = false, source = "dict", dictCost = 3000 + i * 100)
        }
        val topPool = LlmReranker.buildBalancedTopPool(distractors + bigramColloc, targetInputLength = 1)
        assertTrue(
            "1-count user bigram context_collocation must be protected in topPool",
            topPool.any { it.surface == "えおか" }
        )

        // n = 1..4 promotes to Slot 1
        for (n in 1..4) {
            val full1 = ConversionCandidate(surface = "絵", reading = "え".repeat(n), isPrediction = false, source = "dict")
            val full2 = ConversionCandidate(surface = "柄", reading = "え".repeat(n), isPrediction = false, source = "dict")
            val pool = listOf(full1, full2, bigramColloc.copy(reading = "え".repeat(n) + "おか"))
            val scores = floatArrayOf(5.0f, 6.0f, 5.2f)
            val ranked = LlmReranker.scoreAndRankPool(
                topPool = pool,
                scores = scores,
                currentShownTop1 = null,
                weightAlpha = KeyboardHeightManager.DEFAULT_SLM_WEIGHT_ALPHA,
                lambdaObs = KeyboardHeightManager.DEFAULT_SLM_LAMBDA_OBS,
                gammaUser = KeyboardHeightManager.DEFAULT_SLM_GAMMA_USER,
                targetInputLength = n,
                nowMs = nowMs
            )
            assertEquals("Expected bigram at Slot 1 for n=$n", "えおか", ranked[0].surface)
        }

        // n = 5 places at Slot 2 (EXT_SLOT1_R2A) instead of burying in Stratum 6
        val full1Len5 = ConversionCandidate(surface = "あいうえお", reading = "あいうえお", isPrediction = false, source = "dict")
        val full2Len5 = ConversionCandidate(surface = "愛うえお", reading = "あいうえお", isPrediction = false, source = "dict")
        val longBigram = bigramColloc.copy(surface = "あいうえおかき", reading = "あいうえおかき")
        val rankedLen5 = LlmReranker.scoreAndRankPool(
            topPool = listOf(full1Len5, full2Len5, longBigram),
            scores = floatArrayOf(5.0f, 6.0f, 5.2f),
            currentShownTop1 = null,
            weightAlpha = KeyboardHeightManager.DEFAULT_SLM_WEIGHT_ALPHA,
            lambdaObs = KeyboardHeightManager.DEFAULT_SLM_LAMBDA_OBS,
            gammaUser = KeyboardHeightManager.DEFAULT_SLM_GAMMA_USER,
            targetInputLength = 5,
            nowMs = nowMs
        )
        assertEquals("Expected full-span at Slot 1 for n=5", "あいうえお", rankedLen5[0].surface)
        assertEquals("Expected user bigram at Slot 2 for n=5", "あいうえおかき", rankedLen5[1].surface)
    }

    @Test
    fun testVoicingOnlyFlickTapRetainsKanjiBigramWithoutDisplacingExactRank1() {
        predictor.recordTransition("東京", "大学", currentReading = "だいがく")
        val cands = engine.getBaseCandidates("た", contextPrefix = "東京", lastCommittedPhrase = "東京")
        assertTrue("Expected '大学' retained for unvoiced 'た' tap, got=${cands.map { it.surface }}", cands.any { it.surface == "大学" })
        assertTrue("Exact 'た' candidates must remain ahead of voicing-expanded bigram", cands.first().surface != "大学")
    }

    @Test
    fun testEnglishQwertyRetainsBigramForOneTwoAndThreeChars() {
        predictor.recordTransition("ABC", "DEC", currentReading = "DEC")
        for (rawWord in listOf("d", "de", "dec", "D", "DE")) {
            val histCands = EnglishHistoryBigramHelper.suggestPrefixCandidates(
                precedingContext = "ABC ",
                rawWord = rawWord,
                predictor = predictor
            )
            assertTrue("Expected DEC suggestion for '$rawWord'", histCands.any { it.surface == "DEC" })
            assertTrue(
                "Eligibility must allow '$rawWord' when bigram prefix matches",
                EnglishAssistJudgement.judgeWordCandidateEligibility(
                    rawWord = rawWord,
                    hasPrimaryCapitalizationCandidate = false,
                    hasHistoryBigramPrefixCandidate = histCands.isNotEmpty()
                ).decision
            )
            val built = BayesianCaseRanker.buildEnglishCandidates(
                rawWord = rawWord,
                bosProb = 0.0f,
                fieldPolicy = InputFieldCapPolicy.STANDARD,
                isShiftActive = false,
                userCandidates = emptyList(),
                lexiconSuggestions = if (rawWord.length >= 2) listOf("debug", "delete") else emptyList(),
                historyBigramCandidates = histCands
            )
            assertEquals("Expected DEC at top in BayesianCaseRanker for '$rawWord'", "DEC", built.first().surface)

            val scores = FloatArray(built.size) { idx -> if (built[idx].surface == "DEC") 5.5f else 5.0f }
            val reranked = LlmReranker.scoreAndRankPool(
                topPool = built,
                scores = scores,
                currentShownTop1 = null,
                weightAlpha = KeyboardHeightManager.DEFAULT_SLM_WEIGHT_ALPHA,
                lambdaObs = KeyboardHeightManager.DEFAULT_SLM_LAMBDA_OBS,
                gammaUser = KeyboardHeightManager.DEFAULT_SLM_GAMMA_USER,
                targetInputLength = rawWord.length
            )
            assertEquals("Expected DEC at top after LlmReranker for '$rawWord'", "DEC", reranked.first().surface)
        }
    }
}
