package com.wechatbot.local.wiki

data class WikiTopicMeta(
    val id: String,
    val title: String,
    val oneLineSummary: String
)

data class WikiRuntimeContext(
    val appName: String = "WePiBridge",
    val appVersion: String = "1.1.0",
    val effectiveModel: String,
    val summaryModel: String,
    val groupName: String,
    val triggerKeywords: List<String>,
    val maxReplyChars: Int,
    val replyChannelMode: String,
    val sessionMaxRounds: Int,
    val sessionMaxTokens: Int = 24_000,
    val sessionStatusSummary: String,
    val longTermEnabled: Boolean,
    val longTermMemory: String
)

data class RenderedWikiDoc(
    val id: String,
    val title: String,
    val content: String
)
