package com.example.myasr

import com.example.myasr.context.kanakanji.domain.ConnectionMatrix
import com.example.myasr.context.kanakanji.domain.KanaKanjiEngine
import com.example.myasr.context.kanakanji.domain.MmapDictionary
import com.example.myasr.context.kanakanji.domain.NextPhrasePredictor
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File

/**
 * P0-4: Live Zero-Leakage Natural Corpus CUJ-2 Evaluation.
 *
 * Evaluates the live JVM KanaKanjiEngine + ConnectionMatrix + NextPhrasePredictor
 * on a deterministic stratified 400-case clean-hiragana slice (200 dev + 200 test)
 * drawn from `tools/eval_dataset_10000.jsonl` using the official frozen split
 * `tools/mozc_eval/splits.json`.
 *
 * No fabricated half-prefix shortcuts: predictive typing is strictly measured via
 * real 0-char (`NextPhrasePredictor.predict`), 1-char, and 2-char queries, falling
 * back to full-reading conversion when absent from Top-3.
 *
 * Export JSON for EIS-v2 with:
 *   ./gradlew testDebugUnitTest --tests "com.example.myasr.LiveCuj2CorpusEvaluationTest" -Djotinput.exportLiveCuj2=true
 */
class LiveCuj2CorpusEvaluationTest {

    data class CorpusCase(
        val id: String,
        val split: String,
        val domain: String,
        val category: String,
        val contextPrev: String,
        val inputYomi: String,
        val groundTruth: String,
        val alternatives: Set<String>
    )

