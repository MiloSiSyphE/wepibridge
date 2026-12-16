package com.wechatbot.local.search

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

data class WebSearchItem(
    val title: String,
    val snippet: String,
    val url: String,
    val source: String = "",
    val publishedAt: String = ""
)

data class WebSearchResponse(
    val query: String,
    val provider: String,
    val summaryAnswer: String = "",
    val items: List<WebSearchItem>
) {
    fun formatForPrompt(maxTotalChars: Int = 1500, nowMs: Long = System.currentTimeMillis()): String {
        val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
        val sb = StringBuilder()
        sb.append("<web_search_results query=\"").append(query.replace("\"", "'"))
            .append("\" provider=\"").append(provider)
            .append("\" searched_at=\"").append(timeFmt.format(Date(nowMs)))
            .append("\">\n")

        if (summaryAnswer.isNotBlank()) {
            sb.append("【聚合摘要】").append(summaryAnswer.trim().take(360)).append("\n\n")
        }

        if (items.isEmpty()) {
            sb.append("未检索到直接匹配的公开结果，请如实说明信息有限，不要编造事实。\n")
        } else {
            for ((index, item) in items.withIndex()) {
                val entry = buildString {
                    append(index + 1).append(". ").append(item.title.trim())
                    val metaParts = listOfNotNull(
                        item.source.trim().takeIf { it.isNotEmpty() },
                        item.publishedAt.trim().takeIf { it.isNotEmpty() }
                    )
                    if (metaParts.isNotEmpty()) {
                        append("（").append(metaParts.joinToString(" · ")).append("）")
                    }
                    if (item.snippet.isNotBlank()) {
                        append("\n   ").append(item.snippet.trim().take(220))
                    }
                    if (item.url.isNotBlank()) {
                        append("\n   来源：").append(item.url.trim().take(120))
                    }
                    append('\n')
                }
                if (sb.length + entry.length > maxTotalChars) break
                sb.append(entry)
            }
        }
        sb.append("</web_search_results>")
        return sb.toString()
    }
}

object WebSearchClient {

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val itemBlockRegex = Regex("""<item\b[^>]*>([\s\S]*?)</item>""", RegexOption.IGNORE_CASE)
    private val inlineHtmlTagRegex =
        Regex("""</?(?:span|b|i|em|strong|a|font|mark|u|small)\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val htmlTagRegex = Regex("""<[^>]+>""")
    private val whitespaceRegex = Regex("""\s+""")
    private val cjkCharRegex = Regex("""[\u4E00-\u9FFF]""")
    private val numericEntityRegex = Regex("""&#(\d+);""")
    private val hexEntityRegex = Regex("""&#x([0-9a-fA-F]+);""")

    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 15; Pixel) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    suspend fun search(
        query: String,
        tavilyApiKey: String = "",
        maxItems: Int = 6
    ): Result<WebSearchResponse> {
        val cleanQuery = query.trim().take(160)
        if (cleanQuery.isEmpty()) {
            return Result.failure(IllegalArgumentException("搜索关键词为空"))
        }

        // Priority 1: Optional Tavily Search API when configured.
        val cleanTavilyKey = tavilyApiKey.trim()
        if (cleanTavilyKey.isNotEmpty()) {
            val tavilyResult = searchTavily(cleanQuery, cleanTavilyKey, maxItems)
            if (tavilyResult.isSuccess && tavilyResult.getOrNull()?.items?.isNotEmpty() == true) {
                return tavilyResult
            }
        }

        // Priority 2: Built-in zero-config parallel RSS + Wikipedia search.
        return searchBuiltInMultiSource(cleanQuery, maxItems)
    }

    private suspend fun searchTavily(
        query: String,
        apiKey: String,
        maxItems: Int
    ): Result<WebSearchResponse> {
        val bodyJson = JSONObject()
            .put("api_key", apiKey)
            .put("query", query)
            .put("search_depth", "basic")
            .put("max_results", maxItems.coerceIn(1, 8))
            .put("include_answer", true)
            .toString()

        val request = Request.Builder()
            .url("https://api.tavily.com/search")
            .header("Content-Type", "application/json; charset=utf-8")
            .post(bodyJson.toRequestBody(jsonMediaType))
            .build()

        return executeTextRequest(request).mapCatching { raw ->
            parseTavilyJson(query, raw, maxItems)
        }
    }

