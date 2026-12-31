package com.example.myasr

import com.example.myasr.context.ime.presentation.KeyboardHeightManager
import com.example.myasr.context.kanakanji.domain.ConnectionMatrix
import com.example.myasr.context.kanakanji.domain.ConversionCandidate
import com.example.myasr.context.kanakanji.domain.KanaKanjiEngine
import com.example.myasr.context.kanakanji.domain.MmapDictionary
import com.example.myasr.context.kanakanji.domain.NextPhrasePredictor
import com.example.myasr.context.reranking.domain.CandidateRerankJudgement
import com.example.myasr.context.reranking.infrastructure.LlmReranker
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.math.BigInteger
import java.security.MessageDigest

/**
 * Live Zero-Leakage Paired Mozc-vs-Production-SLM Evaluation (EIS-v2 CUJ-2).
 *
 * Pairs post-Finding-37 full-sequence NLLs from `eval/lm_first_nll_cache.json`
 * (247 items: 227 non-user_dict for CUJ-2 + 20 user_dict for G8) against:
 * - Real live JVM `KanaKanjiEngine` + `ConnectionMatrix` costs & rankings
 *   (NEVER reads synthetic/leaked `mozc_cost` from the JSON file)
 * - Real production DMN `CandidateRerankJudgement.slmInvocationGate` (`smart_safe`)
 * - Real production `LlmReranker.Companion.scoreAndRankPool` with production constants
 *   (`alpha=0.00f`, `lambdaObs=0.50f`, `gammaUser=3.00f`, `hysteresisDelta=0.0f`)
 *
 * Export JSON for EIS-v2 with:
 *   ./gradlew testDebugUnitTest --tests "com.example.myasr.LiveSlmPairedEvaluationTest" -Djotinput.exportLiveSlmPaired=true
 */
class LiveSlmPairedEvaluationTest {

    data class RawCandidate(
        val surface: String,
        val source: String,
        val priority: Float,
        val obsPenalty: Float,
        val nll: Float
    )

    data class PairedItem(
        val id: String,
        val split: String,
        val category: String,
        val context: String,
        val input: String,
        val target: String,
        val candidates: List<RawCandidate>
    )

    data class MorphEntry(
        val cost: Int,
        val lid: Int,
        val rid: Int
    )

    data class EvalOutcome(
        val item: PairedItem,
        val mozcOrder: List<String>,
        val shippedOrder: List<String>,
        val mozcRank: Int?,
        val slmRank: Int?,
        val slmInvoked: Boolean,
        val gateReason: String,
        val mozcSec: Double,
        val slmSec: Double
    )

