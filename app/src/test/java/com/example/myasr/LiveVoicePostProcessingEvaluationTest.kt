package com.example.myasr

import com.example.myasr.context.speech.domain.EnglishVoicePostProcessor
import com.example.myasr.context.speech.domain.JapaneseAsrArtifactSanitizer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.math.BigInteger
import java.security.MessageDigest

/**
 * Live Zero-Leakage Voice Post-Processing Evaluation (EIS-v2 CUJ-1, CUJ-3, CUJ-4).
 *
 * Evaluates live JVM domain post-processors on real recorded ASR predictions:
 * - English Voice (`CUJ-4`): Parakeet TDT-CTC 110M outputs (`eval/english_voice/english_voice_eval_results.json`)
 *   through `EnglishVoicePostProcessor.format(..., applyItn = true, isFinal = true)`.
 * - Japanese Voice (`CUJ-1` & `CUJ-3`): ReazonSpeech outputs (`eval/eval_checkpoint.json` x `eval/dataset.json`)
 *   through `JapaneseAsrArtifactSanitizer.sanitize(...)` (isolating TV-caption bracket artifact removal
 *   from `JapaneseNumeralUtils` Arabic numeral normalization against kanji-numeral dataset references).
 *
 * Export JSONs for EIS-v2 with:
 *   ./gradlew testDebugUnitTest --tests "com.example.myasr.LiveVoicePostProcessingEvaluationTest" -Djotinput.exportLiveVoicePost=true
 */
class LiveVoicePostProcessingEvaluationTest {

