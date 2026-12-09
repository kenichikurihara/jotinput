module jotinput/input_learning_privacy

open util/boolean

/**
 * Formal Alloy 6 Specification for BC-7 InputLearningPrivacyPolicy DMN DecisionTable:
 * Ensures zero on-device history/correction/swipe learning and zero SLM context warming
 * when typing in password fields, incognito fields (IME_FLAG_NO_PERSONALIZED_LEARNING),
 * or sensitive clipboard pastes, while blocking only swipe adaptive cache in email fields.
 */

abstract sig PrivacyRule {}
one sig PrivR1, PrivR2, PrivR3, PrivR4, PrivDefault extends PrivacyRule {}

sig PrivacyInput {
    isPasswordField: one Bool,
    isNoPersonalizedLearning: one Bool,
    isSensitiveClipboardPaste: one Bool,
    isEmailField: one Bool
}

pred privR1Matches[i: PrivacyInput] {
    i.isPasswordField = True
}

pred privR3Matches[i: PrivacyInput] {
    not privR1Matches[i] and
    i.isSensitiveClipboardPaste = True
}

pred privR2Matches[i: PrivacyInput] {
    not privR1Matches[i] and
    not privR3Matches[i] and
    i.isNoPersonalizedLearning = True
}

pred privR4Matches[i: PrivacyInput] {
    not privR1Matches[i] and
    not privR3Matches[i] and
    not privR2Matches[i] and
    i.isEmailField = True
}

fun evalPrivacyRule[i: PrivacyInput]: one PrivacyRule {
    privR1Matches[i] => PrivR1 else
    privR3Matches[i] => PrivR3 else
    privR2Matches[i] => PrivR2 else
    privR4Matches[i] => PrivR4 else
    PrivDefault
}

fun allowUnigramHistory[i: PrivacyInput]: one Bool {
    (privR1Matches[i] or privR2Matches[i] or privR3Matches[i]) => False else True
}

fun allowNextPhraseHistory[i: PrivacyInput]: one Bool {
    (privR1Matches[i] or privR2Matches[i] or privR3Matches[i]) => False else True
}

fun allowVoiceCorrectionLearning[i: PrivacyInput]: one Bool {
    (privR1Matches[i] or privR2Matches[i] or privR3Matches[i]) => False else True
}

fun allowSwipeAdaptiveLearning[i: PrivacyInput]: one Bool {
    (privR1Matches[i] or privR2Matches[i] or privR3Matches[i] or privR4Matches[i]) => False else True
}

fun allowContextPredictionAndWarm[i: PrivacyInput]: one Bool {
    (privR1Matches[i] or privR2Matches[i] or privR3Matches[i]) => False else True
}

fun allowCandidateSuggestions[i: PrivacyInput]: one Bool {
    (privR1Matches[i] or privR3Matches[i]) => False else True
}

fun allowSlmContextProcessing[i: PrivacyInput]: one Bool {
    (privR1Matches[i] or privR2Matches[i] or privR3Matches[i]) => False else True
}

fun allowVoiceDictation[i: PrivacyInput]: one Bool {
    (privR1Matches[i] or privR3Matches[i]) => False else True
}

fun maskDebugContextOverlay[i: PrivacyInput]: one Bool {
    (privR1Matches[i] or privR2Matches[i] or privR3Matches[i]) => True else False
}

// Assertion 1: Every PrivacyInput resolves to a unique DMN rule (totality)
assert PrivacyTableIsTotal {
    all i: PrivacyInput | one evalPrivacyRule[i]
}

// Assertion 2: Password fields NEVER allow any learning or SLM context warming
assert PasswordFieldNeverLearnsOrWarms {
    all i: PrivacyInput |
        i.isPasswordField = True implies (
            allowUnigramHistory[i] = False and
            allowNextPhraseHistory[i] = False and
            allowVoiceCorrectionLearning[i] = False and
            allowSwipeAdaptiveLearning[i] = False and
            allowContextPredictionAndWarm[i] = False
        )
}

// Assertion 3: Password fields NEVER expose candidate suggestions, voice dictation, SLM processing, or unmasked debug overlay
assert PasswordFieldNeverShowsSuggestionsOrVoiceOrSlm {
    all i: PrivacyInput |
        i.isPasswordField = True implies (
            allowCandidateSuggestions[i] = False and
            allowSlmContextProcessing[i] = False and
            allowVoiceDictation[i] = False and
            maskDebugContextOverlay[i] = True
        )
}

// Assertion 4: Incognito flag (IME_FLAG_NO_PERSONALIZED_LEARNING) NEVER allows any learning or warming,
// even when combined with isEmailField = True
assert IncognitoFlagNeverLearnsOrWarms {
    all i: PrivacyInput |
        i.isNoPersonalizedLearning = True implies (
            allowUnigramHistory[i] = False and
            allowNextPhraseHistory[i] = False and
            allowVoiceCorrectionLearning[i] = False and
            allowSwipeAdaptiveLearning[i] = False and
            allowContextPredictionAndWarm[i] = False
        )
}

