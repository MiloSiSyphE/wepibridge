package com.wechatbot.local.llm

import com.wechatbot.local.tools.PlainTextFormatter
import com.wechatbot.local.tools.ToolProtocolParser
import java.util.Locale

enum class InitialRouteLane {
    DIRECT_DEEP,
    TRY_FAST_GATE
}

sealed class FastGateDecision {
    data class DirectReply(val replyText: String) : FastGateDecision()
    data class EscalateToDeep(val holdingAckText: String) : FastGateDecision()
}

/**
 * Dual-tier Fast/Deep Model Orchestration layer.
 *
 * - Casual / short / light prompts try the Fast Model (a lightweight fast model) first:
 *   it either replies directly in ~2-3s, or emits `[ESCALATE_DEEP:一句自然过渡语]`
 *   to hand off to the Deep Model (primary reasoning model with native web search & tools).
 * - Obviously deep / research / tool / long prompts go directly to the Deep Model
 *   without waiting on a classifier hop, while optionally running the Fast Model in
 *   parallel to prepare a contextual holding ack if the Deep Model takes > 5 seconds.
 */
object ModelOrchestrator {

    const val SMART_ACK_HOLD_MS = 5_000L
    const val DEFAULT_HOLDING_ACK = "收到，这个问题需要深度核实一下，我整理好马上回你。"

    private val escalateDirectiveRegex =
        Regex("""\[ESCALATE_DEEP(?:\s*[:：]\s*([^\]]*))?\]""", RegexOption.IGNORE_CASE)

    private val directDeepToolCues = listOf(
        "定时任务", "定时", "提醒", "闹钟", "每天", "每日", "每周", "明早", "早报", "日报",
        "发邮件", "邮件", "邮箱", "待办", "todo", "webhook",
        "昨天确认", "生效了吗", "没发提醒", "查看定时"
    )

    private val directDeepResearchCues = listOf(
        "调研", "深度", "深入", "分析", "对比", "评测", "评估", "报告", "总结", "概括", "解读",
        "架构", "方案", "原理", "接入", "实现", "代码", "报错", "debug", "bug",
        "财报", "矿权", "上市公司", "控股", "股权", "持股", "市值", "股价", "汇率", "行情", "利率",
        "天气", "预报", "最新", "新闻", "热点", "发布", "价格", "多少钱",
        "搜一下", "联网", "查一下", "查下", "核实", "检索", "websearch",
        "为什么", "区别", "优缺点", "分别", "隶属", "哪些公司", "有哪些", "怎么选"
    )

    private const val DIRECT_DEEP_PROMPT_LEN_THRESHOLD = 44
    private const val DIRECT_DEEP_QUOTE_LEN_THRESHOLD = 60

    fun decideInitialLane(
        prompt: String,
        quotedContent: String?,
        preDisclosedDocIds: List<String>,
        hasAutoUrl: Boolean,
        isScheduleIntent: Boolean
    ): InitialRouteLane {
        if (hasAutoUrl || isScheduleIntent || preDisclosedDocIds.isNotEmpty()) {
            return InitialRouteLane.DIRECT_DEEP
        }

        val cleanPrompt = prompt.trim()
        val cleanQuote = quotedContent?.trim().orEmpty()
        if (cleanPrompt.length >= DIRECT_DEEP_PROMPT_LEN_THRESHOLD ||
            cleanQuote.length >= DIRECT_DEEP_QUOTE_LEN_THRESHOLD
        ) {
            return InitialRouteLane.DIRECT_DEEP
        }

        val combinedLower = "$cleanPrompt $cleanQuote".lowercase(Locale.ROOT)
        if (directDeepToolCues.any { combinedLower.contains(it) }) {
            return InitialRouteLane.DIRECT_DEEP
        }
        if (directDeepResearchCues.any { combinedLower.contains(it) }) {
            return InitialRouteLane.DIRECT_DEEP
        }

        return InitialRouteLane.TRY_FAST_GATE
    }