    companion object {
        // Mirrors eval/eis/klm.py exactly
        private const val K_Q = 0.20
        private const val L_SWITCH = 0.80
        private const val D_DEL = 0.15
        private const val C_1 = 0.40
        private const val C_STEP = 0.30
        private const val K_F = 0.40
        private const val S_MORA = 5.5
        private const val S_EN_WPS = 2.5
        private const val VOICE_OVERHEAD = 0.80
        private const val WAIT_FREE_VOICE = 0.25
        private const val JP_VOICE_LATENCY_S = 0.25

        private val VOICED_KANA =
            "がぎぐげござじずぜぞだぢづでどばびぶべぼぱぴぷぺぽゔガギグゲゴザジズゼゾダヂヅデドバビブベボパピプペポヴ".toSet()
        private val SMALL_KANA = "ぁぃぅぇぉゃゅょっゎァィゥェォャュョッヮ".toSet()
        private val ZERO_MORA = "ゃゅょャュョぁぃぅぇぉ".toSet()
        private val JP_PUNCT_STRIP = Regex("[、。，．！？,.!?\\s「」『』()（）\"']")
        private val EN_WORD_RE = Regex("\\b\\w+\\b")
        private val WS_TOKEN_RE = Regex("[^\\s]+")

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

        private fun isKanji(ch: Char): Boolean = ch in '\u4E00'..'\u9FFF'

        private fun estMoras(text: String): Double {
            var n = 0.0
            for (ch in text) {
                n += when {
                    isKanji(ch) -> 2.0
                    ch in ZERO_MORA -> 0.0
                    else -> 1.0
                }
            }
            return n
        }

        private fun estKanaKeystrokes(text: String): Double {
            var n = 0.0
            for (ch in text) {
                n += when {
                    isKanji(ch) -> 2.4
                    ch in VOICED_KANA || ch in SMALL_KANA -> 2.0
                    else -> 1.0
                }
            }
            return n
        }

        /** Character-level SequenceMatcher-style error spans (LCS diff with mergeGap=1). */
        private fun errorSpans(gt: String, pred: String, mergeGap: Int = 1): List<Pair<String, String>> {
            val n = gt.length
            val m = pred.length
            if (gt == pred) return emptyList()
            val dp = Array(n + 1) { IntArray(m + 1) }
            for (i in n - 1 downTo 0) {
                for (j in m - 1 downTo 0) {
                    dp[i][j] = if (gt[i] == pred[j]) {
                        dp[i + 1][j + 1] + 1
                    } else {
                        maxOf(dp[i + 1][j], dp[i][j + 1])
                    }
                }
            }
            data class Span(val i1: Int, val i2: Int, val j1: Int, val j2: Int)
            val spans = mutableListOf<Span>()
            var cur: Span? = null
            var i = 0
            var j = 0
            while (i < n || j < m) {
                if (i < n && j < m && gt[i] == pred[j]) {
                    val eqStartI = i
                    while (i < n && j < m && gt[i] == pred[j]) {
                        i++
                        j++
                    }
                    val eqLen = i - eqStartI
                    if (cur != null) {
                        if (eqLen > mergeGap) {
                            spans.add(cur)
                            cur = null
                        } else {
                            cur = Span(cur.i1, i, cur.j1, j)
                        }
                    }
                } else {
                    val sI = i
                    val sJ = j
                    while (i < n && (j >= m || gt[i] != pred[j])) {
                        if (j < m && dp[i][j + 1] > dp[i + 1][j]) break
                        i++
                    }
                    while (j < m && (i >= n || gt[i] != pred[j])) {
                        if (i < n && dp[i + 1][j] >= dp[i][j + 1]) break
                        j++
                    }
                    if (i == sI && j == sJ) {
                        if (i < n) i++
                        if (j < m) j++
                    }
                    cur = if (cur == null) Span(sI, i, sJ, j) else Span(cur.i1, i, cur.j1, j)
                }
            }
            if (cur != null) spans.add(cur)
            return spans.map { gt.substring(it.i1, it.i2) to pred.substring(it.j1, it.j2) }
        }

        private fun voiceTimeEn(gt: String, pred: String, latencyS: Double): Pair<Int, Double> {
            val numWords = maxOf(1, EN_WORD_RE.findAll(gt).count())
            val produce = VOICE_OVERHEAD + numWords / S_EN_WPS
            val wait = maxOf(0.0, latencyS - WAIT_FREE_VOICE)
            var correct = 0.0
            for ((gSpan, pSpan) in errorSpans(gt, pred)) {
                correct += L_SWITCH + D_DEL * pSpan.length + K_Q * gSpan.length + C_1
            }
            return gt.length to (produce + wait + correct)
        }

        private fun voiceTimeJp(gt: String, pred: String, latencyS: Double = JP_VOICE_LATENCY_S): Pair<Int, Double> {
            val g = gt.replace(JP_PUNCT_STRIP, "")
            val p = pred.replace(JP_PUNCT_STRIP, "")
            val produce = VOICE_OVERHEAD + estMoras(g) / S_MORA
            val wait = maxOf(0.0, latencyS - WAIT_FREE_VOICE)
            var correct = 0.0
            for ((gSpan, pSpan) in errorSpans(g, p)) {
                correct += L_SWITCH + D_DEL * pSpan.length + K_F * estKanaKeystrokes(gSpan) + (C_1 + C_STEP)
            }
            return g.length to (produce + wait + correct)
        }

        private fun wordEdits(gt: String, pred: String): Pair<Int, Int> {
            val gw = WS_TOKEN_RE.findAll(gt.lowercase()).map { it.value }.toList()
            val pw = WS_TOKEN_RE.findAll(pred.lowercase()).map { it.value }.toList()
            var dp = IntArray(pw.size + 1) { it }
            for (i in 1..gw.size) {
                val ndp = IntArray(pw.size + 1)
                ndp[0] = i
                for (j in 1..pw.size) {
                    val sub = if (gw[i - 1] == pw[j - 1]) 0 else 1
                    ndp[j] = minOf(dp[j] + 1, ndp[j - 1] + 1, dp[j - 1] + sub)
                }
                dp = ndp
            }
            return dp[pw.size] to maxOf(1, gw.size)
        }
    }

