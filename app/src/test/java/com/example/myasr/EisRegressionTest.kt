package com.example.myasr

import com.example.myasr.context.kanakanji.domain.ConversionCandidate
import com.example.myasr.context.kanakanji.domain.KanaKanjiEngine
import com.example.myasr.context.kanakanji.domain.NextPhrasePredictor
import com.example.myasr.context.vocabulary.domain.DictionaryEntry
import com.example.myasr.context.vocabulary.domain.Priority
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.InputStreamReader

/**
 * Phase 2 EIS (Effective Intended-text Speed) JVM Engine Regression Test.
 *
 * Formally evaluates the live JVM KanaKanjiEngine and NextPhrasePredictor
 * against the top-level North Star metric (docs/prd_top_level.md):
 * 1. Predictive candidate keystroke reduction and EIS acceleration (CUJ-2).
 * 2. Zero-query next-phrase continuation acceleration (CUJ-2).
 * 3. User dictionary priority and break-even amortisation (CUJ-3).
 * 4. Mathematical harmonic mean and invariant consistency.
 */
class EisRegressionTest {

    private lateinit var goldenJson: JSONObject
    private lateinit var engine: KanaKanjiEngine
    private lateinit var predictor: NextPhrasePredictor

    // Official KLM-v2 parameters (eval/eis/klm.py & docs/prd_top_level.md §5.3)
    private val kFlick = 0.40       // seconds per flick keystroke
    private val c1 = 0.40           // seconds to select rank 1
    private val cStep = 0.30        // seconds for each subsequent rank in candidate strip (2..5)
    private val cNoneBase = 1.50    // seconds penalty when absent from candidates
    private val registerCost = 12.0 // seconds to register a custom dictionary entry

    @Before
    fun setUp() {
        val stream = javaClass.classLoader?.getResourceAsStream("prediction_eval/reference_bigram_prediction_golden_set.json")
        assertNotNull("Golden set resource must exist", stream)
        val content = InputStreamReader(stream!!, Charsets.UTF_8).readText()
        goldenJson = JSONObject(content)

        predictor = NextPhrasePredictor(null)
        engine = KanaKanjiEngine(null)
        engine.predictor = predictor

        val tsvFile = listOf(
            File("app/src/test/resources/mozc/base_dictionary.tsv"),
            File("src/test/resources/mozc/base_dictionary.tsv"),
            File("tools/mozc_dict/base_dictionary.tsv"),
            File("../tools/mozc_dict/base_dictionary.tsv")
        ).firstOrNull { it.exists() }
        requireNotNull(tsvFile) { "base_dictionary.tsv required for KanaKanjiEngine" }
        tsvFile.inputStream().use { s ->
            engine.initializeWithStream(s)
        }
    }

    private fun estKanaKeystrokes(reading: String): Double {
        var strokes = 0.0
        val voicedChars = "がぎぐげござじずぜぞだぢづでどばびぶべぼぱぴぷぺぽゔガギグゲゴザジズゼゾダヂヅデドバビブベボパピプペポヴ"
        val smallChars = "ぁぃぅぇぉゃゅょっゎァィゥェォャュョッヮ"
        for (ch in reading) {
            strokes += if (ch in voicedChars || ch in smallChars) 2.0 else 1.0
        }
        return strokes
    }

    private fun selectCost(rank: Int?): Double {
        if (rank == null || rank <= 0) return cNoneBase + 2.0 * c1
        return if (rank == 1) c1 else c1 + cStep * (rank - 1)
    }

