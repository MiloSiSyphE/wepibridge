package com.wechatbot.local.wiki

import java.util.Locale

object WikiDisclosureRouter {

    const val MAX_PRE_DISCLOSE_PER_TURN = 2
    const val MAX_FETCH_DOCS_PER_HOP = 2

    private val fetchWikiRegex =
        Regex("""\[FETCH_WIKI\s*:\s*([a-zA-Z0-9_,\s-]+)\]""", RegexOption.IGNORE_CASE)
    private val webSearchDirectiveRegex =
        Regex("""\[WEB_SEARCH\s*:\s*([^\]]+)\]""", RegexOption.IGNORE_CASE)
    private val explicitWebSearchPrefixRegex =
        Regex("""^(?:请|帮我|帮忙)?(?:联网搜索|联网查一下|联网查|网上搜一下|网上查一下|搜一下|搜索一下|web\s*search|search)\s*[:：]?\s*(.+)$""", RegexOption.IGNORE_CASE)

    private val identityCues = listOf(
        "什么模型", "哪个模型", "用的模型", "底层模型", "模型名", "model",
        "你是谁", "自我介绍", "介绍一下你自己", "你叫什么", "什么版本", "你背后", "用什么大模型", "接的什么"
    )

    private val architectureCues = listOf(
        "怎么实现", "工作原理", "原理", "架构", "技术栈", "接入方案", "实现方案", "接入", "方案",
        "怎么跑的", "怎么运行", "怎么做到", "怎么回复的",
        "pixel", "无障碍", "accessibility", "remoteinput", "通知监听", "项目规格", "开源", "源码", "hook", "root"
    )

    private val memoryCues = listOf(
        "记忆机制", "怎么记", "记多久", "kv", "缓存", "cache", "session", "会话机制",
        "旁听", "sqlite", "数据库", "不同群", "串群", "群隔离", "profile", "改名"
    )

    private val commandCues = listOf(
        "怎么用", "怎么使用", "有哪些指令", "有什么指令", "命令", "帮助", "help", "菜单",
        "有哪些功能", "有什么功能", "玩法", "怎么清除", "怎么忘记", "怎么记住", "新开会话"
    )

    private val toolsCues = listOf(
        "定时任务", "定时", "提醒", "每天", "每日", "每周", "明早", "闹钟", "早报", "日报",
        "发邮件", "邮箱", "smtp", "webhook", "待办", "todo", "抓网页", "总结链接", "工具能力", "哪些工具"
    )

    private val privacyCues = listOf(
        "隐私", "安全吗", "会偷看", "会窃取", "能看图", "看图片", "听语音", "看视频",
        "能联网", "联网搜索", "密钥", "其他群", "别的群", "局限", "不能干嘛", "做不到"
    )

    private val groupMemoryRecallCues = listOf(
        "还记得", "之前说", "上次", "老地方", "平时", "习惯", "固定", "偏好", "约定",
        "长期记忆", "记住的", "群规", "惯例", "经常去", "谁喜欢", "谁不吃", "常去", "计划", "安排"
    )

    private val stopWords = setOf(
        "我们", "你们", "大家", "群里", "可以", "什么", "这个", "那个", "一下", "就是",
        "如果", "因为", "所以", "比较", "一般", "目前", "现在", "今天", "明天", "昨天",
        "需要", "希望", "喜欢", "觉得", "时候", "问题", "方面", "内容", "消息", "机器人"
    )

    private val cjkSegmentRegex = Regex("""[\u4E00-\u9FFF]{2,}""")
    private val latinTokenRegex = Regex("""[a-zA-Z0-9_]{3,}""")

    fun selectPreDisclosureDocs(
        prompt: String,
        quotedContent: String?,
        longTermEnabled: Boolean,
        longTermMemory: String,
        alreadyDisclosed: Set<String>
    ): List<String> {
        val combined = buildString {
            append(prompt)
            if (!quotedContent.isNullOrBlank()) {
                append('\n')
                append(quotedContent)
            }
        }.trim()
        if (combined.isEmpty()) return emptyList()

        val lower = combined.lowercase(Locale.ROOT)
        val candidates = ArrayList<String>()

        if (WikiRepository.DOC_IDENTITY !in alreadyDisclosed && matchesAny(lower, identityCues)) {
            candidates.add(WikiRepository.DOC_IDENTITY)
        }
        if (WikiRepository.DOC_ARCHITECTURE !in alreadyDisclosed && matchesAny(lower, architectureCues)) {
            candidates.add(WikiRepository.DOC_ARCHITECTURE)
        }
        if (WikiRepository.DOC_MEMORY_SYSTEM !in alreadyDisclosed && matchesAny(lower, memoryCues)) {
            candidates.add(WikiRepository.DOC_MEMORY_SYSTEM)
        }
        if (WikiRepository.DOC_COMMANDS !in alreadyDisclosed && matchesAny(lower, commandCues)) {
            candidates.add(WikiRepository.DOC_COMMANDS)
        }
        if (WikiRepository.DOC_TOOLS !in alreadyDisclosed && matchesAny(lower, toolsCues)) {
            candidates.add(WikiRepository.DOC_TOOLS)
        }
        if (WikiRepository.DOC_PRIVACY_LIMITS !in alreadyDisclosed && matchesAny(lower, privacyCues)) {
            candidates.add(WikiRepository.DOC_PRIVACY_LIMITS)
        }

        if (longTermEnabled &&
            longTermMemory.isNotBlank() &&
            WikiRepository.DOC_GROUP_MEMORY !in alreadyDisclosed
        ) {
            if (matchesAny(lower, groupMemoryRecallCues) || hasLongTermEntityOverlap(combined, longTermMemory)) {
                candidates.add(WikiRepository.DOC_GROUP_MEMORY)
            }
        }

        return candidates.distinct().take(MAX_PRE_DISCLOSE_PER_TURN)
    }

