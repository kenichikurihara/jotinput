package com.example.myasr.shared.domain.dmn

/**
 * Pure-JVM cross-cutting DMN decision model forbidding raw user text and
 * user-data-bearing exception messages (e.g., `JSONException` snippets from
 * history/correction/swipe files) from appearing in application logs.
 *
 * Intentionally free of `android.*`, `.presentation.`, `.infrastructure.`,
 * and `com.example.myasr.context.*` dependencies.
 */
object LogPrivacyDecisionModel {

    enum class LogOutputAction {
        REDACT_RAW_TEXT,
        LOG_EXCEPTION_TYPE_ONLY,
        ALLOW_STATIC_DEBUG_ONLY,
        ALLOW_METADATA_ONLY
    }

    data class LogOutputPrivacyInput(
        val containsRawUserText: Boolean,
        val containsExceptionMessageFromUserData: Boolean = false,
        val isDebugSelfTestStaticFixture: Boolean = false,
        val isDebugBuild: Boolean = false
    )

    data class LogOutputPrivacyDecision(
        val action: LogOutputAction,
        val allowRawTextOutput: Boolean,
        val allowExceptionMessageOutput: Boolean,
        val reason: String
    )

    val logOutputPrivacyDecisionTable: DecisionTable<LogOutputPrivacyInput, LogOutputPrivacyDecision> =
        decisionTable(
            name = "LogOutputPrivacyPolicy",
            hitPolicy = HitPolicy.FIRST
        ) {
            rule(
                id = "LOG_PRIV_R1",
                description = "Always forbid raw user text output in logs across all build types"
            ) {
                `when` { it.containsRawUserText }
                thenValue(
                    LogOutputPrivacyDecision(
                        action = LogOutputAction.REDACT_RAW_TEXT,
                        allowRawTextOutput = false,
                        allowExceptionMessageOutput = false,
                        reason = "raw_user_text_forbidden_in_logs"
                    )
                )
            }
            rule(
                id = "LOG_PRIV_R2",
                description = "Forbid exception messages derived from user data files; emit class name only"
            ) {
                `when` { it.containsExceptionMessageFromUserData }
                thenValue(
                    LogOutputPrivacyDecision(
                        action = LogOutputAction.LOG_EXCEPTION_TYPE_ONLY,
                        allowRawTextOutput = false,
                        allowExceptionMessageOutput = false,
                        reason = "user_data_exception_message_redacted"
                    )
                )
            }
            rule(
                id = "LOG_PRIV_R3",
                description = "Allow hardcoded static self-test fixtures only in debug builds"
            ) {
                `when` { it.isDebugSelfTestStaticFixture && it.isDebugBuild }
                thenValue(
                    LogOutputPrivacyDecision(
                        action = LogOutputAction.ALLOW_STATIC_DEBUG_ONLY,
                        allowRawTextOutput = false,
                        allowExceptionMessageOutput = false,
                        reason = "static_debug_fixture_only"
                    )
                )
            }
            defaultValue(
                id = "LOG_PRIV_DEFAULT",
                description = "Allow non-text metadata only (lengths, counts, timings, error codes)",
                value = LogOutputPrivacyDecision(
                    action = LogOutputAction.ALLOW_METADATA_ONLY,
                    allowRawTextOutput = false,
                    allowExceptionMessageOutput = false,
                    reason = "metadata_only_allowed"
                )
            )
        }

    fun judgeLogOutput(input: LogOutputPrivacyInput): LogOutputPrivacyDecision =
        logOutputPrivacyDecisionTable.evaluate(input)

    fun judgeLogOutputWithTrace(input: LogOutputPrivacyInput): DecisionTrace<LogOutputPrivacyDecision> =
        logOutputPrivacyDecisionTable.evaluateWithTrace(input)

    /**
     * Returns a privacy-safe exception label for user-data-bearing I/O and parsing paths.
     * Governed by [logOutputPrivacyDecisionTable], which forbids emitting `throwable.message`.
     */
    fun formatSafeExceptionLabel(throwable: Throwable): String {
        val decision = judgeLogOutput(
            LogOutputPrivacyInput(
                containsRawUserText = false,
                containsExceptionMessageFromUserData = true
            )
        )
        return if (decision.allowExceptionMessageOutput) {
            throwable.message ?: throwable.javaClass.simpleName
        } else {
            throwable.javaClass.simpleName
        }
    }
}
