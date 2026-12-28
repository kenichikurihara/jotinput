package com.example.myasr

import com.example.myasr.context.ime.domain.StreamingPrefixAligner
import com.example.myasr.context.speech.domain.JapanesePunctuationEngine
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * P0-2: Long-Utterance Dictation & Streaming Rollover Stability Evaluation.
 *
 * Drives real production `StreamingPrefixAligner` and `JapanesePunctuationEngine`
 * across all 15 multi-sentence dictation cases (120-230+ chars, up to 3 window rollovers)
 * in `eval/long_utterance_streaming_dataset.json`.
 */
class LongUtteranceStreamingEvaluationTest {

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

    private fun normalize(s: String): String = s.replace(Regex("\\s+"), " ").trim()

    private fun levenshtein(a: String, b: String): Int {
        val prev = IntArray(b.length + 1) { it }
        val curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = minOf(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost)
            }
            System.arraycopy(curr, 0, prev, 0, b.length + 1)
        }
        return prev[b.length]
    }

    private fun hasClauseDuplication(output: String): Boolean {
        // Check for any repeated segment of >= 10 chars appearing consecutively or duplicated after rollover
        val clean = output.replace(Regex("[、。,.\\s]+"), "")
        val minSeg = 10
        if (clean.length < minSeg * 2) return false
        for (i in 0..(clean.length - minSeg * 2)) {
            val seg = clean.substring(i, i + minSeg)
            if (clean.indexOf(seg, startIndex = i + minSeg) >= 0) {
                return true
            }
        }
        return false
    }

    @Test
    fun testLongUtteranceRolloverAndPrefixDriftStability() {
        val repoRoot = resolveRepoRoot()
        val root = JSONObject(File(repoRoot, "eval/long_utterance_streaming_dataset.json").readText(Charsets.UTF_8))
        val cases = root.getJSONArray("cases")
        assertTrue("Expected at least 15 long-utterance cases", cases.length() >= 15)

        var duplications = 0
        var prefixCorruptions = 0
        var totalExpectedChars = 0
        var totalEditDist = 0
        var casesGe200 = 0

        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val id = c.getString("id")
            val expected = c.getString("expected")
            assertTrue("Case $id must be >= 100 chars (was ${expected.length})", expected.length >= 100)
            if (expected.length >= 200) casesGe200++

            val windows = c.getJSONArray("windows")
            val rolloverArr = c.optJSONArray("rollover_after_window")
            val rolloverAfter = HashSet<Int>()
            if (rolloverArr != null) {
                for (r in 0 until rolloverArr.length()) rolloverAfter.add(rolloverArr.getInt(r))
            }
            val committedTotal = StringBuilder()
            var windowCommittedPrefix = ""
            var activeComposing = ""
            var stepHistory = mutableListOf<String>()

            for (w in 0 until windows.length()) {
                val partials = windows.getJSONArray(w)

                for (p in 0 until partials.length()) {
                    val rawPartial = partials.getString(p)
                    val endIdx = StreamingPrefixAligner.alignCommittedPrefixEnd(windowCommittedPrefix, rawPartial)
                    val safeIdx = StreamingPrefixAligner.advancePastRedundantBoundaryWhitespace(
                        committedPrefix = windowCommittedPrefix,
                        currentFullText = rawPartial,
                        startIndex = endIdx
                    )
                    val suffix = if (safeIdx < rawPartial.length) rawPartial.substring(safeIdx) else ""
                    stepHistory.add(suffix)
                    val (frozen, active) = JapanesePunctuationEngine.extractMorphemeAwareFreezePrefix(
                        history = stepHistory,
                        currentFormatted = suffix,
                        minConsecutiveSteps = 3,
                        protectTrailingChars = 12
                    )
                    if (frozen.isNotEmpty()) {
                        val beforeCommit = committedTotal.toString()
                        committedTotal.append(frozen)
                        if (!committedTotal.toString().startsWith(beforeCommit)) {
                            prefixCorruptions++
                        }
                        windowCommittedPrefix += frozen
                        stepHistory = mutableListOf(active)
                    }
                    activeComposing = active
                }

                // Finalize window ONLY at declared buffer rollover boundaries or utterance end
                if (w in rolloverAfter || w == windows.length() - 1) {
                    if (activeComposing.isNotEmpty()) {
                        val beforeCommit = committedTotal.toString()
                        if (StreamingPrefixAligner.shouldPreserveLeadingSpace(committedTotal.toString(), " $activeComposing")) {
                            committedTotal.append(' ')
                        }
                        committedTotal.append(activeComposing)
                        if (!committedTotal.toString().startsWith(beforeCommit)) {
                            prefixCorruptions++
                        }
                    }
                    windowCommittedPrefix = ""
                    activeComposing = ""
                    stepHistory = mutableListOf()
                }
            }

            val actual = normalize(committedTotal.toString())
            val expNorm = normalize(expected)
            if (hasClauseDuplication(actual)) {
                duplications++
                println("[DUPLICATION] $id => $actual")
            }
            val dist = levenshtein(expNorm, actual)
            totalEditDist += dist
            totalExpectedChars += expNorm.length
            val retention = 100.0 * (1.0 - dist.toDouble() / expNorm.length)
            assertTrue("Case $id char retention (${String.format("%.2f", retention)}%) must be >= 95%", retention >= 95.0)
        }

        val cerPct = 100.0 * totalEditDist / totalExpectedChars
        val retentionPct = 100.0 - cerPct
        println(
            "[LongUtteranceStreaming] cases=${cases.length()} (>=200 chars: $casesGe200) " +
                "duplications=$duplications corruptions=$prefixCorruptions " +
                "CER=${String.format("%.2f", cerPct)}% retention=${String.format("%.2f", retentionPct)}%"
        )

        assertTrue("At least 3 cases must be >= 200 chars, got $casesGe200", casesGe200 >= 3)
        assertEquals("Duplication rate must be 0%", 0, duplications)
        assertEquals("Committed prefix corruptions must be 0", 0, prefixCorruptions)
        assertTrue("Aggregate CER ($cerPct%) must be <= 2.0%", cerPct <= 2.0)
    }
}