    @Test
    fun testLiveEnglishVoiceItnAndPncEvaluation() {
        val repoRoot = resolveRepoRoot()
        val rawJson = JSONObject(File(repoRoot, "eval/english_voice/english_voice_eval_results.json").readText(Charsets.UTF_8))
        val rawItems = rawJson.getJSONObject("items")
        val ids = rawItems.keys().asSequence().toList().sorted()
        assertEquals("Expected 300 English voice evaluation items", 300, ids.size)

        data class SplitStats(
            var chars: Double = 0.0,
            var secRaw: Double = 0.0,
            var secFmt: Double = 0.0,
            var wordErrRaw: Int = 0,
            var wordErrFmt: Int = 0,
            var words: Int = 0
        )

        val splitStats = mutableMapOf("dev" to SplitStats(), "test" to SplitStats())
        val catSplitStats = mutableMapOf<Pair<String, String>, SplitStats>()
        val exportItems = JSONObject()

        for (id in ids) {
            val row = rawItems.getJSONObject(id)
            val category = row.getString("category")
            val gt = row.getString("ground_truth")
            val rawPred = row.getString("prediction")
            val latS = row.getDouble("latency_s")
            val split = splitOf(id)

            val formatted = EnglishVoicePostProcessor.format(
                rawText = rawPred,
                contextBefore = "",
                applyItn = true,
                isFinal = true
            )
            val formattedAgain = EnglishVoicePostProcessor.format(
                rawText = formatted,
                contextBefore = "",
                applyItn = true,
                isFinal = true
            )
            assertEquals("EnglishVoicePostProcessor.format must be idempotent on $id", formatted, formattedAgain)

            val (ch, sRaw) = voiceTimeEn(gt, rawPred, latS)
            val (_, sFmt) = voiceTimeEn(gt, formatted, latS)
            val (weRaw, wn) = wordEdits(gt, rawPred)
            val (weFmt, _) = wordEdits(gt, formatted)

            val st = splitStats.getValue(split)
            st.chars += ch; st.secRaw += sRaw; st.secFmt += sFmt
            st.wordErrRaw += weRaw; st.wordErrFmt += weFmt; st.words += wn

            val cst = catSplitStats.getOrPut(split to category) { SplitStats() }
            cst.chars += ch; cst.secRaw += sRaw; cst.secFmt += sFmt
            cst.wordErrRaw += weRaw; cst.wordErrFmt += weFmt; cst.words += wn

            exportItems.put(
                id,
                JSONObject().apply {
                    put("category", category)
                    put("split", split)
                    put("ground_truth", gt)
                    put("raw_prediction", rawPred)
                    put("formatted_prediction", formatted)
                    put("latency_s", latS)
                    put("wer_raw", Math.round(10000.0 * weRaw / wn) / 10000.0)
                    put("wer_formatted", Math.round(10000.0 * weFmt / wn) / 10000.0)
                }
            )
        }

        val summary = JSONObject()
        for (split in listOf("dev", "test")) {
            val st = splitStats.getValue(split)
            val eisRaw = 60.0 * st.chars / st.secRaw
            val eisFmt = 60.0 * st.chars / st.secFmt
            val werRaw = 100.0 * st.wordErrRaw / st.words
            val werFmt = 100.0 * st.wordErrFmt / st.words

            val numSt = catSplitStats.getValue(split to "numbers_dates")
            val numWerRaw = 100.0 * numSt.wordErrRaw / numSt.words
            val numWerFmt = 100.0 * numSt.wordErrFmt / numSt.words

            val qSt = catSplitStats.getValue(split to "questions_commands")
            val qEisRaw = 60.0 * qSt.chars / qSt.secRaw
            val qEisFmt = 60.0 * qSt.chars / qSt.secFmt

            val convSt = catSplitStats.getValue(split to "conversational")
            val convEisRaw = 60.0 * convSt.chars / convSt.secRaw
            val convEisFmt = 60.0 * convSt.chars / convSt.secFmt

            println("[LiveVoicePostProcessingEvaluationTest] EN $split:")
            println("  OVERALL       : EIS ${String.format("%.1f", eisRaw)} -> ${String.format("%.1f", eisFmt)} | WER ${String.format("%.1f", werRaw)}% -> ${String.format("%.1f", werFmt)}%")
            println("  numbers_dates : WER ${String.format("%.1f", numWerRaw)}% -> ${String.format("%.1f", numWerFmt)}% (drop=${String.format("%.1f", numWerRaw - numWerFmt)}pt)")
            println("  questions_cmd : EIS ${String.format("%.1f", qEisRaw)} -> ${String.format("%.1f", qEisFmt)}")
            println("  conversational: EIS ${String.format("%.1f", convEisRaw)} -> ${String.format("%.1f", convEisFmt)}")

            summary.put(
                split,
                JSONObject().apply {
                    put("eis_raw_cpm", Math.round(eisRaw * 100.0) / 100.0)
                    put("eis_formatted_cpm", Math.round(eisFmt * 100.0) / 100.0)
                    put("wer_raw_pct", Math.round(werRaw * 100.0) / 100.0)
                    put("wer_formatted_pct", Math.round(werFmt * 100.0) / 100.0)
                    put("numbers_dates_wer_raw_pct", Math.round(numWerRaw * 100.0) / 100.0)
                    put("numbers_dates_wer_formatted_pct", Math.round(numWerFmt * 100.0) / 100.0)
                }
            )

            assertTrue("EN $split overall EIS ($eisFmt) must exceed raw ($eisRaw)", eisFmt > eisRaw)
            assertTrue("EN $split numbers_dates WER drop (${numWerRaw - numWerFmt}pt) must be >= 25pt", (numWerRaw - numWerFmt) >= 25.0)
            assertTrue("EN $split questions_commands EIS ($qEisFmt) must exceed raw ($qEisRaw)", qEisFmt > qEisRaw)
            assertTrue("EN $split conversational EIS ($convEisFmt) must exceed raw ($convEisRaw)", convEisFmt > convEisRaw)
        }

        if (System.getProperty("jotinput.exportLiveVoicePost") == "true") {
            val outFile = File(repoRoot, "eval/eis/live_en_voice_itn_results.json")
            outFile.parentFile?.mkdirs()
            val root = JSONObject().apply {
                put("eis_version", "EIS-v2")
                put("source_eval", "eval/english_voice/english_voice_eval_results.json")
                put("processor", "EnglishVoicePostProcessor.format(applyItn=true, isFinal=true)")
                put("total_items", ids.size)
                put("summary", summary)
                put("items", exportItems)
            }
            outFile.writeText(root.toString(2), Charsets.UTF_8)
            println("  Exported live EN voice ITN/PnC results to ${outFile.absolutePath}")
        }
    }

