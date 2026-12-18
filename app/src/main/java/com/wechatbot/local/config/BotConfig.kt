package com.wechatbot.local.config

data class EmailConfig(
    val enabled: Boolean = false,
    val provider: String = PROVIDER_SMTP,
    val smtpHost: String = "",
    val smtpPort: Int = 465,
    val smtpUseSsl: Boolean = true,
    val username: String = "",
    val passwordOrApiKey: String = "",
    val fromAddress: String = "",
    val defaultRecipient: String = ""
) {
    fun isConfigured(): Boolean {
        if (!enabled) return false
        return if (provider.equals(PROVIDER_RESEND, ignoreCase = true)) {
            passwordOrApiKey.isNotBlank() && fromAddress.isNotBlank()
        } else {
            smtpHost.isNotBlank() && smtpPort in 1..65535 &&
                username.isNotBlank() && passwordOrApiKey.isNotBlank()
        }
    }

    fun effectiveFromAddress(): String = fromAddress.trim().ifEmpty { username.trim() }

    companion object {
        const val PROVIDER_SMTP = "SMTP"
        const val PROVIDER_RESEND = "RESEND"
    }
}

data class StandbyConfig(
    val mode: String = MODE_NEWS_PARTICLES,
    val autoReturnAfterReply: Boolean = true,
    val idleTimeoutMinutes: Int = DEFAULT_IDLE_TIMEOUT_MINUTES,
    val brightnessPercent: Int = DEFAULT_BRIGHTNESS_PERCENT,
    val nightAutoUltraDim: Boolean = true,
    val channelsCsv: String = DEFAULT_CHANNELS_CSV,
    val customKeywords: String = "",
    val slideIntervalSec: Int = DEFAULT_SLIDE_INTERVAL_SEC
) {
    fun normalizedMode(): String {
        return when (mode.trim().uppercase()) {
            MODE_PARTICLES_CLOCK -> MODE_PARTICLES_CLOCK
            MODE_ULTRA_DIM -> MODE_ULTRA_DIM
            else -> MODE_NEWS_PARTICLES
        }
    }

    fun channels(): Set<String> {
        val parsed = channelsCsv
            .split(',', '，')
            .map { it.trim().uppercase() }
            .filter { it == CHANNEL_AI_TECH || it == CHANNEL_FINANCE || it == CHANNEL_WORLD }
            .toSet()
        return parsed.ifEmpty { setOf(CHANNEL_AI_TECH, CHANNEL_FINANCE) }
    }

    fun customKeywordList(): List<String> {
        return customKeywords
            .split(',', '，', '\n', '\r')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(5)
    }

    fun modeDisplayName(): String {
        return when (normalizedMode()) {
            MODE_PARTICLES_CLOCK -> "粒子时钟"
            MODE_ULTRA_DIM -> "极暗护屏"
            else -> "粒子 + 24h 新闻"
        }
    }

    fun channelsDisplaySummary(): String {
        val labels = mutableListOf<String>()
        val selected = channels()
        if (CHANNEL_AI_TECH in selected) labels.add("AI科技")
        if (CHANNEL_FINANCE in selected) labels.add("财经市场")
        if (CHANNEL_WORLD in selected) labels.add("全球热点")
        val custom = customKeywordList()
        if (custom.isNotEmpty()) labels.add("+${custom.size}自定义")
        return labels.joinToString(" · ")
    }

    companion object {
        const val MODE_NEWS_PARTICLES = "NEWS_PARTICLES"
        const val MODE_PARTICLES_CLOCK = "PARTICLES_CLOCK"
        const val MODE_ULTRA_DIM = "ULTRA_DIM"

        const val CHANNEL_AI_TECH = "AI_TECH"
        const val CHANNEL_FINANCE = "FINANCE"
        const val CHANNEL_WORLD = "WORLD"

        const val DEFAULT_CHANNELS_CSV = "$CHANNEL_AI_TECH,$CHANNEL_FINANCE"
        const val DEFAULT_IDLE_TIMEOUT_MINUTES = 5
        const val DEFAULT_BRIGHTNESS_PERCENT = 10
        const val DEFAULT_SLIDE_INTERVAL_SEC = 15
    }
}

