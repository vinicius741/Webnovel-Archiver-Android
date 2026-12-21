package com.vinicius741.webnovelarchiver.ai

import com.google.gson.JsonObject

/** Which of a job's models a content filter refused: the text model or the image model. */
enum class AiModelRole { TEXT, IMAGE }

/** [model] refused a request because [provider] (null when OpenRouter did not name it) flagged it under its content policy. */
data class AiContentBlock(
    val model: String,
    val provider: String?,
    val role: AiModelRole,
)

/** A content-filter refusal. It is deterministic for the same story text, so retrying the same model is pointless. */
class OpenRouterContentBlockedException(
    val block: AiContentBlock,
    receipt: OpenRouterResponseReceipt? = null,
) : OpenRouterException(OpenRouterContentFilter.message(block), receipt)

/** The content block behind a job failure, if a content filter caused it. */
fun Throwable.contentBlock(): AiContentBlock? = (this as? OpenRouterContentBlockedException)?.block

/**
 * Recognises content-filter refusals in OpenRouter responses. OpenRouter's own moderation answers
 * 403 with `metadata.reasons`/`flagged_input`; an upstream filter (Azure serving OpenAI models,
 * Google's safety settings, ...) arrives as a 4xx whose message or `metadata.raw` names the policy;
 * a filter that stops a started completion ends it with `finish_reason: content_filter`.
 */
internal object OpenRouterContentFilter {
    private val POLICY_PHRASES =
        listOf(
            "content management policy",
            "content policy",
            "content_policy",
            "content filter",
            "content_filter",
            "contentfilter",
            "responsibleaipolicyviolation",
            "prohibited content",
            "prohibited_content",
            "flagged",
            "moderation",
            "safety system",
            "safety filter",
            "safety_filter",
            "safety settings",
            "usage policies",
            "usage policy",
        )

    /** Statuses with their own meaning (auth, credits, routing, timeout, rate limit) are never a content block. */
    private val OTHER_MEANINGS = setOf(401, 402, 404, 408, 413, 429)

    /** True when an HTTP failure is a content-filter refusal. */
    fun isBlocked(
        httpCode: Int,
        response: JsonObject,
    ): Boolean {
        if (httpCode !in 400..499 || httpCode in OTHER_MEANINGS) return false
        val error = response.objectOrNull("error") ?: return false
        val metadata = error.objectOrNull("metadata")
        if (metadata?.has("flagged_input") == true ||
            metadata?.get("reasons")?.let { it.isJsonArray && it.asJsonArray.size() > 0 } == true
        ) {
            return true
        }
        val text = (error.stringOrNull("message").orEmpty() + " " + rawDetail(metadata).orEmpty()).lowercase()
        return POLICY_PHRASES.any { it in text }
    }

    /** True when a completion was cut off by the provider's filter instead of finishing. */
    fun isBlockedFinish(finishReason: String?): Boolean = finishReason.equals("content_filter", ignoreCase = true)

    /** The upstream provider OpenRouter routed to, when its error names one (e.g. "Azure"). */
    fun providerName(response: JsonObject): String? =
        response
            .objectOrNull("error")
            ?.objectOrNull("metadata")
            ?.stringOrNull("provider_name")
            ?.takeIf { it.isNotBlank() }
            ?: response.stringOrNull("provider")?.takeIf { it.isNotBlank() }

    /**
     * Azure serves OpenAI models behind the strictest filter, and its refusal names its "content
     * management policy" even when OpenRouter leaves the provider out.
     */
    fun isAzure(
        provider: String?,
        response: JsonObject,
    ): Boolean {
        if (provider != null) return provider.contains("azure", ignoreCase = true)
        val error = response.objectOrNull("error") ?: return false
        val text = (error.stringOrNull("message").orEmpty() + " " + rawDetail(error.objectOrNull("metadata")).orEmpty()).lowercase()
        return "content management policy" in text || "azure" in text
    }

    /** The upstream body OpenRouter forwards in `metadata.raw` (a string or an object), cut to [limit]. */
    fun rawDetail(
        metadata: JsonObject?,
        limit: Int = RAW_LIMIT,
    ): String? {
        val raw = metadata?.get("raw")?.takeUnless { it.isJsonNull } ?: return null
        val text = if (raw.isJsonPrimitive) raw.asString else raw.toString()
        return text.trim().takeIf { it.isNotEmpty() }?.take(limit)
    }

    fun message(block: AiContentBlock): String {
        val who = block.provider?.let { "its provider ($it)" } ?: "its provider"
        val what = if (block.role == AiModelRole.IMAGE) "the image prompt" else "the novel's text"
        return "Blocked by a content filter: ${block.model} refused this request because $who flagged $what. Try a different model."
    }

    private const val RAW_LIMIT = 300

    private fun JsonObject.objectOrNull(key: String): JsonObject? = get(key)?.takeIf { it.isJsonObject }?.asJsonObject

    private fun JsonObject.stringOrNull(key: String): String? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
}
