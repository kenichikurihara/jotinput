package com.example.myasr

import android.content.Context
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.example.myasr.context.ime.presentation.CandidateStripView
import com.example.myasr.context.kanakanji.domain.ConversionCandidate
import com.example.myasr.context.reranking.domain.CandidateRerankJudgement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = AsrApp::class)
class CandidateStripViewRobolectricTest {

    private fun cand(surface: String, reading: String = "きしゃ"): ConversionCandidate {
        return ConversionCandidate(surface = surface, reading = reading, dictCost = 5000)
    }

    private fun layoutStrip(strip: CandidateStripView, widthPx: Int = 720, heightPx: Int = 90) {
        strip.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
        )
        strip.layout(0, 0, widthPx, heightPx)
    }

    private fun containerOf(strip: CandidateStripView): LinearLayout {
        return strip.getChildAt(0) as LinearLayout
    }

    @Test
    fun `placeholder OFF keeps Zone B chip widths and sibling coordinates identical when inserting sparkle`() {
        val context: Context = RuntimeEnvironment.getApplication()
        val testSets = listOf(
            // 1-char candidates
            listOf(cand("気", "き"), cand("木", "き"), cand("来", "き"), cand("記", "き"), cand("機", "き")),
            // 2-char candidates
            listOf(cand("記者", "きしゃ"), cand("貴社", "きしゃ"), cand("汽車", "きしゃ"), cand("帰社", "きしゃ"), cand("喜捨", "きしゃ")),
            // Long 6+ char candidates
            listOf(
                cand("国際会議場", "こくさいかいぎじょう"),
                cand("国家公務員試験", "こっかこうむいんしけん"),
                cand("国民年金機構", "こくみんねんきんきこう"),
                cand("国際連合加盟", "こくさいれんごうかめい")
            )
        )

        for (base in testSets) {
            val strip = CandidateStripView(context)
            var clickedSurface: String? = null
            strip.listener = object : CandidateStripView.OnCandidateClickListener {
                override fun onCandidateClick(candidate: ConversionCandidate) {
                    clickedSurface = candidate.surface
                }
            }

            val phase1 = strip.renderPhase1WithoutHeroPlaceholder(base)
            layoutStrip(strip)

            val container = containerOf(strip)
            assertFalse((container.getChildAt(0) as TextView).text.toString().contains("…"))

            val visibleCount = strip.computeVisibleCandidateCount(excludeHeroSlot = false)
                .coerceAtLeast(2)
                .coerceAtMost(phase1.size)
            val targetIdx = 1.coerceAtMost(visibleCount - 1)
            val targetView = container.getChildAt(targetIdx) as TextView
            val widthBefore = targetView.width
            assertTrue("Expected laid out pill width > 0", widthBefore > 0)

            val leftsBefore = (0 until visibleCount).map { idx ->
                container.getChildAt(idx).left
            }

            val targetSurface = phase1[targetIdx].surface
            val reranked = listOf(phase1[targetIdx]) + phase1.filterIndexed { idx, _ -> idx != targetIdx }
            val decision = CandidateRerankJudgement.judgeViewportAwareOrdering(
                CandidateRerankJudgement.ViewportAwareOrderingInput(
                    baseCandidates = phase1,
                    rerankedCandidates = reranked,
                    isPhase1AlreadyRendered = true,
                    hasReservedHeroSlot = false,
                    frozenVisibleCount = visibleCount,
                    isUserTouchingStrip = false,
                    isSlmApplied = true
                )
            )
            assertEquals(
                CandidateRerankJudgement.UiRenderStrategy.PHASE2_HIGHLIGHT_VIEWPORT_AND_RERANK_OFFSCREEN_TAIL,
                decision.strategy
            )
            assertEquals(targetIdx, decision.spotlightIndexInViewport)

            strip.applyPhase2NonDisruptiveUpdate(decision)
            layoutStrip(strip)

            assertSame(targetView, container.getChildAt(targetIdx))
            assertTrue(
                "Spotlight pill text '${targetView.text}' should start with ✨",
                targetView.text.toString().startsWith("✨")
            )
            assertEquals(1, targetView.maxLines)
            assertEquals(
                "Spotlight pill width must remain identical for '$targetSurface'",
                widthBefore,
                targetView.width
            )
            for (idx in 0 until visibleCount) {
                assertEquals(
                    "Zone B pill #$idx left coordinate must not shift for '$targetSurface'",
                    leftsBefore[idx],
                    container.getChildAt(idx).left
                )
            }

            // Clicking the spotlight pill must commit the raw surface without ✨
            targetView.performClick()
            assertEquals(targetSurface, clickedSurface)
        }
    }

    @Test
    fun `placeholder OFF leaves Zone B unhighlighted and highlights off-screen SLM top1 at Zone C front`() {
        val context: Context = RuntimeEnvironment.getApplication()
        val strip = CandidateStripView(context)
        val base = listOf(
            cand("記者"), cand("汽車"), cand("帰社"), cand("喜捨"),
            cand("騎射"), cand("貴社"), cand("貴社名")
        )
        val phase1 = strip.renderPhase1WithoutHeroPlaceholder(base)
        layoutStrip(strip, widthPx = 420)

        val visibleCount = strip.computeVisibleCandidateCount(excludeHeroSlot = false)
        assertTrue(visibleCount in 1 until phase1.size)

        val offScreenWinner = phase1.last()
        val reranked = listOf(offScreenWinner) + phase1.dropLast(1)
        val decision = CandidateRerankJudgement.judgeViewportAwareOrdering(
            CandidateRerankJudgement.ViewportAwareOrderingInput(
                baseCandidates = phase1,
                rerankedCandidates = reranked,
                isPhase1AlreadyRendered = true,
                hasReservedHeroSlot = false,
                frozenVisibleCount = visibleCount,
                isUserTouchingStrip = false,
                isSlmApplied = true
            )
        )
        assertEquals(null, decision.spotlightIndexInViewport)
        assertEquals(0, decision.spotlightIndexInOffScreenZoneC)

        strip.applyPhase2NonDisruptiveUpdate(decision)
        layoutStrip(strip, widthPx = 420)

        val container = containerOf(strip)
        for (i in 0 until visibleCount) {
            val pill = container.getChildAt(i) as TextView
            assertFalse(
                "Zone B pill #$i should not contain sparkle when winner is off-screen",
                pill.text.toString().startsWith("✨")
            )
        }
        val firstOffScreen = container.getChildAt(visibleCount) as TextView
        assertEquals("✨ ${offScreenWinner.surface}", firstOffScreen.text.toString())
    }

    @Test
    fun `placeholder ON reserves fixed Hero Slot and keeps Zone B sparkle width invariant`() {
        val context: Context = RuntimeEnvironment.getApplication()
        val strip = CandidateStripView(context)
        val base = listOf(
            cand("記者"), cand("貴社"), cand("汽車"),
            cand("喜捨"), cand("貴社名"), cand("帰社")
        )
        val phase1 = strip.renderPhase1WithHeroPlaceholder(base, reservedHeroCharCount = 2)
        layoutStrip(strip, widthPx = 280)

        val container = containerOf(strip)
        val heroView = container.getChildAt(0) as TextView
        val heroWidthBefore = heroView.width
        assertEquals("✨ …", heroView.text.toString())

        val visibleCount = strip.computeVisibleCandidateCount(excludeHeroSlot = true)
            .coerceAtLeast(2)
        assertTrue("Expected at least one off-screen candidate at 280px", visibleCount < phase1.size)
        val zoneBSpotlightView = container.getChildAt(1 + 1) as TextView // index 1 in Zone B ("貴社")
        val zoneBWidthBefore = zoneBSpotlightView.width
        val zoneBLeftsBefore = (0 until visibleCount).map { idx ->
            container.getChildAt(1 + idx).left
        }

        val reranked = listOf(cand("貴社"), cand("貴社名"), cand("記者"), cand("帰社"), cand("汽車"), cand("喜捨"))
        val decision = CandidateRerankJudgement.judgeViewportAwareOrdering(
            CandidateRerankJudgement.ViewportAwareOrderingInput(
                baseCandidates = phase1,
                rerankedCandidates = reranked,
                isPhase1AlreadyRendered = true,
                hasReservedHeroSlot = true,
                frozenVisibleCount = visibleCount,
                isUserTouchingStrip = false,
                isSlmApplied = true
            )
        )
        assertEquals(
            CandidateRerankJudgement.UiRenderStrategy.PHASE2_POPULATE_HERO_AND_RERANK_OFFSCREEN_TAIL,
            decision.strategy
        )
        assertEquals("貴社名", decision.heroSlotCandidate?.surface)
        assertEquals(1, decision.spotlightIndexInViewport)

        strip.applyPhase2NonDisruptiveUpdate(decision)
        layoutStrip(strip, widthPx = 280)

        assertEquals(heroWidthBefore, heroView.width)
        assertEquals("✨ 貴社名", heroView.text.toString())
        assertTrue(zoneBSpotlightView.text.toString().startsWith("✨"))
        assertEquals(zoneBWidthBefore, zoneBSpotlightView.width)
        for (idx in 0 until visibleCount) {
            assertEquals(zoneBLeftsBefore[idx], container.getChildAt(1 + idx).left)
        }
    }
}
