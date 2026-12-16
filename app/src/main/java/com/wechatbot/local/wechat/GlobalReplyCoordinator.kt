package com.wechatbot.local.wechat

import android.app.PendingIntent
import com.wechatbot.local.log.LogRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.util.concurrent.ConcurrentHashMap

/**
 * Process-wide singleton coordinating outbound WeChat sends across BOTH:
 * - Reactive group replies from WeChatNotificationService
 * - Proactive scheduled messages from ScheduledJobRunner
 *
 * Ensures single-screen mutual exclusion so a scheduled task firing at 08:30
 * never collides with an incoming @mention reply.
 */
object GlobalReplyCoordinator {

    private val coordinatorScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val latestGroupContentIntents = ConcurrentHashMap<String, PendingIntent>()
    private val latestNameContentIntents = ConcurrentHashMap<String, PendingIntent>()

    val dispatchQueue: ReplyDispatchQueue = ReplyDispatchQueue(
        scope = coordinatorScope,
        onLogInfo = { msg -> LogRepository.info(msg) }
    )

    fun recordContentIntent(groupId: String, groupName: String, intent: PendingIntent) {
        if (groupId.isNotBlank()) {
            latestGroupContentIntents[groupId] = intent
        }
        val cleanName = groupName.trim()
        if (cleanName.isNotEmpty()) {
            latestNameContentIntents[cleanName] = intent
        }
    }

    fun getLatestContentIntent(groupId: String, groupName: String = ""): PendingIntent? {
        if (groupId.isNotBlank()) {
            latestGroupContentIntents[groupId]?.let { return it }
        }
        val cleanName = groupName.trim()
        if (cleanName.isNotEmpty()) {
            latestNameContentIntents[cleanName]?.let { return it }
        }
        return null
    }
}
