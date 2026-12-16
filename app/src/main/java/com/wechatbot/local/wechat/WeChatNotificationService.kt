package com.wechatbot.local.wechat

import android.app.Notification
import android.app.PendingIntent
import android.content.ComponentName
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import com.wechatbot.local.config.ConfigRepository
import com.wechatbot.local.llm.LlmApiClient
import com.wechatbot.local.log.LogRepository
import com.wechatbot.local.memory.ConversationMemoryStore
import com.wechatbot.local.service.KeepAliveForegroundService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

class WeChatNotificationService : NotificationListenerService() {

    private sealed class ReplyChannel {
        abstract val label: String

        class DirectRemoteInput(
            val action: RemoteInputSender.ReplyAction
        ) : ReplyChannel() {
            override val label: String = "RemoteInput/${action.source}"
        }

        class AccessibilityFallback(
            val contentIntent: PendingIntent
        ) : ReplyChannel() {
            override val label: String = "无障碍回复"
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val groupMutexes = ConcurrentHashMap<String, Mutex>()
    private val latestGroupContentIntents = ConcurrentHashMap<String, PendingIntent>()
    private lateinit var configRepository: ConfigRepository

    override fun onCreate() {
        super.onCreate()
        configRepository = ConfigRepository(applicationContext)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        _isConnected.value = true
        LogRepository.success("系统已绑定通知监听服务，开始监听微信通知")
        if (configRepository.load().botEnabled) {
            KeepAliveForegroundService.start(applicationContext)
        }
    }

    override fun onListenerDisconnected() {
        _isConnected.value = false
        LogRepository.error("通知监听服务已断开，正在请求系统重新绑定")
        try {
            requestRebind(ComponentName(this, WeChatNotificationService::class.java))
        } catch (e: Exception) {
            LogRepository.error("请求重新绑定监听服务失败: ${e.message}")
        }
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        _isConnected.value = false
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName != WECHAT_PACKAGE) return

        val config = configRepository.load()
        if (!config.botEnabled) {
            LogRepository.skip("已关闭自动回复总开关，跳过微信通知")
            return
        }

        val notification = sbn.notification
        if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) {
            LogRepository.skip("跳过微信群组汇总摘要通知 (FLAG_GROUP_SUMMARY)")
            return
        }

        val isOngoing = sbn.isOngoing ||
            (notification.flags and Notification.FLAG_ONGOING_EVENT) != 0 ||
            (notification.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0
        if (isOngoing) {
            LogRepository.skip("跳过微信常驻/前台通知")
            return
        }

        val extras = notification.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        val bigText = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()

        val messagingStyle =
            NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)
        val latestMessage = messagingStyle?.messages?.lastOrNull()
        val selfUser = messagingStyle?.user
        val latestPerson = latestMessage?.person

        // Keep freshest contentIntent per group even for non-trigger messages so stale PendingIntents can recover.
        val resolvedTitle = messagingStyle?.conversationTitle?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            ?: title?.trim()?.takeIf { it.isNotEmpty() }
        val freshContentIntent = notification.contentIntent
        if (resolvedTitle != null && freshContentIntent != null) {
            latestGroupContentIntents[resolvedTitle] = freshContentIntent
        }

        if (selfUser != null && latestPerson != null) {
            val sameKey = selfUser.key != null && selfUser.key == latestPerson.key
            val sameName = !selfUser.name.isNullOrBlank() &&
                selfUser.name.toString() == latestPerson.name?.toString()
            if (sameKey || sameName) {
                LogRepository.skip("跳过自己发出的消息 (MessagingStyle)")
                return
            }
        }

        val payload = RawNotificationPayload(
            title = title,
            text = text,
            bigText = bigText,
            messagingGroupTitle = messagingStyle?.conversationTitle?.toString(),
            messagingSender = latestPerson?.name?.toString(),
            messagingText = latestMessage?.text?.toString()
        )

        val parsed = WeChatMessageParser.parse(
            payload = payload,
            triggerKeywords = config.triggerKeywords(),
            groupWhitelist = config.groupWhitelist()
        )

        val remoteInputHistory = extras
            ?.getCharSequenceArray(Notification.EXTRA_REMOTE_INPUT_HISTORY)
            ?.mapNotNull { it?.toString()?.takeIf(String::isNotBlank) }
            .orEmpty()

