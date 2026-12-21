package com.vinicius741.webnovelarchiver.ai

data class OpenRouterMessage(
    val role: String,
    val content: String,
)

data class OpenRouterModel(
    val id: String,
    val name: String,
    /** USD price per prompt token, as a catalog decimal string. */
    val promptPricePerToken: String?,
    /** USD price per completion token, as a catalog decimal string. */
    val completionPricePerToken: String?,
    /** Context window in tokens when the catalog reports it. */
    val contextLength: Long? = null,
    /** Provider ceiling for max_tokens when the catalog reports it (top_provider). */
    val maxCompletionTokens: Long? = null,
    /** Request parameters the chat model supports (chat catalog reports a string array). */
    val supportedParameters: List<String> = emptyList(),
    val reasoning: OpenRouterReasoningOptions? = null,
    /** Catalog `architecture.output_modalities`, e.g. `text`, `image`, `decisions`; empty when unreported. */
    val outputModalities: List<String> = emptyList(),
) {
    val isFree: Boolean
        get() = priceIsZero(promptPricePerToken) && priceIsZero(completionPricePerToken)

    private fun priceIsZero(price: String?): Boolean = price?.toDoubleOrNull() == 0.0
}

/** Null efforts accept all gateway levels; an empty list exposes no effort selector. */
data class OpenRouterReasoningOptions(
    val supportedEfforts: List<String>? = emptyList(),
    val mandatory: Boolean = false,
)

/** Model and supported request parameters returned by the public image catalog. */
data class OpenRouterImageModel(
    val id: String,
    val name: String,
    val supportedParameters: Map<String, List<String>?> = emptyMap(),
)

/** Provider billing metadata. Money remains decimal text so aggregation never loses precision. */
data class OpenRouterResponseReceipt(
    val generationId: String? = null,
    val model: String? = null,
    val promptTokens: Long? = null,
    val completionTokens: Long? = null,
    val totalTokens: Long? = null,
    val reasoningTokens: Long? = null,
    val cachedTokens: Long? = null,
    val costUsd: String? = null,
)

data class OpenRouterChatCompletionResult(
    val content: String,
    val receipt: OpenRouterResponseReceipt,
    val finishReason: String? = null,
)

data class OpenRouterImage(
    val bytes: ByteArray,
    val mediaType: String?,
    val receipt: OpenRouterResponseReceipt = OpenRouterResponseReceipt(),
)

/** Current spend/limit counters returned by `GET /api/v1/key`. */
data class OpenRouterKeyUsage(
    val usage: String?,
    val usageDaily: String?,
    val usageWeekly: String?,
    val usageMonthly: String?,
    val limit: String?,
    val limitRemaining: String?,
    val limitReset: String?,
)

open class OpenRouterException(
    message: String,
    open val receipt: OpenRouterResponseReceipt? = null,
    /** The HTTP status of a failed call; null for failures found in a 200 response. */
    val httpCode: Int? = null,
) : Exception(message)

/** Empty text responses are retryable and can still carry a billed receipt. */
class OpenRouterEmptyCompletionException(
    message: String,
    override val receipt: OpenRouterResponseReceipt = OpenRouterResponseReceipt(),
) : OpenRouterException(message, receipt)

/** A completion cut off by `max_tokens` (`finish_reason: length`); truncated text is never used. */
class OpenRouterTruncatedException(
    message: String,
    receipt: OpenRouterResponseReceipt,
) : OpenRouterException(message, receipt)
