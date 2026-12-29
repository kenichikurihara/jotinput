package com.example.myasr

import com.example.myasr.context.kanakanji.domain.ConversionCandidate
import com.example.myasr.context.kanakanji.domain.KanaKanjiEngine
import com.example.myasr.context.kanakanji.domain.NextPhrasePredictor
import com.example.myasr.context.vocabulary.domain.DictionaryEntry
import com.example.myasr.context.vocabulary.domain.Priority
import com.example.myasr.context.reranking.domain.ZeroQueryCandidateMerger
import com.example.myasr.context.reranking.infrastructure.LlmReranker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Phase 3 Unit Tests: Full Context SLM Zero/1-Mora Prediction & Context-Gated Penalty Attenuation (B4 + B6).
 *
 * Verifies that:
 * 1. Zero-query prediction leverages full context (`textBeforeCursor`) when committed phrase is empty or trailing.
 * 2. Trailing case particles in committed phrases resolve to canonical continuations.
 * 3. 1-mora typing under preceding context safely promotes high-utility context collocations.
 * 4. Context-gated observation penalty attenuation reduces penalty for coherent unvoiced/typo candidates.
 * 5. User custom dictionary entities dynamically roll out multi-bunsetsu noun tails without breaking Stratum 0 priority.
 */
class Phase3SlmAndContextualPredictionTest {