        when (parsed) {
            is WeChatMessageParser.ParseResult.Skip -> {
                LogRepository.skip(parsed.reason)
                return
            }

            is WeChatMessageParser.ParseResult.ClearMemory -> {
                if (isSelfOrDuplicate(sbn, parsed.groupName, parsed.sender, parsed.rawMessageContent, remoteInputHistory)) {
                    return
                }
                val replyChannel = resolveReplyChannel(notification, parsed.groupName) ?: return
                MessageDeduplicator.markInFlight(parsed.groupName, parsed.sender, parsed.rawMessageContent)
                val mutex = groupMutexes.getOrPut(parsed.groupName) { Mutex() }
                serviceScope.launch {
                    try {
                        mutex.withLock {
                            handleClearMemory(parsed, replyChannel)
                        }
                    } finally {
                        MessageDeduplicator.clearInFlight(
                            parsed.groupName,
                            parsed.sender,
                            parsed.rawMessageContent
                        )
                    }
                }
            }

            is WeChatMessageParser.ParseResult.Prompt -> {
                if (isSelfOrDuplicate(sbn, parsed.groupName, parsed.sender, parsed.rawMessageContent, remoteInputHistory)) {
                    return
                }
                val replyChannel = resolveReplyChannel(notification, parsed.groupName) ?: return
                MessageDeduplicator.markInFlight(parsed.groupName, parsed.sender, parsed.rawMessageContent)
                val mutex = groupMutexes.getOrPut(parsed.groupName) { Mutex() }
                serviceScope.launch {
                    try {
                        mutex.withLock {
                            handlePrompt(parsed, replyChannel)
                        }
                    } finally {
                        MessageDeduplicator.clearInFlight(
                            parsed.groupName,
                            parsed.sender,
                            parsed.rawMessageContent
                        )
                    }
                }
            }
        }
    }

    private fun resolveReplyChannel(
        notification: Notification,
        groupName: String
    ): ReplyChannel? {
        val remoteInputAction = RemoteInputSender.extractReplyAction(notification)
        if (remoteInputAction != null) {
            return ReplyChannel.DirectRemoteInput(remoteInputAction)
        }

        val contentIntent = notification.contentIntent ?: latestGroupContentIntents[groupName]
        if (contentIntent == null) {
            val surface = RemoteInputSender.describeReplySurface(notification)
            LogRepository.skip("[$groupName] 微信通知无 RemoteInput 也无跳转 Intent ($surface)")
            return null
        }

        if (!WeChatAccessibilityService.isConnected.value) {
            val surface = RemoteInputSender.describeReplySurface(notification)
            LogRepository.error(
                "[$groupName] 微信通知无 RemoteInput ($surface)，且无障碍回复兜底服务未开启，请先在首页开启"
            )
            return null
        }

        return ReplyChannel.AccessibilityFallback(contentIntent)
    }

    private fun isSelfOrDuplicate(
        sbn: StatusBarNotification,
        groupName: String,
        sender: String,
        rawContent: String,
        remoteInputHistory: List<String>
    ): Boolean {
        if (MessageDeduplicator.isBotOwnReply(groupName, rawContent, remoteInputHistory)) {
            LogRepository.skip("检测到机器人自身历史回复，跳过防死循环 [$groupName]")
            return true
        }
        if (
            MessageDeduplicator.isDuplicate(
                notificationKey = sbn.key,
                whenTimestamp = sbn.notification.`when`,
                groupName = groupName,
                sender = sender,
                rawContent = rawContent
            )
        ) {
            LogRepository.skip("重复通知已去重跳过 [$groupName]")
            return true
        }
        return false
    }

    private suspend fun handleClearMemory(
        parsed: WeChatMessageParser.ParseResult.ClearMemory,
        replyChannel: ReplyChannel
    ) {
        val senderLabel = parsed.sender.ifEmpty { "群成员" }
        LogRepository.info("收到消息 [${parsed.groupName}] $senderLabel: 请求清除本群对话记忆")

        val cleared = ConversationMemoryStore.clearGroup(parsed.groupName)
        val replyText = if (cleared) {
            "已清除本群对话记忆，我们可以重新开始啦。"
        } else {
            "当前本群暂无历史对话记忆。"
        }

        sendWithHumanDelay(parsed.groupName, replyChannel, replyText)
    }

