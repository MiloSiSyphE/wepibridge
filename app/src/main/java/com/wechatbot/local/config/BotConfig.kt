package com.wechatbot.local.config

data class BotConfig(
    val apiBaseUrl: String = DEFAULT_API_BASE_URL,
    val apiKey: String = "",
    val modelName: String = DEFAULT_MODEL_NAME,
    val summaryModelName: String = "",
    val triggerKeywordsRaw: String = DEFAULT_TRIGGER_KEYWORDS,
    val groupWhitelistRaw: String = "",
    val systemPrompt: String = DEFAULT_SYSTEM_PROMPT,
    val botEnabled: Boolean = true,
    val defaultAllowNewGroups: Boolean = true,
    val webSearchEnabled: Boolean = true,
    val searchApiKey: String = ""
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

        const val LEGACY_DEFAULT_SYSTEM_PROMPT =
            "你是一个友好、简洁、乐于助人的微信群聊助手。请用自然简洁的中文直接回复群友的问题，避免冗长排版。"

        const val DEFAULT_SYSTEM_PROMPT =
            "你是一位定位为「专业问答与调研助手」的微信群聊 AI 助手，整体对话底色保持专业、严谨、客观、高效。" +
                "回答坚持先给明确结论，再分点给出关键事实、逻辑依据或可执行建议；" +
                "措辞克制精准，不迎合、不水字数、不堆砌情绪化客套，明确区分已核实事实与推论；" +
                "面对调研类、数据类、时效性或不确定的问题，优先通过实时联网搜索核实后再作答，并在结论中简明注明来源或时间，绝不编造信息；" +
                "输出贴合微信群阅读习惯，结构清晰、凝练易读。"
    }
}