    private lateinit var engine: KanaKanjiEngine
    private lateinit var predictor: NextPhrasePredictor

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
        tsvFile.inputStream().use { s ->
            engine.initializeWithStream(s)
        }
    }

    @Test
    fun testZeroQueryPredictionWithTrailingContextFallback() {
        // When lastPhrase is empty, predict falls back to extracting trailing noun from textBeforeCursor
        val preds = predictor.predict(
            lastPhrase = "",
            textBeforeCursor = "明日の資料",
            suggestPeriod = false
        )
        val surfaces = preds.take(3).map { it.surface }
        assertTrue("Expected particle 'を' in top-3 suggestions for '明日の資料', was: $surfaces", surfaces.contains("を"))
    }

    @Test
    fun testZeroQueryTrailingParticleCollocationResolution() {
        // "資料を" -> trailing particle "を" resolves to CANONICAL_COLLOCATIONS["を"]
        val predsWo = predictor.predict(
            lastPhrase = "資料を",
            textBeforeCursor = "資料を",
            suggestPeriod = false
        )
        val surfacesWo = predsWo.map { it.surface }
        assertTrue(
            "Expected '送信' or '確認' in suggestions for '資料を', was: ${surfacesWo.take(6)}",
            surfacesWo.contains("送信") || surfacesWo.contains("確認")
        )

        // "会議に" -> trailing particle "に" resolves to CANONICAL_COLLOCATIONS["に"]
        val predsNi = predictor.predict(
            lastPhrase = "会議に",
            textBeforeCursor = "会議に",
            suggestPeriod = false
        )
        val surfacesNi = predsNi.map { it.surface }
        assertTrue(
            "Expected '参加' in suggestions for '会議に', was: ${surfacesNi.take(6)}",
            surfacesNi.contains("参加")
        )

        // "準備が" -> trailing particle "が" resolves to CANONICAL_COLLOCATIONS["が"]
        val predsGa = predictor.predict(
            lastPhrase = "準備が",
            textBeforeCursor = "準備が",
            suggestPeriod = false
        )
        val surfacesGa = predsGa.map { it.surface }
        assertTrue(
            "Expected '完了' in suggestions for '準備が', was: ${surfacesGa.take(6)}",
            surfacesGa.contains("完了")
        )
    }

    @Test
    fun testOneMoraContextCollocationPromotion() {
        // 1-mora with context: "資料を" + "そ" -> "送信"
        val candsSo = engine.getBaseCandidates("そ", contextPrefix = "資料を")
        assertTrue(candsSo.isNotEmpty())
        assertEquals("Collocation '送信' must be Rank 1 under context '資料を'", "送信", candsSo.first().surface)

        // 1-mora with context: "会議に" + "さ" -> "参加"
        val candsSa = engine.getBaseCandidates("さ", contextPrefix = "会議に")
        assertTrue(candsSa.isNotEmpty())
        assertEquals("Collocation '参加' must be Rank 1 under context '会議に'", "参加", candsSa.first().surface)
    }

    @Test
    fun testContextGatedObservationPenaltyAttenuation() {
        // Candidate 0: Typo / unvoiced candidate with obsPenalty = 1.2f, but highly coherent with context (NLL = 1.0)
        // Candidate 1: Exact candidate with obsPenalty = 0.0f, but incoherent with context (NLL = 7.0)
        val coherentTypo = ConversionCandidate(
            surface = "会議",
            reading = "かいき",
            isPrediction = false,
            source = "dict",
            obsPenalty = 1.2f
        )
        val incoherentExact = ConversionCandidate(
            surface = "怪異",
            reading = "かいき",
            isPrediction = false,
            source = "dict",
            obsPenalty = 0.0f
        )
        val pool = listOf(incoherentExact, coherentTypo)
        val scores = floatArrayOf(7.0f, 1.0f)

        val ranked = LlmReranker.Companion.scoreAndRankPool(
            topPool = pool,
            scores = scores,
            currentShownTop1 = null,
            weightAlpha = 0.0f, // Pure SLM + utility scoring
            lambdaObs = 1.0f,
            gammaUser = 0.5f,
            targetInputLength = 3
        )

        assertTrue(ranked.isNotEmpty())
        // Due to B6 context-gated discount (deltaNll = 0.0 <= 1.5, discounted down to 0.2x),
        // the highly coherent "会議" beats "怪異"
        assertEquals("Coherent candidate '会議' must rank #1 due to context-gated obs attenuation", "会議", ranked.first().surface)
    }

    @Test
    fun testUserDictionaryEntityMultiBunsetsuTailRollout() {
        // Register custom user dictionary entry: "中村" (reading: "なかむら")
        val customEntry = DictionaryEntry(
            word = "中村",
            reading = "なかむら",
            priority = Priority.HIGH
        )
        engine.syncUserDictionary(listOf(customEntry))

        val cands = engine.getBaseCandidates("なかむら")
        val surfaces = cands.map { it.surface }

        // 1. Exact user entry must remain Top-1 (Stratum 0 purity)
        assertTrue("Candidates must not be empty", cands.isNotEmpty())
        assertEquals("User dictionary exact entry '中村' must be Rank 1", "中村", cands.first().surface)
        assertEquals("Top candidate must have source 'user'", "user", cands.first().source)

        // 2. Dynamic multi-bunsetsu tail candidate (e.g. '中村です' or '中村でした') must be synthesized
        val hasTailRollout = surfaces.any { it.startsWith("中村") && it != "中村" }
        assertTrue("User dictionary entity '中村' should synthesize multi-bunsetsu tail (e.g. 中村です), was: ${surfaces.take(6)}", hasTailRollout)
    }

    @Test
    fun testEnglishPoolDoesNotApplyObsPenaltyDiscount() {
        // In English QWERTY pool, raw candidate must NOT be overwritten by typo candidate
        // despite lower typo NLL, because obsDiscount is guarded with !isEnglishPool.
        val rawCandidate = ConversionCandidate(
            surface = "thr",
            reading = "thr",
            isPrediction = false,
            source = "raw",
            obsPenalty = 0.0f
        )
        val typoCandidate = ConversionCandidate(
            surface = "the",
            reading = "thr",
            isPrediction = false,
            source = "english_typo",
            obsPenalty = 1.0f
        )
        val pool = listOf(rawCandidate, typoCandidate)
        // typoCandidate has lower NLL (1.0f vs 5.0f)
        val scores = floatArrayOf(5.0f, 1.0f)

        val ranked = LlmReranker.Companion.scoreAndRankPool(
            topPool = pool,
            scores = scores,
            currentShownTop1 = null,
            weightAlpha = 0.0f,
            lambdaObs = 1.0f,
            gammaUser = 0.5f,
            targetInputLength = 3
        )

        assertTrue(ranked.isNotEmpty())
        assertEquals(
            "Raw English candidate must rank #1 over typo candidate because obsPenalty is not discounted in English pool",
            "thr",
            ranked.first().surface
        )
    }

    @Test
    fun testOneMoraHighPriorityCollocationNotShadowedByHistory() {
        // At n = 1:
        // - A full candidate (exact 1-char match, e.g. "そ")
        // - An ordinary history prediction (historyCount = 3, priority = 0.0f, e.g. "そうですね")
        // - A high-priority context collocation (priority = 5.0f, source = "context_collocation", e.g. "送信")
        val fullCand = ConversionCandidate(
            surface = "そ",
            reading = "そ",
            isPrediction = false,
            source = "dict"
        )
        val histPred = ConversionCandidate(
            surface = "そうですね",
            reading = "そうですね",
            isPrediction = true,
            historyCount = 3,
            priority = 0.0f,
            source = "history"
        )
        val collocPred = ConversionCandidate(
            surface = "送信",
            reading = "そうしん",
            isPrediction = true,
            priority = 5.0f,
            source = "context_collocation"
        )
        val pool = listOf(fullCand, histPred, collocPred)
        val scores = floatArrayOf(4.0f, 3.5f, 2.0f)

        val ranked = LlmReranker.Companion.scoreAndRankPool(
            topPool = pool,
            scores = scores,
            currentShownTop1 = null,
            weightAlpha = 0.0f,
            lambdaObs = 1.0f,
            gammaUser = 0.5f,
            targetInputLength = 1
        )

        assertTrue("Ranked candidates must not be empty", ranked.size >= 2)
        assertEquals(
            "High priority context collocation must promote to Slot 1 at n=1, not shadowed by history",
            "送信",
            ranked[0].surface
        )
        assertEquals(
            "Slot 2 must be the exact full candidate",
            "そ",
            ranked[1].surface
        )
    }

    @Test
    fun testZeroQuerySlmUtilityRanking() {
        // Zero-query prediction (n = 0): all candidates are predictive continuations
        val candA = ConversionCandidate(
            surface = "確認",
            reading = "かくにん",
            isPrediction = true,
            source = "slm"
        )
        val candB = ConversionCandidate(
            surface = "お願いいたします",
            reading = "おねがいいたします",
            isPrediction = true,
            source = "slm"
        )
        val candC = ConversionCandidate(
            surface = "ありがとうございます",
            reading = "ありがとうございます",
            isPrediction = true,
            source = "slm"
        )
        val pool = listOf(candA, candB, candC)
        val scores = floatArrayOf(3.0f, 1.2f, 2.5f)

        val ranked = LlmReranker.Companion.scoreAndRankPool(
            topPool = pool,
            scores = scores,
            currentShownTop1 = null,
            weightAlpha = 0.0f,
            lambdaObs = 1.0f,
            gammaUser = 0.5f,
            targetInputLength = 0
        )

        // All candidates must be preserved and ranked by utility (no dropped predictions)
        assertEquals("All zero-query candidates must be preserved", pool.size, ranked.size)
        // candB has the lowest NLL (1.2f) and high character length saving, so it should rank #1
        assertEquals("Highest expected utility candidate must rank #1", "お願いいたします", ranked[0].surface)
    }

    @Test
    fun testZeroQueryDualHorizonPairingWithCompoundChunk() {
        val pool = listOf(
            ConversionCandidate(surface = "お願いします", reading = "おねがいします", isPrediction = true, source = "canonical_collocation"),
            ConversionCandidate(surface = "お願いいたします", reading = "おねがいいたします", isPrediction = true, source = "canonical_collocation"),
            ConversionCandidate(surface = "お願い", reading = "おねがい", isPrediction = true, source = "canonical_collocation"),
            ConversionCandidate(surface = "は", reading = "は", isPrediction = true, source = "particle")
        )
        // Make "お願いします" (CHUNK_EXT) clearly win Slot 1, and "お願い" (SHORT_EXT) have better NLL than "お願いいたします"
        val scores = floatArrayOf(1.1f, 3.8f, 1.8f, 4.5f)
        val ranked = LlmReranker.Companion.scoreAndRankPool(
            topPool = pool,
            scores = scores,
            currentShownTop1 = null,
            weightAlpha = 0.0f,
            lambdaObs = 1.0f,
            gammaUser = 0.5f,
            targetInputLength = 0
        )
        assertEquals(pool.size, ranked.size)
        assertEquals("お願いします", ranked[0].surface)
        assertEquals("Idea D2 should pair short stem anchor 'お願い' in Slot 2", "お願い", ranked[1].surface)
    }

    @Test
    fun testInferReadingAndHistorySkipBigramZeroQueryBoost() {
        // 1. Verify KanaKanjiEngine.inferReading decomposes compound SLM surfaces into Hiragana readings
        val inferred = engine.inferReading("確認しました")
        assertEquals("かくにんしました", inferred)

        // 2. Verify history_skip_bigram receives contextual prior boost in zero-query scoreAndRankPool
        val pool = listOf(
            ConversionCandidate(surface = "送信します", reading = "そうしんします", isPrediction = true, source = "canonical_collocation"),
            ConversionCandidate(
                surface = "進めます",
                reading = "すすめます",
                isPrediction = true,
                source = "history_skip_bigram",
                historyCount = 1,
                lastUsedAtMs = System.currentTimeMillis()
            )
        )
        // Even with slightly higher raw NLL, 2nd-order history_skip_bigram should win Slot 1
        val scores = floatArrayOf(2.2f, 2.5f)
        val ranked = LlmReranker.Companion.scoreAndRankPool(
            topPool = pool,
            scores = scores,
            currentShownTop1 = null,
            weightAlpha = 0.0f,
            lambdaObs = 1.0f,
            gammaUser = 0.5f,
            targetInputLength = 0
        )
        assertEquals("進めます", ranked[0].surface)
    }

    @Test
    fun testZeroDecodeNextPhraseTokenExpansion() {
        // 1. Dynamic sahen tail expansion for single token "し"
        val sahenExpanded = engine.expandZeroDecodeNextPhraseToken("確認を", "し")
        assertTrue(
            "Expected dynamic sahen expansion like 'します'/'しました', got: $sahenExpanded",
            sahenExpanded.any { it.startsWith("し") && it.length > 1 }
        )

        // 2. Canonical collocation expansion for particle context
        val collocationExpanded = engine.expandZeroDecodeNextPhraseToken("資料を", "送")
        assertTrue(
            "Expected collocation expansion starting with '送', got: $collocationExpanded",
            collocationExpanded.all { it.startsWith("送") } && collocationExpanded.isNotEmpty()
        )

        // 3. History expansion takes effect when user frequently types a continuation
        engine.commitCandidate(ConversionCandidate(surface = "確認お願いします", reading = "かくにんおねがいします"))
        val histExpanded = engine.expandZeroDecodeNextPhraseToken("会議で", "確")
        assertTrue(
            "Expected history expansion '確認お願いします', got: $histExpanded",
            histExpanded.contains("確認お願いします")
        )

        // 4. Empty input stays safe
        assertTrue(engine.expandZeroDecodeNextPhraseToken("資料を", "   ").isEmpty())
    }

    @Test
    fun testZeroQueryCanonicalCollocationPriorHierarchy() {
        // With identical NLLs, reading lengths, and distinct kanji stems (avoiding kappa=0.80f collision),
        // verify the strict transitive source prior hierarchy:
        // history_skip_bigram (2.5f) > history_bigram (1.8f) > canonical_collocation (1.0f) > canonical_projected (0.5f) > slm (0.0f)
        val equalScores4 = FloatArray(4) { 2.0f }
        val histPool = listOf(
            ConversionCandidate(surface = "開始", reading = "かいしー", isPrediction = true, source = "slm"),
            ConversionCandidate(surface = "連絡", reading = "れんらく", isPrediction = true, source = "canonical_collocation"),
            ConversionCandidate(surface = "送信", reading = "そうしん", isPrediction = true, source = "history_bigram"),
            ConversionCandidate(surface = "確認", reading = "かくにん", isPrediction = true, source = "history_skip_bigram")
        )
        val histRanked = LlmReranker.Companion.scoreAndRankPool(
            topPool = histPool,
            scores = equalScores4,
            currentShownTop1 = null,
            weightAlpha = 0.0f,
            lambdaObs = 0.5f,
            gammaUser = 3.0f,
            targetInputLength = 0
        )
        assertEquals(
            listOf("確認", "送信", "連絡", "開始"),
            histRanked.map { it.surface }
        )

        // Check canonical_collocation (1.0f) > canonical_projected (0.5f) > slm (0.0f) in worst-case reversed order
        val equalScores3 = FloatArray(3) { 2.0f }
        val canonPool = listOf(
            ConversionCandidate(surface = "開始", reading = "かいしー", isPrediction = true, source = "slm"),
            ConversionCandidate(surface = "承諾", reading = "しょうだ", isPrediction = true, source = "canonical_projected"),
            ConversionCandidate(surface = "連絡", reading = "れんらく", isPrediction = true, source = "canonical_collocation")
        )
        val canonRanked = LlmReranker.Companion.scoreAndRankPool(
            topPool = canonPool,
            scores = equalScores3,
            currentShownTop1 = null,
            weightAlpha = 0.0f,
            lambdaObs = 0.5f,
            gammaUser = 3.0f,
            targetInputLength = 0
        )
        assertEquals(
            listOf("連絡", "承諾", "開始"),
            canonRanked.map { it.surface }
        )
    }

    @Test
    fun testCompetingUserDictionaryEntriesSortedBySlmAndExemptFromDictCost() {
        val pool = listOf(
            ConversionCandidate(surface = "記者", reading = "きしゃ", source = "user", dictCost = 3045, priority = 3.0f),
            ConversionCandidate(surface = "貴社", reading = "きしゃ", source = "user", dictCost = 4996, priority = 3.0f),
            ConversionCandidate(surface = "汽車", reading = "きしゃ", source = "system", dictCost = 2500)
        )
        // Business email context: 貴社 (25.3) strongly beats 記者 (34.5) despite higher Mozc dictCost (4996 > 3045)
        val scores = floatArrayOf(34.5f, 25.3f, 38.0f)

        val ranked = LlmReranker.Companion.scoreAndRankPool(
            topPool = pool,
            scores = scores,
            currentShownTop1 = null,
            weightAlpha = 0.0f,
            lambdaObs = 0.5f,
            gammaUser = 3.0f,
            targetInputLength = 3,
            hysteresisDelta = 0.0f
        )

        assertEquals(
            listOf("貴社", "記者", "汽車"),
            ranked.map { it.surface }
        )
    }

    @Test
    fun testMergeZeroQueryCandidatesPreservesCollocationsAndSlmInTop8() {
        val fastPredictions = listOf(
            ConversionCandidate(surface = "履歴1", reading = "りれき1", isPrediction = true, source = "history_skip_bigram"),
            ConversionCandidate(surface = "履歴2", reading = "りれき2", isPrediction = true, source = "history_bigram"),
            ConversionCandidate(surface = "履歴3", reading = "りれき3", isPrediction = true, source = "history_bigram"),
            ConversionCandidate(surface = "履歴4", reading = "りれき4", isPrediction = true, source = "history_bigram"),
            ConversionCandidate(surface = "共起1", reading = "きょうき1", isPrediction = true, source = "canonical_collocation"),
            ConversionCandidate(surface = "共起2 ", reading = "きょうき2", isPrediction = true, source = "canonical_collocation"),
            ConversionCandidate(surface = "共起3", reading = "きょうき3", isPrediction = true, source = "canonical_projected"),
            ConversionCandidate(surface = "共起4", reading = "きょうき4", isPrediction = true, source = "canonical_collocation"),
            ConversionCandidate(surface = "は", reading = "は", isPrediction = true, source = "particle")
        )
        val slmContinuations = listOf(
            ConversionCandidate(surface = "共起2", reading = "きょうき2", isPrediction = true, source = "slm"),
            ConversionCandidate(surface = "生成1", reading = "せいせい1", isPrediction = true, source = "slm"),
            ConversionCandidate(surface = "生成2", reading = "せいせい2", isPrediction = true, source = "slm"),
            ConversionCandidate(surface = "生成3", reading = "せいせい3", isPrediction = true, source = "slm"),
            ConversionCandidate(surface = "生成4", reading = "せいせい4", isPrediction = true, source = "slm")
        )

        val merged = ZeroQueryCandidateMerger.merge(fastPredictions, slmContinuations)
        val top8 = merged.take(8).map { it.surface }

        assertEquals(
            listOf("履歴1", "履歴2", "履歴3", "共起1", "共起2", "共起3", "生成1", "生成2"),
            top8
        )
        // Whitespace-trimmed duplicate ("共起2 " vs "共起2") must appear exactly once, and remaining entries stay in tail
        assertEquals(1, merged.count { it.surface == "共起2" })
        assertTrue(merged.map { it.surface }.containsAll(listOf("生成3", "生成4", "履歴4", "共起4", "は")))
        assertEquals(13, merged.size)
    }
}
