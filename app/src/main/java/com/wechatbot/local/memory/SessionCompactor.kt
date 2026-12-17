package com.wechatbot.local.memory

import com.wechatbot.local.config.BotConfig
import com.wechatbot.local.llm.LlmApiClient
import com.wechatbot.local.profile.GroupProfile

data class SessionCompactionResult(
    val longTermMemory: String,
    val handoffSummary: String
)

object SessionCompactor {

    private val wikiDocBlockRegex = Regex("""<wiki_doc\b[^>]*>[\s\S]*?</wiki_doc>""", RegexOption.IGNORE_CASE)
    private val webSearchBlockRegex = Regex("""<web_search_results\b[^>]*>[\s\S]*?</web_search_results>""", RegexOption.IGNORE_CASE)
    private val webPageBlockRegex = Regex("""<web_page_content\b[^>]*>[\s\S]*?</web_page_content>""", RegexOption.IGNORE_CASE)
    private val toolResultBlockRegex = Regex("""<tool_result\b[^>]*>[\s\S]*?</tool_result>""", RegexOption.IGNORE_CASE)
    private val fetchDirectiveRegex = Regex("""\[FETCH_WIKI\s*:[^\]]+\]""", RegexOption.IGNORE_CASE)
    private val webSearchDirectiveRegex = Regex("""\[WEB_SEARCH\s*:[^\]]+\]""", RegexOption.IGNORE_CASE)
    private val longTermTagRegex = Regex("""<long_term>([\s\S]*?)</long_term>""", RegexOption.IGNORE_CASE)
    private val handoffTagRegex = Regex("""<handoff>([\s\S]*?)</handoff>""", RegexOption.IGNORE_CASE)

    private const val COMPACT_SYSTEM_PROMPT = """你是微信群聊会话压缩与长期记忆整理助手。
当前群聊会话即将压缩并轮换为新会话，请阅读「已有长期记忆」和「本次待压缩会话内容」，严格按下面两个 XML 标签输出：

<long_term>
更新后的长期群记忆卡片（每条以 "- " 开头，总字数 ≤ 600 字）。
只保留长期稳定信息：成员称呼/偏好/忌口、固定活动时间地点、群内共识、重要长期约定；合并去重、以最新事实为准；丢弃一次性闲聊。
</long_term>

<handoff>
给下一会话的简短交接摘要（≤ 300 字，自然简洁的中文）。
只概括刚才正在讨论的未完话题、最新决定或待跟进事项，让新会话能无缝衔接而不显得失忆；若无未完话题写一行概括即可。
</handoff>

除上述两个标签外不要输出任何多余解释。"""

    suspend fun compactSession(
        config: BotConfig,
        profile: GroupProfile,
        sessionMessages: List<ChatMessage>,
        recentTurnsFallback: List<StoredChatTurn>,
        recentAmbient: List<AmbientMessage>
    ): Result<SessionCompactionResult> {
        if (sessionMessages.isEmpty() && recentTurnsFallback.isEmpty() && recentAmbient.isEmpty()) {
            return Result.failure(IllegalStateException("当前会话暂无可压缩内容"))
        }

        val summaryModel = config.summaryModelName.trim()
            .ifEmpty { profile.effectiveModel(config.modelName) }

        val payload = buildCompactionUserPrompt(
            profile = profile,
            sessionMessages = sessionMessages,
            recentTurnsFallback = recentTurnsFallback,
            recentAmbient = recentAmbient
        )

        val compactConfig = config.copy(
            modelName = summaryModel,
            systemPrompt = COMPACT_SYSTEM_PROMPT
        )

        return LlmApiClient.chatCompletion(
            config = compactConfig,
            history = emptyList(),
            userPrompt = payload,
            enableServerWebSearch = false
        ).map { raw ->
            parseCompactionOutput(raw, fallbackLongTerm = profile.longTermMemory)
        }
    }

    internal fun buildCompactionUserPrompt(
        profile: GroupProfile,
        sessionMessages: List<ChatMessage>,
        recentTurnsFallback: List<StoredChatTurn>,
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

        sb.append("\n【本次待压缩会话内容】\n")
        if (sessionMessages.isNotEmpty()) {
            val cleaned = sessionMessages.mapNotNull { msg ->
                val stripped = stripInternalTags(msg.content)
                if (stripped.isEmpty()) null else msg.role to stripped
            }.takeLast(32)
            for ((role, text) in cleaned) {
                val label = if (role == "assistant") "助手" else "群聊"
                sb.append("- [").append(label).append("] ").append(text.take(400)).append('\n')
            }
        } else if (recentTurnsFallback.isNotEmpty()) {
            for (turn in recentTurnsFallback.takeLast(20)) {
                val label = if (turn.role == "assistant") "助手" else turn.sender.ifBlank { "群友" }
                sb.append("- [").append(label).append("] ").append(turn.content.trim().take(400)).append('\n')
            }
        }

        if (recentAmbient.isNotEmpty()) {
            sb.append("\n【近期旁听补充】\n")
            for (msg in recentAmbient.takeLast(12)) {
                val speaker = msg.sender.ifBlank { "群友" }
                sb.append("- ").append(speaker).append("：").append(msg.content.trim().take(200)).append('\n')
            }
        }

        return sb.toString().trim()
    }

    internal fun parseCompactionOutput(
        raw: String,
        fallbackLongTerm: String
    ): SessionCompactionResult {
        val trimmed = raw.trim()
        val longTermExtracted = longTermTagRegex.find(trimmed)?.groupValues?.getOrNull(1)?.trim()
        val handoffExtracted = handoffTagRegex.find(trimmed)?.groupValues?.getOrNull(1)?.trim()

        val finalLongTerm = when {
            !longTermExtracted.isNullOrBlank() -> longTermExtracted.take(GroupProfile.MAX_LONG_TERM_CHARS)
            handoffExtracted.isNullOrBlank() && trimmed.isNotBlank() ->
                // Model ignored XML tags; keep existing L3 safe and treat raw output as handoff.
                fallbackLongTerm.trim().take(GroupProfile.MAX_LONG_TERM_CHARS)
            else -> fallbackLongTerm.trim().take(GroupProfile.MAX_LONG_TERM_CHARS)
        }

        val finalHandoff = when {
            !handoffExtracted.isNullOrBlank() -> handoffExtracted.take(GroupProfile.MAX_HANDOFF_CHARS)
            longTermExtracted.isNullOrBlank() && trimmed.isNotBlank() -> trimmed.take(GroupProfile.MAX_HANDOFF_CHARS)
            else -> ""
        }

        return SessionCompactionResult(
            longTermMemory = finalLongTerm,
            handoffSummary = finalHandoff
        )
    }

    internal fun stripInternalTags(content: String): String {
        return content
            .replace(wikiDocBlockRegex, "")
            .replace(webSearchBlockRegex, "")
            .replace(webPageBlockRegex, "")
            .replace(toolResultBlockRegex, "")
            .replace(fetchDirectiveRegex, "")
            .replace(webSearchDirectiveRegex, "")
            .let { com.wechatbot.local.tools.ToolProtocolParser.stripAllDirectives(it) }
            .replace("请根据以上补充资料直接自然回复群友刚才的问题，不要再输出 [FETCH_WIKI:...] 指令。", "")
            .replace(Regex("""\n{3,}"""), "\n\n")
            .trim()
    }
}
