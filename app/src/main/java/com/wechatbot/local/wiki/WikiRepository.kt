package com.wechatbot.local.wiki

import android.content.Context
import java.io.File
import java.util.concurrent.ConcurrentHashMap

interface WikiTemplateLoader {
    fun loadTemplate(docId: String): String?
}

object WikiRepository {

    const val DOC_IDENTITY = "identity"
    const val DOC_ARCHITECTURE = "architecture"
    const val DOC_MEMORY_SYSTEM = "memory_system"
    const val DOC_COMMANDS = "commands"
    const val DOC_TOOLS = "tools"
    const val DOC_PRIVACY_LIMITS = "privacy_limits"
    const val DOC_GROUP_MEMORY = "group_memory"

    val STATIC_TOPICS: List<WikiTopicMeta> = listOf(
        WikiTopicMeta(
            id = DOC_IDENTITY,
            title = "自我身份与运行时规格",
            oneLineSummary = "当前生效模型名、提炼模型、版本与本群运行参数"
        ),
        WikiTopicMeta(
            id = DOC_ARCHITECTURE,
            title = "项目架构与工作原理",
            oneLineSummary = "Android通知监听、RemoteInput/无障碍双通道、保活与防风控规格"
        ),
        WikiTopicMeta(
            id = DOC_MEMORY_SYSTEM,
            title = "三层记忆与Session缓存机制",
            oneLineSummary = "SQLite持久化、L1旁听增量、Append-Only Session KV缓存与群隔离"
        ),
        WikiTopicMeta(
            id = DOC_COMMANDS,
            title = "群内指令与引用玩法",
            oneLineSummary = "记住/查看记忆/新开会话/清除记忆/遗忘全部及被引用再@用法"
        ),
        WikiTopicMeta(
            id = DOC_TOOLS,
            title = "内置单机工具与定时任务",
            oneLineSummary = "联网搜索、网页正文抓取、定时推群提醒、SMTP/Resend发邮件、群待办与Webhook"
        ),
        WikiTopicMeta(
            id = DOC_PRIVACY_LIMITS,
            title = "隐私边界与能力限制",
            oneLineSummary = "未启用群不记录、密钥本地保存、不支持读图听语音等边界说明"
        )
    )

    val ALL_VALID_DOC_IDS: Set<String> =
        STATIC_TOPICS.map { it.id }.toSet() + DOC_GROUP_MEMORY

    @Volatile
    private var templateLoader: WikiTemplateLoader? = null
    private val templateCache = ConcurrentHashMap<String, String>()

    fun init(context: Context) {
        val appContext = context.applicationContext
        templateLoader = object : WikiTemplateLoader {
            override fun loadTemplate(docId: String): String? {
                return try {
                    appContext.assets.open("wiki/$docId.md").bufferedReader(Charsets.UTF_8).use {
                        it.readText()
                    }
                } catch (_: Exception) {
                    null
                }
            }
        }
        templateCache.clear()
    }

    fun initForDirectory(wikiDir: File) {
        templateLoader = object : WikiTemplateLoader {
            override fun loadTemplate(docId: String): String? {
                val file = File(wikiDir, "$docId.md")
                return if (file.isFile) file.readText(Charsets.UTF_8) else null
            }
        }
        templateCache.clear()
    }

    fun buildIndexLines(runtime: WikiRuntimeContext): String {
        val sb = StringBuilder()
        for (topic in STATIC_TOPICS) {
            sb.append("- ").append(topic.id).append("：").append(topic.oneLineSummary).append('\n')
        }
        sb.append("- ").append(DOC_GROUP_MEMORY).append("：")
        if (!runtime.longTermEnabled) {
            sb.append("本群已关闭长期记忆")
        } else if (runtime.longTermMemory.isBlank()) {
            sb.append("本群暂无长期记忆卡片")
        } else {
            val summaryTag = buildCompactLongTermIndexHint(runtime.longTermMemory)
            val lineCount = runtime.longTermMemory.lines().count { it.isNotBlank() }
            sb.append("本群长期记忆卡片（共 ").append(lineCount).append(" 条，涉及：").append(summaryTag).append("）")
        }
        return sb.toString().trimEnd()
    }