    @Test
    fun testLiveJapaneseVoicePostProcessingEvaluation() {
        val repoRoot = resolveRepoRoot()
        val dsArr = org.json.JSONArray(File(repoRoot, "eval/dataset.json").readText(Charsets.UTF_8))
        val predsObj = JSONObject(File(repoRoot, "eval/eval_checkpoint.json").readText(Charsets.UTF_8))
            .getJSONObject("test_predictions")
        val basePreds = predsObj.getJSONObject("baseline")
        val hybPreds = predsObj.getJSONObject("hybrid")
        assertEquals("Expected 1000 Japanese voice dataset items", 1000, dsArr.length())

        val exportItems = JSONObject()

        var cuj1BaseRaw = 0.0; var cuj1BaseProc = 0.0; var cuj1Chars = 0.0; var cuj1Imp = 0; var cuj1Reg = 0
        var cuj3HybRaw = 0.0; var cuj3HybProc = 0.0; var cuj3Chars = 0.0; var cuj3Imp = 0; var cuj3Reg = 0

        for (idx in 0 until dsArr.length()) {
            val d = dsArr.getJSONObject(idx)
            val id = d.getString("id")
            val category = d.getString("category")
            val gt = d.getString("sentence")
            val baseRaw = basePreds.getJSONObject(id).getString("text")
            val hybRaw = hybPreds.getJSONObject(id).getString("text")

            val baseProc = JapaneseAsrArtifactSanitizer.sanitize(baseRaw)
            val hybProc = JapaneseAsrArtifactSanitizer.sanitize(hybRaw)
            assertEquals("JapaneseAsrArtifactSanitizer must be idempotent (baseline $id)", baseProc, JapaneseAsrArtifactSanitizer.sanitize(baseProc))
            assertEquals("JapaneseAsrArtifactSanitizer must be idempotent (hybrid $id)", hybProc, JapaneseAsrArtifactSanitizer.sanitize(hybProc))

            exportItems.put(
                id,
                JSONObject().apply {
                    put("baseline_raw", baseRaw)
                    put("baseline_processed", baseProc)
                    put("hybrid_raw", hybRaw)
                    put("hybrid_processed", hybProc)
                }
            )

            if (category == "homophones" || category == "negative_control") {
                val (ch, sRaw) = voiceTimeJp(gt, baseRaw)
                val (_, sProc) = voiceTimeJp(gt, baseProc)
                cuj1Chars += ch; cuj1BaseRaw += sRaw; cuj1BaseProc += sProc
                if (sProc < sRaw - 1e-6) cuj1Imp++
                else if (sProc > sRaw + 1e-6) cuj1Reg++
            }
            if (category == "people_names" || category == "place_names" || category == "tech_terms") {
                val (ch, sRaw) = voiceTimeJp(gt, hybRaw)
                val (_, sProc) = voiceTimeJp(gt, hybProc)
                cuj3Chars += ch; cuj3HybRaw += sRaw; cuj3HybProc += sProc
                if (sProc < sRaw - 1e-6) cuj3Imp++
                else if (sProc > sRaw + 1e-6) cuj3Reg++
            }
        }

        println("[LiveVoicePostProcessingEvaluationTest] JP Voice Artifact Sanitization (all 1000):")
        println("  CUJ-1 (base): imp=$cuj1Imp reg=$cuj1Reg EIS ${String.format("%.2f", 60 * cuj1Chars / cuj1BaseRaw)} -> ${String.format("%.2f", 60 * cuj1Chars / cuj1BaseProc)}")
        println("  CUJ-3 (hyb) : imp=$cuj3Imp reg=$cuj3Reg EIS ${String.format("%.2f", 60 * cuj3Chars / cuj3HybRaw)} -> ${String.format("%.2f", 60 * cuj3Chars / cuj3HybProc)}")

        assertEquals("Expected zero CUJ-1 regressions from JapaneseAsrArtifactSanitizer", 0, cuj1Reg)
        assertEquals("Expected zero CUJ-3 regressions from JapaneseAsrArtifactSanitizer", 0, cuj3Reg)
        assertTrue("Expected strict CUJ-1 improvements from TV-caption bracket sanitization", cuj1Imp > 0)
        assertTrue("Expected strict CUJ-3 improvements from TV-caption bracket sanitization", cuj3Imp > 0)

        if (System.getProperty("jotinput.exportLiveVoicePost") == "true") {
            val outFile = File(repoRoot, "eval/eis/live_jp_voice_post_results.json")
            outFile.parentFile?.mkdirs()
            val root = JSONObject().apply {
                put("eis_version", "EIS-v2")
                put("source_eval", "eval/eval_checkpoint.json")
                put("processor", "JapaneseAsrArtifactSanitizer.sanitize")
                put("total_items", dsArr.length())
                put("items", exportItems)
            }
            outFile.writeText(root.toString(2), Charsets.UTF_8)
            println("  Exported live JP voice post-processing results to ${outFile.absolutePath}")
        }
    }
}