    @Test
    fun testPredictiveFlickTypingReducesKeystrokesAndBoostsEis() {
        val jaCases = goldenJson.getJSONArray("japanese")
        val numCases = jaCases.length()
        assertTrue("Must have at least 20 test cases", numCases >= 20)

        var totalChars = 0
        var totalFullKeys = 0.0
        var totalFullTime = 0.0

        var totalPredKeys = 0.0
        var totalPredTime = 0.0
        var predictiveHits = 0

        for (i in 0 until numCases) {
            val caseObj = jaCases.getJSONObject(i)
            val prevWord = caseObj.getString("prev_word")
            val targetWord = caseObj.getString("target_word")
            val targetReading = caseObj.getString("target_reading")

            val oneQuery = caseObj.getJSONObject("one_char").getString("query")
            val twoQuery = caseObj.getJSONObject("two_char").getString("query")

            val chars = targetWord.length
            totalChars += chars

            // Baseline: Full typing without predictions
            val fullKeys = estKanaKeystrokes(targetReading)
            totalFullKeys += fullKeys
            totalFullTime += (kFlick * fullKeys) + c1 // full keystrokes + 1-tap commit

            // Predictive Strategy (Simulate active user interaction):
            // 1. Check 0-char prediction (after prevWord)
            val zeroPreds = predictor.predict(prevWord, textBeforeCursor = prevWord, suggestPeriod = false)
            val zeroRank = zeroPreds.take(3).indexOfFirst { it.surface == targetWord }

            if (zeroRank >= 0) {
                totalPredTime += selectCost(zeroRank + 1)
                // 0 keystrokes used!
                predictiveHits++
                continue
            }

            // 2. Check 1-char prefix query
            val onePreds = engine.getBaseCandidates(oneQuery, contextPrefix = prevWord)
            val oneRank = onePreds.take(3).indexOfFirst { it.surface == targetWord }

            if (oneRank >= 0) {
                val qKeys = estKanaKeystrokes(oneQuery)
                totalPredKeys += qKeys
                totalPredTime += (kFlick * qKeys) + selectCost(oneRank + 1)
                predictiveHits++
                continue
            }

            // 3. Check 2-char prefix query
            val twoPreds = engine.getBaseCandidates(twoQuery, contextPrefix = prevWord)
            val twoRank = twoPreds.take(3).indexOfFirst { it.surface == targetWord }

            if (twoRank >= 0) {
                val qKeys = estKanaKeystrokes(twoQuery)
                totalPredKeys += qKeys
                totalPredTime += (kFlick * qKeys) + selectCost(twoRank + 1)
                predictiveHits++
                continue
            }

            // 4. Fallback to full typing
            totalPredKeys += fullKeys
            totalPredTime += (kFlick * fullKeys) + selectCost(2)
        }

        val eisBase = 60.0 * totalChars / totalFullTime
        val eisPred = 60.0 * totalChars / totalPredTime
        val keyReductionPct = 100.0 * (totalFullKeys - totalPredKeys) / totalFullKeys
        val hitRatePct = 100.0 * predictiveHits / numCases

        println("[EIS Phase 2 Benchmark] CUJ-2 (Flick Japanese):")
        println("  Total Cases: $numCases | Total Intended Chars: $totalChars")
        println("  Baseline (Full Typing): EIS = ${String.format("%.1f", eisBase)} chars/min (Keys: ${String.format("%.1f", totalFullKeys)})")
        println("  Predictive Strategy   : EIS = ${String.format("%.1f", eisPred)} chars/min (Keys: ${String.format("%.1f", totalPredKeys)})")
        println("  Keystroke Reduction   : ${String.format("%.1f", keyReductionPct)}% (Predictive Hit Rate: ${String.format("%.1f", hitRatePct)}%)")

        // Invariant and Non-Regression Assertions
        assertTrue("Predictive EIS ($eisPred) must be strictly greater than baseline ($eisBase)", eisPred > eisBase)
        assertTrue("Keystroke reduction ($keyReductionPct%) must exceed 35%", keyReductionPct >= 35.0)
        assertTrue("Predictive hit rate ($hitRatePct%) must exceed 50%", hitRatePct >= 50.0)
        assertTrue("Predictive EIS must exceed 110 chars/min", eisPred >= 110.0)
    }

    @Test
    fun testZeroQueryNextPhrasePredictionAcceleratesWarmTyping() {
        // Record frequent conversational bigrams
        predictor.recordTransition("よろしく", "お願いします")
        predictor.recordTransition("お疲れ様", "でした")
        predictor.recordTransition("確認", "いたしました")

        val testCases = listOf(
            Triple("よろしく", "お願いします", 5),
            Triple("お疲れ様", "でした", 3),
            Triple("確認", "いたしました", 6)
        )

        var totalChars = 0
        var totalTime = 0.0

        for ((prev, target, chars) in testCases) {
            val preds = predictor.predict(prev, textBeforeCursor = prev, suggestPeriod = false)
            val rank = preds.take(3).indexOfFirst { it.surface == target }
            assertTrue("Target '$target' must be predicted after '$prev'", rank >= 0)

            totalChars += chars
            // Zero-query: 0 keystrokes! Time is solely candidate selection cost
            totalTime += selectCost(rank + 1)
        }

        val zeroQueryEis = 60.0 * totalChars / totalTime
        println("  Warm Session Zero-Query EIS: ${String.format("%.1f", zeroQueryEis)} chars/min across $totalChars characters in ${String.format("%.2f", totalTime)}s")

        // Zero keystroke typing achieves > 300 chars/min
        assertTrue("Zero-query EIS must exceed 250 chars/min", zeroQueryEis >= 250.0)
    }

