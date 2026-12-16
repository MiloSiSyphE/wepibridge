package com.wechatbot.local.profile

data class GroupProfile(
    val groupId: String,
    val notificationId: Int? = null,
    val displayName: String,
    val aliases: String = "",
    val enabled: Boolean = true,
    val systemPromptOverride: String = "",
    val modelOverride: String = "",
    val triggerKeywordsOverride: String = "",
    val ambientEnabled: Boolean = true,
    val ambientMaxMessages: Int = DEFAULT_AMBIENT_MAX_MESSAGES,
    val shortTermMaxRounds: Int = DEFAULT_SHORT_TERM_MAX_ROUNDS,
    val sessionMaxTokens: Int = DEFAULT_SESSION_MAX_TOKENS,
    val longTermEnabled: Boolean = true,
    val longTermMemory: String = "",
    val pendingHandoffSummary: String = "",
    val maxReplyChars: Int = 0,
    val turnsSinceSummary: Int = 0,
    val lastActiveAt: Long = 0L,
    val createdAt: Long = 0L
) {
    fun effectiveTriggerKeywords(globalKeywords: List<String>): List<String> {
        val custom = triggerKeywordsOverride
            .split(',', '，')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        return custom.ifEmpty { globalKeywords }
    }

    fun effectiveModel(globalModel: String): String {
        return modelOverride.trim().ifEmpty { globalModel.trim() }
    }

    fun effectiveSystemPrompt(globalPrompt: String): String {
        return systemPromptOverride.trim().ifEmpty { globalPrompt.trim() }
    }

    fun aliasList(): List<String> {
        return aliases
            .split(',', '，')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    companion object {
        const val DEFAULT_AMBIENT_MAX_MESSAGES = 20
        const val DEFAULT_SHORT_TERM_MAX_ROUNDS = 40
        const val DEFAULT_SESSION_MAX_TOKENS = 24_000
        const val MIN_SESSION_MAX_TOKENS = 4_000
        const val MAX_SESSION_MAX_TOKENS = 50_000
        const val MAX_LONG_TERM_CHARS = 1000
        const val MAX_HANDOFF_CHARS = 400

        fun idFromNotification(notificationId: Int): String = "notif:$notificationId"

        fun idFromName(groupName: String): String = "name:${groupName.trim()}"
    }
}
