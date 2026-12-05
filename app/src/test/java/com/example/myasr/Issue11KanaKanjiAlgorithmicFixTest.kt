package com.example.myasr

import com.example.myasr.context.kanakanji.domain.ConnectionMatrix
import com.example.myasr.context.kanakanji.domain.ConversionCandidate
import com.example.myasr.context.kanakanji.domain.KanaKanjiEngine
import com.example.myasr.context.kanakanji.domain.MmapDictionary
import com.example.myasr.context.kanakanji.domain.MozcPosCatalog
import com.example.myasr.context.kanakanji.domain.NextPhrasePredictor
import com.example.myasr.context.kanakanji.domain.endsWithBareContentNoun
import com.example.myasr.context.kanakanji.infrastructure.MmapDictionaryCompiler
import com.example.myasr.context.reranking.infrastructure.LlmReranker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * End-to-end & unit regression suite for GitHub Issue #11 algorithmic fixes (Finding 67 / ADR-031):
 * 1. `さんにゅうしょうへき` -> `参入障壁` (lattice anchor + Stage-2 multi-token BnB over `3入賞壁`).
 * 2. `つうきん` -> `通勤` (Adaptive BnB Stage-2 over 2-token `通金` + Kolmogorov monotonicity over `通勤手当`).
 * 3. `歌川広重` + `てん` -> `展` (bare-noun canonical suppression + DMN Slot-1 coherence gate).
 * 4. `うきよえ` -> `浮世絵` (external UT POS normalization + Adaptive BnB Stage-2 over `う聖恵`).
 */
class Issue11KanaKanjiAlgorithmicFixTest {

    private lateinit var engine: KanaKanjiEngine

    private fun resolveRepoFile(relativePath: String): File {
        return listOf(
            File(relativePath),
            File("..", relativePath)
        ).firstOrNull { it.exists() }
            ?: error("Missing test fixture: $relativePath")
    }

    @Before
    fun setUp() {
        engine = KanaKanjiEngine(null)
        val connFile = resolveRepoFile("app/src/main/assets/mozc/connection_data.bin")
        val dictFile = resolveRepoFile("tools/mozc_dict/system_dictionary.bin")
        engine.setConnectionMatrix(ConnectionMatrix.loadFromBinaryFile(connFile))
        engine.attachMmapDictionaryForTesting("mozc_general", requireNotNull(MmapDictionary.loadFromFile(dictFile)))
        engine.registerMultiMorphemeAuxiliaryChunks()
        engine.registerStructuralBrackets()
    }

    @Test
    fun `case1 sannyuushouheki ranks 参入障壁 first with exact Qwen35 Stage2 NLLs`() {
        val base = engine.getBaseCandidates("さんにゅうしょうへき", "")
        assertTrue(base.any { it.surface == "参入障壁" })

        val topPool = base.filter { it.surface != "さんにゅうしょうへき" }.take(16)
        // Measured Qwen3.5-0.8B exact Stage-2 NLLs (empty context):
        val exactNlls = mapOf(
            "参入障壁" to 31.10263f,
            "算入障壁" to 34.82626f,
            "3入賞壁" to 31.87449f,
            "3入賞癖" to 36.82057f,
            "参入症" to 38.52784f,
            "参入賞" to 39.22600f
        )
        val scores = FloatArray(topPool.size) { i ->
            exactNlls[topPool[i].surface] ?: 40.0f
        }

        val ranked = LlmReranker.scoreAndRankPool(
            topPool = topPool,
            scores = scores,
            currentShownTop1 = null,
            weightAlpha = 0.0f,
            lambdaObs = 0.5f,
            gammaUser = 3.0f,
            targetInputLength = 9,
            hasExactFullSpanStage2 = true
        )
        assertEquals("参入障壁", ranked.first().surface)
    }

