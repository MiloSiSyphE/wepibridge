package com.wechatbot.local

import com.wechatbot.local.config.BotConfig
import com.wechatbot.local.config.EmailConfig
import com.wechatbot.local.memory.PromptAssembler
import com.wechatbot.local.profile.GroupProfile
import com.wechatbot.local.tools.EmailSender
import com.wechatbot.local.tools.PlainTextFormatter
import com.wechatbot.local.tools.ScheduledJob
import com.wechatbot.local.tools.TodoAndToolsRepository
import com.wechatbot.local.tools.ToolDirective
import com.wechatbot.local.tools.ToolProtocolParser
import com.wechatbot.local.tools.UrlFetcher
import com.wechatbot.local.tools.WebhookClient
import com.wechatbot.local.tools.WebhookConfig
import com.wechatbot.local.wiki.WikiRuntimeContext
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class StandaloneToolsTest {

    @Test
    fun plainTextFormatterEliminatesMarkdownForWeChat() {
        val md = """
            ### 核心结论
            **方案A** 比 *方案B* 成本低 `30%`，详见 [官方报告](https://example.com/report)。

            | 方案 | 成本 | 周期 |
            | --- | --- | --- |
            | A | 低 | 1周 |
            | B | 高 | 3周 |

            - 第一条建议
            - 第二条建议
            > 引用说明
            ---
            ```kotlin
            println("ok")
            ```
        """.trimIndent()

        val cleaned = PlainTextFormatter.cleanForWeChat(md)
        assertTrue(cleaned.contains("【核心结论】"))
        assertTrue(cleaned.contains("方案A 比 方案B 成本低 30%"))
        assertTrue(cleaned.contains("官方报告 (https://example.com/report)"))
        assertTrue(cleaned.contains("方案：A；成本：低；周期：1周"))
        assertTrue(cleaned.contains("• 第一条建议"))
        assertTrue(cleaned.contains("println(\"ok\")"))
        assertFalse(cleaned.contains("**"))
        assertFalse(cleaned.contains("###"))
        assertFalse(cleaned.contains("```"))
        assertFalse(cleaned.contains("| --- |"))
    }

    @Test
    fun urlFetcherBlocksPrivateNetworksAndExtractsArticleText() {
        assertTrue(UrlFetcher.isSafePublicUrl("https://example.com/news/123"))
        assertFalse(UrlFetcher.isSafePublicUrl("http://127.0.0.1:8080/secret"))
        assertFalse(UrlFetcher.isSafePublicUrl("http://localhost/admin"))
        assertFalse(UrlFetcher.isSafePublicUrl("http://192.168.1.1/router"))
        assertFalse(UrlFetcher.isSafePublicUrl("http://10.0.0.5/internal"))
        assertFalse(UrlFetcher.isSafePublicUrl("http://172.16.0.9/internal"))
        assertFalse(UrlFetcher.isSafePublicUrl("http://169.254.169.254/latest/meta-data"))
        assertFalse(UrlFetcher.isSafePublicUrl("file:///etc/passwd"))

        val html = """
            <html>
              <head><title>2026 技术研报</title><style>body{color:red}</style></head>
              <body>
                <nav>首页 导航栏 菜单</nav>
                <script>alert("ignore me");</script>
                <article>
                  <h1>端侧推理趋势</h1>
                  <p>2026年移动终端的推理延迟进一步下降，本地上下文缓存与渐进式披露成为主流工程范式，显著降低多轮对话成本并提升复杂任务的稳定性与响应速度。</p>
                  <p>同时在隐私保护方面，本地数据库持久化方案受到越来越多团队青睐，实现了离线可用与零中转泄露风险。</p>
                </article>
                <footer>版权所有 2026</footer>
              </body>
            </html>
        """.trimIndent()

        val page = UrlFetcher.extractReadablePage("https://example.com/report", html)
        assertEquals("2026 技术研报", page.title)
        assertTrue(page.content.contains("端侧推理趋势"))
        assertTrue(page.content.contains("本地上下文缓存"))
        assertFalse(page.content.contains("alert("))
        assertFalse(page.content.contains("首页 导航栏"))
        assertFalse(page.content.contains("版权所有"))
    }

    @Test
    fun emailSenderValidatesAndBuildsUtf8MimeAndWebhookBuildsJson() {
        assertTrue(EmailSender.isValidEmail("user@example.com"))
        assertFalse(EmailSender.isValidEmail("not-an-email"))
        assertFalse(EmailSender.isValidEmail("user@"))

        val mime = EmailSender.buildMimeMessage(
            from = "bot@example.com",
            to = "alice@example.com",
            subject = "每日AI调研简报",
            bodyText = "核心结论：一切正常。"
        )
        assertTrue(mime.contains("Subject: =?UTF-8?B?"))
        assertTrue(mime.contains("Content-Transfer-Encoding: base64"))
        assertTrue(mime.contains("From: <bot@example.com>"))
        assertTrue(mime.contains("To: <alice@example.com>"))

        val hookJson = JSONObject(WebhookClient.buildJsonPayload("feishu", "研发群", """{"status":"ok"}"""))
        assertEquals("wechatbot", hookJson.getString("source"))
        assertEquals("feishu", hookJson.getString("webhook"))
        assertEquals("ok", hookJson.getJSONObject("data").getString("status"))
    }

    @Test
    fun scheduleCalculatorComputesDailyWeeklyAndOnceTimestamps() {
        val tz = TimeZone.getTimeZone("Asia/Shanghai")
        // Wednesday 2026-12-16 10:00:00
        val wedMorning = Calendar.getInstance(tz).apply {
            set(2026, Calendar.DECEMBER, 16, 10, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

        // DAILY at 18:30 -> same day (Dec 16 18:30)
        val sameDay = TodoAndToolsRepository.computeNextRunAt(ScheduledJob.SCHEDULE_DAILY, 18, 30, "", wedMorning, tz)
        val sameDayCal = Calendar.getInstance(tz).apply { timeInMillis = sameDay }
        assertEquals(16, sameDayCal.get(Calendar.DAY_OF_MONTH))
        assertEquals(18, sameDayCal.get(Calendar.HOUR_OF_DAY))
        assertEquals(30, sameDayCal.get(Calendar.MINUTE))

        // DAILY at 08:30 -> next day (Dec 17 08:30)
        val nextDay = TodoAndToolsRepository.computeNextRunAt(ScheduledJob.SCHEDULE_DAILY, 8, 30, "", wedMorning, tz)
        val nextDayCal = Calendar.getInstance(tz).apply { timeInMillis = nextDay }
        assertEquals(17, nextDayCal.get(Calendar.DAY_OF_MONTH))
        assertEquals(8, nextDayCal.get(Calendar.HOUR_OF_DAY))

        // WEEKLY on Friday (5) at 17:00 -> Dec 18 17:00
        val nextFri = TodoAndToolsRepository.computeNextRunAt(ScheduledJob.SCHEDULE_WEEKLY, 17, 0, "5", wedMorning, tz)
        val friCal = Calendar.getInstance(tz).apply { timeInMillis = nextFri }
        assertEquals(18, friCal.get(Calendar.DAY_OF_MONTH))
        assertEquals(Calendar.FRIDAY, friCal.get(Calendar.DAY_OF_WEEK))

        // ONCE parser
        val onceMs = TodoAndToolsRepository.parseOnceDateTime("2026-12-20 09:15", wedMorning, tz)
        assertNotNull(onceMs)
        val onceCal = Calendar.getInstance(tz).apply { timeInMillis = onceMs!! }
        assertEquals(20, onceCal.get(Calendar.DAY_OF_MONTH))
        assertEquals(9, onceCal.get(Calendar.HOUR_OF_DAY))
        assertEquals(15, onceCal.get(Calendar.MINUTE))
    }

    @Test
    fun toolProtocolParserRecognizesAllDirectivesAndAutoUrlFetch() {
        val urlDir = ToolProtocolParser.parseDirective("[FETCH_URL:https://example.com/post]")
        assertTrue(urlDir is ToolDirective.FetchUrl)
        assertEquals("https://example.com/post", (urlDir as ToolDirective.FetchUrl).url)

        val emailDir = ToolProtocolParser.parseDirective("[SEND_EMAIL:alice@example.com|调研报告|结论如下]")
        assertTrue(emailDir is ToolDirective.SendEmail)
        emailDir as ToolDirective.SendEmail
        assertEquals("alice@example.com", emailDir.to)
        assertEquals("调研报告", emailDir.subject)
        assertEquals("结论如下", emailDir.body)

        val todoAdd = ToolProtocolParser.parseDirective("[TODO_ADD:准备周会材料|周五前]")
        assertTrue(todoAdd is ToolDirective.TodoAdd)
        assertEquals("准备周会材料", (todoAdd as ToolDirective.TodoAdd).content)
        assertEquals("周五前", todoAdd.dueText)

        assertTrue(ToolProtocolParser.parseDirective("[TODO_LIST]") is ToolDirective.TodoList)
        assertEquals("1", (ToolProtocolParser.parseDirective("[TODO_DONE:1]") as ToolDirective.TodoDone).target)

        val once = ToolProtocolParser.parseDirective("[SCHEDULE_ONCE:2026-12-17 09:00|提醒大家带护照]")
        assertTrue(once is ToolDirective.ScheduleOnce)
        assertEquals("2026-12-17 09:00", (once as ToolDirective.ScheduleOnce).dateTimeText)

        val daily = ToolProtocolParser.parseDirective("[SCHEDULE_DAILY:08:30|AI早报|汇总今日AI动态]")
        assertTrue(daily is ToolDirective.ScheduleDaily)
        assertEquals("AI早报", (daily as ToolDirective.ScheduleDaily).name)

        val hook = ToolProtocolParser.parseDirective("[CALL_WEBHOOK:feishu|周报已更新]")
        assertTrue(hook is ToolDirective.CallWebhook)
        assertEquals("feishu", (hook as ToolDirective.CallWebhook).webhookName)

        assertEquals(
            "https://example.com/a",
            ToolProtocolParser.detectAutoUrlToFetch("帮我总结一下 https://example.com/a")
        )
        assertNull(ToolProtocolParser.detectAutoUrlToFetch("今天去公园玩"))
        assertEquals("干净回复", ToolProtocolParser.stripAllDirectives("[SEND_EMAIL:a@b.com|t|b] 干净回复"))
    }

    @Test
    fun frozenSystemPromptOnlyDisclosesConfiguredEmailAndWebhooks() {
        val profile = GroupProfile(groupId = "notif:99", displayName = "项目群")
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

        val minimalPrompt = PromptAssembler.buildFrozenSystemPrompt(
            globalConfig = BotConfig(),
            profile = profile,
            runtime = runtime,
            dateIso = "2026-12-16",
            enabledWebhooks = emptyList()
        )
        assertFalse(minimalPrompt.contains("[SEND_EMAIL:"))
        assertFalse(minimalPrompt.contains("[CALL_WEBHOOK:"))
        assertTrue(minimalPrompt.contains("[TODO_ADD:"))
        assertTrue(minimalPrompt.contains("[SCHEDULE_ONCE:"))
        assertTrue(minimalPrompt.contains("严禁输出任何 Markdown"))

        val fullConfig = BotConfig(
            emailConfig = EmailConfig(
                enabled = true,
                provider = EmailConfig.PROVIDER_SMTP,
                smtpHost = "smtp.example.com",
                smtpPort = 465,
                username = "bot@example.com",
                passwordOrApiKey = "app-password",
                defaultRecipient = "owner@example.com"
            )
        )
        val hooks = listOf(WebhookConfig(name = "feishu", description = "飞书群通知", url = "https://example.com/hook"))
        val fullPrompt = PromptAssembler.buildFrozenSystemPrompt(
            globalConfig = fullConfig,
            profile = profile,
            runtime = runtime,
            dateIso = "2026-12-16",
            enabledWebhooks = hooks
        )
        assertTrue(fullPrompt.contains("[SEND_EMAIL:"))
        assertTrue(fullPrompt.contains("[CALL_WEBHOOK:"))
        assertTrue(fullPrompt.contains("feishu(飞书群通知)"))
    }
}
