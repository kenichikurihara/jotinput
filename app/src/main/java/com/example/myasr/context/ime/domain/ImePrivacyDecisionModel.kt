package com.example.myasr.context.ime.domain

import com.example.myasr.shared.domain.dmn.DecisionTable
import com.example.myasr.shared.domain.dmn.DecisionTrace
import com.example.myasr.shared.domain.dmn.HitPolicy
import com.example.myasr.shared.domain.dmn.decisionTable

/**
 * Pure-domain DMN decision model for BC-7 (IME Session & Keyboard UI) governing
 * on-device learning, correction recording, and speculative context warming privacy
 * across password fields, `IME_FLAG_NO_PERSONALIZED_LEARNING` (incognito) fields,
 * sensitive clipboard pastes, and email address fields.
 *
 * Intentionally free of `android.*`, `.presentation.`, and `.infrastructure.` imports.
 */
object ImePrivacyDecisionModel {

    // Android EditorInfo bitmask constants (mirrored cleanly for pure-JVM testing)
    const val IME_FLAG_NO_PERSONALIZED_LEARNING = 0x01000000
    const val TYPE_MASK_CLASS = 0x0000000f
    const val TYPE_MASK_VARIATION = 0x00000ff0
    const val TYPE_CLASS_TEXT = 0x00000001
    const val TYPE_CLASS_NUMBER = 0x00000002
    const val TYPE_TEXT_VARIATION_EMAIL_ADDRESS = 0x00000020
    const val TYPE_TEXT_VARIATION_PASSWORD = 0x00000080
    const val TYPE_TEXT_VARIATION_VISIBLE_PASSWORD = 0x00000090
    const val TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS = 0x000000d0
    const val TYPE_TEXT_VARIATION_WEB_PASSWORD = 0x000000e0
    const val TYPE_NUMBER_VARIATION_PASSWORD = 0x00000010

    data class InputLearningPrivacyInput(
        val isPasswordField: Boolean,
        val isNoPersonalizedLearning: Boolean,
        val isSensitiveClipboardPaste: Boolean = false,
        val isEmailField: Boolean = false
    )

    data class InputLearningPrivacyDecision(
        val allowUnigramHistory: Boolean,
        val allowNextPhraseHistory: Boolean,
        val allowVoiceCorrectionLearning: Boolean,
        val allowSwipeAdaptiveLearning: Boolean,
        val allowContextPredictionAndWarm: Boolean,
        val allowCandidateSuggestions: Boolean,
        val allowSlmContextProcessing: Boolean,
        val allowVoiceDictation: Boolean,
        val maskDebugContextOverlay: Boolean,
        val reason: String
    )

    fun isPasswordInputType(inputType: Int): Boolean {
        if (inputType == 0) return false
        val inputClass = inputType and TYPE_MASK_CLASS
        val variation = inputType and TYPE_MASK_VARIATION
        if (inputClass == TYPE_CLASS_TEXT) {
            return variation == TYPE_TEXT_VARIATION_PASSWORD ||
                variation == TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == TYPE_TEXT_VARIATION_WEB_PASSWORD
        }
        if (inputClass == TYPE_CLASS_NUMBER) {
            return variation == TYPE_NUMBER_VARIATION_PASSWORD
        }
        return false
    }

    fun isNoPersonalizedLearning(imeOptions: Int): Boolean {
        return (imeOptions and IME_FLAG_NO_PERSONALIZED_LEARNING) != 0
    }

    fun isEmailInputType(inputType: Int): Boolean {
        if (inputType == 0) return false
        val inputClass = inputType and TYPE_MASK_CLASS
        val variation = inputType and TYPE_MASK_VARIATION
        if (inputClass != TYPE_CLASS_TEXT) return false
        return variation == TYPE_TEXT_VARIATION_EMAIL_ADDRESS ||
            variation == TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS
    }

    fun fromEditorAttributes(
        inputType: Int,
        imeOptions: Int,
        isSensitiveClipboardPaste: Boolean = false
    ): InputLearningPrivacyInput {
        return InputLearningPrivacyInput(
            isPasswordField = isPasswordInputType(inputType),
            isNoPersonalizedLearning = isNoPersonalizedLearning(imeOptions),
            isSensitiveClipboardPaste = isSensitiveClipboardPaste,
            isEmailField = isEmailInputType(inputType)
        )
    }