    private suspend fun searchBuiltInMultiSource(
        query: String,
        maxItems: Int
    ): Result<WebSearchResponse> = coroutineScope {
        val bingDeferred = async { fetchBingRss(query) }
        val newsDeferred = async { fetchGoogleNewsRss(query) }
        val wikiDeferred = async { fetchWikipediaSearch(query) }

        val bingItems = bingDeferred.await().getOrDefault(emptyList())
        val newsItems = newsDeferred.await().getOrDefault(emptyList())
        val wikiItems = wikiDeferred.await().getOrDefault(emptyList())

        val merged = mergeAndDeduplicate(
            bingItems = bingItems,
            newsItems = newsItems,
            wikiItems = wikiItems,
            maxItems = maxItems
        )

        val activeProviders = ArrayList<String>(3)
        if (bingItems.isNotEmpty()) activeProviders.add("Bing")
        if (newsItems.isNotEmpty()) activeProviders.add("GoogleNews")
        if (wikiItems.isNotEmpty() && merged.any { it.source == "Wikipedia" }) activeProviders.add("Wikipedia")

        if (merged.isEmpty()) {
            return@coroutineScope Result.failure(IllegalStateException("未能从公开搜索引擎获取到有效结果"))
        }

        Result.success(
            WebSearchResponse(
                query = query,
                provider = activeProviders.joinToString("+").ifEmpty { "BuiltIn" },
                items = merged
            )
        )
    }

