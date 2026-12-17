package com.wechatbot.local.memory

import com.wechatbot.local.config.BotConfig
import com.wechatbot.local.profile.GroupProfile
import com.wechatbot.local.tools.WebhookConfig
import com.wechatbot.local.wiki.RenderedWikiDoc
import com.wechatbot.local.wiki.WikiRepository
import com.wechatbot.local.wiki.WikiRuntimeContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class AssembledSessionTurn(
    val systemPrompt: String,
    val historyMessages: List<ChatMessage>,
    val currentUserMessage: String,
    val preDisclosedDocIds: List<String>
)

object PromptAssembler {

    fun currentDateIso(nowMs: Long = System.currentTimeMillis()): String {
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(nowMs))
    }

    fun computeProfileFingerprint(
        globalConfig: BotConfig,
        profile: GroupProfile,
        dateIso: String = currentDateIso(),
        enabledWebhooks: List<WebhookConfig> = emptyList()
    ): String {
        val effectiveModel = profile.effectiveModel(globalConfig.modelName)
        val effectiveSystem = profile.effectiveSystemPrompt(globalConfig.systemPrompt)
        val triggers = profile.effectiveTriggerKeywords(globalConfig.triggerKeywords()).joinToString(",")
        val webhookSig = enabledWebhooks.map { it.name }.sorted().joinToString(",")
        return listOf(
            effectiveModel,
            globalConfig.summaryModelName.trim(),
            effectiveSystem,
            profile.displayName.trim(),
            triggers,
            profile.maxReplyChars.toString(),
            profile.longTermEnabled.toString(),
            globalConfig.webSearchEnabled.toString(),
            globalConfig.urlFetchEnabled.toString(),
            globalConfig.emailConfig.isConfigured().toString(),
            globalConfig.requireOwnerConfirmForScheduledJobs.toString(),
            webhookSig,
            "tools_v4_server_search",
            dateIso
        ).joinToString("|")
    }

    /**
     * Layer 0 frozen system prompt.
     * Kept strictly static across an entire group Session Epoch (date-only anchor, no clock ticks)
     * to maximize server-side Prefix KV Cache hits.
     */
    fun buildFrozenSystemPrompt(
        globalConfig: BotConfig,
        profile: GroupProfile,
        runtime: WikiRuntimeContext,
        handoffSummary: String = "",
        dateIso: String = currentDateIso(),
        enabledWebhooks: List<WebhookConfig> = emptyList()
    ): String {
        val sb = StringBuilder()

        val basePrompt = profile.effectiveSystemPrompt(globalConfig.systemPrompt)
        if (basePrompt.isNotEmpty()) {
            sb.append(basePrompt)
        }

        sb.append("\n\n【基础身份与微信输出规范】\n")
        sb.append("你是运行在闲置 Android 手机上的纯单机微信群聊「专业问答与调研助手」（").append(runtime.appVersion)
            .append("），当前日期基准：").append(dateIso)
            .append("，当前服务群聊「").append(profile.displayName)
            .append("」，当前主模型为 ").append(runtime.effectiveModel).append("。\n")
        sb.append("用户消息会以「[发言人] 内容」标明发言人，请据此区分群友；你的回复不要自带「[发言人]」前缀。")
        sb.append("严禁输出任何 Markdown 语法（不要用 **、*、#、`、```、>、---、| 表格、[文字](链接)），统一使用微信纯文本排版（【小标题】、1. 2. 3. 或 • 分点）。")

        if (profile.maxReplyChars > 0) {
            sb.append("\n单条回复尽量简洁凝练，控制在约 ").append(profile.maxReplyChars).append(" 字以内。")
        }

        val cleanHandoff = handoffSummary.trim()
        if (cleanHandoff.isNotEmpty()) {
            sb.append("\n\n【上一会话交接摘要（本会话期间保持静态）】\n")
            sb.append(cleanHandoff)
        }

        sb.append("\n\n【本地知识库目录（渐进式披露 L0 索引）】\n")
        sb.append(WikiRepository.buildIndexLines(runtime))

        sb.append("\n\n【按需工具协议（仅在需要调用工具时单独回复一行指令，勿附多余文字）】\n")
        sb.append("- 查本地文档：[FETCH_WIKI:文档id]（最多2个）\n")
        if (globalConfig.webSearchEnabled) {
            sb.append("- 实时联网搜索：已开启模型侧原生联网搜索（web_search_options），遇到新闻、天气、数据、矿权、财报或时效性核查问题请直接使用模型内置联网搜索回答并简明注明来源，不要输出 [WEB_SEARCH:...] 标签。\n")
        }
        if (globalConfig.urlFetchEnabled) {
            sb.append("- 读取网页正文总结：[FETCH_URL:https://...]\n")
        }
        sb.append("- 群待办管理：[TODO_ADD:事项内容|截止时间可留空]、[TODO_LIST]、[TODO_DONE:序号或关键词]\n")
        sb.append("- 定时提醒/日报：[SCHEDULE_ONCE:YYYY-MM-DD HH:mm|提醒内容]、[SCHEDULE_DAILY:HH:mm|任务名|执行提示词]、[SCHEDULE_WEEKLY:1,3,5|HH:mm|任务名|执行提示词]\n")
        sb.append("- 查询本群定时任务状态与上次执行/失败记录（群友追问定时任务是否生效或为何未触发时必须先调用）：[SCHEDULE_LIST]\n")
        if (globalConfig.emailConfig.isConfigured()) {
            val defaultToHint = globalConfig.emailConfig.defaultRecipient.takeIf { it.isNotBlank() }
                ?.let { "留空默认发给 $it" } ?: "必填收件邮箱"
            sb.append("- 发送邮件（$defaultToHint）：[SEND_EMAIL:收件邮箱|邮件主题|纯文本正文]\n")
        }
        if (enabledWebhooks.isNotEmpty()) {
            val hooksSummary = enabledWebhooks.joinToString("、") { hook ->
                if (hook.description.isNotBlank()) "${hook.name}(${hook.description.take(18)})" else hook.name
            }
            sb.append("- 调用已配置 Webhook（可用：$hooksSummary）：[CALL_WEBHOOK:名称|内容]\n")
        }
        sb.append("【工具执行硬约束】凡涉及创建定时提醒/任务、操作待办、发邮件或调用 Webhook，严禁口头假装“已设置/已发送”！必须先输出单行工具指令等待系统返回 <tool_result>；若用户未明确城市等小细节，可结合群背景合理补全参数后立即输出工具指令")
        if (globalConfig.requireOwnerConfirmForScheduledJobs) {
            sb.append("（定时任务创建后会先进入待机主确认状态，由机主引用确认后再正式挂起生效）")
        }
        sb.append("。若无需调用上述工具，请直接以专业、客观、凝练的纯文本回答群友。")

        return sb.toString().trim()
    }

    /**
     * Builds the append-only tail user message for the current turn.
     * Incremental L1 ambient messages, newly disclosed Wiki/L3 docs, and pre-fetched Web Search / URL content
     * are appended HERE (never in systemPrompt) so earlier turns stay 100% KV-cached.
     */
    fun assembleSessionTurn(
        session: GroupSession,
        sessionHistory: List<ChatMessage>,
        ambientDelta: List<AmbientMessage>,
        preDisclosedDocs: List<RenderedWikiDoc>,
        currentSender: String,
        currentPrompt: String,
        quotedContent: String? = null,
        isQuoteReply: Boolean = false,
        isBareMention: Boolean = false,
        preSearchBlock: String? = null,
        preUrlBlock: String? = null,
        toolHintBlock: String? = null
    ): AssembledSessionTurn {
        val userBuilder = StringBuilder()

        if (ambientDelta.isNotEmpty()) {
            val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
            userBuilder.append("<ambient_delta note=\"自上一轮后群内新增旁听背景，仅供参考，勿逐条复述\">\n")
            for (msg in ambientDelta) {
                val timeStr = timeFmt.format(Date(msg.createdAt))
                val speaker = msg.sender.ifBlank { "群友" }
                userBuilder.append("[")
                    .append(timeStr)
                    .append(" ")
                    .append(speaker)
                    .append("] ")
                    .append(msg.content.trim())
                    .append('\n')
            }
            userBuilder.append("</ambient_delta>\n\n")
        }

        if (preDisclosedDocs.isNotEmpty()) {
            for (doc in preDisclosedDocs) {
                userBuilder.append("<wiki_doc id=\"").append(doc.id).append("\" title=\"")
                    .append(doc.title).append("\">\n")
                    .append(doc.content.trim())
                    .append("\n</wiki_doc>\n\n")
            }
        }

        if (!preSearchBlock.isNullOrBlank()) {
            userBuilder.append(preSearchBlock.trim()).append("\n\n")
        }

        if (!preUrlBlock.isNullOrBlank()) {
            userBuilder.append(preUrlBlock.trim()).append("\n\n")
        }

        if (!toolHintBlock.isNullOrBlank()) {
            userBuilder.append(toolHintBlock.trim()).append("\n\n")
        }

        val hasRecentContext = ambientDelta.isNotEmpty() || sessionHistory.isNotEmpty()
        userBuilder.append(
            formatCurrentUserMessage(
                sender = currentSender,
                prompt = currentPrompt,
                quotedContent = quotedContent,
                isQuoteReply = isQuoteReply,
                isBareMention = isBareMention,
                hasRecentContext = hasRecentContext
            )
        )

        return AssembledSessionTurn(
            systemPrompt = session.frozenSystemPrompt,
            historyMessages = sessionHistory,
            currentUserMessage = userBuilder.toString().trim(),
            preDisclosedDocIds = preDisclosedDocs.map { it.id }
        )
    }

    fun buildFetchWikiFollowUpMessage(docs: List<RenderedWikiDoc>): String {
        val sb = StringBuilder()
        for (doc in docs) {
            sb.append("<wiki_doc id=\"").append(doc.id).append("\" title=\"")
                .append(doc.title).append("\">\n")
                .append(doc.content.trim())
                .append("\n</wiki_doc>\n\n")
        }
        sb.append("请根据以上补充资料直接以专业、简洁的微信纯文本回复群友刚才的问题，不要再输出任何工具指令标签。")
        return sb.toString().trim()
    }

    fun buildWebSearchFollowUpMessage(searchBlock: String): String {
        return buildString {
            append(searchBlock.trim())
            append("\n\n")
            append("请基于以上实时联网检索结果，以专业、客观、凝练的问答调研风格回答群友的问题：")
            append("先给结论，再分点说明关键依据，必要时注明时间或来源；")
            append("若检索信息不足以证实某细节请如实说明，绝不编造；")
            append("严禁 Markdown 语法，不要再输出任何工具指令标签。")
        }
    }

    fun buildToolResultFollowUpMessage(toolName: String, resultBody: String): String {
        return buildString {
            append("<tool_result tool=\"").append(toolName).append("\">\n")
            append(resultBody.trim())
            append("\n</tool_result>\n\n")
            append("请根据以上工具执行结果，以专业、清晰、简洁的微信纯文本直接回复群友（不要使用 Markdown，不要再输出任何工具指令标签）。")
        }
    }

    internal fun formatCurrentUserMessage(
        sender: String,
        prompt: String,
        quotedContent: String?,
        isQuoteReply: Boolean,
        isBareMention: Boolean,
        hasRecentContext: Boolean
    ): String {
        val cleanSender = sender.trim()
        val cleanPrompt = prompt.trim()
        val cleanQuote = quotedContent?.trim().orEmpty()
        val prefix = if (cleanSender.isNotEmpty()) "[$cleanSender] " else ""

        return when {
            cleanQuote.isNotEmpty() && cleanPrompt.isNotEmpty() ->
                "${prefix}引用了消息「$cleanQuote」并对你说：$cleanPrompt"

            cleanQuote.isNotEmpty() ->
                "${prefix}引用了消息「$cleanQuote」并 @ 了你（未附加其他文字），请直接针对被引用的消息进行专业回应或调研解答。"

            isQuoteReply && cleanPrompt.isNotEmpty() ->
                "${prefix}（引用了群内近期某条消息）$cleanPrompt"

            isQuoteReply ->
                if (hasRecentContext) {
                    "${prefix}引用了群内上方某条近期消息并 @ 了你（微信通知未附带原文），请结合群内新增旁听背景或本会话上一轮对话中最相关的消息进行专业回应。"
                } else {
                    "${prefix}引用了一条消息并 @ 了你，但通知中未附带被引用原文，且当前无近期上下文。请简明请对方贴出核心内容或说明需要调研/解答的问题。"
                }

            isBareMention ->
                if (hasRecentContext) {
                    "${prefix}只 @ 了你（可能是在引用或接续群里刚刚的消息），请结合群内新增旁听背景或本会话上一轮对话给出专业回应；若无法确定对方指哪条消息，简明询问需要查询或解答什么。"
                } else {
                    "${prefix}只 @ 了你，没有附带具体问题，请简明礼貌地回应并说明可协助问答、调研或待办定时。"
                }

            else -> "$prefix$cleanPrompt"
        }
    }
}
