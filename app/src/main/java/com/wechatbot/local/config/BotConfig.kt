package com.wechatbot.local.config

data class BotConfig(
    val apiBaseUrl: String = DEFAULT_API_BASE_URL,
    val apiKey: String = "",
    val modelName: String = DEFAULT_MODEL_NAME,
    val triggerKeywordsRaw: String = DEFAULT_TRIGGER_KEYWORDS,
    val groupWhitelistRaw: String = "",
    val systemPrompt: String = DEFAULT_SYSTEM_PROMPT,
    val botEnabled: Boolean = true
) {
    fun triggerKeywords(): List<String> {
        val parsed = triggerKeywordsRaw
            .split(',', '，')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        return parsed.ifEmpty { listOf(DEFAULT_TRIGGER_KEYWORDS) }
    }

    fun groupWhitelist(): Set<String> {
        return groupWhitelistRaw
            .split(',', '，', '\n', '\r')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    companion object {
        const val DEFAULT_API_BASE_URL = "https://api.deepseek.com/v1/chat/completions"
        const val DEFAULT_MODEL_NAME = "deepseek-chat"
        const val DEFAULT_TRIGGER_KEYWORDS = "@机器人"
        const val DEFAULT_SYSTEM_PROMPT =
            "你是一个友好、简洁、乐于助人的微信群聊助手。请用自然简洁的中文直接回复群友的问题，避免冗长排版。"
    }
}
