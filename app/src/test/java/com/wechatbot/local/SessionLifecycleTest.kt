package com.wechatbot.local

import com.wechatbot.local.config.BotConfig
import com.wechatbot.local.memory.GroupSession
import com.wechatbot.local.memory.MemoryProfileRepository
import com.wechatbot.local.memory.PromptAssembler
import com.wechatbot.local.memory.SessionCompactor
import com.wechatbot.local.memory.TokenEstimator
import com.wechatbot.local.profile.GroupProfile
import com.wechatbot.local.wiki.WikiRuntimeContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionLifecycleTest {

    private val baseNow = 1_700_000_000_000L

    private fun makeSession(
        tokens: Int,
        turns: Int,
        idleMinutes: Long,
        fingerprint: String = "fp-1"
    ): GroupSession {
        return GroupSession(
            sessionId = "notif:1#e1",
            groupId = "notif:1",
            epoch = 1,
            isActive = true,
            modelName = "demo-model",
            profileFingerprint = fingerprint,
            frozenSystemPrompt = "frozen",
            turnCount = turns,
            estimatedTokens = tokens,
            createdAt = baseNow - idleMinutes * 60_000L - 60_000L,
            lastActiveAt = baseNow - idleMinutes * 60_000L
        )
    }

    @Test
    fun hotSessionWithinBudgetIsReusedAndLargeTokenBudgetTriggersRotation() {
        val hotSession = makeSession(tokens = 15_000, turns = 18, idleMinutes = 3)
        assertNull(
            MemoryProfileRepository.evaluateSessionRotationReason(
                active = hotSession,
                profileFingerprint = "fp-1",
                maxTokens = 24_000,
                maxRounds = 40,
                nowMs = baseNow
            )
        )

        val heavyThreeTurnSession = makeSession(tokens = 24_500, turns = 3, idleMinutes = 2)
        val hit24k = MemoryProfileRepository.evaluateSessionRotationReason(
            active = heavyThreeTurnSession,
            profileFingerprint = "fp-1",
            maxTokens = 24_000,
            maxRounds = 40,
            nowMs = baseNow
        )
        assertNotNull(hit24k)
        assertTrue(hit24k!!.contains("Token预算上限"))

        // If group raised budget to 50K, 24.5K hot session stays active!
        assertNull(
            MemoryProfileRepository.evaluateSessionRotationReason(
                active = heavyThreeTurnSession,
                profileFingerprint = "fp-1",
                maxTokens = 50_000,
                maxRounds = 40,
                nowMs = baseNow
            )
        )
    }

    @Test
    fun fiveMinuteCooldownRotatesNewTopicWhileFollowUpRevivesCooledSession() {
        // 6 min idle + normal new topic -> cooled down, starts fresh lightweight session!
        val cooledSession = makeSession(tokens = 3_000, turns = 4, idleMinutes = 6)
        val cooldownReason = MemoryProfileRepository.evaluateSessionRotationReason(
            active = cooledSession,
            profileFingerprint = "fp-1",
            maxTokens = 24_000,
            maxRounds = 40,
            isFollowUpToBot = false,
            nowMs = baseNow
        )
        assertNotNull(cooldownReason)
        assertTrue(cooldownReason!!.contains("会话已冷却"))

        // 45 min idle + quoting our bot message (follow-up) -> REVIVES and keeps session memory!
        val cooledLonger = makeSession(tokens = 9_000, turns = 10, idleMinutes = 45)
        assertNull(
            MemoryProfileRepository.evaluateSessionRotationReason(
                active = cooledLonger,
                profileFingerprint = "fp-1",
                maxTokens = 24_000,
                maxRounds = 40,
                isFollowUpToBot = true,
                nowMs = baseNow
            )
        )

        // 25h idle -> exceeds 24h hard revive TTL even for follow-ups.
        val veryOld = makeSession(tokens = 3_000, turns = 4, idleMinutes = 25 * 60)
        val hardReason = MemoryProfileRepository.evaluateSessionRotationReason(
            active = veryOld,
            profileFingerprint = "fp-1",
            maxTokens = 24_000,
            maxRounds = 40,
            isFollowUpToBot = true,
            nowMs = baseNow
        )
        assertNotNull(hardReason)
        assertTrue(hardReason!!.contains("24小时"))
    }

    @Test
    fun matchBotReplyCandidateFindsExactArchivedSessionForQuotedBotReply() {
        val candidates = listOf(
            Triple("notif:1#e4", 4, "今天上海阴有阵雨，最高 12 度。"),
            Triple("notif:1#e2", 2, "这是日本清酒「十四代 龍泉（龙泉）」。瓶身正标右侧的金字是「十四代」，中间的黑字是「龍泉」。")
        )
        val hit = MemoryProfileRepository.matchBotReplyCandidate(
            rawQuotedText = "机器人: 这是日本清酒「十四代 龍泉（龙泉）」...",
            candidates = candidates
        )
        assertNotNull(hit)
        assertEquals("notif:1#e2", hit!!.sessionId)
        assertEquals(2, hit.epoch)

        // Quoting another human's unrelated message must NOT match any bot session.
        val miss = MemoryProfileRepository.matchBotReplyCandidate(
            rawQuotedText = "张三: 晚上吃火锅吗",
            candidates = candidates
        )
        assertNull(miss)
    }

    @Test
    fun sessionCompactorParsesDualXmlAndProtectsLongTermOnFallback() {
        val structured = """
            <long_term>
            - 每周六下午固定活动
            - 小明偏好无糖饮品
            </long_term>
            <handoff>
            刚才大家讨论了周末活动备选地点，倾向公园B区，还在等两人确认时间。
            </handoff>
        """.trimIndent()

        val parsed = SessionCompactor.parseCompactionOutput(structured, fallbackLongTerm = "- 旧事实")
        assertTrue(parsed.longTermMemory.contains("小明偏好无糖饮品"))
        assertTrue(parsed.handoffSummary.contains("公园B区"))

        // Untags fallback must NEVER wipe existing L3 memory!
        val degraded = SessionCompactor.parseCompactionOutput("大家刚约好明天见", fallbackLongTerm = "- 重要旧事实")
        assertEquals("- 重要旧事实", degraded.longTermMemory)
        assertEquals("大家刚约好明天见", degraded.handoffSummary)

        val cleaned = SessionCompactor.stripInternalTags(
            "<wiki_doc id=\"identity\">秘密规格</wiki_doc>\n[FETCH_WIKI:identity]\n[张三] 明天几点集合"
        )
        assertFalse(cleaned.contains("秘密规格"))
        assertFalse(cleaned.contains("FETCH_WIKI"))
        assertEquals("[张三] 明天几点集合", cleaned)
    }

    @Test
    fun handoffSummaryEmbedsIntoNewFrozenSystemPromptAndTokenFormatterWorks() {
        val profile = GroupProfile(groupId = "notif:2", displayName = "测试群")
        val runtime = WikiRuntimeContext(
            effectiveModel = "demo-model",
            summaryModel = "",
            groupName = profile.displayName,
            triggerKeywords = listOf("@机器人"),
            maxReplyChars = 0,
            replyChannelMode = "RemoteInput",
            sessionMaxRounds = 40,
            sessionMaxTokens = 24_000,
            sessionStatusSummary = "Session#e2",
            longTermEnabled = true,
            longTermMemory = ""
        )

        val prompt = PromptAssembler.buildFrozenSystemPrompt(
            globalConfig = BotConfig(),
            profile = profile,
            runtime = runtime,
            handoffSummary = "上一轮正在比较方案A与方案B的预算。"
        )
        assertTrue(prompt.contains("【上一会话交接摘要"))
        assertTrue(prompt.contains("方案A与方案B的预算"))
        assertEquals("24.0K", TokenEstimator.formatCompact(24_000))
        assertEquals("850t", TokenEstimator.formatCompact(850))
    }
}
