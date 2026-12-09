package com.example.myasr.context.ime.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ImePrivacyDecisionModelTest {

    private class StubEditorBridge(
        private var textBefore: String = ""
    ) : EditorBridge {
        override fun beginBatchEdit(): Boolean = true
        override fun endBatchEdit(): Boolean = true
        override fun setComposingText(text: String, newCursorPosition: Int): Boolean = true
        override fun commitText(text: String, newCursorPosition: Int): Boolean {
            textBefore += text
            return true
        }
        override fun finishComposingText(): Boolean = true
        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean = true
        override fun getTextBeforeCursor(length: Int, flags: Int): String = textBefore.takeLast(length)
        override fun getSelectedText(flags: Int): String? = null
    }

    @Test
    fun `PRIV_R1 blocks all learning and warming in every password input variation`() {
        val variations = listOf(
            ImePrivacyDecisionModel.TYPE_CLASS_TEXT or ImePrivacyDecisionModel.TYPE_TEXT_VARIATION_PASSWORD,
            ImePrivacyDecisionModel.TYPE_CLASS_TEXT or ImePrivacyDecisionModel.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            ImePrivacyDecisionModel.TYPE_CLASS_TEXT or ImePrivacyDecisionModel.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            ImePrivacyDecisionModel.TYPE_CLASS_NUMBER or ImePrivacyDecisionModel.TYPE_NUMBER_VARIATION_PASSWORD
        )
        for (inputType in variations) {
            val input = ImePrivacyDecisionModel.fromEditorAttributes(
                inputType = inputType,
                imeOptions = 0,
                isSensitiveClipboardPaste = false
            )
            assertTrue("Expected password flag for inputType=0x${inputType.toString(16)}", input.isPasswordField)
            val trace = ImePrivacyDecisionModel.judgeLearningPrivacyWithTrace(input)
            assertEquals("PRIV_R1", trace.selectedRuleId)
            assertFalse(trace.result.allowUnigramHistory)
            assertFalse(trace.result.allowNextPhraseHistory)
            assertFalse(trace.result.allowVoiceCorrectionLearning)
            assertFalse(trace.result.allowSwipeAdaptiveLearning)
            assertFalse(trace.result.allowContextPredictionAndWarm)
            assertFalse(trace.result.allowCandidateSuggestions)
            assertFalse(trace.result.allowSlmContextProcessing)
            assertFalse(trace.result.allowVoiceDictation)
            assertTrue(trace.result.maskDebugContextOverlay)
        }
    }

    @Test
    fun `PRIV_R2 blocks all learning and warming when IME_FLAG_NO_PERSONALIZED_LEARNING is set`() {
        val imeFlagOnly = ImePrivacyDecisionModel.IME_FLAG_NO_PERSONALIZED_LEARNING
        val imeFlagCombined = ImePrivacyDecisionModel.IME_FLAG_NO_PERSONALIZED_LEARNING or 0x00000004 // IME_ACTION_SEND
        for (imeOptions in listOf(imeFlagOnly, imeFlagCombined)) {
            val input = ImePrivacyDecisionModel.fromEditorAttributes(
                inputType = ImePrivacyDecisionModel.TYPE_CLASS_TEXT,
                imeOptions = imeOptions
            )
            assertTrue(input.isNoPersonalizedLearning)
            val trace = ImePrivacyDecisionModel.judgeLearningPrivacyWithTrace(input)
            assertEquals("PRIV_R2", trace.selectedRuleId)
            assertFalse(trace.result.allowUnigramHistory)
            assertFalse(trace.result.allowNextPhraseHistory)
            assertFalse(trace.result.allowVoiceCorrectionLearning)
            assertFalse(trace.result.allowSwipeAdaptiveLearning)
            assertFalse(trace.result.allowContextPredictionAndWarm)
            assertTrue(trace.result.allowCandidateSuggestions)
            assertFalse(trace.result.allowSlmContextProcessing)
            assertTrue(trace.result.allowVoiceDictation)
            assertTrue(trace.result.maskDebugContextOverlay)
        }
    }

    @Test
    fun `PRIV_R2 takes priority over PRIV_R4 when incognito and email field are combined`() {
        val emailWithIncognito = ImePrivacyDecisionModel.fromEditorAttributes(
            inputType = ImePrivacyDecisionModel.TYPE_CLASS_TEXT or ImePrivacyDecisionModel.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            imeOptions = ImePrivacyDecisionModel.IME_FLAG_NO_PERSONALIZED_LEARNING
        )
        assertTrue(emailWithIncognito.isEmailField)
        assertTrue(emailWithIncognito.isNoPersonalizedLearning)
        val trace = ImePrivacyDecisionModel.judgeLearningPrivacyWithTrace(emailWithIncognito)
        assertEquals("PRIV_R2", trace.selectedRuleId)
        assertFalse(trace.result.allowUnigramHistory)
        assertFalse(trace.result.allowNextPhraseHistory)
        assertFalse(trace.result.allowVoiceCorrectionLearning)
        assertFalse(trace.result.allowSwipeAdaptiveLearning)
        assertFalse(trace.result.allowContextPredictionAndWarm)
        assertTrue(trace.result.allowCandidateSuggestions)
        assertFalse(trace.result.allowSlmContextProcessing)
        assertTrue(trace.result.allowVoiceDictation)
        assertTrue(trace.result.maskDebugContextOverlay)
    }

    @Test
    fun `PRIV_R3 blocks all learning and warming on sensitive clipboard paste`() {
        val input = ImePrivacyDecisionModel.fromEditorAttributes(
            inputType = ImePrivacyDecisionModel.TYPE_CLASS_TEXT,
            imeOptions = 0,
            isSensitiveClipboardPaste = true
        )
        val trace = ImePrivacyDecisionModel.judgeLearningPrivacyWithTrace(input)
        assertEquals("PRIV_R3", trace.selectedRuleId)
        assertFalse(trace.result.allowUnigramHistory)
        assertFalse(trace.result.allowNextPhraseHistory)
        assertFalse(trace.result.allowVoiceCorrectionLearning)
        assertFalse(trace.result.allowSwipeAdaptiveLearning)
        assertFalse(trace.result.allowContextPredictionAndWarm)
        assertFalse(trace.result.allowCandidateSuggestions)
        assertFalse(trace.result.allowSlmContextProcessing)
        assertFalse(trace.result.allowVoiceDictation)
        assertTrue(trace.result.maskDebugContextOverlay)
    }

    @Test
    fun `PRIV_R3 takes priority over PRIV_R2 when sensitive clipboard paste occurs in incognito field`() {
        val input = ImePrivacyDecisionModel.fromEditorAttributes(
            inputType = ImePrivacyDecisionModel.TYPE_CLASS_TEXT,
            imeOptions = ImePrivacyDecisionModel.IME_FLAG_NO_PERSONALIZED_LEARNING,
            isSensitiveClipboardPaste = true
        )
        val trace = ImePrivacyDecisionModel.judgeLearningPrivacyWithTrace(input)
        assertEquals("PRIV_R3", trace.selectedRuleId)
        assertFalse(trace.result.allowUnigramHistory)
        assertFalse(trace.result.allowNextPhraseHistory)
        assertFalse(trace.result.allowVoiceCorrectionLearning)
        assertFalse(trace.result.allowSwipeAdaptiveLearning)
        assertFalse(trace.result.allowContextPredictionAndWarm)
        assertFalse(trace.result.allowCandidateSuggestions)
        assertFalse(trace.result.allowSlmContextProcessing)
        assertFalse(trace.result.allowVoiceDictation)
        assertTrue(trace.result.maskDebugContextOverlay)
    }

    @Test
    fun `PRIV_R4 blocks only swipe adaptive learning in email address fields`() {
        val emailTypes = listOf(
            ImePrivacyDecisionModel.TYPE_CLASS_TEXT or ImePrivacyDecisionModel.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            ImePrivacyDecisionModel.TYPE_CLASS_TEXT or ImePrivacyDecisionModel.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS
        )
        for (inputType in emailTypes) {
            val input = ImePrivacyDecisionModel.fromEditorAttributes(
                inputType = inputType,
                imeOptions = 0
            )
            assertTrue(input.isEmailField)
            val trace = ImePrivacyDecisionModel.judgeLearningPrivacyWithTrace(input)
            assertEquals("PRIV_R4", trace.selectedRuleId)
            assertTrue(trace.result.allowUnigramHistory)
            assertTrue(trace.result.allowNextPhraseHistory)
            assertTrue(trace.result.allowVoiceCorrectionLearning)
            assertFalse(trace.result.allowSwipeAdaptiveLearning)
            assertTrue(trace.result.allowContextPredictionAndWarm)
            assertTrue(trace.result.allowCandidateSuggestions)
            assertTrue(trace.result.allowSlmContextProcessing)
            assertTrue(trace.result.allowVoiceDictation)
            assertFalse(trace.result.maskDebugContextOverlay)
        }
    }

    @Test
    fun `PRIV_DEFAULT allows all learning and prediction for standard text fields`() {
        val input = ImePrivacyDecisionModel.fromEditorAttributes(
            inputType = ImePrivacyDecisionModel.TYPE_CLASS_TEXT,
            imeOptions = 0,
            isSensitiveClipboardPaste = false
        )
        val trace = ImePrivacyDecisionModel.judgeLearningPrivacyWithTrace(input)
        assertEquals("PRIV_DEFAULT", trace.selectedRuleId)
        assertTrue(trace.result.allowUnigramHistory)
        assertTrue(trace.result.allowNextPhraseHistory)
        assertTrue(trace.result.allowVoiceCorrectionLearning)
        assertTrue(trace.result.allowSwipeAdaptiveLearning)
        assertTrue(trace.result.allowContextPredictionAndWarm)
        assertTrue(trace.result.allowCandidateSuggestions)
        assertTrue(trace.result.allowSlmContextProcessing)
        assertTrue(trace.result.allowVoiceDictation)
        assertFalse(trace.result.maskDebugContextOverlay)
    }

    @Test
    fun `VoiceTouchInputArbitrator skips capturing and settling voice anchor when allowVoiceCorrectionAnchors is false`() {
        val arbitrator = VoiceTouchInputArbitrator()
        val editor = StubEditorBridge("secret prefix ")
        var settledCount = 0
        arbitrator.onVoiceAnchorSettled = { _, _ -> settledCount++ }

        arbitrator.allowVoiceCorrectionAnchors = false
        arbitrator.recordVoiceAnchor(editor, "secret token")
        assertNull(arbitrator.activeVoiceAnchor)

        arbitrator.markVoiceAnchorEdited("hint")
        editor.commitText("edited", 1)
        arbitrator.settleActiveVoiceAnchorIfNeeded(editor)
        assertEquals(0, settledCount)
    }
}
