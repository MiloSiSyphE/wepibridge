package com.wechatbot.local

import com.wechatbot.local.config.BotConfig
import com.wechatbot.local.memory.AmbientMessage
import com.wechatbot.local.memory.ChatMessage
import com.wechatbot.local.memory.GroupSession
import com.wechatbot.local.memory.PromptAssembler
import com.wechatbot.local.profile.GroupProfile
import com.wechatbot.local.wiki.WikiRepository
import com.wechatbot.local.wiki.WikiRuntimeContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptAssemblerTest {

    private val globalConfig = BotConfig(
        modelName = "global-model",
        systemPrompt = "全局默认人设"
    )

    private fun sampleRuntime(profile: GroupProfile, model: String = "custom-model"): WikiRuntimeContext {
        return WikiRuntimeContext(
            appVersion = "1.1.0",
            effectiveModel = model,
            summaryModel = "",
            groupName = profile.displayName,
            triggerKeywords = listOf("@机器人"),
            maxReplyChars = profile.maxReplyChars,
            replyChannelMode = "RemoteInput",
            sessionMaxRounds = profile.shortTermMaxRounds,
            sessionStatusSummary = "Session#e1（已对话 0/12 轮）",
            longTermEnabled = profile.longTermEnabled,
            longTermMemory = profile.longTermMemory
        )
    }

    @Test
    fun frozenSystemPromptIsCompactStaticAndHidesFullLongTermAndWikiProse() {
        val profile = GroupProfile(
            groupId = "notif:1001",
            notificationId = 1001,
            displayName = "周末运动群",
            systemPromptOverride = "你是群里的热心体育教练",
            longTermEnabled = true,
            longTermMemory = "- 常去公园2号场地：每次周五晚上预约，费用AA平摊\n- 周六下午固定活动：三点集合热身半小时",
            maxReplyChars = 120
        )

        val runtime = sampleRuntime(profile, model = "demo-pro-model")
        val frozen1 = PromptAssembler.buildFrozenSystemPrompt(globalConfig, profile, runtime)
        val frozen2 = PromptAssembler.buildFrozenSystemPrompt(globalConfig, profile, runtime)

        // Strictly deterministic for Prefix KV Cache.
        assertEquals(frozen1, frozen2)
        assertTrue(frozen1.contains("你是群里的热心体育教练"))
        assertFalse(frozen1.contains("全局默认人设"))
        assertTrue(frozen1.contains("demo-pro-model"))
        assertTrue(frozen1.contains("控制在约 120 字以内"))
        assertTrue(frozen1.contains("[FETCH_WIKI:"))
        assertTrue(frozen1.contains("- identity："))
        assertTrue(frozen1.contains("- group_memory：本群长期记忆卡片（共 2 条"))
        // Full long-term details must NOT be dumped into L0 system prompt.
        assertFalse(frozen1.contains("费用AA平摊"))
        assertFalse(frozen1.contains("热身半小时"))
    }

    @Test
    fun sessionTurnAppendsAmbientDeltaAndWikiDocsToTailPreservingPrefix() {
        val profile = GroupProfile(
            groupId = "notif:1002",
            displayName = "技术交流群",
            longTermEnabled = true,
            longTermMemory = "- 每周五下午做技术分享"
        )
        val runtime = sampleRuntime(profile, model = "coder-model")
        val frozenSystem = PromptAssembler.buildFrozenSystemPrompt(globalConfig, profile, runtime)
        val session = GroupSession(
            sessionId = "notif:1002#e1",
            groupId = profile.groupId,
            epoch = 1,
            isActive = true,
            modelName = "coder-model",
            profileFingerprint = PromptAssembler.computeProfileFingerprint(globalConfig, profile),
            frozenSystemPrompt = frozenSystem,
            disclosedDocs = emptySet(),
            lastAmbientId = 0L,
            turnCount = 1,
            createdAt = 1_700_000_000_000L,
            lastActiveAt = 1_700_000_010_000L
        )

        val history = listOf(
            ChatMessage("user", "[Alice] 你好"),
            ChatMessage("assistant", "你好呀，有什么可以帮忙？")
        )
        val ambientDelta = listOf(
            AmbientMessage(10, profile.groupId, "Bob", "刚才聊到模型版本", 1_700_000_060_000L)
        )
        val identityDoc = WikiRepository.renderDoc(WikiRepository.DOC_IDENTITY, runtime)!!

        val assembled = PromptAssembler.assembleSessionTurn(
            session = session,
            sessionHistory = history,
            ambientDelta = ambientDelta,
            preDisclosedDocs = listOf(identityDoc),
            currentSender = "Bob",
            currentPrompt = "你现在用的是什么模型"
        )

        // Frozen system prompt and earlier history remain 100% untouched.
        assertEquals(frozenSystem, assembled.systemPrompt)
        assertEquals(history, assembled.historyMessages)

        // Incremental ambient delta and disclosed wiki live in the new tail user message.
        assertTrue(assembled.currentUserMessage.contains("<ambient_delta"))
        assertTrue(assembled.currentUserMessage.contains("Bob] 刚才聊到模型版本"))
        assertTrue(assembled.currentUserMessage.contains("<wiki_doc id=\"identity\""))
        assertTrue(assembled.currentUserMessage.contains("coder-model"))
        assertTrue(assembled.currentUserMessage.contains("[Bob] 你现在用的是什么模型"))
        assertEquals(listOf("identity"), assembled.preDisclosedDocIds)
    }

    @Test
    fun quotedReplyAndBareMentionWorkInsideSessionTurn() {
        val profile = GroupProfile(groupId = "notif:1003", displayName = "产品讨论群")
        val session = GroupSession(
            sessionId = "notif:1003#e1",
            groupId = profile.groupId,
            epoch = 1,
            isActive = true,
            modelName = "global-model",
            profileFingerprint = "fp",
            frozenSystemPrompt = "frozen",
            disclosedDocs = emptySet(),
            lastAmbientId = 0L,
            turnCount = 0,
            createdAt = 1L,
            lastActiveAt = 1L
        )
        val ambient = listOf(
            AmbientMessage(1, profile.groupId, "李四", "方案B成本更低但上线慢一周", 1_700_000_000_000L)
        )

        val quotedTurn = PromptAssembler.assembleSessionTurn(
            session = session,
            sessionHistory = emptyList(),
            ambientDelta = ambient,
            preDisclosedDocs = emptyList(),
            currentSender = "张三",
            currentPrompt = "",
            quotedContent = "李四：方案B成本更低但上线慢一周",
            isQuoteReply = true
        )
        assertTrue(quotedTurn.currentUserMessage.contains("引用了消息「李四：方案B成本更低但上线慢一周」"))
        assertTrue(quotedTurn.currentUserMessage.contains("直接针对被引用的消息进行专业回应"))

        val bareTurn = PromptAssembler.assembleSessionTurn(
            session = session,
            sessionHistory = emptyList(),
            ambientDelta = ambient,
            preDisclosedDocs = emptyList(),
            currentSender = "张三",
            currentPrompt = "",
            isBareMention = true
        )
        assertTrue(bareTurn.currentUserMessage.contains("只 @ 了你"))
    }

    @Test
    fun profileFingerprintTracksModelAndPersonaChangesOnly() {
        val base = GroupProfile(
            groupId = "notif:1004",
            displayName = "研发群",
            modelOverride = "model-a",
            systemPromptOverride = "人设A",
            turnsSinceSummary = 1,
            lastActiveAt = 100L
        )
        val sameRelevant = base.copy(turnsSinceSummary = 5, lastActiveAt = 999L, longTermMemory = "- 新增事实")
        val diffModel = base.copy(modelOverride = "model-b")
        val diffPrompt = base.copy(systemPromptOverride = "人设B")

        val fpBase = PromptAssembler.computeProfileFingerprint(globalConfig, base)
        assertEquals(fpBase, PromptAssembler.computeProfileFingerprint(globalConfig, sameRelevant))
        assertNotEquals(fpBase, PromptAssembler.computeProfileFingerprint(globalConfig, diffModel))
        assertNotEquals(fpBase, PromptAssembler.computeProfileFingerprint(globalConfig, diffPrompt))
    }
}
