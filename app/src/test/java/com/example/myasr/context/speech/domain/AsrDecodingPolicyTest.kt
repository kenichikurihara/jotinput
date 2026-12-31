package com.example.myasr.context.speech.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AsrDecodingPolicyTest {

    @Test
    fun resolveJapanese_withoutHotwords_usesGreedySearch() {
        val cfg = AsrDecodingPolicy.resolveJapanese(hasHotwords = false)
        assertEquals(AsrDecodingPolicy.METHOD_GREEDY_SEARCH, cfg.decodingMethod)
        assertEquals(1, cfg.maxActivePaths)
        assertEquals(0.0f, cfg.hotwordsScore, 1e-6f)
    }

    @Test
    fun resolveJapanese_withHotwords_usesModifiedBeamSearch() {
        val cfg = AsrDecodingPolicy.resolveJapanese(hasHotwords = true)
        assertEquals(AsrDecodingPolicy.METHOD_MODIFIED_BEAM_SEARCH, cfg.decodingMethod)
        assertEquals(AsrDecodingPolicy.DEFAULT_MAX_ACTIVE_PATHS, cfg.maxActivePaths)
        assertEquals(AsrDecodingPolicy.DEFAULT_HOTWORDS_SCORE, cfg.hotwordsScore, 1e-6f)
    }

    @Test
    fun shouldPassDynamicHotwords_requiresBothConfiguredAndNonBlank() {
        assertFalse(AsrDecodingPolicy.shouldPassDynamicHotwords(false, "渡 邊 :3.5"))
        assertFalse(AsrDecodingPolicy.shouldPassDynamicHotwords(true, ""))
        assertFalse(AsrDecodingPolicy.shouldPassDynamicHotwords(true, "   "))
        assertTrue(AsrDecodingPolicy.shouldPassDynamicHotwords(true, "渡 邊 :3.5"))
    }
}