    @Test
    fun testUserDictionaryPriorityAndBreakEvenAmortisation() {
        // Custom dictionary term registration (CUJ-3)
        val customWord = "高輪ゲートウェイ"
        val customReading = "たかなわげーとうぇい"
        engine.syncUserDictionary(listOf(DictionaryEntry(word = customWord, reading = customReading, priority = Priority.HIGH)))

        // User types prefix 'たかな' (3 keys)
        val candidates = engine.getBaseCandidates("たかな")
        val rank = candidates.indexOfFirst { it.surface == customWord }
        assertTrue("Custom word '$customWord' must appear in candidates for 'たかな'", rank >= 0)

        // Time to input without dictionary (user typing 10 kana + multiple candidate conversions)
        val fullKeys = estKanaKeystrokes(customReading)
        val unregTime = (kFlick * fullKeys) + selectCost(null) + (kFlick * fullKeys)

        // Time to input with dictionary (prefix typing 3 keys + rank selection)
        val regTime = (kFlick * 3.0) + selectCost(rank + 1)

        val timeSavedPerUse = unregTime - regTime
        val breakEvenUses = registerCost / timeSavedPerUse

        println("  CUJ-3 Dictionary Break-Even Analysis:")
        println("    Unregistered Time: ${String.format("%.2f", unregTime)}s | Registered Time: ${String.format("%.2f", regTime)}s")
        println("    Time Saved Per Use: ${String.format("%.2f", timeSavedPerUse)}s -> Break-even Reuses: ${String.format("%.1f", breakEvenUses)}")

        assertTrue("Time saved per use must be positive", timeSavedPerUse > 1.0)
        assertTrue("Break-even uses must be under 10 uses", breakEvenUses < 10.0)
    }

    @Test
    fun testHarmonicMeanPurity() {
        // Mathematically verify harmonic mean calculation identity
        val eis1 = 204.4
        val eis2 = 140.0
        val eis3 = 139.0
        val eis4 = 337.7

        val w1 = 0.40
        val w2 = 0.35
        val w3 = 0.15
        val w4 = 0.10

        val globalEis = 1.0 / ((w1 / eis1) + (w2 / eis2) + (w3 / eis3) + (w4 / eis4))

        // Direct total characters / total time equivalence
        val totalChars = 10000.0
        val totalTime = (totalChars * w1 / eis1) +
                        (totalChars * w2 / eis2) +
                        (totalChars * w3 / eis3) +
                        (totalChars * w4 / eis4)
        val expectedEis = 60.0 * (totalChars / (totalTime * 60.0))

        assertEquals("Harmonic mean must strictly equal total chars / total time", expectedEis, globalEis, 0.0001)
    }

    @Test
    fun testPosAwareParticleProtectionAndZeroQueryPredictions() {
        // Step 1: Verify 1-character case particles are preserved at Rank 1 in getBaseCandidates
        val testParticles = listOf("に", "を", "が", "は", "の", "で", "と", "も")
        for (p in testParticles) {
            val cands = engine.getBaseCandidates(p)
            assertTrue("Base candidates for particle '$p' must not be empty", cands.isNotEmpty())
            assertEquals("Particle '$p' must be ranked #1 in candidate list", p, cands.first().surface)
        }

        // Verify POS-aware 0-char prediction for case particles after nouns
        val nounParticlePairs = listOf(
            Pair("資料", "を"),
            Pair("会議", "に"),
            Pair("準備", "が"),
            Pair("今日", "は"),
            Pair("明日", "の"),
            Pair("作業", "を"),
            Pair("質問", "は")
        )
        for ((noun, expectedParticle) in nounParticlePairs) {
            val preds = predictor.predict(noun, textBeforeCursor = noun, suggestPeriod = false)
            val surfaces = preds.take(3).map { it.surface }
            assertTrue(
                "Expected particle '$expectedParticle' in top-3 suggestions for noun '$noun', was: $surfaces",
                surfaces.contains(expectedParticle)
            )
        }
    }

