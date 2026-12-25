package com.example.myasr

import com.example.myasr.context.speech.domain.JapaneseMorphologicalAnalyzer
import com.example.myasr.context.speech.domain.JapanesePunctuationDecisionModel
import com.example.myasr.context.speech.domain.JapanesePunctuationDecisionModel.CommaBoundaryCategory
import com.example.myasr.context.speech.domain.JapanesePunctuationDecisionModel.CommaBoundaryInput
import com.example.myasr.context.speech.domain.JapanesePunctuationDecisionModel.CommaDecisionAction
import com.example.myasr.context.speech.domain.MorphPosRole
import com.example.myasr.context.speech.domain.MorphToken
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class JapaneseMorphologicalAnalyzerTest {

    private fun resolveRepoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "eval/japanese_punctuation_eval_dataset.json").isFile) {
                return dir
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("Cannot locate repo root containing eval/japanese_punctuation_eval_dataset.json")
    }

    private fun tokenizeRequired(text: String): List<MorphToken> {
        val tokens = JapaneseMorphologicalAnalyzer.tokenize(text)
        assertNotNull("Morphological analyzer must be ready for '$text'", tokens)
        assertEquals(
            "Tokens must reconstruct exact input string for '$text'",
            text,
            tokens!!.joinToString("") { it.surface }
        )
        return tokens
    }

    @Test
    fun testLexiconAndConnectionMatrixWarmUp() {
        assertTrue("JapaneseMorphologicalAnalyzer.warmUp() must succeed", JapaneseMorphologicalAnalyzer.warmUp())
        assertTrue("JapaneseMorphologicalAnalyzer.isReady() must be true", JapaneseMorphologicalAnalyzer.isReady())
        assertTrue(
            "Compact Mozc surface lexicon must contain >40,000 entries, got ${JapaneseMorphologicalAnalyzer.getLexiconSize()}",
            JapaneseMorphologicalAnalyzer.getLexiconSize() > 40_000
        )
    }

    @Test
    fun testExactPosTaggingOnAmbiguousCases() {
        // 1. User Example 1: もの + で + は + ない (NEVER ので)
        val toks1 = tokenizeRequired("サイバーセキュリティーは自分の会社を守ればいいというものではない。")
        assertTrue(
            "Expected もの(2090) + で + は + ない, got ${toks1.map { "${it.surface}:${it.rid}" }}",
            toks1.any { it.surface == "もの" && it.rid == 2090 } &&
                toks1.none { it.surface == "ので" }
        )

        // 2. User Example 2: そこ(代名詞) + から(格助詞 368)
        val toks2 = tokenizeRequired("そこから始まった")
        assertTrue(
            "Expected から as CASE_PARTICLE (368), got ${toks2.map { "${it.surface}:${it.rid}/${it.rightRole}" }}",
            toks2.any { it.surface == "そこ" && it.rightRole == MorphPosRole.PRONOUN } &&
                toks2.any { it.surface == "から" && it.rid == JapaneseMorphologicalAnalyzer.POS_CASE_KARA }
        )

        // 3. Morpheme-internal / nominal から traps
        val toksWakaranai = tokenizeRequired("意味がわからないです")
        assertTrue(toksWakaranai.none { it.surface == "から" })

        val toksMitsukaranai = tokenizeRequired("鍵が見つからない")
        assertTrue(toksMitsukaranai.none { it.surface == "から" })

        val toksWatanabe = tokenizeRequired("営業部の渡邉さんから資料を受け取りました")
        assertTrue(
            "Expected から as CASE_PARTICLE (368), got ${toksWatanabe.map { "${it.surface}:${it.rid}" }}",
            toksWatanabe.any { it.surface == "から" && it.rid == JapaneseMorphologicalAnalyzer.POS_CASE_KARA }
        )

        val toksFuruku = tokenizeRequired("古くから名高い")
        assertTrue(toksFuruku.any { it.surface == "から" && it.rid == JapaneseMorphologicalAnalyzer.POS_CASE_KARA })

        val toksHikiai = tokenizeRequired("お引き合いからご納品後まで")
        assertTrue(toksHikiai.any { it.surface == "から" && it.rid == JapaneseMorphologicalAnalyzer.POS_CASE_KARA })

        val toksHikidashi = tokenizeRequired("机の引き出しから昔の")
        assertTrue(toksHikidashi.any { it.surface == "から" && it.rid == JapaneseMorphologicalAnalyzer.POS_CASE_KARA })

        val toksMotarashita = tokenizeRequired("革命をもたらした")
        assertTrue(toksMotarashita.none { it.surface == "たら" })

        val toksNaranai = tokenizeRequired("朝早くに出さなければならない")
        assertTrue(toksNaranai.none { it.rid == JapaneseMorphologicalAnalyzer.POS_AUX_NARA })

        val toksNomina = tokenizeRequired("端末のみならず")
        assertTrue(toksNomina.none { it.rid == JapaneseMorphologicalAnalyzer.POS_AUX_NARA })

        val toksNaraReta = tokenizeRequired("お受け取りになられた")
        assertTrue(toksNaraReta.none { it.rid == JapaneseMorphologicalAnalyzer.POS_AUX_NARA })

        val toksMonoNi = tokenizeRequired("新しいものに交換しました")
        assertTrue(
            toksMonoNi.any { it.surface == "もの" && it.rid == 2090 } &&
                toksMonoNi.none { it.surface == "のに" }
        )

        // 4. Spoken command lexical protection
        val toksTengan = tokenizeRequired("点眼薬を用いて")
        assertTrue(toksTengan.none { it.surface == "点" })

        val toksTenzai = tokenizeRequired("古墳群が点在する")
        assertTrue(toksTenzai.none { it.surface == "点" })

        val toksHajimaru = tokenizeRequired("あしたからはじまるよていです")
        assertTrue(toksHajimaru.any { it.surface == "はじまる" } && toksHajimaru.none { it.surface == "まる" })

        // 5. Connective boundary traps
        val toksMatawa = tokenizeRequired("またはメールで")
        assertEquals("または", toksMatawa[0].surface)

        val toksShikashi = tokenizeRequired("しかしながら課題も")
        assertEquals("しかしながら", toksShikashi[0].surface)

        val toksMazuwa = tokenizeRequired("まずはご自宅から")
        assertEquals("まずは", toksMazuwa[0].surface)

        val toksSonotame = tokenizeRequired("そのために準備を")
        assertTrue(
            toksSonotame.size >= 3 &&
                toksSonotame[0].surface == "その" &&
                toksSonotame[1].surface == "ため" &&
                toksSonotame[2].surface == "に" &&
                toksSonotame[2].leftRole == MorphPosRole.CASE_PARTICLE
        )
    }

    @Test
    fun testViterbiLatencyUnderBudgetOn166Cases() {
        assertTrue(JapaneseMorphologicalAnalyzer.warmUp())
        val root = resolveRepoRoot()
        val arr = JSONArray(File(root, "eval/japanese_punctuation_eval_dataset.json").readText(Charsets.UTF_8))
        val sentences = (0 until arr.length()).map { arr.getJSONObject(it).getString("input") }
        assertTrue("Expected >= 160 evaluation sentences", sentences.size >= 160)

        // Warm JIT
        for (i in 0 until 20) {
            JapaneseMorphologicalAnalyzer.tokenize(sentences[i % sentences.size])
        }

        val t0 = System.nanoTime()
        for (s in sentences) {
            val toks = JapaneseMorphologicalAnalyzer.tokenize(s)
            assertNotNull(toks)
        }
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
        val avgMs = elapsedMs / sentences.size
        com.example.myasr.perf.PerformanceBudgetSupport.assertLatencyUnderBudget(
            label = "JapaneseMorphologicalAnalyzer Viterbi avg latency",
            measuredMs = avgMs,
            strictBudgetMs = 2.0
        )
    }

    @Test
    fun testJapanesePunctuationDecisionModelCoversAllRules() {
        fun baseInput(
            category: CommaBoundaryCategory,
            precedingPredicateValid: Boolean = true,
            nextTokenIsBoundOrSymbol: Boolean = false,
            nextTokenIsTightModalComplement: Boolean = false,
            isPurposeNominalizerNoni: Boolean = false,
            leftSegmentLength: Int = 8,
            distanceSinceLastComma: Int = 10,
            hasPauseHint: Boolean = false,
            isLongSpanSegment: Boolean = false
        ) = CommaBoundaryInput(
            category = category,
            precedingPredicateValid = precedingPredicateValid,
            nextTokenIsBoundOrSymbol = nextTokenIsBoundOrSymbol,
            nextTokenIsTightModalComplement = nextTokenIsTightModalComplement,
            isPurposeNominalizerNoni = isPurposeNominalizerNoni,
            leftSegmentLength = leftSegmentLength,
            distanceSinceLastComma = distanceSinceLastComma,
            hasPauseHint = hasPauseHint,
            isLongSpanSegment = isLongSpanSegment
        )

        // Rule 1: JP_COMMA_NON_BOUNDARY
        val r1 = JapanesePunctuationDecisionModel.evaluateCommaBoundary(baseInput(CommaBoundaryCategory.NON_BOUNDARY))
        assertEquals("JP_COMMA_NON_BOUNDARY", r1.selectedRuleId)
        assertEquals(CommaDecisionAction.SUPPRESS_NON_BOUNDARY, r1.result)
        assertFalse(r1.result.shouldInsertComma)

        // Rule 2: JP_COMMA_BOUND_RIGHT
        val r2 = JapanesePunctuationDecisionModel.evaluateCommaBoundary(
            baseInput(CommaBoundaryCategory.SUBORDINATE_CONJUNCTIVE, nextTokenIsBoundOrSymbol = true)
        )
        assertEquals("JP_COMMA_BOUND_RIGHT", r2.selectedRuleId)
        assertEquals(CommaDecisionAction.SUPPRESS_BOUND_RIGHT_CONTEXT, r2.result)

        // Rule 3: JP_COMMA_NON_PREDICATE_LEFT
        val r3 = JapanesePunctuationDecisionModel.evaluateCommaBoundary(
            baseInput(CommaBoundaryCategory.SUBORDINATE_CONJUNCTIVE, precedingPredicateValid = false)
        )
        assertEquals("JP_COMMA_NON_PREDICATE_LEFT", r3.selectedRuleId)
        assertEquals(CommaDecisionAction.SUPPRESS_NON_PREDICATE_LEFT, r3.result)

        // Rule 4: JP_COMMA_TIGHT_MODAL
        val r4 = JapanesePunctuationDecisionModel.evaluateCommaBoundary(
            baseInput(CommaBoundaryCategory.CONDITIONAL_AUXILIARY, nextTokenIsTightModalComplement = true)
        )
        assertEquals("JP_COMMA_TIGHT_MODAL", r4.selectedRuleId)
        assertEquals(CommaDecisionAction.SUPPRESS_TIGHT_MODAL_OR_PURPOSE, r4.result)

        // Rule 5: JP_COMMA_PURPOSE_NONI
        val r5 = JapanesePunctuationDecisionModel.evaluateCommaBoundary(
            baseInput(CommaBoundaryCategory.SUBORDINATE_CONJUNCTIVE, isPurposeNominalizerNoni = true)
        )
        assertEquals("JP_COMMA_PURPOSE_NONI", r5.selectedRuleId)
        assertEquals(CommaDecisionAction.SUPPRESS_TIGHT_MODAL_OR_PURPOSE, r5.result)

        // Rule 6: JP_COMMA_CONNECTIVE_INSERT (allows short connective like しかし=3 chars)
        val r6 = JapanesePunctuationDecisionModel.evaluateCommaBoundary(
            baseInput(CommaBoundaryCategory.SENTENCE_INITIAL_CONNECTIVE, leftSegmentLength = 3)
        )
        assertEquals("JP_COMMA_CONNECTIVE_INSERT", r6.selectedRuleId)
        assertEquals(CommaDecisionAction.INSERT_CONNECTIVE_COMMA, r6.result)
        assertTrue(r6.result.shouldInsertComma)

        // Rule 7: JP_COMMA_LONG_SPAN_TOPIC
        val r7 = JapanesePunctuationDecisionModel.evaluateCommaBoundary(
            baseInput(CommaBoundaryCategory.LONG_SPAN_TOPIC_MARKER, isLongSpanSegment = true)
        )
        assertEquals("JP_COMMA_LONG_SPAN_TOPIC", r7.selectedRuleId)
        assertEquals(CommaDecisionAction.INSERT_LONG_SPAN_TOPIC_COMMA, r7.result)
        assertTrue(r7.result.shouldInsertComma)

        // Rule 8: JP_COMMA_LONG_SPAN_TOO_SHORT
        val r8 = JapanesePunctuationDecisionModel.evaluateCommaBoundary(
            baseInput(CommaBoundaryCategory.LONG_SPAN_TOPIC_MARKER, isLongSpanSegment = false)
        )
        assertEquals("JP_COMMA_LONG_SPAN_TOO_SHORT", r8.selectedRuleId)
        assertEquals(CommaDecisionAction.SUPPRESS_SHORT_SPAN_OR_DENSE, r8.result)

        // Rule 9: JP_COMMA_SHORT_OR_DENSE (short < 4 chars and dense < 5 chars without pause)
        val r9Short = JapanesePunctuationDecisionModel.evaluateCommaBoundary(
            baseInput(CommaBoundaryCategory.SUBORDINATE_CONJUNCTIVE, leftSegmentLength = 3)
        )
        assertEquals("JP_COMMA_SHORT_OR_DENSE", r9Short.selectedRuleId)
        assertEquals(CommaDecisionAction.SUPPRESS_SHORT_SPAN_OR_DENSE, r9Short.result)

        val r9Dense = JapanesePunctuationDecisionModel.evaluateCommaBoundary(
            baseInput(CommaBoundaryCategory.SUBORDINATE_CONJUNCTIVE, distanceSinceLastComma = 4, hasPauseHint = false)
        )
        assertEquals("JP_COMMA_SHORT_OR_DENSE", r9Dense.selectedRuleId)
        assertEquals(CommaDecisionAction.SUPPRESS_SHORT_SPAN_OR_DENSE, r9Dense.result)

        // Rule 10: JP_COMMA_CLAUSE_INSERT (including dense clause separated by pause >= 250ms)
        val r10 = JapanesePunctuationDecisionModel.evaluateCommaBoundary(
            baseInput(CommaBoundaryCategory.SUBORDINATE_CONJUNCTIVE, distanceSinceLastComma = 4, hasPauseHint = true)
        )
        assertEquals("JP_COMMA_CLAUSE_INSERT", r10.selectedRuleId)
        assertEquals(CommaDecisionAction.INSERT_CLAUSE_COMMA, r10.result)
        assertTrue(r10.result.shouldInsertComma)
    }
}