    private suspend fun handlePrompt(
        parsed: WeChatMessageParser.ParseResult.Prompt,
        replyChannel: ReplyChannel
    ) {
        val senderLabel = parsed.sender.ifEmpty { "群成员" }
        LogRepository.info("收到消息 [${parsed.groupName}] $senderLabel: ${parsed.cleanPrompt.take(100)}")

        val config = configRepository.load()
        if (!config.botEnabled) {
            LogRepository.skip("自动回复已暂停，取消发送 [${parsed.groupName}]")
            return
        }
        if (config.apiKey.isBlank()) {
            LogRepository.error("未配置 API Key，无法处理 [${parsed.groupName}]，请在主界面保存后重试")
            return
        }

        val history = ConversationMemoryStore.getHistory(parsed.groupName)
        LogRepository.info(
            "请求大模型中 [${parsed.groupName}] model=${config.modelName}（携带 ${history.size / 2} 轮记忆）"
        )

        val result = LlmApiClient.chatCompletion(
            config = config,
            history = history,
            userPrompt = parsed.cleanPrompt,
            onRetry = { attempt, maxAttempts, reason ->
                LogRepository.info(
                    "请求大模型波动 [${parsed.groupName}]（$reason），正在第 $attempt/$maxAttempts 次重试..."
                )
            }
        )

        result.onSuccess { rawReply ->
            val replyText = sanitizeReplyLength(rawReply)
            ConversationMemoryStore.appendRound(
                groupName = parsed.groupName,
                userContent = parsed.cleanPrompt,
                assistantContent = replyText
            )
            sendWithHumanDelay(parsed.groupName, replyChannel, replyText)
        }.onFailure { err ->
            LogRepository.error("请求大模型失败 [${parsed.groupName}]: ${err.message ?: err.javaClass.simpleName}")
        }
    }

    private suspend fun sendWithHumanDelay(
        groupName: String,
        replyChannel: ReplyChannel,
        replyText: String
    ) {
        val delayMs = Random.nextLong(DELAY_MIN_MS, DELAY_MAX_MS)
        val delaySecText = String.format(Locale.US, "%.1f", delayMs / 1000.0)
        LogRepository.info("拟人化防风控延迟 ${delaySecText}s 后发送 [${groupName}] (${replyChannel.label})")
        delay(delayMs)

        // Record before dispatching so immediate WeChat echo notifications are ignored.
        MessageDeduplicator.recordBotReply(groupName, replyText)

        val sendResult = when (replyChannel) {
            is ReplyChannel.DirectRemoteInput -> RemoteInputSender.sendReply(
                context = applicationContext,
                replyAction = replyChannel.action,
                replyText = replyText
            )

            is ReplyChannel.AccessibilityFallback -> WeChatAccessibilityService.sendReplyViaUi(
                groupName = groupName,
                contentIntent = replyChannel.contentIntent,
                fallbackIntentProvider = { latestGroupContentIntents[groupName] },
                replyText = replyText
            )
        }

        sendResult.onSuccess {
            val total = replyCounter.incrementAndGet()
            _totalRepliesSent.value = total
            LogRepository.success("延迟发送成功 [${groupName}] (${replyChannel.label}): ${replyText.take(100)}")
        }.onFailure { err ->
            LogRepository.error(
                "延迟发送失败 [${groupName}] (${replyChannel.label}): ${err.message ?: err.javaClass.simpleName}"
            )
        }
    }

    private fun sanitizeReplyLength(reply: String): String {
        val trimmed = reply.trim()
        return if (trimmed.length > MAX_REPLY_CHARS) {
            trimmed.substring(0, MAX_REPLY_CHARS) + "…"
        } else {
            trimmed
        }
    }

    companion object {
        const val WECHAT_PACKAGE = "com.tencent.mm"
        private const val DELAY_MIN_MS = 2500L
        private const val DELAY_MAX_MS = 4501L
        private const val MAX_REPLY_CHARS = 1800

        private val replyCounter = AtomicInteger(0)

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private val _totalRepliesSent = MutableStateFlow(0)
        val totalRepliesSent: StateFlow<Int> = _totalRepliesSent.asStateFlow()
    }
}