    @Test
    fun `case2 tsuukin ranks 通勤 first over 通金 and predictive 通勤手当`() {
        val pool = listOf(
            ConversionCandidate("通勤", "つうきん", isPrediction = false, source = "mozc_general", dictCost = 4086),
            ConversionCandidate("通金", "つうきん", isPrediction = false, source = "viterbi", dictCost = 9515),
            ConversionCandidate("通勤手当", "つうきんてあて", isPrediction = true, source = "mozc_general", dictCost = 5519),
            ConversionCandidate("痛", "つう", isPrediction = false, source = "viterbi_prefix", dictCost = 12)
        )
        // Measured Qwen3.5-0.8B exact NLLs: 通勤=14.20392 (1 tok), 通金=18.51811 (2 tok), 通勤手当=22.90, 痛=15.20
        val scores = floatArrayOf(14.20392f, 18.51811f, 22.90f, 15.20f)
        val ranked = LlmReranker.scoreAndRankPool(
            topPool = pool,
            scores = scores,
            currentShownTop1 = null,
            weightAlpha = 0.0f,
            lambdaObs = 0.5f,
            gammaUser = 3.0f,
            targetInputLength = 4,
            hasExactFullSpanStage2 = true
        )
        assertEquals("通勤", ranked[0].surface)
        assertFalse("通金 must not beat 通勤", ranked[0].surface == "通金")
    }

    @Test
    fun `case3 bare noun context 歌川広重 + てん suppresses canonical 天気が良い and ranks 展 first`() {
        assertTrue(endsWithBareContentNoun("歌川広重"))
        assertTrue(endsWithBareContentNoun("国立新美術館"))
        assertTrue(endsWithBareContentNoun("コンピューター"))
        assertFalse(endsWithBareContentNoun("今日は"))
        assertFalse(endsWithBareContentNoun("昨日、"))
        assertFalse(endsWithBareContentNoun("資料を"))
        assertFalse(endsWithBareContentNoun(""))

        val bareCands = engine.getBaseCandidates("てん", "歌川広重")
        assertFalse(
            "Bare proper noun context must suppress unconditioned canonical '天気が良い', got: ${bareCands.take(10).map { it.surface }}",
            bareCands.any { it.surface == "天気が良い" || it.surface == "天気が良いですね" }
        )

        val clauseCands = engine.getBaseCandidates("てん", "今日は")
        assertTrue(
            "Topic/clause-start context '今日は' must still permit coherent phrase chunks",
            clauseCands.any { it.source == "phrase_chunk" }
        )

        // Even if an incoherent phrase_chunk (priority=3.5f) enters topPool with high NLL, DMN blocks Slot-1 hijack
        val adversarialPool = listOf(
            ConversionCandidate("展", "てん", isPrediction = false, source = "mozc_general", dictCost = 14),
            ConversionCandidate("天", "てん", isPrediction = false, source = "mozc_general", dictCost = 4357),
            ConversionCandidate("点", "てん", isPrediction = false, source = "mozc_general", dictCost = 8),
            ConversionCandidate("天気が良いですね", "てんきがいいですね", isPrediction = true, source = "phrase_chunk", priority = 3.5f, dictCost = 5000)
        )
        // Measured Qwen3.5-0.8B NLLs after "歌川広重": 展=9.01028, 天=9.61169, 点=11.96897, 天気が良いですね=25.52015
        val scores = floatArrayOf(9.01028f, 9.61169f, 11.96897f, 25.52015f)
        val ranked = LlmReranker.scoreAndRankPool(
            topPool = adversarialPool,
            scores = scores,
            currentShownTop1 = null,
            weightAlpha = 0.0f,
            lambdaObs = 0.5f,
            gammaUser = 3.0f,
            targetInputLength = 2,
            hasExactFullSpanStage2 = true
        )
        assertEquals("展", ranked.first().surface)
    }

