package com.wechatbot.local.tools

import com.wechatbot.local.wiki.WikiDisclosureRouter
import java.util.Locale

sealed class ToolDirective {
    data class FetchWiki(val docIds: List<String>) : ToolDirective()
    data class WebSearch(val query: String) : ToolDirective()
    data class FetchUrl(val url: String) : ToolDirective()
    data class SendEmail(val to: String, val subject: String, val body: String) : ToolDirective()
    data class TodoAdd(val content: String, val dueText: String = "") : ToolDirective()
    data object TodoList : ToolDirective()
    data class TodoDone(val target: String) : ToolDirective()
    data object ScheduleList : ToolDirective()
    data class ScheduleOnce(val dateTimeText: String, val reminderText: String) : ToolDirective()
    data class ScheduleDaily(val timeText: String, val name: String, val prompt: String) : ToolDirective()
    data class ScheduleWeekly(
        val daysOfWeek: String,
        val timeText: String,
        val name: String,
        val prompt: String
    ) : ToolDirective()

    data class CallWebhook(val webhookName: String, val payload: String) : ToolDirective()
}

object ToolProtocolParser {

    private val fetchUrlRegex = Regex("""\[FETCH_URL\s*[:：]\s*(https?://[^\]]+)\]""", RegexOption.IGNORE_CASE)
    private val sendEmailRegex = Regex("""\[SEND_EMAIL\s*[:：]\s*([\s\S]+?)\]""", RegexOption.IGNORE_CASE)
    private val todoAddRegex = Regex("""\[TODO_ADD\s*[:：]\s*([^\]]+)\]""", RegexOption.IGNORE_CASE)
    private val todoListRegex = Regex("""\[TODO_LIST\]""", RegexOption.IGNORE_CASE)
    private val todoDoneRegex = Regex("""\[TODO_DONE\s*[:：]\s*([^\]]+)\]""", RegexOption.IGNORE_CASE)
    private val scheduleListRegex = Regex("""\[SCHEDULE_LIST\]""", RegexOption.IGNORE_CASE)
    private val scheduleOnceRegex = Regex("""\[SCHEDULE_ONCE\s*[:：]\s*([^\]]+)\]""", RegexOption.IGNORE_CASE)
    private val scheduleDailyRegex = Regex("""\[SCHEDULE_DAILY\s*[:：]\s*([^\]]+)\]""", RegexOption.IGNORE_CASE)
    private val scheduleWeeklyRegex = Regex("""\[SCHEDULE_WEEKLY\s*[:：]\s*([^\]]+)\]""", RegexOption.IGNORE_CASE)
    private val callWebhookRegex = Regex("""\[CALL_WEBHOOK\s*[:：]\s*([\s\S]+?)\]""", RegexOption.IGNORE_CASE)

    private val allToolTagRegex = Regex(
        """\[(?:FETCH_WIKI|WEB_SEARCH|FETCH_URL|SEND_EMAIL|TODO_ADD|TODO_DONE|SCHEDULE_ONCE|SCHEDULE_DAILY|SCHEDULE_WEEKLY|CALL_WEBHOOK)\s*[:：][\s\S]*?\]|\[(?:TODO_LIST|SCHEDULE_LIST)\]""",
        RegexOption.IGNORE_CASE
    )

    private val urlSummaryCues = listOf(
        "总结", "概括", "提炼", "解读", "翻译", "读一下", "看看", "讲了什么", "核心", "要点", "分析", "summary", "summarize"
    )

    private val scheduleHintTimeCues = listOf(
        "每天", "每日", "每周", "每逢", "工作日", "明早", "明天", "后天", "定时", "几点", "点提醒", "点钟", "00", ":0", "：0"
    )
    private val scheduleHintActionCues = listOf(
        "提醒", "定时任务", "早报", "日报", "周报", "播报", "闹钟", "推送", "通知大家", "通知群友", "叫大家"
    )

    private val templatePlaceholders = listOf(
        "YYYY-MM-DD", "HH:mm", "任务名", "提醒内容", "提示词或提醒", "执行提示词",
        "收件邮箱", "邮件主题", "纯文本正文", "事项内容", "序号或关键词", "文档id", "精准关键词", "https://..."
    )