    @Test
    fun testContextAwarePrefixPromotionPlacesCollocationsAtRank1() {
        // Step 2: Verify context-aware prefix completion promotes collocations matching prefix to Rank 1
        // 1. "資料を" + "そ" -> "送信" (reading: そうしん)
        val candsSo = engine.getBaseCandidates("そ", contextPrefix = "資料を")
        assertTrue("Base candidates for 'そ' with context '資料を' must not be empty", candsSo.isNotEmpty())
        assertEquals("Collocation '送信' must be promoted to Rank 1 under context '資料を'", "送信", candsSo.first().surface)

        // 2. "会議に" + "さ" -> "参加" (reading: さんか)
        val candsSa = engine.getBaseCandidates("さ", contextPrefix = "会議に")
        assertTrue("Base candidates for 'さ' with context '会議に' must not be empty", candsSa.isNotEmpty())
        assertEquals("Collocation '参加' must be promoted to Rank 1 under context '会議に'", "参加", candsSa.first().surface)

        // 3. "準備が" + "か" -> "完了" (reading: かんりょう)
        val candsKa = engine.getBaseCandidates("か", contextPrefix = "準備が")
        assertTrue("Base candidates for 'か' with context '準備が' must not be empty", candsKa.isNotEmpty())
        assertEquals("Collocation '完了' must be promoted to Rank 1 under context '準備が'", "完了", candsKa.first().surface)

        // 4. "良い" + "て" -> "天気" (reading: てんき)
        val candsTe = engine.getBaseCandidates("て", contextPrefix = "良い")
        assertTrue("Base candidates for 'て' with context '良い' must not be empty", candsTe.isNotEmpty())
        assertEquals("Collocation '天気' must be promoted to Rank 1 under context '良い'", "天気", candsTe.first().surface)
    }

    @Test
    fun testCompoundPhraseChunkSynthesisAndInterleaving() {
        // Step 3: Verify compound multi-bunsetsu phrase chunk synthesis & interleaving into Top 3-4
        // 1. "おね" -> "お願いいたします", "お願いします", or "お願い"
        val candsOne = engine.getBaseCandidates("おね")
        val surfacesOne = candsOne.take(3).map { it.surface }
        assertTrue(
            "Expected 'お願い*' compound chunk in top-3 candidates for 'おね', was: $surfacesOne",
            surfacesOne.any { it.startsWith("お願い") }
        )

        // 2. "かく" -> "確認しました" (reading: かくにんしました)
        val candsKaku = engine.getBaseCandidates("かく")
        val surfacesKaku = candsKaku.take(3).map { it.surface }
        assertTrue("Expected '確認しました' in top-3 candidates for 'かく', was: $surfacesKaku", surfacesKaku.contains("確認しました"))

        // 3. "れん" -> "連絡します" (reading: れんらくします)
        val candsRen = engine.getBaseCandidates("れん")
        val surfacesRen = candsRen.take(3).map { it.surface }
        assertTrue("Expected '連絡します' in top-3 candidates for 'れん', was: $surfacesRen", surfacesRen.contains("連絡します"))

        // 4. "さぎ" -> "作業を進めます" (reading: さぎょうをすすめます)
        val candsSagi = engine.getBaseCandidates("さぎ")
        val surfacesSagi = candsSagi.take(3).map { it.surface }
        assertTrue("Expected '作業を進めます' in top-3 candidates for 'さぎ', was: $surfacesSagi", surfacesSagi.contains("作業を進めます"))

        // 5. "おも" -> "思います" or "思っています"
        val candsOmo = engine.getBaseCandidates("おも")
        val surfacesOmo = candsOmo.take(3).map { it.surface }
        assertTrue(
            "Expected '思います' or '思っています' in top-3 candidates for 'おも', was: $surfacesOmo",
            surfacesOmo.contains("思います") || surfacesOmo.contains("思っています")
        )
    }
}

