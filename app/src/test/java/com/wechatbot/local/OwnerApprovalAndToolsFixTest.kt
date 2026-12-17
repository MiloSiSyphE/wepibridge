package com.wechatbot.local

import com.wechatbot.local.config.BotConfig
import com.wechatbot.local.llm.LlmApiClient
import com.wechatbot.local.tools.ApprovalDecision
import com.wechatbot.local.tools.OwnerApprovalParser
import com.wechatbot.local.tools.ScheduledJob
import com.wechatbot.local.tools.TodoAndToolsRepository
import com.wechatbot.local.tools.ToolDirective
import com.wechatbot.local.tools.ToolProtocolParser
import com.wechatbot.local.wechat.ExtractedMessage
import com.wechatbot.local.wiki.WikiDisclosureRouter
import com.wechatbot.local.wiki.WikiRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class OwnerApprovalAndToolsFixTest {

    @Test
    fun parsesScheduledJobDirectiveEvenWithAccompanyingProseOrFullWidthSymbols() {
        val replyWithProse =
            "我先按「上海、每天北京时间早上6:00」为你准备定时提醒：\n" +
                "[SCHEDULE_DAILY:06:00|上海出门天气提醒|联网查询上海今日气温、风雨情况并给出穿衣和带伞建议]"
        val parsed = ToolProtocolParser.parseDirective(replyWithProse)
        assertTrue("Expected ScheduleDaily even with prose, got $parsed", parsed is ToolDirective.ScheduleDaily)
        parsed as ToolDirective.ScheduleDaily
        assertEquals("06:00", parsed.timeText)
        assertEquals("上海出门天气提醒", parsed.name)
        assertTrue(parsed.prompt.contains("带伞"))

        // 2-part shorthand + full-width pipe/colon
        val twoPart = ToolProtocolParser.parseDirective("[SCHEDULE_DAILY:6：00｜查询上海出门天气和穿衣建议]")
        assertTrue(twoPart is ToolDirective.ScheduleDaily)
        twoPart as ToolDirective.ScheduleDaily
        assertEquals("06:00", twoPart.timeText)
        assertEquals("查询上海出门天气和穿衣建议", twoPart.prompt)

        // Weekly directive
        val weekly = ToolProtocolParser.parseDirective("[SCHEDULE_WEEKLY:1,3,5|08:30|周一三五早报|汇总AI与市场要闻]")
        assertTrue(weekly is ToolDirective.ScheduleWeekly)
        weekly as ToolDirective.ScheduleWeekly
        assertEquals("1,3,5", weekly.daysOfWeek)
        assertEquals("08:30", weekly.timeText)
        assertEquals("周一三五早报", weekly.name)

        // Documentation template citation must NOT trigger execution
        val docExample = "支持格式为 `[SCHEDULE_DAILY:HH:mm|任务名|执行提示词]`，请按此使用。"
        assertNull(ToolProtocolParser.parseDirective(docExample))
    }

    @Test
    fun detectsScheduleIntentAndPreDisclosesToolsWiki() {
        val prompt = "每天北京时间六点，提醒群友出门天气/风雨/衣服和伞。"
        assertTrue(ToolProtocolParser.looksLikeScheduleCreationRequest(prompt))
        assertFalse(ToolProtocolParser.looksLikeScheduleCreationRequest("今天上海天气怎么样？"))

        val docs = WikiDisclosureRouter.selectPreDisclosureDocs(
            prompt = prompt,
            quotedContent = null,
            longTermEnabled = false,
            longTermMemory = "",
            alreadyDisclosed = emptySet()
        )
        assertTrue("Expected tools wiki pre-disclosed, got $docs", WikiRepository.DOC_TOOLS in docs)
    }

    @Test
    fun ownerApprovalParserEnforcesOwnerGateAndHandlesWeChatQuoteVariants() {
        val now = 1_700_000_000_000L
        val pendingJob = ScheduledJob(
            id = 7L,
            name = "上海出门天气提醒",
            groupId = "notif:100",
            groupName = "测试群",
            scheduleType = ScheduledJob.SCHEDULE_DAILY,
            hour = 6,
            minute = 0,
            payload = "查询上海天气与穿衣建议",
            enabled = false,
            approvalStatus = ScheduledJob.APPROVAL_PENDING,
            requestedBy = "群友A",
            createdAt = now - 60_000L
        )
        val owners = listOf("群主一号", "OwnerAlias")
        val triggers = listOf("@助手")

        // 1. Owner quotes pending confirmation card and replies "确认" (no @bot needed)
        val ownerQuoteConfirm = ExtractedMessage(
            groupName = "测试群",
            sender = "群主一号",
            messageContent = "「助手: 【待机主确认定时任务 #7】上海出门天气提醒」\n------\n确认",
            quotedContent = "助手: 【待机主确认定时任务 #7】上海出门天气提醒",
            isQuoteReply = true
        )
        val d1 = OwnerApprovalParser.parse(ownerQuoteConfirm, triggers, listOf(pendingJob), owners, now)
        assertTrue(d1 is ApprovalDecision.Approve)
        assertEquals(7L, (d1 as ApprovalDecision.Approve).job.id)

        // 2. Owner quote-replies "取消"
        val ownerReject = ExtractedMessage(
            groupName = "测试群",
            sender = "OwnerAlias",
            messageContent = "取消",
            quotedContent = null,
            isQuoteReply = true
        )
        val d2 = OwnerApprovalParser.parse(ownerReject, triggers, listOf(pendingJob), owners, now)
        assertTrue(d2 is ApprovalDecision.Reject)

        // 3. WeChat 8.0 stripped-quote notification (no quote block/tag, Owner says "确认" within 30 min)
        val ownerStrippedQuote = ExtractedMessage(
            groupName = "测试群",
            sender = "群主一号",
            messageContent = "确认",
            quotedContent = null,
            isQuoteReply = false
        )
        val d3 = OwnerApprovalParser.parse(ownerStrippedQuote, triggers, listOf(pendingJob), owners, now)
        assertTrue(d3 is ApprovalDecision.Approve)

        // 4. Non-owner explicitly quoting pending confirmation card -> Unauthorized
        val nonOwnerAttempt = ExtractedMessage(
            groupName = "测试群",
            sender = "群友A",
            messageContent = "「助手: 【待机主确认定时任务 #7】」\n------\n确认",
            quotedContent = "助手: 【待机主确认定时任务 #7】",
            isQuoteReply = true
        )
        val d4 = OwnerApprovalParser.parse(nonOwnerAttempt, triggers, listOf(pendingJob), owners, now)
        assertTrue(d4 is ApprovalDecision.Unauthorized)

        // 5. Non-owner casually saying "确认" in unrelated chat -> ignored (null)
        val casualChat = ExtractedMessage(
            groupName = "测试群",
            sender = "群友B",
            messageContent = "确认",
            quotedContent = null,
            isQuoteReply = false
        )
        assertNull(OwnerApprovalParser.parse(casualChat, triggers, listOf(pendingJob), owners, now))

        // 6. Owner not configured yet -> OwnerNotConfigured when quoting confirmation card
        val d6 = OwnerApprovalParser.parse(ownerQuoteConfirm, triggers, listOf(pendingJob), emptyList(), now)
        assertTrue(d6 is ApprovalDecision.OwnerNotConfigured)

        // 7. BotConfig owner matching helper
        val cfg = BotConfig(ownerNamesRaw = "群主一号，OwnerAlias")
        assertTrue(cfg.isOwnerSender("群主一号"))
        assertTrue(cfg.isOwnerSender("owneralias"))
        assertFalse(cfg.isOwnerSender("群友A"))
    }

    @Test
    fun retryPlanHttp1FallbackAndScheduleListFormattingWork() {
        // Delayed retry backoff: +5m -> +15m -> +30m -> exhausted (null)
        assertEquals(5, TodoAndToolsRepository.computeFailureRetryDelayMinutes(0))
        assertEquals(15, TodoAndToolsRepository.computeFailureRetryDelayMinutes(1))
        assertEquals(30, TodoAndToolsRepository.computeFailureRetryDelayMinutes(2))
        assertNull(TodoAndToolsRepository.computeFailureRetryDelayMinutes(3))

        // OkHttp HTTP/1.1 fallback after IOException ("connection closed")
        assertFalse(LlmApiClient.shouldUseHttp1Fallback(1, null, freshConnection = false))
        assertTrue(LlmApiClient.shouldUseHttp1Fallback(2, IOException("connection closed"), freshConnection = false))
        assertFalse(LlmApiClient.shouldUseHttp1Fallback(2, IllegalStateException("HTTP 502"), freshConnection = false))
        assertTrue(LlmApiClient.shouldUseHttp1Fallback(3, IllegalStateException("HTTP 502"), freshConnection = false))
        assertTrue(LlmApiClient.shouldUseHttp1Fallback(2, null, freshConnection = true))

        // [SCHEDULE_LIST] directive parsing & stripping
        assertTrue(ToolProtocolParser.parseDirective("[SCHEDULE_LIST]") is ToolDirective.ScheduleList)
        assertEquals("任务列表如下", ToolProtocolParser.stripAllDirectives("[SCHEDULE_LIST] 任务列表如下"))

        // Job status summary formatting
        val jobs = listOf(
            ScheduledJob(
                id = 1L,
                name = "早间天气提醒",
                groupId = "notif:1",
                groupName = "测试群",
                scheduleType = ScheduledJob.SCHEDULE_DAILY,
                hour = 6,
                minute = 0,
                nextRunAt = 1_797_544_800_000L,
                payload = "查询天气",
                enabled = true,
                approvalStatus = ScheduledJob.APPROVAL_APPROVED,
                retryCount = 1,
                lastRunAt = 1_797_458_449_000L,
                lastResult = "待第1次补跑(06:05)：网络请求失败: connection closed"
            ),
            ScheduledJob(
                id = 3L,
                name = "晚间复盘",
                groupId = "notif:1",
                groupName = "测试群",
                scheduleType = ScheduledJob.SCHEDULE_DAILY,
                hour = 21,
                minute = 0,
                payload = "整理复盘",
                enabled = false,
                approvalStatus = ScheduledJob.APPROVAL_PENDING,
                requestedBy = "群友A"
            )
        )
        val summary = TodoAndToolsRepository.formatJobsSummary(jobs, "测试群")
        assertTrue(summary.contains("#1 早间天气提醒"))
        assertTrue(summary.contains("等待第1次补跑"))
        assertTrue(summary.contains("connection closed"))
        assertTrue(summary.contains("#3 晚间复盘"))
        assertTrue(summary.contains("待机主确认"))
    }
}
