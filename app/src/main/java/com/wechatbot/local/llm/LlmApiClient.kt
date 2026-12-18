package com.wechatbot.local.llm

import com.wechatbot.local.config.BotConfig
import com.wechatbot.local.memory.ChatMessage
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

data class LlmUsage(
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val cachedTokens: Int = 0
) {
    val cacheHitPercent: Int
        get() = if (promptTokens > 0 && cachedTokens > 0) {
            ((cachedTokens * 100.0) / promptTokens).toInt().coerceIn(0, 100)
        } else {
            0
        }

    fun formatLogSummary(): String {
        if (promptTokens <= 0 && completionTokens <= 0) return ""
        return if (cachedTokens > 0) {
            "prompt=${promptTokens}t, KV命中=${cachedTokens}t(${cacheHitPercent}%), out=${completionTokens}t"
        } else {
            "prompt=${promptTokens}t, KV命中=0t, out=${completionTokens}t"
        }
    }
}

data class ImageAttachment(
    val mimeType: String = "image/jpeg",
    val base64Data: String,
    val width: Int = 0,
    val height: Int = 0,
    val detail: String = "high"
) {
    fun toDataUri(): String = "data:$mimeType;base64,$base64Data"
}

data class LlmReply(
    val content: String,
    val usage: LlmUsage = LlmUsage()
)

object LlmApiClient {

    private const val MAX_CHAT_ATTEMPTS = 4
    private val RETRY_BACKOFF_MS = longArrayOf(2_000L, 5_000L, 10_000L)

    private class HttpStatusException(
        val code: Int,
        message: String
    ) : IllegalStateException(message)

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    // Dedicated HTTP/1.1 no-keepalive fallback client to recover cleanly from stale HTTP/2
    // streams or transparent proxy "connection closed" resets after long overnight idle windows.
    private val http1FallbackClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
        .retryOnConnectionFailure(true)
        .build()

    fun isRetryableHttpCode(code: Int): Boolean {
        return code == 408 || code == 429 || code in 500..599
    }

    internal fun shouldUseHttp1Fallback(
        attempt: Int,
        lastError: Throwable?,
        freshConnection: Boolean
    ): Boolean {
        if (attempt >= 3) return true
        if (attempt >= 2 && lastError is IOException) return true
        return freshConnection && attempt >= 2
    }

