package com.wechatbot.local.tools

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

data class FetchedWebPage(
    val url: String,
    val title: String,
    val content: String
) {
    fun formatForPrompt(maxChars: Int = 3200): String {
        val safeUrl = url.replace("\"", "'")
        val safeTitle = title.replace("\"", "'").ifBlank { "无标题网页" }
        return buildString {
            append("<web_page_content url=\"").append(safeUrl)
                .append("\" title=\"").append(safeTitle).append("\">\n")
            append(content.trim().take(maxChars))
            append("\n</web_page_content>")
        }
    }
}

object UrlFetcher {

    private const val MAX_BODY_BYTES = 600_000
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 15; Pixel) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private val urlInTextRegex = Regex("""https?://[^\s<>"'\]）】」]+""", RegexOption.IGNORE_CASE)
    private val titleTagRegex = Regex("""<title\b[^>]*>([\s\S]*?)</title>""", RegexOption.IGNORE_CASE)
    private val articleTagRegex = Regex("""<(?:article|main)\b[^>]*>([\s\S]*?)</(?:article|main)>""", RegexOption.IGNORE_CASE)
    private val noisySectionRegex = Regex(
        """<(script|style|noscript|svg|iframe|nav|footer|header|aside)\b[^>]*>[\s\S]*?</\1>""",
        RegexOption.IGNORE_CASE
    )
    private val commentRegex = Regex("""<!--[\s\S]*?-->""")
    private val blockBreakRegex = Regex("""</?(?:p|div|br|li|tr|h[1-6]|section|blockquote)\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val anyTagRegex = Regex("""<[^>]+>""")
    private val numericEntityRegex = Regex("""&#(\d+);""")
    private val hexEntityRegex = Regex("""&#x([0-9a-fA-F]+);""")
    private val multiSpaceRegex = Regex("""[ \t\u000B\u000C]+""")
    private val multiNewlineRegex = Regex("""\n{3,}""")

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    fun extractFirstUrl(text: String): String? {
        val raw = urlInTextRegex.find(text)?.value ?: return null
        return raw.trimEnd('.', ',', ';', '!', '?', '。', '，', '；', '！', '？', ')')
    }

    fun isSafePublicUrl(rawUrl: String): Boolean {
        val parsed = rawUrl.trim().toHttpUrlOrNull() ?: return false
        if (parsed.scheme != "https" && parsed.scheme != "http") return false
        val host = parsed.host.lowercase(Locale.ROOT)
        if (host.isEmpty() || host == "localhost" || host == "::1" || host.endsWith(".local")) return false
        if (host.startsWith("127.") ||
            host.startsWith("10.") ||
            host.startsWith("192.168.") ||
            host.startsWith("169.254.") ||
            host == "0.0.0.0"
        ) {
            return false
        }
        val match172 = Regex("""^172\.(\d+)\.""").find(host)
        if (match172 != null) {
            val secondOctet = match172.groupValues[1].toIntOrNull() ?: 0
            if (secondOctet in 16..31) return false
        }
        return true
    }

    suspend fun fetch(rawUrl: String, maxChars: Int = 3400): Result<FetchedWebPage> {
        val cleanUrl = rawUrl.trim()
        if (!isSafePublicUrl(cleanUrl)) {
            return Result.failure(IllegalArgumentException("仅允许抓取合法的公网 http/https 链接"))
        }

        val request = Request.Builder()
            .url(cleanUrl)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "text/html,text/plain,application/json;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
            .get()
            .build()

        return suspendCancellableCoroutine { continuation ->
            val call = httpClient.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }

            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) {
                        continuation.resume(Result.failure(IOException("网页抓取失败: ${e.message ?: e.javaClass.simpleName}", e)))
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { resp ->
                        if (!continuation.isActive) return
                        if (!resp.isSuccessful) {
                            continuation.resume(Result.failure(IOException("网页返回 HTTP ${resp.code}")))
                            return
                        }
                        val contentType = resp.header("Content-Type").orEmpty().lowercase(Locale.ROOT)
                        if (contentType.isNotEmpty() &&
                            !contentType.contains("text/") &&
                            !contentType.contains("html") &&
                            !contentType.contains("json") &&
                            !contentType.contains("xml")
                        ) {
                            continuation.resume(Result.failure(IllegalStateException("不支持抓取非文本内容类型: $contentType")))
                            return
                        }

                        val rawBody = try {
                            val source = resp.body?.source()
                            if (source == null) {
                                ""
                            } else {
                                source.request(MAX_BODY_BYTES.toLong())
                                val buffer = source.buffer.clone()
                                val bytes = buffer.readByteArray(minOf(buffer.size, MAX_BODY_BYTES.toLong()))
                                String(bytes, Charsets.UTF_8)
                            }
                        } catch (e: Exception) {
                            continuation.resume(Result.failure(IOException("读取网页内容失败: ${e.message}", e)))
                            return
                        }

                        val page = extractReadablePage(cleanUrl, rawBody, maxChars)
                        if (page.content.isBlank()) {
                            continuation.resume(Result.failure(IllegalStateException("该网页未能提取出有效文本正文（可能依赖前端动态渲染或需要登录）")))
                        } else {
                            continuation.resume(Result.success(page))
                        }
                    }
                }
            })
        }
    }

    internal fun extractReadablePage(url: String, rawHtmlOrText: String, maxChars: Int = 3400): FetchedWebPage {
        val trimmed = rawHtmlOrText.trim()
        if (!trimmed.contains('<')) {
            return FetchedWebPage(
                url = url,
                title = url,
                content = trimmed.take(maxChars)
            )
        }

        val title = titleTagRegex.find(trimmed)
            ?.groupValues?.getOrNull(1)
            ?.let { decodeEntities(anyTagRegex.replace(it, "")) }
            ?.replace(multiSpaceRegex, " ")
            ?.trim()
            .orEmpty()

        val withoutNoise = commentRegex.replace(noisySectionRegex.replace(trimmed, " "), " ")
        val primaryHtml = articleTagRegex.find(withoutNoise)
            ?.groupValues?.getOrNull(1)
            ?.takeIf { stripTagsToText(it).length >= 160 }
            ?: withoutNoise

        val readableText = stripTagsToText(primaryHtml).take(maxChars)
        return FetchedWebPage(
            url = url,
            title = title.ifBlank { url },
            content = readableText
        )
    }

    private fun stripTagsToText(html: String): String {
        val withBreaks = blockBreakRegex.replace(html, "\n")
        val noTags = anyTagRegex.replace(withBreaks, "")
        val decoded = decodeEntities(noTags)
        return decoded
            .lines()
            .map { multiSpaceRegex.replace(it, " ").trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
            .replace(multiNewlineRegex, "\n\n")
            .trim()
    }

    private fun decodeEntities(input: String): String {
        var text = input
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&#39;", "'")
            .replace("&nbsp;", " ")
        text = numericEntityRegex.replace(text) { m ->
            val code = m.groupValues[1].toIntOrNull()
            if (code != null && code in 32..0x10FFFF) String(Character.toChars(code)) else " "
        }
        text = hexEntityRegex.replace(text) { m ->
            val code = m.groupValues[1].toIntOrNull(16)
            if (code != null && code in 32..0x10FFFF) String(Character.toChars(code)) else " "
        }
        return text
    }
}
