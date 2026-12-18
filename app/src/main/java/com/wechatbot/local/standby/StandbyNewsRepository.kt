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
    val publishedDisplay: String,
    val publishedAtMs: Long = 0L
)

data class StandbyNewsFeed(
    val headlines: List<StandbyHeadline>,
    val fetchedAtMs: Long,
    val configSignature: String,
    val fromCache: Boolean = false,
    val isStaleFallback: Boolean = false
)

/**
 * Multi-source 24h live news ticker repository for OLED Standby Desk Mode.
 * Fetches Google News RSS (with `when:1d` recency + topic feeds), parses up to 80 items
 * per feed, sorts chronologically newest-first, filters stale multi-day articles,
 * deduplicates titles, and interleaves configured channels every 30 minutes.
 */
object StandbyNewsRepository {

    const val REFRESH_INTERVAL_MS = 30 * 60_000L
    private const val CACHE_TTL_MS = REFRESH_INTERVAL_MS
    private const val MAX_ITEMS_PER_RSS = 80
    private const val MAX_ITEMS_PER_CHANNEL = 20
    private const val MAX_TOTAL_HEADLINES = 36
    private const val FRESHNESS_WINDOW_MS = 36L * 60L * 60L * 1000L
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 15; Pixel) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    @Volatile
    private var cachedFeed: StandbyNewsFeed? = null

    private data class ChannelSpec(
        val tag: String,
        val urls: List<Pair<String, String>> // (url, defaultSource)
    )

    fun lastFetchedAtMs(config: StandbyConfig): Long {
        val cached = cachedFeed ?: return 0L
        if (cached.configSignature != buildConfigSignature(config)) return 0L
        return cached.fetchedAtMs
    }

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
            return Result.success(cached.copy(fromCache = true, isStaleFallback = false))
        }

        // Evict idle keep-alive connections before each 30-min refresh so transparent proxies
        // never break background refreshes with stale "connection closed" resets.
        httpClient.connectionPool.evictAll()

        val specs = buildChannelSpecs(config)
        val perChannelBuckets: List<List<StandbyHeadline>> = coroutineScope {
            specs.map { spec ->
                async { fetchChannelHeadlines(spec, nowMs = now) }
            }.awaitAll()
        }

        val merged = interleaveAndDeduplicate(perChannelBuckets, maxTotal = MAX_TOTAL_HEADLINES)
        if (merged.isEmpty()) {
            // Fall back to stale cache rather than blanking the desk display, but flag it so
            // StandbyActivity retries in 3 minutes instead of waiting another 30 minutes.
            if (cached != null && cached.headlines.isNotEmpty()) {
                return Result.success(cached.copy(fromCache = true, isStaleFallback = true))
            }
            return Result.failure(IllegalStateException("暂未拉取到最新新闻源，稍后自动重试"))
        }

        val fresh = StandbyNewsFeed(
            headlines = merged,
            fetchedAtMs = System.currentTimeMillis(),
            configSignature = signature,
            fromCache = false,
            isStaleFallback = false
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
            val aiQuery = URLEncoder.encode("(人工智能 OR 大模型 OR OpenAI OR Gemini OR 英伟达 OR AI芯片) when:1d", "UTF-8")
            specs.add(
                ChannelSpec(
                    tag = "AI · 科技",
                    urls = listOf(
                        "https://news.google.com/rss/search?q=$aiQuery&hl=zh-CN&gl=CN&ceid=CN:zh-Hans" to "GoogleNews",
                        "https://news.google.com/rss/headlines/section/topic/TECHNOLOGY?hl=zh-CN&gl=CN&ceid=CN:zh-Hans" to "GoogleNews"
                    )
                )
            )
        }

        if (StandbyConfig.CHANNEL_FINANCE in selected) {
            val finQuery = URLEncoder.encode("(美股 OR A股 OR 美联储 OR 央行 OR 财报 OR 港股 OR 宏观经济) when:1d", "UTF-8")
            specs.add(
                ChannelSpec(
                    tag = "财经 · 市场",
                    urls = listOf(
                        "https://news.google.com/rss/search?q=$finQuery&hl=zh-CN&gl=CN&ceid=CN:zh-Hans" to "GoogleNews",
                        "https://news.google.com/rss/headlines/section/topic/BUSINESS?hl=zh-CN&gl=CN&ceid=CN:zh-Hans" to "GoogleNews"
                    )
                )
            )
        }

        if (StandbyConfig.CHANNEL_WORLD in selected) {
            val worldQuery = URLEncoder.encode("(国际要闻 OR 全球热点 OR 地缘政治) when:1d", "UTF-8")
            specs.add(
                ChannelSpec(
                    tag = "全球 · 热点",
                    urls = listOf(
                        "https://news.google.com/rss?hl=zh-CN&gl=CN&ceid=CN:zh-Hans" to "GoogleNews",
                        "https://news.google.com/rss/search?q=$worldQuery&hl=zh-CN&gl=CN&ceid=CN:zh-Hans" to "GoogleNews"
                    )
                )
            )
        }

        for (keyword in config.customKeywordList()) {
            val encoded = URLEncoder.encode("$keyword when:1d", "UTF-8")
            specs.add(
                ChannelSpec(
                    tag = keyword.take(10),
                    urls = listOf(
                        "https://news.google.com/rss/search?q=$encoded&hl=zh-CN&gl=CN&ceid=CN:zh-Hans" to "GoogleNews"
                    )
                )
            )
        }

        return specs
    }

    private suspend fun fetchChannelHeadlines(
        spec: ChannelSpec,
        nowMs: Long = System.currentTimeMillis()
    ): List<StandbyHeadline> = coroutineScope {
        val rawLists: List<List<WebSearchItem>> = spec.urls.map { (url, defaultSource) ->
            async {
                executeGetWithRetry(url)
                    .map { xml -> WebSearchClient.parseRssItems(xml, defaultSource = defaultSource, maxItems = MAX_ITEMS_PER_RSS) }
                    .getOrDefault(emptyList())
            }
        }.awaitAll()

        val allParsed = ArrayList<StandbyHeadline>()
        for (items in rawLists) {
            for (item in items) {
                val (cleanedTitle, cleanedSource) = cleanHeadlineAndSource(item.title, item.source)
                if (cleanedTitle.length < 4) continue
                val pubMs = parsePublishedAtMs(item.publishedAt)
                val cleanSnippet = item.snippet
                    .trim()
                    .takeIf { it.isNotEmpty() && !it.equals(cleanedTitle, ignoreCase = true) }
                    ?.take(120)
                    .orEmpty()
                allParsed.add(
                    StandbyHeadline(
                        channelTag = spec.tag,
                        title = cleanedTitle,
                        snippet = cleanSnippet,
                        source = cleanedSource,
                        publishedDisplay = formatPublishedTime(item.publishedAt),
                        publishedAtMs = pubMs
                    )
                )
            }
        }
        rankAndFilterChannelHeadlines(allParsed, nowMs = nowMs, maxItems = MAX_ITEMS_PER_CHANNEL)
    }

    /**
     * Sorts headlines strictly newest-first by [StandbyHeadline.publishedAtMs], prefers items
     * published within the recent 36h window (falling back to older items only if none are fresh),
     * and deduplicates near-identical titles.
     */
    internal fun rankAndFilterChannelHeadlines(
        rawHeadlines: List<StandbyHeadline>,
        nowMs: Long = System.currentTimeMillis(),
        maxItems: Int = MAX_ITEMS_PER_CHANNEL
    ): List<StandbyHeadline> {
        if (rawHeadlines.isEmpty() || maxItems <= 0) return emptyList()
        val cutoff = nowMs - FRESHNESS_WINDOW_MS
        val freshOnly = rawHeadlines.filter { it.publishedAtMs >= cutoff }
        val pool = if (freshOnly.size >= 4) freshOnly else rawHeadlines

        val sorted = pool.sortedByDescending { it.publishedAtMs }
        val result = ArrayList<StandbyHeadline>(minOf(maxItems, sorted.size))
        val seen = HashSet<String>()
        for (headline in sorted) {
            val key = normalizeTitleKey(headline.title)
            if (key.isEmpty() || !seen.add(key)) continue
            result.add(headline)
            if (result.size >= maxItems) break
        }
        return result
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

    internal fun parsePublishedAtMs(rawPubDate: String): Long {
        val trimmed = rawPubDate.trim()
        if (trimmed.isEmpty()) return 0L
        val candidates = listOf(
            trimmed,
            if (!trimmed.endsWith("GMT") && !trimmed.endsWith("UTC") && !trimmed.contains("+")) "$trimmed GMT" else trimmed
        )
        for (candidate in candidates) {
            try {
                val zdt = ZonedDateTime.parse(candidate, DateTimeFormatter.RFC_1123_DATE_TIME)
                return zdt.toInstant().toEpochMilli()
            } catch (_: Exception) {
                // Try next format
            }
        }
        return 0L
    }

    internal fun formatPublishedTime(rawPubDate: String): String {
        val ms = parsePublishedAtMs(rawPubDate)
        if (ms > 0L) {
            val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
            return fmt.format(Date(ms))
        }
        return rawPubDate.trim().take(16)
    }

    private fun normalizeTitleKey(title: String): String {
        return title.lowercase(Locale.ROOT)
            .replace(Regex("""[\s\-_|·—，。、“”‘’：:；;！？!?()（）【】\[\]]+"""), "")
            .take(26)
    }

    private suspend fun executeGetWithRetry(url: String): Result<String> {
        val first = executeGet(url, forceClose = false)
        if (first.isSuccess) return first
        httpClient.connectionPool.evictAll()
        return executeGet(url, forceClose = true)
    }

    private suspend fun executeGet(url: String, forceClose: Boolean): Result<String> {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
            .header("Cache-Control", "no-cache")
            .get()
        if (forceClose) {
            builder.header("Connection", "close")
        }

        return suspendCancellableCoroutine { continuation ->
            val call = httpClient.newCall(builder.build())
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