    companion object {
        private lateinit var repoRoot: File
        private lateinit var engine: KanaKanjiEngine
        private lateinit var predictor: NextPhrasePredictor
        private lateinit var cases: List<CorpusCase>

        // Official EIS-v2 KLM constants (eval/eis/klm.py & docs/prd_top_level.md §5.3)
        private const val K_FLICK = 0.40
        private const val C_1 = 0.40
        private const val C_STEP = 0.30
        private const val C_LIST_BASE = 2.00
        private const val C_NONE_BASE = 1.50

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

        private fun isCleanHiragana(yomi: String): Boolean {
            if (yomi.length < 2) return false
            return yomi.all { ch -> ch in '\u3040'..'\u309f' || ch == 'ー' }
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

        private fun loadStratifiedCases(): List<CorpusCase> {
            val splitsJson = JSONObject(File(repoRoot, "tools/mozc_eval/splits.json").readText(Charsets.UTF_8))
            val devIds = HashSet<String>()
            val devArr = splitsJson.getJSONArray("devIds")
            for (i in 0 until devArr.length()) devIds.add(devArr.getString(i))
            val testIds = HashSet<String>()
            val testArr = splitsJson.getJSONArray("testIds")
            for (i in 0 until testArr.length()) testIds.add(testArr.getString(i))

            val buckets = mutableMapOf<Pair<String, String>, MutableList<CorpusCase>>()
            File(repoRoot, "tools/eval_dataset_10000.jsonl").forEachLine(Charsets.UTF_8) { line ->
                if (line.isBlank()) return@forEachLine
                val obj = JSONObject(line)
                val id = obj.getString("id")
                val split = when {
                    id in devIds -> "dev"
                    id in testIds -> "test"
                    else -> return@forEachLine
                }
                val yomi = obj.getString("input_yomi").trim()
                if (!isCleanHiragana(yomi)) return@forEachLine
                val gt = obj.getString("ground_truth").trim()
                if (gt.isEmpty()) return@forEachLine
                val alts = mutableSetOf(gt)
                val altArr = obj.optJSONArray("alternatives")
                if (altArr != null) {
                    for (j in 0 until altArr.length()) {
                        val a = altArr.getString(j).trim()
                        if (a.isNotEmpty()) alts.add(a)
                    }
                }
                val domain = obj.optString("domain", "web_article")
                val category = obj.optString("category", "general")
                val ctxPrev = obj.optString("context_prev", "")
                val key = split to domain
                buckets.getOrPut(key) { mutableListOf() }.add(
                    CorpusCase(id, split, domain, category, ctxPrev, yomi, gt, alts)
                )
            }

            // Deterministic domain quotas per split (200 dev + 200 test = 400 total)
            val quotas = listOf("dialogue" to 60, "homophone_matrix" to 40, "web_article" to 100)
            val selected = mutableListOf<CorpusCase>()
            for (split in listOf("dev", "test")) {
                val splitPicked = mutableListOf<CorpusCase>()
                for ((domain, quota) in quotas) {
                    val pool = buckets[split to domain]?.sortedBy { it.id } ?: emptyList()
                    if (pool.isEmpty()) continue
                    val step = maxOf(1.0, pool.size.toDouble() / quota.toDouble())
                    val picked = mutableListOf<CorpusCase>()
                    var idx = 0.0
                    while (picked.size < quota && idx.toInt() < pool.size) {
                        picked.add(pool[idx.toInt()])
                        idx += step
                    }
                    splitPicked.addAll(picked)
                }
                // Fill remainder from web_article deterministically if a smaller domain ran short
                if (splitPicked.size < 200) {
                    val seen = splitPicked.map { it.id }.toHashSet()
                    val extraPool = (buckets[split to "web_article"] ?: emptyList())
                        .sortedBy { it.id }
                        .filter { it.id !in seen }
                    splitPicked.addAll(extraPool.take(200 - splitPicked.size))
                }
                selected.addAll(splitPicked.take(200))
            }
            return selected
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

            val sysDictFile = listOf(
                File(repoRoot, "app/src/test/resources/mozc/system_dictionary.bin"),
                File(repoRoot, "tools/mozc_dict/system_dictionary.bin")
            ).firstOrNull { it.exists() && it.length() > 64 }
            requireNotNull(sysDictFile) { "system_dictionary.bin not found for LiveCuj2CorpusEvaluationTest" }
            val mmapDict = requireNotNull(MmapDictionary.loadFromFile(sysDictFile)) {
                "Failed to load system_dictionary.bin"
            }
            engine.attachMmapDictionaryForTesting("mozc_general", mmapDict)

            val connFile = File(repoRoot, "app/src/main/assets/mozc/connection_data.bin")
            if (connFile.exists() && connFile.length() > 1000) {
                ConnectionMatrix.loadFromBinaryFile(connFile)?.let { engine.setConnectionMatrix(it) }
            }

            cases = loadStratifiedCases()
        }
    }

    @Test
    fun testLiveZeroLeakageNaturalCorpusCuj2() {
        assertTrue("Expected 400 stratified cases (200 dev + 200 test), got ${cases.size}", cases.size == 400)
        val devCount = cases.count { it.split == "dev" }
        val testCount = cases.count { it.split == "test" }
        assertTrue("Expected 200 dev / 200 test, got $devCount / $testCount", devCount == 200 && testCount == 200)

        val itemsJson = JSONArray()
        var testChars = 0
        var testFullKeys = 0.0
        var testPredKeys = 0.0
        var testFullSecs = 0.0
        var testPredSecs = 0.0
        var testFullTop1 = 0
        var testFullTop3 = 0
        var testPredHit = 0
        var devFullTop1 = 0
        var devFullTop3 = 0

        for (c in cases) {
            // Strict zero cross-item leakage
            predictor.clearHistory()
            engine.clearHistory()

            val fullKeys = estKanaKeystrokes(c.inputYomi)
            val fullStart = System.nanoTime()
            val fullCands = engine.getBaseCandidates(c.inputYomi, contextPrefix = c.contextPrev)
            val fullLatMs = (System.nanoTime() - fullStart) / 1_000_000.0
            val fullRankIdx = fullCands.indexOfFirst { it.surface.trim() in c.alternatives }
            val fullRank: Int? = if (fullRankIdx >= 0) fullRankIdx + 1 else null

            val fullWaitS = maxOf(0.0, fullLatMs / 1000.0 - 0.10)
            val fullSec = (K_FLICK * fullKeys) + fullWaitS + selectCost(fullRank) +
                if (fullRank == null) K_FLICK * fullKeys else 0.0

            // Real predictive prefix strategy (0-char -> 1-char -> 2-char -> full fallback)
            var predStage = "full"
            var predQuery = c.inputYomi
            var predRank: Int? = fullRank
            var predKeys = fullKeys
            var predLatMs = fullLatMs

            val predStart0 = System.nanoTime()
            val zeroCands = if (c.contextPrev.isNotEmpty()) {
                predictor.predict(c.contextPrev, textBeforeCursor = c.contextPrev, suggestPeriod = false)
            } else {
                emptyList()
            }
            val zeroLatMs = (System.nanoTime() - predStart0) / 1_000_000.0
            val zeroIdx = zeroCands.take(3).indexOfFirst { it.surface.trim() in c.alternatives }
            if (zeroIdx >= 0) {
                predStage = "zero"
                predQuery = ""
                predRank = zeroIdx + 1
                predKeys = 0.0
                predLatMs = zeroLatMs
            } else {
                val q1 = c.inputYomi.take(1)
                val s1 = System.nanoTime()
                val c1 = engine.getBaseCandidates(q1, contextPrefix = c.contextPrev)
                val l1 = (System.nanoTime() - s1) / 1_000_000.0
                val idx1 = c1.take(3).indexOfFirst { it.surface.trim() in c.alternatives }
                if (idx1 >= 0) {
                    predStage = "one"
                    predQuery = q1
                    predRank = idx1 + 1
                    predKeys = estKanaKeystrokes(q1)
                    predLatMs = l1
                } else if (c.inputYomi.length > 2) {
                    val q2 = c.inputYomi.take(2)
                    val s2 = System.nanoTime()
                    val c2 = engine.getBaseCandidates(q2, contextPrefix = c.contextPrev)
                    val l2 = (System.nanoTime() - s2) / 1_000_000.0
                    val idx2 = c2.take(3).indexOfFirst { it.surface.trim() in c.alternatives }
                    if (idx2 >= 0) {
                        predStage = "two"
                        predQuery = q2
                        predRank = idx2 + 1
                        predKeys = estKanaKeystrokes(q2)
                        predLatMs = l2
                    }
                }
            }

            val predWaitS = maxOf(0.0, predLatMs / 1000.0 - 0.10)
            val predSec = (K_FLICK * predKeys) + predWaitS + selectCost(predRank) +
                if (predRank == null) K_FLICK * fullKeys else 0.0

            if (c.split == "test") {
                testChars += c.groundTruth.length
                testFullKeys += fullKeys
                testPredKeys += predKeys
                testFullSecs += fullSec
                testPredSecs += predSec
                if (fullRank == 1) testFullTop1++
                if (fullRank != null && fullRank <= 3) testFullTop3++
                if (predStage != "full") testPredHit++
            } else {
                if (fullRank == 1) devFullTop1++
                if (fullRank != null && fullRank <= 3) devFullTop3++
            }

            itemsJson.put(
                JSONObject().apply {
                    put("id", c.id)
                    put("split", c.split)
                    put("domain", c.domain)
                    put("category", c.category)
                    put("target_chars", c.groundTruth.length)
                    put("yomi_len", c.inputYomi.length)
                    put("full_keys", fullKeys)
                    put("full_rank", fullRank ?: JSONObject.NULL)
                    put("full_latency_ms", Math.round(fullLatMs * 1000.0) / 1000.0)
                    put("full_sec", Math.round(fullSec * 10000.0) / 10000.0)
                    put("pred_stage", predStage)
                    put("pred_query_len", predQuery.length)
                    put("pred_keys", predKeys)
                    put("pred_rank", predRank ?: JSONObject.NULL)
                    put("pred_latency_ms", Math.round(predLatMs * 1000.0) / 1000.0)
                    put("pred_sec", Math.round(predSec * 10000.0) / 10000.0)
                }
            )
        }

        val fullTop1Pct = 100.0 * testFullTop1 / testCount
        val fullTop3Pct = 100.0 * testFullTop3 / testCount
        val predHitPct = 100.0 * testPredHit / testCount
        val keyReductionPct = 100.0 * (testFullKeys - testPredKeys) / testFullKeys
        val fullEis = 60.0 * testChars / testFullSecs
        val predEis = 60.0 * testChars / testPredSecs

        println("[LiveCuj2CorpusEvaluationTest] Stratified 400 cases (200 dev / 200 test, zero leakage):")
        println("  DEV  Full Conv: Top-1=${100.0 * devFullTop1 / devCount}%, Top-3=${100.0 * devFullTop3 / devCount}%")
        println("  TEST Full Conv: Top-1=${String.format("%.1f", fullTop1Pct)}%, Top-3=${String.format("%.1f", fullTop3Pct)}%, EIS=${String.format("%.1f", fullEis)} cpm")
        println("  TEST Predictive: Hit=${String.format("%.1f", predHitPct)}%, KeyRed=${String.format("%.1f", keyReductionPct)}%, EIS=${String.format("%.1f", predEis)} cpm")

        if (System.getProperty("jotinput.exportLiveCuj2") == "true") {
            val outFile = File(repoRoot, "eval/eis/live_cuj2_corpus_results.json")
            outFile.parentFile?.mkdirs()
            val root = JSONObject().apply {
                put("eis_version", "EIS-v2")
                put("source_dataset", "tools/eval_dataset_10000.jsonl")
                put("splits_file", "tools/mozc_eval/splits.json")
                put("dictionary_mode", "system_dictionary.bin+base_dictionary.tsv")
                put("total_cases", cases.size)
                put("dev_cases", devCount)
                put("test_cases", testCount)
                put("summary_test", JSONObject().apply {
                    put("full_top1_pct", Math.round(fullTop1Pct * 100.0) / 100.0)
                    put("full_top3_pct", Math.round(fullTop3Pct * 100.0) / 100.0)
                    put("pred_hit_pct", Math.round(predHitPct * 100.0) / 100.0)
                    put("keystroke_reduction_pct", Math.round(keyReductionPct * 100.0) / 100.0)
                    put("full_eis_cpm", Math.round(fullEis * 100.0) / 100.0)
                    put("pred_eis_cpm", Math.round(predEis * 100.0) / 100.0)
                })
                put("items", itemsJson)
            }
            outFile.writeText(root.toString(2), Charsets.UTF_8)
            println("  Exported live CUJ-2 results to ${outFile.absolutePath}")
        }

        // Calibrated non-regression gates (~5% margin below observed baseline: 68.5% Top-1, 73.5% Top-3)
        assertTrue("Full conversion Top-1 ($fullTop1Pct%) must be >= 62%", fullTop1Pct >= 62.0)
        assertTrue("Full conversion Top-3 ($fullTop3Pct%) must be >= 68%", fullTop3Pct >= 68.0)
        assertTrue("Predictive EIS ($predEis) must not regress below full conversion EIS ($fullEis)", predEis >= fullEis)
    }
}
