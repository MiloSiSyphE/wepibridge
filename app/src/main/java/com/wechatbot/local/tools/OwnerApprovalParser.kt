package com.wechatbot.local.tools

import com.wechatbot.local.wechat.ExtractedMessage
import java.util.Locale

sealed class ApprovalDecision {
    data class Approve(val job: ScheduledJob, val actor: String) : ApprovalDecision()
    data class Reject(val job: ScheduledJob, val actor: String) : ApprovalDecision()
    data class Unauthorized(
        val job: ScheduledJob,
        val actor: String,
        val ownerNames: List<String>
    ) : ApprovalDecision()

    data class OwnerNotConfigured(val job: ScheduledJob, val actor: String) : ApprovalDecision()
}

/**
 * Parses group messages (especially quote-replies) to approve or reject pending
 * scheduled jobs that require Owner confirmation before activation.
 */
object OwnerApprovalParser {

    private const val RECENT_STRIPPED_QUOTE_WINDOW_MS = 30 * 60_000L

    private val quoteSepRegex =
        Regex("""^「[\s\S]+?」\s*(?:(?:[-—─_]\s*){3,}|\n+)\s*([\s\S]*)$""")
    private val quoteTrailingRegex =
        Regex("""^([\s\S]*?)\s*(?:(?:[-—─_]\s*){3,}|\n+)\s*「[^」\n]{1,40}[:：][\s\S]+?」$""")
    private val quoteInlineRegex =
        Regex("""^「[^」\n]{1,40}[:：][^」\n]{1,260}」\s+([\s\S]+)$""")
    private val jobIdRegex = Regex("""#(\d{1,6})""")
    private val punctTrimRegex = Regex("""[\s。！!.?？,，、]+""")

    private val approveWords = setOf(
        "确认", "同意", "批准", "挂起", "通过", "生效", "开启",
        "确认挂起", "确认创建", "确认生效", "同意挂起", "同意创建", "批准挂起",
        "ok", "yes", "approve", "confirm"
    )

    private val rejectWords = setOf(
        "取消", "拒绝", "驳回", "不同意", "不用了", "作废", "不挂起",
        "取消任务", "取消创建", "取消提醒",
        "no", "cancel", "reject"
    )

    fun parse(
        extracted: ExtractedMessage,
        triggerKeywords: List<String>,
        pendingJobs: List<ScheduledJob>,
        ownerNames: List<String>,
        nowMs: Long = System.currentTimeMillis()
    ): ApprovalDecision? {
        if (pendingJobs.isEmpty()) return null

        val rawBody = extractReplyBody(extracted.messageContent)
        var bodyWithoutMention = rawBody
        var hasTriggerMention = false
        for (kw in triggerKeywords.filter { it.isNotBlank() }.sortedByDescending { it.length }) {
            if (bodyWithoutMention.contains(kw, ignoreCase = true)) {
                hasTriggerMention = true
                bodyWithoutMention = bodyWithoutMention.replace(
                    Regex(Regex.escape(kw), RegexOption.IGNORE_CASE),
                    " "
                )
            }
        }
        val cleanReply = bodyWithoutMention.trim()
        if (cleanReply.isEmpty()) return null

        val explicitJobIdInReply = jobIdRegex.find(cleanReply)?.groupValues?.getOrNull(1)?.toLongOrNull()
        val explicitJobIdInQuote = extracted.quotedContent?.let {
            jobIdRegex.find(it)?.groupValues?.getOrNull(1)?.toLongOrNull()
        }

        val commandCore = jobIdRegex.replace(cleanReply, "")
            .replace(punctTrimRegex, "")
            .lowercase(Locale.ROOT)

        val isApprove = commandCore in approveWords
        val isReject = commandCore in rejectWords
        if (!isApprove && !isReject) return null

        val explicitId = explicitJobIdInReply ?: explicitJobIdInQuote
        val quoteMentionsPendingCard = extracted.quotedContent?.let { q ->
            q.contains("待机主确认") || q.contains("待确认") || q.contains("定时任务")
        } == true

        val senderIsOwner = ownerNames.any { it.equals(extracted.sender.trim(), ignoreCase = true) }

        val targetJob: ScheduledJob = if (explicitId != null) {
            pendingJobs.firstOrNull { it.id == explicitId } ?: return null
        } else {
            val newest = pendingJobs.first()
            val quoteEligible = extracted.isQuoteReply &&
                (extracted.quotedContent.isNullOrBlank() || quoteMentionsPendingCard)
            val recentOwnerStrippedQuote = senderIsOwner &&
                (nowMs - newest.createdAt) in 0L..RECENT_STRIPPED_QUOTE_WINDOW_MS
            if (quoteEligible || hasTriggerMention || recentOwnerStrippedQuote) {
                newest
            } else {
                return null
            }
        }

        val explicitlyTargetingPending = explicitId != null || quoteMentionsPendingCard || hasTriggerMention

        if (ownerNames.isEmpty()) {
            return if (explicitlyTargetingPending || extracted.isQuoteReply) {
                ApprovalDecision.OwnerNotConfigured(targetJob, extracted.sender)
            } else {
                null
            }
        }

        if (!senderIsOwner) {
            return if (explicitlyTargetingPending) {
                ApprovalDecision.Unauthorized(targetJob, extracted.sender, ownerNames)
            } else {
                null
            }
        }

        return if (isApprove) {
            ApprovalDecision.Approve(targetJob, extracted.sender)
        } else {
            ApprovalDecision.Reject(targetJob, extracted.sender)
        }
    }

    private fun extractReplyBody(messageContent: String): String {
        val trimmed = messageContent.trim()
        quoteSepRegex.matchEntire(trimmed)?.let { return it.groupValues[1].trim() }
        quoteTrailingRegex.matchEntire(trimmed)?.let { return it.groupValues[1].trim() }
        quoteInlineRegex.matchEntire(trimmed)?.let { return it.groupValues[1].trim() }
        return trimmed
    }
}
