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
}
