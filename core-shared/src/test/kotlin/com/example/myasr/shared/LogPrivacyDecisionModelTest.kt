package com.example.myasr.shared

import com.example.myasr.shared.domain.dmn.LogPrivacyDecisionModel
import com.example.myasr.shared.domain.dmn.LogPrivacyDecisionModel.LogOutputAction
import com.example.myasr.shared.domain.dmn.LogPrivacyDecisionModel.LogOutputPrivacyInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class LogPrivacyDecisionModelTest {

    @Test
    fun rawUserTextIsAlwaysForbiddenEvenInDebugBuild() {
        val trace = LogPrivacyDecisionModel.judgeLogOutputWithTrace(
            LogOutputPrivacyInput(
                containsRawUserText = true,
                containsExceptionMessageFromUserData = true,
                isDebugSelfTestStaticFixture = true,
                isDebugBuild = true
            )
        )
        assertEquals("LOG_PRIV_R1", trace.selectedRuleId)
        assertEquals(LogOutputAction.REDACT_RAW_TEXT, trace.result.action)
        assertFalse(trace.result.allowRawTextOutput)
        assertFalse(trace.result.allowExceptionMessageOutput)
    }

    @Test
    fun userDataExceptionMessageLogsTypeOnly() {
        val trace = LogPrivacyDecisionModel.judgeLogOutputWithTrace(
            LogOutputPrivacyInput(
                containsRawUserText = false,
                containsExceptionMessageFromUserData = true,
                isDebugSelfTestStaticFixture = false,
                isDebugBuild = true
            )
        )
        assertEquals("LOG_PRIV_R2", trace.selectedRuleId)
        assertEquals(LogOutputAction.LOG_EXCEPTION_TYPE_ONLY, trace.result.action)
        assertFalse(trace.result.allowRawTextOutput)
        assertFalse(trace.result.allowExceptionMessageOutput)
    }

    @Test
    fun staticDebugFixtureAllowedOnlyInDebugBuild() {
        val debugDecision = LogPrivacyDecisionModel.judgeLogOutput(
            LogOutputPrivacyInput(
                containsRawUserText = false,
                isDebugSelfTestStaticFixture = true,
                isDebugBuild = true
            )
        )
        assertEquals(LogOutputAction.ALLOW_STATIC_DEBUG_ONLY, debugDecision.action)
        assertFalse(debugDecision.allowRawTextOutput)

        val releaseDecision = LogPrivacyDecisionModel.judgeLogOutput(
            LogOutputPrivacyInput(
                containsRawUserText = false,
                isDebugSelfTestStaticFixture = true,
                isDebugBuild = false
            )
        )
        assertEquals(LogOutputAction.ALLOW_METADATA_ONLY, releaseDecision.action)
        assertFalse(releaseDecision.allowRawTextOutput)
    }

    @Test
    fun formatSafeExceptionLabelDropsSecretMessageContent() {
        val ex = IllegalStateException("{\"秘密の単語:パスワード\":1}")
        val label = LogPrivacyDecisionModel.formatSafeExceptionLabel(ex)
        assertEquals("IllegalStateException", label)
    }
}