    fun renderDoc(docId: String, runtime: WikiRuntimeContext): RenderedWikiDoc? {
        val cleanId = docId.trim().lowercase()
        if (cleanId == DOC_GROUP_MEMORY) {
            val body = when {
                !runtime.longTermEnabled -> "本群当前已关闭长期记忆功能。"
                runtime.longTermMemory.isBlank() -> "本群目前暂无已保存的长期记忆。"
                else -> runtime.longTermMemory.trim()
            }
            return RenderedWikiDoc(
                id = DOC_GROUP_MEMORY,
                title = "本群长期记忆卡片（${runtime.groupName}）",
                content = body
            )
        }

        val topic = STATIC_TOPICS.firstOrNull { it.id == cleanId } ?: return null
        val rawTemplate = templateCache.getOrPut(cleanId) {
            templateLoader?.loadTemplate(cleanId) ?: fallbackTemplate(cleanId)
        }

        val rendered = interpolate(rawTemplate, runtime).trim()
        return RenderedWikiDoc(
            id = topic.id,
            title = topic.title,
            content = rendered
        )
    }

    internal fun buildCompactLongTermIndexHint(longTermMemory: String): String {
        val snippets = longTermMemory.lines()
            .map { line ->
                line.trim()
                    .removePrefix("- ")
                    .removePrefix("• ")
                    .removePrefix("* ")
                    .trim()
            }
            .filter { it.isNotEmpty() }
            .map { line ->
                val shortClause = line.split('：', ':', '，', ',', '。', '；', ';')
                    .firstOrNull { it.trim().length >= 2 }
                    ?.trim()
                    ?: line
                shortClause.take(14)
            }
            .distinct()
            .take(4)

        val joined = snippets.joinToString(" / ")
        return if (joined.length > 56) joined.take(56) + "…" else joined.ifEmpty { "群内常规信息" }
    }

    private fun interpolate(template: String, runtime: WikiRuntimeContext): String {
        val primaryTrigger = runtime.triggerKeywords.firstOrNull().orEmpty().ifBlank { "@机器人" }
        val triggersText = runtime.triggerKeywords.joinToString(" / ").ifBlank { primaryTrigger }
        val summaryModelText = runtime.summaryModel.trim().ifEmpty { "同主模型（${runtime.effectiveModel}）" }
        val replyPolicyText = if (runtime.maxReplyChars > 0) {
            "建议控制在 ${runtime.maxReplyChars} 字以内"
        } else {
            "自然简洁（硬上限 1800 字）"
        }

        return template
            .replace("{{app_name}}", runtime.appName)
            .replace("{{app_version}}", runtime.appVersion)
            .replace("{{effective_model}}", runtime.effectiveModel)
            .replace("{{summary_model}}", summaryModelText)
            .replace("{{group_name}}", runtime.groupName)
            .replace("{{trigger_keywords}}", triggersText)
            .replace("{{primary_trigger}}", primaryTrigger)
            .replace("{{reply_length_policy}}", replyPolicyText)
            .replace("{{reply_channel_mode}}", runtime.replyChannelMode)
            .replace("{{session_max_rounds}}", runtime.sessionMaxRounds.toString())
            .replace("{{session_max_tokens}}", com.wechatbot.local.memory.TokenEstimator.formatCompact(runtime.sessionMaxTokens))
            .replace("{{session_status_summary}}", runtime.sessionStatusSummary)
    }

    private fun fallbackTemplate(docId: String): String = when (docId) {
        DOC_IDENTITY ->
            "应用：{{app_name}} {{app_version}}；当前主模型：{{effective_model}}；提炼模型：{{summary_model}}；当前群：{{group_name}}；触发词：{{trigger_keywords}}；回复通道：{{reply_channel_mode}}。"

        DOC_ARCHITECTURE ->
            "纯原生 Android Kotlin 本地单机运行：NotificationListenerService 监听微信群通知，优先 RemoteInput 回复，缺省时通过本地 AccessibilityService 视觉兜底发送；OkHttp 直连 OpenAI 兼容 HTTPS API，无外部中转服务器、无 Root/Hook。"

        DOC_MEMORY_SYSTEM ->
            "本地 SQLite 三层记忆：L1 旁听背景（按需增量）、L2 群独立 Append-Only Session（单 Session 上限 {{session_max_rounds}} 轮，优化 KV 缓存）、L3 长期记忆卡片（按需渐进式披露）。当前状态：{{session_status_summary}}。"

        DOC_COMMANDS ->
            "指令需带触发词（{{trigger_keywords}}）：记住：xxx、引用后 @ 记住、查看记忆、新开会话、清除记忆、遗忘全部；支持引用消息后再 @。"

        DOC_TOOLS ->
            "纯单机支持：实时联网搜索、网页正文抓取总结、单次/周期定时推群、SMTP/Resend发邮件、按群待办清单以及白名单Webhook。"

        DOC_PRIVACY_LIMITS ->
            "仅在已启用群工作，未启用群不记录旁听；API Key 与记忆仅存本地；仅读取文本通知，不支持查看图片/语音/视频。"

        else -> ""
    }
}
