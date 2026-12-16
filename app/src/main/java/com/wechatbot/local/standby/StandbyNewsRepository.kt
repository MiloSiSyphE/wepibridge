package com.wechatbot.local.standby

import com.wechatbot.local.config.StandbyConfig
import com.wechatbot.local.search.WebSearchClient
import com.wechatbot.local.search.WebSearchItem
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

data class StandbyHeadline(
    val channelTag: String,
    val title: String,
    val snippet: String,
    val source: String,
    val publishedDisplay: String
)

data class StandbyNewsFeed(
    val headlines: List<StandbyHeadline>,
    val fetchedAtMs: Long,
    val configSignature: String
)

/**
 * Multi-source 24h live news ticker repository for OLED Standby Desk Mode.
 * Concurrently fetches Google News RSS + Bing News RSS for configured channels
 * (default: AI & Tech + Finance & Markets), cleans/deduplicates titles, and
 * interleaves channels so headlines stay varied around the clock.
 */
object StandbyNewsRepository {

    private const val CACHE_TTL_MS = 15 * 60_000L
    private const val MAX_TOTAL_HEADLINES = 36
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 15; Pixel) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    @Volatile
    private var cachedFeed: StandbyNewsFeed? = null

    private data class ChannelSpec(
        val tag: String,
        val urls: List<Pair<String, String>> // (url, defaultSource)
    )

    suspend fun getHeadlines(
        config: StandbyConfig,
        forceRefresh: Boolean = false
    ): Result<StandbyNewsFeed> {
        val signature = buildConfigSignature(config)
        val now = System.currentTimeMillis()
        val cached = cachedFeed
        if (!forceRefresh &&
            cached != null &&
            cached.configSignature == signature &&
            cached.headlines.isNotEmpty() &&
            now - cached.fetchedAtMs < CACHE_TTL_MS
        ) {
            return Result.success(cached)
        }

        val specs = buildChannelSpecs(config)
        val perChannelBuckets: List<List<StandbyHeadline>> = coroutineScope {
            specs.map { spec ->
                async { fetchChannelHeadlines(spec) }
            }.awaitAll()
        }

        val merged = interleaveAndDeduplicate(perChannelBuckets, maxTotal = MAX_TOTAL_HEADLINES)
        if (merged.isEmpty()) {
            // Fall back to stale cache if available rather than blanking the desk display.
            if (cached != null && cached.headlines.isNotEmpty()) {
                return Result.success(cached)
            }
            return Result.failure(IllegalStateException("暂未拉取到最新新闻源，稍后自动重试"))
        }

        val fresh = StandbyNewsFeed(
            headlines = merged,
            fetchedAtMs = System.currentTimeMillis(),
            configSignature = signature
        )
        cachedFeed = fresh
        return Result.success(fresh)
    }

    fun clearCache() {
        cachedFeed = null
    }

    private fun buildConfigSignature(config: StandbyConfig): String {
        val channels = config.channels().sorted().joinToString(",")
        val custom = config.customKeywordList().joinToString(",")
        return "$channels|$custom"
    }

    private fun buildChannelSpecs(config: StandbyConfig): List<ChannelSpec> {
        val specs = ArrayList<ChannelSpec>()
        val selected = config.channels()

        if (StandbyConfig.CHANNEL_AI_TECH in selected) {
            val aiQuery = URLEncoder.encode("人工智能 OR 大模型 OR OpenAI OR Gemini OR AI 芯片", "UTF-8")
            val bingAiQuery = URLEncoder.encode("AI 大模型 科技 前沿", "UTF-8")
            specs.add(
                ChannelSpec(
                    tag = "AI · 科技",
                    urls = listOf(
                        "https://news.google.com/rss/search?q=$aiQuery&hl=zh-CN&gl=CN&ceid=CN:zh-Hans" to "GoogleNews",
                        "https://news.google.com/rss/headlines/section/topic/TECHNOLOGY?hl=zh-CN&gl=CN&ceid=CN:zh-Hans" to "GoogleNews",
                        "https://www.bing.com/news/search?q=$bingAiQuery&format=rss&mkt=zh-CN&setlang=zh-CN" to "BingNews"
                    )
                )
            )
        }

        if (StandbyConfig.CHANNEL_FINANCE in selected) {
            val finQuery = URLEncoder.encode("财经 OR 美股 OR A股 OR 美联储 OR 宏观经济", "UTF-8")
            val bingFinQuery = URLEncoder.encode("今日财经 市场要闻 股市", "UTF-8")
            specs.add(
                ChannelSpec(
                    tag = "财经 · 市场",
                    urls = listOf(
                        "https://news.google.com/rss/headlines/section/topic/BUSINESS?hl=zh-CN&gl=CN&ceid=CN:zh-Hans" to "GoogleNews",
                        "https://news.google.com/rss/search?q=$finQuery&hl=zh-CN&gl=CN&ceid=CN:zh-Hans" to "GoogleNews",
                        "https://www.bing.com/news/search?q=$bingFinQuery&format=rss&mkt=zh-CN&setlang=zh-CN" to "BingNews"
                    )
                )
            )
        }

        if (StandbyConfig.CHANNEL_WORLD in selected) {
            val bingWorldQuery = URLEncoder.encode("全球热点 要闻", "UTF-8")
            specs.add(
                ChannelSpec(
                    tag = "全球 · 热点",
                    urls = listOf(
                        "https://news.google.com/rss?hl=zh-CN&gl=CN&ceid=CN:zh-Hans" to "GoogleNews",
                        "https://www.bing.com/news/search?q=$bingWorldQuery&format=rss&mkt=zh-CN&setlang=zh-CN" to "BingNews"
                    )
                )
            )
        }

        for (keyword in config.customKeywordList()) {
            val encoded = URLEncoder.encode(keyword, "UTF-8")
            specs.add(
                ChannelSpec(
                    tag = keyword.take(10),
                    urls = listOf(
                        "https://news.google.com/rss/search?q=$encoded&hl=zh-CN&gl=CN&ceid=CN:zh-Hans" to "GoogleNews",
                        "https://www.bing.com/news/search?q=$encoded&format=rss&mkt=zh-CN&setlang=zh-CN" to "BingNews"
                    )
                )
            )
        }

        return specs
    }

    private suspend fun fetchChannelHeadlines(spec: ChannelSpec): List<StandbyHeadline> = coroutineScope {
        val rawLists: List<List<WebSearchItem>> = spec.urls.map { (url, defaultSource) ->
            async {
                executeGet(url)
                    .map { xml -> WebSearchClient.parseRssItems(xml, defaultSource = defaultSource, maxItems = 10) }
                    .getOrDefault(emptyList())
            }
        }.awaitAll()

        val result = ArrayList<StandbyHeadline>()
        val seen = HashSet<String>()
        for (items in rawLists) {
            for (item in items) {
                val (cleanedTitle, cleanedSource) = cleanHeadlineAndSource(item.title, item.source)
                if (cleanedTitle.length < 4) continue
                val key = normalizeTitleKey(cleanedTitle)
                if (key.isEmpty() || !seen.add(key)) continue
                val cleanSnippet = item.snippet
                    .trim()
                    .takeIf { it.isNotEmpty() && !it.equals(cleanedTitle, ignoreCase = true) }
                    ?.take(120)
                    .orEmpty()
                result.add(
                    StandbyHeadline(
                        channelTag = spec.tag,
                        title = cleanedTitle,
                        snippet = cleanSnippet,
                        source = cleanedSource,
                        publishedDisplay = formatPublishedTime(item.publishedAt)
                    )
                )
            }
        }
        result
    }

    internal fun cleanHeadlineAndSource(rawTitle: String, rawSource: String): Pair<String, String> {
        var title = rawTitle.trim()
        var source = rawSource.trim()

        // Strip duplicated trailing media name such as "标题内容 - 36氪" or "标题内容 | 界面新闻".
        val separators = listOf(" - ", " — ", " – ", " | ")
        for (sep in separators) {
            val idx = title.lastIndexOf(sep)
            if (idx > 6 && idx < title.length - sep.length) {
                val suffix = title.substring(idx + sep.length).trim()
                val matchesSource = source.isNotEmpty() && suffix.equals(source, ignoreCase = true)
                val looksLikeMediaSuffix = suffix.length in 2..20 &&
                    !suffix.contains('，') &&
                    !suffix.contains('。') &&
                    (source.isEmpty() || source == "GoogleNews" || source == "BingNews")
                if (matchesSource || looksLikeMediaSuffix) {
                    title = title.substring(0, idx).trim()
                    if (source.isEmpty() || source == "GoogleNews" || source == "BingNews") {
                        source = suffix
                    }
                    break
                }
            }
        }
        if (source == "GoogleNews") source = "实时资讯"
        if (source == "BingNews") source = "要闻速递"
        return title to source
    }

    internal fun interleaveAndDeduplicate(
        buckets: List<List<StandbyHeadline>>,
        maxTotal: Int = MAX_TOTAL_HEADLINES
    ): List<StandbyHeadline> {
        if (buckets.isEmpty() || maxTotal <= 0) return emptyList()
        val result = ArrayList<StandbyHeadline>(maxTotal)
        val seen = HashSet<String>()
        val maxDepth = buckets.maxOfOrNull { it.size } ?: 0

        for (depth in 0 until maxDepth) {
            if (result.size >= maxTotal) break
            for (bucket in buckets) {
                if (result.size >= maxTotal) break
                val item = bucket.getOrNull(depth) ?: continue
                val key = normalizeTitleKey(item.title)
                if (key.isEmpty() || !seen.add(key)) continue
                result.add(item)
            }
        }
        return result
    }

    internal fun formatPublishedTime(rawPubDate: String): String {
        val trimmed = rawPubDate.trim()
        if (trimmed.isEmpty()) return ""
        val candidates = listOf(
            trimmed,
            if (!trimmed.endsWith("GMT") && !trimmed.endsWith("UTC") && !trimmed.contains("+")) "$trimmed GMT" else trimmed
        )
        for (candidate in candidates) {
            try {
                val zdt = ZonedDateTime.parse(candidate, DateTimeFormatter.RFC_1123_DATE_TIME)
                val localMillis = zdt.toInstant().toEpochMilli()
                val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
                return fmt.format(Date(localMillis))
            } catch (_: Exception) {
                // Try next format
            }
        }
        return trimmed.take(16)
    }

    private fun normalizeTitleKey(title: String): String {
        return title.lowercase(Locale.ROOT)
            .replace(Regex("""[\s\-_|·—，。、“”‘’：:；;！？!?()（）【】\[\]]+"""), "")
            .take(26)
    }

    private suspend fun executeGet(url: String): Result<String> {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
            .get()
            .build()

        return suspendCancellableCoroutine { continuation ->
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
    }
}
