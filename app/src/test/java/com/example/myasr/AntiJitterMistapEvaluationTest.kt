package com.example.myasr

import com.example.myasr.context.kanakanji.domain.ConversionCandidate
import com.example.myasr.context.reranking.domain.CandidateRerankJudgement
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Random

/**
 * P0-3: Asynchronous SLM Rerank Anti-Jitter & Late-Swap Mistap Gate.
 *
 * Drives the real production `CandidateRerankJudgement.judgeViewportAwareOrdering`
 * across all 100 real Mozc-vs-SLM cases in `eval/slm_mandatory_rerank_eval_results.json`
 * under 3 deterministic Pixel 10 Pro latency profiles (`fast_kv_hit`, `mixed_08b`, `heavy_cold_2b`).
 */
class AntiJitterMistapEvaluationTest {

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

    private fun sampleLatencyMs(profile: String, rng: Random): Double {
        val u = rng.nextDouble()
        return when (profile) {
            "fast_kv_hit" -> when {
                u < 0.85 -> 18.0 + rng.nextDouble() * 30.0
                u < 0.96 -> 52.0 + rng.nextDouble() * 43.0
                else -> 100.0 + rng.nextDouble() * 75.0
            }
            "mixed_08b" -> when {
                u < 0.65 -> 22.0 + rng.nextDouble() * 27.0
                u < 0.88 -> 55.0 + rng.nextDouble() * 65.0
                else -> 125.0 + rng.nextDouble() * 95.0
            }
            else -> when { // heavy_cold_2b
                u < 0.15 -> 25.0 + rng.nextDouble() * 24.0
                u < 0.55 -> 60.0 + rng.nextDouble() * 70.0
                else -> 135.0 + rng.nextDouble() * 115.0
            }
        }
    }

    private fun loadRealCases(): List<Triple<String, List<ConversionCandidate>, List<ConversionCandidate>>> {
        val repoRoot = resolveRepoRoot()
        val json = JSONObject(File(repoRoot, "eval/slm_mandatory_rerank_eval_results.json").readText(Charsets.UTF_8))
        val out = mutableListOf<Triple<String, List<ConversionCandidate>, List<ConversionCandidate>>>()
        for (suite in listOf("suite_1_homophones", "suite_2_collocations")) {
            val details = json.getJSONObject(suite).getJSONArray("details")
            for (i in 0 until details.length()) {
                val item = details.getJSONObject(i)
                val reading = item.getString("reading")
                val baseArr = item.optJSONArray("candidates_all") ?: item.getJSONObject("baseline").getJSONArray("candidates")
                val slmTopArr = item.getJSONObject("slm_rerank").getJSONArray("candidates")
                val lpArr = item.optJSONArray("logprobs")

                val baseSurfaces = (0 until baseArr.length()).map { baseArr.getString(it) }
                val seen = LinkedHashSet<String>()
                for (j in 0 until slmTopArr.length()) {
                    val s = slmTopArr.getString(j)
                    if (s in baseSurfaces) seen.add(s)
                }
                val rem = baseSurfaces.mapIndexedNotNull { idx, s ->
                    if (s in seen) null else {
                        val lp = if (lpArr != null && idx < lpArr.length()) lpArr.getDouble(idx) else -99.0
                        Triple(lp, idx, s)
                    }
                }.sortedWith(compareByDescending<Triple<Double, Int, String>> { it.first }.thenBy { it.second })
                rem.forEach { seen.add(it.third) }

                val baseCands = baseSurfaces.map { ConversionCandidate(it, reading, source = "dict") }
                val slmCands = seen.map { ConversionCandidate(it, reading, source = "slm") }
                if (baseCands.isNotEmpty() && slmCands.isNotEmpty()) {
                    out.add(Triple(reading, baseCands, slmCands))
                }
            }
        }
        return out
    }