    private suspend fun fetchBingRss(query: String): Result<List<WebSearchItem>> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val primaryUrl = "https://www.bing.com/search?format=rss&mkt=zh-CN&setlang=zh-CN&q=$encoded"
        val primary = executeGet(primaryUrl).map { parseRssItems(it, defaultSource = "Bing", maxItems = 6) }
        if (primary.isSuccess && primary.getOrNull()?.isNotEmpty() == true) {
            return primary
        }
        val fallbackUrl = "https://cn.bing.com/search?format=rss&q=$encoded"
        return executeGet(fallbackUrl).map { parseRssItems(it, defaultSource = "Bing", maxItems = 6) }
    }

    private suspend fun fetchGoogleNewsRss(query: String): Result<List<WebSearchItem>> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val hasCjk = cjkCharRegex.containsMatchIn(query)
        val url = if (hasCjk) {
            "https://news.google.com/rss/search?q=$encoded&hl=zh-CN&gl=CN&ceid=CN:zh-Hans"
        } else {
            "https://news.google.com/rss/search?q=$encoded&hl=en-US&gl=US&ceid=US:en"
        }
        return executeGet(url).map { parseRssItems(it, defaultSource = "GoogleNews", maxItems = 5) }
    }

    private suspend fun fetchWikipediaSearch(query: String): Result<List<WebSearchItem>> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val host = if (cjkCharRegex.containsMatchIn(query)) "zh.wikipedia.org" else "en.wikipedia.org"
        val url = "https://$host/w/api.php?action=query&list=search&format=json&utf8=1&srlimit=3&srsearch=$encoded"
        return executeGet(url, userAgent = "WeChatBotLocal/1.1 (Android)").mapCatching { raw ->
            parseWikipediaJson(raw, host)
        }
    }

    private suspend fun executeGet(url: String, userAgent: String = USER_AGENT): Result<String> {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
            .get()
            .build()
        return executeTextRequest(request)
    }

    private suspend fun executeTextRequest(request: Request): Result<String> =
        suspendCancellableCoroutine { continuation ->
            val call = httpClient.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }

            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) {
                        continuation.resume(Result.failure(e))
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { resp ->
                        if (!continuation.isActive) return
                        if (!resp.isSuccessful) {
                            continuation.resume(Result.failure(IOException("HTTP ${resp.code}")))
                            return
                        }
                        val body = try {
                            resp.body?.string().orEmpty()
                        } catch (e: IOException) {
                            continuation.resume(Result.failure(e))
                            return
                        }
                        continuation.resume(Result.success(body))
                    }
                }
            })
        }

    internal fun parseRssItems(
        xml: String,
        defaultSource: String,
        maxItems: Int
    ): List<WebSearchItem> {
        if (xml.isBlank()) return emptyList()
        val items = ArrayList<WebSearchItem>(maxItems)
        for (match in itemBlockRegex.findAll(xml)) {
            if (items.size >= maxItems) break
            val block = match.groupValues[1]
            val title = cleanText(extractTag(block, "title"))
            if (title.isEmpty()) continue

            val link = cleanText(extractTag(block, "link"))
            val rawDesc = cleanText(extractTag(block, "description"))
            val source = cleanText(extractTag(block, "source")).ifEmpty { defaultSource }
            val pubDate = simplifyPubDate(cleanText(extractTag(block, "pubDate")))

            // Google News RSS description often repeats the title; avoid redundant snippet.
            val snippet = if (rawDesc.equals(title, ignoreCase = true) ||
                (defaultSource == "GoogleNews" && rawDesc.length <= title.length + source.length + 6)
            ) {
                ""
            } else {
                rawDesc.take(260)
            }

            items.add(
                WebSearchItem(
                    title = title,
                    snippet = snippet,
                    url = link,
                    source = source,
                    publishedAt = pubDate
                )
            )
        }
        return items
    }

    internal fun parseWikipediaJson(jsonText: String, host: String): List<WebSearchItem> {
        if (jsonText.isBlank()) return emptyList()
        val root = JSONObject(jsonText)
        val searchArr = root.optJSONObject("query")?.optJSONArray("search") ?: return emptyList()
        val items = ArrayList<WebSearchItem>(searchArr.length())
        for (i in 0 until searchArr.length()) {
            val obj = searchArr.optJSONObject(i) ?: continue
            val title = obj.optString("title", "").trim()
            if (title.isEmpty()) continue
            val snippet = cleanText(obj.optString("snippet", ""))
            val encodedTitle = URLEncoder.encode(title.replace(' ', '_'), "UTF-8")
            items.add(
                WebSearchItem(
                    title = title,
                    snippet = snippet,
                    url = "https://$host/wiki/$encodedTitle",
                    source = "Wikipedia"
                )
            )
        }
        return items
    }

    internal fun parseTavilyJson(
        query: String,
        jsonText: String,
        maxItems: Int
    ): WebSearchResponse {
        val root = JSONObject(jsonText)
        val answer = root.optString("answer", "").trim()
        val resultsArr = root.optJSONArray("results")
        val items = ArrayList<WebSearchItem>()
        if (resultsArr != null) {
            for (i in 0 until minOf(resultsArr.length(), maxItems)) {
                val obj = resultsArr.optJSONObject(i) ?: continue
                val title = obj.optString("title", "").trim()
                val content = cleanText(obj.optString("content", ""))
                val url = obj.optString("url", "").trim()
                val pub = obj.optString("published_date", "").trim()
                if (title.isNotEmpty() || content.isNotEmpty()) {
                    items.add(
                        WebSearchItem(
                            title = title.ifEmpty { url },
                            snippet = content.take(260),
                            url = url,
                            source = "Tavily",
                            publishedAt = pub
                        )
                    )
                }
            }
        }
        return WebSearchResponse(
            query = query,
            provider = "Tavily",
            summaryAnswer = answer,
            items = items
        )
    }

    internal fun mergeAndDeduplicate(
        bingItems: List<WebSearchItem>,
        newsItems: List<WebSearchItem>,
        wikiItems: List<WebSearchItem>,
        maxItems: Int
    ): List<WebSearchItem> {
        val merged = ArrayList<WebSearchItem>(maxItems)
        val seenKeys = HashSet<String>()

        fun tryAdd(item: WebSearchItem) {
            if (merged.size >= maxItems) return
            val key = item.title.lowercase(Locale.ROOT)
                .replace(Regex("""[\s\-_|·—]+"""), "")
                .take(28)
            if (key.isEmpty() || !seenKeys.add(key)) return
            merged.add(item)
        }

        // Balance general web snippets + fresh news + encyclopedic context.
        for (item in bingItems.take(4)) tryAdd(item)
        for (item in newsItems.take(3)) tryAdd(item)
        if (merged.size < maxItems) {
            for (item in wikiItems.take(2)) tryAdd(item)
        }
        if (merged.size < maxItems) {
            for (item in bingItems.drop(4)) tryAdd(item)
            for (item in newsItems.drop(3)) tryAdd(item)
        }
        return merged
    }

    private fun extractTag(block: String, tagName: String): String {
        val regex = Regex("""<$tagName(?:\s[^>]*)?>([\s\S]*?)</$tagName>""", RegexOption.IGNORE_CASE)
        val raw = regex.find(block)?.groupValues?.getOrNull(1) ?: return ""
        return raw
            .removePrefix("<![CDATA[")
            .removeSuffix("]]>")
            .trim()
    }

    private fun cleanText(raw: String): String {
        if (raw.isBlank()) return ""
        // Decode entities first in case HTML tags are entity-encoded (like Google News RSS descriptions),
        // strip inline formatting tags without breaking CJK words, then strip remaining block tags.
        val decoded1 = decodeEntities(raw)
        val withoutInline = inlineHtmlTagRegex.replace(decoded1, "")
        val stripped = htmlTagRegex.replace(withoutInline, " ")
        val decoded2 = decodeEntities(stripped)
        return whitespaceRegex.replace(decoded2, " ").trim()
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

    private fun simplifyPubDate(raw: String): String {
        if (raw.isBlank()) return ""
        // Trim trailing timezone clutter while preserving readable date.
        return raw.removeSuffix(" GMT").removeSuffix(" UTC").trim().take(25)
    }
}
