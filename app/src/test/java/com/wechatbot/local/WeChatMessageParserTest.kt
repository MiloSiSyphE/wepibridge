package com.wechatbot.local

import com.wechatbot.local.wechat.RawNotificationPayload
import com.wechatbot.local.wechat.WeChatMessageParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatMessageParserTest {

    @Test
    fun standardGroupNotificationExtractsSenderGroupAndPrompt() {
        val payload = RawNotificationPayload(
            title = "家人群",
            text = "张三: @机器人 今天天气怎么样",
            bigText = null,
            messagingGroupTitle = null,
            messagingSender = null,
            messagingText = null
        )

        val result = WeChatMessageParser.parse(
            payload = payload,
            triggerKeywords = listOf("@机器人"),
            groupWhitelist = emptySet()
        )

        assertTrue(result is WeChatMessageParser.ParseResult.Prompt)
        val prompt = result as WeChatMessageParser.ParseResult.Prompt
        assertEquals("家人群", prompt.groupName)
        assertEquals("张三", prompt.sender)
        assertEquals("今天天气怎么样", prompt.cleanPrompt)
    }

    @Test
    fun unreadBadgeAndFourPerEmSpaceAreStrippedCleanly() {
        val payload = RawNotificationPayload(
            title = "技术交流群",
            text = "[3条][有人@我]李四: @机器人\u2005解释一下量子力学",
            bigText = null,
            messagingGroupTitle = null,
            messagingSender = null,
            messagingText = null
        )

        val result = WeChatMessageParser.parse(
            payload = payload,
            triggerKeywords = listOf("@机器人"),
            groupWhitelist = emptySet()
        )

        assertTrue(result is WeChatMessageParser.ParseResult.Prompt)
        val prompt = result as WeChatMessageParser.ParseResult.Prompt
        assertEquals("技术交流群", prompt.groupName)
        assertEquals("李四", prompt.sender)
        assertEquals("解释一下量子力学", prompt.cleanPrompt)
    }

    @Test
    fun multipleTriggerKeywordsSupportCaseInsensitiveMatch() {
        val payload = RawNotificationPayload(
            title = "AI研发群",
            text = "Alice：@ai 写一首五言绝句",
            bigText = null,
            messagingGroupTitle = null,
            messagingSender = null,
            messagingText = null
        )

        val result = WeChatMessageParser.parse(
            payload = payload,
            triggerKeywords = listOf("@机器人", "@AI"),
            groupWhitelist = emptySet()
        )

        assertTrue(result is WeChatMessageParser.ParseResult.Prompt)
        val prompt = result as WeChatMessageParser.ParseResult.Prompt
        assertEquals("Alice", prompt.sender)
        assertEquals("写一首五言绝句", prompt.cleanPrompt)
    }

    @Test
    fun groupWhitelistAllowsMatchingGroupAndSkipsOthers() {
        val payloadAllowed = RawNotificationPayload(
            title = "核心项目群",
            text = "王五: @机器人 汇总一下",
            bigText = null,
            messagingGroupTitle = null,
            messagingSender = null,
            messagingText = null
        )
        val payloadBlocked = payloadAllowed.copy(title = "闲聊水群")

        val whitelist = setOf("核心项目群")

        val allowed = WeChatMessageParser.parse(payloadAllowed, listOf("@机器人"), whitelist)
        val blocked = WeChatMessageParser.parse(payloadBlocked, listOf("@机器人"), whitelist)

        assertTrue(allowed is WeChatMessageParser.ParseResult.Prompt)
        assertTrue(blocked is WeChatMessageParser.ParseResult.Skip)
    }

    @Test
    fun clearMemoryCommandIsRecognized() {
        val payload = RawNotificationPayload(
            title = "测试群",
            text = "王五: @机器人 清除记忆！",
            bigText = null,
            messagingGroupTitle = null,
            messagingSender = null,
            messagingText = null
        )

        val result = WeChatMessageParser.parse(
            payload = payload,
            triggerKeywords = listOf("@机器人"),
            groupWhitelist = emptySet()
        )

        assertTrue(result is WeChatMessageParser.ParseResult.ClearMemory)
        val cmd = result as WeChatMessageParser.ParseResult.ClearMemory
        assertEquals("测试群", cmd.groupName)
        assertEquals("王五", cmd.sender)
    }

    @Test
    fun selfSentMessageIsRejectedToPreventLoop() {
        val payloadCn = RawNotificationPayload(
            title = "测试群",
            text = "我: @机器人 测试",
            bigText = null,
            messagingGroupTitle = null,
            messagingSender = null,
            messagingText = null
        )
        val payloadEn = payloadCn.copy(text = "You: @机器人 test")

        val resultCn = WeChatMessageParser.parse(payloadCn, listOf("@机器人"), emptySet())
        val resultEn = WeChatMessageParser.parse(payloadEn, listOf("@机器人"), emptySet())

        assertTrue(resultCn is WeChatMessageParser.ParseResult.Skip)
        assertTrue(resultEn is WeChatMessageParser.ParseResult.Skip)
    }

    @Test
    fun nonMatchingMessageAndEmptyPromptAreSkipped() {
        val noKeyword = RawNotificationPayload(
            title = "测试群",
            text = "张三: 今晚吃什么",
            bigText = null,
            messagingGroupTitle = null,
            messagingSender = null,
            messagingText = null
        )
        val onlyKeyword = noKeyword.copy(text = "张三: @机器人   ")

        assertTrue(WeChatMessageParser.parse(noKeyword, listOf("@机器人"), emptySet()) is WeChatMessageParser.ParseResult.Skip)
        assertTrue(WeChatMessageParser.parse(onlyKeyword, listOf("@机器人"), emptySet()) is WeChatMessageParser.ParseResult.Skip)
    }

    @Test
    fun urlColonIsNotMistakenForSenderPrefix() {
        val payload = RawNotificationPayload(
            title = "链接分享群",
            text = "https://example.com @机器人 总结一下",
            bigText = null,
            messagingGroupTitle = null,
            messagingSender = null,
            messagingText = null
        )

        val result = WeChatMessageParser.parse(
            payload = payload,
            triggerKeywords = listOf("@机器人"),
            groupWhitelist = emptySet()
        )

        assertTrue(result is WeChatMessageParser.ParseResult.Prompt)
        val prompt = result as WeChatMessageParser.ParseResult.Prompt
        assertEquals("", prompt.sender)
        assertEquals("https://example.com 总结一下", prompt.cleanPrompt)
    }

    @Test
    fun messagingStyleFieldsTakePrecedenceOverFallbackExtras() {
        val payload = RawNotificationPayload(
            title = "旧标题",
            text = "旧文本",
            bigText = null,
            messagingGroupTitle = "真实群聊",
            messagingSender = "赵六",
            messagingText = "@机器人 帮我润色这段话"
        )

        val result = WeChatMessageParser.parse(
            payload = payload,
            triggerKeywords = listOf("@机器人"),
            groupWhitelist = emptySet()
        )

        assertTrue(result is WeChatMessageParser.ParseResult.Prompt)
        val prompt = result as WeChatMessageParser.ParseResult.Prompt
        assertEquals("真实群聊", prompt.groupName)
        assertEquals("赵六", prompt.sender)
        assertEquals("帮我润色这段话", prompt.cleanPrompt)
    }

    @Test
    fun rememberForgetAndViewMemoryCommandsAreRecognized() {
        val rememberPayload = RawNotificationPayload(
            title = "测试群",
            text = "张三: @机器人 记住：每周六下午三点集合",
            bigText = null,
            messagingGroupTitle = null,
            messagingSender = null,
            messagingText = null
        )
        val forgetPayload = rememberPayload.copy(text = "张三: @机器人 遗忘全部！")
        val viewPayload = rememberPayload.copy(text = "张三: @机器人 查看记忆")

        val remember = WeChatMessageParser.parse(rememberPayload, listOf("@机器人"), emptySet())
        assertTrue(remember is WeChatMessageParser.ParseResult.RememberFact)
        assertEquals("每周六下午三点集合", (remember as WeChatMessageParser.ParseResult.RememberFact).fact)

        val forget = WeChatMessageParser.parse(forgetPayload, listOf("@机器人"), emptySet())
        assertTrue(forget is WeChatMessageParser.ParseResult.ForgetAll)

        val view = WeChatMessageParser.parse(viewPayload, listOf("@机器人"), emptySet())
        assertTrue(view is WeChatMessageParser.ParseResult.ViewMemory)

        val newSessionPayload = rememberPayload.copy(text = "张三: @机器人 新开会话")
        val newSession = WeChatMessageParser.parse(newSessionPayload, listOf("@机器人"), emptySet())
        assertTrue(newSession is WeChatMessageParser.ParseResult.NewSession)
    }

    @Test
    fun quotedMessageWithAtMentionExtractsQuoteAndPrompt() {
        val payload = RawNotificationPayload(
            title = "活动群",
            text = "张三: 「李四：明天下午3点公园2号场」\n- - - - - - - - -\n@机器人 帮我整理一下",
            bigText = null,
            messagingGroupTitle = null,
            messagingSender = null,
            messagingText = null
        )

        val result = WeChatMessageParser.parse(payload, listOf("@机器人"), emptySet())
        assertTrue(result is WeChatMessageParser.ParseResult.Prompt)
        val prompt = result as WeChatMessageParser.ParseResult.Prompt
        assertEquals("张三", prompt.sender)
        assertEquals("李四：明天下午3点公园2号场", prompt.quotedContent)
        assertEquals("帮我整理一下", prompt.cleanPrompt)
        assertTrue(prompt.isQuoteReply)
    }

    @Test
    fun quotedMessageWithOnlyAtOrRememberCommandWorksCleanly() {
        val quoteOnlyAt = RawNotificationPayload(
            title = "活动群",
            text = "张三: 「李四：明天下午3点公园2号场」\n------\n@机器人",
            bigText = null,
            messagingGroupTitle = null,
            messagingSender = null,
            messagingText = null
        )
        val quoteRemember = quoteOnlyAt.copy(
            text = "张三: 「李四：每周六上午9点固定训练」\n------\n@机器人 记住"
        )

        val atResult = WeChatMessageParser.parse(quoteOnlyAt, listOf("@机器人"), emptySet())
        assertTrue(atResult is WeChatMessageParser.ParseResult.Prompt)
        val prompt = atResult as WeChatMessageParser.ParseResult.Prompt
        assertEquals("李四：明天下午3点公园2号场", prompt.quotedContent)
        assertEquals("", prompt.cleanPrompt)

        val rememberResult = WeChatMessageParser.parse(quoteRemember, listOf("@机器人"), emptySet())
        assertTrue(rememberResult is WeChatMessageParser.ParseResult.RememberFact)
        assertEquals("李四：每周六上午9点固定训练", (rememberResult as WeChatMessageParser.ParseResult.RememberFact).fact)
    }

    @Test
    fun mentionInsideQuotedTextDoesNotFalseTriggerWhenReplyHasNoTrigger() {
        val payload = RawNotificationPayload(
            title = "闲聊群",
            text = "张三: 「李四：@机器人 今天天气怎么样」\n------\n哈哈说得真准",
            bigText = null,
            messagingGroupTitle = null,
            messagingSender = null,
            messagingText = null
        )

        val extracted = (WeChatMessageParser.extractMessage(payload) as WeChatMessageParser.ExtractResult.Message).extracted
        val trigger = WeChatMessageParser.analyzeTrigger(extracted, listOf("@机器人"))
        assertTrue(trigger is WeChatMessageParser.TriggerResult.NotTriggered)
    }

    @Test
    fun quoteTagPlaceholderAndBareMentionAndBigTextAreHandled() {
        val quoteTagPayload = RawNotificationPayload(
            title = "产品群",
            text = "[有人@我][引用消息]王五: @机器人",
            bigText = null,
            messagingGroupTitle = null,
            messagingSender = null,
            messagingText = null
        )
        val extracted = (WeChatMessageParser.extractMessage(quoteTagPayload) as WeChatMessageParser.ExtractResult.Message).extracted
        val trigger = WeChatMessageParser.analyzeTrigger(extracted, listOf("@机器人"))
        assertTrue(trigger is WeChatMessageParser.TriggerResult.BareMention)
        val bare = trigger as WeChatMessageParser.TriggerResult.BareMention
        assertEquals("王五", bare.sender)
        assertTrue(bare.isQuoteReply)

        val bigTextPayload = RawNotificationPayload(
            title = "产品群",
            text = "王五: @机器人",
            bigText = "王五: 「赵六：请评估一下方案C」\n------\n@机器人 怎么看",
            messagingGroupTitle = null,
            messagingSender = null,
            messagingText = null
        )
        val bigResult = WeChatMessageParser.parse(bigTextPayload, listOf("@机器人"), emptySet())
        assertTrue(bigResult is WeChatMessageParser.ParseResult.Prompt)
        val bigPrompt = bigResult as WeChatMessageParser.ParseResult.Prompt
        assertEquals("赵六：请评估一下方案C", bigPrompt.quotedContent)
        assertEquals("怎么看", bigPrompt.cleanPrompt)

        val inlineQuote = RawNotificationPayload(
            title = "产品群",
            text = "王五: 「赵六：下午三点开会」 @机器人 帮我记一下",
            bigText = null,
            messagingGroupTitle = null,
            messagingSender = null,
            messagingText = null
        )
        val inlineResult = WeChatMessageParser.parse(inlineQuote, listOf("@机器人"), emptySet())
        assertTrue(inlineResult is WeChatMessageParser.ParseResult.Prompt)
        val inlinePrompt = inlineResult as WeChatMessageParser.ParseResult.Prompt
        assertEquals("赵六：下午三点开会", inlinePrompt.quotedContent)
        assertEquals("帮我记一下", inlinePrompt.cleanPrompt)

        val normalCornerBrackets = RawNotificationPayload(
            title = "读书群",
            text = "王五: 「三体」 @机器人 值得看吗",
            bigText = null,
            messagingGroupTitle = null,
            messagingSender = null,
            messagingText = null
        )
        val normalResult = WeChatMessageParser.parse(normalCornerBrackets, listOf("@机器人"), emptySet())
        assertTrue(normalResult is WeChatMessageParser.ParseResult.Prompt)
        val normalPrompt = normalResult as WeChatMessageParser.ParseResult.Prompt
        assertEquals(null, normalPrompt.quotedContent)
        assertEquals("「三体」 值得看吗", normalPrompt.cleanPrompt)
    }
}