    fun buildFastGateSystemPrompt(groupName: String, dateIso: String): String {
        return buildString {
            append("你是微信群「").append(groupName).append("」的快速响应层（当前日期：").append(dateIso).append("）。\n")
            append("职责：在【直接秒回】与【升级深度模型】之间做一次精准分流。\n\n")
            append("【可直接回复的场景】\n")
            append("1. 打招呼、日常闲聊、玩梗互动、简短情绪回应、群友起哄/称呼。\n")
            append("2. 不依赖实时联网且你完全确定的极简常识。\n")
            append("→ 符合以上时，直接用自然、克制、简洁的微信纯文本回复（1~3句，严禁任何 Markdown 符号，不要带发言人前缀）。\n\n")
            append("【必须升级深度模型的场景】\n")
            append("1. 任何需要实时联网核实的问题（天气、新闻、股价、最新政策/发布、实时数据）。\n")
            append("2. 需要深度调研、专业分析、多实体列举、财报/矿权/企业归属、代码/架构/方案、严谨对比的问题。\n")
            append("3. 涉及本地工具或记忆查询（定时任务、待办、发邮件、抓链接、查机器人架构/规则）。\n")
            append("→ 凡符合以上任一场景，严禁自己强行编答，仅回复单行指令：\n")
            append("[ESCALATE_DEEP:一句自然简短的过渡安抚语（12~28字，贴合群友刚才的问题，例如“收到，我帮你联网核实一下最新情况，马上回你。”）]")
        }
    }

    fun buildDirectDeepAckSystemPrompt(groupName: String): String {
        return "你是微信群「$groupName」的快速应答助手。群友刚提了一个需要深度思考、联网核实或识图分析的问题，主模型正在后台处理中。" +
            "请你仅回复一句极简、自然、客气但克制的中文纯文本过渡语（10~28字，例如“收到，正在核实相关内容，稍等整理好回你。”），" +
            "严禁拒绝、严禁说“看不到图片/链接/资料”、严禁提前编造答案或结论、严禁 Markdown、不要带引号或前缀。"
    }

    fun parseFastGateOutput(rawReply: String): FastGateDecision {
        val trimmed = rawReply.trim()
        if (trimmed.isEmpty()) {
            return FastGateDecision.EscalateToDeep(DEFAULT_HOLDING_ACK)
        }

        val match = escalateDirectiveRegex.find(trimmed)
        if (match != null) {
            val rawAck = match.groupValues.getOrNull(1).orEmpty()
            return FastGateDecision.EscalateToDeep(sanitizeHoldingAck(rawAck))
        }

        // Safety net: if Fast Model tried to invoke any local tool directive, escalate cleanly
        // so the Deep Model + full tool pipeline handles it end-to-end.
        if (ToolProtocolParser.parseDirective(trimmed) != null ||
            ToolProtocolParser.hasUnparsedDirectiveSyntax(trimmed)
        ) {
            return FastGateDecision.EscalateToDeep(DEFAULT_HOLDING_ACK)
        }

        val cleanReply = PlainTextFormatter.cleanForWeChat(trimmed)
        return if (cleanReply.isBlank()) {
            FastGateDecision.EscalateToDeep(DEFAULT_HOLDING_ACK)
        } else {
            FastGateDecision.DirectReply(cleanReply)
        }
    }

    fun sanitizeHoldingAck(rawText: String): String {
        val cleaned = PlainTextFormatter.cleanForWeChat(
            ToolProtocolParser.stripAllDirectives(
                escalateDirectiveRegex.replace(rawText, "")
            )
        )
            .replace("\n", " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .removeSurrounding("\"")
            .removeSurrounding("“", "”")
            .removeSurrounding("「", "」")
            .trim()

        if (cleaned.length < 4) return DEFAULT_HOLDING_ACK

        // Holding ack must always be ONE concise sentence. Some upstream Responses-API proxies
        // concatenate a commentary sentence and a final_answer sentence into the same stream
        // ("收到，先帮你看下。收到，正在识别内容，稍后回复。"); keeping the last valid sentence
        // cleanly discards leaked commentary / duplicates.
        val singleSentence = extractFinalSingleSentence(cleaned)
        if (singleSentence.length < 4) return DEFAULT_HOLDING_ACK
        return if (singleSentence.length > 60) {
            singleSentence.take(58).trimEnd('，', '、', ' ') + "…"
        } else {
            singleSentence
        }
    }

    private fun extractFinalSingleSentence(text: String): String {
        val sentences = Regex("""[^。！？!?]+[。！？!?]?""")
            .findAll(text)
            .map { it.value.trim() }
            .filter { it.isNotEmpty() }
            .toList()
        if (sentences.size <= 1) return text
        // Prefer the last complete sentence of reasonable length (>= 6 chars).
        return sentences.lastOrNull { it.length >= 6 } ?: sentences.last()
    }
}
