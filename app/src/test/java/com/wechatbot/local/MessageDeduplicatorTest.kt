package com.wechatbot.local

import com.wechatbot.local.wechat.MessageDeduplicator
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class MessageDeduplicatorTest {

    @Before
    fun setUp() {
        MessageDeduplicator.reset()
    }

    @Test
    fun blocksDuplicateWhileInFlightEvenAfterThirtySeconds() {
        val t0 = 1_000_000L
        assertFalse(
            MessageDeduplicator.isDuplicate("k1", 100L, "测试群", "张三", "@机器人 介绍一下你自己", t0)
        )
        MessageDeduplicator.markInFlight("测试群", "张三", "@机器人 介绍一下你自己")

        // Even 45s later with a new notification key/when timestamp, in-flight request must be deduplicated.
        assertTrue(
            MessageDeduplicator.isDuplicate("k2", 200L, "测试群", "张三", "@机器人 介绍一下你自己", t0 + 45_000L)
        )

        MessageDeduplicator.clearInFlight("测试群", "张三", "@机器人 介绍一下你自己", t0 + 46_000L)

        // Within 30s after completion, late re-posts are still skipped.
        assertTrue(
            MessageDeduplicator.isDuplicate("k3", 300L, "测试群", "张三", "@机器人 介绍一下你自己", t0 + 60_000L)
        )
        // After 30s past completion, the user can intentionally ask again.
        assertFalse(
            MessageDeduplicator.isDuplicate("k4", 400L, "测试群", "张三", "@机器人 介绍一下你自己", t0 + 80_000L)
        )
    }

    @Test
    fun detectsBotOwnReplyIncludingTruncatedPreview() {
        val t0 = 2_000_000L
        MessageDeduplicator.recordBotReply("测试群", "大家好！我是你的微信群聊助手，随时欢迎找我聊天。", t0)

        assertTrue(
            MessageDeduplicator.isBotOwnReply("测试群", "大家好！我是你的微信群聊助手…", emptyList(), t0 + 2_000L)
        )
        assertFalse(
            MessageDeduplicator.isBotOwnReply("测试群", "今天晚上几点打球", emptyList(), t0 + 2_000L)
        )
    }
}
