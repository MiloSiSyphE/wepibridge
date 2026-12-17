package com.wechatbot.local

import com.wechatbot.local.config.BotConfig
import com.wechatbot.local.llm.LlmApiClient
import com.wechatbot.local.memory.PromptAssembler
import com.wechatbot.local.profile.GroupProfile
import com.wechatbot.local.search.WebSearchClient
import com.wechatbot.local.search.WebSearchItem
import com.wechatbot.local.tools.PlainTextFormatter
import com.wechatbot.local.wiki.WikiDisclosureRouter
import com.wechatbot.local.wiki.WikiRepository
import com.wechatbot.local.wiki.WikiRuntimeContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebSearchAndPersonaTest {

    @Test
    fun defaultSystemPromptUsesProfessionalResearchPositioning() {
        assertNotEquals(BotConfig.LEGACY_DEFAULT_SYSTEM_PROMPT, BotConfig.DEFAULT_SYSTEM_PROMPT)
        assertTrue(BotConfig.DEFAULT_SYSTEM_PROMPT.contains("专业问答与调研助手"))
        assertTrue(BotConfig.DEFAULT_SYSTEM_PROMPT.contains("先给明确结论"))
        assertTrue(BotConfig.DEFAULT_SYSTEM_PROMPT.contains("联网搜索"))
    }

    @Test
    fun parsesBingRssGoogleNewsRssWikipediaAndTavilyCleanly() {
        val bingXml = """
            <rss version="2.0"><channel>
              <item>
                <title>示例报告 &amp; 数据汇总</title>
                <link>https://example.com/report</link>
                <description><![CDATA[2026年最新行业增速达 <b>12.5%</b>，核心驱动力来自边缘推理。]]></description>
                <pubDate>Wed, 16 Dec 2026 08:00:00 GMT</pubDate>
              </item>
            </channel></rss>
        """.trimIndent()
        val bingItems = WebSearchClient.parseRssItems(bingXml, defaultSource = "Bing", maxItems = 5)
        assertEquals(1, bingItems.size)
        assertEquals("示例报告 & 数据汇总", bingItems[0].title)
        assertTrue(bingItems[0].snippet.contains("12.5%"))
        assertFalse(bingItems[0].snippet.contains("<b>"))
        assertEquals("Bing", bingItems[0].source)

        val gNewsXml = """
            <rss version="2.0"><channel>
              <item>
                <title>新款芯片正式发布 - 科技媒体</title>
                <link>https://news.example.com/1</link>
                <description>&lt;a href="https://news.example.com/1"&gt;新款芯片正式发布&lt;/a&gt;&amp;nbsp;科技媒体</description>
                <pubDate>Wed, 16 Dec 2026 09:00:00 GMT</pubDate>
                <source url="https://tech.example.com">科技媒体</source>
              </item>
            </channel></rss>
        """.trimIndent()
        val newsItems = WebSearchClient.parseRssItems(gNewsXml, defaultSource = "GoogleNews", maxItems = 5)
        assertEquals(1, newsItems.size)
        assertEquals("科技媒体", newsItems[0].source)
        assertEquals("", newsItems[0].snippet) // redundant title-copy description skipped cleanly

        val wikiJson = """
            {"query":{"search":[{"title":"量子计算","snippet":"<span class=\"searchmatch\">量子</span>计算利用叠加态。"}]}}
        """.trimIndent()
        val wikiItems = WebSearchClient.parseWikipediaJson(wikiJson, "zh.wikipedia.org")
        assertEquals(1, wikiItems.size)
        assertEquals("量子计算利用叠加态。", wikiItems[0].snippet)
        assertEquals("Wikipedia", wikiItems[0].source)

        val tavilyJson = """
            {
              "answer": "最新综合摘要结论",
              "results": [
                {"title": "权威报告", "url": "https://example.org/a", "content": "关键指标提升30%", "published_date": "2026-12-15"}
              ]
            }
        """.trimIndent()
        val tavilyResp = WebSearchClient.parseTavilyJson("行业报告", tavilyJson, 5)
        assertEquals("Tavily", tavilyResp.provider)
        assertEquals("最新综合摘要结论", tavilyResp.summaryAnswer)
        assertEquals(1, tavilyResp.items.size)
        val promptBlock = tavilyResp.formatForPrompt()
        assertTrue(promptBlock.contains("<web_search_results"))
        assertTrue(promptBlock.contains("权威报告"))
        assertTrue(promptBlock.contains("关键指标提升30%"))
    }

    @Test
    fun mergeDeduplicatesAndWebSearchDirectivesRouteSafely() {
        val dup = WebSearchItem("相同标题 - 来源A", "摘要1", "https://a.example.com", "Bing")
        val dup2 = WebSearchItem("相同标题  来源A", "摘要2", "https://b.example.com", "GoogleNews")
        val unique = WebSearchItem("另一篇报道", "摘要3", "https://c.example.com", "GoogleNews")
        val merged = WebSearchClient.mergeAndDeduplicate(listOf(dup), listOf(dup2, unique), emptyList(), maxItems = 5)
        assertEquals(2, merged.size)

        assertEquals(
            "2026年12月 上海天气",
            WikiDisclosureRouter.parseWebSearchDirective("[WEB_SEARCH: 2026年12月 上海天气]")
        )
        assertNull(
            WikiDisclosureRouter.parseWebSearchDirective(
                "你可以通过 [WEB_SEARCH:关键词] 的机制来触发我的实时联网检索能力，方便做事实核查。"
            )
        )
        assertEquals(
            "英伟达最新财报数据",
            WikiDisclosureRouter.detectExplicitWebSearchQuery("帮我搜一下 英伟达最新财报数据")
        )
        assertEquals(
            "Android 17 features",
            WikiDisclosureRouter.detectExplicitWebSearchQuery("websearch Android 17 features")
        )
        assertNull(WikiDisclosureRouter.detectExplicitWebSearchQuery("帮我解释一下动态规划"))
        assertEquals(
            "结论如下",
            WikiDisclosureRouter.stripAllProtocolDirectives("[WEB_SEARCH:foo] 结论如下")
        )
    }

    @Test
    fun frozenSystemPromptTogglesWebSearchProtocolCleanly() {
        val profile = GroupProfile(groupId = "notif:88", displayName = "投研群")
        val runtime = WikiRuntimeContext(
            effectiveModel = "demo-model",
            summaryModel = "",
            groupName = profile.displayName,
            triggerKeywords = listOf("@助手"),
            maxReplyChars = 0,
            replyChannelMode = "RemoteInput",
            sessionMaxRounds = 40,
            sessionMaxTokens = 24_000,
            sessionStatusSummary = "Session#e1",
            longTermEnabled = true,
            longTermMemory = ""
        )

        val enabledPrompt = PromptAssembler.buildFrozenSystemPrompt(
            globalConfig = BotConfig(webSearchEnabled = true),
            profile = profile,
            runtime = runtime,
            dateIso = "2026-12-16"
        )
        assertTrue(enabledPrompt.contains("2026-12-16"))
        assertTrue(enabledPrompt.contains("web_search_options"))

        val disabledPrompt = PromptAssembler.buildFrozenSystemPrompt(
            globalConfig = BotConfig(webSearchEnabled = false),
            profile = profile,
            runtime = runtime,
            dateIso = "2026-12-16"
        )
        assertFalse(disabledPrompt.contains("web_search_options"))
    }

    @Test
    fun sseStreamingPayloadWebSearchOptionsAndOpenAiCitationsWork() {
        // 1. Request payload includes stream + stream_options + web_search_options when enabled
        val searchPayload = LlmApiClient.buildRequestPayload(
            model = "demo-model",
            systemPrompt = "sys",
            history = emptyList(),
            userPrompt = "hello",
            enableStream = true,
            includeStreamOptions = true,
            enableServerWebSearch = true
        )
        assertTrue(searchPayload.getBoolean("stream"))
        assertTrue(searchPayload.getJSONObject("stream_options").getBoolean("include_usage"))
        assertTrue(searchPayload.has("web_search_options"))

        val noSearchPayload = LlmApiClient.buildRequestPayload(
            model = "demo-model",
            systemPrompt = "sys",
            history = emptyList(),
            userPrompt = "hello",
            enableServerWebSearch = false
        )
        assertFalse(noSearchPayload.has("web_search_options"))

        // 2. SSE parser stitches delta.content, ignores reasoning_content, extracts cached usage
        val sseLines = sequenceOf(
            "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"internal thought\"}}]}",
            "data: {\"choices\":[{\"delta\":{\"content\":\"今日上海多云，\"}}]}",
            "data: {\"choices\":[{\"delta\":{\"content\":\"气温3～9℃。\"}}]}",
            "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":8510,\"completion_tokens\":155,\"prompt_tokens_details\":{\"cached_tokens\":4096}}}",
            "data: [DONE]"
        )
        val reply = LlmApiClient.parseSseLines(sseLines).getOrThrow()
        assertEquals("今日上海多云，气温3～9℃。", reply.content)
        assertEquals(8510, reply.usage.promptTokens)
        assertEquals(155, reply.usage.completionTokens)
        assertEquals(4096, reply.usage.cachedTokens)

        // 3. OpenAI native web search citations cleaned neatly for WeChat plain text
        val rawOpenAi = "今天上海多云。([weather.com.cn](https://www.weather.com.cn/shanghai/?utm_source=openai)) 详情见 [中国天气网](https://www.weather.com.cn/?utm_source=openai)。"
        val cleaned = PlainTextFormatter.cleanForWeChat(rawOpenAi)
        assertTrue(cleaned.contains("（来源：weather.com.cn）"))
        assertTrue(cleaned.contains("中国天气网 (https://www.weather.com.cn/)"))
        assertFalse(cleaned.contains("utm_source=openai"))

        // 4. Architecture Wiki pre-discloses immediately on "接入方案"
        val preDocs = WikiDisclosureRouter.selectPreDisclosureDocs(
            prompt = "介绍一下你的微信接入方案",
            quotedContent = null,
            longTermEnabled = false,
            longTermMemory = "",
            alreadyDisclosed = emptySet()
        )
        assertTrue(WikiRepository.DOC_ARCHITECTURE in preDocs)
    }
}