    fun normalizeEndpointUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return ""
        val clean = trimmed.trimEnd('/')
        if (clean.endsWith("/chat/completions", ignoreCase = true)) {
            return clean
        }
        if (clean.endsWith("/v1", ignoreCase = true)) {
            return "$clean/chat/completions"
        }
        val parsed = clean.toHttpUrlOrNull()
        if (parsed != null && (parsed.encodedPath == "/" || parsed.encodedPath.isEmpty())) {
            return "$clean/v1/chat/completions"
        }
        return trimmed
    }

    fun deriveModelsUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return ""
        val clean = trimmed.trimEnd('/')
        return when {
            clean.endsWith("/chat/completions", ignoreCase = true) ->
                clean.dropLast("/chat/completions".length) + "/models"

            clean.endsWith("/models", ignoreCase = true) ->
                clean

            clean.endsWith("/v1", ignoreCase = true) ->
                "$clean/models"

            else ->
                "$clean/v1/models"
        }
    }

    suspend fun chatCompletion(
        config: BotConfig,
        history: List<ChatMessage>,
        userPrompt: String,
        freshConnection: Boolean = false,
        enableServerWebSearch: Boolean = config.webSearchEnabled,
        onRetry: ((attempt: Int, maxAttempts: Int, reason: String) -> Unit)? = null
    ): Result<String> {
        return chatCompletionWithUsage(
            config = config,
            history = history,
            userPrompt = userPrompt,
            freshConnection = freshConnection,
            enableServerWebSearch = enableServerWebSearch,
            onRetry = onRetry
        ).map { it.content }
    }

    suspend fun chatCompletionWithUsage(
        config: BotConfig,
        history: List<ChatMessage>,
        userPrompt: String,
        userImages: List<ImageAttachment> = emptyList(),
        freshConnection: Boolean = false,
        preferHttp1: Boolean = false,
        enableServerWebSearch: Boolean = config.webSearchEnabled,
        maxAttempts: Int = MAX_CHAT_ATTEMPTS,
        temperature: Double = 0.7,
        onRetry: ((attempt: Int, maxAttempts: Int, reason: String) -> Unit)? = null
    ): Result<LlmReply> {
        val apiKey = config.apiKey.trim()
        if (apiKey.isEmpty()) {
            return Result.failure(IllegalStateException("未配置 API Key"))
        }

        val model = config.modelName.trim()
        if (model.isEmpty()) {
            return Result.failure(IllegalStateException("未配置 Model Name"))
        }

        val endpoint = normalizeEndpointUrl(config.apiBaseUrl)
        if (!endpoint.startsWith("https://", ignoreCase = true) || endpoint.toHttpUrlOrNull() == null) {
            return Result.failure(IllegalArgumentException("API URL 无效，必须为合法的 https:// 地址"))
        }

        var includeWebSearch = enableServerWebSearch
        var includeStreamOptions = true
        var lastResult: Result<LlmReply> = Result.failure(IllegalStateException("未知请求错误"))
        var lastError: Throwable? = null
        if (freshConnection) {
            httpClient.connectionPool.evictAll()
        }

        val effectiveMaxAttempts = maxAttempts.coerceIn(1, MAX_CHAT_ATTEMPTS)
        var attempt = 1
        var compatDowngrades = 0
        while (attempt <= effectiveMaxAttempts) {
            val payloadJson = buildRequestPayload(
                model = model,
                systemPrompt = config.systemPrompt.trim(),
                history = history,
                userPrompt = userPrompt,
                userImages = userImages,
                enableStream = true,
                includeStreamOptions = includeStreamOptions,
                enableServerWebSearch = includeWebSearch,
                temperature = temperature
            ).toString()

            val useFresh = freshConnection || attempt > 1
            val useHttp1 = preferHttp1 || shouldUseHttp1Fallback(attempt, lastError, freshConnection)
            if (useFresh) {
                httpClient.connectionPool.evictAll()
            }

            val requestBuilder = Request.Builder()
                .url(endpoint)
                .header("Authorization", "Bearer $apiKey")
                .header("Content-Type", "application/json; charset=utf-8")
                .header("Accept", "text/event-stream, application/json")
                .post(payloadJson.toRequestBody(jsonMediaType))
            if (useFresh || useHttp1) {
                requestBuilder.header("Connection", "close")
            }

            val client = if (useHttp1) http1FallbackClient else httpClient
            val result = executeStreamingChatRequest(requestBuilder.build(), client)
            if (result.isSuccess) return result

            lastResult = result
            val err = result.exceptionOrNull()
            lastError = err

            // Compatibility safeguard: if a third-party proxy/model rejects web_search_options
            // or stream_options with HTTP 400/422, automatically downgrade and retry immediately.
            if (err is HttpStatusException && (err.code == 400 || err.code == 422) && compatDowngrades < 2) {
                val msgLower = err.message.orEmpty().lowercase()
                if (includeWebSearch &&
                    (msgLower.contains("web_search") || msgLower.contains("unknown") || msgLower.contains("unsupported") || !includeStreamOptions)
                ) {
                    includeWebSearch = false
                    compatDowngrades++
                    onRetry?.invoke(attempt, effectiveMaxAttempts, "当前模型不支持 web_search_options，自动兼容降级")
                    continue
                }
                if (includeStreamOptions) {
                    includeStreamOptions = false
                    compatDowngrades++
                    onRetry?.invoke(attempt, effectiveMaxAttempts, "接口不支持 stream_options，自动兼容降级")
                    continue
                }
            }

            val retryable = when (err) {
                is IOException -> true
                is HttpStatusException -> isRetryableHttpCode(err.code)
                else -> false
            }

            if (!retryable || attempt >= effectiveMaxAttempts) {
                break
            }

            val backoffMs = RETRY_BACKOFF_MS.getOrElse(attempt - 1) { 10_000L }
            onRetry?.invoke(attempt + 1, effectiveMaxAttempts, err?.message ?: "网络波动")
            delay(backoffMs)
            attempt++
        }
        return lastResult
    }

    suspend fun fetchModels(apiBaseUrl: String, apiKey: String): Result<List<String>> {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            return Result.failure(IllegalStateException("未配置 API Key"))
        }

        val modelsUrl = deriveModelsUrl(apiBaseUrl)
        if (!modelsUrl.startsWith("https://", ignoreCase = true) || modelsUrl.toHttpUrlOrNull() == null) {
            return Result.failure(IllegalArgumentException("API URL 无效，必须为合法的 https:// 地址"))
        }

        val request = Request.Builder()
            .url(modelsUrl)
            .header("Authorization", "Bearer $cleanKey")
            .get()
            .build()

        return executeRequest(request, ::parseModelsList)
    }

    internal fun buildRequestPayload(
        model: String,
        systemPrompt: String,
        history: List<ChatMessage>,
        userPrompt: String,
        userImages: List<ImageAttachment> = emptyList(),
        enableStream: Boolean = true,
        includeStreamOptions: Boolean = true,
        enableServerWebSearch: Boolean = false,
        temperature: Double = 0.7
    ): JSONObject {
        val messagesArray = JSONArray()
        if (systemPrompt.isNotEmpty()) {
            messagesArray.put(
                JSONObject()
                    .put("role", "system")
                    .put("content", systemPrompt)
            )
        }
        for (message in history) {
            messagesArray.put(
                JSONObject()
                    .put("role", message.role)
                    .put("content", message.content)
            )
        }
        if (userImages.isEmpty()) {
            messagesArray.put(
                JSONObject()
                    .put("role", "user")
                    .put("content", userPrompt)
            )
        } else {
            val contentParts = JSONArray()
            if (userPrompt.isNotEmpty()) {
                contentParts.put(
                    JSONObject()
                        .put("type", "text")
                        .put("text", userPrompt)
                )
            }
            for (img in userImages) {
                val imageUrlObj = JSONObject()
                    .put("url", img.toDataUri())
                if (img.detail.isNotBlank()) {
                    imageUrlObj.put("detail", img.detail)
                }
                contentParts.put(
                    JSONObject()
                        .put("type", "image_url")
                        .put("image_url", imageUrlObj)
                )
            }
            messagesArray.put(
                JSONObject()
                    .put("role", "user")
                    .put("content", contentParts)
            )
        }

        val payload = JSONObject()
            .put("model", model)
            .put("messages", messagesArray)
            .put("temperature", temperature)
        if (enableStream) {
            payload.put("stream", true)
            if (includeStreamOptions) {
                payload.put("stream_options", JSONObject().put("include_usage", true))
            }
        }
        if (enableServerWebSearch) {
            payload.put("web_search_options", JSONObject())
        }
        return payload
    }

    private suspend fun executeStreamingChatRequest(
        request: Request,
        client: OkHttpClient = httpClient
    ): Result<LlmReply> =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }

            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!continuation.isActive) return
                    val msg = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                    continuation.resume(Result.failure(IOException("网络请求失败: $msg", e)))
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { resp ->
                        if (!continuation.isActive) return
                        if (!resp.isSuccessful) {
                            val errBody = try {
                                resp.body?.string().orEmpty()
                            } catch (_: IOException) {
                                ""
                            }
                            val detail = extractErrorMessage(errBody)
                            continuation.resume(
                                Result.failure(
                                    HttpStatusException(resp.code, "HTTP ${resp.code}: $detail")
                                )
                            )
                            return
                        }

                        val contentType = resp.header("Content-Type").orEmpty().lowercase()
                        val body = resp.body
                        if (body == null) {
                            continuation.resume(Result.failure(IllegalStateException("模型返回空响应体")))
                            return
                        }

                        if (contentType.contains("text/event-stream")) {
                            val parsed = try {
                                body.charStream().buffered().use { reader ->
                                    parseSseReader(reader)
                                }
                            } catch (e: IOException) {
                                Result.failure(IOException("流式读取中断: ${e.message ?: e.javaClass.simpleName}", e))
                            }
                            continuation.resume(parsed)
                        } else {
                            // Some OpenAI-compatible proxies ignore stream=true and return JSON directly.
                            val raw = try {
                                body.string()
                            } catch (e: IOException) {
                                continuation.resume(Result.failure(IOException("读取响应体失败: ${e.message}", e)))
                                return
                            }
                            if (raw.trimStart().startsWith("data:")) {
                                continuation.resume(parseSseLines(raw.lineSequence()))
                            } else {
                                continuation.resume(parseReplyWithUsage(raw))
                            }
                        }
                    }
                }
            })
        }

    private fun parseSseReader(reader: BufferedReader): Result<LlmReply> {
        val lines = generateSequence { reader.readLine() }
        return parseSseLines(lines)
    }

    internal fun parseSseLines(lines: Sequence<String>): Result<LlmReply> {
        val contentBuilder = StringBuilder()
        var usage = LlmUsage()
        var sawAnyDataChunk = false

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (!line.startsWith("data:")) continue
            val payload = line.removePrefix("data:").trim()
            if (payload.isEmpty()) continue
            if (payload == "[DONE]") break
            sawAnyDataChunk = true

            try {
                val obj = JSONObject(payload)
                obj.optJSONObject("error")?.let { errObj ->
                    val errMsg = errObj.optString("message", "").trim().ifEmpty { payload.take(160) }
                    return Result.failure(IllegalStateException("流式响应报错: $errMsg"))
                }
                obj.optJSONObject("usage")?.let { u ->
                    val parsed = parseUsage(u)
                    if (parsed.promptTokens > 0 || parsed.completionTokens > 0) {
                        usage = parsed
                    }
                }
                val choices = obj.optJSONArray("choices")
                if (choices != null && choices.length() > 0) {
                    val first = choices.optJSONObject(0)
                    val delta = first?.optJSONObject("delta")
                    if (delta != null && !delta.isNull("content")) {
                        val piece = delta.optString("content", "")
                        if (piece.isNotEmpty()) {
                            contentBuilder.append(piece)
                        }
                    } else if (delta == null) {
                        // Fallback for non-delta final chunk format.
                        val msg = first?.optJSONObject("message")
                        if (msg != null && !msg.isNull("content")) {
                            val piece = msg.optString("content", "")
                            if (piece.isNotEmpty()) contentBuilder.append(piece)
                        }
                    }
                }
            } catch (_: Exception) {
                // Ignore malformed keepalive comment frames.
            }
        }

        val finalContent = contentBuilder.toString().trim()
        if (finalContent.isEmpty()) {
            return Result.failure(
                IllegalStateException(
                    if (sawAnyDataChunk) "模型流式响应未返回有效文本" else "流式响应为空"
                )
            )
        }
        return Result.success(LlmReply(content = finalContent, usage = usage))
    }

    private suspend fun <T> executeRequest(
        request: Request,
        parser: (String) -> Result<T>,
        client: OkHttpClient = httpClient
    ): Result<T> =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }

            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!continuation.isActive) return
                    val msg = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                    continuation.resume(Result.failure(IOException("网络请求失败: $msg", e)))
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { resp ->
                        if (!continuation.isActive) return
                        val bodyString = try {
                            resp.body?.string().orEmpty()
                        } catch (e: IOException) {
                            continuation.resume(Result.failure(IOException("读取响应体失败: ${e.message}", e)))
                            return
                        }

                        if (!resp.isSuccessful) {
                            val detail = extractErrorMessage(bodyString)
                            continuation.resume(
                                Result.failure(
                                    HttpStatusException(resp.code, "HTTP ${resp.code}: $detail")
                                )
                            )
                            return
                        }

                        continuation.resume(parser(bodyString))
                    }
                }
            })
        }

    private fun extractErrorMessage(bodyString: String): String {
        if (bodyString.isBlank()) return "无响应内容"
        return try {
            val json = JSONObject(bodyString)
            val errObj = json.optJSONObject("error")
            val message = errObj?.optString("message").orEmpty().trim()
            if (message.isNotEmpty()) {
                message
            } else {
                bodyString.take(200)
            }
        } catch (_: Exception) {
            bodyString.take(200)
        }
    }

    internal fun parseReplyWithUsage(bodyString: String): Result<LlmReply> {
        if (bodyString.isBlank()) {
            return Result.failure(IllegalStateException("模型返回空响应"))
        }
        return try {
            val root = JSONObject(bodyString)
            val choices = root.optJSONArray("choices")
                ?: return Result.failure(IllegalStateException("响应缺少 choices 字段"))
            if (choices.length() == 0) {
                return Result.failure(IllegalStateException("响应 choices 数组为空"))
            }
            val firstChoice = choices.optJSONObject(0)
                ?: return Result.failure(IllegalStateException("choices[0] 格式无效"))
            val messageObj = firstChoice.optJSONObject("message")
                ?: return Result.failure(IllegalStateException("响应缺少 message 字段"))
            if (messageObj.isNull("content")) {
                return Result.failure(IllegalStateException("模型返回的 content 为 null"))
            }
            val content = messageObj.optString("content", "").trim()
            if (content.isEmpty()) {
                return Result.failure(IllegalStateException("模型返回内容为空白"))
            }

            val usage = parseUsage(root.optJSONObject("usage"))
            Result.success(LlmReply(content = content, usage = usage))
        } catch (e: Exception) {
            Result.failure(IllegalStateException("解析模型响应 JSON 失败: ${e.message}", e))
        }
    }

    private fun parseUsage(usageObj: JSONObject?): LlmUsage {
        if (usageObj == null) return LlmUsage()
        val promptTokens = usageObj.optInt("prompt_tokens", usageObj.optInt("input_tokens", 0))
            .coerceAtLeast(0)
        val completionTokens = usageObj.optInt("completion_tokens", usageObj.optInt("output_tokens", 0))
            .coerceAtLeast(0)

        val detailsCached = usageObj.optJSONObject("prompt_tokens_details")
            ?.optInt("cached_tokens", 0)
            ?: 0
        val deepseekCached = usageObj.optInt("prompt_cache_hit_tokens", 0)
        val anthropicCached = usageObj.optInt("cache_read_input_tokens", 0)
        val cachedTokens = listOf(detailsCached, deepseekCached, anthropicCached)
            .firstOrNull { it > 0 }
            ?: 0

        return LlmUsage(
            promptTokens = promptTokens,
            completionTokens = completionTokens,
            cachedTokens = cachedTokens
        )
    }

    private fun parseModelsList(bodyString: String): Result<List<String>> {
        if (bodyString.isBlank()) {
            return Result.failure(IllegalStateException("模型列表返回空响应"))
        }
        return try {
            val root = JSONObject(bodyString)
            val dataArray = root.optJSONArray("data")
                ?: return Result.failure(IllegalStateException("响应缺少 data 字段"))
            val models = ArrayList<String>(dataArray.length())
            for (i in 0 until dataArray.length()) {
                val id = dataArray.optJSONObject(i)?.optString("id", "")?.trim().orEmpty()
                if (id.isNotEmpty()) {
                    models.add(id)
                }
            }
            val uniqueSorted = models.distinct().sorted()
            if (uniqueSorted.isEmpty()) {
                Result.failure(IllegalStateException("未从接口获取到任何可用模型"))
            } else {
                Result.success(uniqueSorted)
            }
        } catch (e: Exception) {
            Result.failure(IllegalStateException("解析模型列表 JSON 失败: ${e.message}", e))
        }
    }
}