    val inputLearningPrivacyDecisionTable: DecisionTable<InputLearningPrivacyInput, InputLearningPrivacyDecision> =
        decisionTable(
            name = "InputLearningPrivacyPolicy",
            hitPolicy = HitPolicy.FIRST
        ) {
            rule(id = "PRIV_R1", description = "Block all learning, suggestions, SLM, voice dictation, and mask overlay in password fields") {
                `when` { it.isPasswordField }
                thenValue(
                    InputLearningPrivacyDecision(
                        allowUnigramHistory = false,
                        allowNextPhraseHistory = false,
                        allowVoiceCorrectionLearning = false,
                        allowSwipeAdaptiveLearning = false,
                        allowContextPredictionAndWarm = false,
                        allowCandidateSuggestions = false,
                        allowSlmContextProcessing = false,
                        allowVoiceDictation = false,
                        maskDebugContextOverlay = true,
                        reason = "password_field_block_all_learning"
                    )
                )
            }
            rule(id = "PRIV_R3", description = "Block all learning, suggestions, SLM, voice dictation, and mask overlay for sensitive clipboard pastes") {
                `when` { it.isSensitiveClipboardPaste }
                thenValue(
                    InputLearningPrivacyDecision(
                        allowUnigramHistory = false,
                        allowNextPhraseHistory = false,
                        allowVoiceCorrectionLearning = false,
                        allowSwipeAdaptiveLearning = false,
                        allowContextPredictionAndWarm = false,
                        allowCandidateSuggestions = false,
                        allowSlmContextProcessing = false,
                        allowVoiceDictation = false,
                        maskDebugContextOverlay = true,
                        reason = "sensitive_clipboard_paste_block_all"
                    )
                )
            }
            rule(id = "PRIV_R2", description = "Block all learning, warming, and SLM KV-cache access and mask overlay when IME_FLAG_NO_PERSONALIZED_LEARNING is set") {
                `when` { it.isNoPersonalizedLearning }
                thenValue(
                    InputLearningPrivacyDecision(
                        allowUnigramHistory = false,
                        allowNextPhraseHistory = false,
                        allowVoiceCorrectionLearning = false,
                        allowSwipeAdaptiveLearning = false,
                        allowContextPredictionAndWarm = false,
                        allowCandidateSuggestions = true,
                        allowSlmContextProcessing = false,
                        allowVoiceDictation = true,
                        maskDebugContextOverlay = true,
                        reason = "no_personalized_learning_flag_block_all"
                    )
                )
            }
            rule(id = "PRIV_R4", description = "Block adaptive swipe vocabulary learning in email address fields") {
                `when` { it.isEmailField }
                thenValue(
                    InputLearningPrivacyDecision(
                        allowUnigramHistory = true,
                        allowNextPhraseHistory = true,
                        allowVoiceCorrectionLearning = true,
                        allowSwipeAdaptiveLearning = false,
                        allowContextPredictionAndWarm = true,
                        allowCandidateSuggestions = true,
                        allowSlmContextProcessing = true,
                        allowVoiceDictation = true,
                        maskDebugContextOverlay = false,
                        reason = "email_field_block_swipe_adaptive_only"
                    )
                )
            }
            defaultValue(
                id = "PRIV_DEFAULT",
                description = "Allow standard on-device learning and context prediction",
                value = InputLearningPrivacyDecision(
                    allowUnigramHistory = true,
                    allowNextPhraseHistory = true,
                    allowVoiceCorrectionLearning = true,
                    allowSwipeAdaptiveLearning = true,
                    allowContextPredictionAndWarm = true,
                    allowCandidateSuggestions = true,
                    allowSlmContextProcessing = true,
                    allowVoiceDictation = true,
                    maskDebugContextOverlay = false,
                    reason = "standard_field_learning_allowed"
                )
            )
        }

    fun judgeLearningPrivacy(input: InputLearningPrivacyInput): InputLearningPrivacyDecision =
        inputLearningPrivacyDecisionTable.evaluate(input)

    fun judgeLearningPrivacyWithTrace(input: InputLearningPrivacyInput): DecisionTrace<InputLearningPrivacyDecision> =
        inputLearningPrivacyDecisionTable.evaluateWithTrace(input)
}