    companion object {
        private lateinit var repoRoot: File
        private lateinit var engine: KanaKanjiEngine
        private lateinit var predictor: NextPhrasePredictor
        private var connectionMatrix: ConnectionMatrix? = null
        private var mmapDictionary: MmapDictionary? = null
        private lateinit var exactDictMap: Map<String, Map<String, MorphEntry>>
        private lateinit var surfDictMap: Map<String, List<MorphEntry>>
        private lateinit var items: List<PairedItem>

        // Official EIS-v2 KLM constants (eval/eis/klm.py & docs/prd_top_level.md §5.3)
        private const val K_FLICK = 0.40
        private const val C_1 = 0.40
        private const val C_STEP = 0.30
        private const val C_LIST_BASE = 2.00
        private const val C_NONE_BASE = 1.50
        private const val WAIT_FREE_KEY_S = 0.10

        // Latency estimates (ms): Mozc fast-path vs P1c Pixel 10 Pro estimate (eval/slm_10x_speedup_eval_results.json)
        private const val MOZC_LATENCY_MS = 0.55
        private const val SLM_P1C_PIXEL_LATENCY_MS = 32.4

        private const val VOICED_KANA =
            "がぎぐげござじずぜぞだぢづでどばびぶべぼぱぴぷぺぽゔガギグゲゴザジズゼゾダヂヅデドバビブベボパピプペポヴ"
        private const val SMALL_KANA = "ぁぃぅぇぉゃゅょっゎァィゥェォャュョッヮ"

        private fun resolveRepoRoot(): File {
            var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
            while (dir != null) {
                if (File(dir, "docs/manifest.yaml").isFile) {
                    return dir
                }
                dir = dir.parentFile
            }
            throw IllegalStateException("Cannot locate repo root from ${System.getProperty("user.dir")}")
        }

        private fun splitOf(itemId: String): String {
            val digest = MessageDigest.getInstance("MD5").digest(itemId.toByteArray(Charsets.UTF_8))
            val bucket = BigInteger(1, digest).mod(BigInteger.valueOf(100L)).toInt()
            return if (bucket < 30) "test" else "dev"
        }

        private fun estKanaKeystrokes(reading: String): Double {
            var strokes = 0.0
            for (ch in reading) {
                strokes += if (ch in VOICED_KANA || ch in SMALL_KANA) 2.0 else 1.0
            }
            return strokes
        }

        private fun selectCost(rank: Int?): Double {
            if (rank == null || rank <= 0) return C_NONE_BASE + 2.0 * C_1
            if (rank == 1) return C_1
            if (rank <= 5) return C_1 + C_STEP * (rank - 1)
            return C_LIST_BASE + C_STEP * (rank - 5)
        }

        private fun flickTime(input: String, rank: Int?, latencyMs: Double): Double {
            val keys = estKanaKeystrokes(input)
            val waitS = maxOf(0.0, latencyMs / 1000.0 - WAIT_FREE_KEY_S)
            val base = K_FLICK * keys + waitS + selectCost(rank)
            return if (rank == null) base + K_FLICK * keys else base
        }

        private fun loadDictMaps(dictFile: File) {
            val exact = HashMap<String, HashMap<String, MorphEntry>>()
            val surf = HashMap<String, MutableList<MorphEntry>>()
            dictFile.forEachLine(Charsets.UTF_8) { line ->
                val parts = line.split('\t')
                if (parts.size < 5) return@forEachLine
                val r = parts[0]
                val lid = parts[1].toIntOrNull() ?: return@forEachLine
                val rid = parts[2].toIntOrNull() ?: return@forEachLine
                val cost = parts[3].toIntOrNull() ?: return@forEachLine
                val surface = parts[4]
                val entry = MorphEntry(cost, lid, rid)
                val em = exact.getOrPut(r) { HashMap() }
                val prev = em[surface]
                if (prev == null || cost < prev.cost) {
                    em[surface] = entry
                }
                surf.getOrPut(surface) { ArrayList() }.add(entry)
            }
            // Mirrors eval/evaluate_slm_10x_speedup_profiles.py canonical function words
            data class CanonicalRow(val r: String, val s: String, val lid: Int, val rid: Int, val cost: Int)
            val canonical = listOf(
                CanonicalRow("は", "は", 283, 283, 50),
                CanonicalRow("が", "が", 332, 332, 50),
                CanonicalRow("を", "を", 379, 379, 50),
                CanonicalRow("に", "に", 372, 372, 50),
                CanonicalRow("で", "で", 370, 370, 50),
                CanonicalRow("と", "と", 371, 371, 50),
                CanonicalRow("の", "の", 433, 433, 50),
                CanonicalRow("も", "も", 284, 284, 50),
                CanonicalRow("へ", "へ", 375, 375, 50),
                CanonicalRow("から", "から", 330, 330, 50),
                CanonicalRow("まで", "まで", 314, 314, 50),
                CanonicalRow("です", "です", 172, 172, 50),
                CanonicalRow("ます", "ます", 240, 240, 50),
                CanonicalRow("きょう", "今日", 1851, 1851, 50),
                CanonicalRow("てんき", "天気", 1851, 1851, 50),
                CanonicalRow("いい", "良い", 2429, 2429, 50),
                CanonicalRow("よい", "良い", 2429, 2429, 50)
            )
            for (row in canonical) {
                val entry = MorphEntry(row.cost, row.lid, row.rid)
                val em = exact.getOrPut(row.r) { HashMap() }
                val prev = em[row.s]
                if (prev == null || row.cost < prev.cost) {
                    em[row.s] = entry
                }
                surf.getOrPut(row.s) { ArrayList() }.add(entry)
            }
            for (lst in surf.values) {
                lst.sortBy { it.cost }
            }
            exactDictMap = exact
            surfDictMap = surf
        }

        private fun transitionCost(rid: Int, lid: Int): Int {
            return connectionMatrix?.getTransitionCost(rid, lid) ?: 0
        }

        private fun surfaceMorphologyCost(surface: String): Int {
            val n = surface.length
            if (n == 0) return 15000
            data class DpState(val cost: Int, val rid: Int, val segCount: Int)
            val dp = Array(n + 1) { ArrayList<DpState>() }
            dp[0].add(DpState(0, 0, 0))
            for (i in 0 until n) {
                if (dp[i].isEmpty()) continue
                dp[i].sortBy { it.cost }
                val beam = if (dp[i].size > 4) dp[i].subList(0, 4) else dp[i]
                for ((pathCost, lastRid, segCount) in beam) {
                    var matchedAny = false
                    val maxJ = minOf(n, i + 12)
                    for (j in (i + 1)..maxJ) {
                        val sub = surface.substring(i, j)
                        val entries = surfDictMap[sub]
                        if (entries != null) {
                            matchedAny = true
                            val limit = minOf(3, entries.size)
                            for (k in 0 until limit) {
                                val e = entries[k]
                                val trans = transitionCost(lastRid, e.lid)
                                val c = pathCost + e.cost.coerceAtLeast(0) + trans
                                dp[j].add(DpState(c, if (e.rid > 0) e.rid else lastRid, segCount + 1))
                            }
                        }
                    }
                    val pen = if (matchedAny) 16000 else 12000
                    dp[i + 1].add(DpState(pathCost + pen, lastRid, segCount + 1))
                }
            }
            if (dp[n].isEmpty()) return 15000
            val best = dp[n].minByOrNull { it.cost + transitionCost(it.rid, 0) } ?: return 15000
            val totalCost = best.cost + transitionCost(best.rid, 0)
            return (totalCost / maxOf(1, best.segCount)).coerceIn(1, 15000)
        }

        private fun loadItems(): List<PairedItem> {
            val arr = JSONArray(File(repoRoot, "eval/lm_first_nll_cache.json").readText(Charsets.UTF_8))
            val out = ArrayList<PairedItem>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val id = obj.getString("id")
                val cArr = obj.getJSONArray("candidates")
                val nArr = obj.getJSONArray("nlls")
                val cands = ArrayList<RawCandidate>(cArr.length())
                for (j in 0 until cArr.length()) {
                    val cObj = cArr.getJSONObject(j)
                    // Intentionally ignore synthetic/leaked `mozc_cost` from JSON
                    cands.add(
                        RawCandidate(
                            surface = cObj.getString("surface"),
                            source = cObj.optString("source", "system"),
                            priority = cObj.optDouble("priority", 0.0).toFloat(),
                            obsPenalty = cObj.optDouble("obs_penalty", 0.0).toFloat(),
                            nll = nArr.getDouble(j).toFloat()
                        )
                    )
                }
                out.add(
                    PairedItem(
                        id = id,
                        split = splitOf(id),
                        category = obj.getString("category"),
                        context = obj.optString("context", ""),
                        input = obj.getString("input"),
                        target = obj.getString("target"),
                        candidates = cands
                    )
                )
            }
            return out
        }

