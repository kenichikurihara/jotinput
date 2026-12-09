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

pred privR2Matches[i: PrivacyInput] {
    not privR1Matches[i] and
    i.isNoPersonalizedLearning = True
}

pred privR3Matches[i: PrivacyInput] {
    not privR1Matches[i] and
    not privR2Matches[i] and
    i.isSensitiveClipboardPaste = True
}

pred privR4Matches[i: PrivacyInput] {
    not privR1Matches[i] and
    not privR2Matches[i] and
    not privR3Matches[i] and
    i.isEmailField = True
}

fun evalPrivacyRule[i: PrivacyInput]: one PrivacyRule {
    privR1Matches[i] => PrivR1 else
    privR2Matches[i] => PrivR2 else
    privR3Matches[i] => PrivR3 else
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

// Assertion 3: Incognito flag (IME_FLAG_NO_PERSONALIZED_LEARNING) NEVER allows any learning or warming,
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

// Assertion 4: Sensitive clipboard pastes NEVER allow any learning or SLM context warming
assert SensitiveClipboardNeverLearnsOrWarms {
    all i: PrivacyInput |
        i.isSensitiveClipboardPaste = True implies (
            allowUnigramHistory[i] = False and
            allowNextPhraseHistory[i] = False and
            allowVoiceCorrectionLearning[i] = False and
            allowSwipeAdaptiveLearning[i] = False and
            allowContextPredictionAndWarm[i] = False
        )
}

// Assertion 5: Email fields without password/incognito/sensitive flags block only swipe adaptive learning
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
            allowContextPredictionAndWarm[i] = True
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
        allowContextPredictionAndWarm[i] = True
}

pred canBlockIncognitoLearning {
    some i: PrivacyInput |
        i.isNoPersonalizedLearning = True and
        i.isEmailField = True and
        allowUnigramHistory[i] = False and
        allowNextPhraseHistory[i] = False and
        allowVoiceCorrectionLearning[i] = False and
        allowSwipeAdaptiveLearning[i] = False and
        allowContextPredictionAndWarm[i] = False
}

pred canBlockEmailSwipeOnly {
    some i: PrivacyInput |
        evalPrivacyRule[i] = PrivR4 and
        allowSwipeAdaptiveLearning[i] = False and
        allowUnigramHistory[i] = True
}

check PrivacyTableIsTotal for 4
check PasswordFieldNeverLearnsOrWarms for 4
check IncognitoFlagNeverLearnsOrWarms for 4
check SensitiveClipboardNeverLearnsOrWarms for 4
check EmailFieldOnlyBlocksSwipeAdaptiveWhenOtherwiseStandard for 4
run canAllowStandardLearning for 3
run canBlockIncognitoLearning for 3
run canBlockEmailSwipeOnly for 3
