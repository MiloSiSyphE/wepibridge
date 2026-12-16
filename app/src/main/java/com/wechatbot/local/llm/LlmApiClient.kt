package com.wechatbot.local.llm

import com.wechatbot.local.config.BotConfig
import com.wechatbot.local.memory.ChatMessage
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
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

data class LlmReply(
    val content: String,
    val usage: LlmUsage = LlmUsage()
)

object LlmApiClient {

    private const val MAX_CHAT_ATTEMPTS = 3
    private val RETRY_BACKOFF_MS = longArrayOf(1500L, 3000L)

    private class HttpStatusException(
        val code: Int,
        message: String
    ) : IllegalStateException(message)

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    fun isRetryableHttpCode(code: Int): Boolean {
        return code == 408 || code == 429 || code in 500..599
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
        onRetry: ((attempt: Int, maxAttempts: Int, reason: String) -> Unit)? = null
    ): Result<String> {
        return chatCompletionWithUsage(
            config = config,
            history = history,
            userPrompt = userPrompt,
            onRetry = onRetry
        ).map { it.content }
    }

    suspend fun chatCompletionWithUsage(
        config: BotConfig,
        history: List<ChatMessage>,
        userPrompt: String,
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

        val payloadJson = buildRequestPayload(
            model = model,
            systemPrompt = config.systemPrompt.trim(),
            history = history,
            userPrompt = userPrompt
        ).toString()

        var lastResult: Result<LlmReply> = Result.failure(IllegalStateException("未知请求错误"))
        for (attempt in 1..MAX_CHAT_ATTEMPTS) {
            val request = Request.Builder()
                .url(endpoint)
                .header("Authorization", "Bearer $apiKey")
                .header("Content-Type", "application/json; charset=utf-8")
                .post(payloadJson.toRequestBody(jsonMediaType))
                .build()

            val result = executeRequest(request, ::parseReplyWithUsage)
            if (result.isSuccess) return result

            lastResult = result
            val err = result.exceptionOrNull()
            val retryable = when (err) {
                is IOException -> true
                is HttpStatusException -> isRetryableHttpCode(err.code)
                else -> false
            }

            if (!retryable || attempt >= MAX_CHAT_ATTEMPTS) {
                break
            }

            val backoffMs = RETRY_BACKOFF_MS.getOrElse(attempt - 1) { 3000L }
            onRetry?.invoke(attempt + 1, MAX_CHAT_ATTEMPTS, err?.message ?: "网络波动")
            delay(backoffMs)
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

    private fun buildRequestPayload(
        model: String,
        systemPrompt: String,
        history: List<ChatMessage>,
        userPrompt: String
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
        messagesArray.put(
            JSONObject()
                .put("role", "user")
                .put("content", userPrompt)
        )

        return JSONObject()
            .put("model", model)
            .put("messages", messagesArray)
            .put("temperature", 0.7)
    }

    private suspend fun <T> executeRequest(
        request: Request,
        parser: (String) -> Result<T>
    ): Result<T> =
        suspendCancellableCoroutine { continuation ->
            val call = httpClient.newCall(request)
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
