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

        val fastModelName = prefs.getString(KEY_FAST_MODEL_NAME, "")?.trim().orEmpty()
        val smartRoutingEnabled = prefs.getBoolean(KEY_SMART_ROUTING_ENABLED, true)
        val ackBeforeDeepEnabled = prefs.getBoolean(KEY_ACK_BEFORE_DEEP_ENABLED, true)

        val summaryModelName = prefs.getString(KEY_SUMMARY_MODEL_NAME, "")?.trim().orEmpty()

        val triggerKeywordsRaw = prefs.getString(KEY_TRIGGER_KEYWORDS, null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: BotConfig.DEFAULT_TRIGGER_KEYWORDS

        val ownerNamesRaw = prefs.getString(KEY_OWNER_NAMES, "")?.trim().orEmpty()
        val requireOwnerConfirmForScheduledJobs =
            prefs.getBoolean(KEY_REQUIRE_OWNER_CONFIRM_JOBS, true)

        val groupWhitelistRaw = prefs.getString(KEY_GROUP_WHITELIST, "")?.trim().orEmpty()

        val storedPrompt = prefs.getString(KEY_SYSTEM_PROMPT, null)?.trim()
        val systemPrompt = when {
            storedPrompt.isNullOrEmpty() -> BotConfig.DEFAULT_SYSTEM_PROMPT
            storedPrompt == BotConfig.LEGACY_DEFAULT_SYSTEM_PROMPT ||
                storedPrompt == BotConfig.LEGACY_V11_DEFAULT_SYSTEM_PROMPT -> {
                prefs.edit().putString(KEY_SYSTEM_PROMPT, BotConfig.DEFAULT_SYSTEM_PROMPT).apply()
                BotConfig.DEFAULT_SYSTEM_PROMPT
            }

            else -> storedPrompt
        }

        val botEnabled = prefs.getBoolean(KEY_BOT_ENABLED, true)

        val defaultAllowNewGroups = if (prefs.contains(KEY_DEFAULT_ALLOW_NEW_GROUPS)) {
            prefs.getBoolean(KEY_DEFAULT_ALLOW_NEW_GROUPS, groupWhitelistRaw.isBlank())
        } else {
            groupWhitelistRaw.isBlank()
        }

        val webSearchEnabled = prefs.getBoolean(KEY_WEB_SEARCH_ENABLED, true)
        val quotedImageVisionEnabled = prefs.getBoolean(KEY_QUOTED_IMAGE_VISION_ENABLED, true)
        val searchApiKey = prefs.getString(KEY_SEARCH_API_KEY, "")?.trim().orEmpty()
        val urlFetchEnabled = prefs.getBoolean(KEY_URL_FETCH_ENABLED, true)

        val emailConfig = EmailConfig(
            enabled = prefs.getBoolean(KEY_EMAIL_ENABLED, false),
            provider = prefs.getString(KEY_EMAIL_PROVIDER, EmailConfig.PROVIDER_SMTP)
                ?.trim()?.ifEmpty { EmailConfig.PROVIDER_SMTP }
                ?: EmailConfig.PROVIDER_SMTP,
            smtpHost = prefs.getString(KEY_EMAIL_SMTP_HOST, "")?.trim().orEmpty(),
            smtpPort = prefs.getInt(KEY_EMAIL_SMTP_PORT, 465).coerceIn(1, 65535),
            smtpUseSsl = prefs.getBoolean(KEY_EMAIL_SMTP_SSL, true),
            username = prefs.getString(KEY_EMAIL_USERNAME, "")?.trim().orEmpty(),
            passwordOrApiKey = prefs.getString(KEY_EMAIL_SECRET, "")?.trim().orEmpty(),
            fromAddress = prefs.getString(KEY_EMAIL_FROM, "")?.trim().orEmpty(),
            defaultRecipient = prefs.getString(KEY_EMAIL_DEFAULT_TO, "")?.trim().orEmpty()
        )

        val standbyConfig = StandbyConfig(
            mode = prefs.getString(KEY_STANDBY_MODE, StandbyConfig.MODE_NEWS_PARTICLES)
                ?.trim()?.ifEmpty { StandbyConfig.MODE_NEWS_PARTICLES }
                ?: StandbyConfig.MODE_NEWS_PARTICLES,
            autoReturnAfterReply = prefs.getBoolean(KEY_STANDBY_AUTO_RETURN, true),
            idleTimeoutMinutes = prefs.getInt(
                KEY_STANDBY_IDLE_MINUTES,
                StandbyConfig.DEFAULT_IDLE_TIMEOUT_MINUTES
            ).coerceIn(0, 120),
            brightnessPercent = prefs.getInt(
                KEY_STANDBY_BRIGHTNESS_PERCENT,
                StandbyConfig.DEFAULT_BRIGHTNESS_PERCENT
            ).coerceIn(3, 45),
            nightAutoUltraDim = prefs.getBoolean(KEY_STANDBY_NIGHT_ULTRA_DIM, true),
            channelsCsv = prefs.getString(KEY_STANDBY_CHANNELS, StandbyConfig.DEFAULT_CHANNELS_CSV)
                ?.trim()?.ifEmpty { StandbyConfig.DEFAULT_CHANNELS_CSV }
                ?: StandbyConfig.DEFAULT_CHANNELS_CSV,
            customKeywords = prefs.getString(KEY_STANDBY_CUSTOM_KEYWORDS, "")?.trim().orEmpty(),
            slideIntervalSec = prefs.getInt(
                KEY_STANDBY_SLIDE_INTERVAL_SEC,
                StandbyConfig.DEFAULT_SLIDE_INTERVAL_SEC
            ).coerceIn(8, 60)
        )

        return BotConfig(
            apiBaseUrl = apiBaseUrl,
            apiKey = apiKey,
            modelName = modelName,
            fastModelName = fastModelName,
            smartRoutingEnabled = smartRoutingEnabled,
            ackBeforeDeepEnabled = ackBeforeDeepEnabled,
            summaryModelName = summaryModelName,
            triggerKeywordsRaw = triggerKeywordsRaw,
            ownerNamesRaw = ownerNamesRaw,
            requireOwnerConfirmForScheduledJobs = requireOwnerConfirmForScheduledJobs,
            groupWhitelistRaw = groupWhitelistRaw,
            systemPrompt = systemPrompt,
            botEnabled = botEnabled,
            defaultAllowNewGroups = defaultAllowNewGroups,
            webSearchEnabled = webSearchEnabled,
            quotedImageVisionEnabled = quotedImageVisionEnabled,
            searchApiKey = searchApiKey,
            urlFetchEnabled = urlFetchEnabled,
            emailConfig = emailConfig,
            standbyConfig = standbyConfig
        )
    }

    fun save(config: BotConfig) {
        prefs.edit()
            .putString(KEY_API_BASE_URL, config.apiBaseUrl.trim())
            .putString(KEY_API_KEY, config.apiKey.trim())
            .putString(KEY_MODEL_NAME, config.modelName.trim())
            .putString(KEY_FAST_MODEL_NAME, config.fastModelName.trim())
            .putBoolean(KEY_SMART_ROUTING_ENABLED, config.smartRoutingEnabled)
            .putBoolean(KEY_ACK_BEFORE_DEEP_ENABLED, config.ackBeforeDeepEnabled)
            .putString(KEY_SUMMARY_MODEL_NAME, config.summaryModelName.trim())
            .putString(KEY_TRIGGER_KEYWORDS, config.triggerKeywordsRaw.trim())
            .putString(KEY_OWNER_NAMES, config.ownerNamesRaw.trim())
            .putBoolean(KEY_REQUIRE_OWNER_CONFIRM_JOBS, config.requireOwnerConfirmForScheduledJobs)
            .putString(KEY_GROUP_WHITELIST, config.groupWhitelistRaw.trim())
            .putString(KEY_SYSTEM_PROMPT, config.systemPrompt.trim())
            .putBoolean(KEY_BOT_ENABLED, config.botEnabled)
            .putBoolean(KEY_DEFAULT_ALLOW_NEW_GROUPS, config.defaultAllowNewGroups)
            .putBoolean(KEY_WEB_SEARCH_ENABLED, config.webSearchEnabled)
            .putBoolean(KEY_QUOTED_IMAGE_VISION_ENABLED, config.quotedImageVisionEnabled)
            .putString(KEY_SEARCH_API_KEY, config.searchApiKey.trim())
            .putBoolean(KEY_URL_FETCH_ENABLED, config.urlFetchEnabled)
            .apply()
        saveEmailConfig(config.emailConfig)
        saveStandbyConfig(config.standbyConfig)
    }

    fun saveStandbyConfig(standby: StandbyConfig) {
        prefs.edit()
            .putString(KEY_STANDBY_MODE, standby.normalizedMode())
            .putBoolean(KEY_STANDBY_AUTO_RETURN, standby.autoReturnAfterReply)
            .putInt(KEY_STANDBY_IDLE_MINUTES, standby.idleTimeoutMinutes.coerceIn(0, 120))
            .putInt(KEY_STANDBY_BRIGHTNESS_PERCENT, standby.brightnessPercent.coerceIn(3, 45))
            .putBoolean(KEY_STANDBY_NIGHT_ULTRA_DIM, standby.nightAutoUltraDim)
            .putString(
                KEY_STANDBY_CHANNELS,
                standby.channels().joinToString(",")
            )
            .putString(KEY_STANDBY_CUSTOM_KEYWORDS, standby.customKeywords.trim())
            .putInt(KEY_STANDBY_SLIDE_INTERVAL_SEC, standby.slideIntervalSec.coerceIn(8, 60))
            .apply()
    }

    fun saveEmailConfig(email: EmailConfig) {
        prefs.edit()
            .putBoolean(KEY_EMAIL_ENABLED, email.enabled)
            .putString(KEY_EMAIL_PROVIDER, email.provider.trim().ifEmpty { EmailConfig.PROVIDER_SMTP })
            .putString(KEY_EMAIL_SMTP_HOST, email.smtpHost.trim())
            .putInt(KEY_EMAIL_SMTP_PORT, email.smtpPort.coerceIn(1, 65535))
            .putBoolean(KEY_EMAIL_SMTP_SSL, email.smtpUseSsl)
            .putString(KEY_EMAIL_USERNAME, email.username.trim())
            .putString(KEY_EMAIL_SECRET, email.passwordOrApiKey.trim())
            .putString(KEY_EMAIL_FROM, email.fromAddress.trim())
            .putString(KEY_EMAIL_DEFAULT_TO, email.defaultRecipient.trim())
            .apply()
    }

    fun setBotEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_BOT_ENABLED, enabled).apply()
    }

    fun setDefaultAllowNewGroups(allow: Boolean) {
        prefs.edit().putBoolean(KEY_DEFAULT_ALLOW_NEW_GROUPS, allow).apply()
    }

    fun setWebSearchEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_WEB_SEARCH_ENABLED, enabled).apply()
    }

    fun setQuotedImageVisionEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_QUOTED_IMAGE_VISION_ENABLED, enabled).apply()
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
        private const val KEY_FAST_MODEL_NAME = "fast_model_name"
        private const val KEY_SMART_ROUTING_ENABLED = "smart_routing_enabled"
        private const val KEY_ACK_BEFORE_DEEP_ENABLED = "ack_before_deep_enabled"
        private const val KEY_SUMMARY_MODEL_NAME = "summary_model_name"
        private const val KEY_TRIGGER_KEYWORDS = "trigger_keywords"
        private const val KEY_OWNER_NAMES = "owner_names"
        private const val KEY_REQUIRE_OWNER_CONFIRM_JOBS = "require_owner_confirm_jobs"
        private const val KEY_GROUP_WHITELIST = "group_whitelist"
        private const val KEY_SYSTEM_PROMPT = "system_prompt"
        private const val KEY_BOT_ENABLED = "bot_enabled"
        private const val KEY_DEFAULT_ALLOW_NEW_GROUPS = "default_allow_new_groups"
        private const val KEY_WEB_SEARCH_ENABLED = "web_search_enabled"
        private const val KEY_QUOTED_IMAGE_VISION_ENABLED = "quoted_image_vision_enabled"
        private const val KEY_SEARCH_API_KEY = "search_api_key"
        private const val KEY_URL_FETCH_ENABLED = "url_fetch_enabled"
        private const val KEY_EMAIL_ENABLED = "email_enabled"
        private const val KEY_EMAIL_PROVIDER = "email_provider"
        private const val KEY_EMAIL_SMTP_HOST = "email_smtp_host"
        private const val KEY_EMAIL_SMTP_PORT = "email_smtp_port"
        private const val KEY_EMAIL_SMTP_SSL = "email_smtp_ssl"
        private const val KEY_EMAIL_USERNAME = "email_username"
        private const val KEY_EMAIL_SECRET = "email_secret"
        private const val KEY_EMAIL_FROM = "email_from"
        private const val KEY_EMAIL_DEFAULT_TO = "email_default_to"
        private const val KEY_STANDBY_MODE = "standby_mode"
        private const val KEY_STANDBY_AUTO_RETURN = "standby_auto_return"
        private const val KEY_STANDBY_IDLE_MINUTES = "standby_idle_minutes"
        private const val KEY_STANDBY_BRIGHTNESS_PERCENT = "standby_brightness_percent"
        private const val KEY_STANDBY_NIGHT_ULTRA_DIM = "standby_night_ultra_dim"
        private const val KEY_STANDBY_CHANNELS = "standby_channels"
        private const val KEY_STANDBY_CUSTOM_KEYWORDS = "standby_custom_keywords"
        private const val KEY_STANDBY_SLIDE_INTERVAL_SEC = "standby_slide_interval_sec"
    }
}