    @Test
    fun testZeroLateSwapMistapAndViewportShiftAcrossAllLatencyProfiles() {
        val cases = loadRealCases()
        assertEquals("Expected 99 non-empty real Mozc-vs-SLM cases (suite_1 #24 is empty)", 99, cases.size)
        val kVis = 3

        for (profile in listOf("fast_kv_hit", "mixed_08b", "heavy_cold_2b")) {
            for (hasHeroSlot in listOf(false, true)) {
                val rng = Random(42L)
                var lateSwapMistapRisks = 0
                var viewportShifts = 0
                var phase2Count = 0
                var offscreenCases = 0
                var offscreenRescuedOrSpotlighted = 0

                for ((_, baseCands, slmCands) in cases) {
                    val slmLatencyMs = sampleLatencyMs(profile, rng)
                    val userTapMs = 80.0 + rng.nextDouble() * 160.0
                    val intendedSlot = if (rng.nextDouble() < 0.70) 0 else minOf(1, baseCands.size - 1)
                    val isPhase1Rendered = slmLatencyMs > 50.0
                    val frozenCount = minOf(kVis, baseCands.size)

                    val decision = CandidateRerankJudgement.judgeViewportAwareOrdering(
                        CandidateRerankJudgement.ViewportAwareOrderingInput(
                            baseCandidates = baseCands,
                            rerankedCandidates = slmCands,
                            isPhase1AlreadyRendered = isPhase1Rendered,
                            hasReservedHeroSlot = hasHeroSlot,
                            frozenVisibleCount = frozenCount,
                            isUserTouchingStrip = false,
                            isSlmApplied = true
                        )
                    )

                    if (isPhase1Rendered) {
                        phase2Count++
                        val expectedFrozen = baseCands.take(frozenCount).map { it.surface }
                        val actualFrozen = decision.frozenZoneBCandidates.map { it.surface }
                        if (actualFrozen != expectedFrozen) {
                            viewportShifts++
                            if (slmLatencyMs <= userTapMs &&
                                intendedSlot < expectedFrozen.size &&
                                expectedFrozen[intendedSlot] != actualFrozen.getOrNull(intendedSlot)
                            ) {
                                lateSwapMistapRisks++
                            }
                        }

                        // Offscreen rescue/spotlight verification when SLM Top-1 was not visible in Zone B
                        val slmTop1Surface = slmCands.first().surface.trim()
                        if (slmTop1Surface !in expectedFrozen.map { it.trim() }) {
                            offscreenCases++
                            if (hasHeroSlot) {
                                if (decision.heroSlotCandidate?.surface?.trim() == slmTop1Surface) {
                                    offscreenRescuedOrSpotlighted++
                                }
                            } else if (decision.spotlightIndexInOffScreenZoneC != null) {
                                offscreenRescuedOrSpotlighted++
                            }
                        }
                    } else {
                        assertEquals(
                            CandidateRerankJudgement.UiRenderStrategy.DIRECT_SINGLE_PASS_SLM,
                            decision.strategy
                        )
                    }
                }

                println(
                    "[AntiJitterMistap] profile=$profile hero=$hasHeroSlot phase2=$phase2Count " +
                        "shifts=$viewportShifts mistaps=$lateSwapMistapRisks " +
                        "offscreenRescued=$offscreenRescuedOrSpotlighted/$offscreenCases"
                )
                assertEquals("Viewport shift rate must be 0% for $profile (hero=$hasHeroSlot)", 0, viewportShifts)
                assertEquals("Late-swap mistap risk must be 0% for $profile (hero=$hasHeroSlot)", 0, lateSwapMistapRisks)
                if (offscreenCases > 0) {
                    assertEquals(
                        "All off-screen SLM Top-1 candidates must be rescued or spotlighted ($profile hero=$hasHeroSlot)",
                        offscreenCases,
                        offscreenRescuedOrSpotlighted
                    )
                }
            }
        }
    }

    @Test
    fun testActiveTouchAlwaysDefersReorderImmutably() {
        val cases = loadRealCases()
        for ((_, baseCands, slmCands) in cases) {
            val decision = CandidateRerankJudgement.judgeViewportAwareOrdering(
                CandidateRerankJudgement.ViewportAwareOrderingInput(
                    baseCandidates = baseCands,
                    rerankedCandidates = slmCands,
                    isPhase1AlreadyRendered = true,
                    hasReservedHeroSlot = true,
                    frozenVisibleCount = minOf(3, baseCands.size),
                    isUserTouchingStrip = true,
                    isSlmApplied = true
                )
            )
            assertEquals(CandidateRerankJudgement.UiRenderStrategy.DEFER_WHILE_USER_TOUCHING, decision.strategy)
            assertEquals(baseCands.map { it.surface }, decision.finalCandidates.map { it.surface })
        }
    }
}