        private fun evaluateItem(item: PairedItem, candidateOverride: List<RawCandidate> = item.candidates): EvalOutcome {
            predictor.clearHistory()
            engine.clearHistory()

            val liveBase = engine.getBaseCandidates(item.input, contextPrefix = item.context)
            val liveRankMap = HashMap<String, Int>()
            val liveCostMap = HashMap<String, Int>()
            var fullSpanBestCost = 5000
            var hasFullSpanLiveCost = false
            for ((idx, c) in liveBase.withIndex()) {
                if (c.isPrediction || c.source == "viterbi_prefix" || c.reading.length != item.input.length) continue
                val key = c.surface.trim()
                if (key !in liveRankMap) {
                    liveRankMap[key] = idx
                    liveCostMap[key] = c.dictCost
                    if (c.dictCost > 0 && (!hasFullSpanLiveCost || c.dictCost < fullSpanBestCost)) {
                        fullSpanBestCost = c.dictCost
                        hasFullSpanLiveCost = true
                    }
                }
            }
            val mmapExactCost = HashMap<String, Int>()
            mmapDictionary?.getExactTokens(item.input, 128)?.forEach { tok ->
                val prev = mmapExactCost[tok.surface]
                if (prev == null || tok.cost < prev) {
                    mmapExactCost[tok.surface] = tok.cost
                }
            }
            val exactMap = exactDictMap[item.input]

            data class EnrichedCandidate(
                val cand: ConversionCandidate,
                val nll: Float,
                val liveRank: Int,
                val sortKey: Int
            )

            val enriched = candidateOverride.map { rc ->
                val liveCost = liveCostMap[rc.surface]
                val dictCost = when {
                    liveCost != null && liveCost > 0 -> liveCost
                    rc.surface in mmapExactCost -> mmapExactCost[rc.surface]!!.coerceIn(1, 15000)
                    exactMap != null && rc.surface in exactMap -> exactMap[rc.surface]!!.cost.coerceIn(1, 15000)
                    rc.surface == item.input -> minOf(15000, maxOf(fullSpanBestCost + 2500, 7000))
                    else -> surfaceMorphologyCost(rc.surface)
                }
                val isExactUser = rc.source == "user" && rc.obsPenalty == 0.0f
                val sortKey = if (isExactUser) {
                    -100_000 - (rc.priority * 1000f).toInt()
                } else {
                    dictCost + (rc.obsPenalty * 12_000f).toInt()
                }
                val conv = ConversionCandidate(
                    surface = rc.surface,
                    reading = item.input,
                    isPrediction = false,
                    source = rc.source,
                    dictCost = dictCost,
                    priority = rc.priority,
                    obsPenalty = rc.obsPenalty
                )
                EnrichedCandidate(
                    cand = conv,
                    nll = rc.nll,
                    liveRank = liveRankMap[rc.surface] ?: Int.MAX_VALUE,
                    sortKey = sortKey
                )
            }

            // Order-invariant Mozc baseline order (completely independent of JSON candidate order)
            val mozcSorted = enriched.sortedWith(
                compareBy<EnrichedCandidate> { it.sortKey }
                    .thenBy { it.liveRank }
                    .thenBy { it.cand.surface }
            )
            val mozcPool = mozcSorted.map { it.cand }
            val mozcNlls = FloatArray(mozcSorted.size) { mozcSorted[it].nll }
            val mozcOrder = mozcPool.map { it.surface }

            // Real production DMN SlmInvocationGate (smart_safe)
            val gateDecision = CandidateRerankJudgement.judgeSlmInvocationGate(
                CandidateRerankJudgement.extractSlmInvocationGateInput(
                    candidates = mozcPool,
                    reading = item.input,
                    isExplicitConversion = true,
                    isRerankEnabled = true,
                    isSlmReady = true
                )
            )

            // Real production LlmReranker.scoreAndRankPool with production constants
            val shippedOrder = if (gateDecision.shouldInvokeSlm) {
                LlmReranker.Companion.scoreAndRankPool(
                    topPool = mozcPool,
                    scores = mozcNlls,
                    currentShownTop1 = null,
                    weightAlpha = KeyboardHeightManager.DEFAULT_SLM_WEIGHT_ALPHA,
                    lambdaObs = KeyboardHeightManager.DEFAULT_SLM_LAMBDA_OBS,
                    gammaUser = KeyboardHeightManager.DEFAULT_SLM_GAMMA_USER,
                    targetInputLength = item.input.length,
                    hysteresisDelta = 0.0f,
                    hasContext = item.context.isNotBlank()
                ).map { it.surface }
            } else {
                mozcOrder
            }

            val mozcRank = mozcOrder.indexOf(item.target).takeIf { it >= 0 }?.plus(1)
            val slmRank = shippedOrder.indexOf(item.target).takeIf { it >= 0 }?.plus(1)
            val mozcSec = flickTime(item.input, mozcRank, MOZC_LATENCY_MS)
            val slmLat = if (gateDecision.shouldInvokeSlm) SLM_P1C_PIXEL_LATENCY_MS else MOZC_LATENCY_MS
            val slmSec = flickTime(item.input, slmRank, slmLat)

            return EvalOutcome(
                item = item,
                mozcOrder = mozcOrder,
                shippedOrder = shippedOrder,
                mozcRank = mozcRank,
                slmRank = slmRank,
                slmInvoked = gateDecision.shouldInvokeSlm,
                gateReason = gateDecision.reason,
                mozcSec = mozcSec,
                slmSec = slmSec
            )
        }