    fun parseFetchWikiDirective(replyText: String): List<String> {
        val trimmed = replyText.trim()
        val match = fetchWikiRegex.find(trimmed) ?: return emptyList()

        // Only treat as a fetch directive when the reply is essentially the directive itself
        // (avoids triggering a 2nd hop if the model merely quotes the syntax in an explanation).
        val outside = fetchWikiRegex.replace(trimmed, "").trim()
        if (outside.length > 20) return emptyList()

        return match.groupValues[1]
            .split(',', '，', ' ')
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it in WikiRepository.ALL_VALID_DOC_IDS }
            .distinct()
            .take(MAX_FETCH_DOCS_PER_HOP)
    }

    fun parseWebSearchDirective(replyText: String): String? {
        val trimmed = replyText.trim()
        val match = webSearchDirectiveRegex.find(trimmed) ?: return null

        // Only execute when the reply is essentially the directive itself,
        // avoiding accidental triggers if the model cites the syntax in prose.
        val outside = webSearchDirectiveRegex.replace(trimmed, "").trim()
        if (outside.length > 24) return null

        return match.groupValues[1]
            .trim()
            .removeSurrounding("\"")
            .removeSurrounding("'")
            .take(160)
            .takeIf { it.isNotEmpty() }
    }

    fun detectExplicitWebSearchQuery(prompt: String, quotedContent: String? = null): String? {
        val cleanPrompt = prompt.trim()
        val match = explicitWebSearchPrefixRegex.matchEntire(cleanPrompt) ?: return null
        val tail = match.groupValues[1].trim()
        val query = when {
            tail.isNotEmpty() -> tail
            !quotedContent.isNullOrBlank() -> quotedContent.trim()
            else -> ""
        }
        return query.take(160).takeIf { it.length >= 2 }
    }

    fun stripFetchWikiDirectives(replyText: String): String {
        return stripAllProtocolDirectives(replyText)
    }

    fun stripAllProtocolDirectives(replyText: String): String {
        return webSearchDirectiveRegex.replace(
            fetchWikiRegex.replace(replyText, ""),
            ""
        ).trim()
    }

    private fun matchesAny(lowerText: String, cues: List<String>): Boolean {
        return cues.any { cue -> lowerText.contains(cue) }
    }

    private fun hasLongTermEntityOverlap(queryText: String, longTermMemory: String): Boolean {
        val queryLower = queryText.lowercase(Locale.ROOT)
        val memoryLower = longTermMemory.lowercase(Locale.ROOT)

        // 1. Check Latin / alphanumeric identifiers (e.g., model names, nicknames, venue codes).
        for (match in latinTokenRegex.findAll(memoryLower)) {
            val token = match.value
            if (token.length >= 3 && queryLower.contains(token)) {
                return true
            }
        }

        // 2. Check concrete CJK 2-to-4 char fragments from long-term memory against query.
        val queryCjk = cjkSegmentRegex.findAll(queryText).map { it.value }.toList()
        if (queryCjk.isEmpty()) return false

        val memoryTerms = extractMeaningfulCjkTerms(longTermMemory)
        for (term in memoryTerms) {
            if (queryCjk.any { seg -> seg.contains(term) }) {
                return true
            }
        }
        return false
    }

    private fun extractMeaningfulCjkTerms(text: String): Set<String> {
        val result = LinkedHashSet<String>()
        for (match in cjkSegmentRegex.findAll(text)) {
            val seg = match.value
            if (seg.length in 2..4) {
                if (seg !in stopWords) result.add(seg)
            } else if (seg.length > 4) {
                // Extract non-stopword 2-char and 3-char sliding chunks from longer phrases.
                for (i in 0..seg.length - 2) {
                    val bi = seg.substring(i, i + 2)
                    if (bi !in stopWords) result.add(bi)
                }
            }
        }
        return result
    }
}