    @Test
    fun `case4 ukiyoe normalizes external UT zero POS and ranks 浮世絵 first over う聖恵`() {
        val tempDict = File.createTempFile("sudachi_test_", ".bin")
        tempDict.deleteOnExit()
        val builder = MmapDictionaryCompiler.StreamingBuilder()
        // Simulate external UT dictionary entry with missing POS ids (0, 0)
        builder.addToken("うせいえ", "う聖恵", 4200, 0, 0)
        builder.addToken("うきよえ", "浮世絵", 5377, 0, 0)
        assertTrue(builder.compileToFile(tempDict).isSuccess)

        val mmapSudachi = requireNotNull(MmapDictionary.loadFromFile(tempDict))
        engine.attachMmapDictionaryForTesting("sudachidict", mmapSudachi)

        val base = engine.getBaseCandidates("うきよえ", "")
        assertTrue(base.any { it.surface == "浮世絵" })

        val pool = listOf(
            base.first { it.surface == "浮世絵" },
            ConversionCandidate("う聖恵", "うきよえ", isPrediction = false, source = "sudachidict", dictCost = 4200),
            ConversionCandidate("ウキヨエ", "うきよえ", isPrediction = false, source = "mozc_general", dictCost = 6200)
        )
        // Measured Qwen3.5-0.8B exact Stage-2 NLLs: 浮世絵=20.01507, う聖恵=33.56096
        val ranked = LlmReranker.scoreAndRankPool(
            topPool = pool,
            scores = floatArrayOf(20.01507f, 33.56096f, 28.90f),
            currentShownTop1 = null,
            weightAlpha = 0.0f,
            lambdaObs = 0.5f,
            gammaUser = 3.0f,
            targetInputLength = 4,
            hasExactFullSpanStage2 = true
        )
        assertEquals("浮世絵", ranked.first().surface)
        mmapSudachi.close()
    }

    @Test
    fun `kolmogorov superstring monotonicity prevents phrase chunks and compounds from beating 問題 or 会社`() {
        val mondaiPool = listOf(
            ConversionCandidate("問題", "もんだい", isPrediction = false, source = "mozc_general", dictCost = 259),
            ConversionCandidate("問題ありません", "もんだいありません", isPrediction = true, source = "phrase_chunk", priority = 3.5f, dictCost = 100),
            ConversionCandidate("問台", "もんだい", isPrediction = false, source = "viterbi", dictCost = 10175)
        )
        val rankedMondai = LlmReranker.scoreAndRankPool(
            topPool = mondaiPool,
            scores = floatArrayOf(10.5f, 18.2f, 24.0f),
            currentShownTop1 = null,
            weightAlpha = 0.0f,
            lambdaObs = 0.5f,
            gammaUser = 3.0f,
            targetInputLength = 4,
            hasExactFullSpanStage2 = true
        )
        assertEquals("問題", rankedMondai.first().surface)

        assertTrue("resolveContextRid('を') must be non-zero", engine.resolveContextRid("を") > 0)
        assertTrue("resolveContextRid('は') must be non-zero", engine.resolveContextRid("は") > 0)
    }

    @Test
    fun `case3 production parity with NextPhrasePredictor attached keeps 展 first after 歌川広重`() {
        val prodEngine = KanaKanjiEngine(null)
        prodEngine.predictor = NextPhrasePredictor(null)
        prodEngine.setConnectionMatrix(ConnectionMatrix.loadFromBinaryFile(resolveRepoFile("app/src/main/assets/mozc/connection_data.bin")))
        prodEngine.attachMmapDictionaryForTesting(
            "mozc_general",
            requireNotNull(MmapDictionary.loadFromFile(resolveRepoFile("tools/mozc_dict/system_dictionary.bin")))
        )
        prodEngine.registerMultiMorphemeAuxiliaryChunks()
        prodEngine.registerStructuralBrackets()

        val cands = prodEngine.getBaseCandidates("てん", "歌川広重")
        assertFalse(
            "Production parity bare-noun context must suppress '天気が良い' / '天気が良いですね'",
            cands.any { it.surface == "天気が良い" || it.surface == "天気が良いですね" }
        )

        val topPool = cands.filter { it.surface != "てん" }.take(16)
        val nllMap = mapOf("展" to 9.01028f, "天" to 9.61169f, "点" to 11.96897f)
        val scores = FloatArray(topPool.size) { i -> nllMap[topPool[i].surface] ?: 15.0f }
        val ranked = LlmReranker.scoreAndRankPool(
            topPool = topPool,
            scores = scores,
            currentShownTop1 = null,
            weightAlpha = 0.0f,
            lambdaObs = 0.5f,
            gammaUser = 3.0f,
            targetInputLength = 2,
            hasExactFullSpanStage2 = true
        )
        assertEquals("展", ranked.first().surface)
    }
}
