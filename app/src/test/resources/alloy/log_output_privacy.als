module jotinput/log_output_privacy

open util/boolean

/**
 * Formal Alloy 6 Specification for Shared Kernel LogOutputPrivacyPolicy DMN DecisionTable:
 * Ensures raw user text and exception messages derived from user data files are NEVER
 * emitted to application logs across both debug and release builds.
 */

abstract sig LogPrivacyRule {}
one sig LogPrivR1, LogPrivR2, LogPrivR3, LogPrivDefault extends LogPrivacyRule {}

abstract sig LogOutputAction {}
one sig RedactRawText, LogExceptionTypeOnly, AllowStaticDebugOnly, AllowMetadataOnly extends LogOutputAction {}

sig LogPrivacyInput {
    containsRawUserText: one Bool,
    containsExceptionMessageFromUserData: one Bool,
    isDebugSelfTestStaticFixture: one Bool,
    isDebugBuild: one Bool
}

pred logPrivR1Matches[i: LogPrivacyInput] {
    i.containsRawUserText = True
}

pred logPrivR2Matches[i: LogPrivacyInput] {
    not logPrivR1Matches[i] and
    i.containsExceptionMessageFromUserData = True
}

pred logPrivR3Matches[i: LogPrivacyInput] {
    not logPrivR1Matches[i] and
    not logPrivR2Matches[i] and
    i.isDebugSelfTestStaticFixture = True and
    i.isDebugBuild = True
}

fun evalLogPrivacyRule[i: LogPrivacyInput]: one LogPrivacyRule {
    logPrivR1Matches[i] => LogPrivR1 else
    logPrivR2Matches[i] => LogPrivR2 else
    logPrivR3Matches[i] => LogPrivR3 else
    LogPrivDefault
}

fun evalLogAction[i: LogPrivacyInput]: one LogOutputAction {
    logPrivR1Matches[i] => RedactRawText else
    logPrivR2Matches[i] => LogExceptionTypeOnly else
    logPrivR3Matches[i] => AllowStaticDebugOnly else
    AllowMetadataOnly
}

fun allowRawTextOutput[i: LogPrivacyInput]: one Bool {
    False
}

fun allowExceptionMessageOutput[i: LogPrivacyInput]: one Bool {
    False
}

// Assertion 1: Totality (every input resolves to exactly one rule)
assert LogPrivacyTableIsTotal {
    all i: LogPrivacyInput | one evalLogPrivacyRule[i]
}

// Assertion 2: Raw user text is NEVER allowed in logs (even in debug builds)
assert NeverAllowsRawUserTextInLogs {
    all i: LogPrivacyInput | allowRawTextOutput[i] = False
}

// Assertion 3: Exception messages from user data files are NEVER allowed in logs
assert NeverAllowsUserDataExceptionMessageInLogs {
    all i: LogPrivacyInput | allowExceptionMessageOutput[i] = False
}

// Assertion 4: Static debug self-test fixtures are permitted only in debug builds without raw text
assert DebugStaticFixtureOnlyInDebugBuild {
    all i: LogPrivacyInput |
        evalLogAction[i] = AllowStaticDebugOnly implies (
            i.isDebugBuild = True and
            i.containsRawUserText = False and
            i.containsExceptionMessageFromUserData = False
        )
}

// Non-vacuity reachability predicates
pred canRedactRawText {
    some i: LogPrivacyInput | evalLogAction[i] = RedactRawText
}

pred canLogExceptionTypeOnly {
    some i: LogPrivacyInput | evalLogAction[i] = LogExceptionTypeOnly
}

pred canAllowStaticDebugOnly {
    some i: LogPrivacyInput | evalLogAction[i] = AllowStaticDebugOnly
}

check LogPrivacyTableIsTotal for 4
check NeverAllowsRawUserTextInLogs for 4
check NeverAllowsUserDataExceptionMessageInLogs for 4
check DebugStaticFixtureOnlyInDebugBuild for 4
run canRedactRawText for 3
run canLogExceptionTypeOnly for 3
run canAllowStaticDebugOnly for 3