        private fun computeEis(outcomes: List<EvalOutcome>, useSlm: Boolean): Double {
            val chars = outcomes.sumOf { it.item.target.length.toDouble() }
            val secs = outcomes.sumOf { if (useSlm) it.slmSec else it.mozcSec }
            return if (secs > 0.0) 60.0 * chars / secs else 0.0
        }

        private fun top1Pct(outcomes: List<EvalOutcome>, useSlm: Boolean): Double {
            if (outcomes.isEmpty()) return 0.0
            val hits = outcomes.count { (if (useSlm) it.slmRank else it.mozcRank) == 1 }
            return 100.0 * hits / outcomes.size
        }

        @JvmStatic
        @BeforeClass
        fun setUpClass() {
            repoRoot = resolveRepoRoot()
            predictor = NextPhrasePredictor(null)
            engine = KanaKanjiEngine(null)
            engine.predictor = predictor

            val dictFile = listOf(
                File(repoRoot, "app/src/test/resources/mozc/base_dictionary.tsv"),
                File(repoRoot, "tools/mozc_dict/base_dictionary.tsv")
            ).first { it.exists() }
            dictFile.inputStream().use { engine.initializeWithStream(it) }
            loadDictMaps(dictFile)

            val sysDictFile = listOf(
                File(repoRoot, "app/src/test/resources/mozc/system_dictionary.bin"),
                File(repoRoot, "tools/mozc_dict/system_dictionary.bin")
            ).firstOrNull { it.exists() && it.length() > 64 }
            requireNotNull(sysDictFile) { "system_dictionary.bin not found for LiveSlmPairedEvaluationTest" }
            val loadedMmap = requireNotNull(MmapDictionary.loadFromFile(sysDictFile)) {
                "Failed to load system_dictionary.bin"
            }
            mmapDictionary = loadedMmap
            engine.attachMmapDictionaryForTesting("mozc_general", loadedMmap)

            val connFile = File(repoRoot, "app/src/main/assets/mozc/connection_data.bin")
            if (connFile.exists() && connFile.length() > 1000) {
                ConnectionMatrix.loadFromBinaryFile(connFile)?.let {
                    connectionMatrix = it
                    engine.setConnectionMatrix(it)
                }
            }

            items = loadItems()
        }
    }

    @Test
    fun testZeroLeakageOrderInvariance() {
        assertEquals("Expected 247 items in lm_first_nll_cache.json", 247, items.size)
        for (item in items) {
            val fwd = evaluateItem(item, item.candidates)
            val rev = evaluateItem(item, item.candidates.reversed())
            assertEquals("no_slm order must be invariant to JSON input order (${item.id})", fwd.mozcOrder, rev.mozcOrder)
            assertEquals("shipped order must be invariant to JSON input order (${item.id})", fwd.shippedOrder, rev.shippedOrder)
        }
    }

    @Test
    fun testLiveSlmPairedEvaluationBeatsMozcAndPreservesInvariants() {
        val outcomes = items.map { evaluateItem(it) }
        val nonUser = outcomes.filter { it.item.category != "user_dict" }
        val userDict = outcomes.filter { it.item.category == "user_dict" }
        assertEquals("Expected 227 non-user_dict items", 227, nonUser.size)
        assertEquals("Expected 20 user_dict items", 20, userDict.size)

        val devNonUser = nonUser.filter { it.item.split == "dev" }
        val testNonUser = nonUser.filter { it.item.split == "test" }
        val homoNonUser = nonUser.filter { it.item.category == "homophone" }
        val emptyCtxNonUser = nonUser.filter { it.item.context.isBlank() }

        val devMozcEis = computeEis(devNonUser, useSlm = false)
        val devSlmEis = computeEis(devNonUser, useSlm = true)
        val testMozcEis = computeEis(testNonUser, useSlm = false)
        val testSlmEis = computeEis(testNonUser, useSlm = true)

        val devMozcT1 = top1Pct(devNonUser, useSlm = false)
        val devSlmT1 = top1Pct(devNonUser, useSlm = true)
        val testMozcT1 = top1Pct(testNonUser, useSlm = false)
        val testSlmT1 = top1Pct(testNonUser, useSlm = true)

        val homoMozcT1 = top1Pct(homoNonUser, useSlm = false)
        val homoSlmT1 = top1Pct(homoNonUser, useSlm = true)

        val emptyMozcEis = computeEis(emptyCtxNonUser, useSlm = false)
        val emptySlmEis = computeEis(emptyCtxNonUser, useSlm = true)
        val userSlmT1 = top1Pct(userDict, useSlm = true)

        println("[LiveSlmPairedEvaluationTest] Live JVM Mozc vs Production SLM (alpha=${KeyboardHeightManager.DEFAULT_SLM_WEIGHT_ALPHA}, lambdaObs=${KeyboardHeightManager.DEFAULT_SLM_LAMBDA_OBS}, gammaUser=${KeyboardHeightManager.DEFAULT_SLM_GAMMA_USER}):")
        println("  DEV  (n=${devNonUser.size}): Mozc EIS=${String.format("%.2f", devMozcEis)} (${String.format("%.1f", devMozcT1)}%) -> SLM EIS=${String.format("%.2f", devSlmEis)} (${String.format("%.1f", devSlmT1)}%, delta=${String.format("%+.2f", devSlmEis - devMozcEis)})")
        println("  TEST (n=${testNonUser.size}): Mozc EIS=${String.format("%.2f", testMozcEis)} (${String.format("%.1f", testMozcT1)}%) -> SLM EIS=${String.format("%.2f", testSlmEis)} (${String.format("%.1f", testSlmT1)}%, delta=${String.format("%+.2f", testSlmEis - testMozcEis)})")
        println("  HOMO (n=${homoNonUser.size}): Mozc Top-1=${String.format("%.1f", homoMozcT1)}% -> SLM Top-1=${String.format("%.1f", homoSlmT1)}%")
        println("  EMPTY_CTX (n=${emptyCtxNonUser.size}): Mozc EIS=${String.format("%.2f", emptyMozcEis)} -> SLM EIS=${String.format("%.2f", emptySlmEis)} (delta=${String.format("%+.2f", emptySlmEis - emptyMozcEis)})")
        println("  USER_DICT (n=${userDict.size}): SLM Top-1=${String.format("%.1f", userSlmT1)}%")
        for (cat in listOf("homophone", "phrase", "diagnostic", "observation", "natural")) {
            val sub = nonUser.filter { it.item.category == cat }
            val mE = computeEis(sub, false)
            val sE = computeEis(sub, true)
            println("  CAT $cat (n=${sub.size}): Mozc=${String.format("%.2f", mE)} (${String.format("%.1f", top1Pct(sub, false))}%) -> SLM=${String.format("%.2f", sE)} (${String.format("%.1f", top1Pct(sub, true))}%, ${String.format("%+.2f", sE - mE)})")
        }

        if (System.getProperty("jotinput.exportLiveSlmPaired") == "true") {
            val outFile = File(repoRoot, "eval/eis/live_slm_paired_results.json")
            outFile.parentFile?.mkdirs()
            val itemsJson = JSONArray()
            for (o in nonUser) {
                itemsJson.put(
                    JSONObject().apply {
                        put("id", o.item.id)
                        put("split", o.item.split)
                        put("category", o.item.category)
                        put("has_context", o.item.context.isNotBlank())
                        put("input", o.item.input)
                        put("target", o.item.target)
                        put("target_chars", o.item.target.length)
                        put("slm_invoked", o.slmInvoked)
                        put("gate_reason", o.gateReason)
                        put("mozc_rank", o.mozcRank ?: JSONObject.NULL)
                        put("slm_rank", o.slmRank ?: JSONObject.NULL)
                        put("mozc_sec", Math.round(o.mozcSec * 10000.0) / 10000.0)
                        put("slm_sec", Math.round(o.slmSec * 10000.0) / 10000.0)
                    }
                )
            }
            val root = JSONObject().apply {
                put("eis_version", "EIS-v2")
                put("source_nll_cache", "eval/lm_first_nll_cache.json")
                put("dictionary_mode", "system_dictionary.bin+base_dictionary.tsv")
                put("dict_prior_policy", "context_adaptive_rel_hinge_dz3000_div6000")
                put("scoring", "LlmReranker.scoreAndRankPool + CandidateRerankJudgement.slmInvocationGate")
                put("prod_alpha", KeyboardHeightManager.DEFAULT_SLM_WEIGHT_ALPHA.toDouble())
                put("prod_lambda_obs", KeyboardHeightManager.DEFAULT_SLM_LAMBDA_OBS.toDouble())
                put("prod_gamma_user", KeyboardHeightManager.DEFAULT_SLM_GAMMA_USER.toDouble())
                put("mozc_latency_ms", MOZC_LATENCY_MS)
                put("slm_p1c_pixel_latency_ms", SLM_P1C_PIXEL_LATENCY_MS)
                put("total_non_user_cases", nonUser.size)
                put("dev_cases", devNonUser.size)
                put("test_cases", testNonUser.size)
                put("user_dict_cases", userDict.size)
                put("summary", JSONObject().apply {
                    put("dev_mozc_eis", Math.round(devMozcEis * 100.0) / 100.0)
                    put("dev_slm_eis", Math.round(devSlmEis * 100.0) / 100.0)
                    put("dev_mozc_top1_pct", Math.round(devMozcT1 * 100.0) / 100.0)
                    put("dev_slm_top1_pct", Math.round(devSlmT1 * 100.0) / 100.0)
                    put("test_mozc_eis", Math.round(testMozcEis * 100.0) / 100.0)
                    put("test_slm_eis", Math.round(testSlmEis * 100.0) / 100.0)
                    put("test_mozc_top1_pct", Math.round(testMozcT1 * 100.0) / 100.0)
                    put("test_slm_top1_pct", Math.round(testSlmT1 * 100.0) / 100.0)
                    put("homophone_mozc_top1_pct", Math.round(homoMozcT1 * 100.0) / 100.0)
                    put("homophone_slm_top1_pct", Math.round(homoSlmT1 * 100.0) / 100.0)
                    put("empty_ctx_mozc_eis", Math.round(emptyMozcEis * 100.0) / 100.0)
                    put("empty_ctx_slm_eis", Math.round(emptySlmEis * 100.0) / 100.0)
                    put("user_dict_top1_pct", Math.round(userSlmT1 * 100.0) / 100.0)
                })
                put("items", itemsJson)
            }
            outFile.writeText(root.toString(2), Charsets.UTF_8)
            println("  Exported live SLM paired results to ${outFile.absolutePath}")
        }

        // Assertions required by EIS-v2 & G8
        assertTrue("SLM Top-1 ($devSlmT1%) must beat Mozc ($devMozcT1%) on dev", devSlmT1 > devMozcT1)
        assertTrue("SLM Top-1 ($testSlmT1%) must beat Mozc ($testMozcT1%) on test", testSlmT1 > testMozcT1)
        assertTrue(
            "SLM Homophone Top-1 ($homoSlmT1%) must beat Mozc ($homoMozcT1%) by >= 20pt",
            homoSlmT1 >= homoMozcT1 + 20.0
        )
        assertTrue("SLM EIS ($devSlmEis) must beat Mozc ($devMozcEis) on dev", devSlmEis > devMozcEis)
        assertTrue("SLM EIS ($testSlmEis) must beat Mozc ($testMozcEis) on test", testSlmEis > testMozcEis)
        assertTrue(
            "Empty-context SLM EIS ($emptySlmEis) must not regress below Mozc ($emptyMozcEis) - 0.5 cpm",
            emptySlmEis >= emptyMozcEis - 0.5
        )
        assertEquals("User dictionary Top-1 must remain 100% (G8)", 100.0, userSlmT1, 0.001)
    }
}
