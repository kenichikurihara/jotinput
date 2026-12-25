package com.example.myasr

import com.example.myasr.context.ime.domain.VoiceTouchInputArbitrator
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

    private fun resolveSystemDictionaryFile(): File {
        return listOf(
            File("tools/mozc_dict/system_dictionary.bin"),
            File("app/src/test/resources/mozc/system_dictionary.bin"),
            File("src/test/resources/mozc/system_dictionary.bin"),
            File("../app/src/test/resources/mozc/system_dictionary.bin"),
            File("../tools/mozc_dict/system_dictionary.bin")
        ).firstOrNull { it.exists() && it.length() > 64L }
            ?: error("Missing test fixture: system_dictionary.bin")
    }

    @Before
    fun setUp() {
        engine = KanaKanjiEngine(null)
        val connFile = resolveRepoFile("app/src/main/assets/mozc/connection_data.bin")
        val dictFile = resolveSystemDictionaryFile()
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
            requireNotNull(MmapDictionary.loadFromFile(resolveSystemDictionaryFile()))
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

    private fun buildTempMmapDict(entries: List<Triple<String, String, Int>>): Pair<File, MmapDictionary> {
        val tempFile = File.createTempFile("ut_issue11_", ".bin")
        tempFile.deleteOnExit()
        val builder = MmapDictionaryCompiler.StreamingBuilder()
        for ((reading, surface, cost) in entries) {
            builder.addToken(reading, surface, cost, 0, 0)
        }
        assertTrue(builder.compileToFile(tempFile).isSuccess)
        return tempFile to requireNotNull(MmapDictionary.loadFromFile(tempFile))
    }

    @Test
    fun `dictionarySourcePriority orders mozc_general before external UT overlays`() {
        assertTrue(KanaKanjiEngine.dictionarySourcePriority("mozc_general") < KanaKanjiEngine.dictionarySourcePriority("sudachidict"))
        assertTrue(KanaKanjiEngine.dictionarySourcePriority("sudachidict") < KanaKanjiEngine.dictionarySourcePriority("jawiki"))
        assertTrue(KanaKanjiEngine.dictionarySourcePriority("jawiki") < KanaKanjiEngine.dictionarySourcePriority("place_names"))
        assertTrue(KanaKanjiEngine.dictionarySourcePriority("place_names") < KanaKanjiEngine.dictionarySourcePriority("personal_names"))
        assertTrue(KanaKanjiEngine.dictionarySourcePriority("personal_names") < KanaKanjiEngine.dictionarySourcePriority("emoji_symbols"))
    }

    @Test
    fun `multi-dictionary min-cost merge protects mozc_general even when jawiki loads first`() {
        val (jawikiFile, jawikiDict) = buildTempMmapDict(
            listOf(
                Triple("かいだん", "階段", 8000),
                Triple("かいだん", "怪談", 8000),
                Triple("あんごう", "暗号", 8000),
                Triple("らんく", "ランク", 8000),
                Triple("たすく", "タスク", 8000),
                Triple("しゃしん", "写真", 8000),
                Triple("げんこう", "原稿", 8000),
                Triple("こうきょう", "公共", 8000),
                Triple("つうきん", "通勤", 8000),
                Triple("うきよえ", "浮世絵", 8000),
                Triple("さんにゅうしょうへき", "参入障壁", 8000),
                Triple("てん", "展", 8000)
            )
        )
        val (sudachiFile, sudachiDict) = buildTempMmapDict(
            listOf(
                Triple("かいだん", "階段", 8737),
                Triple("あんごう", "暗号", 8740),
                Triple("だえんきょくせんあんごう", "楕円曲線暗号", 8999),
                Triple("こうぎょうのえすのさいえんす", "工業のエスノサイエンス", 8999)
            )
        )
        try {
            val advEngine = KanaKanjiEngine(null)
            advEngine.predictor = NextPhrasePredictor(null)
            advEngine.setConnectionMatrix(ConnectionMatrix.loadFromBinaryFile(resolveRepoFile("app/src/main/assets/mozc/connection_data.bin")))
            // Intentionally attach jawiki FIRST before mozc_general to simulate alphabetical load hazard
            advEngine.attachMmapDictionaryForTesting("jawiki", jawikiDict)
            advEngine.attachMmapDictionaryForTesting("mozc_general", requireNotNull(MmapDictionary.loadFromFile(resolveSystemDictionaryFile())))
            advEngine.attachMmapDictionaryForTesting("sudachidict", sudachiDict)
            advEngine.registerMultiMorphemeAuxiliaryChunks()
            advEngine.registerStructuralBrackets()

            val expectedInTop3 = listOf(
                Triple("かいだんが", "階段が", ""),
                Triple("あんごうきせい", "暗号規制", ""),
                Triple("らんくされない", "ランクされない", ""),
                Triple("たすくにかんして", "タスクに関して", ""),
                Triple("しゃしんを", "写真を", ""),
                Triple("げんこうを", "原稿を", ""),
                Triple("こうきょうの", "公共の", ""),
                Triple("さんにゅうしょうへき", "参入障壁", ""),
                Triple("つうきん", "通勤", ""),
                Triple("うきよえ", "浮世絵", "")
            )
            for ((reading, expected, ctx) in expectedInTop3) {
                val top3 = advEngine.getBaseCandidates(reading, ctx).take(3).map { it.surface }
                assertTrue("Expected '$expected' in base Top-3 for '$reading', got $top3", expected in top3)
            }
            val tenTop5 = advEngine.getBaseCandidates("てん", "歌川広重").take(5).map { it.surface }
            assertTrue("Expected '展' in base Top-5 for '歌川広重'+'てん', got $tenTop5", "展" in tenTop5)
        } finally {
            jawikiDict.close()
            sudachiDict.close()
            jawikiFile.delete()
            sudachiFile.delete()
        }
    }

    @Test
    fun `case5 kaidanga ranks 階段が at ATF with jawiki overlay and measured Qwen35 NLLs`() {
        val (jawikiFile, jawikiDict) = buildTempMmapDict(
            listOf(Triple("かいだん", "階段", 8000), Triple("かいだん", "怪談", 8000))
        )
        try {
            val e = KanaKanjiEngine(null)
            e.setConnectionMatrix(ConnectionMatrix.loadFromBinaryFile(resolveRepoFile("app/src/main/assets/mozc/connection_data.bin")))
            e.attachMmapDictionaryForTesting("jawiki", jawikiDict)
            e.attachMmapDictionaryForTesting("mozc_general", requireNotNull(MmapDictionary.loadFromFile(resolveSystemDictionaryFile())))
            val base = e.getBaseCandidates("かいだんが", "")
            assertEquals("階段が", base.first().surface)

            val topPool = LlmReranker.buildBalancedTopPool(base.filter { it.surface != "かいだんが" }, 5)
            val nllMap = mapOf("階段が" to 21.6f, "怪談が" to 23.1f, "会談が" to 25.3f, "回弾が" to 27.1f)
            val scores = FloatArray(topPool.size) { i -> nllMap[topPool[i].surface] ?: 29.0f }
            val ranked = LlmReranker.scoreAndRankPool(topPool, scores, null, 0.0f, 0.5f, 3.0f, 5, hasExactFullSpanStage2 = true)
            assertEquals("階段が", ranked.first().surface)
        } finally {
            jawikiDict.close()
            jawikiFile.delete()
        }
    }

    @Test
    fun `case6 angoukisei canonicalizes suffix-chained first stem so 暗号規制 stays in ATF over 暗号機制`() {
        val pool = listOf(
            ConversionCandidate("暗号寄生", "あんごうきせい", isPrediction = false, source = "viterbi", dictCost = 6209, firstBunsetsuSurface = "暗号", lastContentWordSurface = "寄生"),
            ConversionCandidate("暗号規制", "あんごうきせい", isPrediction = false, source = "viterbi", dictCost = 4077, firstBunsetsuSurface = "暗号", lastContentWordSurface = "規制"),
            ConversionCandidate("暗号機制", "あんごうきせい", isPrediction = false, source = "viterbi", dictCost = 8158, firstBunsetsuSurface = "暗号機制", lastContentWordSurface = "暗号"),
            ConversionCandidate("暗号帰省", "あんごうきせい", isPrediction = false, source = "viterbi", dictCost = 5665, firstBunsetsuSurface = "暗号", lastContentWordSurface = "帰省"),
            ConversionCandidate("暗号既成", "あんごうきせい", isPrediction = false, source = "viterbi", dictCost = 7187, firstBunsetsuSurface = "暗号", lastContentWordSurface = "既成")
        )
        // Measured Qwen3.5-0.8B exact Stage-2 NLLs (empty context):
        // 暗号機制=27.88 (dc=8158), 暗号寄生=27.96 (dc=6209), 暗号規制=28.88 (dc=4077), 暗号帰省=34.21
        val scores = floatArrayOf(27.96082f, 28.88357f, 27.88225f, 34.20519f, 29.14452f)
        val ranked = LlmReranker.scoreAndRankPool(pool, scores, null, 0.0f, 0.5f, 3.0f, 7, hasExactFullSpanStage2 = true)
        val top3 = ranked.take(3).map { it.surface }
        assertTrue("Expected '暗号規制' in Top-3 ATF, got $top3", "暗号規制" in top3)
        assertTrue(
            "'暗号規制' must rank ahead of high-dictCost '暗号機制', got: ${ranked.map { it.surface }}",
            ranked.indexOfFirst { it.surface == "暗号規制" } < ranked.indexOfFirst { it.surface == "暗号機制" }
        )
    }

    @Test
    fun `case7 rankusarenai and case8 tasukunikanshite rank in ATF with typo competition`() {
        val rankBase = engine.getBaseCandidates("らんくされない", "")
        assertEquals("ランクされない", rankBase.first().surface)
        val rankPool = LlmReranker.buildBalancedTopPool(rankBase.filter { it.surface != "らんくされない" }, 7)
        val rankNlls = mapOf("リンクされない" to 20.7f, "ランクされない" to 24.7f, "欄腐れない" to 30.6f)
        val rankRanked = LlmReranker.scoreAndRankPool(
            rankPool,
            FloatArray(rankPool.size) { i -> rankNlls[rankPool[i].surface] ?: 31.0f },
            null, 0.0f, 0.5f, 3.0f, 7, hasExactFullSpanStage2 = true
        )
        assertTrue("Expected 'ランクされない' in Top-3 ATF, got ${rankRanked.take(3).map { it.surface }}",
            rankRanked.take(3).any { it.surface == "ランクされない" })

        val taskBase = engine.getBaseCandidates("たすくにかんして", "")
        assertEquals("タスクに関して", taskBase.first().surface)
        val taskPool = LlmReranker.buildBalancedTopPool(taskBase.filter { it.surface != "たすくにかんして" }, 8)
        val taskNlls = mapOf("タスクに関して" to 24.3f, "ASRに関して" to 27.6f, "マスクに関して" to 26.6f)
        val taskRanked = LlmReranker.scoreAndRankPool(
            taskPool,
            FloatArray(taskPool.size) { i -> taskNlls[taskPool[i].surface] ?: 30.0f },
            null, 0.0f, 0.5f, 3.0f, 8, hasExactFullSpanStage2 = true
        )
        assertEquals("タスクに関して", taskRanked.first().surface)
    }

    @Test
    fun `case9 shashinwo ranks 写真を first with jawiki overlay and measured Qwen35 NLLs`() {
        val (jawikiFile, jawikiDict) = buildTempMmapDict(listOf(Triple("しゃしん", "写真", 8000)))
        try {
            val e = KanaKanjiEngine(null)
            e.setConnectionMatrix(ConnectionMatrix.loadFromBinaryFile(resolveRepoFile("app/src/main/assets/mozc/connection_data.bin")))
            e.attachMmapDictionaryForTesting("jawiki", jawikiDict)
            e.attachMmapDictionaryForTesting("mozc_general", requireNotNull(MmapDictionary.loadFromFile(resolveSystemDictionaryFile())))

            val base = e.getBaseCandidates("しゃしんを", "")
            assertEquals("写真を", base.first().surface)
            val topPool = LlmReranker.buildBalancedTopPool(base.filter { it.surface != "しゃしんを" }, 5)
            val nlls = mapOf("写真を" to 16.8f, "車神を" to 23.6f, "者神を" to 26.8f)
            val ranked = LlmReranker.scoreAndRankPool(
                topPool,
                FloatArray(topPool.size) { i -> nlls[topPool[i].surface] ?: 28.0f },
                null, 0.0f, 0.5f, 3.0f, 5, hasExactFullSpanStage2 = true
            )
            assertEquals("写真を", ranked.first().surface)
        } finally {
            jawikiDict.close()
            jawikiFile.delete()
        }
    }

    @Test
    fun `case10 nyuuryokurei upgrades high-cost single-token 入力例 via Step4 Viterbi to Rank 1`() {
        val base = engine.getBaseCandidates("にゅうりょくれい", "")
        assertEquals("入力例 must upgrade to Rank 1 in base", "入力例", base.first().surface)
        assertTrue("Upgraded dictCost must reflect compound cost (< 5000), was ${base.first().dictCost}", base.first().dictCost < 5000)

        val topPool = LlmReranker.buildBalancedTopPool(base.filter { it.surface != "にゅうりょくれい" }, 8)
        assertTrue("入力例 must be in topPool", topPool.any { it.surface == "入力例" })
        // Measured Qwen3.5-0.8B exact Stage-2 NLLs:
        val nlls = mapOf(
            "入力例" to 17.26706f,
            "入力0" to 19.38483f,
            "入力レイ" to 20.81626f,
            "入力霊" to 22.78101f,
            "入力令" to 24.45189f
        )
        val ranked = LlmReranker.scoreAndRankPool(
            topPool,
            FloatArray(topPool.size) { i -> nlls[topPool[i].surface] ?: 26.0f },
            null, 0.0f, 0.5f, 3.0f, 8, hasExactFullSpanStage2 = true
        )
        assertEquals("入力例", ranked.first().surface)
    }

    @Test
    fun `case11 daenkyokusen surfaces 楕円曲線暗号 in ATF across base, topPool, and Stage2 rerank`() {
        val (jawikiFile, jawikiDict) = buildTempMmapDict(
            listOf(
                Triple("だえんきょくせん", "楕円曲線", 8000),
                Triple("だえんきょくせんあんごう", "楕円曲線暗号", 8000),
                Triple("だえんきょくせんでぃふぃーへるまんかぎきょうゆう", "楕円曲線ディフィー・ヘルマン鍵共有", 8000)
            )
        )
        val (sudachiFile, sudachiDict) = buildTempMmapDict(
            listOf(Triple("だえんきょくせんあんごう", "楕円曲線暗号", 8999))
        )
        try {
            val e = KanaKanjiEngine(null)
            e.setConnectionMatrix(ConnectionMatrix.loadFromBinaryFile(resolveRepoFile("app/src/main/assets/mozc/connection_data.bin")))
            e.attachMmapDictionaryForTesting("jawiki", jawikiDict)
            e.attachMmapDictionaryForTesting("mozc_general", requireNotNull(MmapDictionary.loadFromFile(resolveSystemDictionaryFile())))
            e.attachMmapDictionaryForTesting("sudachidict", sudachiDict)

            val base = e.getBaseCandidates("だえんきょくせん", "")
            assertEquals("楕円曲線", base[0].surface)
            assertEquals("楕円曲線暗号", base[1].surface)

            val topPool = LlmReranker.buildBalancedTopPool(base.filter { it.surface != "だえんきょくせん" }, 8)
            assertTrue("楕円曲線暗号 must enter LlmReranker topPool", topPool.any { it.surface == "楕円曲線暗号" })

            // Measured Qwen3.5-0.8B exact Stage-2 NLLs:
            val nlls = mapOf(
                "楕円曲線" to 19.19382f,
                "楕円曲線暗号" to 21.19382f,
                "ダウン曲線" to 25.77f,
                "楕円局線" to 34.80314f,
                "楕円曲千" to 36.28102f
            )
            val ranked = LlmReranker.scoreAndRankPool(
                topPool,
                FloatArray(topPool.size) { i -> nlls[topPool[i].surface] ?: 35.0f },
                null, 0.0f, 0.5f, 3.0f, 8, hasExactFullSpanStage2 = true
            )
            assertEquals("楕円曲線", ranked[0].surface)
            assertEquals("楕円曲線暗号", ranked[1].surface)
        } finally {
            jawikiDict.close()
            sudachiDict.close()
            jawikiFile.delete()
            sudachiFile.delete()
        }
    }

    @Test
    fun `case12 genkouwo and case13 koukyouno block long voiced UT titles while preserving unvoiced single-word voicing`() {
        val (jawikiFile, jawikiDict) = buildTempMmapDict(
            listOf(Triple("げんごうをあらためるせいれい", "元号を改める政令", 8000))
        )
        val (sudachiFile, sudachiDict) = buildTempMmapDict(
            listOf(Triple("こうぎょうのえすのさいえんす", "工業のエスノサイエンス", 8999))
        )
        try {
            val e = KanaKanjiEngine(null)
            resolveRepoFile("app/src/test/resources/mozc/base_dictionary.tsv").inputStream().use {
                e.initializeWithStream(it)
            }
            e.setConnectionMatrix(ConnectionMatrix.loadFromBinaryFile(resolveRepoFile("app/src/main/assets/mozc/connection_data.bin")))
            e.attachMmapDictionaryForTesting("jawiki", jawikiDict)
            e.attachMmapDictionaryForTesting("mozc_general", requireNotNull(MmapDictionary.loadFromFile(resolveSystemDictionaryFile())))
            e.attachMmapDictionaryForTesting("sudachidict", sudachiDict)

            val genBase = e.getBaseCandidates("げんこうを", "")
            assertTrue("Expected '原稿を' in top 2 base candidates, got ${genBase.take(5).map { it.surface }}",
                genBase.take(2).any { it.surface == "原稿を" })
            val genPool = LlmReranker.buildBalancedTopPool(genBase.filter { it.surface != "げんこうを" }, 5)
            val genNlls = mapOf("原稿を" to 22.98385f, "現行を" to 26.85430f, "元号を改める政令" to 28.0f)
            val genRanked = LlmReranker.scoreAndRankPool(
                genPool,
                FloatArray(genPool.size) { i -> genNlls[genPool[i].surface] ?: 29.0f },
                null, 0.0f, 0.5f, 3.0f, 5, hasExactFullSpanStage2 = true
            )
            assertEquals("原稿を", genRanked.first().surface)

            val kouBase = e.getBaseCandidates("こうきょうの", "")
            assertEquals("公共の", kouBase.first().surface)
            val kouPool = LlmReranker.buildBalancedTopPool(kouBase.filter { it.surface != "こうきょうの" }, 6)
            val kouNlls = mapOf("公共の" to 21.38944f, "交響の" to 25.98479f, "工業のエスノサイエンス" to 30.0f)
            val kouRanked = LlmReranker.scoreAndRankPool(
                kouPool,
                FloatArray(kouPool.size) { i -> kouNlls[kouPool[i].surface] ?: 29.0f },
                null, 0.0f, 0.5f, 3.0f, 6, hasExactFullSpanStage2 = true
            )
            assertEquals("公共の", kouRanked.first().surface)

            // Non-regression: unvoiced single-word voicing must still keep natural voiced words in ATF
            val suha = e.getBaseCandidates("すーは", "")
            assertTrue(
                "Expected 'スーパー' in Top-2 ATF for 'すーは', got ${suha.take(4).map { it.surface }}",
                suha.take(2).any { it.surface == "スーパー" }
            )
        } finally {
            jawikiDict.close()
            sudachiDict.close()
            jawikiFile.delete()
            sudachiFile.delete()
        }
    }

    @Test
    fun `chimera guard ignores viterbi_prefix with virtual completedSurface so 通勤 is never demoted`() {
        val pool = listOf(
            ConversionCandidate("通勤", "つうきん", isPrediction = false, source = "mozc_general", dictCost = 4086),
            ConversionCandidate("通金", "つうきん", isPrediction = false, source = "viterbi", dictCost = 10295, completedSurface = "通金"),
            ConversionCandidate("通", "つう", isPrediction = false, source = "viterbi_prefix", dictCost = 3868, completedSurface = "通菌")
        )
        // Token-0 surrogate where completedSurface "通菌" has artificially low score 10.1 vs "通勤" 14.2
        val ranked = LlmReranker.scoreAndRankPool(
            topPool = pool,
            scores = floatArrayOf(14.20392f, 15.01803f, 10.13137f),
            currentShownTop1 = null,
            weightAlpha = 0.0f,
            lambdaObs = 0.5f,
            gammaUser = 3.0f,
            targetInputLength = 4,
            hasExactFullSpanStage2 = false
        )
        assertEquals("通勤 must never be demoted by virtual completedSurface '通菌'", "通勤", ranked.first().surface)

        // Genuine raw-stem chimera check without completedSurface overrides still protects clean stem
        val chimeraPool = listOf(
            ConversionCandidate("最初之", "さいしょの", isPrediction = false, source = "viterbi"),
            ConversionCandidate("最初", "さいしょ", isPrediction = false, source = "viterbi_prefix")
        )
        val chimeraRanked = LlmReranker.scoreAndRankPool(
            topPool = chimeraPool,
            scores = floatArrayOf(16.50f, 7.20f),
            currentShownTop1 = null,
            weightAlpha = 0.20f,
            lambdaObs = 0.50f,
            gammaUser = 3.00f,
            targetInputLength = 4,
            hasExactFullSpanStage2 = false
        )
        assertEquals("最初", chimeraRanked.first().surface)
    }

    @Test
    fun `multi-dictionary Viterbi latency remains fast without hot-path allocation regression`() {
        val advEngine = KanaKanjiEngine(null)
        advEngine.predictor = NextPhrasePredictor(null)
        advEngine.setConnectionMatrix(ConnectionMatrix.loadFromBinaryFile(resolveRepoFile("app/src/main/assets/mozc/connection_data.bin")))
        val mozc = requireNotNull(MmapDictionary.loadFromFile(resolveSystemDictionaryFile()))
        val (jawikiFile, jawikiDict) = buildTempMmapDict(
            listOf(
                Triple("かいだん", "階段", 8000),
                Triple("あんごう", "暗号", 8000),
                Triple("たすく", "タスク", 8000),
                Triple("しゃしん", "写真", 8000),
                Triple("だえんきょくせん", "楕円曲線", 8000)
            )
        )
        try {
            advEngine.attachMmapDictionaryForTesting("jawiki", jawikiDict)
            repeat(5) {
                advEngine.clearMemoryCache()
                advEngine.getBaseCandidates("うみ", "")
                advEngine.getBaseCandidates("うみのうえに", "")
            }
            advEngine.clearMemoryCache()

            val probes = listOf("かいだんが", "あんごうきせい", "たすくにかんして", "しゃしんを", "だえんきょくせん")
            val perProbeMinMs = probes.map { q ->
                val stats = com.example.myasr.perf.PerformanceBudgetSupport.measureSteadyStateMs(
                    warmupRounds = 0,
                    measuredRounds = 3,
                    beforeRound = { advEngine.clearMemoryCache() }
                ) {
                    val res = advEngine.getBaseCandidates(q, "")
                    assertTrue("Candidates must be non-empty for $q", res.isNotEmpty())
                }
                stats.minMs
            }.sorted()
            val medianMs = perProbeMinMs[perProbeMinMs.size / 2]
            com.example.myasr.perf.PerformanceBudgetSupport.assertLatencyUnderBudget(
                label = "Multi-dictionary Viterbi median latency",
                measuredMs = medianMs,
                strictBudgetMs = 40.0,
                details = "perProbeMinMs=$perProbeMinMs"
            )
        } finally {
            jawikiDict.close()
            mozc.close()
            jawikiFile.delete()
        }
    }

    private fun buildTempMmapDictWithPos(entries: List<List<Any>>): Pair<File, MmapDictionary> {
        val tempFile = File.createTempFile("ut_issue11_pos_", ".bin")
        tempFile.deleteOnExit()
        val builder = MmapDictionaryCompiler.StreamingBuilder()
        for (row in entries) {
            builder.addToken(
                reading = row[0] as String,
                surface = row[1] as String,
                cost = row[2] as Int,
                lid = row[3] as Int,
                rid = row[4] as Int
            )
        }
        assertTrue(builder.compileToFile(tempFile).isSuccess)
        return tempFile to requireNotNull(MmapDictionary.loadFromFile(tempFile))
    }

    @Test
    fun `case14 gogo12 jini resolves POS_NUMERAL and ranks 時に first without dead-end hijack`() {
        assertEquals(MozcPosCatalog.POS_NUMERAL, engine.resolveContextRid("午後12"))
        assertEquals(MozcPosCatalog.POS_NUMERAL, engine.resolveContextRid("午後１２"))

        val (jawikiFile, jawikiDict) = buildTempMmapDict(
            listOf(Triple("じにあ", "ジニア", 7119), Triple("じにあす", "ジニアス", 7686))
        )
        val (emojiFile, emojiDict) = buildTempMmapDictWithPos(
            listOf(listOf("じにー", "🧞", 5500, 2632, 2632))
        )
        try {
            val e = KanaKanjiEngine(null)
            e.setConnectionMatrix(ConnectionMatrix.loadFromBinaryFile(resolveRepoFile("app/src/main/assets/mozc/connection_data.bin")))
            e.attachMmapDictionaryForTesting("jawiki", jawikiDict)
            e.attachMmapDictionaryForTesting("mozc_general", requireNotNull(MmapDictionary.loadFromFile(resolveSystemDictionaryFile())))
            e.attachMmapDictionaryForTesting("emoji_symbols", emojiDict)

            val base = e.getBaseCandidates("じに", "午後12")
            assertEquals("時に must rank #1 for 午後12+じに, got ${base.take(6).map { "${it.surface}(${it.source},${it.dictCost})" }}", "時に", base.first().surface)

            val topPool = LlmReranker.buildBalancedTopPool(base.filter { it.surface != "じに" }, 2)
            assertTrue("時に must enter topPool", topPool.any { it.surface == "時に" })

            // Verify low-cost 2-mora viterbi '時に' prevents false dead-end promotion of prefix extensions like 🧞 / ジニア
            val nlls = mapOf(
                "時に" to 12.0f,
                "次に" to 16.5f,
                "字に" to 18.2f,
                "死に" to 22.0f,
                "ジニ" to 25.0f,
                "ジニア" to 13.0f,
                "🧞" to 13.5f
            )
            val ranked = LlmReranker.scoreAndRankPool(
                topPool = topPool,
                scores = FloatArray(topPool.size) { i -> nlls[topPool[i].surface] ?: 26.0f },
                currentShownTop1 = null,
                weightAlpha = 0.0f,
                lambdaObs = 0.5f,
                gammaUser = 3.0f,
                targetInputLength = 2,
                hasExactFullSpanStage2 = true
            )
            assertEquals("時に must win #1 in Stage-2 rerank", "時に", ranked.first().surface)
        } finally {
            jawikiDict.close()
            emojiDict.close()
            jawikiFile.delete()
            emojiFile.delete()
        }
    }

    @Test
    fun `case15 DM mite synthesizes 見て at Rank 1 under pure Mozc OSS parity without base TSV shortcut`() {
        val (mozcFile, mozcDict) = buildTempMmapDictWithPos(
            listOf(
                listOf("み", "見", 1519, 701, 701),
                listOf("み", "見", 1525, 694, 694),
                listOf("み", "観", 2745, 701, 701),
                listOf("み", "診", 3412, 701, 701),
                listOf("み", "未", 11, 2624, 2624),
                listOf("み", "味", 3231, 1949, 1949),
                listOf("て", "て", 0, 348, 348),
                listOf("て", "手", 8, 1876, 1876),
                listOf("みて", "みて", 4421, 836, 836),
                listOf("みて", "満て", 4694, 836, 836),
                listOf("みて", "充て", 5103, 836, 836),
                listOf("みて", "三手", 5446, 1924, 1924),
                listOf("みて", "ミテ", 7955, 1851, 1851)
            )
        )
        val (sudachiFile, sudachiDict) = buildTempMmapDict(
            listOf(Triple("みてあ", "ミテア", 7835))
        )
        try {
            val e = KanaKanjiEngine(null)
            e.setConnectionMatrix(ConnectionMatrix.loadFromBinaryFile(resolveRepoFile("app/src/main/assets/mozc/connection_data.bin")))
            e.attachMmapDictionaryForTesting("mozc_general", mozcDict)
            e.attachMmapDictionaryForTesting("sudachidict", sudachiDict)

            val base = e.getBaseCandidates("みて", "DM")
            assertEquals("見て must rank #1 for DM+みて, got ${base.take(8).map { "${it.surface}(${it.source},${it.dictCost})" }}", "見て", base.first().surface)

            val topPool = LlmReranker.buildBalancedTopPool(base.filter { it.surface != "みて" }, 2)
            assertTrue("見て must enter topPool", topPool.any { it.surface == "見て" })

            val nlls = mapOf(
                "見て" to 11.2f,
                "観て" to 15.8f,
                "診て" to 17.5f,
                "満て" to 21.0f,
                "充て" to 22.0f,
                "三手" to 24.0f
            )
            val ranked = LlmReranker.scoreAndRankPool(
                topPool = topPool,
                scores = FloatArray(topPool.size) { i -> nlls[topPool[i].surface] ?: 25.0f },
                currentShownTop1 = null,
                weightAlpha = 0.0f,
                lambdaObs = 0.5f,
                gammaUser = 3.0f,
                targetInputLength = 2,
                hasExactFullSpanStage2 = true
            )
            assertEquals("見て must win #1 in Stage-2 rerank", "見て", ranked.first().surface)
        } finally {
            mozcDict.close()
            sudachiDict.close()
            mozcFile.delete()
            sudachiFile.delete()
        }
    }

    @Test
    fun `two-mora synthesis generalizes to productive phrases without regressing exact words or junk guards`() {
        val top1Expected = listOf(
            "てが" to "手が",
            "きに" to "気に",
            "めの" to "目の",
            "てに" to "手に",
            "きて" to "来て",
            "でて" to "出て",
            "ねて" to "寝て"
        )
        for ((reading, expected) in top1Expected) {
            val top2 = engine.getBaseCandidates(reading, "").take(2).map { it.surface }
            assertTrue("Expected '$expected' in Top-2 for '$reading', got $top2", expected in top2)
        }

        val top2Expected = listOf(
            "さの" to "差の",
            "みに" to "見に",
            "なの" to "名の"
        )
        for ((reading, expected) in top2Expected) {
            val top3 = engine.getBaseCandidates(reading, "").take(3).map { it.surface }
            assertTrue("Expected '$expected' in Top-3 for '$reading', got $top3", expected in top3)
        }

        val exactControls = listOf(
            "うみ" to "海",
            "ぜひ" to "是非",
            "ごご" to "午後",
            "いか" to "以下",
            "ひと" to "人",
            "とき" to "時",
            "いま" to "今",
            "はる" to "春",
            "あめ" to "雨",
            "ぶひ" to "部費"
        )
        for ((reading, expected) in exactControls) {
            val first = engine.getBaseCandidates(reading, "").firstOrNull()?.surface
            assertEquals("Single-morpheme control '$reading' must keep '$expected' at Rank 1", expected, first)
        }

        // Guard against junk 1+1 synthesis on common prefix readings
        assertFalse("'ござ' must not synthesize junk viterbi 1+1", engine.getBaseCandidates("ござ", "").any { it.source == "viterbi" })
        assertFalse("'くだ' must not synthesize junk viterbi 1+1", engine.getBaseCandidates("くだ", "").any { it.source == "viterbi" })
    }

    @Test
    fun `stripActiveComposingReading removes only trailing active reading`() {
        assertEquals("午後12", VoiceTouchInputArbitrator.stripActiveComposingReading("午後12じに", "じに"))
        assertEquals("DM", VoiceTouchInputArbitrator.stripActiveComposingReading("DMみて", "みて"))
        assertEquals("歌川広重", VoiceTouchInputArbitrator.stripActiveComposingReading("歌川広重てん", "てん"))
        assertEquals("ありがとう", VoiceTouchInputArbitrator.stripActiveComposingReading("ありがとうありがとう", "ありがとう"))
        assertEquals("午後12", VoiceTouchInputArbitrator.stripActiveComposingReading("午後12", "じに"))
        assertEquals("午後12", VoiceTouchInputArbitrator.stripActiveComposingReading("午後12", ""))
    }
}
