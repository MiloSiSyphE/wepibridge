package com.wechatbot.local.tools

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

data class WebhookCallResult(
    val statusCode: Int,
    val responsePreview: String
)

object WebhookClient {

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()

    suspend fun invoke(
        webhook: WebhookConfig,
        groupName: String,
        payloadText: String
    ): Result<WebhookCallResult> {
        val url = webhook.url.trim()
        val parsed = url.toHttpUrlOrNull()
        if (parsed == null || !url.startsWith("https://", ignoreCase = true)) {
            return Result.failure(IllegalArgumentException("Webhook URL 必须为合法的 https:// 地址"))
        }

        val builder = Request.Builder()
        if (webhook.authHeaderName.isNotBlank() && webhook.authHeaderValue.isNotBlank()) {
            builder.header(webhook.authHeaderName.trim(), webhook.authHeaderValue.trim())
        }

        if (webhook.method.equals("GET", ignoreCase = true)) {
            val getUrl = parsed.newBuilder()
                .addQueryParameter("group", groupName)
                .addQueryParameter("payload", payloadText.take(600))
                .build()
            builder.url(getUrl).get()
        } else {
            val bodyJson = buildJsonPayload(webhook.name, groupName, payloadText)
            builder.url(parsed)
                .header("Content-Type", "application/json; charset=utf-8")
                .post(bodyJson.toRequestBody(jsonMediaType))
        }

        return suspendCancellableCoroutine { continuation ->
            val call = httpClient.newCall(builder.build())
            continuation.invokeOnCancellation { call.cancel() }

            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) {
                        continuation.resume(Result.failure(IOException("Webhook 调用失败: ${e.message}", e)))
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { resp ->
                        if (!continuation.isActive) return
                        val preview = try {
                            resp.body?.string().orEmpty().trim().take(500)
                        } catch (_: Exception) {
                            ""
                        }
                        if (!resp.isSuccessful) {
                            continuation.resume(
                                Result.failure(IOException("Webhook 返回 HTTP ${resp.code}: ${preview.take(180)}"))
                            )
                        } else {
                            continuation.resume(
                                Result.success(WebhookCallResult(resp.code, preview))
                            )
                        }
                    }
                }
            })
        }
    }

    internal fun buildJsonPayload(webhookName: String, groupName: String, payloadText: String): String {
        val clean = payloadText.trim()
        val root = JSONObject()
            .put("source", "wechatbot")
            .put("webhook", webhookName)
            .put("group", groupName)
            .put("timestamp", System.currentTimeMillis())

        if (clean.startsWith("{") && clean.endsWith("}")) {
            try {
                root.put("data", JSONObject(clean))
                root.put("text", clean)
                return root.toString()
            } catch (_: Exception) {
            }
        }
        root.put("text", clean)
        return root.toString()
    }
}
