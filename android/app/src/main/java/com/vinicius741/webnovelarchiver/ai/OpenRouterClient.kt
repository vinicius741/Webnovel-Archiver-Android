package com.vinicius741.webnovelarchiver.ai

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import timber.log.Timber
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Thin OpenRouter REST client for all AI features. Deliberately does NOT ride the app's
 * [com.vinicius741.webnovelarchiver.source.network.NetworkClient]: its Cloudflare WebView
 * interceptor and per-source rate limiting target novel sites, not an authenticated JSON API.
 * Wire JSON is built/parsed by hand — R8 renames Gson DTO fields in release builds and silently
 * corrupts the payload. [baseUrl] is injectable for MockWebServer tests.
 */
class OpenRouterClient(
    private val baseUrl: String = PRODUCTION_BASE_URL,
    private val client: OkHttpClient = defaultClient(),
) {
    private val rootUrl = baseUrl.trimEnd('/')
    private val decisionsClient = client.newBuilder().callTimeout(60, TimeUnit.SECONDS).build()

    @Volatile
    internal var cachedModels: List<OpenRouterModel>? = null
        private set

    /**
     * POST /api/v1/chat/completions; throws [OpenRouterException] with friendly messages for
     * auth/credit/model/rate-limit failures and [OpenRouterContentBlockedException] for a content
     * filter. A refusal from Azure's filter (the strictest host of OpenAI models) is retried once
     * with Azure excluded, unless the caller pinned its own [provider] routing: the 4xx was not
     * billed, and other hosts of the same model often accept the text.
     */
    suspend fun chatCompletion(
        apiKey: String,
        model: String,
        messages: List<OpenRouterMessage>,
        maxTokens: Int,
        temperature: Double? = null,
        responseFormat: JsonObject? = null,
        provider: JsonObject? = null,
        reasoningEffort: String? = "low",
    ): OpenRouterChatCompletionResult {
        val request = { routing: JsonObject? ->
            chatRequest(apiKey, model, messages, maxTokens, temperature, responseFormat, routing, reasoningEffort)
        }
        val blocked =
            try {
                return completeOnce(request(provider), model)
            } catch (block: AzureContentBlock) {
                block
            }
        if (provider != null) throw blocked.exception
        Timber.w("%s was refused by Azure's content filter; retrying once without Azure", model)
        return try {
            completeOnce(request(EXCLUDE_AZURE), model)
        } catch (again: AzureContentBlock) {
            throw again.exception
        } catch (unroutable: OpenRouterException) {
            // No other provider serves the model, so Azure's refusal is the real answer.
            if (unroutable.httpCode == 404 || unroutable.message.orEmpty().contains("no allowed providers", ignoreCase = true)) {
                throw blocked.exception
            }
            throw unroutable
        }
    }

    private fun chatRequest(
        apiKey: String,
        model: String,
        messages: List<OpenRouterMessage>,
        maxTokens: Int,
        temperature: Double?,
        responseFormat: JsonObject?,
        provider: JsonObject?,
        reasoningEffort: String?,
    ): Request {
        val body =
            JsonObject().apply {
                addProperty("model", model)
                addProperty("max_tokens", maxTokens)
                temperature?.let { addProperty("temperature", it) }
                responseFormat?.let { add("response_format", it) }
                provider?.let { add("provider", it) }
                add("messages", messages.toJsonArray())
                add(
                    "reasoning",
                    JsonObject().apply {
                        reasoningEffort?.let { addProperty("effort", it) }
                        addProperty("exclude", true)
                    },
                )
            }
        return Request
            .Builder()
            .url("$rootUrl/api/v1/chat/completions")
            .header("Authorization", "Bearer $apiKey")
            .post(body.toString().toRequestBody(JSON))
            .build()
    }

    /** One chat call; an Azure content refusal comes back as [AzureContentBlock] so the caller can reroute. */
    private suspend fun completeOnce(
        request: Request,
        model: String,
    ): OpenRouterChatCompletionResult =
        execute(request) { responseJson, httpCode ->
            val receipt = responseReceipt(responseJson, requestedModel = model)
            when {
                httpCode == 200 -> parseChatCompletion(responseJson, requestedModel = model)
                httpCode == 401 -> throw OpenRouterException("Invalid OpenRouter API key. Check Settings → AI Settings.", receipt, httpCode)
                httpCode == 402 -> throw OpenRouterException("OpenRouter reports insufficient credits for this API key.", receipt, httpCode)
                // Routing failures also land here; the detail distinguishes "model not found" from "no allowed providers".
                httpCode == 404 -> throw OpenRouterException(
                    "Model not found on OpenRouter: $model (${serverMessage(responseJson)})",
                    receipt,
                    httpCode,
                )
                httpCode == 429 -> throw OpenRouterException("OpenRouter rate limit reached. Try again in a moment.", receipt, httpCode)
                OpenRouterContentFilter.isBlocked(httpCode, responseJson) -> {
                    val provider = OpenRouterContentFilter.providerName(responseJson)
                    val azure = OpenRouterContentFilter.isAzure(provider, responseJson)
                    // Azure's refusal often leaves the provider unnamed; its wording identifies it.
                    val block = AiContentBlock(model, provider ?: AZURE.takeIf { azure }, AiModelRole.TEXT)
                    val exception = OpenRouterContentBlockedException(block, receipt)
                    throw if (azure) AzureContentBlock(exception) else exception
                }
                else -> throw httpFailure(responseJson, httpCode, model, receipt)
            }
        }

    /** Carries an Azure refusal out of [completeOnce] so [chatCompletion] can retry it once. */
    private class AzureContentBlock(
        val exception: OpenRouterContentBlockedException,
    ) : Exception(exception.message)

    /** Raw Decisions response so cover evidence selection can record each receipt and retry transient failures. */
    internal suspend fun submitDecisions(
        apiKey: String,
        body: JsonObject,
    ): Pair<JsonObject, Int> {
        val request =
            Request
                .Builder()
                .url("$rootUrl/api/alpha/decisions")
                .header("Authorization", "Bearer $apiKey")
                .post(body.toString().toRequestBody(JSON))
                .build()
        return decisionsClient.executeOpenRouterJson(request, 64_000L) { json, code -> json to code }
    }

    /** GET /api/v1/key — current usage and limit counters for [apiKey]. */
    suspend fun fetchCurrentKeyUsage(apiKey: String): OpenRouterKeyUsage {
        val request =
            Request
                .Builder()
                .url("$rootUrl/api/v1/key")
                .header("Authorization", "Bearer $apiKey")
                .get()
                .build()
        return execute(request) { responseJson, httpCode ->
            if (httpCode != 200) {
                when (httpCode) {
                    401 -> throw OpenRouterException("Invalid OpenRouter API key. Check Settings → AI Settings.")
                    else -> throw OpenRouterException(
                        "Could not load OpenRouter key usage (HTTP $httpCode): ${serverMessage(responseJson)}",
                    )
                }
            }
            val data = responseJson.getAsJsonObject("data") ?: responseJson
            OpenRouterKeyUsage(
                usage = data.decimalString("usage"),
                usageDaily = data.decimalString("usage_daily"),
                usageWeekly = data.decimalString("usage_weekly"),
                usageMonthly = data.decimalString("usage_monthly"),
                limit = data.decimalString("limit"),
                limitRemaining = data.decimalString("limit_remaining"),
                limitReset = data.scalarString("limit_reset"),
            )
        }
    }

    /**
     * GET /api/v1/models — public catalog, no auth required. Used by the text-model pickers. Models
     * that can emit images or audio are dropped: every chat caller here expects text back.
     */
    suspend fun fetchModels(): List<OpenRouterModel> =
        fetchCatalog("$rootUrl/api/v1/models")
            .filter { isTextOutputModel(it) }
            .also { cachedModels = it }

    /** GET /api/v1/models?output_modalities=decisions — typed-judgment models for the Decisions API. */
    suspend fun fetchDecisionModels(): List<OpenRouterModel> = fetchCatalog("$rootUrl/api/v1/models?output_modalities=$DECISIONS_MODALITY")

    private suspend fun fetchCatalog(url: String): List<OpenRouterModel> {
        val request =
            Request
                .Builder()
                .url(url)
                .get()
                .build()
        return execute(request) { responseJson, httpCode ->
            if (httpCode != 200) throw OpenRouterException("Could not load the OpenRouter model list (HTTP $httpCode).")
            val data = responseJson.getAsJsonArray("data")

            // A 200 with no list must fail loudly; the pickers cache successes, so a silent empty sticks for the process.
            if (data == null || data.size() == 0) {
                throw OpenRouterException("OpenRouter returned an empty model list. Try again in a moment.")
            }
            data
                .mapNotNull { element ->
                    val model = element.asJsonObject
                    val id = model.string("id") ?: return@mapNotNull null
                    val pricing = model.getAsJsonObject("pricing")
                    OpenRouterModel(
                        id = id,
                        name = model.string("name") ?: id,
                        promptPricePerToken = pricing?.string("prompt"),
                        completionPricePerToken = pricing?.string("completion"),
                        contextLength = model.longValue("context_length"),
                        maxCompletionTokens = model.getAsJsonObject("top_provider")?.longValue("max_completion_tokens"),
                        supportedParameters = model.chatSupportedParameters(),
                        reasoning = model.reasoningOptions(),
                        outputModalities =
                            model
                                .getAsJsonObject("architecture")
                                ?.getAsJsonArray("output_modalities")
                                ?.mapNotNull { it.takeIf { value -> value.isJsonPrimitive }?.asString }
                                .orEmpty(),
                    )
                }.sortedBy { it.id }
        }
    }

    /** POST /api/v1/images; sends only the optional params the model supports, so the API never rejects an unknown one. */
    suspend fun generateImage(
        apiKey: String,
        model: String,
        prompt: String,
        aspectRatio: String? = null,
        resolution: String? = null,
        quality: String? = null,
        outputFormat: String? = null,
    ): OpenRouterImage {
        val body =
            JsonObject().apply {
                addProperty("model", model)
                addProperty("prompt", prompt)
                aspectRatio?.let { addProperty("aspect_ratio", it) }
                resolution?.let { addProperty("resolution", it) }
                quality?.let { addProperty("quality", it) }
                outputFormat?.let { addProperty("output_format", it) }
            }
        val request =
            Request
                .Builder()
                .url("$rootUrl/api/v1/images")
                .header("Authorization", "Bearer $apiKey")
                .post(body.toString().toRequestBody(JSON))
                .build()
        // Image JSON carries base64 bytes; give it the deliberately larger body budget.
        return execute(request, MAX_IMAGE_JSON_BODY_BYTES) { responseJson, httpCode ->
            if (httpCode != 200) throw imageFailure(responseJson, httpCode, model)
            parseImage(responseJson, model)
        }
    }

    /** GET /api/v1/images/models — public image-model catalog, no auth required. Used by the cover model picker. */
    suspend fun fetchImageModels(): List<OpenRouterImageModel> {
        val request =
            Request
                .Builder()
                .url("$rootUrl/api/v1/images/models")
                .get()
                .build()
        return execute(request) { responseJson, httpCode ->
            if (httpCode != 200) throw OpenRouterException("Could not load the OpenRouter image model list (HTTP $httpCode).")
            val data = responseJson.getAsJsonArray("data")

            // A 200 with no list must fail loudly; the picker caches successes, so a silent empty sticks for the process.
            if (data == null || data.size() == 0) {
                throw OpenRouterException("OpenRouter returned an empty image model list. Try again in a moment.")
            }
            data
                .mapNotNull { element ->
                    val model = element.asJsonObject
                    val id = model.string("id") ?: return@mapNotNull null
                    OpenRouterImageModel(
                        id = id,
                        name = model.string("name") ?: id,
                        supportedParameters = model.imageSupportedParameters(),
                    )
                }.sortedBy { it.id }
        }
    }

    private suspend fun <T> execute(
        request: Request,
        maxBodyBytes: Long = MAX_JSON_BODY_BYTES,
        parse: (JsonObject, Int) -> T,
    ): T = client.executeOpenRouterJson(request, maxBodyBytes, parse)

    private fun parseChatCompletion(
        responseJson: JsonObject,
        requestedModel: String,
    ): OpenRouterChatCompletionResult {
        val receipt = responseReceipt(responseJson, requestedModel)
        val choice = responseJson.getAsJsonArray("choices")?.firstOrNull()?.asJsonObject
        val content =
            choice
                ?.getAsJsonObject("message")
                ?.string("content")
                ?.trim()
                .orEmpty()
        val finishReason = choice?.string("finish_reason")
        if (OpenRouterContentFilter.isBlockedFinish(finishReason)) {
            throw OpenRouterContentBlockedException(
                AiContentBlock(requestedModel, responseJson.string("provider"), AiModelRole.TEXT),
                receipt,
            )
        }
        if (content.isEmpty() && finishReason != "length") {
            throw OpenRouterEmptyCompletionException(
                "The model returned an empty description. Try again or pick a different model.",
                receipt = receipt,
            )
        }
        return OpenRouterChatCompletionResult(
            content = content,
            receipt = receipt,
            finishReason = finishReason,
        )
    }

    /** The friendly [OpenRouterException] for a failed image call; the caller throws it. */
    private fun imageFailure(
        responseJson: JsonObject,
        httpCode: Int,
        model: String,
    ): OpenRouterException =
        when (httpCode) {
            401 -> OpenRouterException("Invalid OpenRouter API key. Check Settings → AI Settings.", responseReceipt(responseJson, model))
            402 -> OpenRouterException("OpenRouter reports insufficient credits for this API key.", responseReceipt(responseJson, model))
            404 -> OpenRouterException("Model not found on OpenRouter: $model", responseReceipt(responseJson, model))
            429 -> OpenRouterException("OpenRouter rate limit reached. Try again in a moment.", responseReceipt(responseJson, model))
            else ->
                if (OpenRouterContentFilter.isBlocked(httpCode, responseJson)) {
                    OpenRouterContentBlockedException(
                        AiContentBlock(model, OpenRouterContentFilter.providerName(responseJson), AiModelRole.IMAGE),
                        responseReceipt(responseJson, model),
                    )
                } else {
                    httpFailure(responseJson, httpCode, model, responseReceipt(responseJson, model))
                }
        }

    /** Any other failed call, naming the model and the upstream provider so a log alone says where it failed. */
    private fun httpFailure(
        responseJson: JsonObject,
        httpCode: Int,
        model: String,
        receipt: OpenRouterResponseReceipt,
    ): OpenRouterException {
        val provider = OpenRouterContentFilter.providerName(responseJson)?.let { ", provider $it" }.orEmpty()
        return OpenRouterException(
            "OpenRouter request failed (HTTP $httpCode, $model$provider): ${serverMessage(responseJson)}",
            receipt,
            httpCode,
        )
    }

    private fun parseImage(
        responseJson: JsonObject,
        model: String,
    ): OpenRouterImage {
        val receipt = responseReceipt(responseJson, requestedModel = model)
        val image =
            responseJson
                .getAsJsonArray("data")
                ?.firstOrNull()
                ?.takeIf { it.isJsonObject }
                ?.asJsonObject
        val base64 =
            image
                ?.string("b64_json")
                ?.takeIf { it.isNotBlank() }
                ?: throw OpenRouterException("$model returned no image. Try again or pick a different model.", receipt)
        // One throw covers both an undecodable payload and a zero-byte decode.
        val bytes =
            runCatching { Base64.getDecoder().decode(base64) }.getOrNull()?.takeIf { it.isNotEmpty() }
                ?: throw OpenRouterException("$model returned an unreadable image. Try again or pick a different model.", receipt)
        return OpenRouterImage(
            bytes = bytes,
            mediaType = image.string("media_type"),
            receipt = receipt,
        )
    }

    /** Parses receipt fields without routing provider decimals through floating-point arithmetic. */
    private fun responseReceipt(
        responseJson: JsonObject,
        requestedModel: String,
    ): OpenRouterResponseReceipt {
        val usage = responseJson.getAsJsonObject("usage")
        val completionDetails = usage?.getAsJsonObject("completion_tokens_details")
        val promptDetails = usage?.getAsJsonObject("prompt_tokens_details")
        val costDetails = usage?.getAsJsonObject("cost_details")
        return OpenRouterResponseReceipt(
            generationId = responseJson.scalarString("id"),
            model = responseJson.scalarString("model") ?: requestedModel,
            promptTokens = usage?.longValue("prompt_tokens"),
            completionTokens = usage?.longValue("completion_tokens"),
            totalTokens = usage?.longValue("total_tokens"),
            reasoningTokens = usage?.longValue("reasoning_tokens") ?: completionDetails?.longValue("reasoning_tokens"),
            cachedTokens =
                usage?.longValue("cached_tokens")
                    ?: promptDetails?.longValue("cached_tokens")
                    ?: promptDetails?.longValue("cache_read_input_tokens"),
            costUsd =
                usage?.decimalString("cost")
                    ?: costDetails?.decimalString("total_cost")
                    ?: costDetails?.decimalString("upstream_inference_cost"),
        )
    }

    /** The error's message; OpenRouter's generic "Provider returned error" is followed by the provider's own body. */
    private fun serverMessage(responseJson: JsonObject): String {
        val error = responseJson.get("error")?.takeIf { it.isJsonObject }?.asJsonObject
        val message = error?.string("message")?.takeIf { it.isNotBlank() }
        val raw = OpenRouterContentFilter.rawDetail(error?.get("metadata")?.takeIf { it.isJsonObject }?.asJsonObject)
        return when {
            message == null -> raw ?: "no error detail"
            raw == null || raw in message -> message
            else -> "$message: $raw"
        }
    }

    /** Returns a string-valued JSON primitive, including numeric primitives without Double conversion. */
    private fun JsonObject.scalarString(key: String): String? {
        val primitive = get(key)?.takeIf { it.isJsonPrimitive && !it.isJsonNull }?.asJsonPrimitive ?: return null
        if (!primitive.isString && !primitive.isNumber) return null
        return primitive.asString
    }

    private fun JsonObject.string(key: String): String? = get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    private fun JsonObject.decimalString(key: String): String? = scalarString(key)

    private fun JsonObject.longValue(key: String): Long? = scalarString(key)?.toLongOrNull()

    private fun List<OpenRouterMessage>.toJsonArray(): JsonArray =
        JsonArray().apply {
            this@toJsonArray.forEach { message ->
                add(
                    JsonObject().apply {
                        addProperty("role", message.role)
                        addProperty("content", message.content)
                    },
                )
            }
        }

    companion object {
        internal const val PRODUCTION_BASE_URL = "https://openrouter.ai"
        private const val AZURE = "Azure"

        /** Provider routing that skips Azure; built fresh per call because Gson objects are mutable. */
        private val EXCLUDE_AZURE: JsonObject
            get() = JsonObject().apply { add("ignore", JsonArray().apply { add("azure") }) }
        private const val DECISIONS_MODALITY = "decisions"

        /** Unknown modalities stay listed (older catalog shape); anything beyond text is excluded. */
        internal fun isTextOutputModel(model: OpenRouterModel): Boolean = model.outputModalities.all { it == "text" }

        private val JSON = "application/json; charset=utf-8".toMediaType()

        internal fun defaultClient(): OkHttpClient =
            OkHttpClient
                .Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                // Image generation can exceed 90s; keep the read budget generous.
                .readTimeout(180, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .build()
    }
}

/**
 * The request parameters an image model supports, mapped to each parameter's allowed values
 * when the catalog enumerates them. The image catalog ships each parameter as a map entry
 * (`"aspect_ratio": {"type": "enum", "values": [...]}`) — so the parameter names are the map's
 * keys, NOT a string array (treating it as an array was a release bug: Gson's
 * [JsonObject.getAsJsonArray] casts, so every fetch crashed). The values matter as much as the
 * names: many models accept a parameter with a narrower enum than the endpoint's global one
 * (e.g. recraft models offer `3:4` but not `2:3`), and an out-of-enum value is rejected. A
 * plain string array is also accepted for forward compatibility; spec entries without a
 * `values` array mean the parameter is accepted but unconstrained.
 */
internal fun JsonObject.imageSupportedParameters(): Map<String, List<String>?> {
    val member = get("supported_parameters") ?: return emptyMap()
    return when {
        member.isJsonObject ->
            member.asJsonObject.entrySet().associate { (name, spec) ->
                name to spec.enumeratedValues()
            }
        member.isJsonArray ->
            member
                .asJsonArray
                .mapNotNull { parameter -> parameter.takeIf { it.isJsonPrimitive }?.asString }
                .associateWith { null }
        else -> emptyMap()
    }
}

internal fun JsonElement.enumeratedValues(): List<String>? =
    takeIf { it.isJsonObject }
        ?.asJsonObject
        ?.get("values")
        ?.takeIf { it.isJsonArray }
        ?.asJsonArray
        ?.mapNotNull { value -> value.takeIf { it.isJsonPrimitive }?.asString }
        ?.takeIf { it.isNotEmpty() }

/**
 * The request parameters a chat model supports. The chat catalog reports a plain string array;
 * a map-shaped entry (the image catalog's format) degrades to its keys for forward compatibility.
 */
internal fun JsonObject.chatSupportedParameters(): List<String> {
    val member = get("supported_parameters") ?: return emptyList()
    return when {
        member.isJsonArray ->
            member.asJsonArray.mapNotNull { parameter ->
                parameter.takeIf { it.isJsonPrimitive }?.asString
            }
        member.isJsonObject -> member.asJsonObject.keySet().toList()
        else -> emptyList()
    }
}

internal fun JsonObject.reasoningOptions(): OpenRouterReasoningOptions? {
    val options = get("reasoning")?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
    val efforts = options.get("supported_efforts")
    return OpenRouterReasoningOptions(
        supportedEfforts =
            when {
                efforts == null -> emptyList()
                efforts.isJsonNull -> null
                efforts.isJsonArray -> efforts.asJsonArray.mapNotNull { it.takeIf { it.isJsonPrimitive }?.asString }
                else -> emptyList()
            },
        mandatory = options.get("mandatory")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean == true,
    )
}