// Assertion 5: Incognito fields (unless password/sensitive) keep standard suggestions and voice,
// while strictly blocking SLM KV-cache context processing and masking the debug overlay
assert IncognitoAllowsSuggestionsButNeverUsesSlmCache {
    all i: PrivacyInput |
        (i.isNoPersonalizedLearning = True and
         i.isPasswordField = False and
         i.isSensitiveClipboardPaste = False) implies (
            evalPrivacyRule[i] = PrivR2 and
            allowCandidateSuggestions[i] = True and
            allowVoiceDictation[i] = True and
            allowSlmContextProcessing[i] = False and
            maskDebugContextOverlay[i] = True
        )
}

// Assertion 6: All protected contexts (password, incognito, sensitive clipboard) mask debug context overlay and block SLM
assert ProtectedFieldsAlwaysMaskDebugOverlay {
    all i: PrivacyInput |
        (i.isPasswordField = True or
         i.isNoPersonalizedLearning = True or
         i.isSensitiveClipboardPaste = True) implies (
            allowSlmContextProcessing[i] = False and
            maskDebugContextOverlay[i] = True
        )
}

// Assertion 7: Sensitive clipboard pastes NEVER allow any learning, SLM, suggestions, or voice dictation
assert SensitiveClipboardNeverLearnsOrWarms {
    all i: PrivacyInput |
        i.isSensitiveClipboardPaste = True implies (
            allowUnigramHistory[i] = False and
            allowNextPhraseHistory[i] = False and
            allowVoiceCorrectionLearning[i] = False and
            allowSwipeAdaptiveLearning[i] = False and
            allowContextPredictionAndWarm[i] = False and
            allowCandidateSuggestions[i] = False and
            allowSlmContextProcessing[i] = False and
            allowVoiceDictation[i] = False and
            maskDebugContextOverlay[i] = True
        )
}

// Assertion 8: Email fields without password/incognito/sensitive flags block only swipe adaptive learning
assert EmailFieldOnlyBlocksSwipeAdaptiveWhenOtherwiseStandard {
    all i: PrivacyInput |
        (i.isEmailField = True and
         i.isPasswordField = False and
         i.isNoPersonalizedLearning = False and
         i.isSensitiveClipboardPaste = False) implies (
            evalPrivacyRule[i] = PrivR4 and
            allowSwipeAdaptiveLearning[i] = False and
            allowUnigramHistory[i] = True and
            allowNextPhraseHistory[i] = True and
            allowVoiceCorrectionLearning[i] = True and
            allowContextPredictionAndWarm[i] = True and
            allowCandidateSuggestions[i] = True and
            allowSlmContextProcessing[i] = True and
            allowVoiceDictation[i] = True and
            maskDebugContextOverlay[i] = False
        )
}

// Non-vacuity reachability predicates
pred canAllowStandardLearning {
    some i: PrivacyInput |
        evalPrivacyRule[i] = PrivDefault and
        allowUnigramHistory[i] = True and
        allowNextPhraseHistory[i] = True and
        allowVoiceCorrectionLearning[i] = True and
        allowSwipeAdaptiveLearning[i] = True and
        allowContextPredictionAndWarm[i] = True and
        allowCandidateSuggestions[i] = True and
        allowSlmContextProcessing[i] = True and
        allowVoiceDictation[i] = True and
        maskDebugContextOverlay[i] = False
}

pred canBlockIncognitoLearning {
    some i: PrivacyInput |
        i.isNoPersonalizedLearning = True and
        i.isEmailField = True and
        allowUnigramHistory[i] = False and
        allowNextPhraseHistory[i] = False and
        allowVoiceCorrectionLearning[i] = False and
        allowSwipeAdaptiveLearning[i] = False and
        allowContextPredictionAndWarm[i] = False and
        allowCandidateSuggestions[i] = True and
        allowSlmContextProcessing[i] = False and
        allowVoiceDictation[i] = True and
        maskDebugContextOverlay[i] = True
}

pred canBlockEmailSwipeOnly {
    some i: PrivacyInput |
        evalPrivacyRule[i] = PrivR4 and
        allowSwipeAdaptiveLearning[i] = False and
        allowUnigramHistory[i] = True and
        maskDebugContextOverlay[i] = False
}

check PrivacyTableIsTotal for 4
check PasswordFieldNeverLearnsOrWarms for 4
check PasswordFieldNeverShowsSuggestionsOrVoiceOrSlm for 4
check IncognitoFlagNeverLearnsOrWarms for 4
check IncognitoAllowsSuggestionsButNeverUsesSlmCache for 4
check ProtectedFieldsAlwaysMaskDebugOverlay for 4
check SensitiveClipboardNeverLearnsOrWarms for 4
check EmailFieldOnlyBlocksSwipeAdaptiveWhenOtherwiseStandard for 4
run canAllowStandardLearning for 3
run canBlockIncognitoLearning for 3
run canBlockEmailSwipeOnly for 3
