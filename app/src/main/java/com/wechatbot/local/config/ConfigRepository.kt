package com.wechatbot.local.config

import android.content.Context
import android.content.SharedPreferences

class ConfigRepository(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): BotConfig {
        val apiBaseUrl = prefs.getString(KEY_API_BASE_URL, null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: BotConfig.DEFAULT_API_BASE_URL

        val apiKey = prefs.getString(KEY_API_KEY, "")?.trim().orEmpty()

        val modelName = prefs.getString(KEY_MODEL_NAME, null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: BotConfig.DEFAULT_MODEL_NAME

        val triggerKeywordsRaw = prefs.getString(KEY_TRIGGER_KEYWORDS, null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: BotConfig.DEFAULT_TRIGGER_KEYWORDS

        val groupWhitelistRaw = prefs.getString(KEY_GROUP_WHITELIST, "")?.trim().orEmpty()

        val systemPrompt = prefs.getString(KEY_SYSTEM_PROMPT, null)
            ?: BotConfig.DEFAULT_SYSTEM_PROMPT

        val botEnabled = prefs.getBoolean(KEY_BOT_ENABLED, true)

        return BotConfig(
            apiBaseUrl = apiBaseUrl,
            apiKey = apiKey,
            modelName = modelName,
            triggerKeywordsRaw = triggerKeywordsRaw,
            groupWhitelistRaw = groupWhitelistRaw,
            systemPrompt = systemPrompt,
            botEnabled = botEnabled
        )
    }

    fun save(config: BotConfig) {
        prefs.edit()
            .putString(KEY_API_BASE_URL, config.apiBaseUrl.trim())
            .putString(KEY_API_KEY, config.apiKey.trim())
            .putString(KEY_MODEL_NAME, config.modelName.trim())
            .putString(KEY_TRIGGER_KEYWORDS, config.triggerKeywordsRaw.trim())
            .putString(KEY_GROUP_WHITELIST, config.groupWhitelistRaw.trim())
            .putString(KEY_SYSTEM_PROMPT, config.systemPrompt.trim())
            .putBoolean(KEY_BOT_ENABLED, config.botEnabled)
            .apply()
    }

    fun setBotEnabled(enabled: Boolean) {
        prefs.edit()
            .putBoolean(KEY_BOT_ENABLED, enabled)
            .apply()
    }

    fun resetDefaults(): BotConfig {
        val defaults = BotConfig()
        save(defaults)
        return defaults
    }

    companion object {
        private const val PREFS_NAME = "wechatbot_prefs"
        private const val KEY_API_BASE_URL = "api_base_url"
        private const val KEY_API_KEY = "api_key"
        private const val KEY_MODEL_NAME = "model_name"
        private const val KEY_TRIGGER_KEYWORDS = "trigger_keywords"
        private const val KEY_GROUP_WHITELIST = "group_whitelist"
        private const val KEY_SYSTEM_PROMPT = "system_prompt"
        private const val KEY_BOT_ENABLED = "bot_enabled"
    }
}