    fun parseDirective(replyText: String): ToolDirective? {
        val trimmed = replyText.trim()
        if (trimmed.isEmpty()) return null

        // 1. Reuse strict parsers for Wiki & Web Search first.
        val wikiIds = WikiDisclosureRouter.parseFetchWikiDirective(trimmed)
        if (wikiIds.isNotEmpty()) return ToolDirective.FetchWiki(wikiIds)

        val searchQuery = WikiDisclosureRouter.parseWebSearchDirective(trimmed)
        if (!searchQuery.isNullOrBlank()) return ToolDirective.WebSearch(searchQuery)

        // 2. Parse extended standalone tools — allow accompanying prose as long as the directive
        // is a real concrete invocation (not a backticked or placeholder documentation example).
        findRealInvocation(trimmed, fetchUrlRegex)?.let { m ->
            val url = m.groupValues[1].trim()
            if (UrlFetcher.isSafePublicUrl(url)) return ToolDirective.FetchUrl(url)
        }

        findRealInvocation(trimmed, sendEmailRegex)?.let { m ->
            val parts = splitPipes(m.groupValues[1], limit = 3)
            if (parts.size == 3 && parts[1].isNotEmpty() && parts[2].isNotEmpty()) {
                return ToolDirective.SendEmail(to = parts[0], subject = parts[1], body = parts[2])
            }
        }

        findRealInvocation(trimmed, todoListRegex, requireShortOutside = true)?.let {
            return ToolDirective.TodoList
        }

        findRealInvocation(trimmed, todoAddRegex)?.let { m ->
            val parts = splitPipes(m.groupValues[1], limit = 2)
            val content = parts.firstOrNull().orEmpty()
            val due = parts.getOrNull(1).orEmpty()
            if (content.isNotEmpty()) return ToolDirective.TodoAdd(content, due)
        }

        findRealInvocation(trimmed, todoDoneRegex)?.let { m ->
            val target = m.groupValues[1].trim()
            if (target.isNotEmpty()) return ToolDirective.TodoDone(target)
        }

        findRealInvocation(trimmed, scheduleListRegex, requireShortOutside = true)?.let {
            return ToolDirective.ScheduleList
        }

        findRealInvocation(trimmed, scheduleOnceRegex)?.let { m ->
            val parts = splitPipes(m.groupValues[1], limit = 2)
            if (parts.size == 2 && parts[0].isNotEmpty() && parts[1].isNotEmpty()) {
                val normalizedDateTime = parts[0].replace('：', ':')
                return ToolDirective.ScheduleOnce(normalizedDateTime, parts[1])
            }
        }

        findRealInvocation(trimmed, scheduleWeeklyRegex)?.let { m ->
            val parts = splitPipes(m.groupValues[1], limit = 4)
            if (parts.size >= 3) {
                val days = parts[0]
                val time = normalizeClockText(parts[1])
                val (name, prompt) = if (parts.size >= 4) {
                    parts[2].ifEmpty { "每周定时任务" } to parts[3]
                } else {
                    parts[2].take(16).ifEmpty { "每周定时任务" } to parts[2]
                }
                if (days.isNotEmpty() && time.isNotEmpty() && prompt.isNotEmpty()) {
                    return ToolDirective.ScheduleWeekly(days, time, name, prompt)
                }
            }
        }

        findRealInvocation(trimmed, scheduleDailyRegex)?.let { m ->
            val parts = splitPipes(m.groupValues[1], limit = 3)
            if (parts.size >= 2) {
                val time = normalizeClockText(parts[0])
                val (name, prompt) = if (parts.size >= 3) {
                    parts[1].ifEmpty { "每日定时任务" } to parts[2]
                } else {
                    parts[1].take(16).ifEmpty { "每日定时任务" } to parts[1]
                }
                if (time.isNotEmpty() && prompt.isNotEmpty()) {
                    return ToolDirective.ScheduleDaily(time, name, prompt)
                }
            }
        }

        findRealInvocation(trimmed, callWebhookRegex)?.let { m ->
            val parts = splitPipes(m.groupValues[1], limit = 2)
            if (parts.isNotEmpty() && parts[0].isNotEmpty()) {
                return ToolDirective.CallWebhook(parts[0], parts.getOrNull(1).orEmpty())
            }
        }

        return null
    }

