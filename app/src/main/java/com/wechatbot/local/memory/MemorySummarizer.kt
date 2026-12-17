package com.wechatbot.local.memory

import com.wechatbot.local.config.BotConfig
import com.wechatbot.local.llm.LlmApiClient
import com.wechatbot.local.profile.GroupProfile

object MemorySummarizer {

    const val AUTO_SUMMARY_EVERY_ROUNDS = 4

    private const val SUMMARY_SYSTEM_PROMPT = """你是微信群聊长期记忆整理助手。
请把「已有长期记忆」与「近期对话记录」合并提炼成一份精简、高信息密度的群记忆卡片。
要求：
1. 只保留长期有价值的稳定信息：群成员称呼/偏好/习惯、常去的地点、固定活动安排、明确共识、重要待办、群内常用梗。
2. 丢弃一次性寒暄、过期临时问答和重复条目；如有更新以最新事实为准。
3. 使用简洁的中文要点列表（每条以 "- " 开头），总字数严格控制在 600 字以内。
4. 直接输出整理后的记忆正文，不要加任何开场白、标题或解释。"""

    suspend fun summarizeGroup(
        config: BotConfig,
        profile: GroupProfile,
        recentTurns: List<StoredChatTurn>,
        recentAmbient: List<AmbientMessage>
    ): Result<String> {
        if (recentTurns.isEmpty() && recentAmbient.isEmpty()) {
            return Result.failure(IllegalStateException("当前群暂无可提炼的近期对话"))
        }

        val summaryModel = config.summaryModelName.trim()
            .ifEmpty { profile.effectiveModel(config.modelName) }

        val userPayload = buildSummaryUserPrompt(profile, recentTurns, recentAmbient)
        val summaryConfig = config.copy(
            modelName = summaryModel,
            systemPrompt = SUMMARY_SYSTEM_PROMPT
        )

        return LlmApiClient.chatCompletion(
            config = summaryConfig,
            history = emptyList(),
            userPrompt = userPayload,
            enableServerWebSearch = false
        ).map { raw ->
            raw.trim().take(GroupProfile.MAX_LONG_TERM_CHARS)
        }
    }

    internal fun buildSummaryUserPrompt(
        profile: GroupProfile,
        recentTurns: List<StoredChatTurn>,
        recentAmbient: List<AmbientMessage>
    ): String {
        val sb = StringBuilder()
        sb.append("群名称：").append(profile.displayName).append('\n')

        sb.append("\n【已有长期记忆】\n")
        if (profile.longTermMemory.isBlank()) {
            sb.append("（暂无）\n")
        } else {
            sb.append(profile.longTermMemory.trim()).append('\n')
        }

        if (recentAmbient.isNotEmpty()) {
            sb.append("\n【近期群内旁听消息】\n")
            for (msg in recentAmbient.takeLast(15)) {
                val speaker = msg.sender.ifBlank { "群友" }
                sb.append("- ").append(speaker).append("：").append(msg.content.trim()).append('\n')
            }
        }

        if (recentTurns.isNotEmpty()) {
            sb.append("\n【近期 @ 对话记录】\n")
            for (turn in recentTurns.takeLast(12)) {
                val speaker = if (turn.role == "assistant") {
                    "机器人"
                } else {
                    turn.sender.ifBlank { "群友" }
                }
                sb.append("- ").append(speaker).append("：").append(turn.content.trim()).append('\n')
            }
        }

        sb.append("\n请输出更新后的长期记忆卡片：")
        return sb.toString()
    }
}