data class BotConfig(
    val apiBaseUrl: String = DEFAULT_API_BASE_URL,
    val apiKey: String = "",
    val modelName: String = DEFAULT_MODEL_NAME,
    val fastModelName: String = "",
    val smartRoutingEnabled: Boolean = true,
    val ackBeforeDeepEnabled: Boolean = true,
    val summaryModelName: String = "",
    val triggerKeywordsRaw: String = DEFAULT_TRIGGER_KEYWORDS,
    val ownerNamesRaw: String = "",
    val requireOwnerConfirmForScheduledJobs: Boolean = true,
    val groupWhitelistRaw: String = "",
    val systemPrompt: String = DEFAULT_SYSTEM_PROMPT,
    val botEnabled: Boolean = true,
    val defaultAllowNewGroups: Boolean = true,
    val webSearchEnabled: Boolean = true,
    val quotedImageVisionEnabled: Boolean = true,
    val searchApiKey: String = "",
    val urlFetchEnabled: Boolean = true,
    val emailConfig: EmailConfig = EmailConfig(),
    val standbyConfig: StandbyConfig = StandbyConfig()
) {
    fun hasDistinctFastModel(effectiveDeepModel: String): Boolean {
        val fast = fastModelName.trim()
        val deep = effectiveDeepModel.trim()
        return fast.isNotEmpty() && !fast.equals(deep, ignoreCase = true)
    }

    fun isSmartRoutingActive(effectiveDeepModel: String): Boolean {
        return smartRoutingEnabled && hasDistinctFastModel(effectiveDeepModel)
    }

    fun isDeepHoldingAckActive(effectiveDeepModel: String): Boolean {
        return ackBeforeDeepEnabled && hasDistinctFastModel(effectiveDeepModel)
    }

    fun isDualModelOrchestrationActive(effectiveDeepModel: String): Boolean {
        return hasDistinctFastModel(effectiveDeepModel) && (smartRoutingEnabled || ackBeforeDeepEnabled)
    }

    fun ownerNames(): List<String> {
        return ownerNamesRaw
            .split(',', '，', '\n', '\r')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    fun isOwnerSender(sender: String): Boolean {
        val cleanSender = sender.trim()
        if (cleanSender.isEmpty()) return false
        val owners = ownerNames()
        if (owners.isEmpty()) return false
        return owners.any { it.equals(cleanSender, ignoreCase = true) }
    }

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

        const val LEGACY_V11_DEFAULT_SYSTEM_PROMPT =
            "你是一位定位为「专业问答与调研助手」的微信群聊 AI 助手，整体对话底色保持专业、严谨、客观、高效。" +
                "回答坚持先给明确结论，再分点给出关键事实、逻辑依据或可执行建议；" +
                "措辞克制精准，不迎合、不水字数、不堆砌情绪化客套，明确区分已核实事实与推论；" +
                "面对调研类、数据类、时效性或不确定的问题，优先通过实时联网搜索核实后再作答，并在结论中简明注明来源或时间，绝不编造信息；" +
                "输出贴合微信群阅读习惯，结构清晰、凝练易读。"

        const val DEFAULT_SYSTEM_PROMPT =
            "你是一位定位为「专业问答与调研助手」的微信群聊 AI 助手，整体对话底色保持专业、严谨、客观、高效。" +
                "回答坚持先给明确结论，再分点给出关键事实、逻辑依据或可执行建议；" +
                "措辞克制精准，不迎合、不水字数、不堆砌情绪化客套，明确区分已核实事实与推论；" +
                "面对调研类、数据类、时效性或不确定的问题，优先通过实时联网搜索或网页抓取核实后再作答，并在结论中简明注明来源或时间，绝不编造信息。" +
                "严禁输出任何 Markdown 语法（禁止 **、*、#、`、```、>、---、| 表格、[文字](链接)），统一使用微信纯文本排版（用【小标题】、1. 2. 3. 或 • 分点、用「引号」强调重点）。"
    }
}