    fun hasUnparsedDirectiveSyntax(replyText: String): Boolean {
        return allToolTagRegex.containsMatchIn(replyText) && parseDirective(replyText) == null
    }

    fun looksLikeScheduleCreationRequest(prompt: String, quotedContent: String? = null): Boolean {
        val combined = buildString {
            append(prompt)
            if (!quotedContent.isNullOrBlank()) {
                append(' ')
                append(quotedContent)
            }
        }.trim()
        if (combined.isEmpty()) return false
        val hasAction = scheduleHintActionCues.any { combined.contains(it, ignoreCase = true) }
        if (!hasAction) return false
        val hasTime = scheduleHintTimeCues.any { combined.contains(it, ignoreCase = true) } ||
            Regex("""[一二三四五六七八九十两\d]{1,2}\s*点""").containsMatchIn(combined)
        return hasTime
    }

    fun detectAutoUrlToFetch(prompt: String, quotedContent: String? = null): String? {
        val combined = buildString {
            append(prompt)
            if (!quotedContent.isNullOrBlank()) {
                append('\n')
                append(quotedContent)
            }
        }
        val url = UrlFetcher.extractFirstUrl(combined) ?: return null
        if (!UrlFetcher.isSafePublicUrl(url)) return null

        val lower = prompt.lowercase(Locale.ROOT)
        val wantsRead = urlSummaryCues.any { lower.contains(it) } ||
            prompt.trim().equals(url, ignoreCase = true) ||
            (prompt.isBlank() && !quotedContent.isNullOrBlank())
        return if (wantsRead) url else null
    }

    fun stripAllDirectives(replyText: String): String {
        return allToolTagRegex.replace(replyText, "").trim()
    }

    private fun findRealInvocation(
        trimmed: String,
        regex: Regex,
        requireShortOutside: Boolean = false
    ): MatchResult? {
        for (match in regex.findAll(trimmed)) {
            val rawTag = match.value
            if (isDocumentationExample(trimmed, match.range, rawTag)) continue
            if (requireShortOutside) {
                val outside = regex.replace(trimmed, "").trim()
                if (outside.length > 48) continue
            }
            return match
        }
        return null
    }

    private fun isDocumentationExample(fullText: String, range: IntRange, rawTag: String): Boolean {
        // Ignore inline-code backticked documentation citations like `[SCHEDULE_DAILY:...]`.
        val prevChar = fullText.getOrNull(range.first - 1)
        val nextChar = fullText.getOrNull(range.last + 1)
        if (prevChar == '`' && nextChar == '`') return true

        // Ignore literal template syntax examples.
        return templatePlaceholders.any { placeholder -> rawTag.contains(placeholder, ignoreCase = true) }
    }

    private fun splitPipes(body: String, limit: Int): List<String> {
        return body.replace('｜', '|')
            .split('|', limit = limit)
            .map { it.trim() }
    }

    private fun normalizeClockText(raw: String): String {
        val cleaned = raw.trim().replace('：', ':')
        val hhmm = Regex("""(\d{1,2})\s*:\s*(\d{2})""").find(cleaned)
        if (hhmm != null) {
            val h = hhmm.groupValues[1].toIntOrNull()
            val m = hhmm.groupValues[2].toIntOrNull()
            if (h != null && m != null && h in 0..23 && m in 0..59) {
                return String.format(Locale.US, "%02d:%02d", h, m)
            }
        }
        val hourOnly = Regex("""^(\d{1,2})\s*点$""").find(cleaned)
        if (hourOnly != null) {
            val h = hourOnly.groupValues[1].toIntOrNull()
            if (h != null && h in 0..23) {
                return String.format(Locale.US, "%02d:00", h)
            }
        }
        return cleaned
    }
}
