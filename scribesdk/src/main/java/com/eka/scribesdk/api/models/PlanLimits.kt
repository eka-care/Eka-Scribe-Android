package com.eka.scribesdk.api.models

/**
 * Today's AI note allowance for the workspace, from [com.eka.scribesdk.api.EkaScribe.getTokenUsage],
 * the end of a note agent run, or a refusal ([ScribePlanException]).
 */
data class TokenUsage(
    /** `F` Free, `P` Pro, `M` Max, `E` Enterprise. */
    val plan: String?,
    val usedTokens: Long,
    /** Null on plans without a daily limit. */
    val limitTokens: Long?,
    val limitReached: Boolean,
    /** When the allowance starts again (the workspace's next midnight), epoch seconds. */
    val resetsAt: Long,
)

/** The server refused because of the doctor's plan or seat. [message] is the server's own text. */
class ScribePlanException(
    val reason: Reason,
    message: String,
    /** The usage it refused with, for [Reason.DAILY_LIMIT]. */
    val usage: TokenUsage? = null,
) : Exception(message) {
    enum class Reason(internal val code: String) {
        /** Today's allowance is used up; new notes work again at [TokenUsage.resetsAt]. */
        DAILY_LIMIT("daily_token_limit_reached"),

        /** This doctor's seat has no access to EkaScribe. */
        BLOCKED("scribe_blocked"),
    }
}

/** The doctor's one Ask AI trial, epoch seconds. */
data class AskAiTrial(val startedAt: Long?, val endsAt: Long)
