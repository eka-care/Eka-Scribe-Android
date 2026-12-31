package com.eka.scribesdk.data.remote.models.responses

import com.eka.scribesdk.api.models.AskAiTrial
import com.eka.scribesdk.api.models.ScribePlanException
import com.eka.scribesdk.api.models.TokenUsage
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser

private fun JsonObject.primitive(key: String) = get(key)?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive
private fun JsonObject.long(key: String): Long? = primitive(key)?.let { runCatching { it.asBigDecimal.toLong() }.getOrNull() }

/**
 * `{plan, used_tokens, limit_tokens, limit_reached, resets_at}`; null when it isn't usage. A
 * refusal's `details` has no `limit_reached`: being refused says it ([limitReached]).
 */
internal fun JsonElement?.toTokenUsage(limitReached: Boolean? = null): TokenUsage? {
    val json = this?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
    return TokenUsage(
        plan = json.primitive("plan")?.asString,
        usedTokens = json.long("used_tokens") ?: return null,
        limitTokens = json.long("limit_tokens"),
        limitReached = limitReached ?: json.primitive("limit_reached")?.asBoolean ?: false,
        resetsAt = json.long("resets_at") ?: return null,
    )
}

/** The plan refusal with this `code`, or null for any other error. */
internal fun planException(code: String?, message: String?, details: JsonElement?): ScribePlanException? {
    val reason = ScribePlanException.Reason.entries.firstOrNull { it.code == code } ?: return null
    return ScribePlanException(reason, message ?: reason.code, details.toTokenUsage(limitReached = true))
}

/** The refusal in an error body, `{"error": {code, message, details}}`; null for any other body. */
internal fun planExceptionOf(body: JsonElement?): ScribePlanException? {
    val error = body?.takeIf { it.isJsonObject }?.asJsonObject?.get("error")?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
    return planException(error.primitive("code")?.asString, error.primitive("message")?.asString, error.get("details"))
}

internal fun planExceptionOf(body: String): ScribePlanException? =
    planExceptionOf(runCatching { JsonParser.parseString(body) }.getOrNull())

internal fun SessionsErrorResponse?.planException(): ScribePlanException? =
    this?.error?.let { planException(it.code, it.message, it.details) }

/** Why a failed document wasn't generated, from its `errors[]` (`{code, msg, details}`). */
internal fun List<JsonObject?>?.planException(): ScribePlanException? = this?.firstNotNullOfOrNull { entry ->
    entry?.let { planException(it.primitive("code")?.asString, it.primitive("msg")?.asString, it.get("details")) }
}

internal fun JsonElement?.toAskAiTrial(): AskAiTrial? {
    val json = this?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
    return json.long("ends_at")?.let { AskAiTrial(startedAt = json.long("started_at"), endsAt = it) }
}
